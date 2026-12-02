import type { Env } from "./types.ts";
import {normalizePriority,validPriorityInput} from "./priority.ts";
import {resolveDelivery,policyForLegacyMode,legacyModeForPolicy,type AlertPolicy,type Mode,type Urgency} from "./delivery.ts";
import {rejectManagedDailyAlarm} from "./daily-ownership.ts";
export {policyForLegacyMode,legacyModeForPolicy};
export type {AlertPolicy,Mode};

export type EntityKind = "event" | "reminder";
export interface AlarmInput {
  fire_at: string; display_timezone: string; label: string; mode?: Mode; alert_policy?: AlertPolicy;
  urgency?:Urgency;calendar_only?:boolean;
  entity_kind?: EntityKind; duration_minutes?: number; all_day?: boolean; notes?: string | null; note_title?: string | null; notes_preview?: "body" | "title"; location?: string | null; priority_level?: number;
}

export function validateAlarm(input: AlarmInput): string | null {
  if (!/^\d{4}-\d{2}-\d{2}T/.test(input.fire_at) || !Number.isFinite(Date.parse(input.fire_at))) return "invalid_fire_at";
  if (Date.parse(input.fire_at) <= Date.now()) return "fire_at_not_future";
  if (!input.display_timezone || input.display_timezone.length > 64) return "invalid_display_timezone";
  if (!input.label.trim() || input.label.length > 200) return "invalid_label";
  if (input.mode!==undefined&&!["loud", "vibrate", "silent"].includes(input.mode)) return "invalid_mode";
  if (input.alert_policy && !["none","vibrate","gentle","urgent","legacy_silent"].includes(input.alert_policy)) return "invalid_alert_policy";
  if(input.urgency!==undefined&&!["high","low","no_urgency"].includes(input.urgency))return "invalid_urgency";
  if(input.calendar_only!==undefined&&typeof input.calendar_only!=="boolean")return "invalid_calendar_only";
  try{resolveDelivery(input);}catch{return "contradictory_delivery";}
  if (input.entity_kind && !["event","reminder"].includes(input.entity_kind)) return "invalid_entity_kind";
  if (input.duration_minutes!==undefined&&(!Number.isInteger(input.duration_minutes)||input.duration_minutes<0||input.duration_minutes>10080)) return "invalid_duration_minutes";
  if (input.entity_kind==="event"&&(input.duration_minutes??0)<1) return "event_requires_duration";
  if ((input.notes?.length??0)>2000) return "invalid_notes";
  if ((input.note_title?.length??0)>200) return "invalid_note_title";
  if (input.notes_preview!==undefined&&!(["body","title"] as const).includes(input.notes_preview)) return "invalid_notes_preview";
  if ((input.location?.length??0)>300) return "invalid_location";
  if (!validPriorityInput(input.priority_level)) return "invalid_priority_level";
  return null;
}

export async function mutateAlarm(env: Env, requestId: string, alarmId: string | null, input: AlarmInput | null, cancel = false) {
  if(alarmId)await rejectManagedDailyAlarm(env,alarmId);
  const prior = await env.ALARM_DB.prepare("SELECT alarm_id, revision FROM alarm_commands WHERE request_id=?")
    .bind(requestId).first<{alarm_id:string;revision:number}>();
  if (prior) return { alarm_id: prior.alarm_id, revision: prior.revision, duplicate: true };
  const id = alarmId ?? crypto.randomUUID();
  const current = await env.ALARM_DB.prepare("SELECT revision,series_id,entity_kind,duration_minutes,all_day,notes,note_title,notes_preview,location,priority_level,alert_policy FROM alarms WHERE alarm_id=?").bind(id).first<{revision:number;series_id:string|null;entity_kind:EntityKind;duration_minutes:number;all_day:number;notes:string|null;note_title:string|null;notes_preview:"body"|"title";location:string|null;priority_level:number;alert_policy:AlertPolicy}>();
  if (alarmId && !current) throw new Error("alarm_not_found");
  if (current?.series_id) throw new Error("recurring_occurrence_requires_occurrence_tool");
  const revision = (current?.revision ?? 0) + 1;
  const now = new Date().toISOString();
  const commandId = crypto.randomUUID();
  if (cancel) {
    await env.ALARM_DB.batch([
      env.ALARM_DB.prepare("UPDATE alarms SET revision=?,canceled=1,canceled_at=?,updated_at=?,snoozed_until=NULL WHERE alarm_id=? AND revision=?")
        .bind(revision, now, now, id, revision - 1),
      env.ALARM_DB.prepare("INSERT INTO alarm_commands(command_id,request_id,alarm_id,revision,command_type,created_at) VALUES(?,?,?,?,\'cancel\',?)")
        .bind(commandId, requestId, id, revision, now),
      env.ALARM_DB.prepare("INSERT INTO alarm_history(alarm_id,revision,state,observed_at,detail) VALUES(?,?,\'received\',?,\'cancel accepted; device confirmation pending\')")
        .bind(id, revision, now),
    ]);
  } else {
    if (!input) throw new Error("missing_input");
    const epoch = Date.parse(input.fire_at);
    const {alert_policy:policy,mode:compatibilityMode}=resolveDelivery(input,current?.alert_policy);
    // Older clients do not know the presentation/provenance fields. A normal
    // update from such a client must not silently turn a native Event back into
    // a Reminder or erase its duration/details.
    const entityKind=input.entity_kind??current?.entity_kind??"reminder";
    const durationMinutes=entityKind==="event"?(input.duration_minutes??current?.duration_minutes??60):0;
    const allDay=input.all_day===undefined?Boolean(current?.all_day):input.all_day;
    const notes=input.notes===undefined?(current?.notes??null):input.notes;
    const noteTitle=input.note_title===undefined?(current?.note_title??null):input.note_title;
    const notesPreview=input.notes_preview??current?.notes_preview??"body";
    const location=input.location===undefined?(current?.location??null):(input.location?.trim()||null);
    const priorityLevel=normalizePriority(input.priority_level??current?.priority_level);
    await env.ALARM_DB.batch([
      current
        ? env.ALARM_DB.prepare("UPDATE alarms SET revision=?,fire_at=?,fire_at_epoch_ms=?,display_timezone=?,label=?,mode=?,alert_policy=?,entity_kind=?,duration_minutes=?,all_day=?,notes=?,note_title=?,notes_preview=?,location=?,priority_level=?,canceled=0,canceled_at=NULL,updated_at=?,snoozed_until=NULL,snooze_count=0 WHERE alarm_id=? AND revision=?")
            .bind(revision,input.fire_at,epoch,input.display_timezone,input.label.trim(),compatibilityMode,policy,entityKind,durationMinutes,allDay?1:0,notes,noteTitle,notesPreview,location,priorityLevel,now,id,revision-1)
        : env.ALARM_DB.prepare("INSERT INTO alarms(alarm_id,revision,fire_at,fire_at_epoch_ms,display_timezone,label,mode,alert_policy,entity_kind,duration_minutes,all_day,notes,note_title,notes_preview,location,priority_level,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)")
            .bind(id,revision,input.fire_at,epoch,input.display_timezone,input.label.trim(),compatibilityMode,policy,entityKind,durationMinutes,allDay?1:0,notes,noteTitle,notesPreview,location,priorityLevel,now,now),
      env.ALARM_DB.prepare("INSERT INTO alarm_commands(command_id,request_id,alarm_id,revision,command_type,created_at) VALUES(?,?,?,?,\'schedule\',?)")
        .bind(commandId,requestId,id,revision,now),
      env.ALARM_DB.prepare("INSERT INTO alarm_history(alarm_id,revision,state,observed_at,detail) VALUES(?,?,\'received\',?,\'accepted by bridge; not yet armed\')")
        .bind(id,revision,now),
    ]);
  }
  return { alarm_id:id, revision, duplicate:false };
}

export async function getAlarm(env: Env, alarmId: string) {
  return env.ALARM_DB.prepare("SELECT * FROM alarms WHERE alarm_id=?").bind(alarmId).first();
}
