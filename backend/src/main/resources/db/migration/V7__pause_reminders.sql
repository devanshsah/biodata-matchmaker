-- Reminder pause windows (Tweak tab). Value: comma-separated "from..to" date ranges (IST, inclusive), and/or "on" = paused until resumed.
-- Set on 28 Nov 2026 at Devansh's request: holidays.
INSERT INTO app_secrets (key, value) VALUES ('reminders_paused', '2026-11-28..2026-12-06,2026-12-24..2027-01-03')
ON CONFLICT (key) DO UPDATE SET value = EXCLUDED.value;
