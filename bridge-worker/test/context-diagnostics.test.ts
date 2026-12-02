import assert from "node:assert/strict";
import test from "node:test";
import {Client} from "@modelcontextprotocol/sdk/client/index.js";
import {InMemoryTransport} from "@modelcontextprotocol/sdk/inMemory.js";
import {createServer} from "../src/mcp.ts";
import {MAX_DEVICE_BODY_BYTES, READ_SCOPE} from "../src/constants.ts";
import {createConditional} from "../src/conditional.ts";
import {deviceRoute} from "../src/device.ts";
import {getProjectStatus} from "../src/project-status.ts";
import {contextDiagnosticsProjection, validContextDiagnostics, type ContextDiagnosticSnapshot, type ContextStepSensing} from "../src/context-diagnostics.ts";
import {sqliteEnv} from "./sqlite-d1.ts";

const OBSERVED = "2026-10-09T12:00:00.000Z";
const encoder = new TextEncoder();
const hex = (value: ArrayBuffer) => Array.from(new Uint8Array(value), byte => byte.toString(16).padStart(2, "0")).join("");

function snapshot(planId = crypto.randomUUID()): ContextDiagnosticSnapshot {
  return {plan_id: planId, state: "ELIGIBLE", sensing_enabled: true, activity_permission: true, location_permission: false,
    registration_generation: 2, transition_registration: "registered", raw_registration: "registered", raw_interval_ms: 15000,
    last_activity: "WALKING", confidence: 87, last_observed_at: OBSERVED, last_transition: "WALKING_ENTER", transitions_received: 1,
    raw_received: 3, evidence_admitted: 3, evidence_rejected: 1, last_rejection: "duplicate", progress_seconds: 45,
    decision: "walking_longer", verification_until: "2026-10-09T12:02:00Z", retry_at: null};
}

const fields = (rows: unknown[], total = rows.length) => ({context_diagnostics: rows, context_diagnostics_total: total, context_diagnostics_truncated: total > rows.length});
const health = (extra: Record<string, unknown> = {}) => ({version: "1", observed_at: OBSERVED, app_version_name: "1.9.0", ...extra});
function stepSensing(): ContextStepSensing {
  return {available: true, wake_up: false, registration: 'registered', service: 'running', events_received: 3,
    rejected_events: 1, last_observed_at: OBSERVED, last_rejection: 'duplicate'};
}
function testSummary():Record<string,unknown> {
  return {state:"expired",started_at:OBSERVED,ended_at:OBSERVED,raw_received:12,transitions_received:0,
    evidence_admitted:11,evidence_rejected:1,last_rejection:"duplicate",progress_seconds:30,decision:"walking_longer",
    raw_registration:"registered",transition_registration:"registered",registration_generation:9,
    verification_until:OBSERVED,service:"running",activity_permission:true,
    observations:Array.from({length:8},()=>({activity:"WALKING",confidence:80,observed_at:OBSERVED,delay_ms:90000,
      transition:null,walking:80,on_foot:90,still:10}))};
}

async function paired(env: ReturnType<typeof sqliteEnv>) {
  const keyId = crypto.randomUUID();
  const secret = crypto.getRandomValues(new Uint8Array(32));
  await env.ALARM_DB.prepare("INSERT INTO devices(key_id,secret_b64,created_at) VALUES(?,?,?)")
    .bind(keyId, btoa(String.fromCharCode(...secret)), Math.floor(Date.now() / 1000)).run();
  return {keyId, secret};
}

async function post(env: ReturnType<typeof sqliteEnv>, device: Awaited<ReturnType<typeof paired>>, payload: unknown) {
  const body = JSON.stringify(payload), timestamp = Math.floor(Date.now() / 1000).toString(), nonce = crypto.randomUUID();
  const canonical = ["alarm-auth-v1", "POST", "/v1/device/health", device.keyId, timestamp, nonce, hex(await crypto.subtle.digest("SHA-256", encoder.encode(body)))].join("\n");
  const key = await crypto.subtle.importKey("raw", Uint8Array.from(device.secret).buffer, {name: "HMAC", hash: "SHA-256"}, false, ["sign"]);
  const signature = hex(await crypto.subtle.sign("HMAC", key, encoder.encode(canonical)));
  return deviceRoute(new Request("https://example.test/v1/device/health", {method: "POST", body, headers: {
    "X-Alarm-Auth-Version": "1", "X-Alarm-Key-Id": device.keyId, "X-Alarm-Timestamp": timestamp, "X-Alarm-Nonce": nonce, "X-Alarm-Signature": signature,
  }}), env);
}

async function plan(env: ReturnType<typeof sqliteEnv>, keyId: string) {
  return createConditional(env, crypto.randomUUID(), {schema: "conditional_plan.v1", label: "Private walking label", timezone: "UTC", mode: "dry_run",
    stages: [{stage_id: "walk", windows: {kind: "always"}, condition: {kind: "sustained_activity", activity: "WALKING"}}]}, keyId);
}

async function alarmHealth(env: ReturnType<typeof sqliteEnv>) {
  const server = createServer(env, {scopes: new Set([READ_SCOPE])});
  const client = new Client({name: "context-health-test", version: "1.0.0"}, {capabilities: {}});
  const [a, b] = InMemoryTransport.createLinkedPair();
  await Promise.all([server.connect(b), client.connect(a)]);
  try { return (await client.callTool({name: "alarm_health", arguments: {}})).structuredContent as {device_health: Record<string, unknown>}; }
  finally { await client.close(); await server.close(); }
}

test("legacy device health remains accepted without context diagnostics", async () => {
  const env = sqliteEnv();
  try {
    const device = await paired(env);
    assert.equal((await post(env, device, health()))?.status, 200);
    assert.deepEqual(contextDiagnosticsProjection(health()), {});
    for (const surface of [(await getProjectStatus(env)).phone, (await alarmHealth(env)).device_health]) {
      for (const key of ['context_diagnostics', 'context_first_walking_supported', 'context_place_crossing_supported', 'context_place_output_enabled', 'context_step_sensing']) assert.equal(Object.hasOwn(surface, key), false);
    }
  } finally { env.sqlite.close(); }
});

test('first walking capability, independent bounded step status and per-plan mode survive authenticated ingestion and both owner projections', async () => {
  const env = sqliteEnv();
  try {
    const device = await paired(env), created = await plan(env, device.keyId);
    for (const metadata of [
      {context_first_walking_supported: true}, {context_first_walking_supported: false},
      {context_place_crossing_supported: true, context_place_output_enabled: false},
      {context_place_crossing_supported: false, context_place_output_enabled: true}, {context_step_sensing: stepSensing()},
      {context_step_sensing: {...stepSensing(), available: false, wake_up: null, registration: 'off', service: 'off', events_received: 0, rejected_events: 0, last_observed_at: null, last_rejection: null}},
    ]) {
      assert.equal((await post(env, device, health(metadata)))?.status, 200);
      assert.deepEqual(contextDiagnosticsProjection(health(metadata)), metadata);
      for (const surface of [(await getProjectStatus(env)).phone, (await alarmHealth(env)).device_health]) {
        for (const key of ['context_first_walking_supported', 'context_place_crossing_supported', 'context_place_output_enabled', 'context_step_sensing']) {
          assert.equal(Object.hasOwn(surface, key), Object.hasOwn(metadata, key));
          if (Object.hasOwn(metadata, key)) assert.deepEqual(surface[key as keyof typeof surface], metadata[key as keyof typeof metadata]);
        }
      }
    }
    for (const progress_steps of [0, 1, 2, 3]) {
      const row: ContextDiagnosticSnapshot = {...snapshot(created.plan_id), walking_detection: 'first_detected', progress_steps,
        progress_seconds: 0, decision: progress_steps < 3 ? 'steps_more' : 'ready'};
      const metadata = {context_first_walking_supported: true, context_step_sensing: stepSensing(), ...fields([row])};
      assert.equal((await post(env, device, health(metadata)))?.status, 200);
      assert.deepEqual((await getProjectStatus(env)).phone.context_diagnostics, [row]);
      assert.deepEqual((await alarmHealth(env)).device_health.context_diagnostics, [row]);
    }
    const legacy = contextDiagnosticsProjection(health(fields([snapshot(created.plan_id)]))).context_diagnostics![0]!;
    assert.equal(Object.hasOwn(legacy, 'walking_detection'), false); assert.equal(Object.hasOwn(legacy, 'progress_steps'), false);
  } finally { env.sqlite.close(); }
});

test('first walking metadata rejects unsupported types, incomplete pairs, sensor identifiers and unrestricted step history', async () => {
  const env = sqliteEnv();
  try {
    const device = await paired(env), created = await plan(env, device.keyId);
    const invalid: Record<string, unknown>[] = [
      ...['context_first_walking_supported', 'context_place_crossing_supported', 'context_place_output_enabled'].flatMap(key =>
        ['true', 1, null, {}, []].map(value => ({[key]: value}))),
      ...[null, {}, [], {...stepSensing(), available: 1}, {...stepSensing(), wake_up: 'true'}, {...stepSensing(), registration: 'running'},
        {...stepSensing(), service: 'registered'}, {...stepSensing(), events_received: -1}, {...stepSensing(), events_received: 1_000_001},
        {...stepSensing(), rejected_events: 1.5}, {...stepSensing(), rejected_events: 1_000_001}, {...stepSensing(), last_observed_at: 'text'},
        {...stepSensing(), last_rejection: 'wrong_stage'}, {...stepSensing(), sensor_name: 'private'}, {...stepSensing(), sensor_id: 1},
        {...stepSensing(), latitude: 41}, {...stepSensing(), notes: 'private'}, {...stepSensing(), history: []},
      ].map(context_step_sensing => ({context_step_sensing})),
    ];
    for (const extra of invalid) {
      const payload = health(extra);
      assert.equal(validContextDiagnostics(payload), false, JSON.stringify(extra));
      assert.deepEqual(contextDiagnosticsProjection(payload), {});
      assert.equal((await post(env, device, payload))?.status, 400);
    }
    const incomplete = {...stepSensing()} as Record<string, unknown>; delete incomplete.wake_up;
    assert.equal(validContextDiagnostics(health({context_step_sensing: incomplete})), false);
    for (const pair of [{walking_detection: 'first_detected'}, {progress_steps: 1}, {walking_detection: 'sustained', progress_steps: 0},
      {walking_detection: null, progress_steps: 0}, {walking_detection: 'first_detected', progress_steps: -1},
      {walking_detection: 'first_detected', progress_steps: 4}, {walking_detection: 'first_detected', progress_steps: 1.5},
      {walking_detection: 'first_detected', progress_steps: '1'}]) {
      const payload = health(fields([{...snapshot(created.plan_id), ...pair}]));
      assert.equal(validContextDiagnostics(payload), false, JSON.stringify(pair));
      assert.deepEqual(contextDiagnosticsProjection(payload), {});
      assert.equal((await post(env, device, payload))?.status, 400);
    }
    assert.equal(env.sqlite.prepare('SELECT COUNT(*) AS n FROM health_reports').get()?.n, 0);
  } finally { env.sqlite.close(); }
});

test("optional output release booleans and fixed release_disabled decision survive authenticated health and projections", async () => {
  const env = sqliteEnv();
  try {
    const device = await paired(env), created = await plan(env, device.keyId), output = {context_output_enabled: false, context_walking_output_enabled: true};
    assert.equal((await post(env, device, health(output)))?.status, 200);
    assert.deepEqual(contextDiagnosticsProjection(health(output)), output);
    assert.equal((await getProjectStatus(env)).phone.context_output_enabled, false);
    assert.equal((await getProjectStatus(env)).phone.context_walking_output_enabled, true);
    assert.equal((await alarmHealth(env)).device_health.context_walking_output_enabled, true);
    let report = health(output);
    for (const decision of ["release_disabled", "alarm_access_missing"]) {
      const row = {...snapshot(created.plan_id), decision};
      report = health({...output, ...fields([row])});
      assert.equal((await post(env, device, report))?.status, 200);
      assert.deepEqual((await getProjectStatus(env)).phone.context_diagnostics, [row]);
    }
    assert.equal((await alarmHealth(env)).device_health.context_output_enabled, false);
    for (const invalid of ["true", 1, null, {}, []]) {
      for (const key of Object.keys(output)) {
        const unsafe = health({...report, [key]: invalid});
        assert.equal(validContextDiagnostics(unsafe), false);
        assert.equal((await post(env, device, unsafe))?.status, 400);
        assert.deepEqual(contextDiagnosticsProjection(unsafe), {});
      }
    }
  } finally { env.sqlite.close(); }
});

test("authenticated context snapshot survives encoding, ingestion, project status and MCP projection", async () => {
  const env = sqliteEnv();
  try {
    const device = await paired(env), created = await plan(env, device.keyId), row = snapshot(created.plan_id);
    const payload = health(fields([row]));
    assert.equal((await post(env, device, payload))?.status, 200);
    const stored = await env.ALARM_DB.prepare("SELECT report_json FROM health_reports WHERE key_id=?").bind(device.keyId).first<{report_json: string}>();
    assert.deepEqual(JSON.parse(stored!.report_json).context_diagnostics, [row]);
    const projected = (await getProjectStatus(env, Date.parse(OBSERVED))).phone;
    assert.deepEqual(projected.context_diagnostics, [row]);
    assert.equal(projected.context_diagnostics_total, 1);
    assert.equal(projected.context_diagnostics_truncated, false);
    const remote = (await alarmHealth(env)).device_health;
    assert.deepEqual(remote.context_diagnostics, [row]);
    assert.equal(remote.context_diagnostics_total, 1);
    assert.equal(remote.context_diagnostics_truncated, false);
    assert.doesNotMatch(JSON.stringify(remote), /Private walking label/);
  } finally { env.sqlite.close(); }
});

test("watch and watchdog metadata survive authenticated ingestion and both owner projections", async () => {
  const env=sqliteEnv();
  try {
    const device=await paired(env),created=await plan(env,device.keyId);
    const row:ContextDiagnosticSnapshot={...snapshot(created.plan_id),raw_interval_ms:120000,
      decision:"no_recent_data",watchdog_restarts:3,next_sensing_check_at:"2026-10-09T12:10:00Z"};
    assert.equal((await post(env,device,health(fields([row]))))?.status,200);
    assert.deepEqual((await getProjectStatus(env)).phone.context_diagnostics,[row]);
    assert.deepEqual((await alarmHealth(env)).device_health.context_diagnostics,[row]);
    const legacy=contextDiagnosticsProjection(health(fields([snapshot(created.plan_id)]))).context_diagnostics![0]!;
    assert.equal(Object.hasOwn(legacy,"watchdog_restarts"),false);
    assert.equal(Object.hasOwn(legacy,"next_sensing_check_at"),false);
  } finally {env.sqlite.close();}
});

test("watchdog telemetry accepts only its complete bounded privacy-safe pair",()=>{
  const base={...snapshot(),raw_interval_ms:120000,watchdog_restarts:0,next_sensing_check_at:null};
  assert.equal(validContextDiagnostics(health(fields([base]))),true);
  for(const change of [{watchdog_restarts:-1},{watchdog_restarts:1_000_001},{watchdog_restarts:1.5},
    {next_sensing_check_at:"private note"},{next_sensing_check_at:22},{latitude:41}, {raw_interval_ms:1000}]) {
    const value=health(fields([{...base,...change}]));
    assert.equal(validContextDiagnostics(value),false);assert.deepEqual(contextDiagnosticsProjection(value),{});
  }
  const partial={...base} as Record<string,unknown>;delete partial.next_sensing_check_at;
  assert.equal(validContextDiagnostics(health(fields([partial]))),false);
});

test("bounded context coverage reports missing snapshots honestly, including empty partial coverage", async () => {
  const env = sqliteEnv();
  try {
    const device = await paired(env), created = await plan(env, device.keyId);
    for (const rows of [[snapshot(created.plan_id)], []]) {
      assert.equal((await post(env, device, health(fields(rows, 3))))?.status, 200);
      const projected = (await getProjectStatus(env)).phone;
      assert.deepEqual(projected.context_diagnostics, rows);
      assert.equal(projected.context_diagnostics_total, 3);
      assert.equal(projected.context_diagnostics_truncated, true);
    }
  } finally { env.sqlite.close(); }
});

test("context ingestion rejects note bodies, locations, credentials and unrestricted history", async () => {
  const env = sqliteEnv();
  try {
    const device = await paired(env), created = await plan(env, device.keyId);
    for (const forbidden of ["title", "notes", "latitude", "longitude", "credentials", "history", "log", "observations"]) {
      const response = await post(env, device, health(fields([{...snapshot(created.plan_id), [forbidden]: "private"}])));
      assert.equal(response?.status, 400, forbidden);
    }
    assert.equal((await post(env, device, health({...fields([]), context_history: [{latitude: 40}]})))?.status, 400);
    assert.equal(env.sqlite.prepare("SELECT COUNT(*) AS n FROM health_reports").get()?.n, 0);
  } finally { env.sqlite.close(); }
});

test("context ingestion rejects malformed classification, registration, timing and counters", async () => {
  const env = sqliteEnv();
  try {
    const device = await paired(env), created = await plan(env, device.keyId);
    const invalid: Record<string, unknown>[] = [
      {plan_id: "not-a-plan-id"}, {state: "WAITING"}, {sensing_enabled: 1}, {activity_permission: null}, {location_permission: "ready"},
      {registration_generation: -1}, {registration_generation: Number.MAX_SAFE_INTEGER + 1}, {transition_registration: "success"}, {raw_registration: null},
      {raw_interval_ms: 5000}, {last_activity: "TILTING"}, {confidence: 101}, {confidence: -1}, {confidence: 87.5},
      {last_observed_at: "12:00"}, {last_transition: "WALKING"}, {raw_received: -1}, {transitions_received: "1"},
      {evidence_admitted: 1.5}, {evidence_rejected: null}, {last_rejection: "coordinates_invalid"}, {progress_seconds: 181}, {decision: "arbitrary message"},
      {verification_until: "not-a-time"}, {retry_at: 0},
    ];
    for (const patch of invalid) assert.equal((await post(env, device, health(fields([{...snapshot(created.plan_id), ...patch}]))))?.status, 400, JSON.stringify(patch));
    for (const malformed of [null, [], "value"]) assert.equal((await post(env, device, malformed))?.status, 400);
  } finally { env.sqlite.close(); }
});

test("context envelope requires consistent total/truncation, unique plan IDs and at most 50 snapshots", () => {
  const row = snapshot();
  for (const invalid of [
    {context_diagnostics: [row]}, {context_diagnostics_total: 1}, {context_diagnostics_truncated: false},
    {...fields([row]), context_diagnostics_total: 0}, {...fields([row]), context_diagnostics_total: 1.5},
    {...fields([row]), context_diagnostics_total: Number.MAX_SAFE_INTEGER + 1}, {...fields([row]), context_diagnostics_truncated: true},
    {...fields([row], 2), context_diagnostics_truncated: false}, fields([row, row]), fields([row, {...row, plan_id: row.plan_id.toUpperCase()}]),
    fields(Array.from({length: 51}, () => snapshot())),
  ]) assert.equal(validContextDiagnostics(invalid), false, JSON.stringify(invalid));
  assert.equal(validContextDiagnostics(fields(Array.from({length: 50}, () => snapshot()))), true);
  assert.equal(validContextDiagnostics(fields([{...row, last_activity: "ON_FOOT"}])) , true);
  assert.equal(validContextDiagnostics(fields([{...row, last_activity: null, confidence: null, last_observed_at: null, last_transition: null, last_rejection: null, verification_until: null, retry_at: null}])) , true);
});

test("paired device cannot report a nonexistent plan or another device's diagnostic snapshot", async () => {
  const env = sqliteEnv();
  try {
    const sender = await paired(env), other = await paired(env), foreign = await plan(env, other.keyId);
    for (const planId of [foreign.plan_id, crypto.randomUUID()]) {
      const response = await post(env, sender, health(fields([snapshot(planId)])));
      assert.equal(response?.status, 400);
      assert.deepEqual(await response!.json(), {error: "invalid_context_diagnostic_owner"});
    }
    assert.equal(env.sqlite.prepare("SELECT COUNT(*) AS n FROM health_reports").get()?.n, 0);
  } finally { env.sqlite.close(); }
});

test("remote readers revalidate historical context fields and strip unsafe snapshots", async () => {
  const env = sqliteEnv();
  try {
    const raw = health({...fields([{...snapshot(), notes: "private note body", latitude: 40}]), context_history: "private motion history"});
    await env.ALARM_DB.prepare("INSERT INTO health_reports(key_id,report_json,observed_at) VALUES(?,?,?)").bind("legacy", JSON.stringify(raw), OBSERVED).run();
    const project = await getProjectStatus(env);
    assert.equal(Object.hasOwn(project.phone, "context_diagnostics"), false);
    const remote = (await alarmHealth(env)).device_health;
    assert.equal(remote.app_version_name, "1.9.0");
    assert.equal(Object.keys(remote).some(key => key.startsWith("context_")), false);
    assert.doesNotMatch(JSON.stringify(remote), /private note body|private motion history|latitude/);
  } finally { env.sqlite.close(); }
});

test("delayed health and legacy retries cannot replace newer context diagnostics", async () => {
  const env = sqliteEnv();
  try {
    const device = await paired(env), created = await plan(env, device.keyId), row = snapshot(created.plan_id);
    const current = health({...fields([row]), observed_at: "2026-10-09T12:00:00.050Z"});
    const first = await post(env, device, current);
    assert.equal(first?.status, 200);
    assert.deepEqual(await first!.json(), {version: "1", accepted_as_latest: true, duplicate: false, error_code: null, error_detail: null});
    const replay = await post(env, device, current);
    assert.equal(replay?.status, 200);
    assert.equal((await replay!.json() as {accepted_as_latest: boolean}).accepted_as_latest, true);
    for (const delayed of [
      health({...fields([{...row, state: "ARMING", raw_received: 0}]), observed_at: "2026-10-09T13:00:00+01:00"}),
      health({observed_at: "2026-10-09T11:59:00Z"}),
    ]) {
      const response = await post(env, device, delayed);
      assert.equal(response?.status, 200);
      assert.deepEqual(await response!.json(), {version: "1", accepted_as_latest: false, duplicate: false, error_code: null, error_detail: null});
      const projected = (await getProjectStatus(env)).phone;
      assert.deepEqual(projected.context_diagnostics, [row]);
      assert.equal(projected.observed_at, "2026-10-09T12:00:00.050Z");
    }
  } finally { env.sqlite.close(); }
});

test("twenty full snapshots with first walking pairs, bounded step status, motion rings and fifty calendar samples fit the health budget", async () => {
  const env = sqliteEnv();
  try {
    const device = await paired(env), rows: ContextDiagnosticSnapshot[] = [];
    const longTime = "2026-10-09T12:00:00.123456789+00:00";
    for (let i = 0; i < 20; i++) {
      const created = await plan(env, device.keyId);
      rows.push({...snapshot(created.plan_id), state: "UNAVAILABLE", registration_generation: Number.MAX_SAFE_INTEGER,
        last_activity: "IN_VEHICLE", confidence: 100, last_observed_at: longTime, last_transition: "IN_VEHICLE_ENTER",
        transitions_received: Number.MAX_SAFE_INTEGER, raw_received: Number.MAX_SAFE_INTEGER, evidence_admitted: Number.MAX_SAFE_INTEGER,
        evidence_rejected: Number.MAX_SAFE_INTEGER, last_rejection: "before_activation", progress_seconds: 180,
        decision: "conflicting_evidence", verification_until: longTime, retry_at: longTime,
        watchdog_restarts:1_000_000,next_sensing_check_at:longTime,walking_detection:'first_detected',progress_steps:3});
    }
    rows[0].condition_test={...testSummary(),started_at:longTime,ended_at:longTime,verification_until:longTime,
      walking_detection:'first_detected',progress_steps:3,
      raw_received:Number.MAX_SAFE_INTEGER,transitions_received:Number.MAX_SAFE_INTEGER,evidence_admitted:Number.MAX_SAFE_INTEGER,
      evidence_rejected:Number.MAX_SAFE_INTEGER,registration_generation:Number.MAX_SAFE_INTEGER,
      observations:Array.from({length:8},()=>({activity:"IN_VEHICLE",confidence:100,observed_at:longTime,delay_ms:86_400_000,
        transition:"enter",walking:100,on_foot:100,still:100}))};
    rows[1].recent_motion=rows[0].condition_test.observations as Record<string,unknown>[];
    const payload = health({...fields(rows), context_output_enabled:false,context_walking_output_enabled:true,context_first_walking_supported:true,context_place_crossing_supported:true,context_place_output_enabled:true,
      context_step_sensing:{...stepSensing(),events_received:1_000_000,rejected_events:1_000_000,last_observed_at:longTime,last_rejection:'wrong_generation'},
      health_report_id: crypto.randomUUID(), app_version_code: 25, app_source_commit: "a".repeat(40),
      exact_alarm_capable: true, notifications_enabled: true, full_screen_intent_allowed: true, ignoring_battery_optimizations: true,
      power_save_mode: false, device_idle_mode: false, battery_percent: 100, charging: false, bridge_configured: true,
      push_token_present: true, push_token_registration_pending: false, pending_report_count: Number.MAX_SAFE_INTEGER,
      permanent_report_failure_count: Number.MAX_SAFE_INTEGER, oldest_pending_report_at: longTime,
      schedule_context_last_latency_ms: Number.MAX_SAFE_INTEGER, schedule_context_failure_count: Number.MAX_SAFE_INTEGER,
      schedule_context_last_success_at: longTime, calendar_diagnostics: Array.from({length: 50}, () => ({
        event: "LINKED_CALENDAR_QUERY", result: "SERVER_COMMITTED_LOCAL_PENDING", count: 10000, elapsed_ms: 600000, observed_at: longTime,
      }))});
    const bytes = encoder.encode(JSON.stringify(payload)).byteLength;
    assert.ok(bytes < MAX_DEVICE_BODY_BYTES, `${bytes} must fit ${MAX_DEVICE_BODY_BYTES}`);
    assert.equal((await post(env, device, payload))?.status, 200);
    assert.equal((await getProjectStatus(env)).phone.context_diagnostics?.length, 20);
  } finally { env.sqlite.close(); }
});

test("normal received motion ring survives authenticated ingestion and both projections without inventing legacy observations",async()=>{
  const env=sqliteEnv();try {
    const device=await paired(env),created=await plan(env,device.keyId);
    const row={...snapshot(created.plan_id),raw_received:12,recent_motion:testSummary().observations as Record<string,unknown>[]};
    assert.equal((await post(env,device,health(fields([row]))))?.status,200);
    assert.deepEqual((await getProjectStatus(env)).phone.context_diagnostics?.[0].recent_motion,row.recent_motion);
    assert.deepEqual((await alarmHealth(env)).device_health.context_diagnostics,[row]);
    assert.equal(Object.hasOwn(contextDiagnosticsProjection(health(fields([snapshot()]))).context_diagnostics![0],"recent_motion"),false);
  }finally{env.sqlite.close();}
});

test("normal motion ring rejects private data, invalid classifications, excessive coverage and multiple uploaded rings",()=>{
  const observations=testSummary().observations as Record<string,unknown>[];
  const row={...snapshot(),raw_received:12,recent_motion:observations};
  assert.equal(validContextDiagnostics(health(fields([row]))),true);
  for(const recent_motion of [null,{},Array(9).fill(observations[0]),[{...observations[0],notes:"private"}],
    [{...observations[0],latitude:41}],[{...observations[0],walking:101}],[{...observations[0],transition:"WALKING_ENTER"}],
    [{...observations[0],delay_ms:-1}],[{...observations[0],observed_at:"private text"}]]) {
    const invalid=health(fields([{...row,recent_motion}]));
    assert.equal(validContextDiagnostics(invalid),false);assert.deepEqual(contextDiagnosticsProjection(invalid),{});
  }
  assert.equal(validContextDiagnostics(health(fields([{...row,raw_received:0,transitions_received:0}]))),false);
  assert.equal(validContextDiagnostics(health(fields([row,{...row,plan_id:crypto.randomUUID()}]))),false);
});

test("retained explicit-test outcome survives authenticated ingestion and owner MCP projection", async()=>{
  const env=sqliteEnv();try {
    const device=await paired(env),created=await plan(env,device.keyId);
    const row={...snapshot(created.plan_id),condition_test:testSummary()};
    assert.equal((await post(env,device,health(fields([row]))))?.status,200);
    assert.deepEqual((await getProjectStatus(env)).phone.context_diagnostics?.[0].condition_test,row.condition_test);
    assert.deepEqual(((await alarmHealth(env)).device_health.context_diagnostics as ContextDiagnosticSnapshot[])[0].condition_test,row.condition_test);
  }finally{env.sqlite.close();}
});

test('retained step-only test preserves first walking progress without fabricated activity classifications', async () => {
  const env = sqliteEnv();
  try {
    const device = await paired(env), created = await plan(env, device.keyId);
    const summary = {...testSummary(), state: 'succeeded', raw_received: 0, transitions_received: 0, progress_seconds: 0,
      decision: 'test_succeeded', walking_detection: 'first_detected', progress_steps: 3, observations: []};
    const row = {...snapshot(created.plan_id), raw_received: 0, transitions_received: 0, last_activity: null, last_observed_at: null,
      confidence: null, last_transition: null, progress_seconds: 0, condition_test: summary};
    const payload = health({context_step_sensing: stepSensing(), ...fields([row])});
    assert.equal((await post(env, device, payload))?.status, 200);
    assert.deepEqual((await getProjectStatus(env)).phone.context_diagnostics?.[0].condition_test, summary);
    assert.deepEqual(((await alarmHealth(env)).device_health.context_diagnostics as ContextDiagnosticSnapshot[])[0].condition_test, summary);
    const legacy = contextDiagnosticsProjection(health(fields([{...snapshot(), condition_test: testSummary()}]))).context_diagnostics![0].condition_test!;
    assert.equal(Object.hasOwn(legacy, 'walking_detection'), false); assert.equal(Object.hasOwn(legacy, 'progress_steps'), false);
  } finally { env.sqlite.close(); }
});

test("test diagnostic schema rejects private fields, unbounded observations and multiple remote summaries",()=>{
  const row={...snapshot(),condition_test:testSummary()};
  assert.equal(validContextDiagnostics(health(fields([row]))),true);
  for(const test of [
    {...testSummary(),notes:"private"}, {...testSummary(),latitude:37}, {...testSummary(),service:"credential"},
    {...testSummary(),observations:Array.from({length:9},()=>((testSummary().observations as unknown[])[0]))},
    {...testSummary(),observations:[{...(testSummary().observations as Record<string,unknown>[])[0],notes:"private"}]},
    {...testSummary(),observations:[{...(testSummary().observations as Record<string,unknown>[])[0],walking:101}]},
    {...testSummary(),walking_detection:'first_detected'}, {...testSummary(),progress_steps:1},
    {...testSummary(),walking_detection:'sustained',progress_steps:0}, {...testSummary(),walking_detection:'first_detected',progress_steps:4},
    {...testSummary(),walking_detection:'first_detected',progress_steps:-1}, {...testSummary(),walking_detection:'first_detected',progress_steps:1.5},
    {...testSummary(),walking_detection:'first_detected',progress_steps:'1'},
  ])assert.equal(validContextDiagnostics(health(fields([{...row,condition_test:test}]))),false);
  assert.equal(validContextDiagnostics(health(fields([row,{...row,plan_id:crypto.randomUUID()}]))),false);
});

test('per-plan geofence registration accepts only bounded enum values through health ingestion and owner projections', async () => {
  const env = sqliteEnv();
  try {
    const device = await paired(env), created = await plan(env, device.keyId);
    for (const geofence_registration of ['off', 'requested', 'registered', 'failed'] as const) {
      const row = {...snapshot(created.plan_id), geofence_registration, decision: "place_calibration_required"};
      const payload = health(fields([row]));
      assert.equal((await post(env, device, payload))?.status, 200);
      assert.equal((await getProjectStatus(env)).phone.context_diagnostics?.[0].geofence_registration, geofence_registration);
      assert.equal(((await alarmHealth(env)).device_health.context_diagnostics as ContextDiagnosticSnapshot[])[0].geofence_registration, geofence_registration);
    }
    const legacy = contextDiagnosticsProjection(health(fields([snapshot(created.plan_id)]))).context_diagnostics![0];
    assert.equal(Object.hasOwn(legacy, 'geofence_registration'), false);
    for (const geofence_registration of ['running', 'true', '', null, true, 1, {}, [], {latitude: 41}]) {
      const payload = health(fields([{...snapshot(created.plan_id), geofence_registration}]));
      assert.equal(validContextDiagnostics(payload), false);
      assert.deepEqual(contextDiagnosticsProjection(payload), {});
      assert.equal((await post(env, device, payload))?.status, 400);
    }
  } finally {env.sqlite.close();}
});
