import assert from "node:assert/strict";
import test from "node:test";
import {deviceRoute} from "../src/device.ts";
import {sqliteEnv} from "./sqlite-d1.ts";
import {createSeries,materializeSeries} from "../src/series.ts";

test("signed one-time and recurring creation use entity defaults and honor explicit delivery",async()=>{
  const env=sqliteEnv();
  const oneTime={fire_at:new Date(Date.now()+86_400_000).toISOString(),display_timezone:"UTC",label:"Synthetic signed creation",duration_minutes:60,notes:"  Full note  ",note_title:"Short note",notes_preview:"title"};
  const series={label:"Synthetic signed recurring creation",duration_minutes:60,time_local:"09:00",timezone:"UTC",start_date:new Date(Date.now()+86_400_000).toISOString().slice(0,10),recurrence:{kind:"daily"}};
  for(const recurring of [false,true]){
    const url=`https://example.test/v1/device/${recurring?"reminder-series":"reminder"}`;
    const create=async(delivery:Record<string,unknown>)=>{
      const input={...(recurring?series:oneTime),...delivery};
      const body=JSON.stringify({version:"1",request_id:crypto.randomUUID(),...(recurring?{spec:input}:input)});
      const response=await deviceRoute(await signedPost(env,url,body),env);
      return {status:response!.status,body:await response!.json() as {desired:Array<{alert_policy:string;mode:string;metadata:{notes:string;note_title:string;notes_preview:string}}>;error?:string}};
    };
    for(const entity_kind of ["event","reminder",undefined]){
      const response=await create(entity_kind?{entity_kind}:{});
      assert.equal(response.status,200);
      if(!recurring)assert.deepEqual({notes:response.body.desired[0]?.metadata.notes,note_title:response.body.desired[0]?.metadata.note_title,notes_preview:response.body.desired[0]?.metadata.notes_preview},{notes:"  Full note  ",note_title:"Short note",notes_preview:"title"});
      assert.equal(response.body.desired[0]?.alert_policy,entity_kind==="event"?"none":"vibrate");
    }
    for(const [urgency,expected] of [["no_urgency","vibrate"],["low","gentle"],["high","urgent"]]){
      const response=await create({entity_kind:"event",urgency});
      assert.equal(response.status,200);assert.equal(response.body.desired[0]?.alert_policy,expected);
    }
    const explicit=await create({entity_kind:"event",alert_policy:"vibrate"});
    assert.equal(explicit.status,200);assert.equal(explicit.body.desired[0]?.alert_policy,"vibrate");
    const contradictory=await create({entity_kind:"event",urgency:"high",calendar_only:true});
    assert.equal(contradictory.body.error,"contradictory_delivery");
  }
  env.sqlite.close();
});

test("signed recurring title edits preserve gentle, calendar-only, and legacy-silent delivery after rematerialization",async()=>{
  const env=sqliteEnv();const now=Date.now();const start_date=new Date(now+86_400_000).toISOString().slice(0,10);
  for(const alert_policy of ["gentle","none","legacy_silent"] as const){
    const made=await createSeries(env,crypto.randomUUID(),{label:"Synthetic signed rename",alert_policy,time_local:"09:00",timezone:"UTC",start_date,recurrence:{kind:"daily"}},now);
    const row=env.sqlite.prepare("SELECT alarm_id,revision FROM alarms WHERE series_id=? ORDER BY occurrence_local_date LIMIT 1").get(made.series_id)!;
    const url="https://example.test/v1/device/title";
    const body=JSON.stringify({version:"1",request_id:crypto.randomUUID(),alarm_id:row.alarm_id,label:"Unrelated signed title edit",expected_revision:row.revision});
    const response=await deviceRoute(await signedPost(env,url,body),env);
    assert.equal(response!.status,200);
    const renamed=await response!.json() as {desired:Array<{alert_policy:string}>};
    assert.equal(renamed.desired[0]?.alert_policy,alert_policy);
    await materializeSeries(env,made.series_id,now);
    assert.deepEqual(env.sqlite.prepare("SELECT DISTINCT alert_policy FROM alarms WHERE series_id=?").all(made.series_id).map(row=>row.alert_policy),[alert_policy]);
  }
  env.sqlite.close();
});

async function signedPost(env:ReturnType<typeof sqliteEnv>,url:string,body:string){
  const secret=crypto.getRandomValues(new Uint8Array(32));const keyId=crypto.randomUUID();
  await env.ALARM_DB.prepare("INSERT INTO devices(key_id,secret_b64,created_at) VALUES(?,?,?)").bind(keyId,btoa(String.fromCharCode(...secret)),Math.floor(Date.now()/1000)).run();
  const timestamp=Math.floor(Date.now()/1000).toString(),nonce=crypto.randomUUID();
  const encoder=new TextEncoder();const hex=(bytes:ArrayBuffer)=>Array.from(new Uint8Array(bytes),b=>b.toString(16).padStart(2,"0")).join("");
  const hash=hex(await crypto.subtle.digest("SHA-256",encoder.encode(body)));
  const canonical=["alarm-auth-v1","POST",new URL(url).pathname,keyId,timestamp,nonce,hash].join("\n");
  const key=await crypto.subtle.importKey("raw",secret,{name:"HMAC",hash:"SHA-256"},false,["sign"]);
  const signature=hex(await crypto.subtle.sign("HMAC",key,encoder.encode(canonical)));
  return new Request(url,{method:"POST",body,headers:{"X-Alarm-Auth-Version":"1","X-Alarm-Key-Id":keyId,"X-Alarm-Timestamp":timestamp,"X-Alarm-Nonce":nonce,"X-Alarm-Signature":signature}});
}
