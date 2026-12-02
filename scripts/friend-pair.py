#!/usr/bin/env python3
"""Create a one-use phone pairing code in the configured recipient's D1 database."""
import argparse
import hashlib
import importlib.util
import json
import secrets
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]


def load_setup(root):
    spec = importlib.util.spec_from_file_location('friend_setup', root / 'scripts/friend-setup.py')
    setup = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(setup)
    return setup


def create_pairing_code(root):
    load_setup(root).verify_accounts(root)
    code = secrets.token_hex(18)
    digest = hashlib.sha256(code.encode('ascii')).hexdigest()
    # The CLI argument carries only the stored digest. Wrangler's --file
    # uses a D1 import that takes the database offline, even for one INSERT.
    sql = (
        'INSERT INTO pairing_tokens (token_hash, expires_at, created_at) '
        f"VALUES ('{digest}', unixepoch('now') + 300, unixepoch('now'));"
    )
    worker = root / 'bridge-worker'
    command = [str(worker / 'node_modules/.bin/wrangler'), 'd1', 'execute', 'ALARM_DB',
               '--config', str(worker / 'wrangler.jsonc'), '--remote', '--json', '--command', sql]
    try:
        result = subprocess.run(command, cwd=worker, stdin=subprocess.DEVNULL, capture_output=True,
                                text=True, timeout=60)
        rows = json.loads(result.stdout) if result.returncode == 0 else None
    except (OSError, ValueError, subprocess.TimeoutExpired):
        rows = None
    if not isinstance(rows, list) or len(rows) != 1 or not isinstance(rows[0], dict) or rows[0].get('success') is not True:
        raise ValueError('D1 did not confirm the pairing record. Check the recipient database and retry.')
    return code


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--create-pairing-code', action='store_true', required=True,
                        help='Authorize one insert in the configured recipient database.')
    parser.parse_args(argv)
    if not (sys.stdin.isatty() and sys.stdout.isatty()):
        print('Pairing stopped. Run this command in the recipient’s private interactive terminal.', file=sys.stderr)
        return 2
    try:
        code = create_pairing_code(ROOT)
    except (KeyError, ValueError, OSError) as error:
        print('Pairing stopped. ' + str(error), file=sys.stderr)
        return 2
    print(f'Enter this code on the phone within five minutes. It can be used once.\n{code}', flush=True)
    return 0


if __name__ == '__main__':
    sys.exit(main())
