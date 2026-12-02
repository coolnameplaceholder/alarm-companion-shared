import type {Env} from "./types.ts";
import {legacyModeForPolicy,mutateAlarm,type AlertPolicy} from "./ledger.ts";
import {desiredAlarm} from "./reschedule.ts";
import {createSeries,ensureSeriesOccurrence,expandSeriesWindow,materializeSeries,overrideOccurrence,skipOccurrence,terminateSeriesFrom,updateSeries} from "./series.ts";
import type {SeriesSpec} from "./recurrence.ts";
import {normalizePriority,validPriorityInput} from "./priority.ts";
import {rejectManagedDailyAlarm} from "./daily-ownership.ts";

export type MutationScope="this_occurrence"|"this_and_following";
const policies=new Set<AlertPolicy>(["none","vibrate","gentle","urgent","legacy_silent"]);
const uuid=/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
function nowIso(now:number){return new Date(now).toISOString();}

/** Rename a future item without rebuilding its schedule or erasing an occurrence override. */
export async function renameItem(env:Env,requestId:string,alarmId:string,label:string,expectedRevision:number,now=Date.now()){
  label=label.trim();
  if(!uuid.test(requestId)||!uuid.test(alarmId)||!label||label.length>200||!Number.isSafeInteger(expectedRevision)||expectedRevision<1)throw new Error("invalid_title_mutation");
  await rejectManagedDailyAlarm(env,alarmId);
  const payload=JSON.stringify({alarm_id:alarmId,label,expected_revision:expectedRevision});
  const prior=await env.ALARM_DB.prepare("SELECT entity_id,payload_json FROM control_commands WHERE request_id=?").bind(requestId).first<{entity_id:string;payload_json:string}>();
  if(prior){if(prior.entity_id!==alarmId||prior.payload_json!==payload)throw new Error("request_id_reused");return {duplicate:true,desired:await desiredAlarm(env,alarmId)};}
  const row=await env.ALARM_DB.prepare("SELECT * FROM alarms WHERE alarm_id=?").bind(alarmId).first<Record<string,unknown>>();
  if(!row)throw new Error("alarm_not_found");
  if(row.canceled||row.snoozed_until||Number(row.fire_at_epoch_ms)<=now)throw new Error("title_requires_future_inactive_item");
  if(Number(row.revision)!==expectedRevision)throw new Error("revision_conflict");
  const revision=expectedRevision+1,at=nowIso(now);
  const override=row.series_id?JSON.stringify({...JSON.parse(String(row.override_json||"{}")),label}):null;
  // Batch is atomic. The command is admitted only at the expected live revision;
  // every subsequent write is gated by that admitted command, including exceptions.
  const writes=[env.ALARM_DB.prepare("INSERT INTO control_commands(request_id,entity_id,operation,revision,payload_json,created_at) SELECT ?,alarm_id,'rename',?,?,? FROM alarms WHERE alarm_id=? AND revision=? AND canceled=0 AND snoozed_until IS NULL AND fire_at_epoch_ms>?").bind(requestId,revision,payload,at,alarmId,expectedRevision,now)];
  if(row.series_id)writes.push(env.ALARM_DB.prepare("INSERT INTO occurrence_exceptions(series_id,local_date,kind,override_json,updated_at) SELECT ?,?,'override',?,? WHERE EXISTS(SELECT 1 FROM control_commands WHERE request_id=?) ON CONFLICT(series_id,local_date) DO UPDATE SET override_json=excluded.override_json,updated_at=excluded.updated_at")
    .bind(row.series_id,row.occurrence_local_date,override,at,requestId));
  writes.push(
    env.ALARM_DB.prepare("UPDATE alarms SET label=?,revision=?,updated_at=?,override_json=? WHERE alarm_id=? AND revision=? AND EXISTS(SELECT 1 FROM control_commands WHERE request_id=?)").bind(label,revision,at,override,alarmId,expectedRevision,requestId),
    env.ALARM_DB.prepare("INSERT INTO alarm_history(alarm_id,revision,state,observed_at,detail) SELECT entity_id,revision,'received',?,'title updated; device reconciliation pending' FROM control_commands WHERE request_id=?").bind(at,requestId));
  await env.ALARM_DB.batch(writes);
  const admitted=await env.ALARM_DB.prepare("SELECT request_id FROM control_commands WHERE request_id=?").bind(requestId).first();
  if(!admitted)throw new Error("revision_conflict");
  return {duplicate:false,desired:await desiredAlarm(env,alarmId)};
}

export async function setAlertPolicy(env:Env,requestId:string,alarmId:string,policy:AlertPolicy,scope:MutationScope="this_occurrence",now=Date.now()){
  if(!uuid.test(requestId)||!uuid.test(alarmId)||!policies.has(policy))throw new Error("invalid_policy_mutation");
  await rejectManagedDailyAlarm(env,alarmId);
  const row=await env.ALARM_DB.prepare("SELECT * FROM alarms WHERE alarm_id=?").bind(alarmId).first<Record<string,unknown>>();if(!row)throw new Error("alarm_not_found");
  if(scope==="this_and_following"&&row.series_id&&row.occurrence_local_date){
    const rule=await env.ALARM_DB.prepare("SELECT spec_json FROM series_rules WHERE series_id=? AND effective_from_date<=? ORDER BY effective_from_date DESC LIMIT 1").bind(row.series_id,row.occurrence_local_date).first<{spec_json:string}>();
    if(!rule)throw new Error("series_rule_not_found");const spec=JSON.parse(rule.spec_json) as SeriesSpec;
    const next={...spec,mode:legacyModeForPolicy(policy),alert_policy:policy};
    await updateSeries(env,requestId,String(row.series_id),next,String(row.occurrence_local_date),now);
    await materializeSeries(env,String(row.series_id),now);
    // Directly-opened occurrences may be decades outside the rolling materialization
    // horizon. Keep every explicit row at/after the boundary aligned with the new
    // rule without expanding or persisting the intervening years.
    const distant=(await env.ALARM_DB.prepare("SELECT alarm_id,revision FROM alarms WHERE series_id=? AND occurrence_local_date>=? AND fire_at_epoch_ms>? AND alert_policy<>? LIMIT 500").bind(row.series_id,row.occurrence_local_date,now,policy).all<{alarm_id:string;revision:number}>()).results;
    const at=nowIso(now),mode=legacyModeForPolicy(policy);
    const writes=distant.flatMap(selected=>[
      env.ALARM_DB.prepare("UPDATE alarms SET revision=?,mode=?,alert_policy=?,updated_at=?,snoozed_until=NULL,snooze_count=0 WHERE alarm_id=? AND revision=?").bind(selected.revision+1,mode,policy,at,selected.alarm_id,selected.revision),
      env.ALARM_DB.prepare("INSERT INTO alarm_history(alarm_id,revision,state,observed_at,detail) VALUES(?,?,'received',?,'future recurrence policy updated; device reconciliation pending')").bind(selected.alarm_id,selected.revision+1,at),
    ]);
    for(let i=0;i<writes.length;i+=40)await env.ALARM_DB.batch(writes.slice(i,i+40));
    const desired=await desiredAlarm(env,alarmId);if(!desired)throw new Error("policy_commit_missing");return {duplicate:false,desired};
  }
  if(row.series_id&&row.occurrence_local_date){
    const result=await overrideOccurrence(env,requestId,alarmId,{alert_policy:policy},now);
    const desired=await desiredAlarm(env,alarmId);if(!desired)throw new Error("policy_commit_missing");return {duplicate:Boolean(result.duplicate),desired};
  }
  const payload=JSON.stringify({alarm_id:alarmId,alert_policy:policy,scope});
  const prior=await env.ALARM_DB.prepare("SELECT entity_id,revision,payload_json FROM control_commands WHERE request_id=?").bind(requestId).first<{entity_id:string;revision:number;payload_json:string}>();
  if(prior){if(prior.entity_id!==alarmId||prior.payload_json!==payload)throw new Error("request_id_reused");const desired=await desiredAlarm(env,alarmId);if(!desired)throw new Error("alarm_not_found");return {duplicate:true,desired};}
  const revision=Number(row.revision)+1,at=nowIso(now),mode=legacyModeForPolicy(policy);
  await env.ALARM_DB.batch([
    env.ALARM_DB.prepare("UPDATE alarms SET revision=?,mode=?,alert_policy=?,updated_at=?,snoozed_until=NULL,snooze_count=0 WHERE alarm_id=? AND revision=?").bind(revision,mode,policy,at,alarmId,row.revision),
    env.ALARM_DB.prepare("INSERT INTO control_commands(request_id,entity_id,operation,revision,payload_json,created_at) VALUES(?,?,'set_policy',?,?,?)").bind(requestId,alarmId,revision,payload,at),
    env.ALARM_DB.prepare("INSERT INTO alarm_history(alarm_id,revision,state,observed_at,detail) VALUES(?,?,'received',?,?)").bind(alarmId,revision,at,policy==="none"?"alert disabled; device exact cancellation pending":"alert policy updated; device exact arm pending"),
  ]);
  const desired=await desiredAlarm(env,alarmId);if(!desired)throw new Error("policy_commit_missing");return {duplicate:false,desired};
}

/** Importance is canonical metadata only; it never selects an alarm output path. */
export async function setPriority(env:Env,requestId:string,alarmId:string,priorityLevel:number,scope:MutationScope="this_occurrence",now=Date.now()){
  if(!uuid.test(requestId)||!uuid.test(alarmId)||!validPriorityInput(priorityLevel))throw new Error("invalid_priority_mutation");
  await rejectManagedDailyAlarm(env,alarmId);
  priorityLevel=normalizePriority(priorityLevel);
  const row=await env.ALARM_DB.prepare("SELECT * FROM alarms WHERE alarm_id=?").bind(alarmId).first<Record<string,unknown>>();if(!row)throw new Error("alarm_not_found");
  if(scope==="this_and_following"&&row.series_id&&row.occurrence_local_date){
    const rule=await env.ALARM_DB.prepare("SELECT spec_json FROM series_rules WHERE series_id=? AND effective_from_date<=? ORDER BY effective_from_date DESC LIMIT 1").bind(row.series_id,row.occurrence_local_date).first<{spec_json:string}>();
    if(!rule)throw new Error("series_rule_not_found");const spec=JSON.parse(rule.spec_json) as SeriesSpec;
    await updateSeries(env,requestId,String(row.series_id),{...spec,priority_level:priorityLevel},String(row.occurrence_local_date),now);await materializeSeries(env,String(row.series_id),now);
    const distant=(await env.ALARM_DB.prepare("SELECT alarm_id,revision FROM alarms WHERE series_id=? AND occurrence_local_date>=? AND fire_at_epoch_ms>? AND priority_level<>? LIMIT 500").bind(row.series_id,row.occurrence_local_date,now,priorityLevel).all<{alarm_id:string;revision:number}>()).results;
    const at=nowIso(now);const writes=distant.flatMap(selected=>[
      env.ALARM_DB.prepare("UPDATE alarms SET revision=?,priority_level=?,updated_at=? WHERE alarm_id=? AND revision=?").bind(selected.revision+1,priorityLevel,at,selected.alarm_id,selected.revision),
      env.ALARM_DB.prepare("INSERT INTO alarm_history(alarm_id,revision,state,observed_at,detail) VALUES(?,?,'received',?,'future recurrence priority updated; device reconciliation pending')").bind(selected.alarm_id,selected.revision+1,at),
    ]);for(let i=0;i<writes.length;i+=40)await env.ALARM_DB.batch(writes.slice(i,i+40));
    const desired=await desiredAlarm(env,alarmId);if(!desired)throw new Error("priority_commit_missing");return {duplicate:false,desired};
  }
  if(row.series_id&&row.occurrence_local_date){const result=await overrideOccurrence(env,requestId,alarmId,{priority_level:priorityLevel},now);const desired=await desiredAlarm(env,alarmId);if(!desired)throw new Error("priority_commit_missing");return {duplicate:Boolean(result.duplicate),desired};}
  const payload=JSON.stringify({alarm_id:alarmId,priority_level:priorityLevel,scope});const prior=await env.ALARM_DB.prepare("SELECT entity_id,revision,payload_json FROM control_commands WHERE request_id=?").bind(requestId).first<{entity_id:string;revision:number;payload_json:string}>();
  if(prior){if(prior.entity_id!==alarmId||prior.payload_json!==payload)throw new Error("request_id_reused");const desired=await desiredAlarm(env,alarmId);if(!desired)throw new Error("alarm_not_found");return {duplicate:true,desired};}
  const revision=Number(row.revision)+1,at=nowIso(now);await env.ALARM_DB.batch([
    env.ALARM_DB.prepare("UPDATE alarms SET revision=?,priority_level=?,updated_at=? WHERE alarm_id=? AND revision=?").bind(revision,priorityLevel,at,alarmId,row.revision),
    env.ALARM_DB.prepare("INSERT INTO control_commands(request_id,entity_id,operation,revision,payload_json,created_at) VALUES(?,?,'set_priority',?,?,?)").bind(requestId,alarmId,revision,payload,at),
    env.ALARM_DB.prepare("INSERT INTO alarm_history(alarm_id,revision,state,observed_at,detail) VALUES(?,?,'received',?,'priority updated; device reconciliation pending')").bind(alarmId,revision,at),
  ]);const desired=await desiredAlarm(env,alarmId);if(!desired)throw new Error("priority_commit_missing");return {duplicate:false,desired};
}

export async function cancelFromControl(env:Env,requestId:string,alarmId:string,scope:MutationScope="this_occurrence",now=Date.now()){
  if(!uuid.test(requestId)||!uuid.test(alarmId))throw new Error("invalid_cancel_mutation");
  await rejectManagedDailyAlarm(env,alarmId);
  const row=await env.ALARM_DB.prepare("SELECT * FROM alarms WHERE alarm_id=?").bind(alarmId).first<Record<string,unknown>>();if(!row)throw new Error("alarm_not_found");
  if(row.series_id&&row.occurrence_local_date){
    if(scope==="this_and_following"){
      const series=await terminateSeriesFrom(env,requestId,String(row.series_id),String(row.occurrence_local_date),now);
      const desired=await desiredAlarm(env,alarmId);if(!desired)throw new Error("cancel_commit_missing");
      return {alarm_id:alarmId,revision:Number(desired.revision),duplicate:series.duplicate,series_id:row.series_id,series_revision:series.revision};
    }
    return skipOccurrence(env,requestId,alarmId,now);
  }
  const payload=JSON.stringify({alarm_id:alarmId,scope});const prior=await env.ALARM_DB.prepare("SELECT entity_id,revision,payload_json FROM control_commands WHERE request_id=?").bind(requestId).first<{entity_id:string;revision:number;payload_json:string}>();
  if(prior){if(prior.entity_id!==alarmId||prior.payload_json!==payload)throw new Error("request_id_reused");return {alarm_id:alarmId,revision:prior.revision,duplicate:true};}
  const revision=Number(row.revision)+1,at=nowIso(now);
  await env.ALARM_DB.batch([
    env.ALARM_DB.prepare("UPDATE alarms SET revision=?,canceled=1,canceled_at=?,updated_at=?,snoozed_until=NULL WHERE alarm_id=? AND revision=?").bind(revision,at,at,alarmId,row.revision),
    env.ALARM_DB.prepare("INSERT INTO control_commands(request_id,entity_id,operation,revision,payload_json,created_at) VALUES(?,?,'cancel',?,?,?)").bind(requestId,alarmId,revision,payload,at),
    env.ALARM_DB.prepare("INSERT INTO alarm_history(alarm_id,revision,state,observed_at,detail) VALUES(?,?,'received',?,'Control Center cancel accepted; device confirmation pending')").bind(alarmId,revision,at),
  ]);return {alarm_id:alarmId,revision,duplicate:false};
}

export async function linkCalendarAlert(env:Env,input:{request_id:string;alarm_id?:string;calendar_event_id:string;calendar_instance_start_ms:number;calendar_lead_minutes:number;calendar_link_mode:"follow_event"|"fixed";scope?:MutationScope},now=Date.now()){
  if(!uuid.test(input.request_id)||!input.calendar_event_id||!Number.isSafeInteger(input.calendar_instance_start_ms)||!Number.isSafeInteger(input.calendar_lead_minutes))throw new Error("invalid_calendar_link");
  const alarmId=input.alarm_id;if(!alarmId||!uuid.test(alarmId))throw new Error("alarm_id_required");
  await rejectManagedDailyAlarm(env,alarmId);
  const row=await env.ALARM_DB.prepare("SELECT revision,series_id,occurrence_local_date FROM alarms WHERE alarm_id=?").bind(alarmId).first<{revision:number;series_id:string|null;occurrence_local_date:string|null}>();if(!row)throw new Error("alarm_not_found");
  const payload=JSON.stringify({alarm_id:alarmId,calendar_event_id:input.calendar_event_id,calendar_instance_start_ms:input.calendar_instance_start_ms,calendar_lead_minutes:input.calendar_lead_minutes,calendar_link_mode:input.calendar_link_mode,scope:input.scope??"this_occurrence"});
  const prior=await env.ALARM_DB.prepare("SELECT payload_json FROM control_commands WHERE request_id=?").bind(input.request_id).first<{payload_json:string}>();
  if(prior){if(prior.payload_json!==payload)throw new Error("request_id_reused");return {alarm_id:alarmId,revision:row.revision,duplicate:true,desired:await desiredAlarm(env,alarmId)};}
  const at=nowIso(now);
  if(input.scope==="this_and_following"&&row.series_id&&row.occurrence_local_date){
    const series=await env.ALARM_DB.prepare("SELECT revision FROM alarm_series WHERE series_id=?").bind(row.series_id).first<{revision:number}>();if(!series)throw new Error("series_not_found");
    await env.ALARM_DB.batch([
      env.ALARM_DB.prepare("UPDATE alarm_series SET revision=?,calendar_event_id=?,calendar_lead_minutes=?,calendar_link_mode=?,updated_at=?,materialized_through=NULL WHERE series_id=? AND revision=?").bind(series.revision+1,input.calendar_event_id,input.calendar_lead_minutes,input.calendar_link_mode,at,row.series_id,series.revision),
      env.ALARM_DB.prepare("INSERT INTO control_commands(request_id,entity_id,operation,revision,payload_json,created_at) VALUES(?,?,'calendar_link_following',?,?,?)").bind(input.request_id,alarmId,series.revision+1,payload,at),
    ]);
    await materializeSeries(env,row.series_id,now);
    await env.ALARM_DB.prepare("UPDATE alarms SET calendar_event_id=?,calendar_instance_start_ms=fire_at_epoch_ms+?*60000,calendar_lead_minutes=?,calendar_link_mode=?,updated_at=? WHERE series_id=? AND occurrence_local_date>=?")
      .bind(input.calendar_event_id,input.calendar_lead_minutes,input.calendar_lead_minutes,input.calendar_link_mode,at,row.series_id,row.occurrence_local_date).run();
  }else{
    await env.ALARM_DB.batch([
      env.ALARM_DB.prepare("UPDATE alarms SET calendar_event_id=?,calendar_instance_start_ms=?,calendar_lead_minutes=?,calendar_link_mode=?,updated_at=? WHERE alarm_id=?").bind(input.calendar_event_id,input.calendar_instance_start_ms,input.calendar_lead_minutes,input.calendar_link_mode,at,alarmId),
      env.ALARM_DB.prepare("INSERT INTO control_commands(request_id,entity_id,operation,revision,payload_json,created_at) VALUES(?,?,'calendar_link',?,?,?)").bind(input.request_id,alarmId,row.revision,payload,at),
    ]);
  }
  const desired=await desiredAlarm(env,alarmId);return {alarm_id:alarmId,revision:Number(desired?.revision??row.revision),duplicate:false,desired};
}

export async function createCalendarAlert(env:Env,input:{request_id:string;calendar_event_id:string;calendar_instance_start_ms:number;calendar_lead_minutes:number;fire_at:string;display_timezone:string;label:string;alert_policy:AlertPolicy},now=Date.now()){
  if(!uuid.test(input.request_id)||!input.calendar_event_id||!Number.isSafeInteger(input.calendar_instance_start_ms)||!Number.isSafeInteger(input.calendar_lead_minutes)||!policies.has(input.alert_policy))throw new Error("invalid_calendar_alert");
  const mode=legacyModeForPolicy(input.alert_policy);
  const created=await mutateAlarm(env,input.request_id,null,{fire_at:input.fire_at,display_timezone:input.display_timezone,label:input.label,mode,alert_policy:input.alert_policy});
  await env.ALARM_DB.prepare("UPDATE alarms SET calendar_event_id=?,calendar_instance_start_ms=?,calendar_lead_minutes=?,calendar_link_mode='follow_event',updated_at=? WHERE alarm_id=?")
    .bind(input.calendar_event_id,input.calendar_instance_start_ms,input.calendar_lead_minutes,nowIso(now),created.alarm_id).run();
  return {duplicate:created.duplicate,desired:await desiredAlarm(env,created.alarm_id)};
}

export async function createCalendarSeriesAlert(env:Env,input:{request_id:string;calendar_event_id:string;calendar_instance_start_ms:number;calendar_lead_minutes:number;spec:SeriesSpec},now=Date.now()){
  if(!uuid.test(input.request_id)||!input.calendar_event_id||!Number.isSafeInteger(input.calendar_instance_start_ms)||!Number.isSafeInteger(input.calendar_lead_minutes))throw new Error("invalid_calendar_series_alert");
  const created=await createSeries(env,input.request_id,input.spec,now);const at=nowIso(now);
  await env.ALARM_DB.prepare("UPDATE alarm_series SET calendar_event_id=?,calendar_lead_minutes=?,calendar_link_mode='follow_event',updated_at=?,materialized_through=NULL WHERE series_id=?")
    .bind(input.calendar_event_id,input.calendar_lead_minutes,at,created.series_id).run();
  await materializeSeries(env,created.series_id,now);
  const occurrence=await env.ALARM_DB.prepare("SELECT alarm_id FROM alarms WHERE series_id=? AND calendar_instance_start_ms=? ORDER BY occurrence_local_date LIMIT 1")
    .bind(created.series_id,input.calendar_instance_start_ms).first<{alarm_id:string}>();
  if(occurrence)return {duplicate:created.duplicate,series_id:created.series_id,desired:await desiredAlarm(env,occurrence.alarm_id)};
  const around=await expandSeriesWindow(env,input.calendar_instance_start_ms-7*86_400_000,input.calendar_instance_start_ms+7*86_400_000);
  const virtual=around.find(row=>row.series_id===created.series_id);
  if(!virtual)throw new Error("calendar_series_occurrence_missing");
  return {duplicate:created.duplicate,series_id:created.series_id,desired:virtual};
}

export async function splitSeriesForReschedule(env:Env,input:{request_id:string;alarm_id:string;target_local_date:string;target_time_local:string;timezone:string},now=Date.now()){
  await rejectManagedDailyAlarm(env,input.alarm_id);
  if(!uuid.test(input.request_id)||!uuid.test(input.alarm_id))throw new Error("invalid_identity");
  const prior=await env.ALARM_DB.prepare("SELECT payload_json FROM control_commands WHERE request_id=?").bind(input.request_id).first<{payload_json:string}>();
  if(prior){const saved=JSON.parse(prior.payload_json) as {new_series_id:string;target_local_date:string};const row=await env.ALARM_DB.prepare("SELECT alarm_id FROM alarms WHERE series_id=? AND occurrence_local_date=?").bind(saved.new_series_id,saved.target_local_date).first<{alarm_id:string}>();if(!row)throw new Error("split_occurrence_missing");return {duplicate:true,desired:await desiredAlarm(env,row.alarm_id)};}
  const occurrence=await env.ALARM_DB.prepare("SELECT series_id,occurrence_local_date FROM alarms WHERE alarm_id=?").bind(input.alarm_id).first<{series_id:string;occurrence_local_date:string}>();
  if(!occurrence?.series_id||!occurrence.occurrence_local_date)throw new Error("recurring_occurrence_not_found");
  const rule=await env.ALARM_DB.prepare("SELECT spec_json FROM series_rules WHERE series_id=? AND effective_from_date<=? ORDER BY effective_from_date DESC LIMIT 1").bind(occurrence.series_id,occurrence.occurrence_local_date).first<{spec_json:string}>();if(!rule)throw new Error("series_rule_not_found");
  const old=JSON.parse(rule.spec_json) as SeriesSpec;const shifted=shiftRecurrence(old,input.target_local_date,occurrence.occurrence_local_date);
  const spec:SeriesSpec={...old,start_date:input.target_local_date,time_local:input.target_time_local,timezone:input.timezone,end_date:old.end_date&&old.end_date<input.target_local_date?null:old.end_date,recurrence:shifted};
  const newSeries=crypto.randomUUID(),at=nowIso(now),payload=JSON.stringify({new_series_id:newSeries,target_local_date:input.target_local_date,source_series_id:occurrence.series_id,source_date:occurrence.occurrence_local_date});
  const current=await env.ALARM_DB.prepare("SELECT revision,calendar_event_id,calendar_lead_minutes,calendar_link_mode FROM alarm_series WHERE series_id=?").bind(occurrence.series_id).first<{revision:number;calendar_event_id:string|null;calendar_lead_minutes:number|null;calendar_link_mode:string|null}>();if(!current)throw new Error("series_not_found");
  await env.ALARM_DB.batch([
    env.ALARM_DB.prepare("UPDATE alarm_series SET revision=?,terminate_from_date=?,updated_at=?,materialized_through=NULL WHERE series_id=? AND revision=?").bind(current.revision+1,occurrence.occurrence_local_date,at,occurrence.series_id,current.revision),
    env.ALARM_DB.prepare("INSERT INTO alarm_series(series_id,revision,enabled,created_at,updated_at,split_from_series_id,split_from_date,calendar_event_id,calendar_lead_minutes,calendar_link_mode) VALUES(?,1,1,?,?,?,?,?,?,?)").bind(newSeries,at,at,occurrence.series_id,occurrence.occurrence_local_date,current.calendar_event_id,current.calendar_lead_minutes,current.calendar_link_mode),
    env.ALARM_DB.prepare("INSERT INTO series_rules(series_id,revision,effective_from_date,spec_json,created_at) VALUES(?,1,?,?,?)").bind(newSeries,input.target_local_date,JSON.stringify(spec),at),
    env.ALARM_DB.prepare("INSERT INTO control_commands(request_id,entity_id,operation,revision,payload_json,created_at) VALUES(?,?,'reschedule_following',1,?,?)").bind(input.request_id,input.alarm_id,payload,at),
  ]);
  await materializeSeries(env,occurrence.series_id,now);await materializeSeries(env,newSeries,now);
  const oldRows=(await env.ALARM_DB.prepare("SELECT alarm_id,revision FROM alarms WHERE series_id=? AND occurrence_local_date>=? AND canceled=0 LIMIT 500").bind(occurrence.series_id,occurrence.occurrence_local_date).all<{alarm_id:string;revision:number}>()).results;
  const oldWrites=oldRows.flatMap(oldRow=>[
    env.ALARM_DB.prepare("UPDATE alarms SET revision=?,canceled=1,canceled_at=?,updated_at=?,snoozed_until=NULL WHERE alarm_id=? AND revision=?").bind(oldRow.revision+1,at,at,oldRow.alarm_id,oldRow.revision),
    env.ALARM_DB.prepare("INSERT INTO alarm_history(alarm_id,revision,state,observed_at,detail) VALUES(?,?,'received',?,'series split; old occurrence canceled')").bind(oldRow.alarm_id,oldRow.revision+1,at),
  ]);
  for(let i=0;i<oldWrites.length;i+=40)await env.ALARM_DB.batch(oldWrites.slice(i,i+40));
  const row=await ensureSeriesOccurrence(env,newSeries,input.target_local_date,now);
  return {duplicate:false,desired:await desiredAlarm(env,row.alarm_id)};
}

function shiftRecurrence(spec:SeriesSpec,targetDate:string,sourceDate:string):SeriesSpec["recurrence"]{
  const targetDay=(new Date(`${targetDate}T00:00:00Z`).getUTCDay()+6)%7+1;const sourceDay=(new Date(`${sourceDate}T00:00:00Z`).getUTCDay()+6)%7+1;const delta=targetDay-sourceDay;
  const shift=(d:number)=>((d-1+delta+14)%7)+1;const r=spec.recurrence;
  if(r.kind==="weekly")return {...r,weekdays:r.weekdays.map(shift).sort()};
  if(r.kind==="every_n_weeks")return {...r,weekdays:r.weekdays.map(shift).sort()};
  if(r.kind==="monthly"||r.kind==="every_n_months")return {...r,day_of_month:Number(targetDate.slice(8,10))};
  if(r.kind==="yearly")return {...r,month:Number(targetDate.slice(5,7)),day_of_month:Number(targetDate.slice(8,10))};
  return r;
}
