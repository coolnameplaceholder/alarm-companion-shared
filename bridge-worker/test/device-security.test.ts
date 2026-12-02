import test from "node:test";
import assert from "node:assert/strict";
import {deviceRoute} from "../src/device.ts";
import {mutateAlarm} from "../src/ledger.ts";
import {getStats} from "../src/activity.ts";
import {conditionalActivationId,getConditional} from "../src/conditional.ts";
import {MAX_DEVICE_BODY_BYTES} from "../src/constants.ts";
import {sqliteEnv} from "./sqlite-d1.ts";

type Fixture=ReturnType<typeof sqliteEnv>;
async function device(env:Fixture){
 const id=crypto.randomUUID(),secret=crypto.getRandomValues(new Uint8Array(32));
 await env.ALARM_DB.prepare("INSERT INTO devices(key_id,secret_b64,created_at) VALUES(?,?,?)").bind(id,btoa(String.fromCharCode(...secret)),Math.floor(Date.now()/1000)).run();
 return {id,secret};
}
async function signed(env:Fixture,who:{id:string;secret:Uint8Array},path:string,method="GET",value?:unknown,wireValue?:unknown){
 const body=value===undefined?"":JSON.stringify(value),url=`https://example.test${path}`,timestamp=String(Math.floor(Date.now()/1000)),nonce=crypto.randomUUID();
 const digest=await crypto.subtle.digest("SHA-256",new TextEncoder().encode(body));
 const hex=(bytes:ArrayBuffer)=>Array.from(new Uint8Array(bytes),b=>b.toString(16).padStart(2,"0")).join("");
 const canonical=["alarm-auth-v1",method,path,who.id,timestamp,nonce,hex(digest)].join("\n");
 const key=await crypto.subtle.importKey("raw",who.secret.buffer as ArrayBuffer,{name:"HMAC",hash:"SHA-256"},false,["sign"]);
 const signature=hex(await crypto.subtle.sign("HMAC",key,new TextEncoder().encode(canonical)));
 const request=new Request(url,{method,headers:{"X-Alarm-Capacity-Client":"1","X-Alarm-Auth-Version":"1","X-Alarm-Key-Id":who.id,"X-Alarm-Timestamp":timestamp,"X-Alarm-Nonce":nonce,"X-Alarm-Signature":signature},body:method==="GET"?undefined:wireValue===undefined?body:JSON.stringify(wireValue)});
 return (await deviceRoute(request,env))!;
}
const definition={schema:"conditional_plan.v1",label:"Walk",timezone:"UTC",mode:"dry_run",stages:[{stage_id:"walk",windows:{kind:"always"},condition:{kind:"sustained_activity",activity:"WALKING"}}]};

test("signed dismissal reports preserve final snooze counts and stats deduplicate retries",async()=>{
 const env=sqliteEnv(),who=await device(env),base=Date.now();
 const ids:string[]=[];
 for(const label of ["Immediate","Snoozed","Legacy"]){
   const created=await mutateAlarm(env,crypto.randomUUID(),null,{fire_at:new Date(base+86_400_000).toISOString(),display_timezone:"UTC",label,mode:"vibrate"});
   ids.push(created.alarm_id);
 }
 const report=async(alarm_id:string,state:string,minute:number,extra:Record<string,unknown>={})=>signed(env,who,"/v1/device/reports","POST",{
   version:"1",acknowledgement_id:crypto.randomUUID(),alarm_id,revision:1,state,observed_at:new Date(base+minute*60_000).toISOString(),...extra
 });
 await report(ids[0],"fired",1);
 const invalid=await signed(env,who,"/v1/device/reports","POST",{version:"1",acknowledgement_id:crypto.randomUUID(),alarm_id:ids[0],revision:1,state:"dismissed",observed_at:new Date(base+2*60_000).toISOString(),snooze_count:-1});
 assert.equal(invalid.status,400);
 await report(ids[0],"dismissed",2,{snooze_count:0});
 await report(ids[1],"fired",3);
 await report(ids[1],"snoozed",4,{snooze_count:1,snoozed_until:new Date(base+14*60_000).toISOString()});
 await report(ids[1],"snoozed",5,{snooze_count:2,snoozed_until:new Date(base+15*60_000).toISOString()});
 const final={version:"1",acknowledgement_id:crypto.randomUUID(),alarm_id:ids[1],revision:1,state:"dismissed",observed_at:new Date(base+6*60_000).toISOString(),snooze_count:2};
 const dismissed=await signed(env,who,"/v1/device/reports","POST",final);
 assert.equal(dismissed.status,200);
 const retry=await (await signed(env,who,"/v1/device/reports","POST",final)).json() as {duplicate:boolean};
 assert.equal(retry.duplicate,true);
 await report(ids[2],"fired",7);
 await report(ids[2],"dismissed",8); // legacy phone omits the final count

 const from=new Date(base-60_000).toISOString(),to=new Date(base+60*60_000).toISOString();
 const stats=await getStats(env,{from,to});
 assert.equal(stats.metrics.observed_firings.value,3);
 assert.equal(stats.metrics.mean_snoozes_per_fired.value,1);
 assert.equal(stats.metrics.mean_snoozes_per_fired.sample_n,2);
 assert.equal(stats.metrics.mean_snoozes_per_fired.unknown_n,1);
 assert.equal(stats.metrics.median_snoozes_per_fired.value,1);
 assert.equal(stats.metrics.median_snoozes_per_fired.sample_n,2);
 assert.deepEqual(stats.metrics.dismissals,{immediate:1,snoozed:1,unknown:1});
 assert.equal((env.sqlite.prepare("SELECT COUNT(*) AS n FROM alarm_history WHERE alarm_id=? AND state='dismissed'").get(ids[1]) as {n:number}).n,1);
 assert.equal((env.sqlite.prepare("SELECT snooze_count FROM alarm_history WHERE alarm_id=? AND state='dismissed'").get(ids[0]) as {snooze_count:number}).snooze_count,0);
 assert.equal((env.sqlite.prepare("SELECT snooze_count FROM alarm_history WHERE alarm_id=? AND state='dismissed'").get(ids[2]) as {snooze_count:number|null}).snooze_count,null);
 env.sqlite.close();
});

test("new device endpoints require body-bound authentication and strict outer envelopes",async()=>{
 const env=sqliteEnv(),who=await device(env);const fire=new Date(Date.now()+86_400_000).toISOString();
 const alarm=await mutateAlarm(env,crypto.randomUUID(),null,{fire_at:fire,display_timezone:"UTC",label:"Details",mode:"vibrate"});
 for(const path of ["/v1/device/activity","/v1/device/stats","/v1/device/conditional-desired","/v1/device/places","/v1/device/details","/v1/device/conditional-create","/v1/device/conditional-update","/v1/device/conditional-cancel","/v1/device/place-configure","/v1/device/conditional-reports"]){
   const response=await deviceRoute(new Request(`https://example.test${path}`,{method:path.includes("details")||path.includes("create")||path.includes("update")||path.includes("cancel")||path.includes("configure")||path.includes("reports")?"POST":"GET"}),env);
   assert.equal(response?.status,401,path);
 }
 for(const path of ["/v1/device/activity?mystery=1","/v1/device/stats?mystery=1","/v1/device/conditional-desired?mystery=1","/v1/device/places?mystery=1"])
   assert.equal((await signed(env,who,path)).status,400,path);
 assert.equal((await signed(env,who,"/v1/device/activity")).status,200);
 assert.equal((await signed(env,who,"/v1/device/stats")).status,200);
 assert.equal((await signed(env,who,"/v1/device/conditional-desired")).status,200);
 assert.equal((await signed(env,who,"/v1/device/places")).status,200);
 const details={version:"1",request_id:crypto.randomUUID(),alarm_id:alarm.alarm_id,expected_revision:1,notes:" exact ",notes_preview:"title"};
 assert.equal((await signed(env,who,"/v1/device/details","POST",{...details,version:"2"})).status,400);
 assert.equal((await signed(env,who,"/v1/device/details","POST",{...details,unknown:true})).status,400);
 assert.equal((await signed(env,who,"/v1/device/details","POST",details,{...details,notes:"tampered"})).status,401);
 assert.equal((await signed(env,who,"/v1/device/details","POST",details)).status,200);
 assert.equal((await signed(env,who,"/v1/device/details","POST",details)).status,200);
 assert.equal((env.sqlite.prepare("SELECT notes,revision FROM alarms WHERE alarm_id=?").get(alarm.alarm_id) as {notes:string;revision:number}).notes," exact ");
 const base={version:"1",request_id:crypto.randomUUID()};
 for(const path of ["conditional-create","conditional-update","conditional-cancel","place-configure"])
   assert.equal((await signed(env,who,`/v1/device/${path}`,"POST",{...base,unexpected:1})).status,400,path);
 assert.equal((await signed(env,who,"/v1/device/conditional-reports","POST",{version:"1",events:[],unexpected:1})).status,400);
 assert.equal((await signed(env,who,"/v1/device/conditional-reports","POST",{version:"1",events:[]})).status,200);
 env.sqlite.close();
});

test("signed context create, update, cancel and place configure enforce versions and one designated device",async()=>{
 const env=sqliteEnv(),owner=await device(env),other=await device(env);
 const place={alias:"property",category:"property",center:{latitude:40,longitude:-73},radius_m:150};
 const placeResponse=await signed(env,owner,"/v1/device/place-configure","POST",{version:"1",request_id:crypto.randomUUID(),place});
 assert.equal(placeResponse.status,200);
 const create=await signed(env,owner,"/v1/device/conditional-create","POST",{version:"1",request_id:crypto.randomUUID(),device_id:owner.id,definition});
 assert.equal(create.status,200);const created=await create.json() as {plan_id:string;desired_revision:number};
 const desiredOwner=await (await signed(env,owner,"/v1/device/conditional-desired")).json() as {plans:Array<{plan_id:string}>};
 const desiredOther=await (await signed(env,other,"/v1/device/conditional-desired")).json() as {plans:Array<{plan_id:string}>};
 assert.deepEqual(desiredOwner.plans.map(p=>p.plan_id),[created.plan_id]);assert.deepEqual(desiredOther.plans,[]);
 const update=await signed(env,owner,"/v1/device/conditional-update","POST",{version:"1",request_id:crypto.randomUUID(),plan_id:created.plan_id,expected_revision:1,patch:{label:"Updated"}});
 assert.equal(update.status,200);
 const cancel=await signed(env,owner,"/v1/device/conditional-cancel","POST",{version:"1",request_id:crypto.randomUUID(),plan_id:created.plan_id,expected_revision:2});
 assert.equal(cancel.status,200);env.sqlite.close();
});

test("diagnostic uploads retain the existing body cap and designated-phone authentication",async()=>{
 const env=sqliteEnv(),owner=await device(env),other=await device(env);
 try{
  const created=await signed(env,owner,"/v1/device/conditional-create","POST",{version:"1",request_id:crypto.randomUUID(),definition});
  assert.equal(created.status,200);
  const plan=await created.json() as {plan_id:string;grant_id:string;definition_hash:string};
  const at=Date.now(),path="/v1/device/conditional-reports",observed_at=new Date(at).toISOString();
  const applied={plan_id:plan.plan_id,grant_id:plan.grant_id,device_sequence:1,kind:"applied",revision:1,definition_hash:plan.definition_hash,payload:{canceled:false,mode:"dry_run"},observed_at};
  const trace={...applied,device_sequence:2,kind:"diagnostic",payload:{schema:1,revision:1,started_at:at,updated_at:at,dropped:0,
    summary:{provider_state:"pending"},records:[{at,code:"registration_changed",result:"registered"}]}};
  const send=(who:typeof owner,events:unknown[])=>signed(env,who,path,"POST",{version:"1",events});
  const unsigned=await deviceRoute(new Request(`https://example.test${path}`,{method:"POST",body:JSON.stringify({version:"1",events:[trace]})}),env);
  assert.equal(unsigned?.status,401);
  assert.equal((await signed(env,owner,path,"POST",{events:"x".repeat(MAX_DEVICE_BODY_BYTES)})).status,413);
  assert.equal((await send(owner,[applied])).status,200);
  for(const events of [[trace],[{...trace,payload:{...trace.payload,summary:{provider_state:"active"}}}]]){
    const denied=await send(other,events);
    assert.equal(denied.status,409);
    assert.deepEqual(await denied.json(),{error:"grant_not_authorized"});
  }
  assert.equal((await send(owner,[trace])).status,200);
  assert.equal((await send(owner,[trace])).status,200);
  const denied=await send(other,[trace]);
  assert.deepEqual(await denied.json(),{error:"grant_not_authorized"});
  assert.equal((await getConditional(env,plan.plan_id)).location_diagnostics?.records[0]?.result,"registered");
  assert.equal((await getConditional(env,plan.plan_id)).phone?.device_sequence,2);
 }finally{env.sqlite.close();}
});

test("live contextual activation is visible and reportable only by its designated phone",async()=>{
 const env=sqliteEnv(),owner=await device(env),other=await device(env);
 const plan=crypto.randomUUID(),activation=crypto.randomUUID(),grant=crypto.randomUUID(),fire=new Date(Date.now()+60_000).toISOString();
 const ordinary=await mutateAlarm(env,crypto.randomUUID(),null,{fire_at:new Date(Date.now()+120_000).toISOString(),display_timezone:"UTC",label:"Ordinary",mode:"vibrate"});
 env.sqlite.prepare("INSERT INTO conditional_plans(plan_id,revision,definition_json,definition_hash,device_id,grant_id,created_at,updated_at) VALUES(?,1,'{}','hash',?,?,?,?)").run(plan,owner.id,grant,fire,fire);
 env.sqlite.prepare("INSERT INTO conditional_activations(plan_id,activation_id,receipt_json,execution_mode) VALUES(?,?,?,'live')").run(plan,activation,"{}");
 env.sqlite.prepare("INSERT INTO alarms(alarm_id,revision,fire_at,fire_at_epoch_ms,display_timezone,label,mode,alert_policy,created_at,updated_at) VALUES(?,1,?,?,?,?,?,?,?,?)").run(activation,fire,Date.parse(fire),"UTC","Context","vibrate","vibrate",fire,fire);
 const ownerDesired=await (await signed(env,owner,"/v1/device/desired")).json() as {desired:Array<{alarm_id:string}>};
 const otherDesired=await (await signed(env,other,"/v1/device/desired")).json() as {desired:Array<{alarm_id:string}>};
 assert.ok(ownerDesired.desired.some(item=>item.alarm_id===activation));assert.ok(otherDesired.desired.every(item=>item.alarm_id!==activation));
 assert.ok(ownerDesired.desired.some(item=>item.alarm_id===ordinary.alarm_id));assert.ok(otherDesired.desired.some(item=>item.alarm_id===ordinary.alarm_id));
 const from=encodeURIComponent(new Date(Date.now()-60_000).toISOString()),to=encodeURIComponent(new Date(Date.now()+300_000).toISOString());
 const otherSchedule=await (await signed(env,other,`/v1/device/schedule?from=${from}&to=${to}`)).json() as {desired:Array<{alarm_id:string}>};
 assert.ok(otherSchedule.desired.every(item=>item.alarm_id!==activation));
 const report={version:"1",acknowledgement_id:crypto.randomUUID(),alarm_id:activation,revision:1,state:"armed",observed_at:new Date().toISOString()};
 assert.equal((await signed(env,other,"/v1/device/reports","POST",report)).status,403);
 assert.equal((await signed(env,owner,"/v1/device/reports","POST",report)).status,200);
 assert.equal((env.sqlite.prepare("SELECT count(*) AS n FROM alarm_history WHERE alarm_id=? AND acknowledgement_id=?").get(activation,report.acknowledgement_id) as {n:number}).n,1);
 env.sqlite.close();
});

test("offline contextual fire remains historical after remote cancel and only its phone may report it",async()=>{
 const env=sqliteEnv(),owner=await device(env),other=await device(env);env.CONDITIONAL_LIVE_ENABLED="true";
 const live={...definition,mode:"live",delivery:{urgency:"low"}};
 const create=await signed(env,owner,"/v1/device/conditional-create","POST",{version:"1",request_id:crypto.randomUUID(),device_id:owner.id,definition:live});
 assert.equal(create.status,200);const plan=await create.json() as {plan_id:string;grant_id:string;definition_hash:string};
 const applied={plan_id:plan.plan_id,grant_id:plan.grant_id,device_sequence:1,kind:"applied",revision:1,definition_hash:plan.definition_hash,payload:{canceled:false,mode:"live"},observed_at:new Date().toISOString()};
 assert.equal((await signed(env,owner,"/v1/device/conditional-reports","POST",{version:"1",events:[applied]})).status,200);
 assert.equal((await signed(env,owner,"/v1/device/conditional-cancel","POST",{version:"1",request_id:crypto.randomUUID(),plan_id:plan.plan_id,expected_revision:1})).status,200);
 const activation=await conditionalActivationId(plan.plan_id),qualified=new Date().toISOString(),fire=new Date(Date.now()+60_000).toISOString();
 const trigger={...applied,device_sequence:2,kind:"trigger",payload:{activation_id:activation,stage_id:"walk",occurrence_id:"occurrence-1",qualified_at:qualified,fire_at:fire,alarm_revision:1,mode:"live"}};
 assert.equal((await signed(env,owner,"/v1/device/conditional-reports","POST",{version:"1",events:[trigger]})).status,200);
 const tombstone=env.sqlite.prepare("SELECT revision,canceled,fire_at FROM alarms WHERE alarm_id=?").get(activation) as {revision:number;canceled:number;fire_at:string};
 assert.equal(tombstone.revision,2);assert.equal(tombstone.canceled,1);assert.equal(tombstone.fire_at,fire);
 const delivery={...applied,device_sequence:3,kind:"delivery",payload:{result:"scheduled"}};
 const at=Date.now(),trace={...applied,device_sequence:4,kind:"diagnostic",payload:{schema:1,revision:1,started_at:at,updated_at:at,dropped:0,summary:{},
  records:[{at,code:"alarm_scheduled",result:"scheduled"}]}};
 assert.equal((await signed(env,owner,"/v1/device/conditional-reports","POST",{version:"1",events:[delivery,trace]})).status,200);
 assert.deepEqual(env.sqlite.prepare("SELECT revision,canceled,fire_at FROM alarms WHERE alarm_id=?").get(activation),tombstone);
 const scheduled=await getConditional(env,plan.plan_id);
 assert.equal(scheduled.delivery?.dispatch_report?.result,"scheduled");
 assert.equal(scheduled.delivery?.desired_fire_at,fire);
 assert.deepEqual(scheduled.delivery?.phone_observations,[]);
 const desired=await (await signed(env,owner,"/v1/device/desired")).json() as {desired:Array<{alarm_id:string;canceled:boolean}>};
 assert.equal(desired.desired.find(row=>row.alarm_id===activation)?.canceled,true);
 const report={version:"1",acknowledgement_id:crypto.randomUUID(),alarm_id:activation,revision:1,state:"fired",observed_at:new Date().toISOString()};
 assert.equal((await signed(env,other,"/v1/device/reports","POST",report)).status,403);
 const first=await (await signed(env,owner,"/v1/device/reports","POST",report)).json() as {duplicate:boolean;accepted_as_latest:boolean};
 assert.equal(first.duplicate,false);assert.equal(first.accepted_as_latest,false);
 const retry=await (await signed(env,owner,"/v1/device/reports","POST",report)).json() as {duplicate:boolean};assert.equal(retry.duplicate,true);
 assert.equal((env.sqlite.prepare("SELECT count(*) AS n FROM alarm_history WHERE alarm_id=? AND revision=1 AND state='fired'").get(activation) as {n:number}).n,1);
 const output={...report,acknowledgement_id:crypto.randomUUID(),state:"sound_started",error_detail:"Detail excluded from plan evidence"};
 assert.equal((await signed(env,owner,"/v1/device/reports","POST",output)).status,200);
 const observations=(await getConditional(env,plan.plan_id)).delivery?.phone_observations;
 assert.deepEqual(observations?.map(row=>({...row})),[
  {revision:1,state:"sound_started",observed_at:output.observed_at},
  {revision:1,state:"fired",observed_at:report.observed_at},
 ]);
 const from=encodeURIComponent(new Date(Date.now()-60_000).toISOString()),to=encodeURIComponent(new Date(Date.now()+60_000).toISOString());
 const activity=await (await signed(env,owner,`/v1/device/activity?entity_id=${activation}&from=${from}&to=${to}`)).json() as {events:Array<{action:string;revision:number}>};
 assert.equal(activity.events.filter(event=>event.action==="fire"&&event.revision===1).length,1);
 assert.equal((env.sqlite.prepare("SELECT revision,canceled FROM alarms WHERE alarm_id=?").get(activation) as {revision:number;canceled:number}).canceled,1);
 env.sqlite.close();
});

test("a signed schedule check carries private capacity and a confirmed D1 limit reaches the phone",async t=>{
  const env=sqliteEnv(),who=await device(env),at=Date.now(),day=new Date(at).toISOString().slice(0,10);
  t.after(()=>env.sqlite.close());
  Object.assign(env,{CAPACITY_MONITOR_ENABLED:"true",OAUTH_KV:{get:async()=>({at,day,level:"warning",metric:"writes",percent:79,minutesLeft:95})}});
  const ok=await signed(env,who,"/v1/device/desired");assert.equal(ok.status,200);
  assert.match(ok.headers.get("X-Alarm-Capacity")??"",/^warning,/);
  const unpaired=await deviceRoute(new Request("https://example.test/v1/device/desired"),env);
  assert.equal(unpaired?.headers.get("X-Alarm-Capacity"),null);
  const fault=new Error("D1_ERROR: Your account has exceeded D1's free tier daily row read limit.");
  const broken={...env,ALARM_DB:{prepare(){throw fault;}} as unknown as D1Database};
  const blocked=await signed(broken,who,"/v1/device/desired");assert.equal(blocked.status,503);
  assert.equal(blocked.headers.get("X-Alarm-Capacity"),"blocked");
});
