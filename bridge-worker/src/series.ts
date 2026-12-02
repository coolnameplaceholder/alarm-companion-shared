import type { Env } from "./types.ts";
import { addDays, dateAt, occurrenceForDate, occurrenceId, recurrenceSummary, validateSeries, type SeriesSpec } from "./recurrence.ts";
import { sendWakeHints } from "./fcm.ts";
import { legacyModeForPolicy, policyForLegacyMode, type AlertPolicy } from "./ledger.ts";
import {resolveDelivery,type DeliveryRequest,type Urgency} from "./delivery.ts";
import {normalizePriority} from "./priority.ts";

export const MATERIALIZED_DAYS = 90;
export const PHONE_ARMED_DAYS = 30;
export const MAX_ENABLED_SERIES = 10;
export const MAX_SERIES_ROWS = 100;
const DAY_MS = 86_400_000;

interface SeriesRow { series_id: string; revision: number; enabled: number; materialized_through: string | null; terminate_from_date:string|null; calendar_event_id:string|null;calendar_lead_minutes:number|null;calendar_link_mode:string|null;created_at: string; updated_at: string }
interface RuleRow { revision: number; effective_from_date: string; spec_json: string }
interface AlarmRow { alarm_id: string; revision: number; fire_at: string; fire_at_epoch_ms: number; display_timezone: string; label: string; mode: string; alert_policy:string; entity_kind:string;duration_minutes:number;all_day:number;notes:string|null;note_title:string|null;notes_preview:"body"|"title";location:string|null;priority_level:number;canceled: number; skipped: number; occurrence_local_date: string; scheduled_local_datetime: string | null; recurrence_summary: string | null; override_json: string | null;calendar_event_id:string|null;calendar_instance_start_ms:number|null;calendar_lead_minutes:number|null;calendar_link_mode:string|null }
interface ExceptionRow { local_date: string; kind: "skip" | "override"; override_json: string | null }
export interface ScheduleWindowRow {
  alarm_id:string;revision:number;fire_at:string;fire_at_epoch_ms:number;display_timezone:string;label:string;
  mode:string;alert_policy:string;canceled:number;created_at:string;updated_at:string;canceled_at:string|null;
  entity_kind:string;duration_minutes:number;all_day:number;notes:string|null;note_title:string|null;notes_preview:"body"|"title";location:string|null;priority_level:number;
  series_id:string;occurrence_local_date:string;scheduled_local_datetime:string;recurrence_summary:string;
  skipped:number;override_json:string|null;calendar_event_id:string|null;calendar_instance_start_ms:number|null;
  calendar_lead_minutes:number|null;calendar_link_mode:string|null;virtual_occurrence:boolean;
}
export interface OccurrenceOverride { date_local?: string; time_local?: string; timezone?: string; label?: string; mode?: "loud" | "vibrate" | "silent"; alert_policy?:AlertPolicy; urgency?:Urgency;calendar_only?:boolean;priority_level?:number; notes?:string|null;note_title?:string|null;notes_preview?:"body"|"title" }
export type SeriesInput = Omit<SeriesSpec,"mode"> & DeliveryRequest;

function normalizeSeriesInput(input:SeriesInput,current?:AlertPolicy):SeriesSpec{
  if(input.urgency!==undefined&&!["high","low","no_urgency"].includes(input.urgency))throw new Error("invalid_urgency");
  if(input.calendar_only!==undefined&&typeof input.calendar_only!=="boolean")throw new Error("invalid_calendar_only");
  const {urgency,calendar_only,...stored}=input;
  const delivery=resolveDelivery(input,current);
  // Preserve the serialized shape of existing explicit-mode requests so their
  // idempotency payloads remain compatible with earlier clients.
  const lossyEcho=current!==undefined&&delivery.alert_policy!==policyForLegacyMode(delivery.mode);
  return {...stored,...(input.mode===undefined||urgency!==undefined||calendar_only!==undefined||lossyEcho?delivery:{mode:input.mode}),priority_level:normalizePriority(input.priority_level)};
}

function isoNow(now: number): string { return new Date(now).toISOString(); }
function isFuture(epoch: number, now: number): boolean { return epoch > now; }
function validRequestId(value: string): boolean { return /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(value); }

export async function createSeries(env: Env, requestId: string, input: SeriesInput, now = Date.now()) {
  const spec=normalizeSeriesInput(input);
  if (!validRequestId(requestId)) throw new Error("invalid_request_id");
  const problem = validateSeries(spec); if (problem) throw new Error(problem);
  const prior = await env.ALARM_DB.prepare("SELECT series_id,revision,command_type,payload_json FROM series_commands WHERE request_id=?").bind(requestId).first<{series_id:string;revision:number;command_type:string;payload_json:string|null}>();
  if (prior) {
    if (prior.command_type!=="create"||prior.payload_json!==JSON.stringify(spec)) throw new Error("request_id_reused");
    const materialized = await materializeSeries(env,prior.series_id,now);
    return {...prior,duplicate:true,materialized:materialized.changed};
  }
  const count = await env.ALARM_DB.prepare("SELECT COUNT(*) AS n FROM alarm_series WHERE enabled=1 AND terminate_from_date IS NULL").first<{n:number}>();
  if ((count?.n ?? 0) >= MAX_ENABLED_SERIES) throw new Error("series_limit_reached");
  const id = crypto.randomUUID(); const at = isoNow(now); const payload = JSON.stringify(spec);
  await env.ALARM_DB.batch([
    env.ALARM_DB.prepare("INSERT INTO alarm_series(series_id,revision,enabled,created_at,updated_at) VALUES(?,1,1,?,?)").bind(id,at,at),
    env.ALARM_DB.prepare("INSERT INTO series_rules(series_id,revision,effective_from_date,spec_json,created_at) VALUES(?,1,?,?,?)").bind(id,spec.start_date,payload,at),
    env.ALARM_DB.prepare("INSERT INTO series_commands(request_id,series_id,revision,command_type,payload_json,created_at) VALUES(?,?,1,'create',?,?)").bind(requestId,id,payload,at),
  ]);
  const materialized = await materializeSeries(env,id,now);
  if (materialized.changed) await sendWakeHints(env).catch(()=>undefined);
  return {series_id:id,revision:1,duplicate:false,materialized:materialized.changed};
}

export async function updateSeries(env: Env, requestId: string, seriesId: string, input: SeriesInput, effectiveFromDate: string, now = Date.now()) {
  if (!validRequestId(requestId)) throw new Error("invalid_request_id");
  const prior = await env.ALARM_DB.prepare("SELECT series_id,revision,command_type,payload_json FROM series_commands WHERE request_id=?").bind(requestId).first<{series_id:string;revision:number;command_type:string;payload_json:string|null}>();
  if(prior&&(prior.series_id!==seriesId||prior.command_type!=="update"))throw new Error("request_id_reused");
  // Creation defaults must never become an implicit policy change on an edit.
  let currentPolicy:AlertPolicy|undefined;
  let previousSpec:SeriesSpec|undefined;
  if(prior){
    // Resolve retries against their accepted snapshot, even after later policy
    // edits, rather than reinterpret a lossy compatibility mode against today.
    const accepted=JSON.parse(prior.payload_json??"{}") as {spec:SeriesSpec};
    previousSpec=accepted.spec;
    currentPolicy=accepted.spec.alert_policy??policyForLegacyMode(accepted.spec.mode);
  }else{
    const rule=await env.ALARM_DB.prepare("SELECT spec_json FROM series_rules WHERE series_id=? AND effective_from_date<=? ORDER BY effective_from_date DESC LIMIT 1").bind(seriesId,effectiveFromDate).first<{spec_json:string}>();
    if(!rule)throw new Error("series_rule_not_found");
    const current=JSON.parse(rule.spec_json) as SeriesSpec;
    previousSpec=current;
    currentPolicy=current.alert_policy??policyForLegacyMode(current.mode);
  }
  // Preserve production note fields on unrelated edits, including accepted retries.
  const spec=normalizeSeriesInput({...input,
    notes:input.notes===undefined?previousSpec?.notes:input.notes,
    note_title:input.note_title===undefined?previousSpec?.note_title:input.note_title,
    notes_preview:input.notes_preview===undefined?previousSpec?.notes_preview:input.notes_preview
  },currentPolicy);
  const problem = validateSeries(spec); if (problem) throw new Error(problem);
  const today = dateAt(now,spec.timezone);
  if (effectiveFromDate < today || effectiveFromDate < spec.start_date) throw new Error("effective_date_in_past");
  if (prior) {
    if (prior.series_id !== seriesId||prior.command_type!=="update"||prior.payload_json!==JSON.stringify({effective_from_date:effectiveFromDate,spec})) throw new Error("request_id_reused");
    const materialized = await materializeSeries(env,seriesId,now);
    return {...prior,duplicate:true,materialized:materialized.changed};
  }
  const current = await env.ALARM_DB.prepare("SELECT revision,enabled FROM alarm_series WHERE series_id=?").bind(seriesId).first<{revision:number;enabled:number}>();
  if (!current) throw new Error("series_not_found");
  if (!current.enabled) throw new Error("series_disabled");
  const revision = current.revision + 1; const at = isoNow(now); const payload = JSON.stringify(spec);
  await env.ALARM_DB.batch([
    env.ALARM_DB.prepare("UPDATE alarm_series SET revision=?,updated_at=?,materialized_through=NULL WHERE series_id=? AND revision=?").bind(revision,at,seriesId,current.revision),
    env.ALARM_DB.prepare("INSERT INTO series_rules(series_id,revision,effective_from_date,spec_json,created_at) VALUES(?,?,?,?,?) ON CONFLICT(series_id,effective_from_date) DO UPDATE SET revision=excluded.revision,spec_json=excluded.spec_json,created_at=excluded.created_at").bind(seriesId,revision,effectiveFromDate,payload,at),
    env.ALARM_DB.prepare("INSERT INTO series_commands(request_id,series_id,revision,command_type,payload_json,created_at) VALUES(?,?,?,'update',?,?)").bind(requestId,seriesId,revision,JSON.stringify({effective_from_date:effectiveFromDate,spec}),at),
  ]);
  const materialized = await materializeSeries(env,seriesId,now);
  if (materialized.changed) await sendWakeHints(env).catch(()=>undefined);
  return {series_id:seriesId,revision,duplicate:false,materialized:materialized.changed};
}

export async function disableSeries(env: Env, requestId: string, seriesId: string, now = Date.now()) {
  if (!validRequestId(requestId)) throw new Error("invalid_request_id");
  const prior = await env.ALARM_DB.prepare("SELECT series_id,revision,command_type FROM series_commands WHERE request_id=?").bind(requestId).first<{series_id:string;revision:number;command_type:string}>();
  if (prior && (prior.series_id !== seriesId||prior.command_type!=="disable")) throw new Error("request_id_reused");
  const current = await env.ALARM_DB.prepare("SELECT revision,enabled FROM alarm_series WHERE series_id=?").bind(seriesId).first<{revision:number;enabled:number}>();
  if (!current) throw new Error("series_not_found");
  const revision = prior?.revision ?? current.revision + 1; const at = isoNow(now);
  if (!prior) await env.ALARM_DB.batch([
    env.ALARM_DB.prepare("UPDATE alarm_series SET revision=?,enabled=0,disabled_at=?,updated_at=? WHERE series_id=? AND revision=?").bind(revision,at,at,seriesId,current.revision),
    env.ALARM_DB.prepare("INSERT INTO series_commands(request_id,series_id,revision,command_type,created_at) VALUES(?,?,?,'disable',?)").bind(requestId,seriesId,revision,at),
  ]);
  const rows = await env.ALARM_DB.prepare("SELECT alarm_id,revision FROM alarms WHERE series_id=? AND fire_at_epoch_ms>? AND canceled=0 LIMIT 500").bind(seriesId,now).all<{alarm_id:string;revision:number}>();
  const statements = rows.results.flatMap(a=>[
    env.ALARM_DB.prepare("UPDATE alarms SET revision=?,canceled=1,canceled_at=?,updated_at=?,snoozed_until=NULL WHERE alarm_id=? AND revision=?").bind(a.revision+1,at,at,a.alarm_id,a.revision),
    env.ALARM_DB.prepare("INSERT INTO alarm_history(alarm_id,revision,state,observed_at,detail) VALUES(?,?, 'received',?,'series disabled; device cancellation pending')").bind(a.alarm_id,a.revision+1,at),
  ]);
  await runBatches(env,statements);
  if (rows.results.length) await sendWakeHints(env).catch(()=>undefined);
  return {series_id:seriesId,revision,duplicate:Boolean(prior),canceled:rows.results.length};
}

export async function materializeSeries(env: Env, seriesId: string, now = Date.now()): Promise<{changed:number;through_date:string}> {
  const series = await env.ALARM_DB.prepare("SELECT * FROM alarm_series WHERE series_id=?").bind(seriesId).first<SeriesRow>();
  if (!series) throw new Error("series_not_found");
  const through = addDays(new Date(now).toISOString().slice(0,10),MATERIALIZED_DAYS);
  if (!series.enabled) return {changed:0,through_date:through};
  const from = addDays(new Date(now).toISOString().slice(0,10),-2);
  const rules = (await env.ALARM_DB.prepare("SELECT revision,effective_from_date,spec_json FROM series_rules WHERE series_id=? ORDER BY effective_from_date ASC LIMIT 100").bind(seriesId).all<RuleRow>()).results;
  if (!rules.length) throw new Error("series_has_no_rule");
  const existing = (await env.ALARM_DB.prepare("SELECT * FROM alarms WHERE series_id=? AND occurrence_local_date BETWEEN ? AND ? LIMIT 200").bind(seriesId,from,through).all<AlarmRow>()).results;
  const exceptions = (await env.ALARM_DB.prepare("SELECT local_date,kind,override_json FROM occurrence_exceptions WHERE series_id=? AND local_date BETWEEN ? AND ? LIMIT 200").bind(seriesId,from,through).all<ExceptionRow>()).results;
  const byDate = new Map(existing.map(a=>[a.occurrence_local_date,a]));
  const exceptionByDate = new Map(exceptions.map(e=>[e.local_date,e]));
  const expected = new Set<string>();
  const statements: D1PreparedStatement[] = [];
  let changed=0;
  for (let date=from; date<=through; date=addDays(date,1)) {
    if(series.terminate_from_date&&date>=series.terminate_from_date)continue;
    const rule = [...rules].reverse().find(r=>r.effective_from_date<=date);
    if (!rule) continue;
    const spec=JSON.parse(rule.spec_json) as SeriesSpec;
    const original=occurrenceForDate(date,spec);
    if (!original) continue;
    const exception=exceptionByDate.get(date);
    const override=exception?.kind==="override"&&exception.override_json?JSON.parse(exception.override_json) as OccurrenceOverride:null;
    const adjusted=override?occurrenceForDate(override.date_local??date,{...spec,start_date:override.date_local??spec.start_date,end_date:null,recurrence:{kind:"daily"},time_local:override.time_local??spec.time_local,timezone:override.timezone??spec.timezone}):original;
    if (!adjusted) continue;
    const fireAt=adjusted.fire_at_epoch_ms;
    const old=byDate.get(date);
    if (!isFuture(fireAt,now) && (!old || !isFuture(old.fire_at_epoch_ms,now))) continue;
    expected.add(date);
    const skip=exception?.kind==="skip";
    const label=override?.label??spec.label; const policy=override?.alert_policy??spec.alert_policy??policyForLegacyMode(override?.mode??spec.mode); const mode=legacyModeForPolicy(policy);
    const zone=override?.timezone??spec.timezone; const summary=recurrenceSummary(spec.recurrence);
    const entityKind=spec.entity_kind??"reminder";const durationMinutes=entityKind==="event"?(spec.duration_minutes??60):0;const priorityLevel=normalizePriority(override?.priority_level??spec.priority_level);
    const overrideJson=override?JSON.stringify(override):null;
    const notes=override && "notes" in override ? override.notes??null : spec.notes??null;
    const noteTitle=override && "note_title" in override ? override.note_title??null : spec.note_title??null;
    const notesPreview=override?.notes_preview??spec.notes_preview??"body";
    const calendarEventId=series.calendar_event_id;const calendarLead=series.calendar_lead_minutes;
    const calendarStart=calendarEventId&&calendarLead!==null?fireAt+calendarLead*60_000:null;
    if (!old) {
      const id=await occurrenceId(seriesId,date); const at=isoNow(now);
      statements.push(env.ALARM_DB.prepare("INSERT OR IGNORE INTO alarms(alarm_id,revision,fire_at,fire_at_epoch_ms,display_timezone,label,mode,alert_policy,entity_kind,duration_minutes,all_day,notes,note_title,notes_preview,location,priority_level,canceled,created_at,updated_at,canceled_at,series_id,occurrence_local_date,scheduled_local_datetime,recurrence_summary,skipped,override_json,calendar_event_id,calendar_instance_start_ms,calendar_lead_minutes,calendar_link_mode) VALUES(?,1,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")
        .bind(id,adjusted.fire_at,fireAt,zone,label,mode,policy,entityKind,durationMinutes,spec.all_day?1:0,notes,noteTitle,notesPreview,spec.location?.trim()||null,priorityLevel,skip?1:0,at,at,skip?at:null,seriesId,date,adjusted.scheduled_local_datetime,summary,skip?1:0,overrideJson,calendarEventId,calendarStart,calendarLead,series.calendar_link_mode));
      if (!skip) statements.push(env.ALARM_DB.prepare("INSERT INTO alarm_history(alarm_id,revision,state,observed_at,detail) VALUES(?,1,'received',?,'recurring occurrence materialized; device arming pending')").bind(id,at));
      changed++;
    } else if (isFuture(old.fire_at_epoch_ms,now) && (old.fire_at!==adjusted.fire_at || old.display_timezone!==zone || old.label!==label || old.mode!==mode || old.alert_policy!==policy || old.entity_kind!==entityKind || old.duration_minutes!==durationMinutes || Boolean(old.all_day)!==Boolean(spec.all_day) || old.notes!==notes || old.note_title!==noteTitle || old.notes_preview!==notesPreview || old.location!==(spec.location?.trim()||null) || old.priority_level!==priorityLevel || Boolean(old.canceled)!==skip || Boolean(old.skipped)!==skip || old.override_json!==overrideJson || old.calendar_event_id!==calendarEventId || old.calendar_instance_start_ms!==calendarStart || old.calendar_lead_minutes!==calendarLead || old.calendar_link_mode!==series.calendar_link_mode)) {
      const revision=old.revision+1; const at=isoNow(now);
      statements.push(env.ALARM_DB.prepare("UPDATE alarms SET revision=?,fire_at=?,fire_at_epoch_ms=?,display_timezone=?,label=?,mode=?,alert_policy=?,entity_kind=?,duration_minutes=?,all_day=?,notes=?,note_title=?,notes_preview=?,location=?,priority_level=?,canceled=?,canceled_at=?,updated_at=?,scheduled_local_datetime=?,recurrence_summary=?,skipped=?,skip_reason=?,override_json=?,calendar_event_id=?,calendar_instance_start_ms=?,calendar_lead_minutes=?,calendar_link_mode=?,snoozed_until=NULL,snooze_count=0 WHERE alarm_id=? AND revision=?")
        .bind(revision,adjusted.fire_at,fireAt,zone,label,mode,policy,entityKind,durationMinutes,spec.all_day?1:0,notes,noteTitle,notesPreview,spec.location?.trim()||null,priorityLevel,skip?1:0,skip?at:null,at,adjusted.scheduled_local_datetime,summary,skip?1:0,skip?"occurrence_skipped":null,overrideJson,calendarEventId,calendarStart,calendarLead,series.calendar_link_mode,old.alarm_id,old.revision));
      statements.push(env.ALARM_DB.prepare("INSERT INTO alarm_history(alarm_id,revision,state,observed_at,detail) VALUES(?,?, 'received',?,?)").bind(old.alarm_id,revision,at,skip?"occurrence skipped; device cancellation pending":"recurring occurrence updated; device arming pending"));
      changed++;
    }
  }
  // A future recurrence edit may remove a previously materialized weekday/date.
  for (const old of existing) {
    if (expected.has(old.occurrence_local_date) || !isFuture(old.fire_at_epoch_ms,now) || old.canceled) continue;
    const revision=old.revision+1; const at=isoNow(now);
    statements.push(env.ALARM_DB.prepare("UPDATE alarms SET revision=?,canceled=1,canceled_at=?,updated_at=?,snoozed_until=NULL WHERE alarm_id=? AND revision=?").bind(revision,at,at,old.alarm_id,old.revision));
    statements.push(env.ALARM_DB.prepare("INSERT INTO alarm_history(alarm_id,revision,state,observed_at,detail) VALUES(?,?, 'received',?,'removed by recurrence edit; device cancellation pending')").bind(old.alarm_id,revision,at));
    changed++;
  }
  await runBatches(env,statements);
  await env.ALARM_DB.prepare("UPDATE alarm_series SET materialized_through=? WHERE series_id=?").bind(through,seriesId).run();
  return {changed,through_date:through};
}

export async function materializeAll(env: Env, now=Date.now()) {
  const rows=(await env.ALARM_DB.prepare("SELECT series_id FROM alarm_series WHERE enabled=1 AND terminate_from_date IS NULL ORDER BY created_at ASC LIMIT ?").bind(MAX_ENABLED_SERIES).all<{series_id:string}>()).results;
  let changed=0;
  for (const row of rows) changed+=(await materializeSeries(env,row.series_id,now)).changed;
  if (changed) await sendWakeHints(env).catch(()=>undefined);
  return {series_count:rows.length,changed};
}

/**
 * Expands compact recurrence definitions only inside one bounded UI window.
 * This is read-only: it never creates occurrence rows or changes the rolling
 * execution/materialization horizon.
 */
export async function expandSeriesWindow(env:Env,fromEpochMs:number,toEpochMs:number):Promise<ScheduleWindowRow[]> {
  if(!Number.isFinite(fromEpochMs)||!Number.isFinite(toEpochMs)||toEpochMs<fromEpochMs||toEpochMs-fromEpochMs>93*DAY_MS)throw new Error("invalid_schedule_range");
  const seriesRows=(await env.ALARM_DB.prepare("SELECT * FROM alarm_series WHERE enabled=1 ORDER BY created_at ASC LIMIT ?").bind(MAX_SERIES_ROWS).all<SeriesRow>()).results;
  const out:ScheduleWindowRow[]=[];
  // Two guard days cover timezone offsets and overrides that cross midnight.
  const fromDate=addDays(new Date(fromEpochMs).toISOString().slice(0,10),-2);
  const throughDate=addDays(new Date(toEpochMs).toISOString().slice(0,10),2);
  for(const series of seriesRows){
    const rules=(await env.ALARM_DB.prepare("SELECT revision,effective_from_date,spec_json FROM series_rules WHERE series_id=? ORDER BY effective_from_date ASC LIMIT 100").bind(series.series_id).all<RuleRow>()).results;
    if(!rules.length)continue;
    const exceptions=(await env.ALARM_DB.prepare("SELECT local_date,kind,override_json FROM occurrence_exceptions WHERE series_id=? AND local_date BETWEEN ? AND ? LIMIT 200").bind(series.series_id,fromDate,throughDate).all<ExceptionRow>()).results;
    const exceptionByDate=new Map(exceptions.map(value=>[value.local_date,value]));
    for(let date=fromDate;date<=throughDate;date=addDays(date,1)){
      if(series.terminate_from_date&&date>=series.terminate_from_date)continue;
      const rule=[...rules].reverse().find(value=>value.effective_from_date<=date);if(!rule)continue;
      const spec=JSON.parse(rule.spec_json) as SeriesSpec;
      const original=occurrenceForDate(date,spec);if(!original)continue;
      const exception=exceptionByDate.get(date);
      const override=exception?.kind==="override"&&exception.override_json?JSON.parse(exception.override_json) as OccurrenceOverride:null;
      const adjusted=override?occurrenceForDate(override.date_local??date,{...spec,start_date:override.date_local??spec.start_date,end_date:null,recurrence:{kind:"daily"},time_local:override.time_local??spec.time_local,timezone:override.timezone??spec.timezone}):original;
      if(!adjusted||adjusted.fire_at_epoch_ms<fromEpochMs||adjusted.fire_at_epoch_ms>toEpochMs)continue;
      const policy=override?.alert_policy??spec.alert_policy??policyForLegacyMode(override?.mode??spec.mode);
      const calendarStart=series.calendar_event_id&&series.calendar_lead_minutes!==null?adjusted.fire_at_epoch_ms+series.calendar_lead_minutes*60_000:null;
      const skipped=exception?.kind==="skip";
      out.push({
        alarm_id:await occurrenceId(series.series_id,date),revision:1,fire_at:adjusted.fire_at,fire_at_epoch_ms:adjusted.fire_at_epoch_ms,
        display_timezone:override?.timezone??spec.timezone,label:override?.label??spec.label,mode:legacyModeForPolicy(policy),alert_policy:policy,
        entity_kind:spec.entity_kind??"reminder",duration_minutes:(spec.entity_kind??"reminder")==="event"?(spec.duration_minutes??60):0,all_day:spec.all_day?1:0,notes:override && "notes" in override ? override.notes??null : spec.notes??null,note_title:override && "note_title" in override ? override.note_title??null : spec.note_title??null,notes_preview:override?.notes_preview??spec.notes_preview??"body",location:spec.location?.trim()||null,priority_level:normalizePriority(override?.priority_level??spec.priority_level),
        canceled:skipped?1:0,created_at:series.created_at,updated_at:series.updated_at,canceled_at:skipped?series.updated_at:null,
        series_id:series.series_id,occurrence_local_date:date,scheduled_local_datetime:adjusted.scheduled_local_datetime,
        recurrence_summary:recurrenceSummary(spec.recurrence),skipped:skipped?1:0,override_json:override?JSON.stringify(override):null,
        calendar_event_id:series.calendar_event_id,calendar_instance_start_ms:calendarStart,calendar_lead_minutes:series.calendar_lead_minutes,
        calendar_link_mode:series.calendar_link_mode,virtual_occurrence:true,
      });
    }
  }
  return out.sort((a,b)=>a.fire_at_epoch_ms-b.fire_at_epoch_ms||a.alarm_id.localeCompare(b.alarm_id));
}

/** Materializes exactly one explicitly edited virtual occurrence, never a range. */
export async function ensureSeriesOccurrence(env:Env,seriesId:string,localDate:string,now=Date.now()):Promise<{alarm_id:string}> {
  const existing=await env.ALARM_DB.prepare("SELECT alarm_id FROM alarms WHERE series_id=? AND occurrence_local_date=?").bind(seriesId,localDate).first<{alarm_id:string}>();if(existing)return existing;
  const series=await env.ALARM_DB.prepare("SELECT * FROM alarm_series WHERE series_id=?").bind(seriesId).first<SeriesRow>();if(!series?.enabled||(series.terminate_from_date&&localDate>=series.terminate_from_date))throw new Error("series_occurrence_not_found");
  const rule=await env.ALARM_DB.prepare("SELECT revision,effective_from_date,spec_json FROM series_rules WHERE series_id=? AND effective_from_date<=? ORDER BY effective_from_date DESC LIMIT 1").bind(seriesId,localDate).first<RuleRow>();if(!rule)throw new Error("series_rule_not_found");
  const spec=JSON.parse(rule.spec_json) as SeriesSpec;const original=occurrenceForDate(localDate,spec);if(!original)throw new Error("series_occurrence_not_found");
  const exception=await env.ALARM_DB.prepare("SELECT local_date,kind,override_json FROM occurrence_exceptions WHERE series_id=? AND local_date=?").bind(seriesId,localDate).first<ExceptionRow>();
  const override=exception?.kind==="override"&&exception.override_json?JSON.parse(exception.override_json) as OccurrenceOverride:null;
  const adjusted=override?occurrenceForDate(override.date_local??localDate,{...spec,start_date:override.date_local??spec.start_date,end_date:null,recurrence:{kind:"daily"},time_local:override.time_local??spec.time_local,timezone:override.timezone??spec.timezone}):original;if(!adjusted)throw new Error("series_occurrence_not_found");
  const notes=override && "notes" in override ? override.notes??null : spec.notes??null;const noteTitle=override && "note_title" in override ? override.note_title??null : spec.note_title??null;const notesPreview=override?.notes_preview??spec.notes_preview??"body";
  const policy=override?.alert_policy??spec.alert_policy??policyForLegacyMode(override?.mode??spec.mode);const skipped=exception?.kind==="skip";const at=isoNow(now);const id=await occurrenceId(seriesId,localDate);const calendarStart=series.calendar_event_id&&series.calendar_lead_minutes!==null?adjusted.fire_at_epoch_ms+series.calendar_lead_minutes*60_000:null;
  await env.ALARM_DB.batch([
    env.ALARM_DB.prepare("INSERT OR IGNORE INTO alarms(alarm_id,revision,fire_at,fire_at_epoch_ms,display_timezone,label,mode,alert_policy,entity_kind,duration_minutes,all_day,notes,note_title,notes_preview,location,priority_level,canceled,created_at,updated_at,canceled_at,series_id,occurrence_local_date,scheduled_local_datetime,recurrence_summary,skipped,override_json,calendar_event_id,calendar_instance_start_ms,calendar_lead_minutes,calendar_link_mode) VALUES(?,1,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")
      .bind(id,adjusted.fire_at,adjusted.fire_at_epoch_ms,override?.timezone??spec.timezone,override?.label??spec.label,legacyModeForPolicy(policy),policy,spec.entity_kind??"reminder",(spec.entity_kind??"reminder")==="event"?(spec.duration_minutes??60):0,spec.all_day?1:0,notes,noteTitle,notesPreview,spec.location?.trim()||null,normalizePriority(override?.priority_level??spec.priority_level),skipped?1:0,at,at,skipped?at:null,seriesId,localDate,adjusted.scheduled_local_datetime,recurrenceSummary(spec.recurrence),skipped?1:0,override?JSON.stringify(override):null,series.calendar_event_id,calendarStart,series.calendar_lead_minutes,series.calendar_link_mode),
    env.ALARM_DB.prepare("INSERT INTO alarm_history(alarm_id,revision,state,observed_at,detail) VALUES(?,1,'received',?,'explicit far-future occurrence materialized for mutation')").bind(id,at),
  ]);
  return {alarm_id:id};
}

export async function skipOccurrence(env: Env, requestId: string, alarmId: string, now=Date.now()) {
  if (!validRequestId(requestId)) throw new Error("invalid_request_id");
  const prior=await env.ALARM_DB.prepare("SELECT alarm_id,revision,command_type FROM alarm_commands WHERE request_id=?").bind(requestId).first<{alarm_id:string;revision:number;command_type:string}>();
  if (prior) {if(prior.alarm_id!==alarmId||prior.command_type!=="cancel")throw new Error("request_id_reused");return {...prior,duplicate:true};}
  const row=await env.ALARM_DB.prepare("SELECT alarm_id,revision,series_id,occurrence_local_date,fire_at_epoch_ms FROM alarms WHERE alarm_id=?").bind(alarmId).first<AlarmRow & {series_id:string;fire_at_epoch_ms:number}>();
  if (!row?.series_id || !row.occurrence_local_date) throw new Error("recurring_occurrence_not_found");
  if (row.fire_at_epoch_ms <= now) throw new Error("occurrence_not_future");
  const revision=row.revision+1; const at=isoNow(now);
  await env.ALARM_DB.batch([
    env.ALARM_DB.prepare("INSERT INTO occurrence_exceptions(series_id,local_date,kind,override_json,updated_at) VALUES(?,?,'skip',NULL,?) ON CONFLICT(series_id,local_date) DO UPDATE SET kind='skip',override_json=NULL,updated_at=excluded.updated_at").bind(row.series_id,row.occurrence_local_date,at),
    env.ALARM_DB.prepare("UPDATE alarms SET revision=?,canceled=1,skipped=1,skip_reason='owner_skipped',canceled_at=?,updated_at=?,snoozed_until=NULL WHERE alarm_id=? AND revision=?").bind(revision,at,at,alarmId,row.revision),
    env.ALARM_DB.prepare("INSERT INTO alarm_commands(command_id,request_id,alarm_id,revision,command_type,created_at) VALUES(?,?,?,?,'cancel',?)").bind(crypto.randomUUID(),requestId,alarmId,revision,at),
    env.ALARM_DB.prepare("INSERT INTO alarm_history(alarm_id,revision,state,observed_at,detail) VALUES(?,?, 'received',?,'occurrence skip accepted; device cancellation pending')").bind(alarmId,revision,at),
  ]);
  await sendWakeHints(env).catch(()=>undefined);
  return {alarm_id:alarmId,series_id:row.series_id,revision,duplicate:false};
}

export async function overrideOccurrence(env: Env, requestId: string, alarmId: string, override: OccurrenceOverride, now=Date.now()) {
  if (!validRequestId(requestId)) throw new Error("invalid_request_id");
  const prior=await env.ALARM_DB.prepare("SELECT alarm_id,revision,command_type FROM alarm_commands WHERE request_id=?").bind(requestId).first<{alarm_id:string;revision:number;command_type:string}>();
  if (prior) {if(prior.alarm_id!==alarmId||prior.command_type!=="schedule")throw new Error("request_id_reused");return {...prior,duplicate:true};}
  const row=await env.ALARM_DB.prepare("SELECT * FROM alarms WHERE alarm_id=?").bind(alarmId).first<AlarmRow & {series_id:string}>();
  if (!row?.series_id || !row.occurrence_local_date) throw new Error("recurring_occurrence_not_found");
  if (row.fire_at_epoch_ms <= now) throw new Error("occurrence_not_future");
  const rule=await env.ALARM_DB.prepare("SELECT spec_json FROM series_rules WHERE series_id=? AND effective_from_date<=? ORDER BY effective_from_date DESC LIMIT 1").bind(row.series_id,row.occurrence_local_date).first<{spec_json:string}>();
  if (!rule) throw new Error("series_rule_not_found");
  const base=JSON.parse(rule.spec_json) as SeriesSpec;
  const previous=row.override_json?JSON.parse(row.override_json) as OccurrenceOverride:{};
  const {mode,alert_policy:policy}=resolveDelivery(override,row.alert_policy as AlertPolicy);
  const merged:OccurrenceOverride={...previous,...override,mode,alert_policy:policy};
  delete merged.urgency;delete merged.calendar_only;
  const spec={...base,time_local:merged.time_local??base.time_local,timezone:merged.timezone??base.timezone,label:merged.label??base.label,mode,alert_policy:policy,priority_level:normalizePriority(merged.priority_level??base.priority_level)};
  const problem=validateSeries(spec); if (problem) throw new Error(problem);
  const next=occurrenceForDate(row.occurrence_local_date,spec);
  if (!next || next.fire_at_epoch_ms<=now) throw new Error("override_time_not_future");
  const revision=row.revision+1; const at=isoNow(now); const payload=JSON.stringify(merged);
  await env.ALARM_DB.batch([
    env.ALARM_DB.prepare("INSERT INTO occurrence_exceptions(series_id,local_date,kind,override_json,updated_at) VALUES(?,?,'override',?,?) ON CONFLICT(series_id,local_date) DO UPDATE SET kind='override',override_json=excluded.override_json,updated_at=excluded.updated_at").bind(row.series_id,row.occurrence_local_date,payload,at),
    env.ALARM_DB.prepare("UPDATE alarms SET revision=?,fire_at=?,fire_at_epoch_ms=?,display_timezone=?,label=?,mode=?,alert_policy=?,priority_level=?,canceled=0,canceled_at=NULL,skipped=0,skip_reason=NULL,override_json=?,scheduled_local_datetime=?,updated_at=?,snoozed_until=NULL,snooze_count=0 WHERE alarm_id=? AND revision=?")
      .bind(revision,next.fire_at,next.fire_at_epoch_ms,spec.timezone,spec.label.trim(),spec.mode,policy,normalizePriority(spec.priority_level),payload,next.scheduled_local_datetime,at,alarmId,row.revision),
    env.ALARM_DB.prepare("INSERT INTO alarm_commands(command_id,request_id,alarm_id,revision,command_type,created_at) VALUES(?,?,?,?,'schedule',?)").bind(crypto.randomUUID(),requestId,alarmId,revision,at),
    env.ALARM_DB.prepare("INSERT INTO alarm_history(alarm_id,revision,state,observed_at,detail) VALUES(?,?, 'received',?,'occurrence override accepted; device arming pending')").bind(alarmId,revision,at),
  ]);
  await sendWakeHints(env).catch(()=>undefined);
  return {alarm_id:alarmId,series_id:row.series_id,revision,duplicate:false,fire_at:next.fire_at};
}

export async function terminateSeriesFrom(env:Env,requestId:string,seriesId:string,fromDate:string,now=Date.now()){
  if(!validRequestId(requestId)||!/\d{4}-\d{2}-\d{2}/.test(fromDate))throw new Error("invalid_termination");
  const payload=JSON.stringify({scope:"this_and_following",from_date:fromDate});
  const prior=await env.ALARM_DB.prepare("SELECT entity_id,revision,payload_json FROM control_commands WHERE request_id=?").bind(requestId).first<{entity_id:string;revision:number;payload_json:string}>();
  if(prior){if(prior.entity_id!==seriesId||prior.payload_json!==payload)throw new Error("request_id_reused");return {series_id:seriesId,revision:prior.revision,duplicate:true};}
  const current=await env.ALARM_DB.prepare("SELECT revision,enabled FROM alarm_series WHERE series_id=?").bind(seriesId).first<{revision:number;enabled:number}>();
  if(!current||!current.enabled)throw new Error("series_not_found");
  const revision=current.revision+1,at=isoNow(now);
  await env.ALARM_DB.batch([
    env.ALARM_DB.prepare("UPDATE alarm_series SET revision=?,terminate_from_date=?,updated_at=?,materialized_through=NULL WHERE series_id=? AND revision=?").bind(revision,fromDate,at,seriesId,current.revision),
    env.ALARM_DB.prepare("INSERT INTO control_commands(request_id,entity_id,operation,revision,payload_json,created_at) VALUES(?,?,'terminate_series',?,?,?)").bind(requestId,seriesId,revision,payload,at),
  ]);
  const materialized=await materializeSeries(env,seriesId,now);
  // Explicitly materialized UI occurrences may live well beyond the rolling
  // 90-day range, so terminate those rows without materializing the gap.
  const distant=(await env.ALARM_DB.prepare("SELECT alarm_id,revision FROM alarms WHERE series_id=? AND occurrence_local_date>=? AND canceled=0 LIMIT 500").bind(seriesId,fromDate).all<{alarm_id:string;revision:number}>()).results;
  const statements=distant.flatMap(row=>[
    env.ALARM_DB.prepare("UPDATE alarms SET revision=?,canceled=1,canceled_at=?,updated_at=?,snoozed_until=NULL WHERE alarm_id=? AND revision=?").bind(row.revision+1,at,at,row.alarm_id,row.revision),
    env.ALARM_DB.prepare("INSERT INTO alarm_history(alarm_id,revision,state,observed_at,detail) VALUES(?,?,'received',?,'series terminated from this occurrence; device cancellation pending')").bind(row.alarm_id,row.revision+1,at),
  ]);
  await runBatches(env,statements);
  const changed=materialized.changed+distant.length;if(changed)await sendWakeHints(env).catch(()=>undefined);
  return {series_id:seriesId,revision,duplicate:false,canceled:changed};
}

async function runBatches(env:Env,statements:D1PreparedStatement[]) {
  for (let i=0;i<statements.length;i+=40) await env.ALARM_DB.batch(statements.slice(i,i+40));
}
