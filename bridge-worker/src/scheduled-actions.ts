import type { Env } from "./types.ts";

export const ACTION_EXPIRY_MS = 15 * 60_000;
export const MAX_ACTION_FUTURE_MS = 7 * 86_400_000;

export type ScheduledActionState = "pending"|"executed"|"cancelled"|"failed"|"expired";

export function validateMediaPauseTime(executeAt:string, now=Date.now()):string|null {
  const epoch=Date.parse(executeAt);
  if(!/^\d{4}-\d{2}-\d{2}T/.test(executeAt)||!Number.isFinite(epoch))return "invalid_execute_at";
  if(epoch<=now)return "execute_at_not_future";
  if(epoch-now>MAX_ACTION_FUTURE_MS)return "execute_at_too_far";
  return null;
}

export async function scheduleMediaPause(env:Env,requestId:string,executeAt:string){
  const prior=await env.ALARM_DB.prepare("SELECT action_id,revision FROM scheduled_action_commands WHERE request_id=?").bind(requestId).first<{action_id:string;revision:number}>();
  if(prior)return {...prior,duplicate:true};
  const problem=validateMediaPauseTime(executeAt);if(problem)throw new Error(problem);
  const actionId=crypto.randomUUID();const revision=1;const epoch=Date.parse(executeAt);const expiresAt=new Date(epoch+ACTION_EXPIRY_MS).toISOString();const now=new Date().toISOString();
  try{
    await env.ALARM_DB.batch([
      env.ALARM_DB.prepare("INSERT INTO scheduled_actions(action_id,revision,action_type,execute_at,execute_at_epoch_ms,expires_at,expires_at_epoch_ms,canceled,created_at,updated_at) VALUES(?,?,'pause_media',?,?,?,?,0,?,?)").bind(actionId,revision,executeAt,epoch,expiresAt,epoch+ACTION_EXPIRY_MS,now,now),
      env.ALARM_DB.prepare("INSERT INTO scheduled_action_commands(command_id,request_id,action_id,revision,command_type,created_at) VALUES(?,?,?,?, 'schedule',?)").bind(crypto.randomUUID(),requestId,actionId,revision,now),
      env.ALARM_DB.prepare("INSERT INTO scheduled_action_history(action_id,revision,state,observed_at,result_code) VALUES(?,?,'pending',?,'accepted_by_bridge')").bind(actionId,revision,now),
    ]);
  }catch(error){
    // Concurrent retries can both read before either insert; the unique request ID wins.
    const committed=await env.ALARM_DB.prepare("SELECT action_id,revision FROM scheduled_action_commands WHERE request_id=?").bind(requestId).first<{action_id:string;revision:number}>();
    if(committed)return {...committed,duplicate:true};
    throw error;
  }
  return {action_id:actionId,revision,duplicate:false};
}

export async function cancelScheduledAction(env:Env,requestId:string,actionId:string){
  const prior=await env.ALARM_DB.prepare("SELECT action_id,revision FROM scheduled_action_commands WHERE request_id=?").bind(requestId).first<{action_id:string;revision:number}>();
  if(prior)return {...prior,duplicate:true};
  const current=await env.ALARM_DB.prepare("SELECT revision,canceled FROM scheduled_actions WHERE action_id=?").bind(actionId).first<{revision:number;canceled:number}>();
  if(!current)throw new Error("scheduled_action_not_found");
  if(current.canceled) return {action_id:actionId,revision:current.revision,duplicate:true};
  const revision=current.revision+1;const now=new Date().toISOString();
  await env.ALARM_DB.batch([
    env.ALARM_DB.prepare("UPDATE scheduled_actions SET revision=?,canceled=1,canceled_at=?,updated_at=? WHERE action_id=? AND revision=?").bind(revision,now,now,actionId,current.revision),
    env.ALARM_DB.prepare("INSERT INTO scheduled_action_commands(command_id,request_id,action_id,revision,command_type,created_at) VALUES(?,?,?,?, 'cancel',?)").bind(crypto.randomUUID(),requestId,actionId,revision,now),
    env.ALARM_DB.prepare("INSERT INTO scheduled_action_history(action_id,revision,state,observed_at,result_code) VALUES(?,?,'cancelled',?,'cancel_accepted')").bind(actionId,revision,now),
  ]);
  return {action_id:actionId,revision,duplicate:false};
}

export async function desiredScheduledAction(env:Env,actionId:string){
  return env.ALARM_DB.prepare("SELECT action_id,revision,action_type,execute_at,expires_at,canceled,created_at,updated_at,canceled_at FROM scheduled_actions WHERE action_id=?").bind(actionId).first<Record<string,unknown>>();
}

export async function listScheduledActions(env:Env,includeTerminal=false,limit=50){
  const rows=await env.ALARM_DB.prepare(`SELECT a.*,(SELECT state FROM scheduled_action_history h WHERE h.action_id=a.action_id ORDER BY h.sequence DESC LIMIT 1) AS latest_state,(SELECT result_code FROM scheduled_action_history h WHERE h.action_id=a.action_id ORDER BY h.sequence DESC LIMIT 1) AS result_code FROM scheduled_actions a ${includeTerminal?"":"WHERE a.canceled=0 AND a.expires_at_epoch_ms>?"} ORDER BY a.execute_at_epoch_ms DESC LIMIT ?`)
    .bind(...(includeTerminal?[limit]:[Date.now()-ACTION_EXPIRY_MS,limit])).all<Record<string,unknown>>();
  return rows.results;
}

export function scheduledActionJson(row:Record<string,unknown>){
  return {action_id:row.action_id,revision:Number(row.revision),action_type:row.action_type,execute_at:row.execute_at,expires_at:row.expires_at,cancelled:Boolean(row.canceled)};
}
