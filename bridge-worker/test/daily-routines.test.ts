import test from 'node:test';
import assert from 'node:assert/strict';
import { configurePlace, conditionalActivationId, conditionalDesired, createConditional, getConditional,
  ingestConditionalReports, listConditional, updateConditional, validateConditionalDefinition } from '../src/conditional.ts';
import { dailyWindow, materializeDailyRoutine } from '../src/daily-routines.ts';
import { DAILY_QUERY } from '../src/daily-ownership.ts';
import { deviceRoute } from '../src/device.ts';
import { mutateAlarm } from '../src/ledger.ts';
import { setAlertPolicy } from '../src/control.ts';
import { sqliteEnv } from './sqlite-d1.ts';

const initial=Date.parse('2026-01-05T12:00:00Z');
const iso=(at:number)=>new Date(at).toISOString();
const request=()=>crypto.randomUUID();
const place={alias:'saved-place',category:'nearby',center:{latitude:40,longitude:-73},radius_m:300,calibration_status:'calibrated'};
const definition=(start='06:00',end='12:00')=>({schema:'conditional_plan.v1',label:'Synthetic daily',timezone:'America/New_York',
  mode:'live',delivery:{urgency:'no_urgency'},repeat:{kind:'daily',fallback:'window_end'},
  stages:[{stage_id:'arrival',condition:{kind:'place_enter',place:place.alias},windows:{kind:'recurring',start_date:'2026-01-01',
    start,end,recurrence:{kind:'daily'}}}]});
const capability={context_place_crossing_supported:true,context_place_windows_supported:true,context_daily_arrival_fallback_v1:true};
type Fixture=ReturnType<typeof sqliteEnv>;
type Phone={id:string;secret:Uint8Array};
type Child={plan_id:string;grant_id:string;revision:number;definition_hash:string;definition_json:string;alarm_id:string;
  window_start_epoch_ms:number;cutoff_epoch_ms:number;cycle_date:string};

function addPhone(env:Fixture):Phone{
  const id=request(),secret=crypto.getRandomValues(new Uint8Array(32));
  env.sqlite.prepare('INSERT INTO devices(key_id,secret_b64,created_at) VALUES(?,?,?)')
    .run(id,btoa(String.fromCharCode(...secret)),Math.floor(Date.now()/1000));
  return {id,secret};
}
function health(env:Fixture,phone:Phone,at:number,report=capability){
  env.sqlite.prepare('INSERT OR REPLACE INTO health_reports(key_id,report_json,observed_at) VALUES(?,?,?)')
    .run(phone.id,JSON.stringify(report),iso(at));
}
async function fixture(now=initial){
  const env=sqliteEnv(),phone=addPhone(env);
  const configured=await configurePlace(env,request(),place,0,now);
  env.CONDITIONAL_PLACE_LIVE_IDS=configured.place.place_id;
  health(env,phone,now);
  return {env,phone,placeId:configured.place.place_id};
}
function children(env:Fixture,routineId:string){
  return env.sqlite.prepare(`SELECT o.*,p.grant_id,p.revision,p.definition_hash,p.definition_json FROM conditional_daily_occurrences o
    JOIN conditional_plans p USING(plan_id) WHERE routine_id=? ORDER BY cycle_date`).all(routineId) as unknown as Child[];
}
function event(child:Child,sequence:number,kind:string,payload:Record<string,unknown>,observed:number){
  return {plan_id:child.plan_id,grant_id:child.grant_id,device_sequence:sequence,kind,revision:child.revision,
    definition_hash:child.definition_hash,payload,observed_at:iso(observed)};
}
function applied(child:Child,sequence:number,at:number,canceled=false){return event(child,sequence,'applied',{mode:'live',canceled},at);}
function completion(child:Child,sequence:number,at:number,outcome='arrival'){
  const cycle=JSON.parse(child.definition_json).daily_cycle;
  return event(child,sequence,'daily_completion',{alarm_id:child.alarm_id,alarm_revision:cycle.alarm_revision,outcome,
    fired_at:iso(at),...(outcome==='arrival'?{qualified_at:iso(at-1000)}:{})},at);
}
const ingest=(env:Fixture,phone:Phone,now:number,...events:ReturnType<typeof event>[])=>
  ingestConditionalReports(env,phone.id,{version:'1',events},now);
function alarm(env:Fixture,id:string){
  return {...env.sqlite.prepare('SELECT revision,canceled,fire_at,alert_policy FROM alarms WHERE alarm_id=?').get(id)};
}
async function signed(env:Fixture,phone:Phone,path:string,value?:unknown){
  const method=value===undefined?'GET':'POST',body=value===undefined?'':JSON.stringify(value);
  const ts=String(Math.floor(Date.now()/1000)),nonce=request(),encoder=new TextEncoder();
  const hex=(bytes:ArrayBuffer)=>Buffer.from(bytes).toString('hex');
  const digest=hex(await crypto.subtle.digest('SHA-256',encoder.encode(body)));
  const key=await crypto.subtle.importKey('raw',phone.secret.buffer as ArrayBuffer,{name:'HMAC',hash:'SHA-256'},false,['sign']);
  const signature=hex(await crypto.subtle.sign('HMAC',key,encoder.encode(['alarm-auth-v1',method,path,phone.id,ts,nonce,digest].join('\n'))));
  return (await deviceRoute(new Request(`https://example.test${path}`,{method,body:value===undefined?undefined:body,
    headers:{'X-Alarm-Auth-Version':'1','X-Alarm-Key-Id':phone.id,'X-Alarm-Timestamp':ts,'X-Alarm-Nonce':nonce,'X-Alarm-Signature':signature}}),env))!;
}

test('daily routine materializes one canonical vibration cutoff per date and rolls forward idempotently',async()=>{
  const {env,phone}=await fixture();
  try{
    const id=request(),input=definition('18:00','00:00');
    const created=await createConditional(env,id,input,phone.id,initial);
    const before=children(env,created.plan_id);
    assert.equal(before.length,30);
    assert.equal(created.materialized_through,'2026-02-03');
    assert.equal(before[0]!.cycle_date,'2026-01-05');
    assert.equal(iso(before[0]!.cutoff_epoch_ms),'2026-01-06T05:00:00.000Z');
    for(const child of before){
      assert.equal(child.alarm_id,await conditionalActivationId(child.plan_id));
      assert.equal(alarm(env,child.alarm_id).alert_policy,'vibrate');
      assert.equal(JSON.parse(child.definition_json).stages[0].windows.kind,'once');
      assert.equal(JSON.parse(child.definition_json).repeat,undefined);
    }
    assert.equal((await createConditional(env,id,input,phone.id,initial)).duplicate,true);
    await assert.rejects(createConditional(env,id,{...input,label:'Different'},phone.id,initial),/request_id_reused/);
    assert.equal(await materializeDailyRoutine(env,created.plan_id,initial+86_400_000),1);
    const after=children(env,created.plan_id);
    assert.equal(after.length,31);
    assert.deepEqual(after.slice(0,30).map(row=>row.alarm_id),before.map(row=>row.alarm_id));
    assert.equal((await listConditional(env)).plans.length,1);
    const {repeat:_,...legacy}=input;
    const oneShot=await createConditional(env,request(),legacy,phone.id,initial);
    assert.equal(oneShot.consumed,false);
    assert.equal((await conditionalDesired(env,phone.id)).plans.length,1);
    assert.equal((await conditionalDesired(env,phone.id,undefined,true,initial)).plans.length,20);
    assert.equal((await conditionalDesired(env,phone.id,undefined,true,initial+100*86_400_000)).plans.length,1);
  }finally{env.sqlite.close();}
});

test('daily definitions require fresh phone capability, live vibration and plain daily recurrence',async()=>{
  const {env,phone}=await fixture();
  try{
    const input=definition();
    health(env,phone,initial-16*60_000);
    await assert.rejects(createConditional(env,request(),input,phone.id,initial),/device_daily_capability_sync_required/);
    health(env,phone,initial,{...capability,context_daily_arrival_fallback_v1:false});
    await assert.rejects(createConditional(env,request(),input,phone.id,initial),/device_daily_arrival_update_required/);
    for(const invalid of [{...input,mode:'dry_run'},{...input,delivery:{urgency:'high'}},
      {...input,stages:[{...input.stages[0],windows:{...input.stages[0]!.windows,recurrence:{kind:'daily',interval:2}}}]}]){
      assert.throws(()=>validateConditionalDefinition(invalid),/invalid_daily_routine/);
    }
    assert.equal(children(env,'missing').length,0);
    assert.equal(env.sqlite.prepare('SELECT COUNT(*) AS n FROM alarms').get()!.n,0);
  }finally{env.sqlite.close();}
});

test('daily windows preserve local midnight and noon through New York DST changes',()=>{
  const spring=dailyWindow('2026-03-08','00:00','12:00','America/New_York')!;
  const fall=dailyWindow('2026-11-01','00:00','12:00','America/New_York')!;
  assert.deepEqual([iso(spring.start),iso(spring.cutoff),spring.windows.start_offset,spring.windows.end_offset],
    ['2026-03-08T05:00:00.000Z','2026-03-08T16:00:00.000Z','-05:00','-04:00']);
  assert.deepEqual([iso(fall.start),iso(fall.cutoff),fall.windows.start_offset,fall.windows.end_offset],
    ['2026-11-01T04:00:00.000Z','2026-11-01T17:00:00.000Z','-04:00','-05:00']);
  assert.equal(iso(dailyWindow('2026-03-07','18:00','00:00','America/New_York')!.cutoff),'2026-03-08T05:00:00.000Z');
  assert.equal(dailyWindow('2026-03-08','02:30','12:00','America/New_York'),null);
  assert.equal(dailyWindow('2026-11-01','01:30','12:00','America/New_York')!.windows.start_offset,'-04:00');
});

test('routine edits and place repins freeze the current date and guard managed cutoff alarms',async()=>{
  const {env,phone,placeId}=await fixture();
  try{
    const created=await createConditional(env,request(),definition(),phone.id,initial);
    const original=children(env,created.plan_id);
    const first=original[0]!,next=original[1]!;
    await updateConditional(env,request(),created.plan_id,1,{label:'Future label'},false,initial);
    let after=children(env,created.plan_id);
    assert.equal(after[0]!.revision,1);
    assert.equal(after[1]!.revision,2);
    assert.equal(alarm(env,first.alarm_id).revision,1);
    assert.equal(alarm(env,next.alarm_id).revision,2);
    await assert.rejects(updateConditional(env,request(),first.plan_id,1,{label:'Direct edit'}),/daily_occurrence_managed_by_routine/);
    await assert.rejects(mutateAlarm(env,request(),first.alarm_id,null,true),/daily_occurrence_managed_by_routine/);
    await assert.rejects(setAlertPolicy(env,request(),first.alarm_id,'urgent'),/daily_occurrence_managed_by_routine/);
    const changed=await configurePlace(env,request(),{...place,place_id:placeId,radius_m:400},1,initial);
    assert.deepEqual(changed.affected_routines,[created.plan_id]);
    after=children(env,created.plan_id);
    assert.equal(JSON.parse(after[0]!.definition_json).stages[0].condition.place_revision,1);
    assert.equal(JSON.parse(after[1]!.definition_json).stages[0].condition.place_revision,2);
    assert.equal(alarm(env,next.alarm_id).revision,3);
  }finally{env.sqlite.close();}
});

test('native FIRED can precede daily completion without adding an alarm or replaying the cutoff',async()=>{
  const {env,phone}=await fixture();
  try{
    const created=await createConditional(env,request(),definition(),phone.id,initial);
    const child=children(env,created.plan_id)[0]!,fire=child.window_start_epoch_ms+60_000;
    const ack={version:'1',acknowledgement_id:request(),alarm_id:child.alarm_id,revision:1,state:'fired',observed_at:iso(fire)};
    const other=addPhone(env);
    assert.equal((await signed(env,other,'/v1/device/reports',ack)).status,403);
    await ingest(env,phone,initial,applied(child,1,initial));
    assert.equal((await signed(env,phone,'/v1/device/reports',ack)).status,200);
    const acknowledged=await getConditional(env,child.plan_id);
    assert.equal(acknowledged.consumed,true);
    assert.equal(acknowledged.delivery?.phone_observations[0]?.state,'fired');
    assert.equal(acknowledged.delivery?.daily_outcome,null);
    const eligible=completion(child,2,fire);
    await assert.rejects(ingest(env,phone,fire-6*60_000,eligible),/invalid_daily_completion_time/);
    await assert.rejects(ingest(env,phone,fire,{...eligible,payload:{...eligible.payload,alarm_id:request()}}),/daily_alarm_binding_mismatch/);
    const before=alarm(env,child.alarm_id);
    assert.equal((await ingest(env,phone,fire,eligible)).cursors[child.plan_id],2);
    assert.equal((await ingest(env,phone,fire,eligible)).cursors[child.plan_id],2);
    assert.deepEqual(alarm(env,child.alarm_id),before);
    assert.equal((await getConditional(env,child.plan_id)).delivery?.daily_outcome,'arrival');
    assert.equal(env.sqlite.prepare('SELECT COUNT(*) AS n FROM alarms').get()!.n,30);
  }finally{env.sqlite.close();}
});

test('late completion after applied cancellation keeps history and cancels only unfinished dates',async()=>{
  const {env,phone}=await fixture();
  try{
    const created=await createConditional(env,request(),definition(),phone.id,initial);
    const child=children(env,created.plan_id)[0]!,fire=initial+1_000;
    await ingest(env,phone,initial,applied(child,1,initial));
    const command=request();
    await updateConditional(env,command,created.plan_id,1,{},true,fire+5_000);
    const updated=children(env,created.plan_id)[0]!;
    assert.equal(updated.revision,2);
    assert.equal(alarm(env,child.alarm_id).canceled,1);
    await ingest(env,phone,fire+5_000,applied(updated,2,fire+5_000,true));
    await ingest(env,phone,fire+5_000,completion(child,3,fire));
    const status=await getConditional(env,created.plan_id,child.cycle_date);
    assert.equal(status.canceled,true);
    assert.equal(status.cycle?.delivery?.daily_outcome,'arrival');
    assert.equal(alarm(env,child.alarm_id).revision,2);
    assert.equal(alarm(env,child.alarm_id).canceled,1);
    assert.equal((await updateConditional(env,command,created.plan_id,1,{},true,fire+5_000)).duplicate,true);
    assert.equal(env.sqlite.prepare('SELECT COUNT(*) AS n FROM alarms WHERE canceled=1').get()!.n,30);
  }finally{env.sqlite.close();}
});

test('a fire from an earlier synced schedule spends that date even after a future edit',async()=>{
  const {env,phone}=await fixture();
  try{
    const created=await createConditional(env,request(),definition(),phone.id,initial);
    const old=children(env,created.plan_id)[1]!;
    await ingest(env,phone,initial,applied(old,1,initial));
    await updateConditional(env,request(),created.plan_id,1,{stages:definition('06:00','18:00').stages},false,initial);
    const edited=children(env,created.plan_id)[1]!;
    assert.equal(alarm(env,old.alarm_id).revision,2);
    const receipt=completion(old,2,old.cutoff_epoch_ms,'cutoff');
    await ingest(env,phone,old.cutoff_epoch_ms,receipt);
    assert.equal((await getConditional(env,old.plan_id)).consumed,true);
    assert.equal(alarm(env,old.alarm_id).revision,3);
    assert.equal(alarm(env,old.alarm_id).canceled,1);
    assert.equal(edited.plan_id,old.plan_id);
  }finally{env.sqlite.close();}
});

test('device fallback projection is negotiated and excludes another paired phone before activation',async()=>{
  const now=Date.now(),{env,phone}=await fixture(now);
  try{
    const other=addPhone(env);
    const created=await createConditional(env,request(),definition(),phone.id,now);
    const id=created.plan_id;
    const owners=await (await signed(env,phone,`/v1/device/desired?${DAILY_QUERY}=1`)).json() as {desired:Array<{metadata:Record<string,string>}>};
    assert.ok(owners.desired.length>=29);
    assert.ok(owners.desired.every(row=>JSON.parse(row.metadata.daily_cycle!).routine_id===id));
    for(const [who,path] of [[other,`/v1/device/desired?${DAILY_QUERY}=1`],[phone,'/v1/device/desired']] as const)
      assert.deepEqual((await (await signed(env,who,path)).json() as {desired:unknown[]}).desired,[]);
    assert.deepEqual((await (await signed(env,phone,'/v1/device/conditional-desired')).json() as {plans:unknown[]}).plans,[]);
    const authorized=await signed(env,phone,`/v1/device/conditional?plan_id=${id}`);
    assert.equal((await authorized.json() as {desired_revision:number}).desired_revision,1);
    assert.equal((await signed(env,other,`/v1/device/conditional?plan_id=${id}`)).status,404);
    const cancel={version:'1',request_id:request(),plan_id:id,expected_revision:1};
    assert.equal((await signed(env,other,'/v1/device/conditional-cancel',cancel)).status,404);
    assert.equal((await signed(env,phone,'/v1/device/conditional-cancel',cancel)).status,200);
    const tombstones=await (await signed(env,phone,`/v1/device/desired?${DAILY_QUERY}=1`)).json() as {desired:Array<{canceled:boolean;metadata:Record<string,string>}>};
    assert.ok(tombstones.desired.length>0);
    assert.ok(tombstones.desired.every(row=>row.canceled&&JSON.parse(row.metadata.daily_cycle!).routine_id===id));
  }finally{env.sqlite.close();}
});
