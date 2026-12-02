import {getActivity,getStats,type ActivityQuery} from "./activity.ts";
import {patchItemDetails,type DetailsPatch} from "./details.ts";
import {createConditional,updateConditional,conditionalOwner,conditionalDesired,getConditional,ingestConditionalReports,listPlaces,configurePlace} from "./conditional.ts";
import {DAILY_QUERY} from "./daily-ownership.ts";
import {recordDailyAlarmFire} from "./daily-routines.ts";
import { MAX_DEVICE_BODY_BYTES } from "./constants.ts";
import { validContextDiagnostics } from "./context-diagnostics.ts";
import type { Env } from "./types.ts";
import { rescheduleAlarm } from "./reschedule.ts";
import { sendWakeHints } from "./fcm.ts";
import { processSheetOutbox } from "./sheets.ts";
import {cancelFromControl,createCalendarAlert,createCalendarSeriesAlert,linkCalendarAlert,setAlertPolicy,setPriority,renameItem,splitSeriesForReschedule,type MutationScope} from "./control.ts";
import {mutateAlarm,validateAlarm,type AlertPolicy,type AlarmInput} from "./ledger.ts";
import {createSeries,ensureSeriesOccurrence,expandSeriesWindow} from "./series.ts";
import type {SeriesSpec} from "./recurrence.ts";
import {cancelScheduledAction,desiredScheduledAction,scheduleMediaPause,scheduledActionJson} from "./scheduled-actions.ts";

import { capacityForPhone, isCapacityLimit } from "./capacity.ts";

const encoder = new TextEncoder();
const UUID=/^[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i;
const STATES = new Set(["received_by_device","armed","failed","fired","output_started","sound_started","vibration_started","snoozed","dismissed","cancelled"]);
const dailyAlarmMetadata=`(SELECT json_object('routine_id',o.routine_id,'cycle_date',o.cycle_date,'cutoff_epoch_ms',o.cutoff_epoch_ms)
  FROM conditional_daily_occurrences o WHERE o.alarm_id=alarms.alarm_id) AS daily_cycle`;
const ownsAlarm=`NOT EXISTS(SELECT 1 FROM conditional_alarm_owners owner WHERE owner.alarm_id=alarms.alarm_id AND owner.device_id<>?)`;
const dailyAlarmNegotiated=`(?=1 OR NOT EXISTS(SELECT 1 FROM conditional_daily_occurrences o WHERE o.alarm_id=alarms.alarm_id))`;
const DIAGNOSTIC_EVENTS = new Set(["CACHE_HIT","CACHE_MISS","CACHE_INVALIDATED","LOCAL_SNAPSHOT","SCHEDULE_FETCH","SCHEDULE_SEARCH","LINKED_CALENDAR_QUERY","RANGE_REFRESH","RECONCILIATION","UI_MUTATION","UI_STATE","DAILY_CONTROL","WEEK_CONTROL","WINDOW_RESIZED","REFRESH_SUPERSEDED","REFRESH_DEFERRED"]);
const DIAGNOSTIC_RESULTS = new Set(["OK","EMPTY","UNAVAILABLE","PERMISSION_DENIED","FAILED","SERVER_COMMITTED_LOCAL_PENDING"]);
function validCalendarDiagnostics(value:unknown){
  if(value===undefined)return true;
  if(!Array.isArray(value)||value.length>50)return false;
  return value.every(item=>{
    if(item===null||typeof item!=="object"||Array.isArray(item))return false;
    const row=item as Record<string,unknown>;
    if(Object.keys(row).some(k=>!["event","result","count","elapsed_ms","observed_at"].includes(k)))return false;
    return typeof row.event==="string"&&DIAGNOSTIC_EVENTS.has(row.event)&&typeof row.result==="string"&&DIAGNOSTIC_RESULTS.has(row.result)&&
      Number.isSafeInteger(row.count)&&Number(row.count)>=0&&Number(row.count)<=10_000&&
      Number.isSafeInteger(row.elapsed_ms)&&Number(row.elapsed_ms)>=0&&Number(row.elapsed_ms)<=600_000&&
      typeof row.observed_at==="string"&&Number.isFinite(Date.parse(row.observed_at));
  });
}

async function hexSha256(value:string){const d=await crypto.subtle.digest("SHA-256",encoder.encode(value));return Array.from(new Uint8Array(d),b=>b.toString(16).padStart(2,"0")).join("");}
async function hmacHex(secretB64:string,value:string){const raw=Uint8Array.from(atob(secretB64),c=>c.charCodeAt(0));const key=await crypto.subtle.importKey("raw",raw,{name:"HMAC",hash:"SHA-256"},false,["sign"]);const d=await crypto.subtle.sign("HMAC",key,encoder.encode(value));return Array.from(new Uint8Array(d),b=>b.toString(16).padStart(2,"0")).join("");}
function constantTime(a:string,b:string){if(a.length!==b.length)return false;let x=0;for(let i=0;i<a.length;i++)x|=a.charCodeAt(i)^b.charCodeAt(i);return x===0;}
async function boundedBody(request:Request){const declared=Number(request.headers.get("content-length")??"0");if(declared>MAX_DEVICE_BODY_BYTES)throw new Error("body_too_large");const reader=request.body?.getReader();if(!reader)return "";let total=0;const chunks:Uint8Array[]=[];while(true){const {done,value}=await reader.read();if(done)break;total+=value.byteLength;if(total>MAX_DEVICE_BODY_BYTES){await reader.cancel();throw new Error("body_too_large");}chunks.push(value);}const joined=new Uint8Array(total);let offset=0;for(const c of chunks){joined.set(c,offset);offset+=c.length;}return new TextDecoder("utf-8",{fatal:true,ignoreBOM:false}).decode(joined);}
const json=(value:unknown,status=200)=>Response.json(value,{status,headers:{"Cache-Control":"no-store","X-Content-Type-Options":"nosniff"}});

async function allowPairAttempt(request:Request,env:Env){
  const now=Math.floor(Date.now()/1000);const ip=request.headers.get("CF-Connecting-IP")??"unknown";const bucket=`pair:${ip}:${Math.floor(now/60)}`;
  await env.ALARM_DB.prepare("DELETE FROM rate_limits WHERE expires_at<?").bind(now).run();
  await env.ALARM_DB.prepare("INSERT INTO rate_limits(bucket,count,expires_at) VALUES(?,1,?) ON CONFLICT(bucket) DO UPDATE SET count=count+1").bind(bucket,now+120).run();
  const row=await env.ALARM_DB.prepare("SELECT count FROM rate_limits WHERE bucket=?").bind(bucket).first<{count:number}>();return (row?.count??99)<=10;
}

async function authenticate(request:Request,env:Env,body:string){
  const keyId=request.headers.get("X-Alarm-Key-Id")??"";
  const ts=request.headers.get("X-Alarm-Timestamp")??"";
  const nonce=request.headers.get("X-Alarm-Nonce")??"";
  const signature=request.headers.get("X-Alarm-Signature")??"";
  if(request.headers.get("X-Alarm-Auth-Version")!=="1"||!/^[0-9a-f-]{36}$/.test(keyId)||!/^\d{10}$/.test(ts)||!/[A-Za-z0-9._-]{16,128}/.test(nonce)||!/^[0-9a-f]{64}$/.test(signature))return null;
  const now=Math.floor(Date.now()/1000);if(Math.abs(now-Number(ts))>300)return null;
  const device=await env.ALARM_DB.prepare("SELECT secret_b64 FROM devices WHERE key_id=? AND revoked_at IS NULL").bind(keyId).first<{secret_b64:string}>();if(!device)return null;
  const url=new URL(request.url);const path=url.pathname+url.search;const canonical=["alarm-auth-v1",request.method.toUpperCase(),path,keyId,ts,nonce,await hexSha256(body)].join("\n");
  if(!constantTime(await hmacHex(device.secret_b64,canonical),signature))return null;
  try{await env.ALARM_DB.prepare("INSERT INTO device_nonces(key_id,nonce,expires_at) VALUES(?,?,?)").bind(keyId,nonce,now+600).run();}catch(error){if(isCapacityLimit(error))throw error;return null;}
  return keyId;
}

export async function deviceRoute(request:Request,env:Env,ctx?:ExecutionContext):Promise<Response|null>{
  try { return await handleDeviceRoute(request,env,ctx); }
  catch(error) {
    if (!isCapacityLimit(error) || env.CAPACITY_MONITOR_ENABLED !== "true" || !new URL(request.url).pathname.startsWith("/v1/device/")) throw error;
    return Response.json({error:"capacity_exhausted"},{status:503,headers:{"Cache-Control":"no-store","X-Alarm-Capacity":env.CAPACITY_ACKNOWLEDGED_DAY===new Date().toISOString().slice(0,10)?"blocked-known":"blocked"}});
  }
}
async function handleDeviceRoute(request:Request,env:Env,ctx?:ExecutionContext):Promise<Response|null>{
  const url=new URL(request.url);
  if(url.pathname==="/v1/device/pair"&&request.method==="POST"){
    if(!await allowPairAttempt(request,env))return json({error:"rate_limited"},429);
    let body:string;try{body=await boundedBody(request);}catch{return json({error:"invalid_request"},400);}
    let code="";try{const parsed=JSON.parse(body) as Record<string,unknown>;code=typeof parsed.pairing_code==="string"?parsed.pairing_code:"";}catch{return json({error:"invalid_json"},400);}
    if(!/^[0-9a-f]{36}$/.test(code))return json({error:"invalid_pairing_code"},400);
    const hash=await hexSha256(code);const now=Math.floor(Date.now()/1000);
    const token=await env.ALARM_DB.prepare("SELECT expires_at,used_at FROM pairing_tokens WHERE token_hash=?").bind(hash).first<{expires_at:number;used_at:number|null}>();
    if(!token||token.used_at!==null||token.expires_at<now)return json({error:"invalid_or_expired_pairing_code"},401);
    const keyId=crypto.randomUUID();const secret=crypto.getRandomValues(new Uint8Array(32));let binary="";for(const b of secret)binary+=String.fromCharCode(b);const secretB64=btoa(binary);
    const results=await env.ALARM_DB.batch([
      env.ALARM_DB.prepare("UPDATE pairing_tokens SET used_at=? WHERE token_hash=? AND used_at IS NULL AND expires_at>=?").bind(now,hash,now),
      env.ALARM_DB.prepare("INSERT INTO devices(key_id,secret_b64,created_at) VALUES(?,?,?)").bind(keyId,secretB64,now),
    ]);
    if(!results[0].meta.changes)return json({error:"pairing_code_already_used"},409);
    return json({version:"1",key_id:keyId,secret_base64:secretB64});
  }
  if(!url.pathname.startsWith("/v1/device/"))return null;
  if(!["GET","POST"].includes(request.method))return json({error:"method_not_allowed"},405);
  let body="";try{body=await boundedBody(request);}catch{return json({error:"request_too_large"},413);}
  const keyId=await authenticate(request,env,body);if(!keyId)return json({error:"unauthorized"},401);
  const daily=url.searchParams.get(DAILY_QUERY)==='1';

  if ((url.pathname === "/v1/device/activity" || url.pathname === "/v1/device/stats") && request.method === "GET") {
    try {
      const allowed = new Set(["from","to","limit","cursor","search","action","provenance","source","entity_kind","alert_policy","recurring","series_id","entity_id","linked","outcome"]);
      const query: Record<string, unknown> = {};
      const multi = new Set(["action","provenance","source","entity_kind","alert_policy","outcome","recurring","linked"]);
      for (const key of new Set(url.searchParams.keys())) {
        if (!allowed.has(key)) return json({error:"unknown_activity_filter"},400);
        const values=url.searchParams.getAll(key);
        if (!multi.has(key) && values.length!==1) return json({error:"invalid_activity_filter"},400);
        if (key === "limit") query[key] = Number(values[0]);
        else if (key === "recurring" || key === "linked") {
          const selected=values.flatMap(value=>value.split(","));
          if (selected.some(value=>!['true','false'].includes(value))) return json({error:"invalid_activity_filter",field:key},400);
          query[key]=selected.map(value=>value==="true");
        } else if(multi.has(key)) query[key]=values.join(",");
        else query[key] = values[0];
      }
      return json(url.pathname.endsWith("/stats") ? await getStats(env,query as ActivityQuery) : await getActivity(env,query as ActivityQuery));
    } catch (error) { return controlError(error); }
  }
  if (url.pathname === "/v1/device/details" && request.method === "POST") {
    try {
      const p:unknown = JSON.parse(body);
      if (!p || typeof p !== 'object' || Array.isArray(p)) return json({error:"invalid_details"},400);
      const d=p as Record<string,unknown>;
      const allowed=new Set(['version','request_id','alarm_id','expected_revision','scope','notes','note_title','notes_preview']);
      if(Object.keys(d).some(k=>!allowed.has(k))||d.version!=='1'||typeof d.request_id!=='string'||typeof d.alarm_id!=='string'||!Number.isSafeInteger(d.expected_revision)||d.scope!==undefined&&!['this_occurrence','this_and_following'].includes(String(d.scope)))return json({error:'invalid_details'},400);
      const patch:DetailsPatch={};for(const field of ['notes','note_title','notes_preview'] as const)if(Object.prototype.hasOwnProperty.call(d,field))Object.assign(patch,{[field]:d[field]});
      const result=await patchItemDetails(env,d.request_id,d.alarm_id,patch,Number(d.expected_revision),(d.scope??'this_occurrence') as MutationScope);
      ctx?.waitUntil(sendWakeHints(env).catch(()=>undefined));ctx?.waitUntil(processSheetOutbox(env).catch(()=>undefined));return json({version:'1',...result,desired:[result.desired]});
    } catch(error) { return controlError(error); }
  }
  if(url.pathname==='/v1/device/conditional-desired'&&request.method==='GET') {
    if([...url.searchParams.keys()].some(key=>key!=='cursor'&&key!==DAILY_QUERY)||url.searchParams.getAll('cursor').length>1||
      url.searchParams.getAll(DAILY_QUERY).length>1||(url.searchParams.has(DAILY_QUERY)&&!daily))return json({error:'invalid_conditional_cursor'},400);
    const cursor=url.searchParams.get('cursor')??undefined;
    if(cursor!==undefined&&(!cursor||cursor.length>4096))return json({error:'invalid_conditional_cursor'},400);
    try{return json(await conditionalDesired(env,keyId,cursor,daily));}catch(error){return controlError(error);}
  }
  if(url.pathname==='/v1/device/conditional'&&request.method==='GET') {
    const planId=url.searchParams.get('plan_id');
    if(!planId||!UUID.test(planId)||[...url.searchParams.keys()].length!==1)return json({error:'invalid_conditional_query'},400);
    if((await conditionalOwner(env,planId))?.device_id!==keyId)return json({error:'conditional_not_found'},404);
    try{return json({version:'1',...await getConditional(env,planId)});}catch(error){return controlError(error);}
  }
  if(url.pathname==='/v1/device/conditional-reports'&&request.method==='POST') {
    let input:unknown;try{input=JSON.parse(body);}catch{return json({error:"invalid_json"},400);}
    try{return json(await ingestConditionalReports(env,keyId,input));}catch(error){return controlError(error);}
  }
  if(url.pathname==='/v1/device/places'&&request.method==='GET') {
    if(url.search)return json({error:'invalid_places_query'},400);
    try{return json({version:'1',...await listPlaces(env)});}catch(error){return controlError(error);}
  }
  if(['/v1/device/conditional-create','/v1/device/conditional-update','/v1/device/conditional-cancel','/v1/device/place-configure'].includes(url.pathname)&&request.method==='POST') {
    try {
      const input:unknown=JSON.parse(body);if(!input||typeof input!=='object'||Array.isArray(input))return json({error:'invalid_conditional_request'},400);
      const p=input as Record<string,unknown>;
      const create=url.pathname.endsWith('conditional-create'),place=url.pathname.endsWith('place-configure'),cancel=url.pathname.endsWith('conditional-cancel');
      const allowed=create?['version','request_id','definition','device_id']:place?['version','request_id','place','expected_revision']:cancel?['version','request_id','plan_id','expected_revision']:['version','request_id','plan_id','expected_revision','patch'];
      if(Object.keys(p).some(key=>!allowed.includes(key))||p.version!=='1'||typeof p.request_id!=='string'||!UUID.test(p.request_id)||
        (create&&(p.definition===undefined||p.device_id!==undefined&&(typeof p.device_id!=='string'||!UUID.test(p.device_id))))||
        (place&&(p.place===undefined||p.expected_revision!==undefined&&(!Number.isSafeInteger(p.expected_revision)||Number(p.expected_revision)<0)))||
        (!create&&!place&&(typeof p.plan_id!=='string'||!UUID.test(p.plan_id)||!Number.isSafeInteger(p.expected_revision)||Number(p.expected_revision)<1)))
        return json({error:'invalid_conditional_request'},400);
      let result:unknown;
      if(url.pathname.endsWith('conditional-create'))result=await createConditional(env,p.request_id,p.definition,keyId);
      else if(url.pathname.endsWith('place-configure'))result=await configurePlace(env,p.request_id,p.place,Number(p.expected_revision??0));
      else {
        if((await conditionalOwner(env,String(p.plan_id)))?.device_id!==keyId)return json({error:'conditional_not_found'},404);
        result=await updateConditional(env,p.request_id,String(p.plan_id),Number(p.expected_revision),p.patch??{},cancel);
      }
      ctx?.waitUntil(sendWakeHints(env).catch(()=>undefined));return json({version:'1',...result as Record<string,unknown>});
    } catch(error){return controlError(error);}
  }
  if(url.pathname==="/v1/device/desired"&&request.method==="GET"){
    const now=Date.now();const earliest=now-7*86_400_000;const latest=now+30*86_400_000;
    // This is the execution feed, not the calendar browser. Canonical reminders
    // outside the rolling horizon stay in D1 and are exposed by /schedule only.
    const rows=await env.ALARM_DB.prepare(`SELECT *,${dailyAlarmMetadata} FROM alarms WHERE ((fire_at_epoch_ms BETWEEN ? AND ?) OR (canceled=1 AND updated_at>=?))
        AND ${ownsAlarm} AND ${dailyAlarmNegotiated}
        ORDER BY fire_at_epoch_ms ASC,alarm_id ASC LIMIT 500`)
      .bind(earliest,latest,new Date(earliest).toISOString(),keyId,daily?1:0).all<Record<string,unknown>>();
    const desired=rows.results.map(a=>desiredJson(a));
    const response=json({version:"1",desired});
    if (env.CAPACITY_MONITOR_ENABLED === "true" && request.headers.get("X-Alarm-Capacity-Client")==="1") {
      response.headers.set("X-Alarm-Capacity",await capacityForPhone(env,Date.now(),request.headers.get("X-Alarm-Capacity-Tiers")==="3").catch(()=>"stale"));
    }
    return response;
  }
  if(url.pathname==="/v1/device/scheduled-actions"&&request.method==="GET"){
    const earliest=Date.now()-7*86_400_000;const latest=Date.now()+7*86_400_000;
    const rows=await env.ALARM_DB.prepare("SELECT * FROM scheduled_actions WHERE (execute_at_epoch_ms BETWEEN ? AND ?) OR (canceled=1 AND updated_at>=?) ORDER BY execute_at_epoch_ms ASC LIMIT 100")
      .bind(earliest,latest,new Date(earliest).toISOString()).all<Record<string,unknown>>();
    return json({version:"1",scheduled_actions:rows.results.map(scheduledActionJson)});
  }
  if(url.pathname==="/v1/device/scheduled-action-create"&&request.method==="POST"){
    let p:Record<string,unknown>;try{const value:unknown=JSON.parse(body);if(value===null||typeof value!=="object"||Array.isArray(value))return json({error:"invalid_scheduled_action_create"},400);p=value as Record<string,unknown>;}catch{return json({error:"invalid_json"},400);}
    if(Object.keys(p).some(k=>!["version","request_id","execute_at"].includes(k))||p.version!=="1"||typeof p.request_id!=="string"||!UUID.test(p.request_id)||typeof p.execute_at!=="string")return json({error:"invalid_scheduled_action_create"},400);
    try{const mutation=await scheduleMediaPause(env,p.request_id,p.execute_at);const row=await desiredScheduledAction(env,mutation.action_id);if(!row)throw new Error("scheduled_action_not_found");ctx?.waitUntil(sendWakeHints(env).catch(()=>undefined));return json({version:"1",duplicate:mutation.duplicate,scheduled_actions:[scheduledActionJson(row)]});}
    catch(error){const code=error instanceof Error?error.message:"scheduled_action_create_failed";return json({error:code},["invalid_execute_at","execute_at_not_future","execute_at_too_far"].includes(code)?400:409);}
  }
  if(url.pathname==="/v1/device/scheduled-action-cancel"&&request.method==="POST"){
    let p:Record<string,unknown>;try{p=JSON.parse(body) as Record<string,unknown>;}catch{return json({error:"invalid_json"},400);}
    if(Object.keys(p).some(k=>!["version","request_id","action_id"].includes(k))||p.version!=="1"||typeof p.request_id!=="string"||!UUID.test(p.request_id)||typeof p.action_id!=="string"||!UUID.test(p.action_id))return json({error:"invalid_scheduled_action_cancel"},400);
    try{const mutation=await cancelScheduledAction(env,p.request_id,p.action_id);const row=await desiredScheduledAction(env,mutation.action_id);if(!row)throw new Error("scheduled_action_not_found");ctx?.waitUntil(sendWakeHints(env).catch(()=>undefined));return json({version:"1",duplicate:mutation.duplicate,scheduled_actions:[scheduledActionJson(row)]});}
    catch(error){const code=error instanceof Error?error.message:"scheduled_action_cancel_failed";return json({error:code},code.includes("not_found")?404:409);}
  }
  if(url.pathname==="/v1/device/scheduled-action-reports"&&request.method==="POST"){
    let p:Record<string,unknown>;try{p=JSON.parse(body) as Record<string,unknown>;}catch{return json({error:"invalid_json"},400);}
    const reportable=new Set(["pending","executed","cancelled","failed","expired"]);
    if(Object.keys(p).some(k=>!["version","acknowledgement_id","action_id","revision","state","observed_at","result_code","result_detail"].includes(k))||p.version!=="1"||typeof p.acknowledgement_id!=="string"||!UUID.test(p.acknowledgement_id)||typeof p.action_id!=="string"||!UUID.test(p.action_id)||!Number.isSafeInteger(p.revision)||Number(p.revision)<1||typeof p.state!=="string"||!reportable.has(p.state)||typeof p.observed_at!=="string"||!Number.isFinite(Date.parse(p.observed_at))||(p.result_code!==null&&p.result_code!==undefined&&(typeof p.result_code!=="string"||p.result_code.length>100))||(p.result_detail!==null&&p.result_detail!==undefined&&(typeof p.result_detail!=="string"||p.result_detail.length>1000)))return json({error:"invalid_scheduled_action_report"},400);
    const action=await env.ALARM_DB.prepare("SELECT revision FROM scheduled_actions WHERE action_id=?").bind(p.action_id).first<{revision:number}>();if(!action)return json({error:"unknown_scheduled_action"},404);
    const duplicate=Boolean(await env.ALARM_DB.prepare("SELECT 1 AS found FROM scheduled_action_history WHERE acknowledgement_id=?").bind(p.acknowledgement_id).first());
    const latest=await env.ALARM_DB.prepare("SELECT observed_at FROM scheduled_action_history WHERE action_id=? AND revision=? ORDER BY observed_at DESC,sequence DESC LIMIT 1").bind(p.action_id,p.revision).first<{observed_at:string}>();
    const acceptedAsLatest=Number(p.revision)===action.revision&&(!latest||String(p.observed_at)>=latest.observed_at);
    if(!duplicate)await env.ALARM_DB.prepare("INSERT INTO scheduled_action_history(action_id,revision,state,observed_at,acknowledgement_id,result_code,result_detail) VALUES(?,?,?,?,?,?,?)").bind(p.action_id,p.revision,p.state,p.observed_at,p.acknowledgement_id,p.result_code??null,p.result_detail??null).run();
    return json({version:"1",acknowledgement_id:p.acknowledgement_id,duplicate,accepted_as_latest:acceptedAsLatest});
  }
  if(url.pathname==="/v1/device/schedule"&&request.method==="GET"){
    const from=Date.parse(url.searchParams.get("from")??"");const to=Date.parse(url.searchParams.get("to")??"");
    if(!Number.isFinite(from)||!Number.isFinite(to)||to<from||to-from>93*86_400_000)return json({error:"invalid_schedule_range"},400);
    const rows=await env.ALARM_DB.prepare(`SELECT *,${dailyAlarmMetadata} FROM alarms WHERE fire_at_epoch_ms BETWEEN ? AND ?
        AND ${ownsAlarm} AND ${dailyAlarmNegotiated}
        ORDER BY fire_at_epoch_ms ASC,alarm_id ASC LIMIT 500`)
      .bind(from,to,keyId,daily?1:0).all<Record<string,unknown>>();
    const virtual=await expandSeriesWindow(env,from,to);
    const keyed=new Map<string,Record<string,unknown>>();
    for(const row of virtual)keyed.set(`${row.series_id}:${row.occurrence_local_date}`,row as unknown as Record<string,unknown>);
    for(const row of rows.results)keyed.set(row.series_id?`${row.series_id}:${row.occurrence_local_date}`:`alarm:${row.alarm_id}`,row);
    const desired=[...keyed.values()].sort((a,b)=>Number(a.fire_at_epoch_ms)-Number(b.fire_at_epoch_ms)).slice(0,500).map(a=>desiredJson(a));
    return json({version:"1",desired});
  }
  if(url.pathname==="/v1/device/search"&&request.method==="GET"){
    const q=(url.searchParams.get("q")??"").trim();if(q.length<2||q.length>100)return json({error:"invalid_search_query"},400);
    const pattern=`%${q.replace(/\\/g,"\\\\").replace(/%/g,"\\%").replace(/_/g,"\\_")}%`;
    const rows=await env.ALARM_DB.prepare(`SELECT *,${dailyAlarmMetadata} FROM alarms WHERE canceled=0 AND
      (label LIKE ? ESCAPE '\\' COLLATE NOCASE OR COALESCE(notes,'') LIKE ? ESCAPE '\\' COLLATE NOCASE OR COALESCE(note_title,'') LIKE ? ESCAPE '\\' COLLATE NOCASE OR
       COALESCE(location,'') LIKE ? ESCAPE '\\' COLLATE NOCASE OR COALESCE(recurrence_summary,'') LIKE ? ESCAPE '\\' COLLATE NOCASE OR
       COALESCE(occurrence_local_date,'') LIKE ? ESCAPE '\\' COLLATE NOCASE)
      AND ${ownsAlarm} AND ${dailyAlarmNegotiated}
      ORDER BY fire_at_epoch_ms ASC,alarm_id ASC LIMIT 100`).bind(pattern,pattern,pattern,pattern,pattern,pattern,keyId,daily?1:0).all<Record<string,unknown>>();
    return json({version:"1",desired:rows.results.map(a=>desiredJson(a))});
  }
  if(url.pathname==="/v1/device/reminder"&&request.method==="POST"){
    let p:Record<string,unknown>;try{p=JSON.parse(body) as Record<string,unknown>;}catch{return json({error:"invalid_json"},400);}
    if(p.version!=="1"||typeof p.request_id!=="string"||typeof p.fire_at!=="string"||typeof p.display_timezone!=="string"||typeof p.label!=="string"||(p.alert_policy!==undefined&&(typeof p.alert_policy!=="string"||!["none","vibrate","gentle","urgent"].includes(p.alert_policy))))return json({error:"invalid_reminder"},400);
    const input:AlarmInput={fire_at:p.fire_at,display_timezone:p.display_timezone,label:p.label,mode:p.mode as AlarmInput["mode"],alert_policy:p.alert_policy as AlertPolicy|undefined,urgency:p.urgency as AlarmInput["urgency"],calendar_only:p.calendar_only as AlarmInput["calendar_only"],entity_kind:p.entity_kind as "event"|"reminder"|undefined,duration_minutes:p.duration_minutes as number|undefined,all_day:p.all_day===true,notes:typeof p.notes==="string"?p.notes:null,note_title:p.note_title as string|null|undefined,notes_preview:p.notes_preview as "body"|"title"|undefined,location:typeof p.location==="string"?p.location:null,priority_level:p.priority_level as number|undefined};
    const problem=validateAlarm(input);if(problem)return json({error:problem},400);
    try{
      const mutation=await mutateAlarm(env,p.request_id,null,input);const row=await env.ALARM_DB.prepare("SELECT * FROM alarms WHERE alarm_id=?").bind(mutation.alarm_id).first<Record<string,unknown>>();
      if(!row)throw new Error("reminder_not_found_after_create");ctx?.waitUntil(sendWakeHints(env).catch(()=>undefined));ctx?.waitUntil(processSheetOutbox(env).catch(()=>undefined));
      return json({version:"1",duplicate:mutation.duplicate,desired:[desiredJson(row)]});
    }catch(error){return controlError(error);}
  }
  if(url.pathname==="/v1/device/reminder-series"&&request.method==="POST"){
    let p:Record<string,unknown>;try{p=JSON.parse(body) as Record<string,unknown>;}catch{return json({error:"invalid_json"},400);}
    if(p.version!=="1"||typeof p.request_id!=="string"||typeof p.spec!=="object"||p.spec===null)return json({error:"invalid_reminder_series"},400);
    try{
      const result=await createSeries(env,p.request_id,p.spec as SeriesSpec);
      const first=await env.ALARM_DB.prepare("SELECT * FROM alarms WHERE series_id=? AND canceled=0 AND fire_at_epoch_ms>? ORDER BY fire_at_epoch_ms ASC LIMIT 1").bind(result.series_id,Date.now()).first<Record<string,unknown>>();
      ctx?.waitUntil(processSheetOutbox(env).catch(()=>undefined));
      return json({version:"1",...result,desired:first?[desiredJson(first)]:[]});
    }
    catch(error){return controlError(error);}
  }
  if(url.pathname==="/v1/device/reports"&&request.method==="POST"){
    let p:Record<string,unknown>;try{p=JSON.parse(body) as Record<string,unknown>;}catch{return json({error:"invalid_json"},400);}
    if(p.version!=="1"||typeof p.acknowledgement_id!=="string"||typeof p.alarm_id!=="string"||!Number.isSafeInteger(p.revision)||typeof p.state!=="string"||!STATES.has(p.state)||typeof p.observed_at!=="string"||!Number.isFinite(Date.parse(p.observed_at)))return json({error:"invalid_report"},400);
    if(p.state==="snoozed"&&(typeof p.snoozed_until!=="string"||!Number.isFinite(Date.parse(p.snoozed_until))||!Number.isSafeInteger(p.snooze_count)||Number(p.snooze_count)<1||Number(p.snooze_count)>1000))return json({error:"invalid_snooze_report"},400);
    if(p.state==="dismissed"&&p.snooze_count!==undefined&&(!Number.isSafeInteger(p.snooze_count)||Number(p.snooze_count)<0||Number(p.snooze_count)>1000))return json({error:"invalid_dismissal_report"},400);
    const owner=await env.ALARM_DB.prepare(`SELECT owner.device_id,EXISTS(SELECT 1 FROM conditional_daily_occurrences o
      WHERE o.alarm_id=owner.alarm_id) AS daily FROM conditional_alarm_owners owner WHERE owner.alarm_id=?`)
      .bind(p.alarm_id).first<{device_id:string;daily:number}>();
    if(owner&&owner.device_id!==keyId)return json({error:"conditional_device_mismatch"},403);
    const alarm=await env.ALARM_DB.prepare("SELECT revision FROM alarms WHERE alarm_id=?").bind(p.alarm_id).first<{revision:number}>();if(!alarm)return json({error:"unknown_alarm"},404);
    const duplicate=Boolean(await env.ALARM_DB.prepare("SELECT 1 AS found FROM alarm_history WHERE acknowledgement_id=?").bind(p.acknowledgement_id).first());
    const latestEvent=await env.ALARM_DB.prepare("SELECT observed_at FROM alarm_history WHERE alarm_id=? AND revision=? ORDER BY observed_at DESC,sequence DESC LIMIT 1").bind(p.alarm_id,p.revision).first<{observed_at:string}>();
    const acceptedAsLatest=Number(p.revision)===alarm.revision&&(!latestEvent||String(p.observed_at)>=latestEvent.observed_at);
    if(!duplicate){const writes=[
      env.ALARM_DB.prepare("INSERT INTO alarm_history(alarm_id,revision,state,observed_at,acknowledgement_id,detail,snoozed_until,snooze_count) VALUES(?,?,?,?,?,?,?,?)").bind(p.alarm_id,p.revision,p.state,p.observed_at,p.acknowledgement_id,p.error_detail??p.error_code??null,p.state==="snoozed"?p.snoozed_until:null,p.state==="snoozed"||p.state==="dismissed"?p.snooze_count??null:null),
      env.ALARM_DB.prepare("DELETE FROM alarm_history WHERE alarm_id=? AND sequence NOT IN (SELECT sequence FROM alarm_history WHERE alarm_id=? ORDER BY sequence DESC LIMIT 1000)").bind(p.alarm_id,p.alarm_id),
    ];
    if(p.state==='fired'&&owner?.daily&&Date.parse(p.observed_at)<=Date.now()+5*60_000)
      writes.push(...recordDailyAlarmFire(env,p.alarm_id,Number(p.revision),Date.parse(p.observed_at),new Date().toISOString()));
    if(p.state==="snoozed")writes.push(env.ALARM_DB.prepare("UPDATE alarms SET snoozed_until=?,snooze_count=? WHERE alarm_id=? AND revision=? AND snooze_count<=?").bind(p.snoozed_until,p.snooze_count,p.alarm_id,p.revision,p.snooze_count));
    if(["fired","dismissed","cancelled","failed"].includes(String(p.state)))writes.push(env.ALARM_DB.prepare("UPDATE alarms SET snoozed_until=NULL WHERE alarm_id=? AND revision=? AND ? >= COALESCE((SELECT MAX(observed_at) FROM alarm_history WHERE alarm_id=? AND revision=? AND state='snoozed'),'')").bind(p.alarm_id,p.revision,p.observed_at,p.alarm_id,p.revision));
    await env.ALARM_DB.batch(writes);ctx?.waitUntil(processSheetOutbox(env).catch(()=>undefined));}
    return json({version:"1",acknowledgement_id:p.acknowledgement_id,accepted_as_latest:acceptedAsLatest,duplicate,error_code:null,error_detail:null});
  }
  if(url.pathname==="/v1/device/reschedule"&&request.method==="POST"){
    let p:Record<string,unknown>;try{p=JSON.parse(body) as Record<string,unknown>;}catch{return json({error:"invalid_json"},400);}
    const allowed=new Set(["version","request_id","alarm_id","target_local_date","target_time_local","timezone","scope","series_id","occurrence_local_date"]);
    if(Object.keys(p).some(k=>!allowed.has(k))||p.version!=="1"||typeof p.request_id!=="string"||typeof p.alarm_id!=="string"||typeof p.target_local_date!=="string"||typeof p.target_time_local!=="string"||typeof p.timezone!=="string"||(p.scope!==undefined&&!['this_occurrence','this_and_following'].includes(String(p.scope))))return json({error:"invalid_reschedule"},400);
    try{
      if(typeof p.series_id==="string"&&typeof p.occurrence_local_date==="string")await ensureSeriesOccurrence(env,p.series_id,p.occurrence_local_date);
      const result=p.scope==="this_and_following"?await splitSeriesForReschedule(env,{request_id:p.request_id,alarm_id:p.alarm_id,target_local_date:p.target_local_date,target_time_local:p.target_time_local,timezone:p.timezone}):await rescheduleAlarm(env,{request_id:p.request_id,alarm_id:p.alarm_id,target_local_date:p.target_local_date,target_time_local:p.target_time_local,timezone:p.timezone});
      ctx?.waitUntil(sendWakeHints(env).catch(()=>undefined));ctx?.waitUntil(processSheetOutbox(env).catch(()=>undefined));
      return json({version:"1",duplicate:result.duplicate,desired:[result.desired]});
    }catch(error){const code=error instanceof Error?error.message:"reschedule_failed";return json({error:code},code==="alarm_not_found"?404:409);}
  }
  if(url.pathname==="/v1/device/policy"&&request.method==="POST"){
    let p:Record<string,unknown>;try{p=JSON.parse(body) as Record<string,unknown>;}catch{return json({error:"invalid_json"},400);}
    const scope=(p.scope??"this_occurrence") as MutationScope;
    if(p.version!=="1"||typeof p.request_id!=="string"||typeof p.alarm_id!=="string"||typeof p.alert_policy!=="string"||!["this_occurrence","this_and_following"].includes(scope))return json({error:"invalid_policy_mutation"},400);
    try{if(typeof p.series_id==="string"&&typeof p.occurrence_local_date==="string")await ensureSeriesOccurrence(env,p.series_id,p.occurrence_local_date);const result=await setAlertPolicy(env,p.request_id,p.alarm_id,p.alert_policy as AlertPolicy,scope);ctx?.waitUntil(sendWakeHints(env).catch(()=>undefined));ctx?.waitUntil(processSheetOutbox(env).catch(()=>undefined));return json({version:"1",duplicate:result.duplicate,desired:[result.desired]});}
    catch(error){return controlError(error);}
  }
  if(url.pathname==="/v1/device/title"&&request.method==="POST"){
    let p:Record<string,unknown>;try{p=JSON.parse(body) as Record<string,unknown>;}catch{return json({error:"invalid_json"},400);}
    if(p.version!=="1"||typeof p.request_id!=="string"||typeof p.alarm_id!=="string"||typeof p.label!=="string"||!Number.isSafeInteger(p.expected_revision))return json({error:"invalid_title_mutation"},400);
    try{
      if(typeof p.series_id==="string"&&typeof p.occurrence_local_date==="string")await ensureSeriesOccurrence(env,p.series_id,p.occurrence_local_date);
      const result=await renameItem(env,p.request_id,p.alarm_id,p.label,Number(p.expected_revision));
      ctx?.waitUntil(sendWakeHints(env).catch(()=>undefined));ctx?.waitUntil(processSheetOutbox(env).catch(()=>undefined));
      return json({version:"1",duplicate:result.duplicate,desired:[result.desired]});
    }catch(error){return controlError(error);}
  }
  if(url.pathname==="/v1/device/priority"&&request.method==="POST"){
    let p:Record<string,unknown>;try{p=JSON.parse(body) as Record<string,unknown>;}catch{return json({error:"invalid_json"},400);}
    const scope=(p.scope??"this_occurrence") as MutationScope;
    if(p.version!=="1"||typeof p.request_id!=="string"||typeof p.alarm_id!=="string"||!Number.isInteger(p.priority_level)||Number(p.priority_level)<0||Number(p.priority_level)>3||!["this_occurrence","this_and_following"].includes(scope))return json({error:"invalid_priority_mutation"},400);
    try{if(typeof p.series_id==="string"&&typeof p.occurrence_local_date==="string")await ensureSeriesOccurrence(env,p.series_id,p.occurrence_local_date);const result=await setPriority(env,p.request_id,p.alarm_id,Number(p.priority_level),scope);ctx?.waitUntil(sendWakeHints(env).catch(()=>undefined));ctx?.waitUntil(processSheetOutbox(env).catch(()=>undefined));return json({version:"1",duplicate:result.duplicate,desired:[result.desired]});}
    catch(error){return controlError(error);}
  }
  if(url.pathname==="/v1/device/cancel"&&request.method==="POST"){
    let p:Record<string,unknown>;try{p=JSON.parse(body) as Record<string,unknown>;}catch{return json({error:"invalid_json"},400);}
    const scope=(p.scope??"this_occurrence") as MutationScope;
    if(p.version!=="1"||typeof p.request_id!=="string"||typeof p.alarm_id!=="string"||!["this_occurrence","this_and_following"].includes(scope))return json({error:"invalid_cancel_mutation"},400);
    try{if(typeof p.series_id==="string"&&typeof p.occurrence_local_date==="string")await ensureSeriesOccurrence(env,p.series_id,p.occurrence_local_date);const result=await cancelFromControl(env,p.request_id,p.alarm_id,scope);ctx?.waitUntil(sendWakeHints(env).catch(()=>undefined));ctx?.waitUntil(processSheetOutbox(env).catch(()=>undefined));return json({version:"1",...result});}
    catch(error){return controlError(error);}
  }
  if(url.pathname==="/v1/device/calendar-link"&&request.method==="POST"){
    let p:Record<string,unknown>;try{p=JSON.parse(body) as Record<string,unknown>;}catch{return json({error:"invalid_json"},400);}
    if(p.version!=="1"||typeof p.request_id!=="string"||typeof p.alarm_id!=="string"||typeof p.calendar_event_id!=="string"||!Number.isSafeInteger(p.calendar_instance_start_ms)||!Number.isSafeInteger(p.calendar_lead_minutes)||(p.calendar_link_mode!=="follow_event"&&p.calendar_link_mode!=="fixed")||(p.scope!==undefined&&!['this_occurrence','this_and_following'].includes(String(p.scope))))return json({error:"invalid_calendar_link"},400);
    try{const result=await linkCalendarAlert(env,{request_id:p.request_id,alarm_id:p.alarm_id,calendar_event_id:p.calendar_event_id,calendar_instance_start_ms:Number(p.calendar_instance_start_ms),calendar_lead_minutes:Number(p.calendar_lead_minutes),calendar_link_mode:p.calendar_link_mode,scope:(p.scope??"this_occurrence") as MutationScope});ctx?.waitUntil(processSheetOutbox(env).catch(()=>undefined));return json({version:"1",duplicate:result.duplicate,desired:result.desired?[result.desired]:[]});}
    catch(error){return controlError(error);}
  }
  if(url.pathname==="/v1/device/calendar-series-alert"&&request.method==="POST"){
    let p:Record<string,unknown>;try{p=JSON.parse(body) as Record<string,unknown>;}catch{return json({error:"invalid_json"},400);}
    if(p.version!=="1"||typeof p.request_id!=="string"||typeof p.calendar_event_id!=="string"||!Number.isSafeInteger(p.calendar_instance_start_ms)||!Number.isSafeInteger(p.calendar_lead_minutes)||typeof p.spec!=="object"||p.spec===null)return json({error:"invalid_calendar_series_alert"},400);
    try{const result=await createCalendarSeriesAlert(env,{request_id:p.request_id,calendar_event_id:p.calendar_event_id,calendar_instance_start_ms:Number(p.calendar_instance_start_ms),calendar_lead_minutes:Number(p.calendar_lead_minutes),spec:p.spec as import("./recurrence.ts").SeriesSpec});ctx?.waitUntil(sendWakeHints(env).catch(()=>undefined));ctx?.waitUntil(processSheetOutbox(env).catch(()=>undefined));return json({version:"1",duplicate:result.duplicate,desired:result.desired?[result.desired]:[]});}
    catch(error){return controlError(error);}
  }
  if(url.pathname==="/v1/device/calendar-alert"&&request.method==="POST"){
    let p:Record<string,unknown>;try{p=JSON.parse(body) as Record<string,unknown>;}catch{return json({error:"invalid_json"},400);}
    if(p.version!=="1"||typeof p.request_id!=="string"||typeof p.calendar_event_id!=="string"||!Number.isSafeInteger(p.calendar_instance_start_ms)||!Number.isSafeInteger(p.calendar_lead_minutes)||typeof p.fire_at!=="string"||typeof p.display_timezone!=="string"||typeof p.label!=="string"||typeof p.alert_policy!=="string")return json({error:"invalid_calendar_alert"},400);
    try{const result=await createCalendarAlert(env,{request_id:p.request_id,calendar_event_id:p.calendar_event_id,calendar_instance_start_ms:Number(p.calendar_instance_start_ms),calendar_lead_minutes:Number(p.calendar_lead_minutes),fire_at:p.fire_at,display_timezone:p.display_timezone,label:p.label,alert_policy:p.alert_policy as AlertPolicy});ctx?.waitUntil(sendWakeHints(env).catch(()=>undefined));ctx?.waitUntil(processSheetOutbox(env).catch(()=>undefined));return json({version:"1",duplicate:result.duplicate,desired:result.desired?[result.desired]:[]});}
    catch(error){return controlError(error);}
  }
  if(url.pathname==="/v1/device/health"&&request.method==="POST"){
    let p:Record<string,unknown>;try{p=JSON.parse(body) as Record<string,unknown>;}catch{return json({error:"invalid_json"},400);}
    if(!p||typeof p!=="object"||Array.isArray(p)||p.version!=="1"||typeof p.observed_at!=="string"||!Number.isFinite(Date.parse(p.observed_at))||!validCalendarDiagnostics(p.calendar_diagnostics)||!validContextDiagnostics(p))return json({error:"invalid_health"},400);
    if(Array.isArray(p.context_diagnostics)&&p.context_diagnostics.length){
      const ids=p.context_diagnostics.map(row=>(row as {plan_id:string}).plan_id.toLowerCase());
      const owned=await env.ALARM_DB.prepare(`SELECT plan_id FROM conditional_grants WHERE device_id=? AND plan_id IN (${ids.map(()=>"?").join(",")})`).bind(keyId,...ids).all<{plan_id:string}>();
      if(owned.results.length!==ids.length)return json({error:"invalid_context_diagnostic_owner"},400);
    }
    const observedAt=new Date(Date.parse(p.observed_at)).toISOString();
    const saved=await env.ALARM_DB.prepare("INSERT INTO health_reports(key_id,report_json,observed_at) VALUES(?,?,?) ON CONFLICT(key_id) DO UPDATE SET report_json=excluded.report_json,observed_at=excluded.observed_at WHERE julianday(health_reports.observed_at) IS NULL OR julianday(excluded.observed_at)>=julianday(health_reports.observed_at)").bind(keyId,body,observedAt).run();
    return json({version:"1",accepted_as_latest:Boolean(saved.meta.changes),duplicate:false,error_code:null,error_detail:null});
  }
  if(url.pathname==="/v1/device/push-token"&&request.method==="POST"){
    let p:Record<string,unknown>;try{p=JSON.parse(body) as Record<string,unknown>;}catch{return json({error:"invalid_json"},400);}
    if(typeof p.token!=="string"||p.token.length<16||p.token.length>4096)return json({error:"invalid_push_token"},400);
    await env.ALARM_DB.prepare("UPDATE devices SET push_token=?,push_updated_at=? WHERE key_id=?").bind(p.token,Math.floor(Date.now()/1000),keyId).run();
    return json({version:"1",accepted:true});
  }
  return json({error:"not_found"},404);
}

function desiredJson(a:Record<string,unknown>){
  const metadata={series_id:String(a.series_id??""),occurrence_local_date:String(a.occurrence_local_date??""),calendar_event_id:String(a.calendar_event_id??""),calendar_instance_start_ms:String(a.calendar_instance_start_ms??""),calendar_lead_minutes:String(a.calendar_lead_minutes??""),calendar_link_mode:String(a.calendar_link_mode??""),virtual_occurrence:String(Boolean(a.virtual_occurrence)),entity_kind:String(a.entity_kind??"reminder"),duration_minutes:String(a.duration_minutes??0),all_day:String(Boolean(a.all_day)),notes:String(a.notes??""),notes_is_null:String(a.notes===null||a.notes===undefined),note_title:String(a.note_title??""),note_title_is_null:String(a.note_title===null||a.note_title===undefined),notes_preview:String(a.notes_preview??"body"),location:String(a.location??""),priority_level:String(a.priority_level??1),priority_model:"normal_high_v1"};
  return {alarm_id:a.alarm_id,revision:a.revision,fire_at:a.fire_at,fire_at_epoch_ms:a.fire_at_epoch_ms,display_timezone:a.display_timezone,label:a.label,mode:a.mode,alert_policy:a.alert_policy,created_at:a.created_at,updated_at:a.updated_at,canceled:Boolean(a.canceled),canceled_at:a.canceled_at,
    metadata:{...metadata,...(typeof a.daily_cycle==='string'?{daily_cycle:a.daily_cycle}:{})}};
}

function controlError(error:unknown){
  const code=error instanceof Error?error.message:"control_mutation_failed";
  const status=code.includes("not_found")?404:(code.startsWith("invalid_")||code==="unknown_field"||code.startsWith("unsupported_"))?400:409;
  return json({error:code},status);
}
