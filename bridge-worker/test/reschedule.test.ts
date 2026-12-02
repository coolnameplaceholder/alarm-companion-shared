import assert from "node:assert/strict";
import test from "node:test";
import { sqliteEnv } from "./sqlite-d1.ts";
import { mutateAlarm } from "../src/ledger.ts";
import { createSeries, materializeSeries } from "../src/series.ts";
import { rescheduleAlarm } from "../src/reschedule.ts";
import type { SeriesSpec } from "../src/recurrence.ts";

const uuid=()=>crypto.randomUUID();
const baseNow=Date.parse("2026-10-01T12:00:00Z");

test("one-time device reschedule preserves identity, increments revision, and is idempotent",async()=>{
  const env=sqliteEnv();const alarm=await mutateAlarm(env,uuid(),null,{fire_at:"2026-10-02T12:00:00Z",display_timezone:"America/New_York",label:"One",mode:"silent"});
  const request=uuid();const changed=await rescheduleAlarm(env,{request_id:request,alarm_id:alarm.alarm_id,target_local_date:"2026-11-01",target_time_local:"09:00",timezone:"America/New_York"},baseNow);
  assert.equal(changed.desired.alarm_id,alarm.alarm_id);assert.equal(changed.desired.revision,2);
  assert.equal(changed.desired.fire_at,"2026-11-01T14:00:00.000Z");
  const retry=await rescheduleAlarm(env,{request_id:request,alarm_id:alarm.alarm_id,target_local_date:"2026-11-01",target_time_local:"09:00",timezone:"America/New_York"},baseNow);
  assert.equal(retry.duplicate,true);assert.equal(retry.desired.revision,2);
  env.sqlite.close();
});

test("one-time reminder can be rescheduled directly decades ahead without traversing intervening years",async()=>{
  const env=sqliteEnv();const alarm=await mutateAlarm(env,uuid(),null,{fire_at:"2026-10-02T12:00:00Z",display_timezone:"America/New_York",label:"Future",mode:"silent",alert_policy:"none"});
  const changed=await rescheduleAlarm(env,{request_id:uuid(),alarm_id:alarm.alarm_id,target_local_date:"2085-03-17",target_time_local:"09:00",timezone:"America/New_York"},baseNow);
  assert.equal(changed.desired.fire_at,"2085-03-17T13:00:00.000Z");
  assert.equal(env.sqlite.prepare("SELECT COUNT(*) AS n FROM alarms").get()?.n,1);
  env.sqlite.close();
});

test("firing recurring occurrence moves alone while series and next occurrence remain intact",async()=>{
  const env=sqliteEnv();const spec:SeriesSpec={label:"Daily",mode:"silent",time_local:"08:00",timezone:"America/New_York",start_date:"2026-10-01",recurrence:{kind:"daily"}};
  const series=await createSeries(env,uuid(),spec,baseNow);
  const row=env.sqlite.prepare("SELECT alarm_id FROM alarms WHERE series_id=? AND occurrence_local_date='2026-10-02'").get(series.series_id)!;
  const now=Date.parse("2026-10-02T13:00:00Z");
  const changed=await rescheduleAlarm(env,{request_id:uuid(),alarm_id:String(row.alarm_id),target_local_date:"2026-10-05",target_time_local:"09:30",timezone:"America/New_York"},now);
  assert.equal(changed.desired.fire_at,"2026-10-05T13:30:00.000Z");
  const exception=env.sqlite.prepare("SELECT override_json FROM occurrence_exceptions WHERE series_id=? AND local_date='2026-10-02'").get(series.series_id)!;
  assert.equal(JSON.parse(String(exception.override_json)).date_local,"2026-10-05");
  assert.equal(JSON.parse(String(env.sqlite.prepare("SELECT spec_json FROM series_rules WHERE series_id=? AND revision=1").get(series.series_id)!.spec_json)).time_local,"08:00");
  assert.ok(env.sqlite.prepare("SELECT alarm_id FROM alarms WHERE series_id=? AND occurrence_local_date='2026-10-03'").get(series.series_id));
  // Advancing the materialization window may add a tail occurrence, but it must
  // never revert the moved occurrence or mutate the following normal one.
  await materializeSeries(env,series.series_id,now);
  assert.equal(env.sqlite.prepare("SELECT fire_at FROM alarms WHERE alarm_id=?").get(String(row.alarm_id))?.fire_at,"2026-10-05T13:30:00.000Z");
  assert.equal(env.sqlite.prepare("SELECT fire_at FROM alarms WHERE series_id=? AND occurrence_local_date='2026-10-03'").get(series.series_id)?.fire_at,"2026-10-03T12:00:00.000Z");
  env.sqlite.close();
});
