import type { Env } from './types.ts';

export const DAILY_QUERY = 'daily_arrival_fallback_v1';
export const DAILY_CAPABILITY = 'context_daily_arrival_fallback_v1';

export async function rejectManagedDailyAlarm(env: Env, alarmId: string) {
  const binding = await env.ALARM_DB.prepare('SELECT 1 FROM conditional_daily_occurrences WHERE alarm_id=?').bind(alarmId).first();
  if (binding) throw new Error('daily_occurrence_managed_by_routine');
}
