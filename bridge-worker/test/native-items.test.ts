import test from "node:test";
import assert from "node:assert/strict";
import {mutateAlarm,validateAlarm} from "../src/ledger.ts";
import {createSeries} from "../src/series.ts";
import {sqliteEnv} from "./sqlite-d1.ts";

const future=(days=3)=>new Date(Date.now()+days*86_400_000).toISOString();

test("native Event is canonical and existing rows remain Reminders",async()=>{
  const env=sqliteEnv();
  const input={fire_at:future(),display_timezone:"America/New_York",label:"Native meeting",mode:"silent" as const,alert_policy:"none" as const,entity_kind:"event" as const,duration_minutes:60,all_day:false,notes:"Agenda",location:"Office",priority_level:2};
  assert.equal(validateAlarm(input),null);
  const created=await mutateAlarm(env,crypto.randomUUID(),null,input);
  const row=env.sqlite.prepare("SELECT entity_kind,duration_minutes,all_day,notes,location,priority_level FROM alarms WHERE alarm_id=?").get(created.alarm_id) as Record<string,unknown>;
  assert.deepEqual({...row},{entity_kind:"event",duration_minutes:60,all_day:0,notes:"Agenda",location:"Office",priority_level:2});
  await mutateAlarm(env,crypto.randomUUID(),created.alarm_id,{fire_at:future(2),display_timezone:"America/New_York",label:"Updated by legacy client",mode:"silent",alert_policy:"none"});
  const legacyUpdate=env.sqlite.prepare("SELECT entity_kind,duration_minutes,all_day,notes,location,priority_level FROM alarms WHERE alarm_id=?").get(created.alarm_id) as Record<string,unknown>;
  assert.deepEqual({...legacyUpdate},{entity_kind:"event",duration_minutes:60,all_day:0,notes:"Agenda",location:"Office",priority_level:2});
  await mutateAlarm(env,crypto.randomUUID(),null,{fire_at:future(4),display_timezone:"UTC",label:"Legacy-compatible reminder",mode:"vibrate"});
  assert.equal((env.sqlite.prepare("SELECT entity_kind FROM alarms WHERE label=?").get("Legacy-compatible reminder") as {entity_kind:string}).entity_kind,"reminder");
});

test("recurring native Events materialize with duration and provenance",async()=>{
  const env=sqliteEnv();const start=new Date(Date.now()+86_400_000).toISOString().slice(0,10);
  const result=await createSeries(env,crypto.randomUUID(),{label:"Native class",mode:"silent",alert_policy:"none",entity_kind:"event",duration_minutes:90,all_day:false,time_local:"14:00",timezone:"America/New_York",start_date:start,recurrence:{kind:"daily"}});
  const rows=env.sqlite.prepare("SELECT DISTINCT entity_kind,duration_minutes FROM alarms WHERE series_id=?").all(result.series_id) as Array<Record<string,unknown>>;
  assert.deepEqual(rows.map(row=>({...row})),[{entity_kind:"event",duration_minutes:90}]);
});

test("invalid Event duration is rejected",()=>{
  assert.equal(validateAlarm({fire_at:future(),display_timezone:"UTC",label:"Bad event",mode:"silent",entity_kind:"event",duration_minutes:0}),"event_requires_duration");
});
