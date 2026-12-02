import type { Env } from './types.ts';
import { addDays, occurrenceId, resolveLocalTime } from './recurrence.ts';
import { canonicalJson, conditionalActivationId } from './conditional.ts';
import { conditionalLiveAllowed } from './conditional-release.ts';
import { sendWakeHints } from './fcm.ts';

type ObjectValue=Record<string,unknown>;
export const DAILY_HORIZON_DAYS=30;
export const MAX_DEVICE_DAILY_ROUTINES=4;

export interface DailyCycle {
  routine_id:string;
  cycle_date:string;
  window_start_epoch_ms:number;
  cutoff_epoch_ms:number;
  alarm_id:string;
  alarm_revision:number;
}

export interface RoutineRow {
  routine_id:string;revision:number;definition_json:string;definition_hash:string;device_id:string;
  canceled:number;effective_from_date:string;materialized_through:string|null;created_at:string;updated_at:string;
}

interface RoutineDefinition extends ObjectValue {
  timezone:string;
  stages:[{stage_id:string;condition:ObjectValue;windows:{start:string;end:string;start_date:string}}];
}

interface ExistingCycle {
  cycle_date:string;plan_id:string;alarm_id:string;routine_revision:number;grant_id:string;revision:number;
  alarm_revision:number;window_start_epoch_ms:number;consumed:number;canceled:number;
}

const utc=(at:number)=>new Date(at).toISOString();

function wallParts(at:number,timezone:string){
  const format=new Intl.DateTimeFormat('en-GB',{timeZone:timezone,year:'numeric',month:'2-digit',day:'2-digit',
    hour:'2-digit',minute:'2-digit',hourCycle:'h23'});
  const parts=Object.fromEntries(format.formatToParts(at).map(part=>[part.type,part.value]));
  return {date:`${parts.year}-${parts.month}-${parts.day}`,time:`${parts.hour}:${parts.minute}`};
}

export function dailyLocalDate(at:number,timezone:string){return wallParts(at,timezone).date;}

function boundary(date:string,clock:string,timezone:string){
  const epoch=resolveLocalTime(date,clock,timezone);
  const local=wallParts(epoch,timezone);
  const offset=(Date.parse(`${local.date}T${local.time}:00Z`)-epoch)/60_000;
  const pad=(part:number)=>String(part).padStart(2,'0');
  return {epoch,time:local.time,offset:`${offset<0?'-':'+'}${pad(Math.floor(Math.abs(offset)/60))}:${pad(Math.abs(offset)%60)}`};
}

/** Uses the existing tested wall-clock resolution, then pins its results on the child. */
export function dailyWindow(date:string,start:string,end:string,timezone:string){
  let a:ReturnType<typeof boundary>,b:ReturnType<typeof boundary>;
  try{
    a=boundary(date,start,timezone);
    b=boundary(end<=start?addDays(date,1):date,end,timezone);
  }catch(error){
    if(error instanceof Error&&error.message==='unresolvable_local_time')return null;
    throw error;
  }
  if(a.time!==start||b.time!==end)return null;
  if(b.epoch<=a.epoch||b.epoch-a.epoch>25*3_600_000)throw new Error('invalid_daily_window_duration');
  return {start:a.epoch,cutoff:b.epoch,windows:{kind:'once',date,start:a.time,end:b.time,start_offset:a.offset,end_offset:b.offset}};
}

export async function dailyRoutine(env:Env,id:string){
  return env.ALARM_DB.prepare('SELECT * FROM conditional_routines WHERE routine_id=?').bind(id).first<RoutineRow>();
}

export function routineSnapshot(row:RoutineRow){
  return {kind:'daily_routine',plan_id:row.routine_id,desired_revision:row.revision,
    definition_json:row.definition_json,definition_hash:row.definition_hash,device_id:row.device_id,
    canceled:Boolean(row.canceled),effective_from_date:row.effective_from_date,materialized_through:row.materialized_through};
}

const rows=`WITH n AS (
 SELECT json_extract(value,'$.plan_id') AS plan_id,json_extract(value,'$.alarm_id') AS alarm_id,
 json_extract(value,'$.grant_id') AS grant_id,json_extract(value,'$.date') AS cycle_date,
 json_extract(value,'$.revision') AS revision,json_extract(value,'$.alarm_revision') AS alarm_revision,
 json_extract(value,'$.definition') AS definition_json,json_extract(value,'$.hash') AS definition_hash,
 json_extract(value,'$.start') AS starts_at,json_extract(value,'$.cutoff') AS cutoff,
 json_extract(value,'$.fire_at') AS fire_at
 FROM json_each(?))`;

async function writeDailyCycles(env:Env,row:RoutineRow,cycles:unknown[],at:string){
  const payload=JSON.stringify(cycles);
  const definition=JSON.parse(row.definition_json) as RoutineDefinition;
  const id=row.routine_id,revision=row.revision,device=row.device_id;
  await env.ALARM_DB.batch([
    env.ALARM_DB.prepare(`${rows} INSERT OR REPLACE INTO conditional_transaction_guard(id,valid)
      SELECT 1,CASE WHEN EXISTS(SELECT 1 FROM conditional_routines r JOIN devices d ON d.key_id=r.device_id
        WHERE r.routine_id=? AND r.revision=? AND r.canceled=0 AND d.revoked_at IS NULL)
        AND NOT EXISTS(SELECT 1 FROM n LEFT JOIN conditional_plans p USING(plan_id) LEFT JOIN alarms a ON a.alarm_id=n.alarm_id
          WHERE (n.revision=1 AND (p.plan_id IS NOT NULL OR a.alarm_id IS NOT NULL))
          OR (n.revision>1 AND (p.revision IS NOT n.revision-1 OR a.revision IS NOT n.alarm_revision-1
            OR p.consumed=1 OR p.canceled=1 OR a.canceled=1)))
        THEN 1 ELSE 0 END`).bind(payload,id,revision),
    env.ALARM_DB.prepare(`${rows} INSERT INTO conditional_plans(plan_id,revision,definition_json,definition_hash,device_id,grant_id,created_at,updated_at)
      SELECT plan_id,revision,definition_json,definition_hash,?,grant_id,?,? FROM n WHERE 1
      ON CONFLICT(plan_id) DO UPDATE SET revision=excluded.revision,definition_json=excluded.definition_json,
        definition_hash=excluded.definition_hash,updated_at=excluded.updated_at`).bind(payload,device,at,at),
    env.ALARM_DB.prepare(`${rows} INSERT INTO conditional_versions(plan_id,revision,definition_json,definition_hash)
      SELECT plan_id,revision,definition_json,definition_hash FROM n`).bind(payload),
    env.ALARM_DB.prepare(`${rows} INSERT INTO conditional_grants(grant_id,plan_id,device_id)
      SELECT grant_id,plan_id,? FROM n WHERE revision=1`).bind(payload,device),
    env.ALARM_DB.prepare(`${rows} INSERT INTO alarms(alarm_id,revision,fire_at,fire_at_epoch_ms,display_timezone,label,mode,alert_policy,
        notes,note_title,notes_preview,created_at,updated_at)
      SELECT alarm_id,alarm_revision,fire_at,cutoff,?,?,'vibrate','vibrate',?,?,?,?,? FROM n WHERE 1
      ON CONFLICT(alarm_id) DO UPDATE SET revision=excluded.revision,fire_at=excluded.fire_at,fire_at_epoch_ms=excluded.fire_at_epoch_ms,
        label=excluded.label,notes=excluded.notes,note_title=excluded.note_title,notes_preview=excluded.notes_preview,
        updated_at=excluded.updated_at,snoozed_until=NULL,snooze_count=0`).bind(payload,definition.timezone,definition.label,
          definition.notes??null,definition.note_title??null,definition.notes_preview??'body',at,at),
    env.ALARM_DB.prepare(`${rows} INSERT INTO conditional_daily_occurrences(routine_id,cycle_date,plan_id,alarm_id,routine_revision,window_start_epoch_ms,cutoff_epoch_ms)
      SELECT ?,cycle_date,plan_id,alarm_id,?,starts_at,cutoff FROM n WHERE 1
      ON CONFLICT(routine_id,cycle_date) DO UPDATE SET routine_revision=excluded.routine_revision,
        window_start_epoch_ms=excluded.window_start_epoch_ms,cutoff_epoch_ms=excluded.cutoff_epoch_ms`).bind(payload,id,revision),
    env.ALARM_DB.prepare(`${rows} INSERT INTO alarm_commands(command_id,request_id,alarm_id,revision,command_type,created_at)
      SELECT lower(hex(randomblob(16))), 'daily:'||alarm_id||':'||alarm_revision,alarm_id,alarm_revision,'schedule',? FROM n`).bind(payload,at),
    env.ALARM_DB.prepare(`${rows} INSERT INTO alarm_history(alarm_id,revision,state,observed_at,detail)
      SELECT alarm_id,alarm_revision,'received',?,'daily cutoff scheduled; phone arming pending' FROM n`).bind(payload,at),
  ]);
}

async function definitionHash(value:string){
  const digest=await crypto.subtle.digest('SHA-256',new TextEncoder().encode(value));
  return Array.from(new Uint8Array(digest),x=>x.toString(16).padStart(2,'0')).join('');
}

export async function materializeDailyRoutine(env:Env,id:string,now=Date.now(),retries=1):Promise<number>{
  const row=await dailyRoutine(env,id);
  if(!row||row.canceled)return 0;
  const {repeat:_,...definition}=JSON.parse(row.definition_json) as RoutineDefinition;
  if(!conditionalLiveAllowed(env,definition))return 0;
  if(!await env.ALARM_DB.prepare('SELECT 1 FROM devices WHERE key_id=? AND revoked_at IS NULL').bind(row.device_id).first())return 0;
  const [stage]=definition.stages;
  const today=dailyLocalDate(now,definition.timezone),through=addDays(today,DAILY_HORIZON_DAYS-1);
  const start=[today,row.effective_from_date,stage.windows.start_date].sort().at(-1)!;
  const current=(await env.ALARM_DB.prepare(`SELECT o.*,p.grant_id,p.revision,p.consumed,p.canceled,a.revision AS alarm_revision
    FROM conditional_daily_occurrences o JOIN conditional_plans p USING(plan_id) JOIN alarms a USING(alarm_id)
    WHERE o.routine_id=? AND o.cycle_date BETWEEN ? AND ?`).bind(id,start,through).all<ExistingCycle>()).results;
  const existing=new Map(current.map(cycle=>[cycle.cycle_date,cycle]));
  const pending=[];
  for(let date=start;date<=through;date=addDays(date,1)){
    const old=existing.get(date);
    if(old&&(old.routine_revision>=row.revision||old.window_start_epoch_ms<=now||old.consumed||old.canceled))continue;
    const window=dailyWindow(date,stage.windows.start,stage.windows.end,definition.timezone);
    if(!window||window.cutoff<=now)continue;
    const planId=old?.plan_id??await occurrenceId(`conditional-daily:${id}`,date);
    const alarmId=old?.alarm_id??await conditionalActivationId(planId);
    const alarmRevision=(old?.alarm_revision??0)+1;
    const cycle:DailyCycle={routine_id:id,cycle_date:date,window_start_epoch_ms:window.start,cutoff_epoch_ms:window.cutoff,
      alarm_id:alarmId,alarm_revision:alarmRevision};
    const json=canonicalJson({...definition,stages:[{...stage,windows:window.windows}],daily_cycle:cycle});
    pending.push({plan_id:planId,alarm_id:alarmId,grant_id:old?.grant_id??crypto.randomUUID(),date,
      revision:(old?.revision??0)+1,alarm_revision:alarmRevision,definition:json,hash:await definitionHash(json),
      start:window.start,cutoff:window.cutoff,fire_at:utc(window.cutoff)});
  }
  const at=utc(now);
  try{
    for(let offset=0;offset<pending.length;offset+=8)await writeDailyCycles(env,row,pending.slice(offset,offset+8),at);
  }catch(error){
    if(retries>0)return materializeDailyRoutine(env,id,now,retries-1);
    throw error;
  }
  await env.ALARM_DB.prepare(`UPDATE conditional_routines SET materialized_through=?
    WHERE routine_id=? AND revision=? AND canceled=0 AND COALESCE(materialized_through,'')<?`).bind(through,id,row.revision,through).run();
  return pending.length;
}

export async function materializeDailyRoutines(env:Env,now=Date.now()){
  const rows=(await env.ALARM_DB.prepare('SELECT routine_id FROM conditional_routines WHERE canceled=0 ORDER BY materialized_through,routine_id LIMIT 80')
    .all<{routine_id:string}>()).results;
  let changed=0;
  let failure:unknown;
  for(const row of rows){
    try{changed+=await materializeDailyRoutine(env,row.routine_id,now);}
    catch(error){failure=error;}
  }
  if(changed)await sendWakeHints(env).catch(()=>undefined);
  if(failure)throw failure;
}

const cancellable=`SELECT o.plan_id,o.alarm_id,p.revision AS plan_revision,a.revision AS alarm_revision
  FROM conditional_daily_occurrences o JOIN conditional_plans p USING(plan_id) JOIN alarms a USING(alarm_id)
  WHERE o.routine_id=? AND o.cutoff_epoch_ms>? AND p.canceled=0 AND p.consumed=0 AND a.canceled=0`;

export function cancelDailyCycles(env:Env,id:string,now:number){
  const at=utc(now);
  return [
    env.ALARM_DB.prepare(`WITH n AS (${cancellable}) INSERT INTO conditional_versions(plan_id,revision,definition_json,definition_hash,canceled)
      SELECT p.plan_id,p.revision+1,p.definition_json,p.definition_hash,1 FROM n JOIN conditional_plans p USING(plan_id)`).bind(id,now),
    env.ALARM_DB.prepare(`WITH n AS (${cancellable}) INSERT INTO alarm_commands(command_id,request_id,alarm_id,revision,command_type,created_at)
      SELECT lower(hex(randomblob(16))),'daily:'||alarm_id||':'||(alarm_revision+1),alarm_id,alarm_revision+1,'cancel',? FROM n`).bind(id,now,at),
    env.ALARM_DB.prepare(`WITH n AS (${cancellable}) INSERT INTO alarm_history(alarm_id,revision,state,observed_at,detail)
      SELECT alarm_id,alarm_revision+1,'received',?,'daily routine canceled; phone cancellation pending' FROM n`).bind(id,now,at),
    env.ALARM_DB.prepare(`WITH n AS MATERIALIZED (${cancellable}) UPDATE conditional_plans
      SET revision=revision+1,canceled=1,updated_at=? WHERE plan_id IN (SELECT plan_id FROM n)`).bind(id,now,at),
    env.ALARM_DB.prepare(`UPDATE alarms SET revision=revision+1,canceled=1,canceled_at=?,updated_at=?,snoozed_until=NULL
      WHERE alarm_id IN (SELECT o.alarm_id FROM conditional_daily_occurrences o JOIN conditional_plans p USING(plan_id)
        WHERE o.routine_id=? AND o.cutoff_epoch_ms>? AND p.canceled=1 AND p.consumed=0) AND canceled=0`).bind(at,at,id,now),
  ];
}

/** A native fire on a formerly authorized revision still spends the local date. */
export function recordDailyAlarmFire(env:Env,alarmId:string,revision:number,firedAt:number,receivedAt:string){
  const matching=`SELECT o.plan_id FROM conditional_daily_occurrences o JOIN conditional_versions v USING(plan_id)
    WHERE o.alarm_id=? AND v.canceled=0 AND json_extract(v.definition_json,'$.daily_cycle.alarm_revision')=?
    AND json_extract(v.definition_json,'$.daily_cycle.window_start_epoch_ms')<=?`;
  const newer=`FROM alarms a WHERE a.alarm_id=? AND a.revision>? AND a.canceled=0
    AND EXISTS(${matching})`;
  const args=[alarmId,revision,firedAt] as const;
  return [
    env.ALARM_DB.prepare(`UPDATE conditional_plans SET consumed=1,activation_id=?
      WHERE plan_id IN (${matching}) AND consumed=0`).bind(alarmId,...args),
    env.ALARM_DB.prepare(`INSERT INTO alarm_commands(command_id,request_id,alarm_id,revision,command_type,created_at)
      SELECT lower(hex(randomblob(16))),'daily:'||a.alarm_id||':'||(a.revision+1),a.alarm_id,a.revision+1,'cancel',?
      ${newer}`).bind(receivedAt,alarmId,revision,...args),
    env.ALARM_DB.prepare(`INSERT INTO alarm_history(alarm_id,revision,state,observed_at,detail)
      SELECT a.alarm_id,a.revision+1,'received',?,'daily cycle already fired on an earlier revision'
      ${newer}`).bind(receivedAt,alarmId,revision,...args),
    env.ALARM_DB.prepare(`UPDATE alarms SET revision=revision+1,canceled=1,canceled_at=?,updated_at=?,snoozed_until=NULL
      WHERE alarm_id IN (SELECT a.alarm_id ${newer})`).bind(receivedAt,receivedAt,alarmId,revision,...args),
  ];
}
