/** Bounded counters, step status and eight-classification rings; no sensor identifiers, locations or user text. */
export const MAX_CONTEXT_DIAGNOSTICS = 50;

const STATES = ["ARMING", "WAIT_WINDOW", "ELIGIBLE", "UNAVAILABLE", "COMMITTED", "EXHAUSTED", "CANCELED"] as const;
const REGISTRATION = ["off", "requested", "registered", "failed"] as const;
const ACTIVITIES = ["WALKING", "ON_FOOT", "STILL", "RUNNING", "IN_VEHICLE", "UNKNOWN"] as const;
const TRANSITIONS = ["WALKING_ENTER", "WALKING_EXIT", "STILL_ENTER", "STILL_EXIT", "RUNNING_ENTER", "RUNNING_EXIT", "IN_VEHICLE_ENTER", "IN_VEHICLE_EXIT"] as const;
const REJECTIONS = ["duplicate", "conflict", "stale", "future", "wrong_generation", "wrong_boot", "wrong_stage", "before_activation", "outside_window", "inactive", "invalid_sample"] as const;
const DECISIONS = ["walking_longer", "steps_more", "no_recent_data", "conflicting_evidence", "negative_evidence", "waiting_window", "completed", "paused", "sensing_off", "permission_missing", "registration_failed", "registration_pending", "verifying", "gap", "ready", "exhausted", "canceled", "test_active", "test_succeeded", "test_expired", "release_disabled", "alarm_access_missing", "place_calibration_required", "waiting_for_origin", "waiting_for_destination", "confirming_destination", "qualified", "location_stale", "provider_unavailable"] as const;
const BOOLEAN_KEYS = ["context_output_enabled", "context_walking_output_enabled", "context_first_walking_supported", "context_place_crossing_supported", "context_place_windows_supported", "context_place_output_enabled", "context_daily_arrival_fallback_v1"] as const;
const SERVICE = ["off", "requested", "running", "failed"] as const;
const STEP_REJECTIONS = ["duplicate", "stale", "future", "wrong_generation", "wrong_boot", "invalid_sample"] as const;

export interface ContextStepSensing {
  available: boolean;
  wake_up: boolean | null;
  registration: typeof REGISTRATION[number];
  service: typeof SERVICE[number];
  events_received: number;
  rejected_events: number;
  last_observed_at: string | null;
  last_rejection: typeof STEP_REJECTIONS[number] | null;
}

export interface ContextDiagnosticSnapshot {
  plan_id: string;
  state: typeof STATES[number];
  sensing_enabled: boolean;
  activity_permission: boolean;
  location_permission: boolean;
  registration_generation: number;
  transition_registration: typeof REGISTRATION[number];
  raw_registration: typeof REGISTRATION[number];
  geofence_registration?: typeof REGISTRATION[number];
  raw_interval_ms: 0 | 15000 | 120000;
  last_activity: typeof ACTIVITIES[number] | null;
  confidence: number | null;
  last_observed_at: string | null;
  last_transition: typeof TRANSITIONS[number] | null;
  transitions_received: number;
  raw_received: number;
  evidence_admitted: number;
  evidence_rejected: number;
  last_rejection: typeof REJECTIONS[number] | null;
  progress_seconds: number;
  decision: typeof DECISIONS[number];
  verification_until: string | null;
  retry_at: string | null;
  condition_test?: Record<string, unknown>;
  watchdog_restarts?: number;
  next_sensing_check_at?: string | null;
  recent_motion?: Record<string, unknown>[];
  walking_detection?: 'first_detected';
  progress_steps?: number;
}

export interface ContextDiagnosticFields {
  context_output_enabled?: boolean;
  context_walking_output_enabled?: boolean;
  context_first_walking_supported?: boolean;
  context_place_crossing_supported?: boolean;
  context_place_windows_supported?: boolean;
  context_place_output_enabled?: boolean;
  context_daily_arrival_fallback_v1?: boolean;
  context_step_sensing?: ContextStepSensing;
  context_diagnostics: ContextDiagnosticSnapshot[];
  context_diagnostics_total: number;
  context_diagnostics_truncated: boolean;
}

const KEYS = ["plan_id", "state", "sensing_enabled", "activity_permission", "location_permission", "registration_generation", "transition_registration", "raw_registration", "raw_interval_ms", "last_activity", "confidence", "last_observed_at", "last_transition", "transitions_received", "raw_received", "evidence_admitted", "evidence_rejected", "last_rejection", "progress_seconds", "decision", "verification_until", "retry_at"] as const;
const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i;
const ISO = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,9})?(?:Z|[+-]\d{2}:\d{2})$/;
const object = (value: unknown): value is Record<string, unknown> => value !== null && typeof value === "object" && !Array.isArray(value);
const integer = (value: unknown, max = Number.MAX_SAFE_INTEGER): value is number => typeof value === "number" && Number.isSafeInteger(value) && value >= 0 && value <= max;
const oneOf = (value: unknown, values: readonly string[]) => typeof value === "string" && values.includes(value);
const nullableEnum = (value: unknown, values: readonly string[]) => value === null || oneOf(value, values);
const nullableTime = (value: unknown) => value === null || typeof value === "string" && ISO.test(value) && Number.isFinite(Date.parse(value));
const TEST_KEYS = ["state", "started_at", "ended_at", "raw_received", "transitions_received", "evidence_admitted", "evidence_rejected", "last_rejection", "progress_seconds", "decision", "raw_registration", "transition_registration", "registration_generation", "verification_until", "service", "activity_permission", "observations"];
const OBSERVATION_KEYS = ["activity", "confidence", "observed_at", "delay_ms", "transition", "walking", "on_foot", "still"];
const STEP_KEYS = ["available", "wake_up", "registration", "service", "events_received", "rejected_events", "last_observed_at", "last_rejection"];
const WALKING_PAIR_KEYS = ['walking_detection', 'progress_steps'];
const exactKeys = (value: Record<string, unknown>, keys: readonly string[]) => Object.keys(value).length === keys.length && Object.keys(value).every(key => keys.includes(key));
function validWalkingPair(value: Record<string, unknown>): boolean {
  return Object.hasOwn(value, 'walking_detection') === Object.hasOwn(value, 'progress_steps') &&
    (!Object.hasOwn(value, 'walking_detection') || value.walking_detection === 'first_detected' && integer(value.progress_steps, 3));
}
function validStepSensing(value: unknown): value is ContextStepSensing {
  return object(value) && exactKeys(value, STEP_KEYS) && typeof value.available === 'boolean' &&
    (value.wake_up === null || typeof value.wake_up === 'boolean') && oneOf(value.registration, REGISTRATION) && oneOf(value.service, SERVICE) &&
    integer(value.events_received, 1_000_000) && integer(value.rejected_events, 1_000_000) && nullableTime(value.last_observed_at) &&
    nullableEnum(value.last_rejection, STEP_REJECTIONS);
}
function validMotionObservations(value:unknown,count:number):boolean {
  return Array.isArray(value) && value.length<=8 && value.length<=count &&
    value.every(row=>object(row)&&exactKeys(row,OBSERVATION_KEYS)&&oneOf(row.activity,ACTIVITIES)&&integer(row.confidence,100)&&
      typeof row.observed_at==="string"&&nullableTime(row.observed_at)&&integer(row.delay_ms,86_400_000)&&nullableEnum(row.transition,["enter","exit"])&&
      [row.walking,row.on_foot,row.still].every(v=>v===null||integer(v,100)));
}
function validTest(value: unknown): boolean {
  if (!object(value) || !exactKeys(value, [...TEST_KEYS, ...WALKING_PAIR_KEYS.filter(key => Object.hasOwn(value, key))]) || !validWalkingPair(value)) return false;
  return oneOf(value.state, ["waiting", "succeeded", "expired", "canceled"]) && typeof value.started_at === "string" && nullableTime(value.started_at) && nullableTime(value.ended_at) &&
    [value.raw_received,value.transitions_received,value.evidence_admitted,value.evidence_rejected,value.registration_generation].every(v => integer(v)) &&
    nullableEnum(value.last_rejection,REJECTIONS) && integer(value.progress_seconds,180) && oneOf(value.decision,DECISIONS) &&
    oneOf(value.raw_registration,REGISTRATION) && oneOf(value.transition_registration,REGISTRATION) && nullableTime(value.verification_until) &&
    oneOf(value.service,SERVICE) && typeof value.activity_permission === "boolean" &&
    validMotionObservations(value.observations,Number(value.raw_received)+Number(value.transitions_received));
}

function validSnapshot(value: unknown): value is ContextDiagnosticSnapshot {
  if (!object(value)) return false;
  const optional = ["condition_test", "watchdog_restarts", "next_sensing_check_at", "recent_motion", "walking_detection", "progress_steps", "geofence_registration"].filter(key => Object.hasOwn(value, key));
  if (!exactKeys(value,[...KEYS,...optional]) ||
    (Object.hasOwn(value,"geofence_registration") && !oneOf(value.geofence_registration,REGISTRATION)) ||
    !validWalkingPair(value) ||
    Object.hasOwn(value,"watchdog_restarts") !== Object.hasOwn(value,"next_sensing_check_at") ||
    (Object.hasOwn(value,"watchdog_restarts") && (!integer(value.watchdog_restarts,1_000_000) || !nullableTime(value.next_sensing_check_at))) ||
    (Object.hasOwn(value,"condition_test") && !validTest(value.condition_test)) ||
    (Object.hasOwn(value,"recent_motion") && !validMotionObservations(value.recent_motion,Number(value.raw_received)+Number(value.transitions_received)))) return false;
  return typeof value.plan_id === "string" && UUID.test(value.plan_id) && oneOf(value.state, STATES) &&
    [value.sensing_enabled, value.activity_permission, value.location_permission].every(v => typeof v === "boolean") &&
    integer(value.registration_generation) && oneOf(value.transition_registration, REGISTRATION) && oneOf(value.raw_registration, REGISTRATION) &&
    (value.raw_interval_ms === 0 || value.raw_interval_ms === 15000 || value.raw_interval_ms === 120000) && nullableEnum(value.last_activity, ACTIVITIES) &&
    (value.confidence === null || integer(value.confidence, 100)) && nullableTime(value.last_observed_at) && nullableEnum(value.last_transition, TRANSITIONS) &&
    [value.transitions_received, value.raw_received, value.evidence_admitted, value.evidence_rejected].every(v => integer(v)) &&
    nullableEnum(value.last_rejection, REJECTIONS) && integer(value.progress_seconds, 180) && oneOf(value.decision, DECISIONS) &&
    nullableTime(value.verification_until) && nullableTime(value.retry_at);
}

/** Snapshot coverage is optional as a group; capability and step status are independently optional. */
export function validContextDiagnostics(health: Record<string, unknown>): boolean {
  if (Object.keys(health).some(key => key.startsWith("context_") && !["context_diagnostics", "context_diagnostics_total", "context_diagnostics_truncated", "context_step_sensing", ...BOOLEAN_KEYS].includes(key))) return false;
  if (BOOLEAN_KEYS.some(key => health[key] !== undefined && typeof health[key] !== "boolean")) return false;
  if (Object.hasOwn(health,"context_step_sensing") && !validStepSensing(health.context_step_sensing)) return false;
  const values = [health.context_diagnostics, health.context_diagnostics_total, health.context_diagnostics_truncated];
  if (values.every(value => value === undefined)) return true;
  const diagnostics = health.context_diagnostics;
  if (!Array.isArray(diagnostics) || diagnostics.length > MAX_CONTEXT_DIAGNOSTICS || !diagnostics.every(validSnapshot)) return false;
  if (diagnostics.filter(row => row.condition_test !== undefined).length > 1) return false;
  if (diagnostics.filter(row => row.recent_motion !== undefined).length > 1) return false;
  const ids = new Set(diagnostics.map(row => row.plan_id.toLowerCase()));
  return ids.size === diagnostics.length && integer(health.context_diagnostics_total) && health.context_diagnostics_total >= diagnostics.length &&
    typeof health.context_diagnostics_truncated === "boolean" && health.context_diagnostics_truncated === (health.context_diagnostics_total > diagnostics.length);
}

/** Revalidate stored data on read, including data predating this ingestion contract. */
export function contextDiagnosticsProjection(health: Record<string, unknown>): Partial<ContextDiagnosticFields> {
  if (!validContextDiagnostics(health)) return {};
  const output = {...Object.fromEntries(BOOLEAN_KEYS.filter(key => typeof health[key] === "boolean").map(key => [key, health[key]])),
    ...(Object.hasOwn(health,"context_step_sensing") ? {context_step_sensing:{...health.context_step_sensing as ContextStepSensing}} : {})};
  if (!Array.isArray(health.context_diagnostics)) return output;
  return {
    ...output,
    context_diagnostics: health.context_diagnostics.map(row => ({...Object.fromEntries(KEYS.map(key => [key, row[key]])),
      ...Object.fromEntries(["watchdog_restarts","next_sensing_check_at","walking_detection","progress_steps","geofence_registration"].filter(key=>Object.hasOwn(row,key)).map(key=>[key,row[key as keyof ContextDiagnosticSnapshot]])),
      ...(row.condition_test === undefined ? {} : {condition_test:row.condition_test}),
      ...(row.recent_motion === undefined ? {} : {recent_motion:row.recent_motion})}) as unknown as ContextDiagnosticSnapshot),
    context_diagnostics_total: health.context_diagnostics_total as number,
    context_diagnostics_truncated: health.context_diagnostics_truncated as boolean,
  };
}

/** Preserve existing health projection while stripping all unknown context-prefixed fields. */
export function contextSafeHealthProjection(health: Record<string, unknown>): Record<string, unknown> {
  const ordinary = Object.fromEntries(Object.entries(health).filter(([key]) => !key.startsWith("context_")));
  return {...ordinary, ...contextDiagnosticsProjection(health)};
}
