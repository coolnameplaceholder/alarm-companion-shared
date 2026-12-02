# Codex: provision this independent Alarm Companion instance

Implement and verify the setup; do not ask the recipient to do commands you can execute. Pause only for interactive authentication, secure secret entry, actual phone permissions/hardware, or explicit deployment/install approval. Do not redesign the app. Record each checkpoint privately in `SETUP_RECEIPT.md` with IDs, hashes and evidence, never secrets or personal schedule content.

## 1. Inspect and establish identity

- Read `FRIEND_KIT.json`, `AGENTS.md`, `ACCEPTANCE.md`; verify `SHA256SUMS` before modifying files. Source version is in `app/build.gradle.kts`; Worker version in `bridge-worker/package.json` and `src/constants.ts`.
- Use a macOS/Linux development host (or a properly configured WSL Android toolchain), JDK 17, Android SDK 35/build tools, Python >=3.9 with IANA timezone data, Node 26.8.1–26.x, npm 11.19.0 and GitHub CLI. Do not upgrade dependencies casually. Run `npm ci` in `bridge-worker` and the wrapper's Gradle tasks, not a system Gradle.
- Create a private Git repository for this recipient after export verification. No original Git history is included.
- Sign in interactively with `gh auth login` and `npx wrangler login`. Inspect `gh api --hostname github.com user` and `npx wrangler whoami --json` without exposing credentials. Record the exact numeric GitHub user ID and intended Cloudflare account ID. Check whose accounts they are; never reuse a shared/default account unknowingly.
- Pick a new Worker name, configure the recipient account’s workers.dev subdomain if absent, and use exactly `https://<workerName>.<recipient-subdomain>.workers.dev`. The configurator does not provision custom-domain routes. No path/port/trailing slash. Do not copy an endpoint from another installation.

## 2. Fresh infrastructure; no production data import

Get recipient authorization before creating resources, adding secrets or deploying. The original owner’s approval does not authorize writes to the recipient’s accounts.

This is a direct Worker (`src/index.ts`), not the original owner's historical migration relay. No relay, old account migration, or owner data is necessary.

- In `bridge-worker`, create a temporary `wrangler.bootstrap.json` with only `name`, `account_id`, `main: "src/index.ts"`, `compatibility_date: "2026-09-24"`. Use the confirmed recipient account ID explicitly. Never run resource creation against an implicit CLI account.
- Run the locally pinned CLI: `npx wrangler d1 create RECIPIENT_WORKER_NAME --config wrangler.bootstrap.json --update-config=false` and `npx wrangler kv namespace create RECIPIENT_WORKER_NAME-oauth --config wrangler.bootstrap.json --update-config=false`. Capture the returned IDs in the receipt. Create each resource once. On interruption, inspect the receipt and those exact resource IDs before retrying; do not create duplicates or adopt a similarly named existing resource.
- Register a GitHub OAuth App owned by this recipient, homepage = origin, callback = `ORIGIN/github/callback`. Its public client ID belongs in the profile. The secret belongs only in Wrangler's secure prompt, never JSON/chat.
- Create a recipient Firebase project, enable Cloud Messaging, register Android package `com.openai.alarmcompanion`, download its Android `google-services.json` to `app/` (ignored). Create a narrowly authorized service account for sending FCM in that same project. Its JSON private key is a secret; store securely outside source and enter only through the secret flow. No need to use it for Sheets.
- Copy `instance.example.json` to ignored `instance.json` and replace every field with these exact non-secret identities. The Google email is the recipient's exact lowercase Google identity. `firebaseProjectId` must match the Android config and FCM sender project. Choose the actual IANA timezone.
- Optional Sheets: create/select one recipient-owned spreadsheet, record its exact ID, and add `spreadsheetId` (and optional `sheetTab`, default `Alarm Companion Raw`) now. Do not discover by title, share/adopt another owner's sheet, or insert real data for a test. Without this field the mirror is disabled; the app still works. Decide before configuration or use a fresh kit to review a later config change.
- Run `python3 scripts/friend-setup.py configure instance.json`. Repeating the same command resumes safely. A changed identity is refused. It writes immutable Worker pins, matching Wrangler variables and Android configuration. No remote mutation occurs.
- Run `python3 scripts/friend-setup.py check` and `python3 scripts/friend-setup.py verify-accounts`. These check file consistency, Firebase package/project, current GitHub identity and Cloudflare account membership. They do not prove cloud or phone delivery.

## 3. Credentials, schema and backend

First run `npm test`, `npm run dry-run`, and local D1 migrations in `bridge-worker`: `npx wrangler d1 migrations apply ALARM_DB --local --config wrangler.jsonc`. `python3 scripts/friend-setup.py check` verifies that implementation files still match the exported checkpoint; changed code must have a newly reviewed source checkpoint rather than claiming the old commit.

With explicit recipient approval and exact fresh IDs verified:

1. Apply all supplied migrations remotely using `--remote`. Keep the minute cron. Record the applied migrations; do not reset/import original data.
2. Deploy the tested empty instance with `npx wrangler deploy --config wrangler.jsonc`. With missing OAuth credentials it must return `not_ready` and reject protected requests. Record deployment ID. This creates the intended Worker before setting secrets.
3. Enter `GITHUB_CLIENT_SECRET` using `npx wrangler secret put GITHUB_CLIENT_SECRET --config wrangler.jsonc` in an interactive secure terminal. Wrangler secret changes are production mutations, not just local configuration.
4. For the multiline FCM key, use `npx wrangler secret put FCM_SERVICE_ACCOUNT_JSON --config wrangler.jsonc < /PRIVATE/PATH/service-account.json`. Only the path is an argument; contents go directly to Wrangler stdin. Do not capture/echo the file. The JSON must have the same project ID as `firebaseProjectId`. Delete temporary downloads securely or retain only in approved secret storage.
5. Check `/health`, source/version metadata, OAuth issuer and strict owner authorization. Capture the final deployment/version after secret updates. Google/FCM readiness are separate checks, not implied by `/health`.

Optional Sheet integration requires `GOOGLE_OAUTH_CLIENT_ID`, `GOOGLE_OAUTH_CLIENT_SECRET`, `GOOGLE_OAUTH_REFRESH_TOKEN`, via hidden secure prompts. Authorize the **pinned Google account** with OpenID/email, Sheets write and Drive metadata-read scopes. Actual Google userinfo must report the exact verified email; Drive must report ownership and edit capability for the pinned Sheet. Invalid/wrong identity fails closed. No alternate account, service-account Sheet fallback or replacement spreadsheet. OAuth login/consent may require the recipient; never ask for tokens in chat. Do not mark Sheets ready until a disposable row round-trip actually succeeds.

Pairing does **not** require ChatGPT. After the authenticated instance is deployed, run `python3 scripts/friend-pair.py --create-pairing-code` in the recipient’s private interactive terminal. It verifies the configured accounts, inserts only a SHA-256 digest into the existing `pairing_tokens` table through the authenticated Cloudflare control plane, and shows the one-use five-minute code only in that terminal. The phone uses the normal pairing endpoint. No new public API, permanent token or separate authentication path is added. Do not run this through a tool that records terminal output into a conversation.

Optional remote ChatGPT control: configure the recipient’s supported custom connector at `ORIGIN/mcp`, authorize through the pinned GitHub identity, refresh tool discovery and verify reads/writes. The existing `create_pairing_code` tool is an alternative pairing route. If that account cannot add connectors, report that specific limitation; native phone scheduling still works after terminal-assisted pairing. Never claim remote conversational control works merely because a connector URL exists.

## 4. Build and install recipient APK

- Same application ID is intentional; its own Firebase config and new signing key are required. Do not install this over another owner's build. If the package already exists, inspect its identity/data before proceeding; never uninstall or clear it to force installation.
- Generate a **new recipient key** with `keytool -genkeypair -keystore /PRIVATE/PATH/release.jks -alias alarm-companion -keyalg RSA -keysize 3072 -validity 10000`. Keytool prompts privately for passwords. Keep encrypted backups of key/password/alias separately. Never copy the original owner's key.
- Run `python3 scripts/friend-build.py --keystore /PRIVATE/PATH/release.jks --alias alarm-companion` in an interactive terminal. It prompts invisibly, runs Android tests/lint/release build and stamps the exported source commit. Do not use debug builds for real audible alarms: debug builds deliberately suppress output. Initial movement/place gates remain disabled.
- Inspect APK manifest/version, embedded source commit and signer (`apksigner verify --print-certs`); record SHA-256 and signing-certificate SHA-256. Use the same key and increment versionCode for future updates. The helper refuses modified implementation files to prevent false source identity; export a newly reviewed kit for code updates, preserving the recipient’s private config and signer. Keep `instance.properties`, Firebase config and resource receipt private and backed up.
- With explicit approval, install with `adb install -r`, never uninstall first. Samsung Auto Blocker or a permission prompt may require the recipient to approve installation; do not broadly disable security or change unrelated settings.
- Launch. New unpaired installs enter the wizard; existing paired users retain their normal launch. The wizard handles pairing and links to exact-alarm, notification, full-screen and battery settings, with optional integrations separate. Settings can reopen setup. Pairing completion is not proof an alarm has armed; complete acceptance below.

## 5. Feature parity and acceptance

Follow `ACCEPTANCE.md`. Use only disposable silent fixtures; do not create audible timers without consent. Keep evidence separate for source, built APK, deployed Worker and installed device.

- The S25 uses the existing narrow layered Daily/Week calendar, Agenda and Month. Landscape/split-screen follow measured window width. No Fold-only redesign is needed. Validate at the S25's actual display/font settings.
- ChatGPT Help uses the recipient's own fixed conversation URL, configured in app settings. It does not transfer the original owner's memory or subscribe to an API. The existing paste-ready Project instructions are in `docs/CHATGPT_REMINDER_ASSISTANCE.md`; create a new chat under the recipient's account and verify actual connector availability.
- Media pause requires Android Notification Listener access. Pause-only behavior and permission failures must be tested with safe media; no AccessibilityService or volume workaround.
- Calendar is optional, explicit and pinned to the recipient's configured Google identity. It is not an automatic full-calendar feed and isn't needed for native events.
- Places must be created/calibrated for this person. No House/Cabin coordinates or IDs are transferred. After permission/baseline tests, enable only tested place IDs in **both** `ALARM_PLACE_OUTPUT_IDS` for the APK and `CONDITIONAL_PLACE_LIVE_IDS` for the Worker. Walking requires **both** `ALARM_WALKING_OUTPUT_ENABLED=true` and `CONDITIONAL_WALKING_LIVE_ENABLED=true`; keep the broad `CONDITIONAL_LIVE_ENABLED=false` gate. Use a deliberate new signed build with these exact recipient flags (the initial helper intentionally disables them). Record and preserve those flags on future upgrades; physical walking/arrival/exit tests remain necessary.
- Updates reuse this source and recipient configuration; do not maintain an unrelated S25 fork. Do not change engine logic to compensate for a missing permission.

If any gate fails, leave it explicitly unfinished and provide the smallest exact user action. A clean build, successful migration or D1 row alone is not release acceptance.
