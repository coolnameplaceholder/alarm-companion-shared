import { z } from 'zod';

export const MAX_DIAGNOSTIC_PAYLOAD = 16_384;
export const DIAGNOSTIC_SNAPSHOT_LIMIT = 4;
export const DIAGNOSTIC_RECEIPT_LIMIT = 128;

const epochMs = z.number().int().min(0).max(253_402_300_799_999);
const count = z.number().int().min(0).max(Number.MAX_SAFE_INTEGER);
const meters = z.number().int().min(0).max(20_100_000);
const side = z.enum(['INSIDE','OUTSIDE','UNKNOWN']);
const state = z.enum(['ARMING','WAIT_WINDOW','ELIGIBLE','UNAVAILABLE','COMMITTED','EXHAUSTED','CANCELED']);
const code = z.enum([
  'location_observed','location_admitted','location_rejected','geofence_callback','registration_changed',
  'sampling_changed','provider_failure','sensing_degraded','state_changed','origin_confirmed',
  'arrival_progress','activation_attempt','activation_result','alarm_scheduled','policy_reset','field_test',
]);
const reason = z.enum([
  'wrong_generation','unknown_fence','geofence_unavailable','invalid_transition','registration_failed',
  'registration_timeout','provider_request_failed','foreground_start_denied','foreground_promotion_failed',
  'permission_missing','high_accuracy_budget','missing_accuracy','stale','future','invalid_sample',
  'provider_timeout','no_origin','duplicate','conflict','wrong_boot','wrong_stage','before_activation',
  'outside_window','inactive','inaccurate','uncertain_boundary','waiting_for_origin','waiting_for_destination',
  'confirming_destination','qualified','location_stale','provider_unavailable','output_unavailable',
  'sensing_restored_rebaseline','recovery_observation_gap','dispatch_retry','observation_policy_changed',
  'origin_invalidated','clock_changed','condition_test_active','paused','dry_run_not_opted_in',
  'activity_permission_missing','place_calibration_required','background_precise_location_missing',
  'sensing_opt_in_required','arming_failed','dispatch_deadline_elapsed','window_elapsed_before_output',
]);
const source = z.enum(['geofence','activity_transition','user','passive','fused','bootstrap']);
const result = z.enum([
  'requested','registered','failed','off','received','started','denied','balanced','high_accuracy',
  'accepted','rejected','committed','scheduled','unavailable','missed','dry_run','live',
  'output_unavailable','active','stopped',
]);

const record = z.strictObject({
  at: epochMs,
  code,
  fix_at: epochMs.optional(),
  delay_ms: z.number().int().min(0).max(86_400_000).optional(),
  reason: reason.optional(),
  source: source.optional(),
  result: result.optional(),
  side: side.optional(),
  previous_side: side.optional(),
  accuracy_m: meters.optional(),
  distance_m: meters.optional(),
  progress_s: count.optional(),
  generation: count.optional(),
  interval_ms: z.number().int().min(0).max(86_400_000).optional(),
  state: state.optional(),
  previous_state: state.optional(),
  callback: z.enum(['enter','exit','dwell']).optional(),
  count: count.optional(),
});

const schema = z.strictObject({
  schema: z.literal(1),
  started_at: epochMs,
  updated_at: epochMs,
  revision: z.number().int().min(1),
  dropped: count,
  summary: z.strictObject({
    last_location_at: epochMs.optional(),
    last_admitted_at: epochMs.optional(),
    last_callback_at: epochMs.optional(),
    distance_m: meters.optional(),
    accuracy_m: meters.optional(),
    side: side.optional(),
    observed: count.optional(),
    admitted: count.optional(),
    rejected: count.optional(),
    callbacks: count.optional(),
    provider_state: z.enum(['off','pending','active','degraded','unavailable']).optional(),
    origin_confirmed: z.boolean().optional(),
    progress_s: count.optional(),
  }),
  records: z.array(record).max(64),
});

export function parseDiagnosticSnapshot(input: unknown, revision: number) {
  const parsed = schema.safeParse(input);
  if (!parsed.success || parsed.data.revision !== revision) return null;
  const { started_at, updated_at, records, summary } = parsed.data;
  if (started_at > updated_at || records.some(row => row.at < started_at || row.at > updated_at ||
    (row.fix_at !== undefined && row.fix_at > row.at))) return null;
  // A delayed location fix may have been sampled before recording began.
  if ([summary.last_location_at,summary.last_admitted_at,summary.last_callback_at].some(at => at !== undefined && at > updated_at)) return null;
  return parsed.data;
}
