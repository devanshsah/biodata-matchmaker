// DEVANSH.OS widget for Scriptable (iPhone). Paste once: the design lives on your site and is kept
// in a saved copy, so the widget starts instantly and only refreshes the design every few hours. Read-only key.
const BASE = "__BASE__";
const KEY = "__KEY__";

const fm = FileManager.local();
const cache = fm.joinPath(fm.documentsDirectory(), "devansh-os-widget-core.js");
const ageH = fm.fileExists(cache) ? (Date.now() - fm.modificationDate(cache).getTime()) / 36e5 : Infinity;
let code = fm.fileExists(cache) ? fm.readString(cache) : null;

// Refresh the design when running in the app, or when the saved copy is missing or over 6 hours old.
if (!config.runsInWidget || ageH > 6) {
  try {
    const r = new Request(`${BASE}/fit-assets/widget-core.js?t=${Date.now()}`);
    r.timeoutInterval = 4;
    const fresh = await r.loadString();
    if (r.response && r.response.statusCode === 200 && fresh.includes("homeWidget")) { fm.writeString(cache, fresh); code = fresh; }
  } catch (e) { /* keep the saved copy */ }
}

if (code) {
  const AsyncFunction = Object.getPrototypeOf(async function () {}).constructor;
  await new AsyncFunction("BASE", "KEY", code)(BASE, KEY);
} else {
  const w = new ListWidget();
  w.backgroundColor = new Color("#000000");
  const t = w.addText("DEVANSH.OS · open Scriptable once while online");
  t.textColor = new Color("#8A9099");
  t.font = Font.mediumSystemFont(12);
  w.refreshAfterDate = new Date(Date.now() + 5 * 60 * 1000);
  Script.setWidget(w);
  Script.complete();
}
