# Recipient acceptance checklist

Record PASS / FAIL / NOT TESTED and concrete evidence per item. No audible tests without separate consent. Do not count the original owner's Samsung testing as S25 testing.

## Automated/local
- ZIP checksums verified; no original account IDs, personal data, secrets or signing key.
- `python3 -m unittest discover -s scripts/tests -p 'test_friend*.py'`: profile validation, resume, owner checkout guard, drift/Firebase checks, pairing and signing-password handling.
- `npm ci` then `npm test` in bridge-worker: all bundled tests, strict account isolation and mocked Sheets failures.
- Local D1 migrations all applied; Worker dry-run succeeds with recipient config.
- `testDebugUnitTest lintDebug lintRelease assembleRelease`: all Android tests and both lint variants pass/reviewed; key and source commit verified.

## Fresh S25 wizard
- First launch unpaired enters setup. Continue later leaves usable local UI; reopen from Settings resumes. Restart does not erase progress.
- Invalid/expired pairing code does not look successful. Pair only to the compiled recipient endpoint; current authenticated reconciliation/health succeeds.
- Required permissions shown honestly; declining a permission leaves a useful explanation and retry. Optional Calendar/media/location/ChatGPT/Sheets do not trap setup.
- Exact alarm, notifications and full-screen access checked. Battery exemption/One UI sleeping-app settings inspected; no arbitrary whole-device changes. Existing app data is never cleared.

## Silent end to end
- Create future disposable legacy SILENT reminder through remote MCP. Verify same ID/revision at D1, phone ARMED, Agenda/Week/Month, widget and (if enabled) Sheet. Record timestamps for propagation; never infer phone success from server acceptance.
- Reschedule, change delivery/urgency without firing audible output, cancel; verify no duplicates and no stale state. Verify None/PERSISTED calendar-only events do not arm/ring.
- Execute disposable SILENT timer while screen off, snooze locally, dismiss; controls remain recoverable and dismissed history remains visible.
- Already-ARMED silent timer still executes offline; reconnect converges. Reboot restoration is tested only with permission and no unrelated pending alarms at risk.
- Widget: add/resize, tap row deep link, automatic refresh, media-pause preset widget. Distinguish failures from healthy silent state.
- Two urgency visuals reflect actual delivery; event/reminder defaults remain calendar-only/vibration. No user-facing three-level priority regression.
- Calendar narrow, landscape and split-screen: Today, linked Week/Daily, appearance persistence, scroll/drag, sheets and larger fonts. No physical fold test is applicable to S25.

## Account and optional feature gates
- Wrong GitHub user cannot authorize. Wrong Google token fails before touching Drive/Sheets. Pinned Sheet unavailable fails without creating/replacing/searching another resource.
- FCM wake reaches paired phone; actual background current-revision convergence measured. Slow polling fallback is not a pass for fast sync.
- Sheets, if enabled: create/update/cancel converge by ID, retries don't duplicate rows; actual OAuth identity verified, not just configured.
- ChatGPT connector tools discovered and usable for this recipient; Help opens the same recipient conversation. Availability not assumed from someone else's subscription.
- Media pause: permission denied → diagnosed failure; nothing playing → nothing starts; switch player before deadline → current playing session paused; cancelled timer does nothing. Phone-specific tests remain required.
- Location/walking start disabled. Record newly created place IDs, calibrated baseline, permissions, exact release flags and walking/entry/exit results before enabling. Never reuse another person's home/cabin.
- Audible sound/ramp verification: NOT TESTED until recipient explicitly authorizes it at a suitable time. Automated tests do not prove perceived sound.

## Handoff and recovery
- Save source commit, local instance config, Worker deployment/migration IDs, APK/signing hashes, exact build flags and acceptance receipt privately.
- Back up signing key/password and own cloud recovery access securely. Do not rely on an untested APK downgrade: Android may reject lower versionCode; use a forward-versioned prior-code build signed with the same key if needed. Never uninstall to roll back.
- For setup interruption, rerun identical configure; inspect recorded resource IDs before any creation retry. Stop on identity/config drift, do not silently reset.
- Readiness verdict names every unfinished gate. Separate basic timed-reminder readiness from optional integrations and movement/place readiness.
