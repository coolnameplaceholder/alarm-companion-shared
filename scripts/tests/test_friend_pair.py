import hashlib
import importlib.util
import io
import json
import sqlite3
import subprocess
import unittest
from pathlib import Path
from unittest.mock import Mock, patch

ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / 'scripts/friend-pair.py'
spec = importlib.util.spec_from_file_location('friend_pair', SCRIPT)
pairing = importlib.util.module_from_spec(spec)
spec.loader.exec_module(pairing)

CODE = '0123456789abcdef0123456789abcdef0123'
DIGEST = hashlib.sha256(CODE.encode('ascii')).hexdigest()


class PrivateTerminal(io.StringIO):
    def isatty(self):
        return True


class PairingTest(unittest.TestCase):
    def test_existing_pairing_table_stores_only_digest_and_expires_in_five_minutes(self):
        db = sqlite3.connect(':memory:')
        self.addCleanup(db.close)
        db.executescript((ROOT / 'bridge-worker/migrations/0001_initial.sql').read_text())
        setup = Mock()

        def execute(command, **options):
            setup.verify_accounts.assert_called_once_with(ROOT)
            self.assertEqual(options['cwd'], ROOT / 'bridge-worker')
            self.assertTrue(options['capture_output'])
            self.assertEqual(options['stdin'], subprocess.DEVNULL)
            self.assertEqual(command[1:-1], ['d1', 'execute', 'ALARM_DB', '--config',
                             str(ROOT / 'bridge-worker/wrangler.jsonc'), '--remote', '--json', '--command'])
            self.assertNotIn(CODE, ' '.join(command))
            db.execute(command[-1])
            return subprocess.CompletedProcess(command, 0, json.dumps([{'success': True}]), '')

        with patch.object(pairing, 'load_setup', return_value=setup), \
             patch.object(pairing.secrets, 'token_hex', return_value=CODE) as mint, \
             patch.object(pairing.subprocess, 'run', side_effect=execute):
            self.assertEqual(pairing.create_pairing_code(ROOT), CODE)
        mint.assert_called_once_with(18)
        digest, expiration, redeemed, created = db.execute('SELECT * FROM pairing_tokens').fetchone()
        self.assertEqual((digest, expiration - created, redeemed), (DIGEST, 300, None))
        consume = 'UPDATE pairing_tokens SET used_at=? WHERE token_hash=? AND used_at IS NULL AND expires_at>=?'
        self.assertEqual(db.execute(consume, (expiration + 1, digest, expiration + 1)).rowcount, 0)
        self.assertEqual(db.execute(consume, (created + 1, digest, created + 1)).rowcount, 1)
        self.assertEqual(db.execute(consume, (created + 2, digest, created + 2)).rowcount, 0)

    def test_account_mismatch_stops_before_mint_or_remote_sql(self):
        setup = Mock()
        setup.verify_accounts.side_effect = ValueError('Cloudflare account membership mismatch.')
        with patch.object(pairing, 'load_setup', return_value=setup), \
             patch.object(pairing.secrets, 'token_hex') as mint, \
             patch.object(pairing.subprocess, 'run') as execute:
            with self.assertRaisesRegex(ValueError, 'membership mismatch'):
                pairing.create_pairing_code(ROOT)
        mint.assert_not_called()
        execute.assert_not_called()

    def test_raw_code_is_displayed_only_after_confirmed_insert(self):
        for return_code, stdout in [(1, CODE), (0, '[{"success":false}]'), (0, CODE)]:
            with self.subTest(return_code=return_code, stdout=stdout):
                out = PrivateTerminal()
                err = io.StringIO()
                result = subprocess.CompletedProcess([], return_code, stdout, CODE)
                with patch.object(pairing.sys, 'stdin', PrivateTerminal()), \
                     patch.object(pairing.sys, 'stdout', out), patch.object(pairing.sys, 'stderr', err), \
                     patch.object(pairing, 'load_setup', return_value=Mock()), \
                     patch.object(pairing.secrets, 'token_hex', return_value=CODE), \
                     patch.object(pairing.subprocess, 'run', return_value=result):
                    self.assertEqual(pairing.main(['--create-pairing-code']), 2)
                self.assertNotIn(CODE, out.getvalue() + err.getvalue())
                self.assertIn('D1 did not confirm', err.getvalue())

        out = PrivateTerminal()
        with patch.object(pairing.sys, 'stdin', PrivateTerminal()), patch.object(pairing.sys, 'stdout', out), \
             patch.object(pairing, 'create_pairing_code', return_value=CODE):
            self.assertEqual(pairing.main(['--create-pairing-code']), 0)
        self.assertIn(CODE, out.getvalue())

    def test_noninteractive_or_missing_explicit_flag_blocks_mutation(self):
        with patch.object(pairing.sys, 'stdin', io.StringIO()), patch.object(pairing.sys, 'stdout', PrivateTerminal()), \
             patch.object(pairing.sys, 'stderr', io.StringIO()), patch.object(pairing, 'create_pairing_code') as mint:
            self.assertEqual(pairing.main(['--create-pairing-code']), 2)
            with self.assertRaises(SystemExit) as failure:
                pairing.main([])
            self.assertEqual(failure.exception.code, 2)
        mint.assert_not_called()


if __name__ == '__main__':
    unittest.main()
