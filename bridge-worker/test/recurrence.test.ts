import assert from "node:assert/strict";
import test from "node:test";
import { generateOccurrences, matchesRecurrence, occurrenceForDate, occurrenceId, resolveLocalTime, validateSeries, type SeriesSpec } from "../src/recurrence.ts";

const base: SeriesSpec = {
  label: "Review", mode: "silent", time_local: "08:00", timezone: "America/New_York",
  start_date: "2026-01-01", recurrence: {kind: "daily"},
};

test("daily stays at local wall time across spring DST", () => {
  const rows = generateOccurrences(base, "2026-03-07", "2026-03-09");
  assert.deepEqual(rows.map(r => r.fire_at), [
    "2026-03-07T13:00:00.000Z", "2026-03-08T12:00:00.000Z", "2026-03-09T12:00:00.000Z",
  ]);
});

test("fall fold chooses earlier instant and spring gap moves forward", () => {
  assert.equal(new Date(resolveLocalTime("2026-11-01", "01:30", "America/New_York")).toISOString(), "2026-11-01T05:30:00.000Z");
  assert.equal(new Date(resolveLocalTime("2026-03-08", "02:30", "America/New_York")).toISOString(), "2026-03-08T07:30:00.000Z");
});

test("weekday, weekly multi-day, and N-week recurrences", () => {
  assert.equal(matchesRecurrence("2026-10-03", {...base, recurrence:{kind:"weekdays"}}), false);
  assert.equal(matchesRecurrence("2026-10-05", {...base, recurrence:{kind:"weekdays"}}), true);
  const weekly = {...base, recurrence:{kind:"weekly",weekdays:[1,3]}} as SeriesSpec;
  assert.deepEqual(generateOccurrences(weekly,"2026-10-05","2026-10-11").map(r=>r.local_date),["2026-10-05","2026-10-07"]);
  const everyTwo = {...base,start_date:"2026-10-05",recurrence:{kind:"every_n_weeks",interval:2,weekdays:[1,3]}} as SeriesSpec;
  assert.deepEqual(generateOccurrences(everyTwo,"2026-10-05","2026-10-25").map(r=>r.local_date),["2026-10-05","2026-10-07","2026-10-19","2026-10-21"]);
});

test("monthly and N-month rules skip missing day instead of clamping", () => {
  const monthly = {...base,recurrence:{kind:"monthly",day_of_month:31}} as SeriesSpec;
  assert.deepEqual(generateOccurrences(monthly,"2026-01-30","2026-04-01").map(r=>r.local_date),["2026-01-31","2026-03-31"]);
  const everyTwo = {...base,start_date:"2026-01-01",recurrence:{kind:"every_n_months",interval:2,day_of_month:15}} as SeriesSpec;
  assert.deepEqual(generateOccurrences(everyTwo,"2026-01-01","2026-06-01").map(r=>r.local_date),["2026-01-15","2026-03-15","2026-05-15"]);
});

test("yearly recurrence remains compact and expands only requested years", () => {
  const yearly={...base,start_date:"2026-02-28",recurrence:{kind:"yearly",month:2,day_of_month:28}} as SeriesSpec;
  assert.deepEqual(generateOccurrences(yearly,"2085-01-01","2085-12-31").map(r=>r.local_date),["2085-02-28"]);
  assert.equal(matchesRecurrence("2126-02-28",yearly),true);
  assert.equal(matchesRecurrence("2126-03-01",yearly),false);
});

test("validation rejects malformed recurrence and bounds generation", () => {
  assert.equal(validateSeries({...base,timezone:"Not/AZone"}),"invalid_timezone");
  assert.equal(validateSeries({...base,recurrence:{kind:"weekly",weekdays:[3,3]}}),"invalid_weekdays");
  assert.equal(validateSeries({...base,recurrence:{kind:"every_n_months",interval:0,day_of_month:1}}),"invalid_interval");
  assert.throws(()=>generateOccurrences(base,"2026-01-01","2028-01-01"),/invalid_generation_window/);
  assert.equal(occurrenceForDate("2026-01-02",{...base,recurrence:{kind:"weekdays"}})?.local_date,"2026-01-02");
});

test("occurrence IDs are stable per series and local date", async () => {
  const a=await occurrenceId("11111111-1111-4111-8111-111111111111","2026-10-07");
  assert.equal(a,await occurrenceId("11111111-1111-4111-8111-111111111111","2026-10-07"));
  assert.notEqual(a,await occurrenceId("11111111-1111-4111-8111-111111111111","2026-10-08"));
  assert.match(a,/^[0-9a-f]{8}-[0-9a-f]{4}-5[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/);
});
