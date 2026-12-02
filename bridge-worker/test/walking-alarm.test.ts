import assert from 'node:assert/strict';
import test from 'node:test';
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { InMemoryTransport } from '@modelcontextprotocol/sdk/inMemory.js';
import { createServer } from '../src/mcp.ts';
import { READ_SCOPE, WRITE_SCOPE } from '../src/constants.ts';
import { healthResponse } from '../src/config.ts';
import { getProjectStatus } from '../src/project-status.ts';
import { conditionalLiveAllowed } from '../src/conditional-release.ts';
import { conditionalActivationId, configurePlace, createConditional, createWalkingAlarm, getConditional, ingestConditionalReports, updateConditional, validateConditionalDefinition } from '../src/conditional.ts';
import { sqliteEnv } from './sqlite-d1.ts';

type Plan = { plan_id: string; grant_id: string; definition_json: string; definition_hash: string; desired_revision: number; duplicate: boolean };
type Obj = Record<string, unknown>;
const DEVICE = '00000000-0000-4000-8000-000000000001';
function environment() {
  const env = sqliteEnv();
  env.CONDITIONAL_LIVE_ENABLED = 'false';
  env.CONDITIONAL_WALKING_LIVE_ENABLED = 'true';
  env.sqlite.prepare('INSERT INTO devices(key_id,secret_b64,created_at) VALUES(?,?,?)').run(DEVICE, '', Math.floor(Date.now() / 1000));
  return env;
}
function definition() {
  return {schema: 'conditional_plan.v1', label: 'Walking reminder', timezone: 'UTC', mode: 'live',
    stages: [{stage_id: 'walk', condition: {kind: 'sustained_activity', activity: 'WALKING'}, windows: {kind: 'always'}}]};
}
function firstDefinition(mode = 'live') {
  return {...definition(), mode, stages: [{...definition().stages[0]!, condition: {kind: 'walking_start', activity: 'WALKING'}}]};
}
function phoneHealth(env: ReturnType<typeof sqliteEnv>, health: Obj, device = DEVICE) {
  env.sqlite.prepare('INSERT INTO health_reports(key_id,report_json,observed_at) VALUES(?,?,?) ON CONFLICT(key_id) DO UPDATE SET report_json=excluded.report_json,observed_at=excluded.observed_at')
    .run(device, JSON.stringify({version: '1', observed_at: new Date().toISOString(), ...health}), new Date().toISOString());
}
function report(plan: Plan, sequence: number, kind: string, payload: Obj) {
  return {plan_id: plan.plan_id, grant_id: plan.grant_id, device_sequence: sequence, kind, revision: plan.desired_revision,
    definition_hash: plan.definition_hash, payload, observed_at: new Date().toISOString()};
}
function applied(plan: Plan) { return report(plan, 1, 'applied', {canceled: false, mode: JSON.parse(plan.definition_json).mode}); }
async function trigger(plan: Plan, sequence = 2) {
  const def = JSON.parse(plan.definition_json), now = Date.now();
  return report(plan, sequence, 'trigger', {activation_id: await conditionalActivationId(plan.plan_id), stage_id: def.stages[0].stage_id,
    occurrence_id: 'occurrence-1', qualified_at: new Date(now).toISOString(), fire_at: new Date(now + 60_000).toISOString(), alarm_revision: 1, mode: def.mode});
}
async function connected(env: ReturnType<typeof sqliteEnv>, scopes = [READ_SCOPE, WRITE_SCOPE]) {
  const server = createServer(env, {scopes: new Set(scopes)});
  const client = new Client({name: 'walking-alarm-test', version: '1.0.0'}, {capabilities: {}});
  const [a, b] = InMemoryTransport.createLinkedPair();
  await Promise.all([server.connect(b), client.connect(a)]);
  return {client, close: async () => { await client.close(); await server.close(); }};
}
async function invalid(call: () => Promise<unknown>) {
  let value: unknown;
  try { value = await call(); } catch (error) { assert.ok(error instanceof Error); return; }
  assert.equal((value as {isError?: boolean}).isError, true);
}
const count = (env: ReturnType<typeof sqliteEnv>, table: string) => (env.sqlite.prepare(`SELECT count(*) AS n FROM ${table}`).get() as {n: number}).n;

test('MCP walking alarms preserve High, Low and vibration delivery through duplicate trigger ingestion', async () => {
  const env = environment(), session = await connected(env);
  try {
    for (const [urgency, policy, mode] of [['high', 'urgent', 'loud'], ['low', 'gentle', 'loud'], [undefined, 'vibrate', 'vibrate'], ['no_urgency', 'vibrate', 'vibrate']] as const) {
      const request_id = crypto.randomUUID(), args = {request_id, label: 'Next walk', timezone: 'UTC', notes: '  Keep this body  ', note_title: 'Brief', notes_preview: 'title', ...(urgency === undefined ? {} : {urgency})};
      const created = await session.client.callTool({name: 'create_walking_alarm', arguments: args});
      assert.notEqual(created.isError, true);
      const plan = created.structuredContent as Plan, def = JSON.parse(plan.definition_json);
      assert.equal(def.mode, 'live');
      assert.deepEqual(def.delivery, {mode, alert_policy: policy});
      assert.deepEqual(def.stages, definition().stages);
      const retry = await session.client.callTool({name: 'create_walking_alarm', arguments: {...args, urgency: urgency ?? 'no_urgency', detection: 'sustained'}});
      const duplicate = retry.structuredContent as Plan;
      assert.equal(duplicate.duplicate, true); assert.equal(duplicate.plan_id, plan.plan_id); assert.equal(duplicate.grant_id, plan.grant_id);
      await invalid(() => session.client.callTool({name: 'create_walking_alarm', arguments: {...args, label: 'Reused request with changed intent'}}));
      const fire = await trigger(plan);
      await ingestConditionalReports(env, DEVICE, {version: '1', events: [applied(plan), fire]});
      await ingestConditionalReports(env, DEVICE, {version: '1', events: [fire]});
      const alarm = env.sqlite.prepare('SELECT mode,alert_policy,notes,note_title,notes_preview FROM alarms WHERE alarm_id=?').get(fire.payload.activation_id) as Obj;
      assert.deepEqual({...alarm}, {mode, alert_policy: policy, notes: '  Keep this body  ', note_title: 'Brief', notes_preview: 'title'});
      assert.equal((env.sqlite.prepare("SELECT count(*) AS n FROM alarm_commands WHERE alarm_id=? AND command_type='schedule'").get(fire.payload.activation_id) as {n: number}).n, 1);
      const consumed = await session.client.callTool({name: 'get_conditional_reminder', arguments: {plan_id: plan.plan_id}});
      assert.equal((consumed.structuredContent as Obj).consumed, true);
      await invalid(() => session.client.callTool({name: 'update_conditional_reminder', arguments: {request_id: crypto.randomUUID(), plan_id: plan.plan_id, expected_revision: 1, patch: {label: 'Rearm attempt'}}}));
      await assert.rejects(ingestConditionalReports(env, DEVICE, {version: '1', events: [{...fire, device_sequence: 3}]}), /conditional_terminal/);
      const afterConsumption = await session.client.callTool({name: 'create_walking_alarm', arguments: args});
      assert.equal((afterConsumption.structuredContent as Plan).plan_id, plan.plan_id);
      assert.equal((await getConditional(env, plan.plan_id)).consumed, true);
    }
    assert.equal(count(env, 'conditional_plans'), 4); assert.equal(count(env, 'conditional_activations'), 4); assert.equal(count(env, 'alarms'), 4);
    assert.equal(env.CONDITIONAL_LIVE_ENABLED, 'false');
  } finally { await session.close(); env.sqlite.close(); }
});

test('MCP walking alarm requires write scope and bounded named urgency; closed gate never creates a dry run', async () => {
  const env = environment(), reader = await connected(env, [READ_SCOPE]), writer = await connected(env, [WRITE_SCOPE]);
  const args = {request_id: crypto.randomUUID(), label: 'Walk', timezone: 'UTC'};
  try {
    const denied = await reader.client.callTool({name: 'create_walking_alarm', arguments: args});
    assert.equal(denied.isError, true); assert.equal((denied.structuredContent as Obj).error, 'insufficient_scope');
    for (const patch of [{detection: 'immediate'}, {detection: null}, {detection: true}, {urgency: 'medium'}, {urgency: 2}, {priority_level: 2}, {label: 'x'.repeat(201)}, {timezone: 'x'.repeat(65)}, {timezone: 'No/SuchZone'}, {notes: 'x'.repeat(2001)}, {note_title: 'x'.repeat(201)}, {notes_preview: 'all'}, {request_id: 'invalid'}, {device_id: 'invalid'}, {mode: 'dry_run'}]) {
      await invalid(() => writer.client.callTool({name: 'create_walking_alarm', arguments: {...args, ...patch}}));
    }
    for (const flag of [undefined, 'false', 'TRUE', '1']) {
      env.CONDITIONAL_WALKING_LIVE_ENABLED = flag;
      const closed = await writer.client.callTool({name: 'create_walking_alarm', arguments: args});
      assert.equal(closed.isError, true); assert.equal((closed.structuredContent as Obj).error, 'context_output_release_required');
    }
    assert.equal(count(env, 'conditional_plans'), 0); assert.equal(count(env, 'conditional_commands'), 0); assert.equal(count(env, 'alarms'), 0);
  } finally { await reader.close(); await writer.close(); env.sqlite.close(); }
});

test('first detected MCP mode preserves delivery, revisions and idempotent replay after capability or release closure', async () => {
  const env = environment(), session = await connected(env);
  try {
    const missing = await session.client.callTool({name: 'create_walking_alarm', arguments: {request_id: crypto.randomUUID(), label: 'Brief walk', timezone: 'UTC', detection: 'first_detected'}});
    assert.equal(missing.isError, true); assert.equal((missing.structuredContent as Obj).error, 'device_update_required');
    assert.equal(count(env, 'conditional_plans'), 0);
    phoneHealth(env, {context_first_walking_supported: true});
    for (const [urgency, policy, mode] of [['high', 'urgent', 'loud'], ['low', 'gentle', 'loud'], [undefined, 'vibrate', 'vibrate']] as const) {
      const args = {request_id: crypto.randomUUID(), label: 'Brief walk', timezone: 'UTC', detection: 'first_detected', ...(urgency === undefined ? {} : {urgency})};
      const created = await session.client.callTool({name: 'create_walking_alarm', arguments: args});
      assert.notEqual(created.isError, true);
      const plan = created.structuredContent as Plan, def = JSON.parse(plan.definition_json);
      assert.deepEqual(def.stages, firstDefinition().stages); assert.deepEqual(def.delivery, {mode, alert_policy: policy});
      const request = crypto.randomUUID(), edited = await updateConditional(env, request, plan.plan_id, 1, {label: 'Still brief'});
      assert.equal(edited.desired_revision, 2); assert.deepEqual(JSON.parse(edited.definition_json).stages, def.stages);
      phoneHealth(env, {}); env.CONDITIONAL_WALKING_LIVE_ENABLED = 'false';
      assert.equal((await updateConditional(env, request, plan.plan_id, 1, {label: 'Still brief'})).duplicate, true);
      const replay = await session.client.callTool({name: 'create_walking_alarm', arguments: args});
      assert.equal((replay.structuredContent as Plan).duplicate, true); assert.equal((replay.structuredContent as Plan).plan_id, plan.plan_id);
      phoneHealth(env, {context_first_walking_supported: true}); env.CONDITIONAL_WALKING_LIVE_ENABLED = 'true';
      const fire = await trigger(edited);
      await ingestConditionalReports(env, DEVICE, {version: '1', events: [applied(edited), fire]});
      await ingestConditionalReports(env, DEVICE, {version: '1', events: [fire]});
      assert.deepEqual({...env.sqlite.prepare('SELECT mode,alert_policy,revision FROM alarms WHERE alarm_id=?').get(fire.payload.activation_id)}, {mode, alert_policy: policy, revision: 1});
      assert.equal((await getConditional(env, plan.plan_id)).consumed, true);
      assert.equal((await updateConditional(env, crypto.randomUUID(), plan.plan_id, 2, {}, true)).desired_revision, 3);
    }
    assert.equal(count(env, 'conditional_plans'), 3); assert.equal(count(env, 'conditional_activations'), 3); assert.equal(count(env, 'alarms'), 3);
    assert.equal(env.CONDITIONAL_LIVE_ENABLED, 'false');
  } finally { await session.close(); env.sqlite.close(); }
});

test('any new walking_start definition requires exact support from its designated paired phone, including dry runs and edits', async () => {
  const env = environment();
  try {
    const sustained = await createConditional(env, crypto.randomUUID(), definition(), DEVICE);
    for (const metadata of [{}, {context_first_walking_supported: false}, {context_first_walking_supported: 'true'},
      {context_first_walking_supported: null}, {context_first_walking_supported: true, context_history: []}]) {
      phoneHealth(env, metadata);
      for (const mode of ['live', 'dry_run']) {
        await assert.rejects(createConditional(env, crypto.randomUUID(), firstDefinition(mode), DEVICE), /device_update_required/);
        await assert.rejects(updateConditional(env, crypto.randomUUID(), sustained.plan_id, 1, firstDefinition(mode)), /device_update_required/);
      }
      assert.equal((await getConditional(env, sustained.plan_id)).desired_revision, 1);
      assert.equal(count(env, 'conditional_commands'), 1);
    }
    const other = crypto.randomUUID();
    env.sqlite.prepare('INSERT INTO devices(key_id,secret_b64,created_at) VALUES(?,?,?)').run(other, '', Math.floor(Date.now() / 1000));
    phoneHealth(env, {context_first_walking_supported: true}, other); phoneHealth(env, {});
    await assert.rejects(createConditional(env, crypto.randomUUID(), firstDefinition(), DEVICE), /device_update_required/);
    await assert.rejects(createConditional(env, crypto.randomUUID(), firstDefinition()), /designated_device_required/);
    phoneHealth(env, {context_first_walking_supported: true});
    const first = await createConditional(env, crypto.randomUUID(), firstDefinition('dry_run'), DEVICE);
    const upgraded = await updateConditional(env, crypto.randomUUID(), sustained.plan_id, 1, firstDefinition());
    assert.equal(upgraded.desired_revision, 2);
    phoneHealth(env, {context_first_walking_supported: false});
    await assert.rejects(updateConditional(env, crypto.randomUUID(), first.plan_id, 1, {label: 'Unsupported edit'}), /device_update_required/);
    const restored = await updateConditional(env, crypto.randomUUID(), first.plan_id, 1, {stages: definition().stages});
    assert.equal(JSON.parse(restored.definition_json).stages[0].condition.kind, 'sustained_activity');
    assert.equal((await updateConditional(env, crypto.randomUUID(), upgraded.plan_id, 2, {}, true)).canceled, true);
    assert.equal(count(env, 'alarms'), 0);
  } finally { env.sqlite.close(); }
});

test('walking_start uses the strict walking vocabulary and narrow release shapes', async () => {
  const env = environment();
  try {
    phoneHealth(env, {context_first_walking_supported: true});
    for (const kind of ['walking_start', 'sustained_activity']) {
      const def = {...definition(), stages: [{...definition().stages[0]!, condition: {kind, activity: 'WALKING'}}]};
      assert.equal(conditionalLiveAllowed(env, validateConditionalDefinition(def)), true);
      for (const stages of [
        [{...def.stages[0]!, windows: {kind: 'once', date: '2026-10-11', start: '00:00', end: '01:00'}}],
        [{...def.stages[0]!, expires_at: new Date(Date.now() + 60_000).toISOString()}, {...def.stages[0]!, stage_id: 'again'}],
      ]) {
        assert.equal(conditionalLiveAllowed(env, validateConditionalDefinition({...def, stages})), false);
        await assert.rejects(createConditional(env, crypto.randomUUID(), {...def, stages}, DEVICE), /context_output_release_required/);
      }
    }
    for (const activity of ['RUNNING', 'ON_FOOT', 'UNKNOWN', undefined]) {
      const def = {...firstDefinition(), stages: [{...firstDefinition().stages[0]!, condition: {kind: 'walking_start', activity}}]};
      assert.throws(() => validateConditionalDefinition(def), /unsupported_activity/);
    }
    for (const key of ['duration_seconds', 'confidence', 'steps', 'sensor_name', 'place']) {
      assert.throws(() => validateConditionalDefinition({...firstDefinition(), stages: [{...firstDefinition().stages[0]!, condition: {kind: 'walking_start', activity: 'WALKING', [key]: 3}}]}), /unknown_field/);
    }
    assert.throws(() => createWalkingAlarm(env, crypto.randomUUID(), {label: 'Invalid', timezone: 'UTC', detection: 'unknown' as 'first_detected'}), /invalid_detection/);
    env.CONDITIONAL_WALKING_LIVE_ENABLED = 'false';
    assert.equal(conditionalLiveAllowed(env, validateConditionalDefinition(firstDefinition())), false);
    await assert.rejects(createConditional(env, crypto.randomUUID(), firstDefinition(), DEVICE), /context_output_release_required/);
    assert.equal(env.CONDITIONAL_LIVE_ENABLED, 'false');
  } finally { env.sqlite.close(); }
});

test('walking gate admits one always stage with optional expiry and rejects location, compound, multiple stages and timed windows across create/update/trigger', async () => {
  const env = environment();
  try {
    await configurePlace(env, crypto.randomUUID(), {alias: 'home', category: 'property', center: {latitude: 40, longitude: -70}, radius_m: 200, calibration_status: 'calibrated'});
    phoneHealth(env, {context_place_crossing_supported: true});
    const walking = definition().stages[0]!, expires_at = new Date(Date.now() + 60_000).toISOString();
    const expiry = await createConditional(env, crypto.randomUUID(), {...definition(), stages: [{...walking, expires_at}]}, DEVICE);
    assert.equal(JSON.parse(expiry.definition_json).mode, 'live');
    const variants = [
      [{...walking, condition: {kind: 'place_enter', place: 'home'}}],
      [{...walking, condition: {kind: 'place_and_walking', place: 'home', activity: 'WALKING'}}],
      [{...walking, condition: {kind: 'property_departure_vehicle', property: 'home'}}],
      [{...walking, expires_at}, {...walking, stage_id: 'walk-again'}],
      [{...walking, windows: {kind: 'once', date: '2026-10-11', start: '00:00', end: '01:00'}}],
      [{...walking, windows: {kind: 'recurring', start_date: '2026-10-11', start: '00:00', end: '01:00', recurrence: {kind: 'daily'}}}],
    ];
    for (const stages of variants) {
      await assert.rejects(createConditional(env, crypto.randomUUID(), {...definition(), stages}, DEVICE), /context_output_release_required/);
      await assert.rejects(updateConditional(env, crypto.randomUUID(), expiry.plan_id, 1, {stages}), /context_output_release_required/);
      // Existing immutable live definitions still need a permitted gate when they commit.
      env.CONDITIONAL_LIVE_ENABLED = 'true';
      const broad = await createConditional(env, crypto.randomUUID(), {...definition(), stages}, DEVICE);
      env.CONDITIONAL_LIVE_ENABLED = 'false';
      await assert.rejects(updateConditional(env, crypto.randomUUID(), broad.plan_id, 1, {label: 'Changed'}), /context_output_release_required/);
      await ingestConditionalReports(env, DEVICE, {version: '1', events: [applied(broad)]});
      const fire = await trigger(broad);
      await assert.rejects(ingestConditionalReports(env, DEVICE, {version: '1', events: [fire]}), /context_output_release_required/);
      assert.equal((await getConditional(env, broad.plan_id)).consumed, false);
      assert.equal((await getConditional(env, broad.plan_id)).phone?.device_sequence, 1);
      // The original global gate retains its behavior for all supported definitions.
      env.CONDITIONAL_LIVE_ENABLED = 'true';
      await ingestConditionalReports(env, DEVICE, {version: '1', events: [fire]});
      env.CONDITIONAL_LIVE_ENABLED = 'false';
    }
    await assert.rejects(createConditional(env, crypto.randomUUID(), {...definition(), stages: [{...walking, condition: {kind: 'sustained_activity', activity: 'RUNNING'}}]}, DEVICE), /unsupported_activity/);
    assert.equal((await getConditional(env, expiry.plan_id)).desired_revision, 1);
    assert.equal(count(env, 'alarms'), variants.length);
  } finally { env.sqlite.close(); }
});

test('opening walking gate preserves waiting and consumed dry runs; closure blocks live edits and trigger but permits cancel', async () => {
  const env = environment();
  try {
    env.CONDITIONAL_WALKING_LIVE_ENABLED = 'false';
    const dry = await createConditional(env, crypto.randomUUID(), {...definition(), mode: 'dry_run'}, DEVICE);
    const waiting = await createConditional(env, crypto.randomUUID(), {...definition(), mode: 'dry_run'}, DEVICE);
    await ingestConditionalReports(env, DEVICE, {version: '1', events: [applied(dry), await trigger(dry)]});
    env.CONDITIONAL_WALKING_LIVE_ENABLED = 'true';
    assert.equal(JSON.parse((await getConditional(env, waiting.plan_id)).definition_json).mode, 'dry_run');
    const edited = await updateConditional(env, crypto.randomUUID(), waiting.plan_id, 1, {label: 'Still dry'});
    assert.equal(JSON.parse(edited.definition_json).mode, 'dry_run');
    await assert.rejects(updateConditional(env, crypto.randomUUID(), dry.plan_id, 1, {mode: 'live'}), /conditional_already_consumed/);
    const live = await createWalkingAlarm(env, crypto.randomUUID(), {label: 'Live walk', timezone: 'UTC'});
    await ingestConditionalReports(env, DEVICE, {version: '1', events: [applied(live)]});
    env.CONDITIONAL_WALKING_LIVE_ENABLED = 'false';
    await assert.rejects(updateConditional(env, crypto.randomUUID(), live.plan_id, 1, {label: 'Gate closed'}), /context_output_release_required/);
    const fire = await trigger(live);
    await assert.rejects(ingestConditionalReports(env, DEVICE, {version: '1', events: [fire]}), /context_output_release_required/);
    const canceled = await updateConditional(env, crypto.randomUUID(), live.plan_id, 1, {}, true);
    assert.equal(canceled.canceled, true);
    // An offline historical receipt after cancel produces a canceled tombstone only.
    await ingestConditionalReports(env, DEVICE, {version: '1', events: [fire]});
    assert.equal((env.sqlite.prepare('SELECT canceled FROM alarms').get() as {canceled: number}).canceled, 1);
    assert.equal(count(env, 'alarms'), 1);
    assert.equal(count(env, 'alarm_commands'), 0);
  } finally { env.sqlite.close(); }
});

test('walking activation wins an update race without rearming and cancellation wins an active trigger race', async () => {
  const env = environment();
  try {
    const db = env.ALARM_DB as unknown as {batch: (statements: Array<{run(): unknown}>) => Promise<unknown[]>}, batch = db.batch.bind(db);
    const plan = await createWalkingAlarm(env, crypto.randomUUID(), {label: 'Walk', timezone: 'UTC', urgency: 'high'});
    await ingestConditionalReports(env, DEVICE, {version: '1', events: [applied(plan)]});
    const fire = await trigger(plan);
    let inject = true;
    db.batch = async statements => {
      if (inject) { inject = false; await ingestConditionalReports(env, DEVICE, {version: '1', events: [fire]}); }
      return batch(statements);
    };
    await assert.rejects(updateConditional(env, crypto.randomUUID(), plan.plan_id, 1, {label: 'Too late'}));
    assert.equal((await getConditional(env, plan.plan_id)).consumed, true);
    assert.equal((await getConditional(env, plan.plan_id)).desired_revision, 1);
    db.batch = batch;
    const cancelRequest = crypto.randomUUID();
    const cancel = await updateConditional(env, cancelRequest, plan.plan_id, 1, {}, true);
    assert.equal(cancel.canceled, true);
    const retryCancel = await updateConditional(env, cancelRequest, plan.plan_id, 1, {}, true);
    assert.equal(retryCancel.duplicate, true);
    assert.equal((env.sqlite.prepare('SELECT revision,canceled FROM alarms').get() as {revision: number}).revision, 2);

    const second = await createWalkingAlarm(env, crypto.randomUUID(), {label: 'Walk later', timezone: 'UTC'});
    await ingestConditionalReports(env, DEVICE, {version: '1', events: [applied(second)]});
    const late = await trigger(second);
    inject = true;
    db.batch = async statements => {
      if (inject) { inject = false; await updateConditional(env, crypto.randomUUID(), second.plan_id, 1, {}, true); }
      return batch(statements);
    };
    await ingestConditionalReports(env, DEVICE, {version: '1', events: [late]});
    const tombstone = env.sqlite.prepare('SELECT revision,canceled FROM alarms WHERE alarm_id=?').get(late.payload.activation_id);
    assert.deepEqual({...tombstone}, {revision: 2, canceled: 1});
    assert.equal(count(env, 'alarms'), 2);
    assert.equal((env.sqlite.prepare("SELECT count(*) AS n FROM alarm_commands WHERE command_type='schedule'").get() as {n: number}).n, 1);
  } finally { env.sqlite.close(); }
});

test('health and status expose exact walking and general flags independently of phone readiness', async () => {
  const env = environment(), session = await connected(env, [READ_SCOPE]);
  try {
    for (const [general, walking] of [[undefined, undefined], ['false', 'true'], ['true', 'false'], ['true', 'true']] as const) {
      env.CONDITIONAL_LIVE_ENABLED = general; env.CONDITIONAL_WALKING_LIVE_ENABLED = walking;
      const expected = {general_live_enabled: general === 'true', walking_live_enabled: walking === 'true', place_live_enabled: false};
      const publicHealth = await healthResponse(env).json() as Obj;
      assert.deepEqual(publicHealth.conditional_capabilities, expected);
      assert.deepEqual((await getProjectStatus(env)).worker.conditional_capabilities, expected);
      const remote = await session.client.callTool({name: 'alarm_health', arguments: {}});
      assert.deepEqual((remote.structuredContent as Obj).conditional_capabilities, expected);
      assert.equal((remote.structuredContent as Obj).device_health, null);
      assert.doesNotMatch(JSON.stringify(expected), /label|notes|device_id/);
    }
  } finally { await session.close(); env.sqlite.close(); }
});

test('walking dispatch retries advance the existing canonical alarm once without rearming consumed plan', async () => {
  const env = environment();
  try {
    const plan = await createWalkingAlarm(env, crypto.randomUUID(), {label: 'Walk', timezone: 'UTC', urgency: 'low'});
    const fire = await trigger(plan);
    await ingestConditionalReports(env, DEVICE, {version: '1', events: [applied(plan), fire]});
    const activation_id = await conditionalActivationId(plan.plan_id), fire_at = new Date(Date.now() + 30_000).toISOString();
    const retry = report(plan, 3, 'delivery', {activation_id, alarm_revision: 2, fire_at, state: 'rescheduled', reason: 'dispatch_retry'});
    await ingestConditionalReports(env, DEVICE, {version: '1', events: [retry]});
    await ingestConditionalReports(env, DEVICE, {version: '1', events: [retry]});
    assert.equal(count(env, 'alarms'), 1); assert.equal(count(env, 'conditional_activations'), 1);
    assert.deepEqual({...env.sqlite.prepare('SELECT revision,fire_at,alert_policy FROM alarms').get()}, {revision: 2, fire_at, alert_policy: 'gentle'});
    assert.equal((await getConditional(env, plan.plan_id)).consumed, true);
    env.sqlite.prepare("INSERT INTO alarm_history(alarm_id,revision,state,observed_at,detail) VALUES(?,2,'armed',?,'device observation')").run(activation_id, new Date().toISOString());
    await ingestConditionalReports(env, DEVICE, {version: '1', events: [report(plan, 4, 'delivery', {activation_id, alarm_revision: 3, fire_at: new Date(Date.now() + 40_000).toISOString(), state: 'rescheduled', reason: 'dispatch_retry'})]});
    assert.equal((env.sqlite.prepare('SELECT revision FROM alarms').get() as {revision: number}).revision, 2);
  } finally { env.sqlite.close(); }
});
