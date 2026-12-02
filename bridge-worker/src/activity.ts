import type {Env} from "./types.ts";

export type ActivityQuery = {
  from?: string; to?: string; limit?: number; cursor?: string; search?: string;
  action?: string|string[]; provenance?: string|string[]; source?: string|string[]; entity_kind?: string|string[];
  alert_policy?: string|string[]; recurring?: boolean|boolean[]; series_id?: string; entity_id?: string;
  linked?: boolean|boolean[]; outcome?: string|string[];
};

export type ActivityEvent = {
  event_id:string; entity_id:string; occurrence_id:string|null; series_id:string|null;
  revision:number|null; happened_at:string; received_at:string|null; action:string;
  provenance:string; source:string; title:string|null; title_source:"snapshot"|"current_fallback"|"unknown";
  before:Record<string,unknown>|null; after:Record<string,unknown>|null;
  snooze_count:number|null; snoozed_until:string|null; duration_ms:number|null;
  entity_kind:string|null; alert_policy:string|null; recurring:boolean|null; linked:boolean|null;
  outcome:string|null; coverage_reason:string|null; notes_changed:boolean|null;
  metadata_source:"snapshot"|"current_fallback"|"unknown";
};

export type ActivityResponse = {
  events:ActivityEvent[]; next_cursor:string|null; scanned:number; truncated:boolean;
  coverage:{status:"available"|"partial";sources:{lifecycle:"available"|"unavailable";mutations:"available"|"unavailable"};reason:string|null};
};

type Normalized = ActivityEvent & {snapshot_time:string; snapshot_id:string};
type Bound = {sql:string;values:unknown[]};
const DAY=86_400_000, MAX_SCAN=50_000;
const STATES=new Set(["fired","snoozed","dismissed","failed","missed"]);
const ACTIVITY_FILTERS={
  action:new Set(["fire","snooze","dismiss","failure","missed","create","edit","move","cancel","urgency","skip"]),
  // Local-only values remain accepted so the Android filter state can be sent
  // unchanged; this Worker returns only accepted mutations and phone reports.
  provenance:new Set(["requested","accepted_mutation","phone_observed","server_acknowledgement","inferred","legacy_local_accepted"]),
  source:new Set(["alarm_history","worker_command","worker_control","worker_series","calendar_history"]),
  entity_kind:new Set(["event","reminder"]),
  alert_policy:new Set(["none","vibrate","gentle","urgent","legacy_silent"]),
  outcome:new Set(["success","failure","failed","missed","unknown"]),
} as const;
const iso=/^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(?:\.\d{1,9})?(?:Z|[+-]\d\d:\d\d)$/;

function normalizeSelections(q:ActivityQuery):ActivityQuery {
  const result:{[K in keyof ActivityQuery]:ActivityQuery[K]}={...q};
  for(const k of ["action","provenance","source","entity_kind","alert_policy","outcome"] as const){
    const raw=q[k];if(raw===undefined)continue;
    const values=typeof raw==="string"?raw.split(","):Array.isArray(raw)?raw:[];
    if(!values.length||values.length>16||values.some(v=>typeof v!=="string"||!v))throw new Error(`invalid_activity_${k}`);
    const set=Array.from(new Set(values as string[])).sort();
    if(set.some(v=>v.length>200||!ACTIVITY_FILTERS[k].has(v as never)))throw new Error(`invalid_activity_${k}`);
    (result as Record<string,unknown>)[k]=set;
  }
  for(const k of ["recurring","linked"] as const){
    const raw=q[k];if(raw===undefined)continue;
    const values:unknown[]=Array.isArray(raw)?raw:[raw];
    if(!values.length||values.length>16)throw new Error(`invalid_activity_${k}`);
    const parsed=values.map(v=>typeof v==="boolean"?v:v==="true"?true:v==="false"?false:null);
    if(parsed.some(v=>v===null))throw new Error(`invalid_activity_${k}`);
    (result as Record<string,unknown>)[k]=Array.from(new Set(parsed as boolean[])).sort((a,b)=>Number(a)-Number(b));
  }
  return result;
}

function parseQuery(q:ActivityQuery={}) {
  const end=q.to===undefined?new Date().toISOString():validDate(q.to,"to");
  const start=q.from===undefined?new Date(Date.parse(end)-30*DAY).toISOString():validDate(q.from,"from");
  const a=Date.parse(start),b=Date.parse(end);
  if(a>b||b-a>366*DAY)throw new Error("invalid_activity_range");
  const limit=q.limit??50;if(!Number.isInteger(limit)||limit<1||limit>100)throw new Error("invalid_activity_limit");
  if(q.search!==undefined&&(q.search.length>200||q.search.includes("\0")))throw new Error("invalid_activity_search");
  for(const k of ["series_id","entity_id"] as const)if(q[k]!==undefined&&(!q[k]||q[k]!.length>200))throw new Error(`invalid_activity_${k}`);
  return {from:start,to:end,limit};
}
function validDate(s:string,k:string){if(s.length>40||!iso.test(s)||!Number.isFinite(Date.parse(s)))throw new Error(`invalid_activity_${k}`);return new Date(Date.parse(s)).toISOString();}
function jsonObject(s:string|null):Record<string,unknown>|null{if(!s)return null;try{const x=JSON.parse(s);return x&&typeof x==="object"&&!Array.isArray(x)?x:null;}catch{return null;}}
function b64(s:string){return btoa(unescape(encodeURIComponent(s))).replace(/\+/g,"-").replace(/\//g,"_").replace(/=+$/g,"");}
function unb64(s:string){try{return decodeURIComponent(escape(atob(s.replace(/-/g,"+").replace(/_/g,"/")+"===".slice((s.length+3)%4))));}catch{throw new Error("invalid_activity_cursor");}}
function queryKey(q:ActivityQuery,range:{from:string;to:string;limit:number}){const copy={...q,cursor:undefined,...range};return JSON.stringify(Object.fromEntries(Object.entries(copy).filter(([,v])=>v!==undefined).sort(([a],[b])=>a.localeCompare(b))));}
type Cursor={v:1;q:string;snapshot_time:string;snapshot_id:string;last_time:string;last_id:string};
function readCursor(token:string,q:string):Cursor{if(token.length>4096)throw new Error("invalid_activity_cursor");let c:Cursor;try{c=JSON.parse(unb64(token));}catch{throw new Error("invalid_activity_cursor");}if(c.v!==1||c.q!==q||![c.snapshot_time,c.last_time].every(x=>typeof x==="string")||![c.snapshot_id,c.last_id].every(x=>typeof x==="string"))throw new Error("activity_cursor_query_mismatch");return c;}
const escapedLike=(s:string)=>`%${s.replace(/[\\%_]/g,"\\$&")}%`;

function unionSql(includeMutations=true){
  const mut=includeMutations?`UNION ALL
    SELECT m.event_id,m.entity_id,m.entity_id AS occurrence_id,m.series_id,m.revision,m.happened_at,m.received_at,m.action,
      'accepted_mutation' AS provenance,m.source,
      CASE WHEN json_valid(m.after_json) AND json_type(m.after_json,'$.title') IS NOT NULL THEN json_extract(m.after_json,'$.title')
        WHEN a.alarm_id IS NOT NULL AND m.revision=a.revision THEN a.label ELSE NULL END AS title,
      CASE WHEN json_valid(m.after_json) AND json_type(m.after_json,'$.title') IS NOT NULL THEN 'snapshot'
        WHEN a.alarm_id IS NOT NULL AND m.revision=a.revision THEN 'current_fallback' ELSE 'unknown' END AS title_source,
      m.before_json AS before_json,m.after_json AS after_json,NULL AS snooze_count,NULL AS snoozed_until,NULL AS duration_ms,
      CASE WHEN json_valid(m.after_json) AND json_type(m.after_json,'$.entity_kind') IS NOT NULL THEN json_extract(m.after_json,'$.entity_kind')
        WHEN a.alarm_id IS NOT NULL AND m.revision=a.revision THEN m.entity_kind ELSE NULL END AS entity_kind,
      CASE WHEN json_valid(m.after_json) AND json_type(m.after_json,'$.alert_policy') IS NOT NULL THEN json_extract(m.after_json,'$.alert_policy')
        WHEN a.alarm_id IS NOT NULL AND m.revision=a.revision THEN a.alert_policy ELSE NULL END AS alert_policy,
      CASE WHEN json_valid(m.after_json) AND json_type(m.after_json,'$.recurring') IS NOT NULL THEN CAST(json_extract(m.after_json,'$.recurring') AS INTEGER)
        WHEN a.alarm_id IS NOT NULL AND m.revision=a.revision THEN CASE WHEN a.series_id IS NULL THEN 0 ELSE 1 END ELSE NULL END AS recurring,
      CASE WHEN json_valid(m.after_json) AND json_type(m.after_json,'$.linked') IS NOT NULL THEN CAST(json_extract(m.after_json,'$.linked') AS INTEGER)
        WHEN a.alarm_id IS NOT NULL AND m.revision=a.revision THEN CASE WHEN COALESCE(a.calendar_event_id,s.calendar_event_id) IS NULL THEN 0 ELSE 1 END ELSE NULL END AS linked,
      NULL AS outcome,NULL AS coverage_reason,m.notes_changed AS notes_changed,
      CASE WHEN json_valid(m.after_json) AND (json_type(m.after_json,'$.title') IS NOT NULL OR json_type(m.after_json,'$.alert_policy') IS NOT NULL OR json_type(m.after_json,'$.entity_kind') IS NOT NULL OR json_type(m.after_json,'$.recurring') IS NOT NULL OR json_type(m.after_json,'$.linked') IS NOT NULL) THEN 'snapshot'
        WHEN a.alarm_id IS NOT NULL AND m.revision=a.revision THEN 'current_fallback' ELSE 'unknown' END AS metadata_source,
      m.received_at AS ingested_at
    FROM activity_mutations m LEFT JOIN alarms a ON a.alarm_id=m.entity_id LEFT JOIN alarm_series s ON s.series_id=m.series_id` : "";
  return `SELECT * FROM (
    SELECT 'history:'||COALESCE(h.acknowledgement_id,CAST(h.sequence AS TEXT)) AS event_id,h.alarm_id AS entity_id,h.alarm_id AS occurrence_id,
      a.series_id,h.revision,h.observed_at AS happened_at,h.received_at,
      CASE h.state WHEN 'fired' THEN 'fire' WHEN 'snoozed' THEN 'snooze' WHEN 'dismissed' THEN 'dismiss' WHEN 'failed' THEN 'failure' ELSE 'missed' END AS action,
      'phone_observed' AS provenance,'alarm_history' AS source,
      CASE WHEN a.alarm_id IS NOT NULL AND h.revision=a.revision THEN a.label ELSE NULL END AS title,
      CASE WHEN a.alarm_id IS NOT NULL AND h.revision=a.revision THEN 'current_fallback' ELSE 'unknown' END AS title_source,
      NULL AS before_json,NULL AS after_json,h.snooze_count,h.snoozed_until,
      CASE WHEN h.state='snoozed' AND julianday(h.snoozed_until)>=julianday(h.observed_at) THEN CAST((julianday(h.snoozed_until)-julianday(h.observed_at))*86400000 AS INTEGER) ELSE NULL END AS duration_ms,
      CASE WHEN h.revision=a.revision THEN a.entity_kind ELSE NULL END AS entity_kind,
      CASE WHEN h.revision=a.revision THEN a.alert_policy ELSE NULL END AS alert_policy,
      CASE WHEN h.revision=a.revision THEN CASE WHEN a.series_id IS NULL THEN 0 ELSE 1 END ELSE NULL END AS recurring,
      CASE WHEN h.revision=a.revision THEN CASE WHEN a.calendar_event_id IS NULL THEN 0 ELSE 1 END ELSE NULL END AS linked,
      CASE WHEN h.state IN ('failed','missed') THEN h.state ELSE NULL END AS outcome,
      CASE WHEN h.state='dismissed' AND h.snooze_count IS NULL THEN 'final_snooze_count_not_reported' ELSE NULL END AS coverage_reason,
      NULL AS notes_changed,CASE WHEN a.alarm_id IS NOT NULL AND h.revision=a.revision THEN 'current_fallback' ELSE 'unknown' END AS metadata_source,
      h.received_at AS ingested_at
    FROM alarm_history h LEFT JOIN alarms a ON a.alarm_id=h.alarm_id
    WHERE lower(h.state) IN ('fired','snoozed','dismissed','failed','missed')
    ${mut}
  )`;
}
function predicate(q:ActivityQuery,from:string,to:string,c?:Cursor,filters=true,hasLast=false):Bound{
  const where=["happened_at>=?","happened_at<=?"],values:unknown[]=[from,to];
  if(c){where.push("(ingested_at IS NULL OR ingested_at<=?)");values.push(c.snapshot_time);if(c.snapshot_id){where.push("(happened_at<? OR (happened_at=? AND event_id<=?))");values.push(c.snapshot_id,c.snapshot_id,c.snapshot_id);}if(hasLast){where.push("(happened_at<? OR (happened_at=? AND event_id<?))");values.push(c.last_time,c.last_time,c.last_id);}}
  if(filters){
    const map:[keyof ActivityQuery,string][]=[["action","action"],["provenance","provenance"],["source","source"],["entity_kind","entity_kind"],["alert_policy","alert_policy"]];
    for(const [key,col] of map){const selected=q[key] as string[]|undefined;if(selected?.length){where.push(`${col} IN (${selected.map(()=>"?").join(",")})`);values.push(...selected);}}
    for(const key of ["series_id","entity_id"] as const)if(q[key]!==undefined){where.push(`${key}=?`);values.push(q[key]);}
    if(q.outcome!==undefined){
      const selected=q.outcome as string[],terms:string[]=[];
      for(const value of selected)switch(value){
        case "success":terms.push("action IN ('fire','snooze','dismiss')");break;
        case "unknown":terms.push("outcome IS NULL AND action NOT IN ('fire','snooze','dismiss')");break;
        case "failure":case "failed":terms.push("outcome IN ('failure','failed')");break;
        case "missed":terms.push("outcome='missed'");break;
      }
      where.push(`(${terms.join(" OR ")})`);
    }
    for(const key of ["recurring","linked"] as const){const selected=q[key] as boolean[]|undefined;if(selected?.length){where.push(`${key} IN (${selected.map(()=>"?").join(",")})`);values.push(...selected.map(v=>v?1:0));}}
    if(q.search){where.push("(title LIKE ? ESCAPE '\\' OR entity_id LIKE ? ESCAPE '\\' OR series_id LIKE ? ESCAPE '\\' OR action LIKE ? ESCAPE '\\')");const s=escapedLike(q.search);values.push(s,s,s,s);}
  }
  return {sql:where.join(" AND "),values};
}
function toEvent(r:Record<string,unknown>):Normalized{
  const snooze=r.snooze_count===null||r.snooze_count===undefined?null:Number(r.snooze_count),until=typeof r.snoozed_until==="string"?r.snoozed_until:null;
  return {event_id:String(r.event_id),entity_id:String(r.entity_id),occurrence_id:r.occurrence_id?String(r.occurrence_id):null,series_id:r.series_id?String(r.series_id):null,
    revision:r.revision===null||r.revision===undefined?null:Number(r.revision),happened_at:String(r.happened_at),received_at:r.received_at?String(r.received_at):null,action:String(r.action),provenance:String(r.provenance),source:String(r.source),title:r.title?String(r.title):null,
    title_source:r.title_source as ActivityEvent["title_source"],before:jsonObject(r.before_json as string|null),after:jsonObject(r.after_json as string|null),snooze_count:snooze,snoozed_until:until,duration_ms:r.duration_ms===null||r.duration_ms===undefined?null:Number(r.duration_ms),
    entity_kind:r.entity_kind?String(r.entity_kind):null,alert_policy:r.alert_policy?String(r.alert_policy):null,recurring:r.recurring===null?null:Boolean(r.recurring),linked:r.linked===null?null:Boolean(r.linked),outcome:r.outcome?String(r.outcome):null,coverage_reason:r.coverage_reason?String(r.coverage_reason):null,notes_changed:r.notes_changed===null||r.notes_changed===undefined?null:Boolean(Number(r.notes_changed)),metadata_source:r.metadata_source as ActivityEvent["metadata_source"],
    snapshot_time:String(r.happened_at),snapshot_id:String(r.event_id)};
}
function schemaAvailable(env:Env){return env.ALARM_DB.prepare("SELECT 1 AS ok FROM sqlite_master WHERE type='table' AND name='activity_mutations'").first<{ok:number}>();}

export async function getActivity(env:Env,query:ActivityQuery={}):Promise<ActivityResponse>{
  const normalized=normalizeSelections(query),range=parseQuery(normalized),qkey=queryKey(normalized,range),cursor=query.cursor?readCursor(query.cursor,qkey):undefined;
  const mutationReady=Boolean(await schemaAvailable(env));
  if(!mutationReady)throw new Error("activity_schema_unavailable");
  const union=unionSql(true);
  const snapshotTime=cursor?.snapshot_time??new Date().toISOString();
  const c:Cursor={v:1,q:qkey,snapshot_time:snapshotTime,snapshot_id:"",last_time:cursor?.last_time??"9999",last_id:cursor?.last_id??"\uffff"};
  const p=predicate(normalized,range.from,range.to,c,true,Boolean(cursor));
  const rows=(await env.ALARM_DB.prepare(`${union} WHERE ${p.sql} ORDER BY happened_at DESC,event_id DESC LIMIT ?`).bind(...p.values,range.limit+1).all<Record<string,unknown>>()).results;
  const page=rows.slice(0,range.limit).map(toEvent),hasMore=rows.length>range.limit;
  let next_cursor:string|null=null;if(hasMore&&page.length){const last=page[page.length-1];next_cursor=b64(JSON.stringify({...c,last_time:last.happened_at,last_id:last.event_id}));}
  return {events:page.map(({snapshot_time:_,snapshot_id:__,...e})=>e),next_cursor,scanned:rows.length,truncated:false,
    coverage:{status:"partial",sources:{lifecycle:"available",mutations:mutationReady?"available":"unavailable"},reason:"phone_history_retention_is_bounded"}};
}

type StatValue={value:number|null;sample_n:number;coverage:"complete"|"partial"|"unknown";unknown_n?:number;denominator_n?:number|null};
export type StatsResponse={range:{from:string;to:string};metrics:{observed_firings:StatValue;observed_snoozes:StatValue&{known_count_gap:number|null};snoozed_occurrences:StatValue&{denominator_n:number|null;fired_with_snooze_n:number|null;percent:number|null};observed_failed_missed:StatValue;mean_snoozes_per_fired:StatValue;median_snoozes_per_fired:StatValue;mean_snooze_duration_ms:StatValue;median_snooze_duration_ms:StatValue;dismissals:{immediate:number;snoozed:number;unknown:number}|null;fire_to_dismiss_ms:{mean:number|null;median:number|null;sample_n:number;incomplete_n:number|null};by_delivery:Record<string,number>;by_recurrence:Record<string,number>;by_entity_kind:Record<string,number>;day_trends:Array<{date:string;firings:number;snoozes:number;failures:number;dismissals:number}>;most_snoozed_occurrences:Array<{occurrence_id:string;title:string|null;snooze_count:number}>};sample:{rows_scanned:number;truncated:boolean};coverage:{status:"available"|"partial";reason:string|null;sources:{lifecycle:"available"|"unavailable";mutations:"available"|"unavailable"}}};
function median(xs:number[]){if(!xs.length)return null;const s=[...xs].sort((a,b)=>a-b),m=s.length>>1;return s.length%2?s[m]:(s[m-1]+s[m])/2;}
function firingIdentity(x:Normalized){return x.occurrence_id!==null?`${x.occurrence_id}:${x.revision}`:x.event_id;}
function snoozeIdentity(x:Normalized){
  return x.occurrence_id!==null&&x.revision!==null&&x.snooze_count!==null
    ? `${x.occurrence_id}:${x.revision}:${x.snooze_count}`
    : x.event_id;
}
function firstByIdentity<T>(rows:T[],identity:(x:T)=>string){
  const first=new Map<string,T>();
  for(const row of rows){const key=identity(row);if(!first.has(key))first.set(key,row);}
  return first;
}
export async function getStats(env:Env,query:ActivityQuery={}):Promise<StatsResponse>{
  const normalized=normalizeSelections(query),range=parseQuery({...normalized,limit:100}),ready=Boolean(await schemaAvailable(env));if(!ready)throw new Error("activity_schema_unavailable");
  const base=unionSql(false),p=predicate(normalized,range.from,range.to,undefined,true);
  const rows=(await env.ALARM_DB.prepare(`${base} WHERE ${p.sql} AND provenance='phone_observed' ORDER BY happened_at,event_id LIMIT ?`).bind(...p.values,MAX_SCAN+1).all<Record<string,unknown>>()).results;
  const truncated=rows.length>MAX_SCAN,data=rows.slice(0,MAX_SCAN).map(toEvent);
  const hasEvidence=data.length>0;
  const firingReports=data.filter(x=>x.action==="fire");
  const firstFires=firstByIdentity(firingReports,firingIdentity);
  const fired=new Set(firstFires.keys());
  const snoozeReports=firstByIdentity(data.filter(x=>x.action==="snooze"),snoozeIdentity);
  const snoozeIds=new Set(snoozeReports.keys());
  const snoozeDurations=new Map<string,number>();for(const x of data.filter(e=>e.action==="snooze"&&e.duration_ms!==null&&e.duration_ms>=0)){const key=snoozeIdentity(x);if(!snoozeDurations.has(key))snoozeDurations.set(key,x.duration_ms!);}
  const snoozeCounts=new Map<string,Set<number>>();for(const x of data){if(x.action!=="snooze"||x.snooze_count===null||!x.occurrence_id)continue;const key=`${x.occurrence_id}:${x.revision}`;const counts=snoozeCounts.get(key)??new Set<number>();counts.add(x.snooze_count);snoozeCounts.set(key,counts);}
  const knownCountGap=Array.from(snoozeCounts.values()).reduce((n,counts)=>n+Math.max(0,Math.max(...counts)-counts.size),0);
  const snoozed=new Set(data.filter(x=>x.action==="snooze").map(firingIdentity));
  const failed=new Set(data.filter(x=>x.action==="failure"||x.action==="missed").map(x=>`${x.occurrence_id}:${x.revision}:${x.action}`));
  const durations=Array.from(snoozeDurations.values());
  const firedWithSnooze=Array.from(fired).filter(id=>snoozed.has(id)).length;
  const dismissalByEpisode=new Map<string,Normalized>();for(const x of data.filter(e=>e.action==="dismiss")){const key=`${x.occurrence_id}:${x.revision}`,old=dismissalByEpisode.get(key);if(!old||old.happened_at<x.happened_at)dismissalByEpisode.set(key,x);}
  const dismissalRows=Array.from(dismissalByEpisode.values()),dismissImmediate=dismissalRows.filter(x=>x.snooze_count===0).length;
  const dismissSnoozed=dismissalRows.filter(x=>x.snooze_count!==null&&x.snooze_count>0).length;
  const dismissUnknown=dismissalRows.filter(x=>x.snooze_count===null).length;
  const completedSnoozeCounts:number[]=[];
  for(const f of firstFires.values()){
    if(f.occurrence_id===null)continue;
    const d=dismissalByEpisode.get(`${f.occurrence_id}:${f.revision}`);
    if(d&&d.snooze_count!==null&&d.snooze_count>=0&&d.happened_at>=f.happened_at)completedSnoozeCounts.push(d.snooze_count);
  }
  const fireDismiss:number[]=[];let incomplete=0;
  for(const f of firstFires.values()){const d=data.filter(x=>f.occurrence_id!==null&&x.occurrence_id===f.occurrence_id&&x.action==="dismiss"&&x.revision===f.revision).sort((a,b)=>a.happened_at.localeCompare(b.happened_at)).at(-1);if(!d){incomplete++;continue;}const dt=Date.parse(d.happened_at)-Date.parse(f.happened_at);if(dt<0){incomplete++;continue;}fireDismiss.push(dt);}
  // Only a dismissal carrying its final count completes an episode. Open
  // episodes and legacy dismissals without this field remain unknown.
  const unknownCounts=Math.max(0,fired.size-completedSnoozeCounts.length);
  const snoozeEpisodeCoverage:"complete"|"partial"|"unknown"=truncated?"partial":!hasEvidence?"unknown":unknownCounts?"partial":completedSnoozeCounts.length?"complete":"unknown";
  const evidenceMetricCoverage:"complete"|"partial"|"unknown"=truncated?"partial":hasEvidence?"complete":"unknown";
  const delivery:Record<string,number>={},entityKinds:Record<string,number>={};let recurringCount=0,oneTimeCount=0,unknownRecurrence=0;
  for(const x of firstFires.values()){const key=x.alert_policy??"unknown";delivery[key]=(delivery[key]??0)+1;const kind=x.entity_kind??"unknown";entityKinds[kind]=(entityKinds[kind]??0)+1;if(x.recurring===true)recurringCount++;else if(x.recurring===false)oneTimeCount++;else unknownRecurrence++;}
  const dayMap=new Map<string,{date:string;firings:Set<string>;snoozes:number;failures:number;dismissals:number}>();
  for(const x of data.filter(e=>e.action==="failure"||e.action==="missed"||e.action==="dismiss")){const date=x.happened_at.slice(0,10),entry=dayMap.get(date)??{date,firings:new Set<string>(),snoozes:0,failures:0,dismissals:0};if(x.action==="failure"||x.action==="missed")entry.failures++;if(x.action==="dismiss")entry.dismissals++;dayMap.set(date,entry);}
  for(const x of firstFires.values()){const date=x.happened_at.slice(0,10),entry=dayMap.get(date)??{date,firings:new Set<string>(),snoozes:0,failures:0,dismissals:0};entry.firings.add(firingIdentity(x));dayMap.set(date,entry);}
  for(const x of snoozeReports.values()){const date=x.happened_at.slice(0,10),entry=dayMap.get(date)??{date,firings:new Set<string>(),snoozes:0,failures:0,dismissals:0};entry.snoozes++;dayMap.set(date,entry);}
  const snoozesByOccurrence=new Map<string,{title:string|null;ids:Set<string>}>();for(const x of data.filter(e=>e.action==="snooze"&&e.occurrence_id)){const key=x.occurrence_id!;const entry=snoozesByOccurrence.get(key)??{title:x.title,ids:new Set<string>()};entry.ids.add(x.snooze_count===null?x.event_id:`${key}:${x.revision}:${x.snooze_count}`);snoozesByOccurrence.set(key,entry);}
  const mostSnoozed=Array.from(snoozesByOccurrence,([occurrence_id,x])=>({occurrence_id,title:x.title,snooze_count:x.ids.size})).sort((a,b)=>b.snooze_count-a.snooze_count||a.occurrence_id.localeCompare(b.occurrence_id)).slice(0,10);
  const meanDuration=durations.length&&!truncated?durations.reduce((a,b)=>a+b,0)/durations.length:null,medianDuration=durations.length&&!truncated?median(durations):null;
  const meanFireDismiss=fireDismiss.length&&!truncated?fireDismiss.reduce((a,b)=>a+b,0)/fireDismiss.length:null,medianFireDismiss=fireDismiss.length&&!truncated?median(fireDismiss):null;
  return {range:{from:range.from,to:range.to},metrics:{
    observed_firings:{value:hasEvidence?fired.size:null,sample_n:fired.size,coverage:evidenceMetricCoverage},
    observed_snoozes:{value:hasEvidence?snoozeIds.size:null,sample_n:snoozeIds.size,known_count_gap:hasEvidence?knownCountGap:null,coverage:evidenceMetricCoverage},
    snoozed_occurrences:{value:hasEvidence?snoozed.size:null,sample_n:snoozed.size,denominator_n:hasEvidence?fired.size:null,fired_with_snooze_n:hasEvidence?firedWithSnooze:null,percent:fired.size?firedWithSnooze/fired.size*100:null,coverage:evidenceMetricCoverage},
    observed_failed_missed:{value:hasEvidence?failed.size:null,sample_n:failed.size,coverage:evidenceMetricCoverage},
    mean_snoozes_per_fired:{value:completedSnoozeCounts.length&&!truncated?completedSnoozeCounts.reduce((a,b)=>a+b,0)/completedSnoozeCounts.length:null,sample_n:completedSnoozeCounts.length,coverage:snoozeEpisodeCoverage,...(hasEvidence?{unknown_n:unknownCounts,denominator_n:fired.size}:{})},median_snoozes_per_fired:{value:completedSnoozeCounts.length&&!truncated?median(completedSnoozeCounts):null,sample_n:completedSnoozeCounts.length,coverage:snoozeEpisodeCoverage,...(hasEvidence?{unknown_n:unknownCounts,denominator_n:fired.size}:{})},
    mean_snooze_duration_ms:{value:meanDuration,sample_n:durations.length,coverage:truncated?"partial":durations.length?"complete":"unknown"},median_snooze_duration_ms:{value:medianDuration,sample_n:durations.length,coverage:truncated?"partial":durations.length?"complete":"unknown"},
    dismissals:hasEvidence?{immediate:dismissImmediate,snoozed:dismissSnoozed,unknown:dismissUnknown}:null,
    fire_to_dismiss_ms:{mean:meanFireDismiss,median:medianFireDismiss,sample_n:fireDismiss.length,incomplete_n:hasEvidence?incomplete:null},
    by_delivery:delivery,by_recurrence:hasEvidence?{recurring:recurringCount,one_time:oneTimeCount,unknown:unknownRecurrence}:{},by_entity_kind:entityKinds,
    day_trends:Array.from(dayMap.values()).sort((a,b)=>a.date.localeCompare(b.date)).map(x=>({date:x.date,firings:x.firings.size,snoozes:x.snoozes,failures:x.failures,dismissals:x.dismissals})),most_snoozed_occurrences:mostSnoozed},
    sample:{rows_scanned:rows.length,truncated},coverage:{status:"partial",reason:truncated?"evidence_scan_limit_50000":"phone_history_retention_is_bounded",sources:{lifecycle:"available",mutations:"available"}}};
}
