import {
  MAX_FORM_BYTES,
  MAX_GITHUB_RESPONSE_BYTES,
  MAX_REQUEST_URL_LENGTH,
  ORIGIN,
} from "./constants.ts";

const CHATGPT_STABLE_CLIENT_ID = "https://chatgpt.com/oauth/client.json";
const CHATGPT_CALLBACK_CLIENT_ID =
  /^https:\/\/chatgpt\.com\/oauth\/[A-Za-z0-9_-]{1,128}\/client\.json$/;

export function isAllowedChatGptClientId(clientId: string): boolean {
  return (
    clientId === CHATGPT_STABLE_CLIENT_ID || CHATGPT_CALLBACK_CLIENT_ID.test(clientId)
  );
}

export function isAllowedOAuthClientId(
  clientId: string,
  additionalTestClientIds: ReadonlySet<string> = new Set(),
): boolean {
  return isAllowedChatGptClientId(clientId) || additionalTestClientIds.has(clientId);
}

export function preflightClientId(
  request: Request,
  additionalTestClientIds: ReadonlySet<string> = new Set(),
): string | null {
  if (request.url.length > MAX_REQUEST_URL_LENGTH) return null;
  const values = new URL(request.url).searchParams.getAll("client_id");
  if (values.length !== 1) return null;
  const clientId = values[0]!;
  return isAllowedOAuthClientId(clientId, additionalTestClientIds) ? clientId : null;
}

export function randomToken(): string {
  const bytes = crypto.getRandomValues(new Uint8Array(32));
  return Array.from(bytes, (byte) => byte.toString(16).padStart(2, "0")).join("");
}

export function getCookie(request: Request, name: string): string | null {
  for (const item of (request.headers.get("cookie") ?? "").split(";")) {
    const [key, ...rest] = item.trim().split("=");
    if (key === name) return rest.join("=");
  }
  return null;
}

export function secureCookie(name: string, value: string, maxAge: number): string {
  if (!name.startsWith("__Host-")) throw new Error("State cookies must use the __Host- prefix");
  return `${name}=${value}; Path=/; Max-Age=${maxAge}; Secure; HttpOnly; SameSite=Lax`;
}

export function clearCookie(name: string): string {
  return secureCookie(name, "", 0);
}

async function readBoundedStream(
  stream: ReadableStream<Uint8Array> | null,
  limit: number,
): Promise<string> {
  if (!stream) return "";
  const reader = stream.getReader();
  const chunks: Uint8Array[] = [];
  let total = 0;
  try {
    while (true) {
      const { done, value } = await reader.read();
      if (done) break;
      total += value.byteLength;
      if (total > limit) {
        await reader.cancel("body too large");
        throw new Error("Body too large");
      }
      chunks.push(value);
    }
  } finally {
    reader.releaseLock();
  }
  const all = new Uint8Array(total);
  let offset = 0;
  for (const chunk of chunks) {
    all.set(chunk, offset);
    offset += chunk.byteLength;
  }
  return new TextDecoder("utf-8", { fatal: true, ignoreBOM: false }).decode(all);
}

export async function readBoundedForm(request: Request): Promise<URLSearchParams | null> {
  const length = Number(request.headers.get("content-length") ?? "0");
  if (Number.isFinite(length) && length > MAX_FORM_BYTES) return null;
  try {
    return new URLSearchParams(await readBoundedStream(request.body, MAX_FORM_BYTES));
  } catch {
    return null;
  }
}

export async function readBoundedJson(response: Response): Promise<unknown> {
  const length = Number(response.headers.get("content-length") ?? "0");
  if (Number.isFinite(length) && length > MAX_GITHUB_RESPONSE_BYTES) {
    throw new Error("GitHub response too large");
  }
  const text = await readBoundedStream(response.body, MAX_GITHUB_RESPONSE_BYTES);
  return JSON.parse(text) as unknown;
}

export async function sha256Base64Url(value: string): Promise<string> {
  const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(value));
  const bytes = new Uint8Array(digest);
  let binary = "";
  for (const byte of bytes) binary += String.fromCharCode(byte);
  return btoa(binary).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/g, "");
}

export function isExactCallback(request: Request): boolean {
  const url = new URL(request.url);
  return url.origin === ORIGIN && url.pathname === "/github/callback";
}

export function htmlEscape(value: string): string {
  return value.replace(
    /[&<>"']/g,
    (character) =>
      ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" })[
        character
      ]!,
  );
}

export function htmlResponse(
  body: string,
  status = 200,
  cookie?: string,
  validatedFormRedirectOrigin?: string,
): Response {
  if (
    validatedFormRedirectOrigin !== undefined &&
    validatedFormRedirectOrigin !== "https://chatgpt.com"
  ) {
    throw new Error("Unexpected consent redirect origin");
  }
  const formAction = validatedFormRedirectOrigin
    ? `form-action 'self' ${validatedFormRedirectOrigin}`
    : "form-action 'self'";
  const headers = new Headers({
    "Cache-Control": "no-store",
    "Content-Type": "text/html; charset=utf-8",
    "Content-Security-Policy":
      `default-src 'none'; style-src 'unsafe-inline'; ${formAction}; base-uri 'none'; frame-ancestors 'none'`,
    "Referrer-Policy": "no-referrer",
    "X-Content-Type-Options": "nosniff",
  });
  if (cookie) headers.set("Set-Cookie", cookie);
  return new Response(body, { status, headers });
}

