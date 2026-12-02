#!/usr/bin/env python3
"""Local, deterministic instance binding. Never deploys, creates resources, or handles secrets."""
import argparse
import hashlib
import json
import re
import subprocess
import sys
from pathlib import Path
from urllib.parse import urlsplit
from zoneinfo import ZoneInfo

ROOT = Path(__file__).resolve().parents[1]
REQUIRED = {'label', 'origin', 'workerName', 'cloudflareAccountId', 'ownerGithubId',
            'githubClientId', 'googleEmail', 'databaseId', 'oauthKvId', 'firebaseProjectId', 'timezone'}
OPTIONAL = {'spreadsheetId', 'sheetTab'}

def validate(p):
    if not isinstance(p, dict) or set(p) - REQUIRED - OPTIONAL or REQUIRED - set(p):
        raise ValueError('Use exactly the non-secret fields in instance.example.json; secrets are not accepted.')
    if any(not isinstance(v, str) or not v or any(ord(c) < 32 for c in v) for v in p.values()):
        raise ValueError('Instance fields must be nonempty text without control characters.')
    if not re.fullmatch(r'[A-Za-z0-9 _-]{1,48}', p['label']): raise ValueError('Invalid label')
    if not re.fullmatch(r'[a-z][a-z0-9-]{2,50}', p['workerName']): raise ValueError('Invalid Worker name')
    u = urlsplit(p['origin'])
    if u.scheme != 'https' or u.username or u.password or u.port or u.path or u.query or u.fragment or not u.hostname:
        raise ValueError('origin must be a bare HTTPS origin without path, port, or credentials.')
    if not re.fullmatch(r'[a-z0-9-]+(?:\.[a-z0-9-]+)+', u.hostname) or p['origin'] != 'https://' + u.hostname:
        raise ValueError('Invalid origin hostname')
    if u.hostname.endswith(('.invalid', '.example', '.test')) or u.hostname in ('example.com', 'localhost'):
        raise ValueError('Replace the example origin with your own Worker origin.')
    if not re.fullmatch(re.escape(p['workerName']) + r'\.[a-z0-9-]+\.workers\.dev', u.hostname):
        raise ValueError('Use https://<workerName>.<your-subdomain>.workers.dev; custom-domain routing is not configured by this kit.')
    for k in ['cloudflareAccountId', 'oauthKvId']:
        if not re.fullmatch(r'[0-9a-f]{32}', p[k]): raise ValueError('Invalid ' + k)
    if not re.fullmatch(r'[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}', p['databaseId']): raise ValueError('Invalid databaseId')
    if not re.fullmatch(r'[1-9][0-9]{0,19}', p['ownerGithubId']): raise ValueError('Use GitHub numeric user ID, not username.')
    if not re.fullmatch(r'[A-Za-z0-9.]{8,80}', p['githubClientId']): raise ValueError('Invalid githubClientId')
    if not re.fullmatch(r'[a-z0-9.!#$%&\x27*+/=?^_`{|}~-]+@[a-z0-9.-]+\.[a-z]{2,}', p['googleEmail']):
        raise ValueError('googleEmail must be the exact lowercase Google account email.')
    if not re.fullmatch(r'[a-z][a-z0-9-]{4,28}[a-z0-9]', p['firebaseProjectId']): raise ValueError('Invalid firebaseProjectId')
    if 'spreadsheetId' in p and not re.fullmatch(r'[A-Za-z0-9_-]{20,160}', p['spreadsheetId']): raise ValueError('Invalid spreadsheetId')
    if len(p.get('sheetTab', '')) > 80: raise ValueError('Sheet tab too long')
    try: ZoneInfo(p['timezone'])
    except (KeyError, ValueError): raise ValueError('Use an installed IANA timezone.')
    return p

def marker(root):
    path = root / 'FRIEND_KIT.json'
    if not path.is_file() or json.loads(path.read_text()).get('format') != 1:
        raise ValueError('This command only operates inside an exported starter kit, never the original production checkout.')
    return json.loads(path.read_text())

def verify_sources(root):
    """Do not stamp the exported source commit onto subsequently edited code."""
    marker(root)
    manifest = root / 'SHA256SUMS'
    if not manifest.is_file(): raise ValueError('Export checksums missing; use an intact starter kit.')
    for line in manifest.read_text().splitlines():
        digest, separator, name = line.partition('  ')
        if not separator or not re.fullmatch(r'[0-9a-f]{64}', digest) or Path(name).is_absolute() or '..' in Path(name).parts:
            raise ValueError('Invalid export checksum manifest.')
        if name == 'bridge-worker/src/instance-config.ts': continue  # checked against the exact rendered profile
        if not (name.startswith(('app/', 'common/', 'gradle/', 'bridge-worker/', 'scripts/', 'config/')) or name in {'build.gradle.kts', 'settings.gradle.kts', 'gradle.properties', 'FRIEND_KIT.json'}): continue
        path = root / name
        if not path.is_file() or path.is_symlink() or hashlib.sha256(path.read_bytes()).hexdigest() != digest:
            raise ValueError('Source differs from the exported checkpoint: ' + name + '. Review and export a new kit; do not stamp an old commit on edited code.')

def outputs(p, commit):
    variables = dict(ORIGIN=p['origin'], OWNER_GITHUB_ID=p['ownerGithubId'], GITHUB_CLIENT_ID=p['githubClientId'],
                     GOOGLE_AUTHORIZED_EMAIL=p['googleEmail'], CONDITIONAL_LIVE_ENABLED='false',
                     CONDITIONAL_WALKING_LIVE_ENABLED='false', WORKER_SOURCE_COMMIT=commit)
    if 'spreadsheetId' in p:
        variables.update(GOOGLE_SHEETS_SPREADSHEET_ID=p['spreadsheetId'], GOOGLE_SHEETS_RAW_TAB=p.get('sheetTab', 'Alarm Companion Raw'), GOOGLE_SHEETS_TIMEZONE=p['timezone'])
    config = dict(name=p['workerName'], main='src/index.ts', account_id=p['cloudflareAccountId'],
                  compatibility_date='2026-09-24', compatibility_flags=['nodejs_compat', 'global_fetch_strictly_public'],
                  preview_urls=False, workers_dev=True, version_metadata={'binding': 'CF_VERSION_METADATA'},
                  triggers={'crons': ['* * * * *']}, vars=variables,
                  d1_databases=[dict(binding='ALARM_DB', database_name=p['workerName'], database_id=p['databaseId'], migrations_dir='migrations')],
                  kv_namespaces=[dict(binding='OAUTH_KV', id=p['oauthKvId'])])
    pins = '// Generated immutable instance pins. No secrets.\n' + ''.join(
        f'export const {name}: string = {json.dumps(p[key])};\n' for name, key in
        [('ORIGIN', 'origin'), ('OWNER_GITHUB_ID', 'ownerGithubId'), ('GOOGLE_AUTHORIZED_EMAIL', 'googleEmail')])
    android = f"bridgeUrl={p['origin']}\ngoogleEmail={p['googleEmail']}\nlabel={p['label']}\n"
    return {'bridge-worker/wrangler.jsonc': json.dumps(config, indent=2) + '\n',
            'bridge-worker/src/instance-config.ts': pins, 'instance.properties': android}

def configure(root, p):
    meta = marker(root)
    p = validate(p)
    state = root / '.friend-setup/profile.json'
    if state.exists() and json.loads(state.read_text()) != p:
        raise ValueError('This kit is already bound to another configuration. Use a fresh kit for another instance; review intentional integration changes explicitly.')
    desired = outputs(p, meta['source_commit'])
    # Profile first: interruption is recoverable by repeating the exact command.
    state.parent.mkdir(mode=0o700, exist_ok=True)
    temporary_state = state.with_suffix('.tmp')
    # No partially-written profile can strand an interrupted configuration.
    with temporary_state.open('w') as stream:
        temporary_state.chmod(0o600)
        stream.write(json.dumps(p, indent=2) + '\n')
    temporary_state.replace(state)
    for name, content in desired.items():
        path = root / name
        path.parent.mkdir(parents=True, exist_ok=True)
        temporary = path.with_name(path.name + '.setup-tmp')
        temporary.write_text(content)
        temporary.replace(path)
    print('Bound local source and Android configuration. Nothing deployed. Repeat safely to resume.')

def check(root):
    meta = marker(root)
    verify_sources(root)
    state = root / '.friend-setup/profile.json'
    if not state.exists(): raise ValueError('Not configured. Fill instance.json, then run configure.')
    p = validate(json.loads(state.read_text()))
    for name, expected in outputs(p, meta['source_commit']).items():
        if (root / name).read_text() != expected: raise ValueError('Configuration drift: ' + name + '; review before proceeding.')
    path = root / 'app/google-services.json'
    if not path.exists(): raise ValueError('Firebase Android config missing: copy your own google-services.json to app/. Fast remote sync is not ready.')
    data = json.loads(path.read_text())
    if data.get('project_info', {}).get('project_id') != p['firebaseProjectId']:
        raise ValueError('Firebase project does not match the pinned instance.')
    if not any(c.get('client_info', {}).get('android_client_info', {}).get('package_name') == 'com.openai.alarmcompanion' for c in data.get('client', [])):
        raise ValueError('Firebase config does not contain this Android application ID.')
    print('Local bindings and Firebase package/project match. Cloud permissions, secret identity, phone pairing and delivery still require acceptance.')
    return p

def verify_accounts(root):
    p = check(root)
    # Read-only; authentication output stays in memory and is never echoed.
    worker = root / 'bridge-worker'
    wrangler = worker / 'node_modules/.bin/wrangler'
    def read(command, cwd):
        result = subprocess.run(command, cwd=cwd, capture_output=True, text=True)
        if result.returncode: raise ValueError('Authentication inspection failed; sign in interactively to your own account and retry.')
        try: return json.loads(result.stdout)
        except ValueError: raise ValueError('Unexpected authentication response; no actions taken.')
    who = read([str(wrangler), 'whoami', '--json'], worker)
    if p['cloudflareAccountId'] not in {str(a.get('id')) for a in who.get('accounts', [])}:
        raise ValueError('Cloudflare account membership mismatch.')
    github = read(['gh', 'api', '--hostname', 'github.com', 'user'], root)
    if str(github.get('id')) != p['ownerGithubId']: raise ValueError('GitHub authenticated owner mismatch.')
    print('Authenticated GitHub identity and Cloudflare account membership verified. Read-only check; no resources changed.')

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action', choices=['configure', 'check', 'verify-accounts'])
    parser.add_argument('profile', nargs='?')
    args = parser.parse_args()
    try:
        if args.action == 'configure':
            if not args.profile: raise ValueError('configure needs a non-secret instance.json path')
            configure(ROOT, json.loads(Path(args.profile).read_text()))
        elif args.action == 'check': check(ROOT)
        else: verify_accounts(ROOT)
    except (ValueError, OSError, KeyError) as error:
        # Errors never include credential contents or subprocess output.
        print('Setup stopped: ' + str(error), file=sys.stderr)
        return 2
    return 0

if __name__ == '__main__': sys.exit(main())
