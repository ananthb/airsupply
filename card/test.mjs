// Exercise the card's arithmetic with no browser: the night bucketing is the
// part that goes wrong silently, because a night spans midnight.
let Defined;
globalThis.HTMLElement = class {};
globalThis.customElements = { define: (_name, cls) => { Defined = cls; } };
globalThis.window = globalThis;
const quiet = console.info;
console.info = () => {};

await import("./airsupply-card.js");
console.info = quiet;

const card = Object.create(Defined.prototype);
card._config = { entity: "sensor.x", nights: 14, goal: 4 };

let failures = 0;
const check = (what, got, want) => {
  const ok = JSON.stringify(got) === JSON.stringify(want);
  if (!ok) { failures++; console.log("FAIL", what, "\n  got ", JSON.stringify(got), "\n  want", JSON.stringify(want)); }
  else console.log("ok  ", what);
};
const noonOn = (y, m, d) => new Date(y, m, d, 12, 0, 0, 0).getTime();

check("01:00 belongs to yesterday's night", card._nightStart(new Date(2026, 8, 26, 1, 0)), noonOn(2026, 8, 25));
check("23:00 belongs to tonight", card._nightStart(new Date(2026, 8, 25, 23, 0)), noonOn(2026, 8, 25));
check("noon exactly starts a new night", card._nightStart(new Date(2026, 8, 25, 12, 0)), noonOn(2026, 8, 25));
check("11:59 is still the night before", card._nightStart(new Date(2026, 8, 25, 11, 59)), noonOn(2026, 8, 24));

// Anchor fold fixtures inside the card's rolling 14-night window so the test
// stays valid on any calendar date.
const baseNoon = new Date(card._nightStart(new Date()));
baseNoon.setDate(baseNoon.getDate() - 2);
const targetNight = baseNoon.getTime();
const nextMorning = new Date(baseNoon);
nextMorning.setDate(nextMorning.getDate() + 1);

const hourOn = (day, h, extra) => ({
  start: new Date(day.getFullYear(), day.getMonth(), day.getDate(), h, 0, 0, 0).getTime(),
  ...extra,
});

const sleep = [
  hourOn(baseNoon, 23, { change: 1 }),
  hourOn(nextMorning, 0, { change: 1 }),
  hourOn(nextMorning, 1, { change: 1 }),
  hourOn(nextMorning, 2, { change: 1 }),
  hourOn(nextMorning, 3, { change: 2.5 }),
];
const folded = card._fold(sleep);
const night = folded.find((n) => n.at === targetNight);
check("a sleep across midnight is one night", night ? Math.round(night.hours * 10) / 10 : null, 6.5);
check("fourteen nights come back", folded.length, 14);
check("nights are in order", folded.every((n, i) => i === 0 || n.at > folded[i - 1].at), true);
check("a night with nothing is zero, not missing", folded.some((n) => n.hours === 0), true);

const old = card._fold([
  hourOn(baseNoon, 23, { sum: 100 }),
  hourOn(nextMorning, 0, { sum: 101 }),
  hourOn(nextMorning, 1, { sum: 102.5 }),
]);
const oldNight = old.find((n) => n.at === targetNight);
check("a running sum is differenced", oldNight ? Math.round(oldNight.hours * 10) / 10 : null, 2.5);

const reset = card._fold([
  hourOn(baseNoon, 23, { change: 2 }),
  hourOn(nextMorning, 1, { change: -900 }),
]);
const resetNight = reset.find((n) => n.at === targetNight);
check("a meter reset does not make a negative night", resetNight ? resetNight.hours : null, 2);

// --- Sibling nightly & live stats extraction --------------------------------
const makeCard = (states, config = {}) => {
  const c = Object.create(Defined.prototype);
  c._config = {
    entity: "sensor.airsupply_12345_therapy_hours",
    nights: 14,
    goal: 4,
    ...config,
  };
  c._hass = { states };
  c._nights = [{ at: targetNight, hours: 6.5 }];
  return c;
};

const statsCard = makeCard({
  "sensor.airsupply_12345_therapy_hours": { state: "100" },
  "sensor.airsupply_12345_respiratory_events": { state: "3" },
  "sensor.airsupply_12345_leak_average": { state: "4.24" },
  "sensor.airsupply_12345_pressure_average": { state: "9.8" },
});
check("nightly stats extracts events, leak, and pressure", statsCard._nightlyStats(), [
  { key: "respiratory_events", label: "Events", value: "3" },
  { key: "leak_average", label: "Avg leak", value: "4.2 L/min" },
  { key: "pressure_average", label: "Avg press", value: "9.8 cmH₂O" },
]);
check(
  "nightly stats renders formatted values",
  statsCard._stats().includes("Events: <strong>3</strong>") &&
    statsCard._stats().includes("Avg leak: <strong>4.2 L/min</strong>") &&
    statsCard._stats().includes("Avg press: <strong>9.8 cmH₂O</strong>"),
  true,
);

const partialStatsCard = makeCard({
  "sensor.airsupply_12345_therapy_hours": { state: "100" },
  "sensor.airsupply_12345_respiratory_events": { state: "0" },
  "sensor.airsupply_12345_leak_average": { state: "unknown" },
  "sensor.airsupply_12345_pressure_average": { state: "unavailable" },
});
check("nightly stats keeps zero and skips unknown/unavailable", partialStatsCard._nightlyStats(), [
  { key: "respiratory_events", label: "Events", value: "0" },
]);

const legacyCard = makeCard({
  "sensor.airsupply_12345_therapy_hours": { state: "100" },
});
check("legacy add-on with no stats entities returns empty stats", legacyCard._nightlyStats(), []);
check("legacy add-on renders nothing extra for stats", legacyCard._stats(), "");

const liveOnCard = makeCard({
  "sensor.airsupply_12345_therapy_hours": { state: "100" },
  "binary_sensor.airsupply_12345_in_therapy": { state: "on" },
  "sensor.airsupply_12345_live_pressure": { state: "9.4" },
  "sensor.airsupply_12345_live_leak": { state: "2.1" },
});
check("live stats extracts pressure and leak when in_therapy is on", liveOnCard._liveStats(), {
  pressure: 9.4,
  leak: 2.1,
});
check("header includes live pill with pressure and leak", liveOnCard._head().includes("Live 9.4 cmH₂O · 2.1 L/min"), true);

const livePressureOnlyCard = makeCard({
  "sensor.airsupply_12345_therapy_hours": { state: "100" },
  "binary_sensor.airsupply_12345_in_therapy": { state: "on" },
  "sensor.airsupply_12345_live_pressure": { state: "9.4" },
  "sensor.airsupply_12345_live_leak": { state: "unknown" },
});
check("live stats omits non-numeric leak", livePressureOnlyCard._liveStats(), { pressure: 9.4, leak: null });
check("header includes pressure-only live pill", livePressureOnlyCard._head().includes(">Live 9.4 cmH₂O<"), true);

const liveOffCard = makeCard({
  "sensor.airsupply_12345_therapy_hours": { state: "100" },
  "binary_sensor.airsupply_12345_in_therapy": { state: "off" },
  "sensor.airsupply_12345_live_pressure": { state: "9.4" },
});
check("live stats is null when in_therapy is off", liveOffCard._liveStats(), null);
check("header omits live pill when in_therapy is off", liveOffCard._head().includes("live-pill"), false);

// --- Action button discovery & show_actions suppression ---------------------
const actionsStates = {
  "sensor.airsupply_12345_therapy_hours": { state: "100" },
  "button.airsupply_12345_read_now": { state: "unknown" },
  "button.airsupply_12345_sync_history": { state: "unknown" },
};
const actionsCard = makeCard(actionsStates);
check("discovers read_now and sync_history buttons by default", actionsCard._actions(), [
  { entityId: "button.airsupply_12345_read_now", label: "Read now" },
  { entityId: "button.airsupply_12345_sync_history", label: "Sync history" },
]);
check(
  "footer renders action buttons with data-entity",
  actionsCard._foot().includes('data-entity="button.airsupply_12345_read_now"') &&
    actionsCard._foot().includes('data-entity="button.airsupply_12345_sync_history"') &&
    !actionsCard._foot().includes("onclick"),
  true,
);

const singleActionCard = makeCard({
  "sensor.airsupply_12345_therapy_hours": { state: "100" },
  "button.airsupply_12345_read_now": { state: "unknown" },
});
check("discovers only existing button entities", singleActionCard._actions(), [
  { entityId: "button.airsupply_12345_read_now", label: "Read now" },
]);

const suppressedActionsCard = makeCard(actionsStates, { show_actions: false });
check("show_actions: false suppresses action buttons", suppressedActionsCard._actions(), []);
check("show_actions: false omits actions markup from footer", suppressedActionsCard._foot().includes("actions"), false);
check("no button entities omits actions markup from footer", legacyCard._foot().includes("actions"), false);

process.exit(failures ? 1 : 0);
