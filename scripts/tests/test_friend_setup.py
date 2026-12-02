import contextlib
import hashlib
import importlib.util
import io
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

SCRIPT = Path(__file__).resolve().parents[1] / 'friend-setup.py'
spec = importlib.util.spec_from_file_location('friend_setup', SCRIPT)
setup = importlib.util.module_from_spec(spec)
spec.loader.exec_module(setup)

PROFILE = dict(label='Friend Alarm Companion', origin='https://friend-alarms.friend-instance.workers.dev', workerName='friend-alarms',
               cloudflareAccountId='a' * 32, ownerGithubId='12345678', githubClientId='testclient123',
               googleEmail='friend@example.org', databaseId='11111111-2222-4333-8444-555555555555',
               oauthKvId='b' * 32, firebaseProjectId='friend-instance', timezone='America/New_York')

class SetupTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        (self.root / 'FRIEND_KIT.json').write_text(json.dumps(dict(format=1, source_commit='a' * 40)))
        digest = hashlib.sha256((self.root / 'FRIEND_KIT.json').read_bytes()).hexdigest()
        (self.root / 'SHA256SUMS').write_text(digest + '  FRIEND_KIT.json\n')
        self.quiet = contextlib.redirect_stdout(io.StringIO())
        self.quiet.__enter__()
        self.addCleanup(self.quiet.__exit__, None, None, None)

    def configure(self): setup.configure(self.root, dict(PROFILE))

    def firebase(self, project='friend-instance', package='com.openai.alarmcompanion'):
        (self.root / 'app').mkdir(exist_ok=True)
        (self.root / 'app/google-services.json').write_text(json.dumps(dict(project_info=dict(project_id=project), client=[dict(client_info=dict(android_client_info=dict(package_name=package)))])))

    def test_config_pins_all_components_and_does_not_enable_optional_output(self):
        self.configure()
        w = json.loads((self.root / 'bridge-worker/wrangler.jsonc').read_text())
        self.assertEqual(w['main'], 'src/index.ts')
        self.assertEqual(w['vars']['ORIGIN'], PROFILE['origin'])
        self.assertEqual(w['vars']['OWNER_GITHUB_ID'], PROFILE['ownerGithubId'])
        self.assertEqual(w['vars']['GOOGLE_AUTHORIZED_EMAIL'], PROFILE['googleEmail'])
        self.assertEqual(w['vars']['CONDITIONAL_WALKING_LIVE_ENABLED'], 'false')
        self.assertNotIn('GOOGLE_SHEETS_SPREADSHEET_ID', w['vars'])
        self.assertEqual(w['triggers']['crons'], ['* * * * *'])
        self.assertFalse(w['preview_urls'])
        self.assertIn(PROFILE['origin'], (self.root / 'instance.properties').read_text())

    def test_same_profile_is_idempotent(self):
        self.configure()
        before = (self.root / 'bridge-worker/wrangler.jsonc').read_bytes()
        self.configure()
        self.assertEqual(before, (self.root / 'bridge-worker/wrangler.jsonc').read_bytes())

    def test_partial_configure_recovers_without_remote_calls(self):
        self.configure()
        (self.root / 'instance.properties').unlink()
        self.configure()
        self.assertTrue((self.root / 'instance.properties').exists())

    def test_original_checkout_is_rejected(self):
        (self.root / 'FRIEND_KIT.json').unlink()
        with self.assertRaisesRegex(ValueError, 'original'): self.configure()
        self.assertFalse((self.root / 'instance.properties').exists())

    def test_identity_change_is_not_silently_applied(self):
        self.configure()
        changed = dict(PROFILE, ownerGithubId='998877')
        with self.assertRaisesRegex(ValueError, 'already bound'): setup.configure(self.root, changed)

    def test_secrets_and_unknown_fields_rejected(self):
        for key in ['refreshToken', 'githubClientSecret', 'password', 'extra']:
            with self.subTest(key=key), self.assertRaises(ValueError): setup.validate(dict(PROFILE, **{key: 'not-a-real-secret'}))

    def test_unsafe_origins_rejected(self):
        for origin in ['http://wrong.test', 'https://example.com', 'https://x.invalid', 'https://host:443', 'https://u:p@host.test', 'https://ok.workers.dev/path', 'https://ok.workers.dev?key=bad', 'https://ok.workers.dev/', 'https://UPPER.workers.dev']:
            with self.subTest(origin=origin), self.assertRaises(ValueError): setup.validate(dict(PROFILE, origin=origin))

    def test_invalid_identity_resource_and_timezone_rejected(self):
        for key, value in [('ownerGithubId', 'username'), ('oauthKvId', '../bad'), ('databaseId', 'old-database'), ('googleEmail', 'UPPER@example.org'), ('timezone', 'not/a/zone'), ('label', 'name\nkey=bad')]:
            with self.subTest(key=key), self.assertRaises(ValueError): setup.validate(dict(PROFILE, **{key: value}))

    def test_sheet_is_exact_opt_in(self):
        p = dict(PROFILE, spreadsheetId='specific_sheet_12345678901234567890', sheetTab='Raw')
        setup.configure(self.root, p)
        w = json.loads((self.root / 'bridge-worker/wrangler.jsonc').read_text())
        self.assertEqual(w['vars']['GOOGLE_SHEETS_SPREADSHEET_ID'], p['spreadsheetId'])

    def test_missing_firebase_not_ready(self):
        self.configure()
        with self.assertRaisesRegex(ValueError, 'Firebase Android config missing'): setup.check(self.root)

    def test_wrong_firebase_project_rejected(self):
        self.configure(); self.firebase(project='somebody-elses-project')
        with self.assertRaisesRegex(ValueError, 'project does not match'): setup.check(self.root)

    def test_wrong_firebase_package_rejected(self):
        self.configure(); self.firebase(package='wrong.package')
        with self.assertRaisesRegex(ValueError, 'application ID'): setup.check(self.root)

    def test_config_drift_rejected(self):
        self.configure(); self.firebase()
        (self.root / 'instance.properties').write_text('bridgeUrl=https://wrong.workers.dev\n')
        with self.assertRaisesRegex(ValueError, 'drift'): setup.check(self.root)

    def test_complete_local_check(self):
        self.configure(); self.firebase()
        self.assertEqual(setup.check(self.root), PROFILE)

    def test_wrong_worker_hostname_rejected(self):
        with self.assertRaisesRegex(ValueError, 'workerName'):
            setup.validate(dict(PROFILE, origin='https://unrelated.friend-instance.workers.dev'))

    def test_modified_source_identity_rejected(self):
        self.configure(); self.firebase()
        (self.root / 'FRIEND_KIT.json').write_text(json.dumps(dict(format=1, source_commit='b' * 40)))
        with self.assertRaisesRegex(ValueError, 'differs'):
            setup.check(self.root)

    def test_authenticated_wrong_account_rejected(self):
        self.configure(); self.firebase()
        def response(value):
            import subprocess
            return subprocess.CompletedProcess([], 0, json.dumps(value), '')
        with patch.object(setup.subprocess, 'run', side_effect=[response(dict(accounts=[dict(id='c' * 32)]))]):
            with self.assertRaisesRegex(ValueError, 'Cloudflare'): setup.verify_accounts(self.root)
        with patch.object(setup.subprocess, 'run', side_effect=[response(dict(accounts=[dict(id='a' * 32)])), response(dict(id=87654321))]):
            with self.assertRaisesRegex(ValueError, 'GitHub'): setup.verify_accounts(self.root)

if __name__ == '__main__': unittest.main()
