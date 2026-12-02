#!/usr/bin/env python3
"""Build a recipient release with explicit private signing; no passwords in command arguments."""
import argparse
import getpass
import importlib.util
import os
import subprocess
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--keystore', type=Path, required=True)
    parser.add_argument('--alias', required=True)
    args = parser.parse_args()
    spec = importlib.util.spec_from_file_location('setup', ROOT / 'scripts/friend-setup.py')
    setup = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(setup)
    setup.check(ROOT)
    if not args.keystore.is_file(): raise ValueError('Create your own release key first (see CODEX_SETUP.md).')
    if not sys.stdin.isatty(): raise ValueError('Run in an interactive secure terminal for hidden signing-password entry.')
    if not args.alias.strip(): raise ValueError('A signing-key alias is required.')
    store_password = getpass.getpass('Keystore password (hidden): ')
    if not store_password: raise ValueError('A keystore password is required; refusing an unsigned release.')
    key_password = getpass.getpass('Key password (hidden; Enter = same password): ') or store_password
    env = dict(os.environ)
    # A developer shell may contain the original owner’s release feature flags.
    # This kit intentionally starts with no walking/place output; enable separately only after recipient acceptance.
    env.update(ALARM_WALKING_OUTPUT_ENABLED='false', ALARM_PLACE_OUTPUT_IDS='',
               ALARM_SOURCE_COMMIT=setup.marker(ROOT)['source_commit'],
               ALARM_RELEASE_KEYSTORE=str(args.keystore.resolve()), ALARM_RELEASE_KEY_ALIAS=args.alias,
               ALARM_RELEASE_STORE_PASSWORD=store_password,
               ALARM_RELEASE_KEY_PASSWORD=key_password)
    return subprocess.call([str(ROOT / 'gradlew'), '--no-daemon', '--max-workers=4', 'testDebugUnitTest', 'lintDebug', 'lintRelease', 'assembleRelease'], cwd=ROOT, env=env)

if __name__ == '__main__':
    try: sys.exit(main())
    except (ValueError, OSError) as error:
        print('Build stopped: ' + str(error), file=sys.stderr)
        sys.exit(2)
