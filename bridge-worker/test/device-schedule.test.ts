import assert from "node:assert/strict";
import test from "node:test";
import { deviceRoute } from "../src/device.ts";
import { mutateAlarm } from "../src/ledger.ts";
import { createSeries, ensureSeriesOccurrence } from "../src/series.ts";
import { sqliteEnv } from "./sqlite-d1.ts";

const encoder=new TextEncoder();
async function signedRequest(env:ReturnType<typeof sqliteEnv>,url:string,secret:Uint8Array,keyId:string){
  let binary="";for(const byte of secret)binary+=String.fromCharCode(byte);
  await env.ALARM_DB.prepare("INSERT INTO devices(key_id,secret_b64,created_at) VALUES(?,?,?)").bind(keyId,btoa(binary),Math.floor(Date.now()/1000)).run();
  const timestamp=Math.floor(Date.now()/1000).toString();const nonce=crypto.randomUUID();const body="";const parsed=new URL(url);
  const digest=await crypto.subtle.digest("SHA-256",encoder.encode(body));
  const bodyHash=Array.from(new Uint8Array(digest),b=>b.toString(16).padStart(2,"0")).join("");
  const canonical=["alarm-auth-v1","GET",parsed.pathname+parsed.search,keyId,timestamp,nonce,bodyHash].join("\n");
  const key=await crypto.subtle.importKey("raw",Uint8Array.from(secret).buffer,{name:"HMAC",hash:"SHA-256"},false,["sign"]);
  const signature=Array.from(new Uint8Array(await crypto.subtle.sign("HMAC",key,encoder.encode(canonical))),b=>b.toString(16).padStart(2,"0")).join("");
  return new Request(url,{headers:{"X-Alarm-Auth-Version":"1","X-Alarm-Key-Id":keyId,"X-Alarm-Timestamp":timestamp,"X-Alarm-Nonce":nonce,"X-Alarm-Signature":signature}});
}

test("authenticated schedule context reads canonical alarms without changing desired-state arming horizon",async()=>{
  const env=sqliteEnv();const now=Date.now();const fireAt=new Date(now+45*86_400_000).toISOString();
  const alarm=await mutateAlarm(env,crypto.randomUUID(),null,{fire_at:fireAt,display_timezone:"America/New_York",label:"Beyond phone arming horizon",mode:"silent"});
  const from=encodeURIComponent(new Date(now+44*86_400_000).toISOString());const to=encodeURIComponent(new Date(now+46*86_400_000).toISOString());
  const request=await signedRequest(env,`https://example.test/v1/device/schedule?from=${from}&to=${to}`,crypto.getRandomValues(new Uint8Array(32)),crypto.randomUUID());
  const response=await deviceRoute(request,env);assert.equal(response?.status,200);
  const body=await response!.json() as {desired:Array<{alarm_id:string;label:string}>};
  assert.deepEqual(body.desired.map(item=>item.alarm_id),[alarm.alarm_id]);
  assert.equal(body.desired[0]?.label,"Beyond phone arming horizon");
  env.sqlite.close();
});

test("authenticated schedule search includes compact note title",async()=>{
  const env=sqliteEnv();const fireAt=new Date(Date.now()+86_400_000).toISOString();
  const alarm=await mutateAlarm(env,crypto.randomUUID(),null,{fire_at:fireAt,display_timezone:"UTC",label:"Unrelated",mode:"vibrate",note_title:"Quasar heading",notes_preview:"title"});
  const request=await signedRequest(env,"https://example.test/v1/device/search?q=Quasar",crypto.getRandomValues(new Uint8Array(32)),crypto.randomUUID());
  const response=await deviceRoute(request,env);assert.equal(response?.status,200);
  const body=await response!.json() as {desired:Array<{alarm_id:string;metadata:Record<string,string>}>};
  assert.deepEqual(body.desired.map(item=>item.alarm_id),[alarm.alarm_id]);
  assert.equal(body.desired[0]?.metadata.note_title,"Quasar heading");env.sqlite.close();
});

test("schedule and search retain dismissed past one-time and recurring rows without changing lifecycle state",async()=>{
  const env=sqliteEnv();const now=Date.parse("2026-10-01T12:00:00.000Z");const yesterday=new Date(now-86_400_000);const date=yesterday.toISOString().slice(0,10);
  const oneTime=await mutateAlarm(env,crypto.randomUUID(),null,{fire_at:yesterday.toISOString(),display_timezone:"UTC",label:"Retained dismissed history",mode:"vibrate"});
  const series=await createSeries(env,crypto.randomUUID(),{label:"Retained dismissed recurrence",mode:"vibrate",time_local:"10:00",timezone:"UTC",start_date:date,recurrence:{kind:"daily"}},now);
  await ensureSeriesOccurrence(env,series.series_id,date,now);
  const occurrence=env.sqlite.prepare("SELECT alarm_id,revision FROM alarms WHERE series_id=? AND occurrence_local_date=?").get(series.series_id,date) as {alarm_id:string;revision:number};
  const tomorrow=new Date(now+86_400_000).toISOString().slice(0,10);
  const tombstone=env.sqlite.prepare("SELECT alarm_id,revision FROM alarms WHERE series_id=? AND occurrence_local_date=?").get(series.series_id,tomorrow) as {alarm_id:string;revision:number};
  const observed=new Date(now).toISOString();
  env.sqlite.prepare("INSERT INTO alarm_history(alarm_id,revision,state,observed_at,acknowledgement_id) VALUES(?,?,'dismissed',?,?)").run(oneTime.alarm_id,oneTime.revision,observed,crypto.randomUUID());
  env.sqlite.prepare("INSERT INTO alarm_history(alarm_id,revision,state,observed_at,acknowledgement_id) VALUES(?,?,'dismissed',?,?)").run(occurrence.alarm_id,occurrence.revision,observed,crypto.randomUUID());
  env.sqlite.prepare("UPDATE alarms SET canceled=1,skipped=1 WHERE alarm_id=?").run(tombstone.alarm_id);
  const before=env.sqlite.prepare("SELECT alarm_id,revision,canceled,skipped FROM alarms WHERE alarm_id IN (?,?,?) ORDER BY alarm_id").all(oneTime.alarm_id,occurrence.alarm_id,tombstone.alarm_id);
  const historyBefore=env.sqlite.prepare("SELECT alarm_id,revision,state,observed_at,acknowledgement_id FROM alarm_history WHERE alarm_id IN (?,?,?) ORDER BY alarm_id,sequence").all(oneTime.alarm_id,occurrence.alarm_id,tombstone.alarm_id);
  const secret=crypto.getRandomValues(new Uint8Array(32));
  const from=encodeURIComponent(new Date(now-3*86_400_000).toISOString());const to=encodeURIComponent(new Date(now+3*86_400_000).toISOString());
  const schedule=await deviceRoute(await signedRequest(env,`https://example.test/v1/device/schedule?from=${from}&to=${to}`,secret,crypto.randomUUID()),env);
  const scheduled=(await schedule!.json() as {desired:Array<{alarm_id:string;revision:number;canceled:boolean;metadata:Record<string,string>}>}).desired;
  assert.ok(scheduled.some(row=>row.alarm_id===oneTime.alarm_id&&row.revision===oneTime.revision));
  assert.ok(scheduled.some(row=>row.alarm_id===occurrence.alarm_id&&row.revision===occurrence.revision));
  assert.ok(scheduled.some(row=>row.alarm_id===tombstone.alarm_id&&row.canceled));
  const search=await deviceRoute(await signedRequest(env,"https://example.test/v1/device/search?q=Retained%20dismissed",secret,crypto.randomUUID()),env);
  const searched=(await search!.json() as {desired:Array<{alarm_id:string;revision:number}>}).desired;
  assert.ok(searched.some(row=>row.alarm_id===oneTime.alarm_id&&row.revision===oneTime.revision));
  assert.ok(searched.some(row=>row.alarm_id===occurrence.alarm_id&&row.revision===occurrence.revision));
  assert.ok(!searched.some(row=>row.alarm_id===tombstone.alarm_id));
  assert.deepEqual(env.sqlite.prepare("SELECT alarm_id,revision,canceled,skipped FROM alarms WHERE alarm_id IN (?,?,?) ORDER BY alarm_id").all(oneTime.alarm_id,occurrence.alarm_id,tombstone.alarm_id),before);
  assert.deepEqual(env.sqlite.prepare("SELECT alarm_id,revision,state,observed_at,acknowledgement_id FROM alarm_history WHERE alarm_id IN (?,?,?) ORDER BY alarm_id,sequence").all(oneTime.alarm_id,occurrence.alarm_id,tombstone.alarm_id),historyBefore);
  env.sqlite.close();
});
