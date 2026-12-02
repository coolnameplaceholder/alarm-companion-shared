import {
  ORIGIN,
  OWNER_GITHUB_ID,
  RESOURCE,
  STATE_TTL_SECONDS,
  SUPPORTED_SCOPES,
} from "./constants.ts";
import {
  clearCookie,
  getCookie,
  htmlEscape,
  htmlResponse,
  isExactCallback,
  preflightClientId,
  randomToken,
  readBoundedForm,
  readBoundedJson,
  secureCookie,
  sha256Base64Url,
} from "./security.ts";
import type { Env, PendingConsent, PendingGithubState } from "./types.ts";
import { AuthorizationError } from "@cloudflare/workers-oauth-provider";

const GITHUB_STATE_COOKIE = "__Host-pc_github_state";
const CONSENT_COOKIE = "__Host-pc_consent";
const GITHUB_FETCH_TIMEOUT_MS = 8_000;

type Fetch = typeof fetch;

function oauthErrorRedirect(error: AuthorizationError): Response {
  if (!error.redirectUri) return htmlResponse(`Invalid OAuth request: ${htmlEscape(error.description)}`, 400);
  const redirect = new URL(error.redirectUri);
  redirect.searchParams.set("error", error.code);
  redirect.searchParams.set("error_description", error.description);
  if (error.state) redirect.searchParams.set("state", error.state);
  if (error.issuer) redirect.searchParams.set("iss", error.issuer);
  return Response.redirect(redirect.toString(), 302);
}

function accessDeniedRedirect(request: PendingConsent["oauthRequest"]): Response {
  const redirect = new URL(request.redirectUri);
  redirect.searchParams.set("error", "access_denied");
  redirect.searchParams.set("error_description", "The resource owner denied access.");
  redirect.searchParams.set("state", request.state);
  if (request.issuer) redirect.searchParams.set("iss", request.issuer);
  return Response.redirect(redirect.toString(), 302);
}

function expired(createdAt: number): boolean {
  return Date.now() - createdAt > STATE_TTL_SECONDS * 1_000;
}

async function fetchGithub(fetchImpl: Fetch, input: string, init: RequestInit): Promise<Response> {
  const controller = new AbortController();
  const timeout = setTimeout(() => controller.abort(), GITHUB_FETCH_TIMEOUT_MS);
  try {
    return await fetchImpl(input, { ...init, signal: controller.signal });
  } finally {
    clearTimeout(timeout);
  }
}

export function createAuthorizationHandler(options: {
  fetchImpl?: Fetch;
  additionalTestClientIds?: ReadonlySet<string>;
} = {}): ExportedHandler<Env> {
  const fetchImpl = options.fetchImpl ?? fetch;
  const additionalTestClientIds = options.additionalTestClientIds ?? new Set<string>();

  return {
    async fetch(request, env) {
      const url = new URL(request.url);
      const oauth = env.OAUTH_PROVIDER;
      if (!oauth) return new Response("Service unavailable", { status: 503 });

      if (url.pathname === "/authorize") {
        if (request.method !== "GET") {
          return new Response("Method not allowed", { status: 405, headers: { Allow: "GET" } });
        }
        if (!preflightClientId(request, additionalTestClientIds)) {
          return htmlResponse("Untrusted OAuth client.", 400);
        }

        let oauthRequest;
        try {
          oauthRequest = await oauth.parseAuthRequest(request);
        } catch (error) {
          if (error instanceof AuthorizationError) return oauthErrorRedirect(error);
          throw error;
        }

        if (
          oauthRequest.resource !== RESOURCE &&
          !(Array.isArray(oauthRequest.resource) && oauthRequest.resource.length === 1 && oauthRequest.resource[0] === RESOURCE)
        ) {
          return htmlResponse("Invalid protected resource.", 400);
        }
        if (oauthRequest.scope.some((scope) => !SUPPORTED_SCOPES.includes(scope as never))) {
          return htmlResponse("Unsupported scope.", 400);
        }

        const state = randomToken();
        const githubVerifier = randomToken();
        const pending: PendingGithubState = { createdAt: Date.now(), githubVerifier, oauthRequest };
        await env.OAUTH_KV.put(`oauth-state:${state}`, JSON.stringify(pending), {
          expirationTtl: STATE_TTL_SECONDS,
        });

        const github = new URL("https://github.com/login/oauth/authorize");
        github.searchParams.set("client_id", env.GITHUB_CLIENT_ID);
        github.searchParams.set("redirect_uri", `${ORIGIN}/github/callback`);
        github.searchParams.set("state", state);
        github.searchParams.set("code_challenge", await sha256Base64Url(githubVerifier));
        github.searchParams.set("code_challenge_method", "S256");
        return new Response(null, {
          status: 302,
          headers: {
            Location: github.toString(),
            "Cache-Control": "no-store",
            "Set-Cookie": secureCookie(
              GITHUB_STATE_COOKIE,
              state,
              STATE_TTL_SECONDS,
            ),
          },
        });
      }

      if (url.pathname === "/github/callback") {
        if (request.method !== "GET" || !isExactCallback(request)) {
          return new Response("Invalid callback", { status: 400 });
        }
        const states = url.searchParams.getAll("state");
        const codes = url.searchParams.getAll("code");
        const cookieState = getCookie(request, GITHUB_STATE_COOKIE);
        if (
          states.length !== 1 ||
          codes.length !== 1 ||
          !cookieState ||
          states[0] !== cookieState ||
          states[0]!.length !== 64 ||
          codes[0]!.length < 1 ||
          codes[0]!.length > 2_048
        ) {
          return htmlResponse("Invalid or expired login state.", 400);
        }

        const stateKey = `oauth-state:${states[0]}`;
        const pending = await env.OAUTH_KV.get<PendingGithubState>(stateKey, "json");
        await env.OAUTH_KV.delete(stateKey);
        if (!pending || expired(pending.createdAt)) {
          return htmlResponse("Invalid or expired login state.", 400);
        }

        const tokenResponse = await fetchGithub(fetchImpl, "https://github.com/login/oauth/access_token", {
          method: "POST",
          headers: { Accept: "application/json", "Content-Type": "application/json" },
          body: JSON.stringify({
            client_id: env.GITHUB_CLIENT_ID,
            client_secret: env.GITHUB_CLIENT_SECRET,
            code: codes[0],
            code_verifier: pending.githubVerifier,
            redirect_uri: `${ORIGIN}/github/callback`,
          }),
        });
        if (!tokenResponse.ok) return htmlResponse("GitHub authentication failed.", 502);
        const tokenBody = await readBoundedJson(tokenResponse);
        if (!tokenBody || typeof tokenBody !== "object") {
          return htmlResponse("GitHub authentication failed.", 502);
        }
        const token = (tokenBody as Record<string, unknown>).access_token;
        const tokenType = (tokenBody as Record<string, unknown>).token_type;
        const scope = (tokenBody as Record<string, unknown>).scope;
        if (
          typeof token !== "string" ||
          token.length < 1 ||
          token.length > 2_048 ||
          typeof tokenType !== "string" ||
          tokenType.toLowerCase() !== "bearer" ||
          (scope !== undefined && (typeof scope !== "string" || scope.trim() !== ""))
        ) {
          return htmlResponse("GitHub returned an unacceptable authorization grant.", 403);
        }

        const userResponse = await fetchGithub(fetchImpl, "https://api.github.com/user", {
          headers: {
            Accept: "application/vnd.github+json",
            Authorization: `Bearer ${token}`,
            "User-Agent": "phone-control-auth-staging",
            "X-GitHub-Api-Version": "2022-11-28",
          },
        });
        if (!userResponse.ok) return htmlResponse("GitHub identity lookup failed.", 502);
        const userBody = await readBoundedJson(userResponse);
        const githubId =
          userBody && typeof userBody === "object"
            ? String((userBody as Record<string, unknown>).id ?? "")
            : "";
        if (githubId !== OWNER_GITHUB_ID || githubId !== env.OWNER_GITHUB_ID) {
          return htmlResponse("This staging service is owner-only.", 403);
        }

        const client = await oauth.lookupClient(pending.oauthRequest.clientId);
        if (!client) return htmlResponse("Unknown OAuth client.", 400);
        const redirectOrigin = new URL(pending.oauthRequest.redirectUri).origin;
        if (redirectOrigin !== "https://chatgpt.com") {
          return htmlResponse("Unsupported OAuth callback origin.", 400);
        }
        const consentToken = randomToken();
        const consent: PendingConsent = {
          createdAt: Date.now(),
          githubId,
          oauthRequest: pending.oauthRequest,
          clientName: client.clientName ?? "ChatGPT",
        };
        await env.OAUTH_KV.put(`consent:${consentToken}`, JSON.stringify(consent), {
          expirationTtl: STATE_TTL_SECONDS,
        });
        const scopes = pending.oauthRequest.scope.map(htmlEscape).join(", ") || "none";
        const body = `<!doctype html><html><head><meta charset="utf-8"><title>Authorize Alarm Companion</title></head><body><main><h1>Authorize Alarm Companion</h1><p><strong>${htmlEscape(consent.clientName)}</strong> requests: ${scopes}</p><p>This owner-only service can read or change alarms on your paired phone according to the requested scopes.</p><form method="post" action="/consent"><input type="hidden" name="consent_token" value="${consentToken}"><button name="action" value="approve" type="submit">Approve</button><button name="action" value="deny" type="submit">Deny</button></form></main></body></html>`;
        return htmlResponse(
          body,
          200,
          secureCookie(CONSENT_COOKIE, consentToken, STATE_TTL_SECONDS),
          redirectOrigin,
        );
      }

      if (url.pathname === "/consent") {
        if (request.method !== "POST") {
          return new Response("Method not allowed", { status: 405, headers: { Allow: "POST" } });
        }
        const form = await readBoundedForm(request);
        const consentToken = form?.get("consent_token") ?? null;
        const action = form?.get("action") ?? null;
        const cookieToken = getCookie(request, CONSENT_COOKIE);
        if (
          !form ||
          form.getAll("consent_token").length !== 1 ||
          form.getAll("action").length !== 1 ||
          !consentToken ||
          consentToken !== cookieToken ||
          consentToken.length !== 64 ||
          (action !== "approve" && action !== "deny")
        ) {
          return htmlResponse("Invalid or expired consent request.", 400);
        }
        const key = `consent:${consentToken}`;
        const pending = await env.OAUTH_KV.get<PendingConsent>(key, "json");
        await env.OAUTH_KV.delete(key);
        if (!pending || expired(pending.createdAt) || pending.githubId !== OWNER_GITHUB_ID) {
          return htmlResponse("Invalid or expired consent request.", 400);
        }
        if (action === "deny") return accessDeniedRedirect(pending.oauthRequest);

        const grantedScopes = pending.oauthRequest.scope.filter((scope) =>
          SUPPORTED_SCOPES.includes(scope as never),
        );
        const { redirectTo } = await oauth.completeAuthorization({
          request: pending.oauthRequest,
          userId: OWNER_GITHUB_ID,
          metadata: { clientName: pending.clientName },
          scope: grantedScopes,
          props: { githubId: OWNER_GITHUB_ID },
        });
        return new Response(null, {
          status: 302,
          headers: {
            Location: redirectTo,
            "Cache-Control": "no-store",
            "Set-Cookie": clearCookie(CONSENT_COOKIE),
          },
        });
      }

      return new Response("Not found", { status: 404 });
    },
  };
}
