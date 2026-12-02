import { dateAt, parseDate, resolveLocalTime } from "./recurrence.ts";
import type { Env } from "./types.ts";
import {rejectManagedDailyAlarm} from "./daily-ownership.ts";

export interface RescheduleInput {
  request_id:string;
  alarm_id:string;
  target_local_date:string;
  target_time_local:string;
  timezone:string;
}

interface AlarmRow {
  alarm_id:string;revision:number;series_id:string|null;occurrence_local_date:string|null;
  label:string;mode:string;alert_policy:string;display_timezone:string;canceled:number;created_at:string;override_json:string|null;
}

function addCalendarYears(date:string,years:number):string{
  const [year,month,day]=date.split("-").map(Number) as [number,number,number];
  const lastDay=new Date(Date.UTC(year+years,month,0)).getUTCDate();
  return `${year+years}-${String(month).padStart(2,"0")}-${String(Math.min(day,lastDay)).padStart(2,"0")}`;
}

export async function rescheduleAlarm(env:Env,input:RescheduleInput,now=Date.now()) {
  if(!/^[0-9a-f-]{36}$/i.test(input.request_id)||!/^[0-9a-f-]{36}$/i.test(input.alarm_id))throw new Error("invalid_identity");
  await rejectManagedDailyAlarm(env,input.alarm_id);
  if(!/^\d{4}-\d{2}-\d{2}$/.test(input.target_local_date)||!/^([01]\d|2[0-3]):[0-5]\d$/.test(input.target_time_local))throw new Error("invalid_local_datetime");
  try{parseDate(input.target_local_date);new Intl.DateTimeFormat("en",{timeZone:input.timezone}).format(0);}catch{throw new Error("invalid_timezone_or_date");}
  const today=dateAt(now,input.timezone);
  if(input.target_local_date<today||input.target_local_date>addCalendarYears(today,100))throw new Error("target_out_of_range");
  const fireAtMs=resolveLocalTime(input.target_local_date,input.target_time_local,input.timezone);
  if(fireAtMs<=now+5_000)throw new Error("target_not_future");
  const prior=await env.ALARM_DB.prepare("SELECT alarm_id,revision,command_type FROM alarm_commands WHERE request_id=?").bind(input.request_id).first<{alarm_id:string;revision:number;command_type:string}>();
  if(prior){
    if(prior.alarm_id!==input.alarm_id||prior.command_type!=="schedule")throw new Error("request_id_reused");
    const desired=await desiredAlarm(env,input.alarm_id);if(!desired)throw new Error("alarm_not_found");
    return {duplicate:true,desired};
  }
  const row=await env.ALARM_DB.prepare("SELECT alarm_id,revision,series_id,occurrence_local_date,label,mode,alert_policy,display_timezone,canceled,created_at,override_json FROM alarms WHERE alarm_id=?")
    .bind(input.alarm_id).first<AlarmRow>();
  if(!row)throw new Error("alarm_not_found");if(row.canceled)throw new Error("alarm_canceled");
  const revision=row.revision+1;const at=new Date(now).toISOString();const fireAt=new Date(fireAtMs).toISOString();
  const writes:D1PreparedStatement[]=[];
  if(row.series_id&&row.occurrence_local_date){
    const payload=JSON.stringify({...JSON.parse(row.override_json||"{}"),date_local:input.target_local_date,time_local:input.target_time_local,timezone:input.timezone});
    writes.push(env.ALARM_DB.prepare("INSERT INTO occurrence_exceptions(series_id,local_date,kind,override_json,updated_at) VALUES(?,?,'override',?,?) ON CONFLICT(series_id,local_date) DO UPDATE SET kind='override',override_json=excluded.override_json,updated_at=excluded.updated_at")
      .bind(row.series_id,row.occurrence_local_date,payload,at));
    writes.push(env.ALARM_DB.prepare("UPDATE alarms SET revision=?,fire_at=?,fire_at_epoch_ms=?,display_timezone=?,canceled=0,canceled_at=NULL,skipped=0,skip_reason=NULL,override_json=?,scheduled_local_datetime=?,updated_at=?,snoozed_until=NULL,snooze_count=0 WHERE alarm_id=? AND revision=?")
      .bind(revision,fireAt,fireAtMs,input.timezone,payload,`${input.target_local_date}T${input.target_time_local}`,at,input.alarm_id,row.revision));
  }else{
    writes.push(env.ALARM_DB.prepare("UPDATE alarms SET revision=?,fire_at=?,fire_at_epoch_ms=?,display_timezone=?,canceled=0,canceled_at=NULL,updated_at=?,snoozed_until=NULL,snooze_count=0 WHERE alarm_id=? AND revision=?")
      .bind(revision,fireAt,fireAtMs,input.timezone,at,input.alarm_id,row.revision));
  }
  writes.push(env.ALARM_DB.prepare("INSERT INTO alarm_commands(command_id,request_id,alarm_id,revision,command_type,created_at) VALUES(?,?,?,?,'schedule',?)")
    .bind(crypto.randomUUID(),input.request_id,input.alarm_id,revision,at));
  writes.push(env.ALARM_DB.prepare("INSERT INTO alarm_history(alarm_id,revision,state,observed_at,detail) VALUES(?,?,'received',?,'device reschedule accepted; exact re-arm pending')")
    .bind(input.alarm_id,revision,at));
  await env.ALARM_DB.batch(writes);
  const desired=await desiredAlarm(env,input.alarm_id);if(!desired)throw new Error("reschedule_commit_missing");
  return {duplicate:false,desired};
}

export async function desiredAlarm(env:Env,alarmId:string){
  const row=await env.ALARM_DB.prepare("SELECT * FROM alarms WHERE alarm_id=?").bind(alarmId).first<Record<string,unknown>>();
  if(!row)return null;
  return {alarm_id:row.alarm_id,revision:row.revision,fire_at:row.fire_at,fire_at_epoch_ms:row.fire_at_epoch_ms,
    display_timezone:row.display_timezone,label:row.label,mode:row.mode,alert_policy:row.alert_policy,created_at:row.created_at,updated_at:row.updated_at,
    canceled:Boolean(row.canceled),canceled_at:row.canceled_at,metadata:{series_id:row.series_id??"",occurrence_local_date:row.occurrence_local_date??"",calendar_event_id:row.calendar_event_id??"",calendar_instance_start_ms:String(row.calendar_instance_start_ms??""),calendar_lead_minutes:String(row.calendar_lead_minutes??""),calendar_link_mode:row.calendar_link_mode??"",entity_kind:row.entity_kind??"reminder",duration_minutes:String(row.duration_minutes??0),all_day:String(Boolean(row.all_day)),notes:String(row.notes??""),notes_is_null:String(row.notes===null),note_title:String(row.note_title??""),note_title_is_null:String(row.note_title===null),notes_preview:String(row.notes_preview??"body"),location:String(row.location??""),priority_level:String(row.priority_level??1),priority_model:"normal_high_v1"}};
}
