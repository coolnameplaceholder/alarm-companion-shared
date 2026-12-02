import type { Env } from './types.ts';
import { resolveDelivery, type AlertPolicy, type DeliveryRequest, type Urgency } from './delivery.ts';
import { addDays, parseDate, validateSeries, type SeriesSpec } from './recurrence.ts';
import { conditionalLiveAllowed } from './conditional-release.ts';
import { contextDiagnosticsProjection } from './context-diagnostics.ts';

type Obj = Record<string, unknown>;
const UUID=/^[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i;
const TIME=/^([01]\d|2[0-3]):[0-5]\d$/;
const kinds=new Set(['sustained_activity','walking_start','place_enter','place_exit','place_and_walking','property_departure_vehicle']);
const eventKinds=new Set(['applied','stage','trigger','delivery','gap','canceled']);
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
  const d=obj(raw);strict(d,['schema','label','timezone','delivery','stages','mode','notes','note_title','notes_preview']);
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
    const fields=['sustained_activity','walking_start'].includes(String(c.kind))?['kind','activity']:c.kind==='place_enter'?['kind','place','allow_already_inside']:c.kind==='place_exit'?['kind','place']:c.kind==='place_and_walking'?['kind','place','activity']:['kind','property','road_exit','travel_role'];strict(c,fields);
    if(['sustained_activity','walking_start','place_and_walking'].includes(String(c.kind))&&c.activity!=='WALKING')throw new Error('unsupported_activity');
    if(c.kind==='place_enter'||c.kind==='place_exit'||c.kind==='place_and_walking')text(c.place,64);
    if(c.kind==='property_departure_vehicle')text(c.property,64);
    if(c.kind==='place_enter'&&c.allow_already_inside!==undefined&&typeof c.allow_already_inside!=='boolean')throw new Error('invalid_inside_intent');
    if(c.kind==='property_departure_vehicle'&&c.travel_role!==undefined&&c.travel_role!=='driver_or_passenger')throw new Error('personally_driving_unsupported');
    const w=obj(s.windows);strict(w,['kind','date','start','end','start_offset','end_offset','start_date','end_date','max_occurrences','recurrence','dst']);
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
    if(s.expires_at!==undefined)instant(s.expires_at);
    if(i<stageInputs.length-1&&((w.kind==='always'&&s.expires_at===undefined)||(w.kind==='recurring'&&w.max_occurrences===undefined&&!w.end_date)))throw new Error('unreachable_fallback');
    return {...s,condition:{...c},windows:{...w}};
  });
  return {...d,delivery:normalized,mode:d.mode??'dry_run',stages};
}

interface PlanRow {plan_id:string;revision:number;definition_json:string;definition_hash:string;device_id:string;grant_id:string;canceled:number;consumed:number;activation_id:string|null;created_at:string;updated_at:string}
function snapshot(row:PlanRow){return {plan_id:row.plan_id,desired_revision:row.revision,definition_json:row.definition_json,definition_hash:row.definition_hash,device_id:row.device_id,grant_id:row.grant_id,canceled:Boolean(row.canceled),consumed:Boolean(row.consumed),activation_id:row.activation_id};}
async function priorCommand(env:Env,request:string,operation:string,payload:string){const r=await env.ALARM_DB.prepare('SELECT operation,payload_json,response_json FROM conditional_commands WHERE request_id=?').bind(uuid(request)).first<{operation:string;payload_json:string;response_json:string}>();if(!r)return null;if(r.operation!==operation||r.payload_json!==payload)throw new Error('request_id_reused');return {...JSON.parse(r.response_json),duplicate:true};}
async function pinnedDefinition(env:Env,raw:unknown):Promise<Obj>{
  const d=validateConditionalDefinition(raw);
  for(const stage of d.stages as Obj[]){const c=stage.condition as Obj;for(const field of ['place','property','road_exit']){if(c[field]===undefined)continue;const ref=text(c[field],64);const p=await env.ALARM_DB.prepare('SELECT place_id,revision,definition_json FROM conditional_places WHERE place_id=? OR alias=?').bind(ref,ref).first<{place_id:string;revision:number;definition_json:string}>();if(!p)throw new Error('place_configuration_required');const geometry=JSON.parse(p.definition_json);if((field==='property'&&geometry.category!=='property')||(field==='road_exit'&&geometry.category!=='road'))throw new Error('place_category_mismatch');if(d.mode==='live'&&geometry.calibration_status!=='calibrated')throw new Error('place_calibration_required');c[field]=p.place_id;c[field+'_revision']=p.revision;}}
  return d;
}
function validateReportPayload(kind:string,p:Obj){
  const modes=['dry_run','live'],states=['arming','wait_window','eligible','unavailable','committed','exhausted','canceled'];
  if(kind==='applied'){strict(p,['canceled','mode']);if(typeof p.canceled!=='boolean'||!modes.includes(String(p.mode)))throw new Error('invalid_conditional_payload');return;}
  if(kind==='stage'){strict(p,['stage_ordinal','state','reason']);integer(p.stage_ordinal,0,8);if(!states.includes(String(p.state))||(p.stage_ordinal===8&&p.state!=='exhausted'))throw new Error('invalid_conditional_payload');if(p.reason!==null&&p.reason!==undefined&&(typeof p.reason!=='string'||p.reason.length>64||!/^[a-z][a-z0-9_]*$/.test(p.reason)))throw new Error('invalid_conditional_payload');return;}
  if(kind==='gap'){strict(p,['reason']);if(typeof p.reason!=='string'||p.reason.length>64||!/^[a-z][a-z0-9_]*$/.test(p.reason))throw new Error('invalid_conditional_payload');return;}
  if(kind==='trigger'){strict(p,['activation_id','stage_id','occurrence_id','qualified_at','fire_at','alarm_revision','mode']);uuid(p.activation_id);text(p.stage_id,64);text(p.occurrence_id,128);instant(p.qualified_at);instant(p.fire_at);integer(p.alarm_revision);if(!modes.includes(String(p.mode)))throw new Error('invalid_conditional_payload');return;}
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
export async function getConditional(env:Env,planId:string){const r=await env.ALARM_DB.prepare('SELECT * FROM conditional_plans WHERE plan_id=?').bind(uuid(planId)).first<PlanRow>();if(!r)throw new Error('conditional_not_found');const g=await env.ALARM_DB.prepare('SELECT applied_revision,device_sequence FROM conditional_grants WHERE grant_id=?').bind(r.grant_id).first();return {...snapshot(r),phone:g,pending_phone_apply:(g as {applied_revision?:number}|null)?.applied_revision!==r.revision};}
export async function listConditional(env:Env,after='',limit=50){integer(limit,1,100);const rows=(await env.ALARM_DB.prepare('SELECT * FROM conditional_plans WHERE plan_id>? ORDER BY plan_id LIMIT ?').bind(after,limit+1).all<PlanRow>()).results;return {plans:rows.slice(0,limit).map(snapshot),next_cursor:rows.length>limit?rows[limit-1]!.plan_id:null};}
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
  let supported=false;
  try{
    const observed=report?Date.parse(report.observed_at):NaN,now=Date.now();
    supported=report!==null&&Number.isFinite(observed)&&observed>=now-15*60_000&&observed<=now+5*60_000&&
      contextDiagnosticsProjection(obj(JSON.parse(report.report_json))).context_place_crossing_supported===true;
  }catch{}
  if(!supported)throw new Error('device_update_required');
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
export async function createConditional(env:Env,requestId:string,definition:unknown,deviceId?:string){
  const payload=canonicalJson({definition,device_id:deviceId??null});const old=await priorCommand(env,requestId,'create',payload);if(old)return old;
  const d=await pinnedDefinition(env,definition);if(d.mode==='live'&&!conditionalLiveAllowed(env,d))throw new Error('context_output_release_required');
  const devices=(await env.ALARM_DB.prepare('SELECT key_id FROM devices WHERE revoked_at IS NULL ORDER BY key_id LIMIT 2').all<{key_id:string}>()).results;
  const target=deviceId?uuid(deviceId):devices.length===1?devices[0]!.key_id:null;if(!target)throw new Error('designated_device_required');
  if(!await env.ALARM_DB.prepare('SELECT key_id FROM devices WHERE key_id=? AND revoked_at IS NULL').bind(target).first())throw new Error('unknown_device');
  await requireWalkingStartSupport(env,d,target);
  await requirePlaceCrossingSupport(env,d,target);
  const json=canonicalJson(d),digest=await hash(json),id=crypto.randomUUID(),grant=crypto.randomUUID(),at=new Date().toISOString();
  const pins=placePins(d);
  const response={plan_id:id,desired_revision:1,definition_json:json,definition_hash:digest,device_id:target,grant_id:grant,canceled:false,consumed:false,activation_id:null,pending_phone_apply:true,duplicate:false};
  const writes:D1PreparedStatement[]=[
    placePinGuard(env,pins),
    env.ALARM_DB.prepare("INSERT OR REPLACE INTO conditional_transaction_guard(id,valid) VALUES(1,CASE WHEN (SELECT count(*) FROM conditional_plans WHERE device_id=? AND canceled=0 AND consumed=0)<20 THEN 1 ELSE 0 END)").bind(target),
    env.ALARM_DB.prepare('INSERT INTO conditional_plans(plan_id,revision,definition_json,definition_hash,device_id,grant_id,created_at,updated_at) VALUES(?,1,?,?,?,?,?,?)').bind(id,json,digest,target,grant,at,at),
    env.ALARM_DB.prepare('INSERT INTO conditional_versions(plan_id,revision,definition_json,definition_hash) VALUES(?,1,?,?)').bind(id,json,digest),
    env.ALARM_DB.prepare('INSERT INTO conditional_grants(grant_id,plan_id,device_id) VALUES(?,?,?)').bind(grant,id,target),
    env.ALARM_DB.prepare('INSERT INTO conditional_commands VALUES(?,?,?,?,?)').bind(requestId,'create',payload,id,canonicalJson(response)),
  ];
  try{await env.ALARM_DB.batch(writes);}catch(error){if(await placePinsChanged(env,pins))throw new Error('place_revision_conflict');throw error;}return response;
}
export async function updateConditional(env:Env,requestId:string,planId:string,expectedRevision:number,patch:unknown,cancel=false){
  uuid(planId);integer(expectedRevision);const payload=canonicalJson({plan_id:planId,expected_revision:expectedRevision,patch,cancel});const operation=cancel?'cancel':'update';const old=await priorCommand(env,requestId,operation,payload);if(old)return old;
  const row=await env.ALARM_DB.prepare('SELECT * FROM conditional_plans WHERE plan_id=?').bind(planId).first<PlanRow>();if(!row)throw new Error('conditional_not_found');if(row.revision!==expectedRevision)throw new Error('revision_conflict');if(row.canceled&&!cancel)throw new Error('conditional_terminal');if(row.consumed&&!cancel)throw new Error('conditional_already_consumed');
  const prev=JSON.parse(row.definition_json) as Obj;const cleaned=structuredClone(prev);for(const stage of cleaned.stages as Obj[]){const c=stage.condition as Obj;for(const k of Object.keys(c))if(k.endsWith('_revision'))delete c[k];}
  const d=cancel?prev:await pinnedDefinition(env,{...cleaned,...obj(patch),delivery:obj(patch).delivery??prev.delivery});if(!cancel&&d.mode==='live'&&!conditionalLiveAllowed(env,d))throw new Error('context_output_release_required');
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
export async function configurePlace(env:Env,requestId:string,input:unknown,expectedRevision=0){
  integer(expectedRevision,0);const raw=obj(input);strict(raw,['place_id','alias','category','center','radius_m','outer_margin_m','confirmation_radius_m','polygon','calibration_status']);
  const payload=canonicalJson({input,expected_revision:expectedRevision});const old=await priorCommand(env,requestId,'place',payload);if(old)return old;
  const alias=text(raw.alias,64);if(!/^[a-z][a-z0-9_ -]{0,63}$/.test(alias))throw new Error('invalid_place_alias');
  if(!['nearby','regional','property','road'].includes(String(raw.category)))throw new Error('invalid_place_category');
  const center=obj(raw.center);strict(center,['latitude','longitude']);if(typeof center.latitude!=='number'||!Number.isFinite(center.latitude)||Math.abs(center.latitude)>90||typeof center.longitude!=='number'||!Number.isFinite(center.longitude)||Math.abs(center.longitude)>180)throw new Error('invalid_place_center');
  for(const field of ['radius_m','outer_margin_m','confirmation_radius_m'])if(raw[field]!==undefined&&(typeof raw[field]!=='number'||!Number.isFinite(raw[field])||Number(raw[field])<=0||Number(raw[field])>100000))throw new Error('invalid_place_radius');
  if(typeof raw.radius_m!=='number'||!Number.isFinite(raw.radius_m)||Number(raw.radius_m)<100)throw new Error('coarse_geofence_radius_too_small');
  if(raw.polygon!==undefined){if(!Array.isArray(raw.polygon)||raw.polygon.length<3||raw.polygon.length>32)throw new Error('invalid_polygon');for(const v of raw.polygon){const p=obj(v);strict(p,['latitude','longitude']);if(typeof p.latitude!=='number'||!Number.isFinite(p.latitude)||Math.abs(p.latitude)>90||typeof p.longitude!=='number'||!Number.isFinite(p.longitude)||Math.abs(p.longitude)>180)throw new Error('invalid_polygon');}}
  if(raw.calibration_status!==undefined&&!['uncalibrated','calibrated'].includes(String(raw.calibration_status)))throw new Error('invalid_calibration');
  const id=raw.place_id===undefined?crypto.randomUUID():uuid(raw.place_id);const current=await env.ALARM_DB.prepare('SELECT revision FROM conditional_places WHERE place_id=?').bind(id).first<{revision:number}>();if((current?.revision??0)!==expectedRevision)throw new Error('revision_conflict');if(!current&&Number((await env.ALARM_DB.prepare('SELECT count(*) AS count FROM conditional_places').first<{count:number}>())?.count??0)>=100)throw new Error('place_limit_reached');
  const revision=expectedRevision+1;const d={...raw,place_id:id,revision,outer_margin_m:raw.outer_margin_m??(raw.category==='regional'?50:30),calibration_status:raw.calibration_status??'uncalibrated'};const json=canonicalJson(d),at=new Date().toISOString();
  const affected=(await env.ALARM_DB.prepare('SELECT * FROM conditional_plans WHERE canceled=0 AND consumed=0').all<PlanRow>()).results.filter(r=>(JSON.parse(r.definition_json).stages as Obj[]).some(s=>['place','property','road_exit'].some(k=>(s.condition as Obj)[k]===id)));
  const writes:D1PreparedStatement[]=[];
  writes.push(env.ALARM_DB.prepare('INSERT OR REPLACE INTO conditional_transaction_guard(id,valid) VALUES(1,CASE WHEN COALESCE((SELECT revision FROM conditional_places WHERE place_id=?),0)=? THEN 1 ELSE 0 END)').bind(id,expectedRevision));
  writes.push(env.ALARM_DB.prepare('INSERT INTO conditional_commands VALUES(?,?,?,?,?)').bind(requestId,'place',payload,id,canonicalJson({place:d,affected_plans:affected.map(r=>r.plan_id),duplicate:false})));
  writes.push(env.ALARM_DB.prepare('INSERT INTO conditional_places VALUES(?,?,?,?,?) ON CONFLICT(place_id) DO UPDATE SET alias=excluded.alias,revision=excluded.revision,definition_json=excluded.definition_json,updated_at=excluded.updated_at').bind(id,alias,revision,json,at));
  writes.push(env.ALARM_DB.prepare('INSERT INTO conditional_place_versions VALUES(?,?,?)').bind(id,revision,json));
  for(const plan of affected){const def=JSON.parse(plan.definition_json);for(const s of def.stages){for(const k of ['place','property','road_exit'])if(s.condition[k]===id)s.condition[k+'_revision']=revision;}const dj=canonicalJson(def),dh=await hash(dj);
    writes.push(env.ALARM_DB.prepare('INSERT OR REPLACE INTO conditional_transaction_guard(id,valid) VALUES(1,CASE WHEN EXISTS(SELECT 1 FROM conditional_plans WHERE plan_id=? AND revision=? AND consumed=0 AND canceled=0) THEN 1 ELSE 0 END)').bind(plan.plan_id,plan.revision));
    writes.push(env.ALARM_DB.prepare('UPDATE conditional_plans SET revision=revision+1,definition_json=?,definition_hash=?,updated_at=? WHERE plan_id=? AND revision=?').bind(dj,dh,at,plan.plan_id,plan.revision));
    writes.push(env.ALARM_DB.prepare('INSERT INTO conditional_versions SELECT plan_id,revision,definition_json,definition_hash,canceled FROM conditional_plans WHERE plan_id=?').bind(plan.plan_id));
  }
  await env.ALARM_DB.batch(writes);return {place:d,affected_plans:affected.map(r=>r.plan_id),duplicate:false};
}

function encodeCursor(value:string){return btoa(value).replace(/\+/g,'-').replace(/\//g,'_').replace(/=+$/g,'');}
function decodeCursor(value:string,deviceId:string){try{const decoded=atob(value.replace(/-/g,'+').replace(/_/g,'/')+'==='.slice((value.length+3)%4));const c=JSON.parse(decoded) as {v?:number;device?:string;after?:string};if(c.v!==1||c.device!==deviceId||typeof c.after!=='string'||!UUID.test(c.after))throw new Error();return c.after;}catch{throw new Error('invalid_conditional_cursor');}}
export async function conditionalDesired(env:Env,deviceId:string,cursor?:string){
  uuid(deviceId);
  const after=cursor?decodeCursor(cursor,deviceId):'';
  const rows=(await env.ALARM_DB.prepare('SELECT * FROM conditional_plans WHERE device_id=? AND plan_id>? ORDER BY plan_id LIMIT 21').bind(deviceId,after).all<PlanRow>()).results;
  const page=rows.slice(0,20);
  const pins=new Set<string>(),places:Obj[]=[];
  // Include last applied pinned geometry as well while a newer definition is pending.
  for(const row of page){const versions=(await env.ALARM_DB.prepare('SELECT definition_json FROM conditional_versions WHERE plan_id=? AND (revision=? OR revision=(SELECT applied_revision FROM conditional_grants WHERE grant_id=?))').bind(row.plan_id,row.revision,row.grant_id).all<{definition_json:string}>()).results;
    for(const v of versions)for(const stage of JSON.parse(v.definition_json).stages){for(const k of ['place','property','road_exit'])if(stage.condition[k]){const id=stage.condition[k],rev=stage.condition[k+'_revision'],key=id+':'+rev;if(pins.has(key))continue;pins.add(key);const p=await env.ALARM_DB.prepare('SELECT definition_json FROM conditional_place_versions WHERE place_id=? AND revision=?').bind(id,rev).first<{definition_json:string}>();if(p)places.push(JSON.parse(p.definition_json));}}
  }
  return {version:'1',plans:page.map(snapshot),places,next_cursor:rows.length>20?encodeCursor(JSON.stringify({v:1,device:deviceId,after:page[page.length-1]!.plan_id})):null};
}

export interface ConditionalReport {plan_id:string;grant_id:string;device_sequence:number;kind:string;revision:number;definition_hash:string;payload:Obj;observed_at:string}
export async function ingestConditionalReports(env:Env,deviceId:string,input:unknown){
  const envelope=obj(input);strict(envelope,['version','events']);if(envelope.version!=='1'||!Array.isArray(envelope.events)||envelope.events.length>50)throw new Error('invalid_conditional_reports');
  const cursors:Obj={};
  for(const raw of envelope.events){const e=obj(raw);strict(e,['plan_id','grant_id','device_sequence','kind','revision','definition_hash','payload','observed_at']);uuid(e.plan_id);uuid(e.grant_id);const sequence=integer(e.device_sequence),revision=integer(e.revision);instant(e.observed_at);if(!eventKinds.has(String(e.kind))||!/^([0-9a-f]{64})$/.test(String(e.definition_hash)))throw new Error('invalid_conditional_event');const p=obj(e.payload);validateReportPayload(String(e.kind),p);if(canonicalJson(p).length>8000)throw new Error('conditional_payload_too_large');
    const serialized=canonicalJson(e);const duplicate=await env.ALARM_DB.prepare('SELECT payload_json FROM conditional_events WHERE plan_id=? AND device_sequence=?').bind(e.plan_id,sequence).first<{payload_json:string}>();if(duplicate){if(duplicate.payload_json!==serialized)throw new Error('event_id_reused');const owner=await env.ALARM_DB.prepare('SELECT device_sequence FROM conditional_grants WHERE grant_id=? AND device_id=?').bind(e.grant_id,deviceId).first<{device_sequence:number}>();if(!owner)throw new Error('grant_not_authorized');cursors[String(e.plan_id)]=owner.device_sequence;continue;}
    const grant=await env.ALARM_DB.prepare('SELECT * FROM conditional_grants WHERE grant_id=? AND plan_id=? AND device_id=?').bind(e.grant_id,e.plan_id,deviceId).first<{device_sequence:number;applied_revision:number;applied_canceled:number}>();if(!grant)throw new Error('grant_not_authorized');if(sequence!==grant.device_sequence+1)throw new Error('conditional_sequence_gap');
    const version=await env.ALARM_DB.prepare('SELECT * FROM conditional_versions WHERE plan_id=? AND revision=? AND definition_hash=?').bind(e.plan_id,revision,e.definition_hash).first<{definition_json:string;canceled:number}>();if(!version)throw new Error('conditional_revision_conflict');
    if(e.kind==='stage'){
      const stageCount=(JSON.parse(version.definition_json) as {stages:unknown[]}).stages.length;
      if(p.state==='exhausted'?p.stage_ordinal!==stageCount:Number(p.stage_ordinal)>=stageCount)throw new Error('invalid_conditional_stage');
    }
    if(e.kind==='applied'){if(revision<grant.applied_revision)throw new Error('stale_applied_revision');}
    else if(revision!==grant.applied_revision||(grant.applied_canceled&&['trigger','stage'].includes(String(e.kind))))throw new Error('stale_conditional_event');
    const at=new Date().toISOString(),writes:D1PreparedStatement[]=[env.ALARM_DB.prepare('INSERT OR REPLACE INTO conditional_transaction_guard(id,valid) VALUES(1,CASE WHEN EXISTS(SELECT 1 FROM conditional_grants WHERE grant_id=? AND device_id=? AND device_sequence=?) THEN 1 ELSE 0 END)').bind(e.grant_id,deviceId,sequence-1)];
    writes.push(env.ALARM_DB.prepare('INSERT INTO conditional_events VALUES(?,?,?,?,?,?,?,?)').bind(e.plan_id,sequence,e.grant_id,revision,e.kind,serialized,e.observed_at,at));
    if(e.kind==='trigger'){
      const def=JSON.parse(version.definition_json) as Obj,activationId=uuid(p.activation_id);if(activationId!==await conditionalActivationId(String(e.plan_id)))throw new Error('activation_id_conflict');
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
