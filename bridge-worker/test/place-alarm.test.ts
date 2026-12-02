import assert from 'node:assert/strict';
import test from 'node:test';
import {Client} from '@modelcontextprotocol/sdk/client/index.js';
import {InMemoryTransport} from '@modelcontextprotocol/sdk/inMemory.js';
import {conditionalCapabilities, conditionalLiveAllowed} from '../src/conditional-release.ts';
import {conditionalActivationId, conditionalDesired, configurePlace, createConditional, getConditional, ingestConditionalReports, updateConditional, validateConditionalDefinition} from '../src/conditional.ts';
import {healthResponse} from '../src/config.ts';
import {getProjectStatus} from '../src/project-status.ts';
import {createServer} from '../src/mcp.ts';
import {READ_SCOPE, WRITE_SCOPE} from '../src/constants.ts';
import {sqliteEnv} from './sqlite-d1.ts';

const DEVICE = '00000000-0000-4000-8000-000000000001';
const HOUSE = '00000000-0000-4000-8000-000000000002';
const CABIN = '00000000-0000-4000-8000-000000000003';
const OTHER = '00000000-0000-4000-8000-000000000004';
type Obj = Record<string, unknown>;
type Plan = {plan_id: string; grant_id: string; definition_json: string; definition_hash: string; desired_revision: number};
function definition(kind = 'place_exit', place = 'house', mode = 'live') {
  return {schema: 'conditional_plan.v1', label: 'Boundary reminder', timezone: 'UTC', mode, delivery: {urgency: 'no_urgency'},
    stages: [{stage_id: 'cross', condition: {kind, place}, windows: {kind: 'always'}}]};
}
function phoneHealth(env: ReturnType<typeof sqliteEnv>, metadata: Obj = {context_place_crossing_supported: true}, age = 0, device = DEVICE) {
  const observed = new Date(Date.now() - age).toISOString();
  env.sqlite.prepare('INSERT INTO health_reports(key_id,report_json,observed_at) VALUES(?,?,?) ON CONFLICT(key_id) DO UPDATE SET report_json=excluded.report_json,observed_at=excluded.observed_at')
    .run(device, JSON.stringify({version: '1', observed_at: observed, ...metadata}), observed);
}
const geometry = (id = HOUSE, alias = 'house', calibrated = true) => ({place_id: id, alias, category: 'property',
  center: {latitude: 40, longitude: -70}, radius_m: 200, calibration_status: calibrated ? 'calibrated' : 'uncalibrated'});
async function environment(calibrated = true) {
  const env = sqliteEnv();
  env.CONDITIONAL_LIVE_ENABLED = 'false'; env.CONDITIONAL_WALKING_LIVE_ENABLED = 'false'; env.CONDITIONAL_PLACE_LIVE_IDS = `${HOUSE}, ${CABIN}`;
  env.sqlite.prepare('INSERT INTO devices(key_id,secret_b64,created_at) VALUES(?,?,?)').run(DEVICE, '', Math.floor(Date.now() / 1000));
  await configurePlace(env, crypto.randomUUID(), geometry(HOUSE, 'house', calibrated));
  await configurePlace(env, crypto.randomUUID(), geometry(CABIN, 'cabin', calibrated));
  await configurePlace(env, crypto.randomUUID(), geometry(OTHER, 'other', calibrated));
  phoneHealth(env);
  return env;
}
function report(plan: Plan, sequence: number, kind: string, payload: Obj) {
  return {plan_id: plan.plan_id, grant_id: plan.grant_id, device_sequence: sequence, revision: plan.desired_revision,
    definition_hash: plan.definition_hash, observed_at: new Date().toISOString(), kind, payload};
}
function applied(plan: Plan) {return report(plan, 1, 'applied', {canceled: false, mode: JSON.parse(plan.definition_json).mode});}
async function trigger(plan: Plan) {
  const def = JSON.parse(plan.definition_json), now = Date.now();
  return report(plan, 2, 'trigger', {activation_id: await conditionalActivationId(plan.plan_id), stage_id: 'cross', occurrence_id: 'boundary-1',
    qualified_at: new Date(now).toISOString(), fire_at: new Date(now + 60_000).toISOString(), alarm_revision: 1, mode: def.mode});
}
const count = (env: ReturnType<typeof sqliteEnv>, table: string) => env.sqlite.prepare(`SELECT COUNT(*) AS n FROM ${table}`).get()!.n;

test('place_exit has a strict any-travel-mode condition contract and no already-inside intent', () => {
  assert.deepEqual((validateConditionalDefinition(definition()).stages as Array<{condition: unknown}>)[0]!.condition, {kind: 'place_exit', place: 'house'});
  for (const condition of [{kind: 'place_exit'}, {kind: 'place_exit', place: ''}]) {
    assert.throws(() => validateConditionalDefinition({...definition(), stages: [{...definition().stages[0], condition}]}), /invalid_text/);
  }
  for (const key of ['allow_already_inside', 'activity', 'travel_role', 'property']) {
    assert.throws(() => validateConditionalDefinition({...definition(), stages: [{...definition().stages[0], condition: {kind: 'place_exit', place: 'house', [key]: false}}]}), /unknown_field/);
  }
});

test('place allowlist is closed by default or any malformed entry and requires an exact immutable pin', async () => {
  const env = await environment();
  try {
    const pinned = {...definition(), stages: [{...definition().stages[0]!, condition: {kind: 'place_exit', place: HOUSE, place_revision: 1}}]};
    for (const value of [undefined, '', ' ', 'house', `${HOUSE},`, `,${HOUSE}`, `${HOUSE},invalid`, `${HOUSE} ${CABIN}`, '00000000-0000-0000-0000-000000000000']) {
      env.CONDITIONAL_PLACE_LIVE_IDS = value;
      assert.equal(conditionalCapabilities(env).place_live_enabled, false);
      assert.equal(conditionalLiveAllowed(env, pinned), false);
      await assert.rejects(createConditional(env, crypto.randomUUID(), definition(), DEVICE), /context_output_release_required/);
    }
    env.CONDITIONAL_PLACE_LIVE_IDS = ` ${HOUSE},${CABIN.toUpperCase()} `;
    assert.equal(conditionalLiveAllowed(env, pinned), true);
    for (const condition of [{kind: 'place_exit', place: HOUSE}, {kind: 'place_exit', place: HOUSE, place_revision: 0},
      {kind: 'place_exit', place: 'house', place_revision: 1}, {kind: 'place_exit', place: OTHER, place_revision: 1}]) {
      assert.equal(conditionalLiveAllowed(env, {...pinned, stages: [{...pinned.stages[0], condition}]}), false);
    }
    assert.equal(count(env, 'conditional_plans'), 0); assert.equal(count(env, 'alarms'), 0);
  } finally {env.sqlite.close();}
});

test('new live place crossings require fresh exact support from their designated phone; dry runs and cancellation remain available', async () => {
  const env = await environment();
  try {
    const baseline = Number(count(env, 'conditional_commands'));
    for (const metadata of [{}, {context_place_crossing_supported: false}, {context_place_crossing_supported: 'true'},
      {context_place_crossing_supported: true, context_private_location: 'private'}, {context_place_crossing_supported: true, context_place_output_enabled: 'true'}]) {
      phoneHealth(env, metadata);
      for (const kind of ['place_enter', 'place_exit']) await assert.rejects(createConditional(env, crypto.randomUUID(), definition(kind), DEVICE), /device_update_required/);
    }
    for (const age of [-5 * 60_000 - 1000]) {
      phoneHealth(env, {context_place_crossing_supported: true}, age);
      await assert.rejects(createConditional(env, crypto.randomUUID(), definition(), DEVICE), /device_capability_unknown_sync_required/);
    }
    const otherDevice = crypto.randomUUID();
    env.sqlite.prepare('INSERT INTO devices(key_id,secret_b64,created_at) VALUES(?,?,?)').run(otherDevice, '', 1);
    phoneHealth(env, {}, 0); phoneHealth(env, {context_place_crossing_supported: true}, 0, otherDevice);
    await assert.rejects(createConditional(env, crypto.randomUUID(), definition(), DEVICE), /device_update_required/);
    assert.equal(count(env, 'conditional_plans'), 0); assert.equal(count(env, 'conditional_commands'), baseline);
    const dry = await createConditional(env, crypto.randomUUID(), definition('place_exit', 'house', 'dry_run'), DEVICE);
    await assert.rejects(updateConditional(env, crypto.randomUUID(), dry.plan_id, 1, {mode: 'live'}), /device_update_required/);
    phoneHealth(env, {context_place_crossing_supported: true, context_place_output_enabled: false});
    const live = await updateConditional(env, crypto.randomUUID(), dry.plan_id, 1, {mode: 'live'});
    phoneHealth(env, {});
    await assert.rejects(updateConditional(env, crypto.randomUUID(), live.plan_id, 2, {label: 'New definition'}), /device_update_required/);
    assert.equal((await updateConditional(env, crypto.randomUUID(), live.plan_id, 2, {}, true)).canceled, true);
    assert.equal(count(env, 'alarms'), 0);
  } finally {env.sqlite.close();}
});

test('live enter/exit retains calibration boundary while dry runs preserve uncalibrated saved geometry', async () => {
  const env = await environment(false);
  try {
    for (const kind of ['place_enter', 'place_exit']) {
      await assert.rejects(createConditional(env, crypto.randomUUID(), definition(kind), DEVICE), /place_calibration_required/);
      const dry = await createConditional(env, crypto.randomUUID(), definition(kind, 'house', 'dry_run'), DEVICE);
      await assert.rejects(updateConditional(env, crypto.randomUUID(), dry.plan_id, 1, {mode: 'live'}), /place_calibration_required/);
    }
    assert.equal(count(env, 'conditional_plans'), 2); assert.equal(count(env, 'alarms'), 0);
  } finally {env.sqlite.close();}
});

test('allowlisted House/Cabin enter and exit pin versions, preserve delivery and replay without new output or readiness', async () => {
  const env = await environment();
  try {
    for (const [kind, alias, id, urgency, policy] of [['place_enter', 'house', HOUSE, 'high', 'urgent'], ['place_exit', 'house', HOUSE, 'low', 'gentle'],
      ['place_enter', 'cabin', CABIN, 'no_urgency', 'vibrate'], ['place_exit', 'cabin', CABIN, 'no_urgency', 'vibrate']] as const) {
      phoneHealth(env); env.CONDITIONAL_PLACE_LIVE_IDS = `${HOUSE},${CABIN}`;
      const request = crypto.randomUUID(), def = {...definition(kind, alias), delivery: {urgency}};
      const plan = await createConditional(env, request, def, DEVICE);
      assert.deepEqual(JSON.parse(plan.definition_json).stages[0].condition, {kind, place: id, place_revision: 1});
      const desired = await conditionalDesired(env, DEVICE);
      assert.ok(desired.places.some(place => place.place_id === id && place.revision === 1));
      const editRequest = crypto.randomUUID(), edited = await updateConditional(env, editRequest, plan.plan_id, 1, {label: 'Still waiting'});
      assert.deepEqual(JSON.parse(edited.definition_json).stages, JSON.parse(plan.definition_json).stages);
      phoneHealth(env, {}, 60 * 60_000);
      // Already-issued phone journals must work offline, independent of current health freshness.
      const fire = await trigger(edited);
      await ingestConditionalReports(env, DEVICE, {version: '1', events: [applied(edited), fire]});
      env.CONDITIONAL_PLACE_LIVE_IDS = '';
      await ingestConditionalReports(env, DEVICE, {version: '1', events: [fire]});
      assert.equal((await createConditional(env, request, def, DEVICE)).duplicate, true);
      assert.equal((await updateConditional(env, editRequest, plan.plan_id, 1, {label: 'Still waiting'})).duplicate, true);
      assert.deepEqual({...env.sqlite.prepare('SELECT revision,canceled,alert_policy FROM alarms WHERE alarm_id=?').get(fire.payload.activation_id)}, {revision: 1, canceled: 0, alert_policy: policy});
      assert.equal((await getConditional(env, plan.plan_id)).consumed, true);
      const canceled = await updateConditional(env, crypto.randomUUID(), plan.plan_id, 2, {}, true);
      assert.equal(canceled.desired_revision, 3);
      assert.deepEqual({...env.sqlite.prepare('SELECT revision,canceled FROM alarms WHERE alarm_id=?').get(fire.payload.activation_id)}, {revision: 2, canceled: 1});
    }
    assert.equal(count(env, 'alarms'), 4); assert.equal(count(env, 'conditional_activations'), 4);
    assert.equal(env.CONDITIONAL_LIVE_ENABLED, 'false'); assert.equal(env.CONDITIONAL_WALKING_LIVE_ENABLED, 'false');
  } finally {env.sqlite.close();}
});

test('place gate blocks compound, already-inside, unlisted plans on create/update/trigger; gate closure permits cancellation tombstones', async () => {
  const env = await environment();
  try {
    const simple = definition().stages[0]!, expires_at = new Date(Date.now() + 60_000).toISOString();
    const base = await createConditional(env, crypto.randomUUID(), definition(), DEVICE);
    const variants = [
      [{...simple, condition: {kind: 'place_enter', place: 'house', allow_already_inside: true}}],
      [{...simple, condition: {kind: 'place_and_walking', place: 'house', activity: 'WALKING'}}],
      [{...simple, condition: {kind: 'property_departure_vehicle', property: 'house'}}],
      [{...simple, condition: {kind: 'place_exit', place: 'other'}}],
                  [{...simple, expires_at}, {...simple, stage_id: 'another'}],
    ];
    for (const stages of variants) {
      await assert.rejects(createConditional(env, crypto.randomUUID(), {...definition(), stages}, DEVICE), /context_output_release_required/);
      await assert.rejects(updateConditional(env, crypto.randomUUID(), base.plan_id, 1, {stages}), /context_output_release_required/);
      env.CONDITIONAL_LIVE_ENABLED = 'true';
      const broad = await createConditional(env, crypto.randomUUID(), {...definition(), stages}, DEVICE);
      env.CONDITIONAL_LIVE_ENABLED = 'false';
      await ingestConditionalReports(env, DEVICE, {version: '1', events: [applied(broad)]});
      await assert.rejects(ingestConditionalReports(env, DEVICE, {version: '1', events: [await trigger(broad)]}), /context_output_release_required/);
      assert.equal((await getConditional(env, broad.plan_id)).consumed, false);
    }
    await ingestConditionalReports(env, DEVICE, {version: '1', events: [applied(base)]});
    env.CONDITIONAL_PLACE_LIVE_IDS = '';
    await assert.rejects(updateConditional(env, crypto.randomUUID(), base.plan_id, 1, {label: 'Closed'}), /context_output_release_required/);
    const fire = await trigger(base);
    await assert.rejects(ingestConditionalReports(env, DEVICE, {version: '1', events: [fire]}), /context_output_release_required/);
    await updateConditional(env, crypto.randomUUID(), base.plan_id, 1, {}, true);
    await ingestConditionalReports(env, DEVICE, {version: '1', events: [fire]});
    assert.deepEqual({...env.sqlite.prepare('SELECT revision,canceled FROM alarms').get()}, {revision: 2, canceled: 1});
    assert.equal(count(env, 'alarm_commands'), 0);
    const allowedEnter = {...definition('place_enter'), stages: [{...simple, condition: {kind: 'place_enter', place: 'house', allow_already_inside: false}}]};
    env.CONDITIONAL_PLACE_LIVE_IDS = HOUSE;
    assert.ok(await createConditional(env, crypto.randomUUID(), allowedEnter, DEVICE));
  } finally {env.sqlite.close();}
});

test('generic MCP tool creates both crossings; public health and owner status expose only place gate boolean', async () => {
  const env = await environment(), server = createServer(env, {scopes: new Set([READ_SCOPE, WRITE_SCOPE])});
  const client = new Client({name: 'place-alarm-test', version: '1'}, {capabilities: {}});
  const [a, b] = InMemoryTransport.createLinkedPair();
  await Promise.all([server.connect(b), client.connect(a)]);
  try {
    for (const kind of ['place_enter', 'place_exit']) {
      const response = await client.callTool({name: 'create_conditional_reminder', arguments: {request_id: crypto.randomUUID(), definition: definition(kind), device_id: DEVICE}});
      assert.notEqual(response.isError, true);
      assert.equal(JSON.parse((response.structuredContent as Plan).definition_json).stages[0].condition.kind, kind);
    }
    const tools = await client.listTools();
    assert.match(tools.tools.find(tool => tool.name === 'create_conditional_reminder')!.description!, /place_enter.*place_exit.*including walking/);
    for (const allowlist of [undefined, '', HOUSE, `${HOUSE},bad`]) {
      env.CONDITIONAL_PLACE_LIVE_IDS = allowlist;
      const expected = {general_live_enabled: false, walking_live_enabled: false, place_live_enabled: allowlist === HOUSE};
      const health = await healthResponse(env).json() as Obj;
      assert.deepEqual(health.conditional_capabilities, expected);
      assert.doesNotMatch(JSON.stringify(health), new RegExp(`${HOUSE}|${CABIN}|house|cabin|PLACE_LIVE_IDS`));
      assert.deepEqual((await getProjectStatus(env)).worker.conditional_capabilities, expected);
      const remote = await client.callTool({name: 'alarm_health', arguments: {}});
      assert.deepEqual((remote.structuredContent as Obj).conditional_capabilities, expected);
    }
  } finally {await client.close(); await server.close(); env.sqlite.close();}
});

test('place revision downgrade blocks active live commits while retaining immutable calibrated history and canceled offline receipts', async () => {
  const env = await environment();
  try {
    const historical = await createConditional(env, crypto.randomUUID(), definition('place_enter'), DEVICE);
    const waiting = await createConditional(env, crypto.randomUUID(), definition(), DEVICE);
    await ingestConditionalReports(env, DEVICE, {version: '1', events: [applied(historical)]});
    await configurePlace(env, crypto.randomUUID(), geometry(HOUSE, 'house', false), 1);
    const latest = await getConditional(env, waiting.plan_id);
    assert.equal(latest.desired_revision, 2);
    assert.deepEqual(JSON.parse(latest.definition_json).stages[0].condition, {kind: 'place_exit', place: HOUSE, place_revision: 2});
    const desired = await conditionalDesired(env, DEVICE);
    assert.ok(desired.places.some(place => place.place_id === HOUSE && place.revision === 1 && place.calibration_status === 'calibrated'));
    assert.ok(desired.places.some(place => place.place_id === HOUSE && place.revision === 2 && place.calibration_status === 'uncalibrated'));
    await ingestConditionalReports(env, DEVICE, {version: '1', events: [applied(latest)]});
    await assert.rejects(ingestConditionalReports(env, DEVICE, {version: '1', events: [await trigger(latest)]}), /place_calibration_required/);
    assert.equal((await getConditional(env, waiting.plan_id)).consumed, false);
    assert.equal(count(env, 'alarms'), 0);
    await ingestConditionalReports(env, DEVICE, {version: '1', events: [await trigger(historical)]});
    assert.deepEqual({...env.sqlite.prepare('SELECT revision,canceled FROM alarms').get()}, {revision: 2, canceled: 1});
    await configurePlace(env, crypto.randomUUID(), geometry(), 2);
    const recalibrated = await getConditional(env, waiting.plan_id);
    assert.equal(recalibrated.desired_revision, 3);
    await ingestConditionalReports(env, DEVICE, {version: '1', events: [report(recalibrated, 2, 'applied', {canceled: false, mode: 'live'}), {...await trigger(recalibrated), device_sequence: 3}]});
    assert.equal((await getConditional(env, waiting.plan_id)).consumed, true);
    assert.equal(count(env, 'alarms'), 2); assert.equal(count(env, 'alarm_commands'), 1);
  } finally {env.sqlite.close();}
});

test('stale supported health permits queued crossings, while new windows require explicit phone support', async()=>{
  const env=await environment();
  try {
    phoneHealth(env,{context_place_crossing_supported:true},24*3600_000);
    const d=definition('place_enter','cabin');const request=crypto.randomUUID();
    const p=await createConditional(env,request,d,DEVICE);
    assert.equal((await getConditional(env,p.plan_id)).status.state,'pending_synchronization');
    assert.equal((await getConditional(env,p.plan_id)).status.observation_stale,true);
    assert.equal((await createConditional(env,request,d,DEVICE)).duplicate,true);
    const timed={...d,stages:[{...d.stages[0],windows:{kind:'once',date:'2026-11-30',start:'06:00',end:'12:00'}}]};
    await assert.rejects(createConditional(env,crypto.randomUUID(),timed,DEVICE),/device_place_windows_update_required/);
    phoneHealth(env,{context_place_crossing_supported:true,context_place_windows_supported:true},24*3600_000);
    await createConditional(env,crypto.randomUUID(),timed,DEVICE);
  } finally {env.sqlite.close();}
});

test('MCP exposes nested schema and accepts all five place/window/delivery cases with safe replay and cancellation',async()=>{
  const env=await environment();phoneHealth(env,{context_place_crossing_supported:true,context_place_windows_supported:true});
  const server=createServer(env,{scopes:new Set([READ_SCOPE,WRITE_SCOPE])});
  const client=new Client({name:'place-window-tests',version:'1'});
  const [a,b]=InMemoryTransport.createLinkedPair();await server.connect(a);await client.connect(b);
  try {
    const schema=(await client.listTools()).tools.find(t=>t.name==='create_conditional_reminder')!.inputSchema;
    for(const field of ['place_revision','allow_already_inside','start_offset','max_occurrences','recurring','calendar_only'])assert.ok(JSON.stringify(schema).includes(field));
    const cases=[
      ['place_enter','cabin',{kind:'always'},'no_urgency'],
      ['place_enter','house',{kind:'once',date:'2026-11-30',start:'06:00',end:'12:00'},'no_urgency'],
      ['place_exit','house',{kind:'always'},'high'],
      ['place_exit','cabin',{kind:'once',date:'2026-11-30',start:'13:00',end:'17:00'},'no_urgency'],
      ['place_enter','house',{kind:'recurring',start_date:'2026-11-30',start:'06:00',end:'12:00',recurrence:{kind:'daily'}},'no_urgency'],
    ] as const;
    for(const [kind,place,windows,urgency] of cases){
      const args={request_id:crypto.randomUUID(),definition:{...definition(kind,place),label:'DISPOSABLE acceptance',delivery:{urgency},stages:[{stage_id:'cross',condition:{kind,place,place_revision:1},windows}]}};
      const result=await client.callTool({name:'create_conditional_reminder',arguments:args});assert.notEqual(result.isError,true,JSON.stringify(result));
      const p=result.structuredContent as unknown as Plan;
      assert.equal((await getConditional(env,p.plan_id)).pending_phone_apply,true);
      await ingestConditionalReports(env,DEVICE,{version:'1',events:[applied(p)]});
      assert.equal((await getConditional(env,p.plan_id)).pending_phone_apply,false);
      const replay=await client.callTool({name:'create_conditional_reminder',arguments:args});assert.equal(replay.structuredContent?.duplicate,true);
      const canceled=await updateConditional(env,crypto.randomUUID(),p.plan_id,1,{},true);
      await ingestConditionalReports(env,DEVICE,{version:'1',events:[report(canceled,2,'applied',{canceled:true,mode:'live'})]});
      assert.equal((await getConditional(env,p.plan_id)).status.state,'canceled');
    }
    assert.equal(count(env,'alarms'),0);
    await assert.rejects(createConditional(env,crypto.randomUUID(),{...definition(),stages:[{...definition().stages[0],condition:{kind:'place_exit',place:HOUSE,place_revision:99}}]},DEVICE),/place_revision_conflict/);
  }finally{await client.close();await server.close();env.sqlite.close();}
});


test('status reads the journal envelope and never calls expiry or waiting a trigger',async()=>{
 const env=await environment();
 try {
  const p=await createConditional(env,crypto.randomUUID(),definition(),DEVICE);
  await ingestConditionalReports(env,DEVICE,{version:'1',events:[applied(p)]});
  let sequence=1;
  for(const [state,expected] of [['wait_window','waiting_window'],['eligible','sensing_unverified'],['unavailable','unavailable'],['exhausted','expired']]){
   await ingestConditionalReports(env,DEVICE,{version:'1',events:[report(p,++sequence,'stage',{stage_ordinal:state==='exhausted'?1:0,state})]});
   assert.equal((await getConditional(env,p.plan_id)).status.state,expected);
  }
 }finally{env.sqlite.close();}
});
