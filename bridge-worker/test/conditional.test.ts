import test from "node:test";
import assert from "node:assert/strict";
import {conditionalActivationId,conditionalDesired,createConditional,ingestConditionalReports,updateConditional,validateConditionalDefinition,configurePlace} from "../src/conditional.ts";
import {sqliteEnv} from "./sqlite-d1.ts";

const DEVICE="00000000-0000-4000-8000-000000000001";
const REQUESTS=()=>crypto.randomUUID();
function seedDevice(env:ReturnType<typeof sqliteEnv>){env.sqlite.prepare("INSERT INTO devices(key_id,secret_b64,created_at) VALUES(?,?,?)").run(DEVICE,"",Math.floor(Date.now()/1000));}
function definition(mode:"dry_run"|"live"="dry_run") {return {schema:"conditional_plan.v1",label:"Walk reminder",timezone:"UTC",mode,delivery:{urgency:"low"},stages:[{stage_id:"walk",condition:{kind:"sustained_activity",activity:"WALKING"},windows:{kind:"always"}}]};}
function report(plan:{plan_id:string;grant_id:string;definition_hash:string},sequence:number,kind:string,revision=1,payload:Record<string,unknown>={}){
  if(kind==="applied"&&!Object.keys(payload).length)payload={canceled:false,mode:JSON.parse((plan as {definition_json?:string}).definition_json??`{"mode":"dry_run"}`).mode};
  return {plan_id:plan.plan_id,grant_id:plan.grant_id,device_sequence:sequence,kind,revision,definition_hash:plan.definition_hash,payload,observed_at:new Date().toISOString()};
}
async function trigger(plan:{plan_id:string;grant_id:string;definition_hash:string},sequence=2,revision=1,mode:"dry_run"|"live"="dry_run"){
  const at=Date.now(),payload={activation_id:await conditionalActivationId(plan.plan_id),stage_id:"walk",occurrence_id:"occurrence-1",qualified_at:new Date(at).toISOString(),fire_at:new Date(at+60_000).toISOString(),alarm_revision:1,mode};
  return report(plan,sequence,"trigger",revision,payload);
}

test("UUIDv5 activation IDs match Android ContextIdentity namespace and UTF-8 plan name",async()=>{
  assert.equal(await conditionalActivationId(DEVICE),"99a4718c-a4d2-5cf7-9516-5f6c4c6db135");
});

test("maximum eight-stage plan accepts eligible progress and terminal ordinal eight exactly once",async()=>{
  const env=sqliteEnv();seedDevice(env);
  try{
    const stages=Array.from({length:8},(_,i)=>({stage_id:`stage-${i}`,condition:{kind:"sustained_activity",activity:"WALKING"},windows:{kind:"always"},expires_at:new Date(Date.now()+60_000*(i+1)).toISOString()}));
    const created=await createConditional(env,REQUESTS(),{...definition(),stages},DEVICE);
    await ingestConditionalReports(env,DEVICE,{version:"1",events:[report(created,1,"applied")]});
    const eligible=report(created,2,"stage",1,{stage_ordinal:0,state:"eligible",reason:null});
    const last=report(created,3,"stage",1,{stage_ordinal:7,state:"eligible",reason:null});
    const exhausted=report(created,4,"stage",1,{stage_ordinal:8,state:"exhausted",reason:null});
    assert.equal((await ingestConditionalReports(env,DEVICE,{version:"1",events:[eligible,last,exhausted]})).cursors[created.plan_id],4);
    assert.equal((await ingestConditionalReports(env,DEVICE,{version:"1",events:[exhausted]})).cursors[created.plan_id],4);
    const count=await env.ALARM_DB.prepare("SELECT COUNT(*) AS n FROM conditional_events WHERE plan_id=? AND kind='stage'").bind(created.plan_id).first<{n:number}>();
    assert.equal(count!.n,3);
    const activation=await env.ALARM_DB.prepare("SELECT activation_id FROM conditional_plans WHERE plan_id=?").bind(created.plan_id).first<{activation_id:string|null}>();
    assert.equal(activation!.activation_id,null);
    assert.equal(await env.ALARM_DB.prepare("SELECT alarm_id FROM alarms").first(),null);
  }finally{env.sqlite.close();}
});

test("stage receipts reject ordinals outside their versioned plan and nonterminal ordinal eight",async()=>{
  const env=sqliteEnv();seedDevice(env);
  try{
    const created=await createConditional(env,REQUESTS(),definition(),DEVICE);
    await ingestConditionalReports(env,DEVICE,{version:"1",events:[report(created,1,"applied")]});
    for(const payload of [
      {stage_ordinal:1,state:"eligible",reason:null}, {stage_ordinal:0,state:"exhausted",reason:null},
      {stage_ordinal:8,state:"eligible",reason:null}, {stage_ordinal:8,state:"exhausted",reason:null},
      {stage_ordinal:9,state:"exhausted",reason:null},
    ])await assert.rejects(ingestConditionalReports(env,DEVICE,{version:"1",events:[report(created,2,"stage",1,payload)]}),/invalid_conditional_stage|invalid_conditional_payload|invalid_integer/);
    const terminal=report(created,2,"stage",1,{stage_ordinal:1,state:"exhausted",reason:null});
    assert.equal((await ingestConditionalReports(env,DEVICE,{version:"1",events:[terminal]})).cursors[created.plan_id],2);
  }finally{env.sqlite.close();}
});

test("definitions match Android parser requirements and normalize recurring DST defaults",()=>{
  const valid=validateConditionalDefinition({...definition(),stages:[{stage_id:"walk",condition:{kind:"place_enter",place:"home"},windows:{kind:"recurring",start:"08:00",end:"09:00",start_date:"2026-01-01",recurrence:{kind:"daily"}}}]});
  assert.deepEqual((valid.stages as Array<Record<string,unknown>>)[0]!.windows && ((valid.stages as Array<{windows:Record<string,unknown>}>)[0]!.windows).dst,{gap:"skip_occurrence",overlap:"earlier_offset"});
  assert.throws(()=>validateConditionalDefinition({...definition(),stages:[{stage_id:"bad",condition:{kind:"place_enter"},windows:{kind:"always"}}]}),/invalid_text/);
  assert.throws(()=>validateConditionalDefinition({...definition(),delivery:{alert_policy:"legacy_silent"}}),/legacy_silent/);
  assert.throws(()=>validateConditionalDefinition({...definition(),delivery:{mode:"silent"}}),/legacy_silent/);
  for(const [delivery,policy] of [[{urgency:"high"},"urgent"],[{urgency:"low"},"gentle"],[{urgency:"no_urgency"},"vibrate"],[{calendar_only:true},"none"]] as const)
    assert.equal((validateConditionalDefinition({...definition(),delivery}).delivery as Record<string,unknown>).alert_policy,policy);
  const fallBack=validateConditionalDefinition({...definition(),timezone:"America/New_York",stages:[{stage_id:"day",condition:{kind:"sustained_activity",activity:"WALKING"},windows:{kind:"once",date:"2026-11-01",start:"00:00",end:"00:00",start_offset:"-04:00",end_offset:"-05:00"}}]});
  assert.equal((fallBack.stages as Array<Record<string,unknown>>)[0]!.stage_id,"day");
});

test("place revisions pin definitions and stale plan/place CAS requests fail",async()=>{
  const env=sqliteEnv();seedDevice(env);env.CONDITIONAL_LIVE_ENABLED="true";
  const place=await configurePlace(env,REQUESTS(),{alias:"home",category:"property",center:{latitude:40,longitude:-70},radius_m:200,calibration_status:"calibrated"},0);
  const created=await createConditional(env,REQUESTS(),{...definition("live"),stages:[{stage_id:"depart",condition:{kind:"property_departure_vehicle",property:"home"},windows:{kind:"always"}}]},DEVICE);
  const pinned=JSON.parse(created.definition_json).stages[0].condition;
  assert.equal(pinned.property,place.place.place_id);assert.equal(pinned.property_revision,1);
  const changed=await updateConditional(env,REQUESTS(),created.plan_id,1,{label:"Walk later"});assert.equal(changed.desired_revision,2);
  await assert.rejects(updateConditional(env,REQUESTS(),created.plan_id,1,{label:"Stale"}),/revision_conflict/);
  const configured=await configurePlace(env,REQUESTS(),{place_id:place.place.place_id,alias:"home",category:"property",center:{latitude:40.1,longitude:-70},radius_m:250,calibration_status:"calibrated"},1);
  assert.equal(configured.affected_plans.length,1);
  const current=await env.ALARM_DB.prepare("SELECT revision FROM conditional_plans WHERE plan_id=?").bind(created.plan_id).first<{revision:number}>();assert.equal(current!.revision,3);
  await assert.rejects(configurePlace(env,REQUESTS(),{place_id:place.place.place_id,alias:"home",category:"property",center:{latitude:40,longitude:-70},radius_m:200},1),/revision_conflict/);
  env.sqlite.close();
});

test("create and update reject a place revision changed after pinning but before the transaction",async()=>{
  for(const kind of ["place_enter","place_exit"]){
  const env=sqliteEnv();seedDevice(env);
  const configured=await configurePlace(env,REQUESTS(),{alias:"nearby",category:"nearby",center:{latitude:40,longitude:-70},radius_m:300},0);
  const def={...definition(),stages:[{stage_id:"enter",condition:{kind,place:"nearby"},windows:{kind:"always"}}]};
  const db=env.ALARM_DB as unknown as {batch:(statements:Array<{run():unknown}>)=>Promise<unknown[]>};const realBatch=db.batch.bind(db);
  const injectRevision=()=>{let armed=true;db.batch=async statements=>{if(armed){armed=false;env.sqlite.prepare("UPDATE conditional_places SET revision=revision+1 WHERE place_id=?").run(configured.place.place_id);}return realBatch(statements);};};
  injectRevision();await assert.rejects(createConditional(env,REQUESTS(),def,DEVICE),/place_revision_conflict/);
  assert.equal(await env.ALARM_DB.prepare("SELECT plan_id FROM conditional_plans").first(),null);
  // Restore a versioned current place before creating a plan for the update race.
  const restored=await configurePlace(env,REQUESTS(),{place_id:configured.place.place_id,alias:"nearby",category:"nearby",center:{latitude:40.2,longitude:-70},radius_m:350},2);
  const plan=await createConditional(env,REQUESTS(),def,DEVICE);
  injectRevision();await assert.rejects(updateConditional(env,REQUESTS(),plan.plan_id,1,{label:"Stale geometry"}),/place_revision_conflict/);
  const unchanged=await env.ALARM_DB.prepare("SELECT revision FROM conditional_plans WHERE plan_id=?").bind(plan.plan_id).first<{revision:number}>();assert.equal(unchanged!.revision,1);
  assert.equal(restored.place.revision,3);env.sqlite.close();
  }
});

test("live trigger creates one canonical alarm; cancel advances its revision and cancels desired state",async()=>{
  const env=sqliteEnv();seedDevice(env);env.CONDITIONAL_LIVE_ENABLED="true";
  const created=await createConditional(env,REQUESTS(),definition("live"),DEVICE);
  const apply=report(created,1,"applied");await ingestConditionalReports(env,DEVICE,{version:"1",events:[apply]});
  const fired=await trigger(created,2,1,"live");const result=await ingestConditionalReports(env,DEVICE,{version:"1",events:[fired]});assert.equal(result.cursors[created.plan_id],2);
  const activation=String((fired.payload as Record<string,unknown>).activation_id);
  const before=await env.ALARM_DB.prepare("SELECT revision,canceled,alert_policy FROM alarms WHERE alarm_id=?").bind(activation).first<{revision:number;canceled:number;alert_policy:string}>();
  assert.deepEqual({...before},{revision:1,canceled:0,alert_policy:"gentle"});
  await ingestConditionalReports(env,DEVICE,{version:"1",events:[fired]});
  const cancelRequest=REQUESTS(),canceled=await updateConditional(env,cancelRequest,created.plan_id,1,{},true);assert.equal(canceled.canceled,true);assert.equal(canceled.desired_revision,2);
  const after=await env.ALARM_DB.prepare("SELECT revision,canceled FROM alarms WHERE alarm_id=?").bind(activation).first<{revision:number;canceled:number}>();assert.deepEqual({...after},{revision:2,canceled:1});
  const command=await env.ALARM_DB.prepare("SELECT command_type,revision FROM alarm_commands WHERE request_id=?").bind(cancelRequest).first<{command_type:string;revision:number}>();assert.equal(command!.command_type,"cancel");assert.equal(command!.revision,2);
  await assert.rejects(ingestConditionalReports(env,DEVICE,{version:"1",events:[{...fired,device_sequence:3}]}),/conditional_terminal/);
  env.sqlite.close();
});

test("offline trigger after newer remote cancel keeps a canceled activation tombstone for later lifecycle reports",async()=>{
  const env=sqliteEnv();seedDevice(env);env.CONDITIONAL_LIVE_ENABLED="true";
  const created=await createConditional(env,REQUESTS(),definition("live"),DEVICE);
  await ingestConditionalReports(env,DEVICE,{version:"1",events:[report(created,1,"applied")]});
  const canceled=await updateConditional(env,REQUESTS(),created.plan_id,1,{},true);
  const late=await trigger(created,2,1,"live");await ingestConditionalReports(env,DEVICE,{version:"1",events:[late]});
  const plan=await env.ALARM_DB.prepare("SELECT revision,canceled,consumed,activation_id FROM conditional_plans WHERE plan_id=?").bind(created.plan_id).first<{revision:number;canceled:number;consumed:number;activation_id:string}>();
  assert.deepEqual({...plan},{revision:2,canceled:1,consumed:1,activation_id:(late.payload as Record<string,unknown>).activation_id});
  const tombstone=await env.ALARM_DB.prepare("SELECT revision,canceled,fire_at FROM alarms WHERE alarm_id=?").bind(plan!.activation_id).first<{revision:number;canceled:number;fire_at:string}>();
  assert.deepEqual({...tombstone},{revision:2,canceled:1,fire_at:(late.payload as Record<string,unknown>).fire_at});
  assert.equal(await env.ALARM_DB.prepare("SELECT sequence FROM alarm_history WHERE alarm_id=?").bind(plan!.activation_id).first(),null,"receipt must not fabricate a firing observation");
  const event=await env.ALARM_DB.prepare("SELECT kind FROM conditional_events WHERE plan_id=? AND device_sequence=2").bind(created.plan_id).first<{kind:string}>();assert.equal(event!.kind,"trigger");
  assert.equal(canceled.canceled,true);env.sqlite.close();
});

test("dispatch retry advances only an unarmed active canonical activation",async()=>{
  const env=sqliteEnv();seedDevice(env);env.CONDITIONAL_LIVE_ENABLED="true";
  const created=await createConditional(env,REQUESTS(),definition("live"),DEVICE);
  await ingestConditionalReports(env,DEVICE,{version:"1",events:[report(created,1,"applied"),await trigger(created,2,1,"live")]});
  const activationId=await conditionalActivationId(created.plan_id),retryAt=new Date(Date.now()+30_000).toISOString();
  const retry=report(created,3,"delivery",1,{activation_id:activationId,alarm_revision:2,fire_at:retryAt,state:"rescheduled",reason:"dispatch_retry"});
  await ingestConditionalReports(env,DEVICE,{version:"1",events:[retry]});
  let row=await env.ALARM_DB.prepare("SELECT revision,canceled,fire_at FROM alarms WHERE alarm_id=?").bind(activationId).first<{revision:number;canceled:number;fire_at:string}>();
  assert.deepEqual({...row},{revision:2,canceled:0,fire_at:retryAt});
  env.sqlite.prepare("INSERT INTO alarm_history(alarm_id,revision,state,observed_at,detail) VALUES(?,2,'fired',?,'device observation')").run(activationId,new Date().toISOString());
  const later=report(created,4,"delivery",1,{activation_id:activationId,alarm_revision:3,fire_at:new Date(Date.now()+40_000).toISOString(),state:"rescheduled",reason:"dispatch_retry"});
  await ingestConditionalReports(env,DEVICE,{version:"1",events:[later]});
  row=await env.ALARM_DB.prepare("SELECT revision,canceled,fire_at FROM alarms WHERE alarm_id=?").bind(activationId).first<{revision:number;canceled:number;fire_at:string}>();
  assert.deepEqual({...row},{revision:2,canceled:0,fire_at:retryAt});env.sqlite.close();
});

test("dry-run trigger is recorded without alarm output and live definitions require the release gate",async()=>{
  const env=sqliteEnv();seedDevice(env);
  await assert.rejects(createConditional(env,REQUESTS(),definition("live"),DEVICE),/context_output_release_required/);
  const created=await createConditional(env,REQUESTS(),definition(),DEVICE);
  await ingestConditionalReports(env,DEVICE,{version:"1",events:[report(created,1,"applied"),await trigger(created,2,1,"dry_run")]});
  assert.ok(await env.ALARM_DB.prepare("SELECT plan_id FROM conditional_activations WHERE plan_id=?").bind(created.plan_id).first());
  assert.equal(await env.ALARM_DB.prepare("SELECT alarm_id FROM alarms WHERE alarm_id=?").bind(await conditionalActivationId(created.plan_id)).first(),null);
  env.sqlite.close();
});

test("report payload schemas reject free text and sensor coordinates before receipt storage",async()=>{
  const env=sqliteEnv();seedDevice(env);const created=await createConditional(env,REQUESTS(),definition(),DEVICE);
  const unsafe=report(created,1,"applied",1,{canceled:false,mode:"dry_run",latitude:40.7,longitude:-73.9});
  await assert.rejects(ingestConditionalReports(env,DEVICE,{version:"1",events:[unsafe]}),/unknown_field/);
  const gap=report(created,1,"gap",1,{reason:"home address was 123 Main Street"});
  await assert.rejects(ingestConditionalReports(env,DEVICE,{version:"1",events:[gap]}),/invalid_conditional_payload/);
  assert.equal(await env.ALARM_DB.prepare("SELECT plan_id FROM conditional_events WHERE plan_id=?").bind(created.plan_id).first(),null);
  env.sqlite.close();
});

test("conditional desired uses stable 20-plan cursor pages and includes terminal tombstones",async()=>{
  const env=sqliteEnv();seedDevice(env);const plans:Array<Record<string,unknown>>=[];
  for(let i=0;i<20;i++)plans.push(await createConditional(env,REQUESTS(),definition(),DEVICE));
  const terminal=plans[0]!;await updateConditional(env,REQUESTS(),String(terminal.plan_id),1,{},true);
  plans.push(await createConditional(env,REQUESTS(),definition(),DEVICE));
  const first=await conditionalDesired(env,DEVICE);assert.equal(first.plans.length,20);assert.ok(first.next_cursor);
  const second=await conditionalDesired(env,DEVICE,first.next_cursor!);assert.equal(second.plans.length,1);assert.equal(second.next_cursor,null);
  const all=[...first.plans,...second.plans];assert.equal(new Set(all.map(x=>x.plan_id)).size,21);assert.equal(all.find(x=>x.plan_id===terminal.plan_id)!.canceled,true);
  await assert.rejects(conditionalDesired(env,"00000000-0000-4000-8000-000000000002",first.next_cursor!),/invalid_conditional_cursor/);
  env.sqlite.close();
});
