import { ORIGIN } from "./instance-config.ts";

export { ORIGIN, OWNER_GITHUB_ID } from "./instance-config.ts";
export const RESOURCE = `${ORIGIN}/mcp`;

export const READ_SCOPE = "alarms.read";
export const WRITE_SCOPE = "alarms.write";
export const SUPPORTED_SCOPES = [READ_SCOPE, WRITE_SCOPE] as const;

export const STATE_TTL_SECONDS = 10 * 60;
export const MAX_REQUEST_URL_LENGTH = 8_192;
export const MAX_FORM_BYTES = 4_096;
export const MAX_GITHUB_RESPONSE_BYTES = 32_768;
export const MAX_DEVICE_BODY_BYTES = 32_768;
export const MAX_LIST_LIMIT = 100;
export const MAX_HISTORY_LIMIT = 200;

export const SERVICE_NAME = "alarm-companion";
export const SERVICE_VERSION = "1.8.17";
