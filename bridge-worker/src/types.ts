import type {
  AuthRequest,
  OAuthHelpers,
} from "@cloudflare/workers-oauth-provider";

export interface AuthProps {
  githubId: string;
}

export interface Env {
  FUNDING_SHEET_ID?: string;
  FUNDING_MONITOR_GID?: string;
  FUNDING_COMMISSION_UNTIL?: string;
  CAPACITY_MONITOR_ENABLED?: string;
  CAPACITY_ACCOUNT_ID?: string;
  CAPACITY_ANALYTICS_TOKEN?: string;
  CAPACITY_ACKNOWLEDGED_DAY?: string;
  /** General release gate: omitted/false disables unrestricted contextual output. */
  CONDITIONAL_LIVE_ENABLED?: string;
  /** Narrow release gate: only one always-window sustained WALKING stage. */
  CONDITIONAL_WALKING_LIVE_ENABLED?: string;
  /** Narrow release gate: comma-separated immutable place UUIDs; omitted/malformed is closed. */
  CONDITIONAL_PLACE_LIVE_IDS?: string;
  OAUTH_KV: KVNamespace;
  ALARM_DB: D1Database;
  OAUTH_PROVIDER?: OAuthHelpers;
  GITHUB_CLIENT_ID: string;
  GITHUB_CLIENT_SECRET: string;
  OWNER_GITHUB_ID: string;
  ORIGIN: string;
  /** Wrangler secret; optional so polling-only deployments remain functional. */
  FCM_SERVICE_ACCOUNT_JSON?: string;
  /** Optional derived Google Sheets mirror. Alarm operations never depend on these values. */
  GOOGLE_OAUTH_CLIENT_ID?: string;
  GOOGLE_OAUTH_CLIENT_SECRET?: string;
  GOOGLE_OAUTH_REFRESH_TOKEN?: string;
  GOOGLE_AUTHORIZED_EMAIL?: string;
  GOOGLE_SHEETS_SPREADSHEET_ID?: string;
  GOOGLE_SHEETS_RAW_TAB?: string;
  /** IANA timezone used by the human-facing Sheet date column. */
  GOOGLE_SHEETS_TIMEZONE?: string;
  /** Explicit deployment metadata; unknown if not supplied by release tooling. */
  WORKER_SOURCE_COMMIT?:string;
  /** Cloudflare supplies the immutable executing version ID, not the deployment ID. */
  CF_VERSION_METADATA?: { id: string; tag: string; timestamp: string };
  /** Legacy manually supplied metadata; never used as runtime identity evidence. */
  WORKER_DEPLOYMENT_ID?:string;
}

export interface PendingGithubState {
  createdAt: number;
  githubVerifier: string;
  oauthRequest: AuthRequest;
}

export interface PendingConsent {
  createdAt: number;
  githubId: string;
  oauthRequest: AuthRequest;
  clientName: string;
}
