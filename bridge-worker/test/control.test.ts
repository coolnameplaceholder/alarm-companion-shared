import assert from "node:assert/strict";
import test from "node:test";
import {sqliteEnv} from "./sqlite-d1.ts";
import {mutateAlarm} from "../src/ledger.ts";
import {cancelFromControl,createCalendarAlert,createCalendarSeriesAlert,setAlertPolicy,setPriority,renameItem} from "../src/control.ts";
import {createSeries,overrideOccurrence,materializeSeries} from "../src/series.ts";
import type {SeriesSpec} from "../src/recurrence.ts";
import {deviceRoute} from "../src/device.ts";

const now=Date.parse("2026-10-01T12:00:00Z");
const uuid=()=>crypto.randomUUID();

test("title route requires body-bound device authentication and rejects nonce replay",async()=>{
  const env=sqliteEnv();const created=await mutateAlarm(env,uuid(),null,{fire_at:new Date(Date.now()+86_400_000).toISOString(),display_timezone:"UTC",label:"Original",mode:"silent"});
  const url="https://example.test/v1/device/title";
  const body=JSON.stringify({version:"1",request_id:uuid(),alarm_id:created.alarm_id,label:"Renamed",expected_revision:1});
  assert.equal((await deviceRoute(new Request(url,{method:"POST",body}),env))?.status,401);
  const secret=crypto.getRandomValues(new Uint8Array(32)),keyId=uuid();
  await env.ALARM_DB.prepare("INSERT INTO devices(key_id,secret_b64,created_at) VALUES(?,?,?)").bind(keyId,btoa(String.fromCharCode(...secret)),Math.floor(Date.now()/1000)).run();
  const timestamp=Math.floor(Date.now()/1000).toString(),nonce=uuid();
  const hex=(bytes:ArrayBuffer)=>Array.from(new Uint8Array(bytes),b=>b.toString(16).padStart(2,"0")).join("");
  const hash=hex(await crypto.subtle.digest("SHA-256",new TextEncoder().encode(body)));
  const key=await crypto.subtle.importKey("raw",secret,{name:"HMAC",hash:"SHA-256"},false,["sign"]);
  const signature=hex(await crypto.subtle.sign("HMAC",key,new TextEncoder().encode(["alarm-auth-v1","POST","/v1/device/title",keyId,timestamp,nonce,hash].join("\n"))));
  const headers={"X-Alarm-Auth-Version":"1","X-Alarm-Key-Id":keyId,"X-Alarm-Timestamp":timestamp,"X-Alarm-Nonce":nonce,"X-Alarm-Signature":signature};
  assert.equal((await deviceRoute(new Request(url,{method:"POST",headers,body:body.replace("Renamed","Tampered")}),env))?.status,401);
  assert.equal((await deviceRoute(new Request(url,{method:"POST",headers,body}),env))?.status,200);
  assert.equal((await deviceRoute(new Request(url,{method:"POST",headers,body}),env))?.status,401);
  assert.equal(env.sqlite.prepare("SELECT label,revision FROM alarms WHERE alarm_id=?").get(created.alarm_id)?.label,"Renamed");
  env.sqlite.close();
});

test("rename preserves schedule, rejects stale edits, and replays without advancing twice",async()=>{
  const env=sqliteEnv();const created=await mutateAlarm(env,uuid(),null,{fire_at:"2026-10-03T14:00:00Z",display_timezone:"UTC",label:"Before",mode:"silent"});
  const request=uuid();const result=await renameItem(env,request,created.alarm_id,"After",1,now);
  assert.equal(result.desired?.label,"After");assert.equal(result.desired?.revision,2);
  assert.equal(result.desired?.fire_at_epoch_ms,Date.parse("2026-10-03T14:00:00Z"));
  assert.equal(result.desired?.alert_policy,"legacy_silent");
  assert.equal((await renameItem(env,request,created.alarm_id,"After",1,now)).duplicate,true);
  await assert.rejects(renameItem(env,uuid(),created.alarm_id,"Stale",1,now),/revision_conflict/);
  await assert.rejects(renameItem(env,request,created.alarm_id,"Different",1,now),/request_id_reused/);
  env.sqlite.prepare("UPDATE alarms SET snoozed_until='2026-10-04T10:00:00Z' WHERE alarm_id=?").run(created.alarm_id);
  await assert.rejects(renameItem(env,uuid(),created.alarm_id,"Unsafe",2,now),/future_inactive/);
  env.sqlite.prepare("UPDATE alarms SET snoozed_until=NULL,canceled=1 WHERE alarm_id=?").run(created.alarm_id);
  await assert.rejects(renameItem(env,uuid(),created.alarm_id,"Unsafe",2,now),/future_inactive/);
  env.sqlite.close();
});

test("occurrence rename preserves previous time override and leaves series unchanged",async()=>{
  const env=sqliteEnv();const created=await createSeries(env,uuid(),{label:"Series",mode:"silent",time_local:"09:00",timezone:"UTC",start_date:"2026-10-01",recurrence:{kind:"daily"}},now);
  const row=env.sqlite.prepare("SELECT alarm_id FROM alarms WHERE series_id=? AND occurrence_local_date='2026-10-04'").get(created.series_id) as {alarm_id:string};
  await overrideOccurrence(env,uuid(),row.alarm_id,{time_local:"14:30"},now);
  const revision=Number(env.sqlite.prepare("SELECT revision FROM alarms WHERE alarm_id=?").get(row.alarm_id)?.revision);
  await renameItem(env,uuid(),row.alarm_id,"Only this one",revision,now);
  await materializeSeries(env,created.series_id,now);
  const changed=env.sqlite.prepare("SELECT label,fire_at_epoch_ms FROM alarms WHERE alarm_id=?").get(row.alarm_id);
  assert.equal(changed?.label,"Only this one");assert.equal(changed?.fire_at_epoch_ms,Date.parse("2026-10-04T14:30:00Z"));
  assert.equal(env.sqlite.prepare("SELECT label FROM alarms WHERE series_id=? AND occurrence_local_date='2026-10-05'").get(created.series_id)?.label,"Series");
  env.sqlite.close();
});

test("NONE retains canonical item, advances revision, and preserves legacy silent compatibility",async()=>{
  const env=sqliteEnv();const created=await mutateAlarm(env,uuid(),null,{fire_at:"2026-10-03T14:00:00Z",display_timezone:"America/New_York",label:"Visible only",mode:"loud"});
  const request=uuid();const changed=await setAlertPolicy(env,request,created.alarm_id,"none","this_occurrence",now);
  assert.equal(changed.desired?.alert_policy,"none");
  assert.equal(changed.desired?.mode,"silent");
  assert.equal(changed.desired?.canceled,false);
  assert.equal(changed.desired?.revision,2);
  assert.equal((await setAlertPolicy(env,request,created.alarm_id,"none","this_occurrence",now)).duplicate,true);
  env.sqlite.close();
});

test("legacy loud, vibrate, and silent migrate without reinterpreting silent as NONE",async()=>{
  const env=sqliteEnv();
  for(const [label,mode] of [["l","loud"],["v","vibrate"],["s","silent"]] as const)
    await mutateAlarm(env,uuid(),null,{fire_at:`2026-10-0${label==="l"?3:label==="v"?4:5}T14:00:00Z`,display_timezone:"UTC",label,mode});
  const rows=env.sqlite.prepare("SELECT mode,alert_policy,priority_level FROM alarms ORDER BY label").all() as Array<{mode:string;alert_policy:string;priority_level:number}>;
  assert.deepEqual(rows.map(row=>[row.mode,row.alert_policy,row.priority_level]),[["loud","urgent",1],["silent","legacy_silent",1],["vibrate","vibrate",1]]);
  env.sqlite.close();
});

test("priority persists independently from delivery and scopes recurring mutations",async()=>{
  const env=sqliteEnv();
  const one=await mutateAlarm(env,uuid(),null,{fire_at:"2026-10-03T14:00:00Z",display_timezone:"UTC",label:"Independent",mode:"loud",priority_level:2});
  await setPriority(env,uuid(),one.alarm_id,2,"this_occurrence",now);
  const oneRow=env.sqlite.prepare("SELECT mode,alert_policy,priority_level FROM alarms WHERE alarm_id=?").get(one.alarm_id) as Record<string,unknown>;
  assert.deepEqual({...oneRow},{mode:"loud",alert_policy:"urgent",priority_level:2});

  const series=await createSeries(env,uuid(),{label:"Priority series",mode:"vibrate",priority_level:2,time_local:"09:00",timezone:"UTC",start_date:"2026-10-01",recurrence:{kind:"daily"}},now);
  const selected=env.sqlite.prepare("SELECT alarm_id FROM alarms WHERE series_id=? AND occurrence_local_date='2026-10-04'").get(series.series_id) as {alarm_id:string};
  await setPriority(env,uuid(),selected.alarm_id,2,"this_occurrence",now);
  assert.equal(env.sqlite.prepare("SELECT priority_level FROM alarms WHERE alarm_id=?").get(selected.alarm_id)?.priority_level,2);
  assert.equal(env.sqlite.prepare("SELECT priority_level FROM alarms WHERE series_id=? AND occurrence_local_date='2026-10-05'").get(series.series_id)?.priority_level,2);
  const boundary=env.sqlite.prepare("SELECT alarm_id FROM alarms WHERE series_id=? AND occurrence_local_date='2026-10-06'").get(series.series_id) as {alarm_id:string};
  await setPriority(env,uuid(),boundary.alarm_id,2,"this_and_following",now);
  assert.equal(env.sqlite.prepare("SELECT priority_level FROM alarms WHERE series_id=? AND occurrence_local_date='2026-10-05'").get(series.series_id)?.priority_level,2);
  assert.equal(env.sqlite.prepare("SELECT priority_level FROM alarms WHERE series_id=? AND occurrence_local_date='2026-10-07'").get(series.series_id)?.priority_level,2);
  env.sqlite.close();
});

test("recurring policy scope changes only one occurrence or a future rule boundary",async()=>{
  const env=sqliteEnv();const spec:SeriesSpec={label:"Daily",mode:"loud",alert_policy:"urgent",time_local:"09:00",timezone:"America/New_York",start_date:"2026-10-01",recurrence:{kind:"daily"}};
  const series=await createSeries(env,uuid(),spec,now);
  const first=env.sqlite.prepare("SELECT alarm_id FROM alarms WHERE series_id=? AND occurrence_local_date='2026-10-03'").get(series.series_id) as {alarm_id:string};
  await setAlertPolicy(env,uuid(),first.alarm_id,"gentle","this_occurrence",now);
  assert.equal(env.sqlite.prepare("SELECT alert_policy FROM alarms WHERE alarm_id=?").get(first.alarm_id)?.alert_policy,"gentle");
  assert.equal(env.sqlite.prepare("SELECT alert_policy FROM alarms WHERE series_id=? AND occurrence_local_date='2026-10-04'").get(series.series_id)?.alert_policy,"urgent");
  const boundary=env.sqlite.prepare("SELECT alarm_id FROM alarms WHERE series_id=? AND occurrence_local_date='2026-10-05'").get(series.series_id) as {alarm_id:string};
  await setAlertPolicy(env,uuid(),boundary.alarm_id,"vibrate","this_and_following",now);
  assert.equal(env.sqlite.prepare("SELECT alert_policy FROM alarms WHERE series_id=? AND occurrence_local_date='2026-10-04'").get(series.series_id)?.alert_policy,"urgent");
  assert.equal(env.sqlite.prepare("SELECT alert_policy FROM alarms WHERE series_id=? AND occurrence_local_date='2026-10-06'").get(series.series_id)?.alert_policy,"vibrate");
  env.sqlite.close();
});

test("recurring cancel scope preserves history and terminates selected and later occurrences",async()=>{
  const env=sqliteEnv();const spec:SeriesSpec={label:"Daily",mode:"vibrate",time_local:"09:00",timezone:"UTC",start_date:"2026-10-01",recurrence:{kind:"daily"}};
  const series=await createSeries(env,uuid(),spec,now);
  const selected=env.sqlite.prepare("SELECT alarm_id FROM alarms WHERE series_id=? AND occurrence_local_date='2026-10-05'").get(series.series_id) as {alarm_id:string};
  const result=await cancelFromControl(env,uuid(),selected.alarm_id,"this_and_following",now);
  assert.equal(result.alarm_id,selected.alarm_id);
  assert.equal(env.sqlite.prepare("SELECT canceled FROM alarms WHERE series_id=? AND occurrence_local_date='2026-10-04'").get(series.series_id)?.canceled,0);
  assert.equal(env.sqlite.prepare("SELECT COUNT(*) AS n FROM alarms WHERE series_id=? AND occurrence_local_date>='2026-10-05' AND canceled=0").get(series.series_id)?.n,0);
  assert.equal(env.sqlite.prepare("SELECT terminate_from_date FROM alarm_series WHERE series_id=?").get(series.series_id)?.terminate_from_date,"2026-10-05");
  env.sqlite.close();
});

test("Calendar alert linkage is stable, idempotent, and never title-derived",async()=>{
  const env=sqliteEnv();const request=uuid();const input={request_id:request,calendar_event_id:"9981",calendar_instance_start_ms:Date.parse("2026-10-03T15:00:00Z"),calendar_lead_minutes:30,fire_at:"2026-10-03T14:30:00Z",display_timezone:"America/New_York",label:"Appointment",alert_policy:"gentle" as const};
  const first=await createCalendarAlert(env,input,now);const duplicate=await createCalendarAlert(env,input,now);
  assert.equal(duplicate.duplicate,true);assert.equal(duplicate.desired?.alarm_id,first.desired?.alarm_id);
  const row=env.sqlite.prepare("SELECT calendar_event_id,calendar_instance_start_ms,calendar_lead_minutes,calendar_link_mode FROM alarms WHERE alarm_id=?").get(String(first.desired?.alarm_id)) as Record<string,unknown>;
  assert.equal(row.calendar_event_id,"9981");assert.equal(row.calendar_instance_start_ms,input.calendar_instance_start_ms);
  assert.equal(row.calendar_lead_minutes,30);assert.equal(row.calendar_link_mode,"follow_event");
  env.sqlite.close();
});

test("recurring Calendar alert materializes stable linked occurrences with lead time",async()=>{
  const env=sqliteEnv();const instance=Date.parse("2026-10-03T15:00:00Z");
  const spec:SeriesSpec={label:"Calendar series",mode:"loud",alert_policy:"gentle",time_local:"10:30",timezone:"America/New_York",start_date:"2026-10-03",recurrence:{kind:"daily"}};
  const request=uuid();const created=await createCalendarSeriesAlert(env,{request_id:request,calendar_event_id:"series-77",calendar_instance_start_ms:instance,calendar_lead_minutes:30,spec},now);
  const selected=env.sqlite.prepare("SELECT calendar_event_id,calendar_instance_start_ms,calendar_lead_minutes,alert_policy FROM alarms WHERE alarm_id=?").get(String(created.desired?.alarm_id)) as Record<string,unknown>;
  assert.equal(selected.calendar_event_id,"series-77");assert.equal(selected.calendar_instance_start_ms,instance);
  assert.equal(selected.calendar_lead_minutes,30);assert.equal(selected.alert_policy,"gentle");
  const duplicate=await createCalendarSeriesAlert(env,{request_id:request,calendar_event_id:"series-77",calendar_instance_start_ms:instance,calendar_lead_minutes:30,spec},now);
  assert.equal(duplicate.duplicate,true);assert.equal(duplicate.desired?.alarm_id,created.desired?.alarm_id);
  env.sqlite.close();
});
