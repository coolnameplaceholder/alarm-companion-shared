import type { Env } from './types.ts';
import { resolveDelivery, type AlertPolicy, type DeliveryRequest, type Urgency } from './delivery.ts';
import { addDays, parseDate, validateSeries, type SeriesSpec } from './recurrence.ts';
import { conditionalLiveAllowed } from './conditional-release.ts';
import { contextDiagnosticsProjection } from './context-diagnostics.ts';
import { DIAGNOSTIC_RECEIPT_LIMIT, DIAGNOSTIC_SNAPSHOT_LIMIT, MAX_DIAGNOSTIC_PAYLOAD, parseDiagnosticSnapshot } from './conditional-diagnostics.ts';
import { cancelDailyCycles, dailyLocalDate, dailyRoutine, dailyWindow, materializeDailyRoutine, MAX_DEVICE_DAILY_ROUTINES, recordDailyAlarmFire, routineSnapshot, type DailyCycle, type RoutineRow } from './daily-routines.ts';
import { DAILY_CAPABILITY } from './daily-ownership.ts';

type Obj = Record<string, unknown>;
const UUID=/^[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i;
const TIME=/^([01]\d|2[0-3]):[0-5]\d$/;
const kinds=new Set(['sustained_activity','walking_start','place_enter','place_exit','place_and_walking','property_departure_vehicle']);
const eventKinds=new Set(['applied','stage','trigger','delivery','gap','canceled','diagnostic','daily_completion']);
const locationKinds=new Set(['place_enter','place_exit','place_and_walking','property_departure_vehicle']);
function obj(value:unknown):Obj { if(!value||typeof value!=='object'||Array.isArray(value))throw new Error('invalid_object');return value as Obj; }
function integer(value:unknown,min=1,max=Number.MAX_SAFE_INTEGER):number {if(!Number.isSafeInteger(value)||Number(value)<min||Number(value)>max)throw new Error('invalid_integer');return Number(value);}
function text(value:unknown,max=200):string{if(typeof value!=='string'||!value.trim()||value.length>max)throw new Error('invalid_text');return value;}
function uuid(value:unknown):string {const v=text(value,36);if(!UUID.test(v))throw new Error('invalid_uuid');return v;}
function instant(value:unknown):number {if(typeof value!=='string'||!/^\d{4}-\d{2}-\d{2}T.*(?:Z|[+-]\d\d:\d\d)$/.test(value)||!Number.isFinite(Date.parse(value)))throw new Error('invalid_timestamp');return Date.parse(value);}
function strict(o:Obj,allowed:string[]){if(Object.keys(o).some(k=>!allowed.includes(k)))throw new Error('unknown_field');}
export function canonicalJson(value:unknown):string {
  if(value===undefined)throw new Error('invalid_json_value');
  if(value===null||typeof value!=='object')return JSON.stringify(value);
  if(Array.isArray(value))return '['+value.map(canonicalJson).join(',')+']';
  return '{'+Object.keys(value).sort().map(k=>JSON.stringify(k)+':'+canonicalJson((value as Obj)[k])).join(',')+'}';
}
async function hash(value:string){const d=await crypto.subtle.digest('SHA-256',new TextEncoder().encode(value));return Array.from(new Uint8Array(d),x=>x.toString(16).padStart(2,'0')).join('');}
/** Same namespace and UUIDv5 byte construction as Android ContextIdentity. */
export async function conditionalActivationId(planId:string):Promise<string>{
  const plan=uuid(planId),namespace='3c32cbe6-79b3-50d0-856d-8d233628f600';
  const bytes=(value:string)=>Uint8Array.from(value.replace(/-/g,'').match(/.{2}/g)!.map(x=>parseInt(x,16)));
  const digest=await crypto.subtle.digest('SHA-1',new Uint8Array([...bytes(namespace),...new TextEncoder().encode(plan)]));
  const out=new Uint8Array(digest).slice(0,16);out[6]=(out[6]!&0x0f)|0x50;out[8]=(out[8]!&0x3f)|0x80;
  const hex=Array.from(out,x=>x.toString(16).padStart(2,'0')).join('');return `${hex.slice(0,8)}-${hex.slice(8,12)}-${hex.slice(12,16)}-${hex.slice(16,20)}-${hex.slice(20)}`;
}
function zone(value:unknown):string {const z=text(value,64);try{new Intl.DateTimeFormat('en',{timeZone:z}).format();}catch{throw new Error('invalid_timezone');}return z;}
/** Unlike timed recurrence, context one-shot boundaries reject gaps/folds. */
function onceBoundary(date:string,time:string,z:string,offset?:unknown):number {
  const naive=parseDate(date)+Number(time.slice(0,2))*3600000+Number(time.slice(3))*60000;
  const f=new Intl.DateTimeFormat('en-CA',{timeZone:z,year:'numeric',month:'2-digit',day:'2-digit',hour:'2-digit',minute:'2-digit',hourCycle:'h23'});
  const matches:number[]=[];
  for(let off=-14*60;off<=14*60;off+=15){const n=naive-off*60000;const p=Object.fromEntries(f.formatToParts(n).map(x=>[x.type,x.value]));if(`${p.year}-${p.month}-${p.day}T${p.hour}:${p.minute}`===`${date}T${time}`)matches.push(n);}
  if(!matches.length)throw new Error('nonexistent_local_time');
  if(offset!==undefined){if(typeof offset!=='string'||!/^[-+]\d\d:\d\d$/.test(offset))throw new Error('invalid_explicit_offset');const sign=offset[0]==='-'?-1:1;const off=sign*(Number(offset.slice(1,3))*60+Number(offset.slice(4)));const chosen=naive-off*60000;if(!matches.includes(chosen))throw new Error('offset_not_valid');return chosen;}
  if(matches.length>1)throw new Error('ambiguous_local_time_requires_offset');return matches[0]!;
}
export function validateConditionalDefinition(raw:unknown):Obj {
  const d=obj(raw);strict(d,['schema','label','timezone','delivery','stages','mode','notes','note_title','notes_preview','repeat']);
  if(d.schema!=='conditional_plan.v1')throw new Error('unsupported_conditional_schema');text(d.label);const z=zone(d.timezone);
  if(d.mode!==undefined&&!['dry_run','live'].includes(String(d.mode)))throw new Error('invalid_execution_mode');
  const delivery=d.delivery===undefined?{}:obj(d.delivery);strict(delivery,['urgency','calendar_only','alert_policy','mode']);
  if(delivery.urgency!==undefined&&!['high','low','no_urgency'].includes(String(delivery.urgency)))throw new Error('invalid_urgency');
  if(delivery.calendar_only!==undefined&&typeof delivery.calendar_only!=='boolean')throw new Error('invalid_calendar_only');
  if(delivery.alert_policy!==undefined&&!['none','vibrate','gentle','urgent','legacy_silent'].includes(String(delivery.alert_policy)))throw new Error('invalid_delivery');
  if(delivery.mode!==undefined&&!['loud','vibrate','silent'].includes(String(delivery.mode)))throw new Error('invalid_delivery');
  const normalized=resolveDelivery(delivery as DeliveryRequest);
  if(normalized.alert_policy==='legacy_silent')throw new Error('legacy_silent_context_unsupported');
  if(d.notes!==undefined&&d.notes!==null&&(typeof d.notes!=='string'||d.notes.length>2000))throw new Error('invalid_notes');
  if(d.note_title!==undefined&&d.note_title!==null&&(typeof d.note_title!=='string'||d.note_title.length>200))throw new Error('invalid_note_title');
  if(d.notes_preview!==undefined&&!['body','title'].includes(String(d.notes_preview)))throw new Error('invalid_notes_preview');
  if(!Array.isArray(d.stages)||d.stages.length<1||d.stages.length>8)throw new Error('invalid_stages');
  const ids=new Set<string>();
  const stageInputs=d.stages;
  const stages=stageInputs.map((value,i)=>{
    const s=obj(value);strict(s,['stage_id','windows','condition','expires_at']);const id=text(s.stage_id,64);if(ids.has(id))throw new Error('duplicate_stage_id');ids.add(id);
    const c=obj(s.condition);if(!kinds.has(String(c.kind)))throw new Error('unsupported_condition');
    const fields=['sustained_activity','walking_start'].includes(String(c.kind))?['kind','activity']:c.kind==='place_enter'?['kind','place','place_revision','allow_already_inside']:c.kind==='place_exit'?['kind','place','place_revision']:c.kind==='place_and_walking'?['kind','place','activity']:['kind','property','road_exit','travel_role'];strict(c,fields);
    if(['sustained_activity','walking_start','place_and_walking'].includes(String(c.kind))&&c.activity!=='WALKING')throw new Error('unsupported_activity');
    if(c.kind==='place_enter'||c.kind==='place_exit'||c.kind==='place_and_walking')text(c.place,64);
    if(c.place_revision!==undefined)integer(c.place_revision);
    if(c.kind==='property_departure_vehicle')text(c.property,64);
    if(c.kind==='place_enter'&&c.allow_already_inside!==undefined&&typeof c.allow_already_inside!=='boolean')throw new Error('invalid_inside_intent');
    if(c.kind==='property_departure_vehicle'&&c.travel_role!==undefined&&c.travel_role!=='driver_or_passenger')throw new Error('personally_driving_unsupported');
    const w={...obj(s.windows)};strict(w,['kind','date','start','end','start_offset','end_offset','start_date','end_date','max_occurrences','recurrence','dst']);
    if(!['always','once','recurring'].includes(String(w.kind)))throw new Error('invalid_windows');
    if(w.kind!=='always'){
      if(!TIME.test(String(w.start))||!TIME.test(String(w.end)))throw new Error('invalid_window_time');
      if(w.kind==='once'){
        const date=text(w.date,10);const endDate=String(w.end)<=String(w.start)?addDays(date,1):date;
        const start=onceBoundary(date,String(w.start),z,w.start_offset),end=onceBoundary(endDate,String(w.end),z,w.end_offset);
        if(end<=start||end-start>25*3600000)throw new Error('invalid_window_duration');
      }else{
        const recurrence=obj(w.recurrence);const spec={label:'window',mode:'vibrate',time_local:String(w.start),timezone:z,start_date:String(w.start_date),end_date:w.end_date,recurrence} as SeriesSpec;
        const problem=validateSeries(spec);if(problem)throw new Error(problem);
        if(w.max_occurrences!==undefined)integer(w.max_occurrences,1,3660);
        if(w.max_occurrences!==undefined&&w.end_date!==undefined&&w.end_date!==null)throw new Error('conflicting_exhaustion');
        const dst=w.dst===undefined?{gap:'skip_occurrence',overlap:'earlier_offset'}:obj(w.dst);strict(dst,['gap','overlap']);if(dst.gap!=='skip_occurrence'||dst.overlap!=='earlier_offset')throw new Error('invalid_dst_policy');w.dst=dst;
      }
    }
    if(s.expires_at!==undefined){if(w.kind!=='always')throw new Error('expires_at_requires_always_window');instant(s.expires_at);}
    if(i<stageInputs.length-1&&((w.kind==='always'&&s.expires_at===undefined)||(w.kind==='recurring'&&w.max_occurrences===undefined&&!w.end_date)))throw new Error('unreachable_fallback');
    return {...s,condition:{...c},windows:{...w}};
  });
  if(d.repeat!==undefined){
    const repeat=obj(d.repeat);
    strict(repeat,['kind','fallback']);
    const stage=stages[0]!;
    const windows=stage.windows;
    const recurrence=windows.kind==='recurring'?obj(windows.recurrence):{};
    if(repeat.kind!=='daily'||repeat.fallback!=='window_end'||d.mode!=='live'||normalized.alert_policy!=='vibrate'||
      stages.length!==1||stage.condition.kind!=='place_enter'||stage.condition.allow_already_inside===true||
      windows.kind!=='recurring'||recurrence.kind!=='daily'||(recurrence.interval!==undefined&&recurrence.interval!==1)||
      Object.keys(recurrence).some(key=>!['kind','interval'].includes(key))||windows.max_occurrences!==undefined||
      (windows.end_date!==undefined&&windows.end_date!==null))throw new Error('invalid_daily_routine');
  }
  return {...d,delivery:normalized,mode:d.mode??'dry_run',stages};
}

interface PlanRow {plan_id:string;revision:number;definition_json:string;definition_hash:string;device_id:string;grant_id:string;canceled:number;consumed:number;activation_id:string|null;created_at:string;updated_at:string}
function snapshot(row:PlanRow){return {plan_id:row.plan_id,desired_revision:row.revision,definition_json:row.definition_json,definition_hash:row.definition_hash,device_id:row.device_id,grant_id:row.grant_id,canceled:Boolean(row.canceled),consumed:Boolean(row.consumed),activation_id:row.activation_id};}
async function priorCommand(env:Env,request:string,operation:string,payload:string){const r=await env.ALARM_DB.prepare('SELECT operation,payload_json,response_json FROM conditional_commands WHERE request_id=?').bind(uuid(request)).first<{operation:string;payload_json:string;response_json:string}>();if(!r)return null;if(r.operation!==operation||r.payload_json!==payload)throw new Error('request_id_reused');return {...JSON.parse(r.response_json),duplicate:true};}
async function pinnedDefinition(env:Env,raw:unknown):Promise<Obj>{
  const d=validateConditionalDefinition(raw);
  for(const stage of d.stages as Obj[]){const c=stage.condition as Obj;for(const field of ['place','property','road_exit']){if(c[field]===undefined)continue;const ref=text(c[field],64);const p=await env.ALARM_DB.prepare('SELECT place_id,revision,definition_json FROM conditional_places WHERE place_id=? OR alias=?').bind(ref,ref).first<{place_id:string;revision:number;definition_json:string}>();if(!p)throw new Error('place_configuration_required');if(c[field+'_revision']!==undefined&&c[field+'_revision']!==p.revision)throw new Error('place_revision_conflict');const geometry=JSON.parse(p.definition_json);if((field==='property'&&geometry.category!=='property')||(field==='road_exit'&&geometry.category!=='road'))throw new Error('place_category_mismatch');if(d.mode==='live'&&geometry.calibration_status!=='calibrated')throw new Error('place_calibration_required');c[field]=p.place_id;c[field+'_revision']=p.revision;}}
  return d;
}
function validateReportPayload(kind:string,p:Obj){
  const modes=['dry_run','live'],states=['arming','wait_window','eligible','unavailable','committed','exhausted','canceled'];
  if(kind==='applied'){strict(p,['canceled','mode']);if(typeof p.canceled!=='boolean'||!modes.includes(String(p.mode)))throw new Error('invalid_conditional_payload');return;}
  if(kind==='stage'){strict(p,['stage_ordinal','state','reason']);integer(p.stage_ordinal,0,8);if(!states.includes(String(p.state))||(p.stage_ordinal===8&&p.state!=='exhausted'))throw new Error('invalid_conditional_payload');if(p.reason!==null&&p.reason!==undefined&&(typeof p.reason!=='string'||p.reason.length>64||!/^[a-z][a-z0-9_]*$/.test(p.reason)))throw new Error('invalid_conditional_payload');return;}
  if(kind==='gap'){strict(p,['reason']);if(typeof p.reason!=='string'||p.reason.length>64||!/^[a-z][a-z0-9_]*$/.test(p.reason))throw new Error('invalid_conditional_payload');return;}
  if(kind==='trigger'){strict(p,['activation_id','stage_id','occurrence_id','qualified_at','fire_at','alarm_revision','mode']);uuid(p.activation_id);text(p.stage_id,64);text(p.occurrence_id,128);instant(p.qualified_at);instant(p.fire_at);integer(p.alarm_revision);if(!modes.includes(String(p.mode)))throw new Error('invalid_conditional_payload');return;}
  if(kind==='daily_completion'){
    strict(p,['alarm_id','alarm_revision','outcome','fired_at','qualified_at']);
    uuid(p.alarm_id);integer(p.alarm_revision);instant(p.fired_at);
    if(p.outcome==='arrival')instant(p.qualified_at);
    else if(p.outcome!=='cutoff'||p.qualified_at!==undefined)throw new Error('invalid_daily_completion');
    return;
  }
  if(kind==='delivery'){
    if(p.state==='rescheduled'){
      strict(p,['activation_id','alarm_revision','fire_at','state','reason']);uuid(p.activation_id);integer(p.alarm_revision,2);instant(p.fire_at);
      if(p.reason!=='dispatch_retry')throw new Error('invalid_conditional_payload');return;
    }
    strict(p,['result','reason']);if(!['scheduled','failed','unavailable','missed'].includes(String(p.result)))throw new Error('invalid_conditional_payload');if(p.reason!==null&&p.reason!==undefined&&(typeof p.reason!=='string'||p.reason.length>64||!/^[a-z][a-z0-9_]*$/.test(p.reason)))throw new Error('invalid_conditional_payload');return;
  }
  if(kind==='canceled'){strict(p,['reason']);if(p.reason!==null&&p.reason!==undefined&&(typeof p.reason!=='string'||p.reason.length>64||!/^[a-z][a-z0-9_]*$/.test(p.reason)))throw new Error('invalid_conditional_payload');return;}
  throw new Error('invalid_conditional_event');
}
function placePins(definition:Obj){
  const pins=new Map<string,number>();for(const stage of definition.stages as Obj[]){const c=stage.condition as Obj;for(const key of ['place','property','road_exit'])if(c[key]!==undefined){const id=String(c[key]),revision=Number(c[key+'_revision']);pins.set(id,revision);}}
  return Array.from(pins,([id,revision])=>({id,revision}));
}
function placePinGuard(env:Env,pins:Array<{id:string;revision:number}>){
  const clauses=pins.map(()=>"EXISTS(SELECT 1 FROM conditional_places WHERE place_id=? AND revision=?)");
  return env.ALARM_DB.prepare(`INSERT OR REPLACE INTO conditional_transaction_guard(id,valid) VALUES(1,CASE WHEN ${clauses.length?clauses.join(' AND '):'1=1'} THEN 1 ELSE 0 END)`).bind(...pins.flatMap(p=>[p.id,p.revision]));
}
async function placePinsChanged(env:Env,pins:Array<{id:string;revision:number}>){for(const p of pins){const current=await env.ALARM_DB.prepare('SELECT revision FROM conditional_places WHERE place_id=?').bind(p.id).first<{revision:number}>();if(current?.revision!==p.revision)return true;}return false;}

interface ReportRow {kind:string;payload_json:string;observed_at:string}

async function latestLocationTrace(env:Env,plan:PlanRow){
  const row=await env.ALARM_DB.prepare("SELECT revision,device_sequence,observed_at,received_at,payload_json FROM conditional_events WHERE plan_id=? AND grant_id=? AND kind='diagnostic' ORDER BY device_sequence DESC LIMIT 1")
    .bind(plan.plan_id,plan.grant_id).first<{revision:number;device_sequence:number;observed_at:string;received_at:string;payload_json:string}>();
  if(!row)return null;
  try{
    const trace=parseDiagnosticSnapshot(JSON.parse(row.payload_json).payload,row.revision);
    if(!trace)return null;
    return {...trace,current_revision:row.revision===plan.revision,device_sequence:row.device_sequence,
      observed_at:row.observed_at,received_at:row.received_at};
  }catch{return null;}
}

const DELIVERY_OBSERVATION_LIMIT=30;
const dispatchReasons=new Set(['dispatch_retry','dispatch_deadline_elapsed','window_elapsed_before_output','arming_failed']);
async function conditionalDelivery(env:Env,planId:string,activationId:string|null,daily?:DailyCycle){
  if(!activationId)return null;
  const [activation,report,lifecycle]=await Promise.all([
    env.ALARM_DB.prepare(daily?`SELECT 'live' AS execution_mode,ca.receipt_json,a.revision AS alarm_revision,a.fire_at AS desired_fire_at,a.canceled AS alarm_canceled
      FROM conditional_daily_occurrences o JOIN alarms a USING(alarm_id) LEFT JOIN conditional_activations ca USING(plan_id)
      WHERE o.plan_id=? AND o.alarm_id=?`:
      "SELECT ca.execution_mode,ca.receipt_json,a.revision AS alarm_revision,a.fire_at AS desired_fire_at,a.canceled AS alarm_canceled FROM conditional_activations ca LEFT JOIN alarms a ON a.alarm_id=ca.activation_id WHERE ca.plan_id=? AND ca.activation_id=?")
      .bind(planId,activationId).first<{execution_mode:string;receipt_json:string|null;alarm_revision:number|null;desired_fire_at:string|null;alarm_canceled:number|null}>(),
    env.ALARM_DB.prepare("SELECT kind,payload_json,observed_at FROM conditional_events WHERE plan_id=? AND kind='delivery' ORDER BY device_sequence DESC LIMIT 1")
      .bind(planId).first<ReportRow>(),
    env.ALARM_DB.prepare("SELECT revision,state,observed_at FROM alarm_history WHERE alarm_id=? AND acknowledgement_id IS NOT NULL ORDER BY sequence DESC LIMIT ?")
      .bind(activationId,DELIVERY_OBSERVATION_LIMIT+1).all<{revision:number;state:string;observed_at:string}>(),
  ]);
  if(!activation&&!daily)return null;
  const trigger=activation?.receipt_json?JSON.parse(activation.receipt_json).payload??{}:{};
  const dispatch=report?JSON.parse(report.payload_json).payload:null;
  const acknowledgements=lifecycle.results.slice(0,DELIVERY_OBSERVATION_LIMIT).map(row=>{
    const time=Date.parse(row.observed_at);
    return {...row,observed_at:Number.isFinite(time)?new Date(time).toISOString():null};
  });
  return {
    activation_id:activationId,execution_mode:activation?.execution_mode??'live',qualified_at:trigger.qualified_at??null,
    requested_fire_at:trigger.fire_at??null,desired_fire_at:activation?.desired_fire_at??(daily?new Date(daily.cutoff_epoch_ms).toISOString():null),
    alarm_revision:activation?.alarm_revision??daily?.alarm_revision??null,
    alarm_canceled:activation?.alarm_canceled==null?null:Boolean(activation.alarm_canceled),
    ...(daily?{daily_outcome:trigger.outcome??null,reported_fired_at:trigger.fired_at??null}:{}),
    dispatch_report:report?{result:dispatch.result??dispatch.state,
      reason:dispatchReasons.has(dispatch.reason)?dispatch.reason:null,observed_at:report.observed_at}:null,
    phone_observations:acknowledgements,
    phone_observations_truncated:lifecycle.results.length>DELIVERY_OBSERVATION_LIMIT,
  };
}

async function getConditionalPlan(env:Env,planId:string){
  const r=await env.ALARM_DB.prepare('SELECT * FROM conditional_plans WHERE plan_id=?').bind(planId).first<PlanRow>();
  if(!r)throw new Error('conditional_not_found');
  const definition=JSON.parse(r.definition_json);
  const daily=definition.daily_cycle as DailyCycle|undefined;
  const [g,event,stage,h,trace,delivery]=await Promise.all([
    env.ALARM_DB.prepare('SELECT applied_revision,device_sequence FROM conditional_grants WHERE grant_id=?')
      .bind(r.grant_id).first<{applied_revision:number;device_sequence:number}>(),
    env.ALARM_DB.prepare("SELECT kind,payload_json,observed_at FROM conditional_events WHERE plan_id=? AND revision=? AND kind IN ('stage','gap','delivery') ORDER BY device_sequence DESC LIMIT 1")
      .bind(r.plan_id,r.revision).first<ReportRow>(),
    env.ALARM_DB.prepare("SELECT kind,payload_json,observed_at FROM conditional_events WHERE plan_id=? AND revision=? AND kind='stage' ORDER BY device_sequence DESC LIMIT 1")
      .bind(r.plan_id,r.revision).first<ReportRow>(),
    env.ALARM_DB.prepare('SELECT observed_at,report_json FROM health_reports WHERE key_id=?')
      .bind(r.device_id).first<{observed_at:string;report_json:string}>(),
    latestLocationTrace(env,r),
    conditionalDelivery(env,r.plan_id,r.activation_id??daily?.alarm_id??null,daily),
  ]);
  const pending=g?.applied_revision!==r.revision;
  const now=Date.now();
  const fresh=(at:number)=>at>=now-15*60_000&&at<=now+5*60_000;
  const healthFresh=Boolean(h&&Date.parse(h.observed_at)>=Date.parse(r.updated_at)&&fresh(Date.parse(h.observed_at)));
  let diagnostic:NonNullable<ReturnType<typeof contextDiagnosticsProjection>['context_diagnostics']>[number]|undefined;
  try { if(h&&healthFresh)diagnostic=contextDiagnosticsProjection(JSON.parse(h.report_json)).context_diagnostics?.find(d=>d.plan_id===r.plan_id); } catch {}
  const p=event?JSON.parse(event.payload_json).payload??{}:{};
  const stageOrdinal=stage?JSON.parse(stage.payload_json).payload.stage_ordinal:0;
  const stageKind=definition.stages?.[stageOrdinal]?.condition?.kind;
  const isLocation=locationKinds.has(stageKind);
  const currentTrace=trace?.current_revision?trace:null;
  const lastAdmitted=currentTrace?.summary.last_admitted_at;
  const locationFresh=lastAdmitted!==undefined&&lastAdmitted>=now-120_000&&lastAdmitted<=now+5_000;
  const locationState=!currentTrace?'sensing_unverified':
    currentTrace.summary.provider_state==='active'&&locationFresh&&
    diagnostic?.location_permission!==false&&diagnostic?.sensing_enabled!==false?'sensing':'location_pending';
  const state= pending?'pending_synchronization':r.canceled?'canceled':
    (p.result==='failed'||p.result==='missed')?'failed':r.consumed?'triggered':
    p.state==='exhausted'?'expired':p.state==='unavailable'||event?.kind==='gap'?'unavailable':
    p.state==='wait_window'?'waiting_window':
    isLocation&&(p.state==='eligible'||p.state==='arming'||diagnostic?.state==='ELIGIBLE')?locationState:
    p.state==='eligible'||p.state==='arming'?'armed':'accepted';
  const meanings:Record<string,string>={
    armed:'Phone applied and reported the plan eligible or arming.',
    sensing_unverified:'Phone applied the plan. Location observations for this revision have yet to reach the bridge.',
    location_pending:'Recent admitted location evidence from an active provider is pending.',
    sensing:'The phone reported recent admitted location evidence.',
    triggered:'The condition was consumed. Delivery evidence is reported separately.',
  };
  return {...snapshot(r),...(daily?{daily_cycle:daily}:{}),phone:g,pending_phone_apply:pending,location_diagnostics:trace,delivery,status:{accepted:true,state,
    meaning:meanings[state]??state,
    observation_stale:!healthFresh,phone_health_observed_at:h?.observed_at??null,last_event_observed_at:event?.observed_at??null,
    location_evidence_stale:isLocation?!locationFresh:null,sensing:diagnostic??null,delivery_activation_id:r.activation_id}};
}
export async function conditionalOwner(env:Env,id:string){
  return env.ALARM_DB.prepare(`SELECT device_id FROM conditional_plans WHERE plan_id=?
    UNION ALL SELECT device_id FROM conditional_routines WHERE routine_id=? LIMIT 1`).bind(id,id).first<{device_id:string}>();
}

export async function getConditional(env:Env,planId:string,cycleDate?:string,now=Date.now()){
  const id=uuid(planId),routine=await dailyRoutine(env,id);
  if(!routine){
    if(cycleDate!==undefined)throw new Error('invalid_cycle_date');
    return getConditionalPlan(env,id);
  }
  if(cycleDate!==undefined)parseDate(cycleDate);
  const [cycles,selected]=await Promise.all([
    env.ALARM_DB.prepare(`SELECT o.cycle_date,o.plan_id,o.alarm_id,o.window_start_epoch_ms,o.cutoff_epoch_ms,
      p.revision AS desired_revision,g.applied_revision,p.canceled,p.consumed,a.revision AS alarm_revision,
      EXISTS(SELECT 1 FROM alarm_history h WHERE h.alarm_id=a.alarm_id AND h.revision=a.revision
        AND h.state='armed' AND h.acknowledgement_id IS NOT NULL) AS cutoff_armed
      FROM conditional_daily_occurrences o JOIN conditional_plans p USING(plan_id)
      JOIN conditional_grants g ON g.grant_id=p.grant_id JOIN alarms a USING(alarm_id)
      WHERE o.routine_id=? ORDER BY o.cycle_date DESC LIMIT 35`).bind(id).all(),
    cycleDate!==undefined
      ?env.ALARM_DB.prepare('SELECT plan_id FROM conditional_daily_occurrences WHERE routine_id=? AND cycle_date=?').bind(id,cycleDate).first<{plan_id:string}>()
      :env.ALARM_DB.prepare(`SELECT o.plan_id FROM conditional_daily_occurrences o JOIN conditional_plans p USING(plan_id)
         WHERE routine_id=? ORDER BY CASE WHEN cutoff_epoch_ms>=? AND p.canceled=0 THEN 0 ELSE 1 END,
         CASE WHEN cutoff_epoch_ms>=? AND p.canceled=0 THEN cutoff_epoch_ms ELSE -cutoff_epoch_ms END LIMIT 1`)
        .bind(id,now,now).first<{plan_id:string}>(),
  ]);
  if(cycleDate!==undefined&&!selected)throw new Error('conditional_cycle_not_found');
  const cycle=selected?await getConditionalPlan(env,selected.plan_id):null;
  const pending=cycles.results.some(c=>c.applied_revision!==c.desired_revision);
  return {...routineSnapshot(routine),pending_phone_apply:pending,
    status:{accepted:true,state:routine.canceled?'canceled':cycle?.status.state??'pending_synchronization'},
    cycle,cycles:cycles.results};
}

export async function listConditional(env:Env,after='',limit=50){
  integer(limit,1,100);
  const rows=(await env.ALARM_DB.prepare(`SELECT p.plan_id,p.revision,p.definition_json,p.definition_hash,p.device_id,
    p.grant_id,p.canceled,p.consumed,p.activation_id,p.created_at,p.updated_at,NULL AS routine_id,NULL AS effective_from_date,NULL AS materialized_through
    FROM conditional_plans p WHERE p.plan_id>? AND NOT EXISTS(SELECT 1 FROM conditional_daily_occurrences o WHERE o.plan_id=p.plan_id)
    UNION ALL SELECT routine_id,revision,definition_json,definition_hash,device_id,NULL,canceled,0,NULL,created_at,updated_at,
    routine_id,effective_from_date,materialized_through FROM conditional_routines WHERE routine_id>? ORDER BY plan_id LIMIT ?`)
    .bind(after,after,limit+1).all<PlanRow&{routine_id:string|null;effective_from_date:string;materialized_through:string|null}>()).results;
  return {plans:rows.slice(0,limit).map(row=>row.routine_id?routineSnapshot({...row,routine_id:row.routine_id}):snapshot(row)),
    next_cursor:rows.length>limit?rows[limit-1]!.plan_id:null};
}
export interface WalkingAlarmInput {
  label: string;
  timezone: string;
  detection?: 'first_detected' | 'sustained';
  urgency?: Urgency;
  notes?: string | null;
  note_title?: string | null;
  notes_preview?: 'body' | 'title';
  device_id?: string;
}
/** Explicit live intent; creation fails when neither release gate permits it. */
export function createWalkingAlarm(env:Env,requestId:string,input:WalkingAlarmInput){
  strict(obj(input),['label','timezone','detection','urgency','notes','note_title','notes_preview','device_id']);
  if(input.detection!==undefined&&!['first_detected','sustained'].includes(input.detection))throw new Error('invalid_detection');
  const {device_id,urgency,detection,...details}=input;
  return createConditional(env,requestId,{
    ...details,schema:'conditional_plan.v1',mode:'live',delivery:{urgency:urgency??'no_urgency'},
    stages:[{stage_id:'walk',condition:{kind:detection==='first_detected'?'walking_start':'sustained_activity',activity:'WALKING'},windows:{kind:'always'}}],
  },device_id);
}
/** Check the designated phone, never a different device's latest health. */
async function requireWalkingStartSupport(env:Env,definition:Obj,deviceId:string){
  if(!(definition.stages as Obj[]).some(stage=>(stage.condition as Obj).kind==='walking_start'))return;
  const report=await env.ALARM_DB.prepare('SELECT report_json FROM health_reports WHERE key_id=?').bind(deviceId).first<{report_json:string}>();
  let supported=false;
  try{supported=report!==null&&contextDiagnosticsProjection(obj(JSON.parse(report.report_json))).context_first_walking_supported===true;}catch{}
  if(!supported)throw new Error('device_update_required');
}
/** Readiness is checked only when issuing new live definitions, so offline receipts remain durable. */
async function requirePlaceCrossingSupport(env:Env,definition:Obj,deviceId:string){
  if(definition.mode!=='live'||!(definition.stages as Obj[]).some(stage=>['place_enter','place_exit'].includes(String((stage.condition as Obj).kind))))return;
  const report=await env.ALARM_DB.prepare('SELECT observed_at,report_json FROM health_reports WHERE key_id=?').bind(deviceId).first<{observed_at:string;report_json:string}>();
  let capability:ReturnType<typeof contextDiagnosticsProjection>;
  try {
    const observed=report?Date.parse(report.observed_at):NaN;
    if(!Number.isFinite(observed)||observed>Date.now()+5*60_000)throw new Error('invalid_health');
    capability=contextDiagnosticsProjection(obj(JSON.parse(report!.report_json)));
  } catch { throw new Error('device_capability_unknown_sync_required'); }
  // Capability is a protocol fact, not a 15-minute presence lease. The phone
  // still gates apply/output locally; a stale report never proves armed sensing.
  if(capability.context_place_crossing_supported!==true)throw new Error('device_update_required');
  const timed=(definition.stages as Obj[]).some(s=>(s.windows as Obj).kind!=='always');
  if(timed&&capability.context_place_windows_supported!==true)throw new Error('device_place_windows_update_required');
}
/** Place edits can repin waiting plans; recheck the immutable geometry before an active live commit. */
async function requireCalibratedPlaceCrossing(env:Env,definition:Obj,stageId:string){
  for(const stage of definition.stages as Obj[]){
    if(stage.stage_id!==stageId)continue;
    const condition=stage.condition as Obj;
    if(!['place_enter','place_exit'].includes(String(condition.kind)))continue;
    const place=await env.ALARM_DB.prepare('SELECT definition_json FROM conditional_place_versions WHERE place_id=? AND revision=?').bind(condition.place,condition.place_revision).first<{definition_json:string}>();
    let calibrated=false;
    try{calibrated=place!==null&&JSON.parse(place.definition_json).calibration_status==='calibrated';}catch{}
    if(!calibrated)throw new Error('place_calibration_required');
  }
}
async function requireDailyCapability(env:Env,deviceId:string,now:number){
  const row=await env.ALARM_DB.prepare('SELECT observed_at,report_json FROM health_reports WHERE key_id=?')
    .bind(deviceId).first<{observed_at:string;report_json:string}>();
  if(!row||Date.parse(row.observed_at)<now-15*60_000||Date.parse(row.observed_at)>now+5*60_000||
    !Number.isFinite(Date.parse(row.observed_at)))throw new Error('device_daily_capability_sync_required');
  if(contextDiagnosticsProjection(JSON.parse(row.report_json))[DAILY_CAPABILITY]!==true)throw new Error('device_daily_arrival_update_required');
}

async function materializeRoutineResponse(env:Env,response:Obj,now:number){
  if(response.kind!=='daily_routine'||response.canceled)return response;
  await materializeDailyRoutine(env,String(response.plan_id),now);
  const row=await dailyRoutine(env,String(response.plan_id));
  return {...response,materialized_through:row?.materialized_through??null};
}

async function createDailyRoutine(env:Env,requestId:string,payload:string,definition:Obj,deviceId:string,now:number){
  await requireDailyCapability(env,deviceId,now);
  const id=crypto.randomUUID(),json=canonicalJson(definition),digest=await hash(json);
  const at=new Date(now).toISOString(),effective=dailyLocalDate(now,String(definition.timezone));
  const row:RoutineRow={routine_id:id,revision:1,definition_json:json,definition_hash:digest,device_id:deviceId,canceled:0,
    effective_from_date:effective,materialized_through:null,created_at:at,updated_at:at};
  const response={...routineSnapshot(row),pending_phone_apply:true,duplicate:false};
  const pins=placePins(definition);
  try{
    await env.ALARM_DB.batch([
      placePinGuard(env,pins),
      env.ALARM_DB.prepare(`INSERT OR REPLACE INTO conditional_transaction_guard(id,valid) SELECT 1,CASE WHEN
        (SELECT count(*) FROM conditional_routines WHERE device_id=? AND canceled=0)<? THEN 1 ELSE 0 END`)
        .bind(deviceId,MAX_DEVICE_DAILY_ROUTINES),
      env.ALARM_DB.prepare(`INSERT INTO conditional_routines(routine_id,revision,definition_json,definition_hash,device_id,effective_from_date,created_at,updated_at)
        VALUES(?,1,?,?,?,?,?,?)`).bind(id,json,digest,deviceId,effective,at,at),
      env.ALARM_DB.prepare('INSERT INTO conditional_commands VALUES(?,?,?,?,?)').bind(requestId,'create',payload,id,canonicalJson(response)),
    ]);
  }catch(error){
    const prior=await priorCommand(env,requestId,'create',payload);
    if(prior)return materializeRoutineResponse(env,prior,now);
    if(await placePinsChanged(env,pins))throw new Error('place_revision_conflict');
    const capacity=await env.ALARM_DB.prepare('SELECT count(*) AS n FROM conditional_routines WHERE device_id=? AND canceled=0')
      .bind(deviceId).first<{n:number}>();
    if((capacity?.n??0)>=MAX_DEVICE_DAILY_ROUTINES)throw new Error('daily_routine_capacity');
    throw error;
  }
  return materializeRoutineResponse(env,response,now);
}

export async function createConditional(env:Env,requestId:string,definition:unknown,deviceId?:string,now=Date.now()){
  const payload=canonicalJson({definition,device_id:deviceId??null});const old=await priorCommand(env,requestId,'create',payload);
  if(old)return materializeRoutineResponse(env,old,now);
  const d=await pinnedDefinition(env,definition);if(d.mode==='live'&&!conditionalLiveAllowed(env,d))throw new Error('context_output_release_required');
  const devices=(await env.ALARM_DB.prepare('SELECT key_id FROM devices WHERE revoked_at IS NULL ORDER BY key_id LIMIT 2').all<{key_id:string}>()).results;
  const target=deviceId?uuid(deviceId):devices.length===1?devices[0]!.key_id:null;if(!target)throw new Error('designated_device_required');
  if(!await env.ALARM_DB.prepare('SELECT key_id FROM devices WHERE key_id=? AND revoked_at IS NULL').bind(target).first())throw new Error('unknown_device');
  await requireWalkingStartSupport(env,d,target);
  await requirePlaceCrossingSupport(env,d,target);
  if(d.repeat!==undefined)return createDailyRoutine(env,requestId,payload,d,target,now);
  const json=canonicalJson(d),digest=await hash(json),id=crypto.randomUUID(),grant=crypto.randomUUID(),at=new Date().toISOString();
  const pins=placePins(d);
  const response={plan_id:id,desired_revision:1,definition_json:json,definition_hash:digest,device_id:target,grant_id:grant,canceled:false,consumed:false,activation_id:null,pending_phone_apply:true,duplicate:false};
  const writes:D1PreparedStatement[]=[
    placePinGuard(env,pins),
    env.ALARM_DB.prepare(`INSERT OR REPLACE INTO conditional_transaction_guard(id,valid) VALUES(1,CASE WHEN
      (SELECT count(*) FROM conditional_plans p WHERE device_id=? AND canceled=0 AND consumed=0
        AND NOT EXISTS(SELECT 1 FROM conditional_daily_occurrences o WHERE o.plan_id=p.plan_id))<20 THEN 1 ELSE 0 END)`).bind(target),
    env.ALARM_DB.prepare('INSERT INTO conditional_plans(plan_id,revision,definition_json,definition_hash,device_id,grant_id,created_at,updated_at) VALUES(?,1,?,?,?,?,?,?)').bind(id,json,digest,target,grant,at,at),
    env.ALARM_DB.prepare('INSERT INTO conditional_versions(plan_id,revision,definition_json,definition_hash) VALUES(?,1,?,?)').bind(id,json,digest),
    env.ALARM_DB.prepare('INSERT INTO conditional_grants(grant_id,plan_id,device_id) VALUES(?,?,?)').bind(grant,id,target),
    env.ALARM_DB.prepare('INSERT INTO conditional_commands VALUES(?,?,?,?,?)').bind(requestId,'create',payload,id,canonicalJson(response)),
  ];
  try{await env.ALARM_DB.batch(writes);}catch(error){if(await placePinsChanged(env,pins))throw new Error('place_revision_conflict');throw error;}return response;
}
async function updateDailyRoutine(env:Env,row:RoutineRow,requestId:string,expectedRevision:number,payload:string,patch:unknown,cancel:boolean,now:number){
  if(row.revision!==expectedRevision)throw new Error('revision_conflict');
  if(row.canceled)throw new Error('conditional_terminal');
  const previous=JSON.parse(row.definition_json) as Obj;
  const changes=obj(patch),cleaned=structuredClone(previous);
  for(const stage of cleaned.stages as Obj[])for(const key of Object.keys(stage.condition as Obj))
    if(key.endsWith('_revision'))delete (stage.condition as Obj)[key];
  const definition=cancel?previous:await pinnedDefinition(env,{...cleaned,...changes,delivery:changes.delivery??previous.delivery});
  const effective=cancel?row.effective_from_date:addDays(dailyLocalDate(now,String(definition.timezone)),1);
  if(!cancel){
    const windows=(d:Obj)=>(d.stages as Obj[])[0]!.windows as Obj;
    const prior=windows(previous),next=windows(definition);
    if(definition.repeat===undefined||definition.timezone!==previous.timezone||next.start_date!==prior.start_date)
      throw new Error('daily_routine_identity_change');
    if(next.start!==prior.start||next.end!==prior.end){
      const dates=(await env.ALARM_DB.prepare(`SELECT cycle_date FROM conditional_daily_occurrences
        WHERE routine_id=? AND cycle_date>=? AND window_start_epoch_ms>?`).bind(row.routine_id,effective,now).all<{cycle_date:string}>()).results;
      if(dates.some(date=>!dailyWindow(date.cycle_date,String(next.start),String(next.end),String(definition.timezone))))
        throw new Error('invalid_daily_window_update_gap');
    }
    if(!conditionalLiveAllowed(env,definition))throw new Error('context_output_release_required');
    await requirePlaceCrossingSupport(env,definition,row.device_id);
    await requireDailyCapability(env,row.device_id,now);
  }
  const operation=cancel?'cancel':'update',revision=expectedRevision+1,at=new Date(now).toISOString();
  const json=canonicalJson(definition),digest=await hash(json);
  const response={...routineSnapshot({...row,revision,definition_json:json,definition_hash:digest,
    canceled:cancel?1:0,effective_from_date:effective,materialized_through:cancel?row.materialized_through:null}),
    pending_phone_apply:true,duplicate:false};
  const pins=cancel?[]:placePins(definition);
  try{
    await env.ALARM_DB.batch([
      placePinGuard(env,pins),
      env.ALARM_DB.prepare(`INSERT OR REPLACE INTO conditional_transaction_guard(id,valid) SELECT 1,CASE WHEN
        EXISTS(SELECT 1 FROM conditional_routines WHERE routine_id=? AND revision=? AND canceled=0) THEN 1 ELSE 0 END`)
        .bind(row.routine_id,expectedRevision),
      ...cancel?cancelDailyCycles(env,row.routine_id,now):[],
      env.ALARM_DB.prepare(`UPDATE conditional_routines SET revision=?,definition_json=?,definition_hash=?,canceled=?,effective_from_date=?,
        materialized_through=?,updated_at=? WHERE routine_id=? AND revision=?`)
        .bind(revision,json,digest,cancel?1:0,effective,cancel?row.materialized_through:null,at,row.routine_id,expectedRevision),
      env.ALARM_DB.prepare('INSERT INTO conditional_commands VALUES(?,?,?,?,?)')
        .bind(requestId,operation,payload,row.routine_id,canonicalJson(response)),
    ]);
  }catch(error){
    const prior=await priorCommand(env,requestId,operation,payload);
    if(prior)return materializeRoutineResponse(env,prior,now);
    if(await placePinsChanged(env,pins))throw new Error('place_revision_conflict');
    if((await dailyRoutine(env,row.routine_id))?.revision!==expectedRevision)throw new Error('revision_conflict');
    throw error;
  }
  return materializeRoutineResponse(env,response,now);
}

export async function updateConditional(env:Env,requestId:string,planId:string,expectedRevision:number,patch:unknown,cancel=false,now=Date.now()){
  uuid(planId);integer(expectedRevision);const payload=canonicalJson({plan_id:planId,expected_revision:expectedRevision,patch,cancel});const operation=cancel?'cancel':'update';
  const old=await priorCommand(env,requestId,operation,payload);if(old)return materializeRoutineResponse(env,old,now);
  const routine=await dailyRoutine(env,planId);
  if(routine)return updateDailyRoutine(env,routine,requestId,expectedRevision,payload,patch,cancel,now);
  if(await env.ALARM_DB.prepare('SELECT 1 FROM conditional_daily_occurrences WHERE plan_id=?').bind(planId).first())
    throw new Error('daily_occurrence_managed_by_routine');
  const row=await env.ALARM_DB.prepare('SELECT * FROM conditional_plans WHERE plan_id=?').bind(planId).first<PlanRow>();if(!row)throw new Error('conditional_not_found');if(row.revision!==expectedRevision)throw new Error('revision_conflict');if(row.canceled&&!cancel)throw new Error('conditional_terminal');if(row.consumed&&!cancel)throw new Error('conditional_already_consumed');
  const prev=JSON.parse(row.definition_json) as Obj;const cleaned=structuredClone(prev);for(const stage of cleaned.stages as Obj[]){const c=stage.condition as Obj;for(const k of Object.keys(c))if(k.endsWith('_revision'))delete c[k];}
  const d=cancel?prev:await pinnedDefinition(env,{...cleaned,...obj(patch),delivery:obj(patch).delivery??prev.delivery});
  if(d.repeat!==undefined)throw new Error('daily_routine_identity_change');
  if(!cancel&&d.mode==='live'&&!conditionalLiveAllowed(env,d))throw new Error('context_output_release_required');
  if(!cancel){await requireWalkingStartSupport(env,d,row.device_id);await requirePlaceCrossingSupport(env,d,row.device_id);}
  const json=canonicalJson(d),digest=await hash(json),revision=expectedRevision+1,at=new Date().toISOString(),canceled=cancel?1:0;const response={...snapshot({...row,revision,definition_json:json,definition_hash:digest,canceled}),pending_phone_apply:true,duplicate:false};
  const pins=cancel?[]:placePins(d);
  const activation=cancel&&row.activation_id?await env.ALARM_DB.prepare('SELECT revision,canceled FROM alarms WHERE alarm_id=?').bind(row.activation_id).first<{revision:number;canceled:number}>():null;
  const cancelNeedsAlarm=Boolean(activation&&!activation.canceled);
  const writes:D1PreparedStatement[]=[
    env.ALARM_DB.prepare('INSERT OR REPLACE INTO conditional_transaction_guard(id,valid) VALUES(1,CASE WHEN EXISTS(SELECT 1 FROM conditional_plans WHERE plan_id=? AND revision=? AND (consumed=0 OR ?=1)) AND (?=0 OR EXISTS(SELECT 1 FROM alarms WHERE alarm_id=? AND revision=? AND canceled=0)) THEN 1 ELSE 0 END)').bind(planId,expectedRevision,canceled,cancelNeedsAlarm?1:0,row.activation_id??'',activation?.revision??0),
    placePinGuard(env,pins),
    env.ALARM_DB.prepare('INSERT INTO conditional_commands(request_id,operation,payload_json,entity_id,response_json) SELECT ?,?,?,plan_id,? FROM conditional_plans WHERE plan_id=? AND revision=? AND (consumed=0 OR ?=1)').bind(requestId,operation,payload,canonicalJson(response),planId,expectedRevision,canceled),
    env.ALARM_DB.prepare('UPDATE conditional_plans SET revision=?,definition_json=?,definition_hash=?,canceled=?,updated_at=? WHERE plan_id=? AND revision=? AND EXISTS(SELECT 1 FROM conditional_commands WHERE request_id=?)').bind(revision,json,digest,canceled,at,planId,expectedRevision,requestId),
    env.ALARM_DB.prepare('INSERT INTO conditional_versions SELECT plan_id,revision,definition_json,definition_hash,canceled FROM conditional_plans WHERE plan_id=? AND revision=? AND EXISTS(SELECT 1 FROM conditional_commands WHERE request_id=?)').bind(planId,revision,requestId),
  ];
  if(cancelNeedsAlarm&&activation){
    const alarmRevision=activation.revision+1;
    writes.push(env.ALARM_DB.prepare("UPDATE alarms SET revision=?,canceled=1,canceled_at=?,updated_at=?,snoozed_until=NULL WHERE alarm_id=? AND revision=? AND canceled=0 AND EXISTS(SELECT 1 FROM conditional_commands WHERE request_id=?)").bind(alarmRevision,at,at,row.activation_id,activation.revision,requestId));
    writes.push(env.ALARM_DB.prepare("INSERT INTO alarm_commands(command_id,request_id,alarm_id,revision,command_type,created_at) SELECT ?,?,?,?,'cancel',? WHERE EXISTS(SELECT 1 FROM conditional_commands WHERE request_id=?)").bind(crypto.randomUUID(),requestId,row.activation_id,alarmRevision,at,requestId));
    writes.push(env.ALARM_DB.prepare("INSERT INTO alarm_history(alarm_id,revision,state,observed_at,detail) SELECT ?,?,'received',?,'conditional plan canceled; device cancellation pending' WHERE EXISTS(SELECT 1 FROM conditional_commands WHERE request_id=?)").bind(row.activation_id,alarmRevision,at,requestId));
  }
  try{await env.ALARM_DB.batch(writes);}catch(error){if(!cancel&&await placePinsChanged(env,pins))throw new Error('place_revision_conflict');throw error;}
  if(!await priorCommand(env,requestId,operation,payload))throw new Error('revision_conflict');return response;
}

export async function listPlaces(env:Env){return {places:(await env.ALARM_DB.prepare('SELECT definition_json FROM conditional_places ORDER BY alias LIMIT 100').all<{definition_json:string}>()).results.map(r=>JSON.parse(r.definition_json))};}
export async function configurePlace(env:Env,requestId:string,input:unknown,expectedRevision=0,now=Date.now()){
  integer(expectedRevision,0);const raw=obj(input);strict(raw,['place_id','alias','category','center','radius_m','outer_margin_m','confirmation_radius_m','polygon','calibration_status']);
  const payload=canonicalJson({input,expected_revision:expectedRevision});const old=await priorCommand(env,requestId,'place',payload);
  if(old){
    for(const id of old.affected_routines??[])await materializeDailyRoutine(env,id,now);
    return old;
  }
  const alias=text(raw.alias,64);if(!/^[a-z][a-z0-9_ -]{0,63}$/.test(alias))throw new Error('invalid_place_alias');
  if(!['nearby','regional','property','road'].includes(String(raw.category)))throw new Error('invalid_place_category');
  const center=obj(raw.center);strict(center,['latitude','longitude']);if(typeof center.latitude!=='number'||!Number.isFinite(center.latitude)||Math.abs(center.latitude)>90||typeof center.longitude!=='number'||!Number.isFinite(center.longitude)||Math.abs(center.longitude)>180)throw new Error('invalid_place_center');
  for(const field of ['radius_m','outer_margin_m','confirmation_radius_m'])if(raw[field]!==undefined&&(typeof raw[field]!=='number'||!Number.isFinite(raw[field])||Number(raw[field])<=0||Number(raw[field])>100000))throw new Error('invalid_place_radius');
  if(typeof raw.radius_m!=='number'||!Number.isFinite(raw.radius_m)||Number(raw.radius_m)<100)throw new Error('coarse_geofence_radius_too_small');
  if(raw.polygon!==undefined){if(!Array.isArray(raw.polygon)||raw.polygon.length<3||raw.polygon.length>32)throw new Error('invalid_polygon');for(const v of raw.polygon){const p=obj(v);strict(p,['latitude','longitude']);if(typeof p.latitude!=='number'||!Number.isFinite(p.latitude)||Math.abs(p.latitude)>90||typeof p.longitude!=='number'||!Number.isFinite(p.longitude)||Math.abs(p.longitude)>180)throw new Error('invalid_polygon');}}
  if(raw.calibration_status!==undefined&&!['uncalibrated','calibrated'].includes(String(raw.calibration_status)))throw new Error('invalid_calibration');
  const id=raw.place_id===undefined?crypto.randomUUID():uuid(raw.place_id);const current=await env.ALARM_DB.prepare('SELECT revision FROM conditional_places WHERE place_id=?').bind(id).first<{revision:number}>();if((current?.revision??0)!==expectedRevision)throw new Error('revision_conflict');if(!current&&Number((await env.ALARM_DB.prepare('SELECT count(*) AS count FROM conditional_places').first<{count:number}>())?.count??0)>=100)throw new Error('place_limit_reached');
  const revision=expectedRevision+1;const d={...raw,place_id:id,revision,outer_margin_m:raw.outer_margin_m??(raw.category==='regional'?50:30),calibration_status:raw.calibration_status??'uncalibrated'};const json=canonicalJson(d),at=new Date(now).toISOString();
  const affected=(await env.ALARM_DB.prepare(`SELECT * FROM conditional_plans p WHERE canceled=0 AND consumed=0
    AND NOT EXISTS(SELECT 1 FROM conditional_daily_occurrences o WHERE o.plan_id=p.plan_id)`).all<PlanRow>())
    .results.filter(r=>(JSON.parse(r.definition_json).stages as Obj[]).some(s=>['place','property','road_exit'].some(k=>(s.condition as Obj)[k]===id)));
  const routines=(await env.ALARM_DB.prepare(`SELECT * FROM conditional_routines WHERE canceled=0
    AND json_extract(definition_json,'$.stages[0].condition.place')=?`).bind(id).all<RoutineRow>()).results;
  const response={place:d,affected_plans:affected.map(r=>r.plan_id),affected_routines:routines.map(r=>r.routine_id),duplicate:false};
  const writes:D1PreparedStatement[]=[];
  writes.push(env.ALARM_DB.prepare('INSERT OR REPLACE INTO conditional_transaction_guard(id,valid) VALUES(1,CASE WHEN COALESCE((SELECT revision FROM conditional_places WHERE place_id=?),0)=? THEN 1 ELSE 0 END)').bind(id,expectedRevision));
  writes.push(env.ALARM_DB.prepare('INSERT INTO conditional_commands VALUES(?,?,?,?,?)').bind(requestId,'place',payload,id,canonicalJson(response)));
  writes.push(env.ALARM_DB.prepare('INSERT INTO conditional_places VALUES(?,?,?,?,?) ON CONFLICT(place_id) DO UPDATE SET alias=excluded.alias,revision=excluded.revision,definition_json=excluded.definition_json,updated_at=excluded.updated_at').bind(id,alias,revision,json,at));
  writes.push(env.ALARM_DB.prepare('INSERT INTO conditional_place_versions VALUES(?,?,?)').bind(id,revision,json));
  for(const plan of affected){const def=JSON.parse(plan.definition_json);for(const s of def.stages){for(const k of ['place','property','road_exit'])if(s.condition[k]===id)s.condition[k+'_revision']=revision;}const dj=canonicalJson(def),dh=await hash(dj);
    writes.push(env.ALARM_DB.prepare('INSERT OR REPLACE INTO conditional_transaction_guard(id,valid) VALUES(1,CASE WHEN EXISTS(SELECT 1 FROM conditional_plans WHERE plan_id=? AND revision=? AND consumed=0 AND canceled=0) THEN 1 ELSE 0 END)').bind(plan.plan_id,plan.revision));
    writes.push(env.ALARM_DB.prepare('UPDATE conditional_plans SET revision=revision+1,definition_json=?,definition_hash=?,updated_at=? WHERE plan_id=? AND revision=?').bind(dj,dh,at,plan.plan_id,plan.revision));
    writes.push(env.ALARM_DB.prepare('INSERT INTO conditional_versions SELECT plan_id,revision,definition_json,definition_hash,canceled FROM conditional_plans WHERE plan_id=?').bind(plan.plan_id));
  }
  for(const routine of routines){
    const definition=JSON.parse(routine.definition_json);
    definition.stages[0].condition.place_revision=revision;
    const json=canonicalJson(definition),effective=addDays(dailyLocalDate(now,definition.timezone),1);
    writes.push(env.ALARM_DB.prepare(`INSERT OR REPLACE INTO conditional_transaction_guard(id,valid) SELECT 1,CASE WHEN
      EXISTS(SELECT 1 FROM conditional_routines WHERE routine_id=? AND revision=? AND canceled=0) THEN 1 ELSE 0 END`)
      .bind(routine.routine_id,routine.revision));
    writes.push(env.ALARM_DB.prepare(`UPDATE conditional_routines SET revision=revision+1,definition_json=?,definition_hash=?,
      effective_from_date=?,materialized_through=NULL,updated_at=? WHERE routine_id=? AND revision=?`)
      .bind(json,await hash(json),effective,at,routine.routine_id,routine.revision));
  }
  await env.ALARM_DB.batch(writes);
  for(const routine of routines)await materializeDailyRoutine(env,routine.routine_id,now);
  return response;
}

function encodeCursor(value:string){return btoa(value).replace(/\+/g,'-').replace(/\//g,'_').replace(/=+$/g,'');}
function decodeCursor(value:string,deviceId:string){try{const decoded=atob(value.replace(/-/g,'+').replace(/_/g,'/')+'==='.slice((value.length+3)%4));const c=JSON.parse(decoded) as {v?:number;device?:string;after?:string};if(c.v!==1||c.device!==deviceId||typeof c.after!=='string'||!UUID.test(c.after))throw new Error();return c.after;}catch{throw new Error('invalid_conditional_cursor');}}
export async function conditionalDesired(env:Env,deviceId:string,cursor?:string,includeDaily=false,now=Date.now()){
  uuid(deviceId);
  const after=cursor?decodeCursor(cursor,deviceId):'';
  const rows=(await env.ALARM_DB.prepare(`SELECT p.* FROM conditional_plans p LEFT JOIN conditional_daily_occurrences o ON o.plan_id=p.plan_id
    WHERE p.device_id=? AND p.plan_id>? AND (o.plan_id IS NULL OR (?=1 AND o.cutoff_epoch_ms>=?))
    ORDER BY p.plan_id LIMIT 21`).bind(deviceId,after,includeDaily?1:0,now-7*86_400_000).all<PlanRow>()).results;
  const page=rows.slice(0,20);
  const pins=new Set<string>(),places:Obj[]=[];
  // Include last applied pinned geometry as well while a newer definition is pending.
  for(const row of page){const versions=(await env.ALARM_DB.prepare('SELECT definition_json FROM conditional_versions WHERE plan_id=? AND (revision=? OR revision=(SELECT applied_revision FROM conditional_grants WHERE grant_id=?))').bind(row.plan_id,row.revision,row.grant_id).all<{definition_json:string}>()).results;
    for(const v of versions)for(const stage of JSON.parse(v.definition_json).stages){for(const k of ['place','property','road_exit'])if(stage.condition[k]){const id=stage.condition[k],rev=stage.condition[k+'_revision'],key=id+':'+rev;if(pins.has(key))continue;pins.add(key);const p=await env.ALARM_DB.prepare('SELECT definition_json FROM conditional_place_versions WHERE place_id=? AND revision=?').bind(id,rev).first<{definition_json:string}>();if(p)places.push(JSON.parse(p.definition_json));}}
  }
  return {version:'1',plans:page.map(snapshot),places,next_cursor:rows.length>20?encodeCursor(JSON.stringify({v:1,device:deviceId,after:page[page.length-1]!.plan_id})):null};
}

export interface ConditionalReport {plan_id:string;grant_id:string;device_sequence:number;kind:string;revision:number;definition_hash:string;payload:Obj;observed_at:string}

// Keep complete recent snapshots for investigation and a longer bounded retry window.
// Older diagnostic sequence numbers below the grant cursor cannot be reused.
async function diagnosticRetention(env:Env,planId:string){
  const previous=await env.ALARM_DB.prepare("SELECT device_sequence,payload_json FROM conditional_events WHERE plan_id=? AND kind='diagnostic' ORDER BY device_sequence DESC LIMIT 1 OFFSET ?")
    .bind(planId,DIAGNOSTIC_SNAPSHOT_LIMIT-1).first<{device_sequence:number;payload_json:string}>();
  const writes:D1PreparedStatement[]=[];
  if(previous&&previous.payload_json.startsWith('{')){
    writes.push(env.ALARM_DB.prepare("UPDATE conditional_events SET payload_json=? WHERE plan_id=? AND device_sequence=? AND kind='diagnostic'")
      .bind(await hash(previous.payload_json),planId,previous.device_sequence));
  }
  writes.push(env.ALARM_DB.prepare("DELETE FROM conditional_events WHERE plan_id=? AND kind='diagnostic' AND device_sequence<COALESCE((SELECT device_sequence FROM conditional_events WHERE plan_id=? AND kind='diagnostic' ORDER BY device_sequence DESC LIMIT 1 OFFSET ?),0)")
    .bind(planId,planId,DIAGNOSTIC_RECEIPT_LIMIT-1));
  return writes;
}

export async function ingestConditionalReports(env:Env,deviceId:string,input:unknown,now=Date.now()){
  const envelope=obj(input);strict(envelope,['version','events']);if(envelope.version!=='1'||!Array.isArray(envelope.events)||envelope.events.length>50)throw new Error('invalid_conditional_reports');
  const cursors:Obj={};
  for(const raw of envelope.events){
    const e=obj(raw);
    strict(e,['plan_id','grant_id','device_sequence','kind','revision','definition_hash','payload','observed_at']);
    const planId=uuid(e.plan_id),grantId=uuid(e.grant_id),sequence=integer(e.device_sequence),revision=integer(e.revision);
    instant(e.observed_at);
    if(typeof e.kind!=='string'||!eventKinds.has(e.kind)||typeof e.definition_hash!=='string'||!/^[0-9a-f]{64}$/.test(e.definition_hash))throw new Error('invalid_conditional_event');
    const p=obj(e.payload),isDiagnostic=e.kind==='diagnostic';
    if(isDiagnostic){
      if(!parseDiagnosticSnapshot(p,revision))throw new Error('invalid_conditional_diagnostic');
    }else validateReportPayload(e.kind,p);
    if(canonicalJson(p).length>(isDiagnostic?MAX_DIAGNOSTIC_PAYLOAD:8000))throw new Error('conditional_payload_too_large');
    const grant=await env.ALARM_DB.prepare('SELECT * FROM conditional_grants WHERE grant_id=? AND plan_id=? AND device_id=?')
      .bind(grantId,planId,deviceId).first<{device_sequence:number;applied_revision:number;applied_canceled:number}>();
    if(!grant)throw new Error('grant_not_authorized');
    const serialized=canonicalJson(e);
    const duplicate=await env.ALARM_DB.prepare('SELECT kind,payload_json FROM conditional_events WHERE plan_id=? AND device_sequence=?')
      .bind(planId,sequence).first<{kind:string;payload_json:string}>();
    if(duplicate){
      const compact=duplicate.kind==='diagnostic'&&/^[0-9a-f]{64}$/.test(duplicate.payload_json);
      if(duplicate.payload_json!==(compact?await hash(serialized):serialized))throw new Error('event_id_reused');
      cursors[planId]=Math.max(grant.device_sequence,sequence);
      continue;
    }
    if(sequence!==grant.device_sequence+1)throw new Error('conditional_sequence_gap');
    const version=await env.ALARM_DB.prepare('SELECT * FROM conditional_versions WHERE plan_id=? AND revision=? AND definition_hash=?').bind(e.plan_id,revision,e.definition_hash).first<{definition_json:string;canceled:number}>();if(!version)throw new Error('conditional_revision_conflict');
    const definition=JSON.parse(version.definition_json) as Obj;
    const daily=definition.daily_cycle as DailyCycle|undefined;
    if(daily&&['trigger','delivery'].includes(e.kind))throw new Error('daily_completion_required');
    if(e.kind==='stage'){
      const stageCount=(definition.stages as unknown[]).length;
      if(p.state==='exhausted'?p.stage_ordinal!==stageCount:Number(p.stage_ordinal)>=stageCount)throw new Error('invalid_conditional_stage');
    }
    if(e.kind==='applied'){if(revision<grant.applied_revision)throw new Error('stale_applied_revision');}
    else if(e.kind==='daily_completion'&&revision<grant.applied_revision){
      const applied=await env.ALARM_DB.prepare("SELECT 1 FROM conditional_events WHERE plan_id=? AND grant_id=? AND revision=? AND kind='applied' LIMIT 1")
        .bind(planId,grantId,revision).first();
      if(!applied)throw new Error('stale_conditional_event');
    }
    else if(revision!==grant.applied_revision||(grant.applied_canceled&&['trigger','stage'].includes(String(e.kind))))throw new Error('stale_conditional_event');
    const at=new Date(now).toISOString(),writes:D1PreparedStatement[]=[env.ALARM_DB.prepare('INSERT OR REPLACE INTO conditional_transaction_guard(id,valid) VALUES(1,CASE WHEN EXISTS(SELECT 1 FROM conditional_grants WHERE grant_id=? AND device_id=? AND device_sequence=?) THEN 1 ELSE 0 END)').bind(e.grant_id,deviceId,sequence-1)];
    writes.push(env.ALARM_DB.prepare('INSERT INTO conditional_events VALUES(?,?,?,?,?,?,?,?)').bind(e.plan_id,sequence,e.grant_id,revision,e.kind,serialized,e.observed_at,at));
    if(isDiagnostic)writes.push(...await diagnosticRetention(env,planId));
    if(e.kind==='daily_completion'){
      if(!daily||version.canceled||p.alarm_id!==daily.alarm_id||p.alarm_revision!==daily.alarm_revision)
        throw new Error('daily_alarm_binding_mismatch');
      const fired=instant(p.fired_at),observed=instant(e.observed_at);
      const arrival=p.outcome==='arrival',qualified=arrival?instant(p.qualified_at):null;
      if(fired>observed||fired>now+5*60_000||fired<daily.window_start_epoch_ms||
        (arrival?(qualified!<daily.window_start_epoch_ms||qualified!>fired||fired>=daily.cutoff_epoch_ms):fired<daily.cutoff_epoch_ms))
        throw new Error('invalid_daily_completion_time');
      const binding=await env.ALARM_DB.prepare('SELECT alarm_id FROM conditional_daily_occurrences WHERE plan_id=? AND routine_id=? AND cycle_date=?')
        .bind(planId,daily.routine_id,daily.cycle_date).first<{alarm_id:string}>();
      if(binding?.alarm_id!==daily.alarm_id)throw new Error('daily_alarm_binding_mismatch');
      const current=await env.ALARM_DB.prepare('SELECT activation_id FROM conditional_activations WHERE plan_id=?')
        .bind(planId).first<{activation_id:string}>();
      if(current)throw new Error('conditional_terminal');
      writes.push(env.ALARM_DB.prepare("INSERT INTO conditional_activations VALUES(?,?,?,'live')").bind(planId,daily.alarm_id,serialized));
      writes.push(...recordDailyAlarmFire(env,daily.alarm_id,daily.alarm_revision,fired,at));
    }
    if(e.kind==='trigger'){
      const def=definition,activationId=uuid(p.activation_id);if(activationId!==await conditionalActivationId(String(e.plan_id)))throw new Error('activation_id_conflict');
      if(p.mode!==def.mode)throw new Error('execution_mode_conflict');const qualified=instant(p.qualified_at),fire=instant(p.fire_at);if(p.alarm_revision!==1||fire<qualified||fire-qualified>120000||qualified>instant(e.observed_at)+5000)throw new Error('invalid_trigger_time');if(!(def.stages as Obj[]).some(s=>s.stage_id===p.stage_id))throw new Error('invalid_stage');
      const current=await env.ALARM_DB.prepare('SELECT revision,canceled,consumed FROM conditional_plans WHERE plan_id=?').bind(e.plan_id).first<{revision:number;canceled:number;consumed:number}>();
      if(!current||current.revision<revision||current.consumed)throw new Error('conditional_terminal');
      const historical=current.revision>revision||Boolean(current.canceled);
      if(!historical&&p.mode==='live'){
        if(!conditionalLiveAllowed(env,def))throw new Error('context_output_release_required');
        await requireCalibratedPlaceCrossing(env,def,String(p.stage_id));
      }
      // The plan revision/canceled check is repeated inside the transaction.
      // If cancellation wins the race, retain the receipt but do not insert an
      // active canonical alarm. If activation wins, cancellation advances the
      // alarm revision and cancels that desired row in its own batch.
      writes.push(env.ALARM_DB.prepare('INSERT OR REPLACE INTO conditional_transaction_guard(id,valid) VALUES(1,CASE WHEN EXISTS(SELECT 1 FROM conditional_plans WHERE plan_id=? AND revision>=? AND consumed=0) THEN 1 ELSE 0 END)').bind(e.plan_id,revision));
      writes.push(env.ALARM_DB.prepare('INSERT INTO conditional_activations VALUES(?,?,?,?)').bind(e.plan_id,p.activation_id,serialized,p.mode));
      writes.push(env.ALARM_DB.prepare('UPDATE conditional_plans SET consumed=1,activation_id=? WHERE plan_id=? AND revision>=? AND consumed=0').bind(p.activation_id,e.plan_id,revision));
      if(p.mode==='live'){
        const delivery=resolveDelivery(def.delivery as DeliveryRequest);const notes=typeof def.notes==='string'?def.notes:null;
        writes.push(env.ALARM_DB.prepare("INSERT INTO alarms(alarm_id,revision,fire_at,fire_at_epoch_ms,display_timezone,label,mode,alert_policy,notes,note_title,notes_preview,created_at,updated_at) SELECT ?,1,?,?,?,?,?,?,?,?,?,?,? WHERE EXISTS(SELECT 1 FROM conditional_plans WHERE plan_id=? AND revision=? AND canceled=0 AND consumed=1 AND activation_id=?)").bind(p.activation_id,p.fire_at,fire,def.timezone,def.label,delivery.mode,delivery.alert_policy,notes,def.note_title??null,def.notes_preview??'body',at,at,e.plan_id,revision,p.activation_id));
        writes.push(env.ALARM_DB.prepare("INSERT INTO alarm_commands(command_id,request_id,alarm_id,revision,command_type,created_at) SELECT ?,?,?,1,'schedule',? WHERE EXISTS(SELECT 1 FROM alarms WHERE alarm_id=? AND revision=1 AND canceled=0)").bind(crypto.randomUUID(),String(p.activation_id),p.activation_id,at,p.activation_id));
        writes.push(env.ALARM_DB.prepare("INSERT INTO alarm_history(alarm_id,revision,state,observed_at,detail) SELECT ?,1,'received',?,'conditional trigger committed; delivery observations separate' WHERE EXISTS(SELECT 1 FROM alarms WHERE alarm_id=? AND revision=1 AND canceled=0)").bind(p.activation_id,e.observed_at,p.activation_id));
        // A trigger can arrive after a remote cancellation while the phone was
        // offline. Keep a canceled canonical row so the real, older-revision
        // lifecycle observations from that phone have a known owner and can be
        // recorded. This row carries the scheduled fire time only; actual
        // FIRED/output observations still come exclusively from device reports.
        writes.push(env.ALARM_DB.prepare("UPDATE alarms SET revision=CASE WHEN revision<2 THEN 2 ELSE revision+1 END,canceled=1,canceled_at=?,updated_at=?,snoozed_until=NULL WHERE alarm_id=? AND canceled=0 AND EXISTS(SELECT 1 FROM conditional_plans WHERE plan_id=? AND (revision>? OR canceled=1))").bind(at,at,p.activation_id,e.plan_id,revision));
        writes.push(env.ALARM_DB.prepare("INSERT INTO alarms(alarm_id,revision,fire_at,fire_at_epoch_ms,display_timezone,label,mode,alert_policy,notes,note_title,notes_preview,canceled,created_at,updated_at,canceled_at) SELECT ?,2,?,?,?,?,?,?,?, ?,?,1,?,?,? WHERE EXISTS(SELECT 1 FROM conditional_plans WHERE plan_id=? AND (revision>? OR canceled=1)) AND NOT EXISTS(SELECT 1 FROM alarms WHERE alarm_id=?)").bind(p.activation_id,p.fire_at,fire,def.timezone,def.label,delivery.mode,delivery.alert_policy,notes,def.note_title??null,def.notes_preview??'body',at,at,at,e.plan_id,revision,p.activation_id));
      }
    }
    if(e.kind==='delivery'&&p.state==='rescheduled'){
      const activationId=uuid(p.activation_id),nextRevision=integer(p.alarm_revision,2),nextFire=instant(p.fire_at),observed=instant(e.observed_at);
      if(nextFire<observed||nextFire-observed>120000)throw new Error('invalid_dispatch_retry_time');
      const activation=await env.ALARM_DB.prepare('SELECT activation_id,execution_mode FROM conditional_activations WHERE plan_id=?').bind(e.plan_id).first<{activation_id:string;execution_mode:string}>();
      if(!activation||activation.activation_id!==activationId||activation.execution_mode!=='live')throw new Error('conditional_activation_conflict');
      // A dispatch retry is a new canonical revision only while the activation
      // remains live and no device lifecycle evidence says it was armed or ran.
      // The event itself is retained even when cancellation or lifecycle state
      // wins this race.
      writes.push(env.ALARM_DB.prepare("UPDATE alarms SET revision=?,fire_at=?,fire_at_epoch_ms=?,updated_at=? WHERE alarm_id=? AND revision=? AND canceled=0 AND EXISTS(SELECT 1 FROM conditional_plans WHERE plan_id=? AND canceled=0) AND NOT EXISTS(SELECT 1 FROM alarm_history WHERE alarm_id=? AND state IN ('armed','fired','output_started','sound_started','vibration_started','snoozed','dismissed','cancelled','failed'))").bind(nextRevision,p.fire_at,nextFire,at,activationId,nextRevision-1,e.plan_id,activationId));
    }
    writes.push(e.kind==='applied'?env.ALARM_DB.prepare('UPDATE conditional_grants SET device_sequence=?,applied_revision=?,applied_canceled=? WHERE grant_id=? AND device_sequence=?').bind(sequence,revision,version.canceled,e.grant_id,sequence-1):env.ALARM_DB.prepare('UPDATE conditional_grants SET device_sequence=? WHERE grant_id=? AND device_sequence=?').bind(sequence,e.grant_id,sequence-1));
    await env.ALARM_DB.batch(writes);cursors[String(e.plan_id)]=sequence;
  }
  return {version:'1',cursors};
}
