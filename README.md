# Alarm Companion

Alarm Companion schedules native Android alarms and reminders with a Cloudflare backend. Each installation uses its own cloud account, phone pairing and Android signing key.

## Get started or upgrade

For a new installation, download a source release, extract it, and follow [START_HERE.md](START_HERE.md). Setup includes building a signed APK for the recipient's phone.

For an existing installation, start with the new source release in a fresh private working folder. Keep your previous working folder and any local feature changes. Compare the release tags to see the upstream changes. Reuse your existing private instance profile, Firebase configuration, backend resources and original Android signing key. Follow the configuration, migration and verification steps in [CODEX_SETUP.md](CODEX_SETUP.md). Preserve existing feature settings on the Worker and handset. Install an upgrade in place after the checks pass. The optional capacity monitor uses the instance's own analytics authorization. A local collector can select its Wrangler profile with `ALARM_WRANGLER_PROFILE`.

## Share an improvement

Open a branch in a clean clone or fork of [the shared repository](https://github.com/coolnameplaceholder/alarm-companion-shared). Port only the changed product code and tests from your private working folder. Open a pull request against `main`, explain what changed, and include the checks you ran. Either person can propose a feature or fix. The maintainer reviews it, incorporates accepted changes in the next checksummed source release, and publishes it for both installations. Each person chooses when to deploy. Subscribe to **Watch → Custom → Releases** on GitHub for upgrade notifications.

If you already changed the November 25 starter, use the `starter-2026-11-25` tag to identify your changes before moving to a newer release. Keep generated account configuration, keys, location records, alarms and private logs in the deployment folder.
