import assert from "node:assert/strict";
import test from "node:test";
import { sqliteEnv } from "./sqlite-d1.ts";
import { createSeries, disableSeries, ensureSeriesOccurrence, expandSeriesWindow, materializeSeries, overrideOccurrence, skipOccurrence, terminateSeriesFrom, updateSeries } from "../src/series.ts";
import { setAlertPolicy, splitSeriesForReschedule } from "../src/control.ts";
import { getAgenda, getDashboard } from "../src/agenda.ts";
import type { SeriesSpec } from "../src/recurrence.ts";

const now=Date.parse("2026-10-01T12:00:00Z");
const uuid=()=>crypto.randomUUID();
const spec:SeriesSpec={label:"Review",mode:"silent",time_local:"08:00",timezone:"America/New_York",start_date:"2026-10-01",recurrence:{kind:"daily"}};

test("production migration preserves existing one-time data and materializes series idempotently",async()=>{
  const env=sqliteEnv();
  env.sqlite.prepare("INSERT INTO alarms(alarm_id,revision,fire_at,fire_at_epoch_ms,display_timezone,label,mode,created_at,updated_at) VALUES(?,1,?,?,?,?,?,?,?)")
    .run(uuid(),"2026-10-03T12:00:00Z",Date.parse("2026-10-03T12:00:00Z"),"America/New_York","Legacy","loud","2026-10-01T00:00:00Z","2026-10-01T00:00:00Z");
  const request=uuid();const made=await createSeries(env,request,spec,now);
  assert.equal(made.materialized,90);
  assert.equal((await createSeries(env,request,spec,now)).duplicate,true);
  assert.equal((await materializeSeries(env,made.series_id,now)).changed,0);
  assert.equal(env.sqlite.prepare("SELECT COUNT(*) AS n FROM alarms WHERE series_id=?").get(made.series_id)?.n,90);
  assert.equal(env.sqlite.prepare("SELECT label FROM alarms WHERE series_id IS NULL").get()?.label,"Legacy");
  const agenda=await getAgenda(env,"2026-10-02T00:00:00Z","2026-10-04T00:00:00Z",100,now);
  assert.ok(agenda.items.some(i=>i.kind==="one_time"));
  assert.ok(agenda.items.some(i=>i.kind==="recurring"&&i.status==="PENDING_SYNC"));
  env.sqlite.close();
});

test("future series edit, one-off override/skip, and disable keep stable IDs and monotonic revisions",async()=>{
  const env=sqliteEnv();const made=await createSeries(env,uuid(),spec,now);
  const before=env.sqlite.prepare("SELECT alarm_id,revision FROM alarms WHERE series_id=? AND occurrence_local_date='2026-10-07'").get(made.series_id)!;
  const changed=await updateSeries(env,uuid(),made.series_id,{...spec,time_local:"09:00",recurrence:{kind:"weekdays"}},"2026-10-05",now);
  assert.equal(changed.revision,2);
  assert.equal(env.sqlite.prepare("SELECT alarm_id FROM alarms WHERE series_id=? AND occurrence_local_date='2026-10-07'").get(made.series_id)?.alarm_id,before.alarm_id);
  const saturday=env.sqlite.prepare("SELECT canceled FROM alarms WHERE series_id=? AND occurrence_local_date='2026-10-10'").get(made.series_id);
  assert.equal(saturday?.canceled,1);
  const override=await overrideOccurrence(env,uuid(),String(before.alarm_id),{time_local:"10:30"},now);
  assert.ok(override.revision>Number(before.revision));
  const skip=await skipOccurrence(env,uuid(),String(before.alarm_id),now);
  assert.equal(skip.revision,override.revision+1);
  assert.equal(env.sqlite.prepare("SELECT skipped,canceled FROM alarms WHERE alarm_id=?").get(before.alarm_id)?.skipped,1);
  const disabled=await disableSeries(env,uuid(),made.series_id,now);
  assert.ok(disabled.canceled>0);
  assert.equal(env.sqlite.prepare("SELECT COUNT(*) AS n FROM alarms WHERE series_id=? AND fire_at_epoch_ms>? AND canceled=0").get(made.series_id,now)?.n,0);
  env.sqlite.close();
});

test("agenda status and dashboard count only live upcoming alarms",async()=>{
  const env=sqliteEnv();const made=await createSeries(env,uuid(),spec,now);
  const alarm=env.sqlite.prepare("SELECT alarm_id,revision,fire_at FROM alarms WHERE series_id=? AND occurrence_local_date='2026-10-02'").get(made.series_id)!;
  env.sqlite.prepare("INSERT INTO alarm_history(alarm_id,revision,state,observed_at) VALUES(?,?,'armed',?)").run(alarm.alarm_id,alarm.revision,"2026-10-01T12:05:00Z");
  const agenda=await getAgenda(env,"2026-10-02T00:00:00Z","2026-10-03T00:00:00Z",20,Date.parse("2026-10-01T12:10:00Z"));
  assert.equal(agenda.items[0]?.status,"ARMED");
  assert.equal(agenda.items[0]?.phone_armed_current_revision,true);
  const dashboard=await getDashboard(env,now);
  assert.ok(dashboard.counts.armed>=1);
  env.sqlite.close();
});

test("later server bookkeeping cannot turn a current phone ARMED acknowledgement into pending sync",async()=>{
  const env=sqliteEnv();const made=await createSeries(env,uuid(),spec,now);
  const alarm=env.sqlite.prepare("SELECT alarm_id,revision FROM alarms WHERE series_id=? AND occurrence_local_date='2026-10-02'").get(made.series_id)!;
  env.sqlite.prepare("INSERT INTO alarm_history(alarm_id,revision,state,observed_at,acknowledgement_id) VALUES(?,?,'armed',?,?)")
    .run(alarm.alarm_id,alarm.revision,"2026-10-01T12:05:00Z",uuid());
  env.sqlite.prepare("INSERT INTO alarm_history(alarm_id,revision,state,observed_at,detail) VALUES(?,?,'received',?,?)")
    .run(alarm.alarm_id,alarm.revision,"2026-10-01T12:05:01Z","device reschedule accepted; exact re-arm pending");
  const agenda=await getAgenda(env,"2026-10-02T00:00:00Z","2026-10-03T00:00:00Z",20,Date.parse("2026-10-01T12:10:00Z"));
  const item=agenda.items.find(i=>i.occurrence_id===alarm.alarm_id);
  assert.equal(item?.status,"ARMED");
  assert.equal(item?.phone_armed_current_revision,true);
  assert.equal(item?.latest_phone_acknowledged_revision,alarm.revision);
  env.sqlite.close();
});

test("snooze remains visible after an armed confirmation and a newer revision clears it",async()=>{
  const env=sqliteEnv();const made=await createSeries(env,uuid(),spec,now);
  const alarm=env.sqlite.prepare("SELECT alarm_id,revision FROM alarms WHERE series_id=? AND occurrence_local_date='2026-10-02'").get(made.series_id)!;
  const until="2026-10-02T12:20:00Z";
  env.sqlite.prepare("UPDATE alarms SET snoozed_until=?,snooze_count=2 WHERE alarm_id=?").run(until,alarm.alarm_id);
  env.sqlite.prepare("INSERT INTO alarm_history(alarm_id,revision,state,observed_at,snoozed_until,snooze_count) VALUES(?,?,'snoozed',?,?,2)")
    .run(alarm.alarm_id,alarm.revision,"2026-10-02T12:10:00Z",until);
  env.sqlite.prepare("INSERT INTO alarm_history(alarm_id,revision,state,observed_at) VALUES(?,?,'armed',?)")
    .run(alarm.alarm_id,alarm.revision,"2026-10-02T12:11:00Z");
  const snoozed=await getAgenda(env,"2026-10-02T00:00:00Z","2026-10-03T00:00:00Z",20,Date.parse("2026-10-02T12:12:00Z"));
  assert.equal(snoozed.items[0]?.status,"SNOOZED");
  assert.equal(snoozed.items[0]?.effective_time,until);
  assert.equal(snoozed.items[0]?.snooze_count,2);
  await overrideOccurrence(env,uuid(),String(alarm.alarm_id),{time_local:"10:30"},now);
  assert.equal(env.sqlite.prepare("SELECT snoozed_until FROM alarms WHERE alarm_id=?").get(alarm.alarm_id)?.snoozed_until,null);
  env.sqlite.close();
});

test("far-future window expands recurrence without eager materialization",async()=>{
  const env=sqliteEnv();
  const far:SeriesSpec={label:"Century review",mode:"silent",alert_policy:"none",time_local:"09:00",timezone:"America/New_York",start_date:"2026-11-17",recurrence:{kind:"yearly",month:11,day_of_month:17}};
  const made=await createSeries(env,uuid(),far,now);
  const before=Number(env.sqlite.prepare("SELECT COUNT(*) AS n FROM alarms WHERE series_id=? AND occurrence_local_date LIKE '2126-%'").get(made.series_id)?.n);
  const rows=await expandSeriesWindow(env,Date.parse("2126-11-01T00:00:00Z"),Date.parse("2126-12-01T00:00:00Z"));
  assert.equal(rows.length,1);assert.equal(rows[0]?.occurrence_local_date,"2126-11-17");assert.equal(rows[0]?.virtual_occurrence,true);
  const after=Number(env.sqlite.prepare("SELECT COUNT(*) AS n FROM alarms WHERE series_id=? AND occurrence_local_date LIKE '2126-%'").get(made.series_id)?.n);
  assert.equal(before,0);assert.equal(after,0);
  env.sqlite.close();
});

test("bounded far-future query does not traverse intermediate years",async()=>{
  const env=sqliteEnv();
  const far:SeriesSpec={label:"Monthly future",mode:"silent",time_local:"12:00",timezone:"UTC",start_date:"2026-01-01",recurrence:{kind:"monthly",day_of_month:15}};
  await createSeries(env,uuid(),far,now);
  const rows=await expandSeriesWindow(env,Date.parse("2085-03-01T00:00:00Z"),Date.parse("2085-04-01T00:00:00Z"));
  assert.deepEqual(rows.map(row=>row.occurrence_local_date),["2085-03-15"]);
  assert.equal(env.sqlite.prepare("SELECT COUNT(*) AS n FROM alarms WHERE occurrence_local_date BETWEEN '2027-01-01' AND '2085-02-28'").get()?.n,0);
  env.sqlite.close();
});

test("explicit far-future occurrence mutations do not materialize the intervening years",async()=>{
  const env=sqliteEnv();
  const far:SeriesSpec={label:"Annual future",mode:"silent",alert_policy:"none",time_local:"09:00",timezone:"America/New_York",start_date:"2026-11-17",recurrence:{kind:"yearly",month:11,day_of_month:17}};
  const made=await createSeries(env,uuid(),far,now);
  const selected=await ensureSeriesOccurrence(env,made.series_id,"2085-11-17",now);
  const later=await ensureSeriesOccurrence(env,made.series_id,"2086-11-17",now);
  const policy=await setAlertPolicy(env,uuid(),selected.alarm_id,"vibrate","this_and_following",now);
  assert.equal(policy.desired.alert_policy,"vibrate");
  assert.equal(env.sqlite.prepare("SELECT alert_policy FROM alarms WHERE alarm_id=?").get(later.alarm_id)?.alert_policy,"vibrate");
  assert.equal(env.sqlite.prepare("SELECT COUNT(*) AS n FROM alarms WHERE series_id=? AND occurrence_local_date BETWEEN '2027-01-01' AND '2085-11-16'").get(made.series_id)?.n,0);
  await terminateSeriesFrom(env,uuid(),made.series_id,"2085-11-17",now);
  assert.equal(env.sqlite.prepare("SELECT canceled FROM alarms WHERE alarm_id=?").get(selected.alarm_id)?.canceled,1);
  env.sqlite.close();
});

test("far-future series split cancels explicit old occurrence and creates only the new boundary",async()=>{
  const env=sqliteEnv();
  const far:SeriesSpec={label:"Annual split",mode:"silent",alert_policy:"none",time_local:"09:00",timezone:"America/New_York",start_date:"2026-11-17",recurrence:{kind:"yearly",month:11,day_of_month:17}};
  const made=await createSeries(env,uuid(),far,now);const selected=await ensureSeriesOccurrence(env,made.series_id,"2085-11-17",now);
  const changed=await splitSeriesForReschedule(env,{request_id:uuid(),alarm_id:selected.alarm_id,target_local_date:"2085-11-18",target_time_local:"10:00",timezone:"America/New_York"},now);
  assert.equal(env.sqlite.prepare("SELECT canceled FROM alarms WHERE alarm_id=?").get(selected.alarm_id)?.canceled,1);
  assert.equal(changed.desired?.metadata.occurrence_local_date,"2085-11-18");
  assert.equal(env.sqlite.prepare("SELECT COUNT(*) AS n FROM alarms WHERE occurrence_local_date BETWEEN '2027-01-01' AND '2085-11-16'").get()?.n,0);
  env.sqlite.close();
});
