import { ORIGIN, OWNER_GITHUB_ID, SERVICE_VERSION } from "./constants.ts";
import type { Env } from "./types.ts";
import { conditionalCapabilities } from "./conditional-release.ts";

export function instanceIdentityMatches(env: Partial<Env>): boolean {
  return ORIGIN !== "" && OWNER_GITHUB_ID !== "" &&
    env.ORIGIN === ORIGIN && env.OWNER_GITHUB_ID === OWNER_GITHUB_ID;
}

export function configReady(env: Partial<Env>): env is Env {
  return Boolean(
    env.OAUTH_KV &&
      env.ALARM_DB &&
      typeof env.GITHUB_CLIENT_ID === "string" &&
      env.GITHUB_CLIENT_ID.length > 0 &&
      typeof env.GITHUB_CLIENT_SECRET === "string" &&
      env.GITHUB_CLIENT_SECRET.length > 0 &&
      instanceIdentityMatches(env),
  );
}

/** Runtime evidence only: checkpoint/manual deployment IDs can be stale. */
export function workerIdentity(env: Partial<Env>) {
  const source = env.WORKER_SOURCE_COMMIT;
  const metadata = env.CF_VERSION_METADATA;
  return {
    version: SERVICE_VERSION,
    source_commit: source && /^[0-9a-f]{40}$/.test(source) ? source : null,
    version_id: metadata?.id && /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(metadata.id) ? metadata.id : null,
    // Deployment IDs belong to the control plane; capture them in the release receipt.
    deployment_id: null,
  };
}

export function healthResponse(env: Partial<Env>): Response {
  const ready = configReady(env);
  return Response.json(
    { service: "alarm-companion", ...workerIdentity(env), conditional_capabilities: conditionalCapabilities(env), status: ready ? "ready" : "not_ready", ready },
    { status: ready ? 200 : 503, headers: { "Cache-Control": "no-store" } },
  );
}

export function configurationError(): Response {
  return Response.json(
    { error: "service_unavailable" },
    { status: 503, headers: { "Cache-Control": "no-store" } },
  );
}
