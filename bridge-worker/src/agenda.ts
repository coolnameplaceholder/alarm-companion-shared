import type { Env } from "./types.ts";
import { PHONE_ARMED_DAYS } from "./series.ts";
import { getSheetSyncHealth } from "./sheets.ts";
import {effectiveUrgency,type AlertPolicy} from "./delivery.ts";

export type NormalizedStatus = "PENDING_SYNC" | "ARMED" | "FIRING" | "SNOOZED" | "DISMISSED" | "CANCELED" | "SKIPPED" | "FAILED" | "UNCONFIRMED";
interface AgendaRow {
  alarm_id:string; series_id:string|null; revision:number; fire_at:string; fire_at_epoch_ms:number;
  display_timezone:string; label:string; mode:string; alert_policy:string; canceled:number; skipped:number;
  entity_kind:"event"|"reminder"; duration_minutes:number; all_day:number; priority_level:number;
  scheduled_local_datetime:string|null; recurrence_summary:string|null; snoozed_until:string|null; snooze_count:number;
  latest_state:string|null; latest_observed_at:string|null; latest_snoozed_until:string|null; latest_snooze_count:number|null;
  latest_phone_revision:number|null;
}
export interface AgendaItem {
  occurrence_id:string; series_id:string|null; label:string; scheduled_time:string; scheduled_local_datetime:string|null;
  effective_time:string|null; timezone:string; mode:string; alert_policy:string; urgency:"high"|"low"|"no_urgency"|null; calendar_only:boolean; kind:"one_time"|"recurring"; recurrence_summary:string|null;
  entity_kind:"event"|"reminder"; duration_minutes:number; all_day:boolean; priority_level:number;
  status:NormalizedStatus; revision:number; snoozed_until:string|null; snooze_count:number;
  phone_armed_current_revision:boolean; phone_confirmation_pending:boolean; latest_phone_observed_at:string|null;
  latest_phone_acknowledged_revision:number|null;
}

export function normalizeStatus(row:AgendaRow,now=Date.now()):NormalizedStatus {
  if (row.skipped) return "SKIPPED";
  if (row.canceled) return "CANCELED";
  const state=row.latest_state;
  if (state==="failed") return "FAILED";
  if (state==="dismissed") return "DISMISSED";
  if (state==="cancelled") return "CANCELED";
  if (row.snoozed_until && Date.parse(row.snoozed_until)>now && !["fired","output_started","sound_started","vibration_started"].includes(state??"")) return "SNOOZED";
  if (state==="snoozed") {
    const until=row.latest_snoozed_until??row.snoozed_until;
    return until && Date.parse(until)>now ? "SNOOZED" : "UNCONFIRMED";
  }
  if (["fired","output_started","sound_started","vibration_started"].includes(state??"")) {
    const at=row.latest_observed_at?Date.parse(row.latest_observed_at):0;
    return now-at<=30*60_000 ? "FIRING" : "UNCONFIRMED";
  }
  if (state==="armed") return row.fire_at_epoch_ms>now ? "ARMED" : "UNCONFIRMED";
  return row.fire_at_epoch_ms>now ? "PENDING_SYNC" : "UNCONFIRMED";
}

export function toAgendaItem(row:AgendaRow,now=Date.now()):AgendaItem {
  const status=normalizeStatus(row,now);
  const snoozedUntil=status==="SNOOZED"?(row.snoozed_until??row.latest_snoozed_until):null;
  return {
    occurrence_id:row.alarm_id,series_id:row.series_id,label:row.label,scheduled_time:row.fire_at,
    scheduled_local_datetime:row.scheduled_local_datetime,effective_time:snoozedUntil??row.fire_at,
    timezone:row.display_timezone,mode:row.mode,alert_policy:row.alert_policy,urgency:effectiveUrgency(row.alert_policy as AlertPolicy),calendar_only:row.alert_policy==="none",kind:row.series_id?"recurring":"one_time",
    entity_kind:row.entity_kind??"reminder",duration_minutes:row.entity_kind==="event"?(row.duration_minutes??0):0,
    all_day:Boolean(row.all_day),priority_level:Number.isInteger(row.priority_level)?row.priority_level:1,
    recurrence_summary:row.recurrence_summary,status,revision:row.revision,
    snoozed_until:snoozedUntil,snooze_count:row.snooze_count??0,
    phone_armed_current_revision:status==="ARMED"||status==="SNOOZED",
    phone_confirmation_pending:row.canceled?row.latest_state!=="cancelled":status==="PENDING_SYNC",
    latest_phone_observed_at:row.latest_observed_at,
    latest_phone_acknowledged_revision:row.latest_phone_revision,
  };
}

export async function getAgenda(env:Env,from:string,to:string,limit=500,now=Date.now(),filter?:{mode?:string;alert_policy?:string;status?:NormalizedStatus;series_id?:string}) {
  const fromMs=Date.parse(from); const toMs=Date.parse(to);
  if (!Number.isFinite(fromMs)||!Number.isFinite(toMs)||toMs<fromMs||toMs-fromMs>93*86_400_000) throw new Error("invalid_agenda_range");
  if (!Number.isInteger(limit)||limit<1||limit>500) throw new Error("invalid_agenda_limit");
  const items:AgendaItem[]=[];
  let scanned=0;
  let exhausted=false;
  while (scanned<5000 && items.length<=limit) {
    const rows=(await env.ALARM_DB.prepare(`
    SELECT a.*,h.state AS latest_state,h.observed_at AS latest_observed_at,
           h.snoozed_until AS latest_snoozed_until,h.snooze_count AS latest_snooze_count,
           (SELECT MAX(revision) FROM alarm_history WHERE alarm_id=a.alarm_id AND acknowledgement_id IS NOT NULL) AS latest_phone_revision
    FROM alarms a LEFT JOIN alarm_history h ON h.sequence=(
      SELECT sequence FROM alarm_history WHERE alarm_id=a.alarm_id AND revision=a.revision
      -- A later server-side "received" bookkeeping row must not hide an
      -- authoritative phone acknowledgement for the same revision.
      ORDER BY CASE WHEN acknowledgement_id IS NOT NULL THEN 1 ELSE 0 END DESC,
               observed_at DESC,sequence DESC LIMIT 1)
    WHERE (a.fire_at_epoch_ms BETWEEN ? AND ? OR
           (a.snoozed_until IS NOT NULL AND a.snoozed_until BETWEEN ? AND ?))
    ORDER BY a.fire_at_epoch_ms ASC,a.alarm_id ASC LIMIT 250 OFFSET ?`)
      .bind(fromMs,toMs,from,to,scanned).all<AgendaRow>()).results;
    scanned+=rows.length;
    for (const row of rows) {
      const item=toAgendaItem(row,now);
      if ((!filter?.mode||item.mode===filter.mode)&&(!filter?.alert_policy||item.alert_policy===filter.alert_policy)&&(!filter?.status||item.status===filter.status)&&(!filter?.series_id||item.series_id===filter.series_id)) items.push(item);
      if (items.length>limit) break;
    }
    if (rows.length<250) {exhausted=true;break;}
  }
  return {from,to,items:items.slice(0,limit),truncated:items.length>limit||!exhausted,scanned};
}

export async function getDashboard(env:Env,now=Date.now()) {
  const from=new Date(now).toISOString(); const to=new Date(now+PHONE_ARMED_DAYS*86_400_000).toISOString();
  const agenda=await getAgenda(env,from,to,500,now);
  const counts:Record<string,number>={upcoming:0,loud:0,vibrate:0,silent:0,none:0,gentle:0,urgent:0,legacy_silent:0,armed:0,pending_sync:0,snoozed:0,failed:0,unconfirmed:0};
  let localArmedHorizon:string|null=null;
  let continuous=true;
  for (const item of agenda.items) {
    if (["CANCELED","SKIPPED","DISMISSED"].includes(item.status)) continue;
    counts.upcoming!++;
    counts[item.mode]=(counts[item.mode]??0)+1;
    counts[item.alert_policy]=(counts[item.alert_policy]??0)+1;
    if (item.status==="ARMED") counts.armed!++;
    if (item.status==="PENDING_SYNC") counts.pending_sync!++;
    if (item.status==="SNOOZED") counts.snoozed!++;
    if (item.status==="FAILED") counts.failed!++;
    if (item.status==="UNCONFIRMED") counts.unconfirmed!++;
    if (!item.phone_armed_current_revision) continuous=false;
    if (continuous && item.phone_armed_current_revision && (!localArmedHorizon || (item.effective_time??"")>localArmedHorizon)) localArmedHorizon=item.effective_time;
  }
  const health=await env.ALARM_DB.prepare("SELECT observed_at,report_json FROM health_reports ORDER BY observed_at DESC LIMIT 1").first<{observed_at:string;report_json:string}>();
  const horizon=await env.ALARM_DB.prepare("SELECT MIN(materialized_through) AS through_date,COUNT(*) AS series_count FROM alarm_series WHERE enabled=1 AND terminate_from_date IS NULL").first<{through_date:string|null;series_count:number}>();
  const mutation=await env.ALARM_DB.prepare("SELECT alarm_id,updated_at AS at,revision FROM alarms ORDER BY updated_at DESC,alarm_id DESC LIMIT 1").first<{alarm_id:string;at:string;revision:number}>();
  const sheet_sync=await getSheetSyncHealth(env);
  return {counts,phone_health:health?JSON.parse(health.report_json):null,phone_last_seen_at:health?.observed_at??null,
    materialized_through:horizon?.through_date??null,enabled_series_count:horizon?.series_count??0,
    local_phone_armed_through:localArmedHorizon,phone_horizon_days:PHONE_ARMED_DAYS,truncated:agenda.truncated,
    latest_canonical_mutation_at:mutation?.at??null,latest_canonical_alarm_id:mutation?.alarm_id??null,
    latest_canonical_revision:mutation?.revision??null,sheet_sync};
}
