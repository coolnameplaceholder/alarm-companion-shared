import { OAuthProvider, type OAuthProviderOptions } from "@cloudflare/workers-oauth-provider";
import { createAuthorizationHandler } from "./authorization.ts";
import { configReady, configurationError, healthResponse, instanceIdentityMatches } from "./config.ts";
import { ORIGIN, RESOURCE, SUPPORTED_SCOPES } from "./constants.ts";
import { protectedMcpHandler } from "./mcp.ts";
import { isAllowedOAuthClientId, readBoundedForm } from "./security.ts";
import type { Env } from "./types.ts";
import { deviceRoute } from "./device.ts";
import { capacityTick } from "./capacity.ts";
import { materializeAll } from "./series.ts";
import { materializeDailyRoutines } from "./daily-routines.ts";
import { fundingTickDue, runFundingTick } from "./funding.ts";
import { processSheetOutbox, repairSheetMirror } from "./sheets.ts";
import { publicPageResponse } from "./public.ts";

export interface WorkerOptions {
  fetchImpl?: typeof fetch;
  additionalTestClientIds?: ReadonlySet<string>;
}

export function providerOptions(options: WorkerOptions = {}): OAuthProviderOptions<Env> {
  const application = createAuthorizationHandler(options);
  return {
    apiRoute: "/mcp",
    apiHandler: protectedMcpHandler,
    defaultHandler: {
      async fetch(request, env, ctx) {
        const url = new URL(request.url);
        if (url.pathname === "/health") {
          if (request.method !== "GET") {
            return new Response("Method not allowed", { status: 405, headers: { Allow: "GET" } });
          }
          return healthResponse(env);
        }
        const publicPage = publicPageResponse(request);
        if (publicPage) return publicPage;
        if (!configReady(env)) return configurationError();
        const device = await deviceRoute(request, env, ctx);
        if (device) return device;
        return application.fetch!(request, env, ctx);
      },
    },
    authorizeEndpoint: "/authorize",
    tokenEndpoint: "/oauth/token",
    scopesSupported: [...SUPPORTED_SCOPES],
    resourceMetadata: {
      resource: RESOURCE,
      authorization_servers: [ORIGIN],
      scopes_supported: [...SUPPORTED_SCOPES],
      bearer_methods_supported: ["header"],
      resource_name: "Alarm Companion",
    },
    clientIdMetadataDocumentEnabled: true,
    allowImplicitFlow: false,
    allowPlainPKCE: false,
  };
}

export function createStagingWorker(options: WorkerOptions = {}) {
  const provider = new OAuthProvider<Env>(providerOptions(options));
  return {
    async fetch(request: Request, env: Env, ctx: ExecutionContext) {
      const url = new URL(request.url);
      if (url.pathname === "/health") {
        if (request.method !== "GET") {
          return new Response("Method not allowed", { status: 405, headers: { Allow: "GET" } });
        }
        return healthResponse(env);
      }
      const publicPage = publicPageResponse(request);
      if (publicPage) return publicPage;
      if (!configReady(env)) return configurationError();
      const device = await deviceRoute(request, env, ctx);
      if (device) return device;
      if (url.pathname === "/oauth/token") {
        if (request.method === "POST") {
          if (request.headers.has("authorization")) {
            return Response.json({ error: "invalid_client" }, { status: 401 });
          }
          const form = await readBoundedForm(request.clone() as unknown as Request);
          if (!form) return Response.json({ error: "invalid_request" }, { status: 400 });
          const clientIds = form.getAll("client_id");
          if (
            clientIds.length !== 1 ||
            !isAllowedOAuthClientId(
              clientIds[0]!,
              options.additionalTestClientIds ?? new Set(),
            )
          ) {
            return Response.json({ error: "invalid_client" }, { status: 401 });
          }
        }
      }
      return provider.fetch(request, env, ctx);
    },
    async scheduled(controller: ScheduledController, env: Env, ctx: ExecutionContext) {
      if (!instanceIdentityMatches(env)) return;
      const minute=Math.floor(controller.scheduledTime/60_000);
      if (fundingTickDue(env, controller.scheduledTime)) {
        ctx.waitUntil(runFundingTick(env, controller.scheduledTime).catch((error:unknown)=>{
          const code=error instanceof Error && /^(?:funding_|sheets_oauth_|sheet_resource_check_|google_identity_check_|unauthorized_)[a-z0-9_]+$/.test(error.message)?error.message:"funding_tick_incomplete";
          throw Error(code);
        }));
      }
      ctx.waitUntil(processSheetOutbox(env).catch(()=>undefined));
      // Expiry only reclaims space. The unique nonce insert on every signed request
      // stays authoritative if a cleanup is delayed or a cron is delivered twice.
      if (minute % 5 === 0) {
        const expiry = Math.floor(Math.min(controller.scheduledTime, Date.now()) / 1000);
        ctx.waitUntil(env.ALARM_DB.prepare("DELETE FROM device_nonces WHERE expires_at<?").bind(expiry).run());
      }
      if (env.CAPACITY_MONITOR_ENABLED === "true" && minute % 5 === 0) ctx.waitUntil(capacityTick(env,controller.scheduledTime));
      if(minute%60===0)ctx.waitUntil(repairSheetMirror(env).then(()=>processSheetOutbox(env)).catch(()=>undefined));
      if(minute%360===0){
        ctx.waitUntil(materializeAll(env));
        ctx.waitUntil(materializeDailyRoutines(env));
      }
    },
  } satisfies ExportedHandler<Env>;
}

export default createStagingWorker();
