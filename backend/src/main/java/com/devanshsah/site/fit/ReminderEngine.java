package com.devanshsah.site.fit;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Sends reminders from memory, so a free serverless Postgres (Neon) can sleep between uses.
 * The database is read only at startup and when the app syncs its schedule or saves ticks.
 *
 * Something calls {@link #fireDue()} regularly: a 30-second timer when running in Docker,
 * or Cloud Scheduler hitting /api/internal/reminders/tick on Cloud Run.
 */
@Service
public class ReminderEngine {
    private static final Logger log = LoggerFactory.getLogger(ReminderEngine.class);
    private static final Duration CATCH_UP = Duration.ofMinutes(10);

    public record Reminder(LocalDate day, String item, String kind, Instant fireAt, String title, String body) {
        String key() {
            return day + "|" + item + "|" + kind;
        }
    }

    private final JdbcTemplate db;
    private final PushSender push;
    private final ZoneId zone;
    private final List<Reminder> upcoming = new CopyOnWriteArrayList<>();
    private final Set<String> sent = ConcurrentHashMap.newKeySet();
    private final Map<LocalDate, Set<String>> ticks = new ConcurrentHashMap<>();
    private volatile Instant startedAt = Instant.now();
    // Pause switch: "on" = paused until resumed, "YYYY-MM-DD" = paused through that day, empty = sending. Kept in memory so the
    // 2-minute tick never has to wake the database just to check it.
    private volatile String paused = "";

    public ReminderEngine(JdbcTemplate db, PushSender push, @Value("${app.zone}") String zone) {
        this.db = db;
        this.push = push;
        this.zone = ZoneId.of(zone);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void load() {
        startedAt = Instant.now();
        try {
            paused = db.queryForList("SELECT value FROM app_secrets WHERE key = 'reminders_paused'", String.class).stream().findFirst().orElse("");
        } catch (RuntimeException e) {
            log.warn("Couldn't read the pause switch: {}", e.getMessage());
        }
        reloadReminders();
        LocalDate today = LocalDate.now(zone);
        for (LocalDate d : List.of(today.minusDays(1), today)) {
            ticks.put(d, ConcurrentHashMap.newKeySet());
            db.query("SELECT item FROM fit_ticks WHERE day = ? AND done", rs -> {
                ticks.get(d).add(rs.getString("item"));
            }, Date.valueOf(d));
        }
    }

    /** Re-reads upcoming reminders (call after the app syncs its schedule). */
    public void reloadReminders() {
        Instant now = Instant.now();
        List<Reminder> rows = db.query(
                "SELECT day, item, kind, fire_at, title, body FROM fit_reminders WHERE fire_at > ? AND fire_at < ? ORDER BY fire_at",
                (rs, i) -> new Reminder(rs.getDate("day").toLocalDate(), rs.getString("item"), rs.getString("kind"),
                        rs.getTimestamp("fire_at").toInstant(), rs.getString("title"), rs.getString("body")),
                Timestamp.from(now.minus(CATCH_UP)), Timestamp.from(now.plus(Duration.ofDays(15))));
        upcoming.clear();
        upcoming.addAll(rows);
    }

    /** Keeps the in-memory copy of today's ticks in step with what the app saved. */
    public void setTicks(LocalDate day, Set<String> items) {
        Set<String> s = ConcurrentHashMap.newKeySet();
        s.addAll(items);
        ticks.put(day, s);
    }

    public String getPaused() {
        return paused;
    }

    public void setPaused(String value) {
        String v = value == null ? "" : value.strip();
        db.update("INSERT INTO app_secrets (key, value) VALUES ('reminders_paused', ?) ON CONFLICT (key) DO UPDATE SET value = EXCLUDED.value", v);
        paused = v;
    }

    /** True while reminders are switched off: "on", or today falls inside one of the "from..to" windows. */
    public boolean isPaused() {
        return isPausedOn(LocalDate.now(zone));
    }

    public boolean isPausedOn(LocalDate day) {
        String p = paused;
        if (p == null || p.isBlank()) return false;
        for (String part : p.split(",")) {
            String t = part.strip();
            if (t.equals("on")) return true;
            String[] ab = t.split("\\.\\.");
            try {
                LocalDate from = LocalDate.parse(ab[0]), to = LocalDate.parse(ab.length > 1 ? ab[1] : ab[0]);
                if (!day.isBefore(from) && !day.isAfter(to)) return true;
            } catch (RuntimeException ignored) { }
        }
        return false;
    }

    /** Sends every reminder that is due. Returns how many were sent. */
    public synchronized int fireDue() {
        Instant now = Instant.now();
        if (isPaused()) {
            upcoming.removeIf(r -> r.fireAt().isBefore(now.minus(CATCH_UP)));
            return 0; // paused: drop due reminders silently, nothing piles up for later
        }
        // Right after a restart, don't resend reminders from before it started
        Instant from = startedAt.isAfter(now.minus(CATCH_UP)) ? startedAt.minus(Duration.ofMinutes(2)) : now.minus(CATCH_UP);
        int n = 0;
        Set<LocalDate> refreshed = new java.util.HashSet<>();
        for (Reminder r : upcoming) {
            if (r.fireAt().isAfter(now)) break;
            if (r.fireAt().isBefore(from) || sent.contains(r.key())) continue;
            sent.add(r.key());
            // Read the day's ticks fresh from the database before sending, so anything logged anywhere is respected.
            if (refreshed.add(r.day())) refreshTicks(r.day());
            if (isDone(r.day(), r.item())) continue; // logged already: no start or "done?" alert
            try {
                n += push.sendAll(r.title(), r.body(), r.day() + "-" + r.item() + "-" + r.kind()) > 0 ? 1 : 0;
            } catch (RuntimeException e) {
                log.warn("Reminder {} failed: {}", r.key(), e.getMessage());
            }
        }
        upcoming.removeIf(r -> r.fireAt().isBefore(now.minus(CATCH_UP)));
        if (sent.size() > 5000) sent.clear();
        return n;
    }

    private void refreshTicks(LocalDate day) {
        try {
            Set<String> s = ConcurrentHashMap.newKeySet();
            db.query("SELECT item FROM fit_ticks WHERE day = ? AND done", rs -> { s.add(rs.getString("item")); }, Date.valueOf(day));
            ticks.put(day, s);
        } catch (RuntimeException e) {
            log.warn("Couldn't refresh ticks for {}: {}", day, e.getMessage());
        }
    }

    private boolean isDone(LocalDate day, String item) {
        Set<String> s = ticks.getOrDefault(day, Set.of());
        if ("gym".equals(item)) return s.contains("gym") || s.stream().anyMatch(x -> x.matches("g\\d+:\\d+"));
        return s.contains(item);
    }
}
