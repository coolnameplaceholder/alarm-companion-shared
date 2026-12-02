# What was verified before packaging

2026-11-25. Source identity is recorded in `FRIEND_KIT.json`; individual exported files are listed in `SHA256SUMS`. No APK, signing material, original Git history or runtime data is included.

- Original source checkout: **449 Android tests**, **175 Worker tests**, **28 Python setup/pairing/signing/export tests** passed.
- Fresh ZIP extraction, configured only with synthetic recipient identities: **449 Android tests**, **153 Worker tests** passed. The 22 original-account migration/relay tests are intentionally not part of the direct-instance kit; all other Worker tests are included.
- Debug and release builds succeeded; both lint variants had **0 errors, 211 existing warnings**. The validation release APK was unsigned and was not installed or distributed.
- All **14 local D1 migrations** applied successfully; Worker deployment **dry-run** succeeded. No remote migration or deployment was performed.
- Repeating identical configuration worked; private account mismatches, configuration drift and incorrect Firebase project/package were rejected. Supplied profile/build/pairing tests are local or mocked and do not authenticate real recipient accounts.
- Source ZIP checksums and owner/secret exclusion checks passed. The kit omits the original owner's production resources and relay topology; it starts with blank identity pins and no deployable Wrangler config until explicitly configured.
- Native 384dp first-run wizard screenshot was visually inspected. Permission/lifecycle/paired-upgrade behavior has automated coverage. The original owner's phone was not altered. Audible tests: **0**.

This is a tested starter package, **not S25 production acceptance**. The recipient still needs their own cloud resources, credentials, signing key and phone installation. Actual Firebase wake, Google/Sheet OAuth, physical permission flows, background/offline execution, media control and calibrated places require the evidence in `ACCEPTANCE.md`. Google credentials and hardware reliability are not proven by these local tests.
