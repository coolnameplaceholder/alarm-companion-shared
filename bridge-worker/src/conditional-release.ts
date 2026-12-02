import type { Env } from './types.ts';

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i;
/** One malformed entry closes the entire narrow gate; aliases are never accepted. */
function placeLiveIds(env: Partial<Env>): Set<string> {
  const raw = env.CONDITIONAL_PLACE_LIVE_IDS;
  if (typeof raw !== 'string' || !raw.trim()) return new Set();
  const ids = raw.split(',').map(id => id.trim());
  return ids.length <= 100 && ids.every(id => UUID.test(id)) ? new Set(ids.map(id => id.toLowerCase())) : new Set();
}

/** Exact release flags, independent of phone permission/readiness. */
export function conditionalCapabilities(env: Partial<Env>) {
  return {
    general_live_enabled: env.CONDITIONAL_LIVE_ENABLED === 'true',
    walking_live_enabled: env.CONDITIONAL_WALKING_LIVE_ENABLED === 'true',
    place_live_enabled: placeLiveIds(env).size > 0,
  };
}

/** Called with validated definitions, including immutable trigger versions. */
export function conditionalLiveAllowed(env: Partial<Env>, definition: Record<string, unknown>): boolean {
  if (env.CONDITIONAL_LIVE_ENABLED === 'true') return true;
  if (!Array.isArray(definition.stages) || definition.stages.length !== 1) return false;
  const stage = definition.stages[0] as { condition?: { kind?: string; activity?: string; place?: string; place_revision?: number; allow_already_inside?: boolean }; windows?: { kind?: string } };
  if (!['always', 'once', 'recurring'].includes(stage.windows?.kind ?? '')) return false;
  if (stage.windows?.kind === 'always' && env.CONDITIONAL_WALKING_LIVE_ENABLED === 'true' && ['sustained_activity', 'walking_start'].includes(stage.condition?.kind ?? '') && stage.condition?.activity === 'WALKING') return true;
  const condition = stage.condition;
  return ['place_enter', 'place_exit'].includes(condition?.kind ?? '') && (condition?.allow_already_inside === undefined || condition.allow_already_inside === false) &&
    typeof condition?.place === 'string' && UUID.test(condition.place) && Number.isSafeInteger(condition.place_revision) && Number(condition.place_revision) > 0 &&
    placeLiveIds(env).has(condition.place.toLowerCase());
}
