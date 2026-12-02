# Recipient instance rules

Read CODEX_SETUP.md and ACCEPTANCE.md first. Work only on this recipient's instance. Do not locate or copy the original owner's credentials, databases, APK signer, personal events, places or settings.

Keep Worker + D1 canonical; exact native scheduling, offline-after-ARMED, durable snooze, recurrence, direct boot, replay protection, phone acknowledgments and derived widgets/Sheet remain unchanged. Low = gentle audible; High = urgent audible; no urgency = vibration; calendar-only = no alarm. Delivery drives the UI, not legacy priority. New Events default calendar-only; Reminders default vibration. Dismiss preserves history.

No audible tests without explicit consent. Do not install or deploy without recipient authorization. Do not claim readiness from a build or server acceptance alone. Verify the phone's current canonical revision and lifecycle state. Never put secrets in chat, source, logs or command arguments. Use secure local prompts. Use the same signing identity for future updates; never uninstall to bypass a signature mismatch.

The setup script only binds public configuration and checks it; it never deploys. Follow explicit IDs, do not discover a similarly named spreadsheet or use the OS-default account. Google identity is pinned and verified server-side. Optional permissions/integrations must not block the basic calendar and already-armed alarms. Keep experimental movement/place output gated until recipient-specific calibration and acceptance.

## Sharing improvements

Work on reusable changes in a clean branch of the shared repository identified in README.md. Open a pull request with the behavior change and test evidence so the other maintainer can review it. Use a separate private working copy for actual deployment. Keep instance configuration, signing material, personal examples and logs local.
