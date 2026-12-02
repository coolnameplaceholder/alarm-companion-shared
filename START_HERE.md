# Alarm Companion for your phone

This is the existing Alarm Companion app, packaged for a separate owner. It keeps the calendar, reminders, snooze, two urgency levels, widgets, history, media-pause timers, and context-trigger code. The interface adapts to your available screen width; an S25 does not need a different scheduling engine.

**Give this folder to Codex and ask it to follow `CODEX_SETUP.md`.** It contains source, pinned dependencies, tests, setup scripts and the phone setup wizard. It is not a preconfigured APK or a hosted service.

What you will personally need to do:

1. Sign in to your own Cloudflare, GitHub and Firebase/Google accounts when prompted. Enter secrets only in secure local prompts.
2. Connect/unlock your S25 for installation and approve Android permissions in the wizard.
3. Choose whether to connect your own Google Sheet, ChatGPT conversation, and personal places.
4. Test it on your own phone before relying on it. Tests start silently. Audible testing requires your explicit consent and an appropriate time.

Codex should do the engineering: create isolated resources, configure, test, build, verify signatures, install with your approval and check convergence. Setup can pause and resume. A stopped setup does not mean your app is ready.

The package contains no original owner's credentials, alarms, history, locations, ChatGPT conversation, signing key or Git history. Your own backend is required; Sheets and Calendar are optional. Firebase push must be configured for the normal fast remote-update experience. Existing armed reminders run on the phone even when offline.

Use `ACCEPTANCE.md` as the release checklist. Keep the signing key and your resource IDs backed up privately: you need the same key for later updates without losing app data. Your cloud services may have charges; review their plans. ChatGPT connector availability depends on your own account.
