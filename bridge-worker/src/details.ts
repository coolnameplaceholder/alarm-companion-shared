import type {Env} from "./types.ts";
import type {MutationScope} from "./control.ts";
import type {SeriesSpec} from "./recurrence.ts";
import {desiredAlarm} from "./reschedule.ts";
import {materializeSeries} from "./series.ts";
import {rejectManagedDailyAlarm} from "./daily-ownership.ts";

export interface DetailsPatch {
  notes?: string | null;
  note_title?: string | null;
  notes_preview?: "body" | "title";
}
const UUID=/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const fields=["notes","note_title","notes_preview"] as const;

/** CAS details mutation; preserves the schedule, delivery and note bytes of omitted fields. */
export async function patchItemDetails(env:Env,requestId:string,alarmId:string,patch:DetailsPatch,expectedRevision:number,scope:MutationScope="this_occurrence",now=Date.now()) {
  if(!UUID.test(requestId)||!UUID.test(alarmId)||!Number.isSafeInteger(expectedRevision)||expectedRevision<1||!(["this_occurrence","this_and_following"] as string[]).includes(scope))throw new Error("invalid_details_mutation");
  await rejectManagedDailyAlarm(env,alarmId);
  if(!patch||typeof patch!=="object"||Array.isArray(patch)||Object.keys(patch).some(key=>!fields.includes(key as typeof fields[number]))||!Object.keys(patch).length)throw new Error("invalid_details_patch");
  if("notes" in patch&&patch.notes===undefined)throw new Error("invalid_notes");
  if("note_title" in patch&&patch.note_title===undefined)throw new Error("invalid_note_title");
  if(patch.notes!==undefined&&patch.notes!==null&&(typeof patch.notes!=="string"||patch.notes.length>2000))throw new Error("invalid_notes");
  if(patch.note_title!==undefined&&patch.note_title!==null&&(typeof patch.note_title!=="string"||patch.note_title.length>200))throw new Error("invalid_note_title");
  if("notes_preview" in patch&&patch.notes_preview!=="body"&&patch.notes_preview!=="title")throw new Error("invalid_notes_preview");
  const normalized:DetailsPatch={};
  for(const field of fields)if(Object.prototype.hasOwnProperty.call(patch,field))Object.assign(normalized,{[field]:patch[field]});
  const payload=JSON.stringify({alarm_id:alarmId,expected_revision:expectedRevision,scope,patch:normalized});
  const prior=await env.ALARM_DB.prepare("SELECT entity_id,payload_json FROM control_commands WHERE request_id=?").bind(requestId).first<{entity_id:string;payload_json:string}>();
  if(prior){if(prior.entity_id!==alarmId||prior.payload_json!==payload)throw new Error("request_id_reused");return {duplicate:true,desired:await desiredAlarm(env,alarmId)};}
  const row=await env.ALARM_DB.prepare("SELECT * FROM alarms WHERE alarm_id=?").bind(alarmId).first<Record<string,unknown>>();
  if(!row)throw new Error("alarm_not_found");
  if(row.canceled||row.snoozed_until||Number(row.fire_at_epoch_ms)<=now)throw new Error("details_require_future_inactive_item");
  if(Number(row.revision)!==expectedRevision)throw new Error("revision_conflict");
  const at=new Date(now).toISOString(),revision=expectedRevision+1;
  const notes="notes" in normalized?normalized.notes!:row.notes as string|null;
  const noteTitle="note_title" in normalized?normalized.note_title!:row.note_title as string|null;
  const preview=normalized.notes_preview??String(row.notes_preview??"body");
  const seriesId=row.series_id?String(row.series_id):null;
  const date=row.occurrence_local_date?String(row.occurrence_local_date):null;
  const following=scope==="this_and_following"&&seriesId&&date;
  let nextSpec:SeriesSpec|undefined,seriesRevision:number|undefined;
  if(following){
    const rule=await env.ALARM_DB.prepare("SELECT spec_json FROM series_rules WHERE series_id=? AND effective_from_date<=? ORDER BY effective_from_date DESC LIMIT 1").bind(seriesId,date).first<{spec_json:string}>();
    const series=await env.ALARM_DB.prepare("SELECT revision FROM alarm_series WHERE series_id=?").bind(seriesId).first<{revision:number}>();
    if(!rule||!series)throw new Error("series_rule_not_found");
    nextSpec={...JSON.parse(rule.spec_json) as SeriesSpec,...normalized};seriesRevision=series.revision;
  }
  const previousOverride=seriesId&&date?JSON.parse(String(row.override_json||"{}")) as Record<string,unknown>:null;
  // For a following edit the selected occurrence may already have its own override.
  // Merge only the supplied fields, leaving time/title/policy exceptions intact.
  const override=previousOverride?JSON.stringify({...previousOverride,...normalized}):null;
  const writes:D1PreparedStatement[]=[
    env.ALARM_DB.prepare("INSERT INTO control_commands(request_id,entity_id,operation,revision,payload_json,created_at) SELECT ?,alarm_id,'details_patch',?,?,? FROM alarms WHERE alarm_id=? AND revision=? AND canceled=0 AND snoozed_until IS NULL AND fire_at_epoch_ms>?").bind(requestId,revision,payload,at,alarmId,expectedRevision,now),
  ];
  if(following){
    writes.push(env.ALARM_DB.prepare("UPDATE alarm_series SET revision=?,updated_at=?,materialized_through=NULL WHERE series_id=? AND revision=? AND EXISTS(SELECT 1 FROM control_commands WHERE request_id=?)").bind(seriesRevision!+1,at,seriesId,seriesRevision!,requestId));
    writes.push(env.ALARM_DB.prepare("INSERT INTO series_rules(series_id,revision,effective_from_date,spec_json,created_at) SELECT ?,?,?,?,? WHERE EXISTS(SELECT 1 FROM control_commands WHERE request_id=?) ON CONFLICT(series_id,effective_from_date) DO UPDATE SET revision=excluded.revision,spec_json=excluded.spec_json,created_at=excluded.created_at").bind(seriesId,seriesRevision!+1,date,JSON.stringify(nextSpec),at,requestId));
  }
  if(seriesId&&date){
    writes.push(env.ALARM_DB.prepare("INSERT INTO occurrence_exceptions(series_id,local_date,kind,override_json,updated_at) SELECT ?,?,'override',?,? WHERE EXISTS(SELECT 1 FROM control_commands WHERE request_id=?) ON CONFLICT(series_id,local_date) DO UPDATE SET override_json=excluded.override_json,updated_at=excluded.updated_at").bind(seriesId,date,override,at,requestId));
  }
  writes.push(
    env.ALARM_DB.prepare("UPDATE alarms SET revision=?,notes=?,note_title=?,notes_preview=?,override_json=?,updated_at=? WHERE alarm_id=? AND revision=? AND EXISTS(SELECT 1 FROM control_commands WHERE request_id=?)").bind(revision,notes,noteTitle,preview,override,at,alarmId,expectedRevision,requestId),
    env.ALARM_DB.prepare("INSERT INTO alarm_history(alarm_id,revision,state,observed_at,detail) SELECT entity_id,revision,'received',?,'details updated; device reconciliation pending' FROM control_commands WHERE request_id=?").bind(at,requestId),
  );
  await env.ALARM_DB.batch(writes);
  const admitted=await env.ALARM_DB.prepare("SELECT request_id FROM control_commands WHERE request_id=?").bind(requestId).first();
  if(!admitted)throw new Error("revision_conflict");
  if(following)await materializeSeries(env,seriesId,now);
  return {duplicate:false,desired:await desiredAlarm(env,alarmId)};
}
