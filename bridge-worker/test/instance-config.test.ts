import assert from "node:assert/strict";
import { registerHooks } from "node:module";
import test from "node:test";
import { getOAuthApi } from "@cloudflare/workers-oauth-provider";
import { asKv, MemoryKv } from "./memory-kv.ts";
import { sqliteEnv } from "./sqlite-d1.ts";

const pins = {
  ORIGIN: "https://alarm-companion.friend-test.workers.dev",
  OWNER_GITHUB_ID: "123456789",
  GOOGLE_AUTHORIZED_EMAIL: "owner@example.test",
};
const resource = `${pins.ORIGIN}/mcp`;
const githubCallback = `${pins.ORIGIN}/github/callback`;

// Load the direct Worker as built for a different owner without modifying the
// production configuration file or injecting identity through runtime options.
const pinModule = new URL("../src/instance-config.ts", import.meta.url).href;
const fixtureSource = Object.entries(pins)
  .map(([name, value]) => `export const ${name} = ${JSON.stringify(value)};`).join("\n");
const hooks = registerHooks({
  resolve(specifier, context, nextResolve) {
    const result = nextResolve(specifier, context);
    return result.url === pinModule
      ? { url: `data:text/javascript,${encodeURIComponent(fixtureSource)}`, shortCircuit: true }
      : result;
  },
});
const [{ createStagingWorker, providerOptions }, { googleIdentityAccepted, processSheetOutbox }]
  = await Promise.all([import("../src/index.ts"), import("../src/sheets.ts")]);
hooks.deregister();

const context = { waitUntil() {}, passThroughOnException() {} } as unknown as ExecutionContext;

test("a fresh direct Worker grants OAuth and MCP access only to its pinned GitHub owner and audience", async t => {
  const env = Object.assign(sqliteEnv(), pins, {
    OAUTH_KV: asKv(new MemoryKv()),
    GITHUB_CLIENT_ID: "fixture-client",
    GITHUB_CLIENT_SECRET: "fixture-secret",
  });
  t.after(() => env.sqlite.close());
  const verifier = "v".repeat(64);
  const challenge = Buffer.from(await crypto.subtle.digest("SHA-256", new TextEncoder().encode(verifier))).toString("base64url");
  const redirect = "https://chatgpt.com/connector_platform_oauth_redirect";
  const client = await getOAuthApi(providerOptions(), env).createClient({
    redirectUris: [redirect], tokenEndpointAuthMethod: "none", grantTypes: ["authorization_code"], responseTypes: ["code"],
  });
  let githubId = 987654321;
  const worker = createStagingWorker({
    additionalTestClientIds: new Set([client.clientId]),
    fetchImpl: async (input, init) => {
      if (String(input) === "https://github.com/login/oauth/access_token") {
        assert.equal(JSON.parse(String(init?.body)).redirect_uri, githubCallback);
        return Response.json({ access_token: "github-token", token_type: "bearer", scope: "" });
      }
      assert.equal(String(input), "https://api.github.com/user");
      return Response.json({ id: githubId });
    },
  });
  const send = (path: string, options?: RequestInit) => worker.fetch(new Request(pins.ORIGIN + path, options), env, context);
  const badEnv = { ...env, OWNER_GITHUB_ID: String(githubId) };
  assert.equal((await worker.fetch(new Request(`${pins.ORIGIN}/health`), badEnv, context)).status, 503);
  await worker.scheduled({ scheduledTime: 0 } as ScheduledController, badEnv, {
    ...context, waitUntil() { assert.fail("An untrusted identity gained cron authority"); },
  });
  const issuer = await send("/.well-known/oauth-authorization-server");
  assert.equal((await issuer.json() as { issuer: string }).issuer, pins.ORIGIN);
  const metadata = await send("/.well-known/oauth-protected-resource/mcp");
  assert.equal((await metadata.json() as { resource: string }).resource, resource);

  const authorization = new URLSearchParams({
    response_type: "code", client_id: client.clientId, redirect_uri: redirect, scope: "alarms.read",
    state: "fixture-state", code_challenge: challenge, code_challenge_method: "S256", resource,
  });
  const wrongResource = new URLSearchParams(authorization);
  wrongResource.set("resource", "https://other.example/mcp");
  const rejected = await send(`/authorize?${wrongResource}`);
  assert.equal(rejected.status, 302);
  assert.equal(new URL(rejected.headers.get("Location")!).searchParams.get("error"), "invalid_target");
  async function login() {
    const initial = await send(`/authorize?${authorization}`);
    assert.equal(initial.status, 302);
    const target = new URL(initial.headers.get("Location")!);
    assert.equal(target.searchParams.get("redirect_uri"), githubCallback);
    return send(`/github/callback?code=fixture-code&state=${target.searchParams.get("state")}`, {
      headers: { Cookie: initial.headers.get("Set-Cookie")!.split(";")[0]! },
    });
  }
  assert.equal((await login()).status, 403);
  githubId = Number(pins.OWNER_GITHUB_ID);
  const consent = await login();
  assert.equal(consent.status, 200);
  const consentCookie = consent.headers.get("Set-Cookie")!.split(";")[0]!;
  const approved = await send("/consent", {
    method: "POST", headers: { Cookie: consentCookie },
    body: new URLSearchParams({ action: "approve", consent_token: consentCookie.split("=")[1]! }),
  });
  assert.equal(approved.status, 302);
  const code = new URL(approved.headers.get("Location")!).searchParams.get("code")!;
  const exchange = await send("/oauth/token", {
    method: "POST", body: new URLSearchParams({ grant_type: "authorization_code", code,
      client_id: client.clientId, redirect_uri: redirect, code_verifier: verifier, resource }),
  });
  assert.equal(exchange.status, 200);
  const { access_token: token } = await exchange.json() as { access_token: string };
  const mcpRequest = () => new Request(resource, {
    method: "POST", headers: { Host: new URL(resource).host, Authorization: `Bearer ${token}`,
      "Content-Type": "application/json", Accept: "application/json, text/event-stream" },
    body: JSON.stringify({ jsonrpc: "2.0", id: 1, method: "tools/call", params: { name: "alarm_health", arguments: {} } }),
  });
  const health = await worker.fetch(mcpRequest(), env, context);
  const healthText = await health.text();
  assert.equal(health.status, 200, healthText);
  assert.match(healthText, /Bridge ready; no device health received/);
  assert.equal((await worker.fetch(mcpRequest(), { ...env, OAUTH_KV: asKv(new MemoryKv()) }, context)).status, 401);
});

test("the Sheet mirror verifies the friend account even after cached credentials change", async t => {
  const env = Object.assign(sqliteEnv(), pins, {
    GOOGLE_OAUTH_CLIENT_ID: "fixture-client",
    GOOGLE_OAUTH_CLIENT_SECRET: "fixture-secret",
    GOOGLE_OAUTH_REFRESH_TOKEN: "friend-refresh",
    GOOGLE_SHEETS_SPREADSHEET_ID: "friend-sheet",
  });
  t.after(() => env.sqlite.close());
  const calls: string[] = [];
  const fetcher: typeof fetch = async (input, init) => {
    const url = new URL(String(input));
    calls.push(url.origin + url.pathname);
    if (url.pathname === "/token") return Response.json({ access_token: (init?.body as URLSearchParams).get("refresh_token") });
    if (url.pathname === "/tokeninfo") return Response.json({
      email: url.searchParams.get("access_token") === "friend-refresh" ? pins.GOOGLE_AUTHORIZED_EMAIL.toUpperCase() : "other@example.test",
      email_verified: true,
    });
    if (url.origin === "https://www.googleapis.com") {
      assert.equal(url.pathname, "/drive/v3/files/friend-sheet");
      return Response.json({ id: "friend-sheet", owners: [{ emailAddress: pins.GOOGLE_AUTHORIZED_EMAIL }], capabilities: { canEdit: true } });
    }
    assert.equal(url.origin, "https://sheets.googleapis.com");
    assert.ok(url.pathname.startsWith("/v4/spreadsheets/friend-sheet"));
    return Response.json({ sheets: [{ properties: { title: "Alarm Companion Raw" } }] });
  };
  assert.equal(googleIdentityAccepted(pins.GOOGLE_AUTHORIZED_EMAIL, pins.GOOGLE_AUTHORIZED_EMAIL, false), false);
  const wrongPin = await processSheetOutbox({ ...env, GOOGLE_AUTHORIZED_EMAIL: "other@example.test" }, fetcher);
  assert.equal(wrongPin.configured, false);
  assert.deepEqual(calls, []);
  assert.equal((await processSheetOutbox(env, fetcher)).failed, 0);
  assert.ok(calls.some(url => url.startsWith("https://sheets.googleapis.com/")));
  calls.length = 0;
  const rejected = await processSheetOutbox({ ...env, GOOGLE_OAUTH_REFRESH_TOKEN: "other-refresh" }, fetcher);
  assert.equal(rejected.failed, 1);
  assert.match(String("error" in rejected && rejected.error), /unauthorized_google_identity/);
  assert.deepEqual(calls, ["https://oauth2.googleapis.com/token", "https://oauth2.googleapis.com/tokeninfo"]);
});

test("five-minute cleanup expires only old nonce records and tolerates delayed or repeated cron",async t=>{
  const env=Object.assign(sqliteEnv(),pins);
  t.after(()=>env.sqlite.close());
  const worker=createStagingWorker();
  const insert=env.sqlite.prepare("INSERT INTO device_nonces VALUES ('fixture',?,?)");
  insert.run("past",299);insert.run("boundary",300);insert.run("live",900);
  async function tick(seconds:number) {
    const pending:Promise<unknown>[]=[];
    await worker.scheduled({scheduledTime:seconds*1000} as ScheduledController,env,{
      ...context,waitUntil(p:Promise<unknown>){pending.push(p);}
    } as ExecutionContext);
    await Promise.all(pending);
    return env.sqlite.prepare("SELECT nonce FROM device_nonces ORDER BY nonce").all().map(row=>row.nonce);
  }
  assert.deepEqual(await tick(240),["boundary","live","past"]);
  assert.deepEqual(await tick(300),["boundary","live"]);
  assert.deepEqual(await tick(300),["boundary","live"]);
  assert.deepEqual(await tick(1200),[]);
});
