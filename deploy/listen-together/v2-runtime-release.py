"""Switch a running v2 release and its approved web files without changing Caddy."""

import argparse
import base64
import fcntl
import gzip
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import time

BASE = Path('/opt/pipo-listen-together')
V2 = BASE / 'v2'
LIVE = BASE / 'app/public'
UNIT = 'pipo-listen-together-v2.service'
CONFIG = Path('/etc/pipo-listen-together/Caddyfile')
STATE = Path('/var/lib/pipo-listen-together-v2/room.json')
ORIGIN = 'https://8.166.101.20'
HEALTH = '/together/v2/health'
FILES = ('index.html', 'app.js', 'style.css')


def command(*args):
    return subprocess.run(args, check=True, capture_output=True, timeout=18).stdout


def curl(path, *, loopback=False, post=False):
    target = 'http://127.0.0.1:8791' if loopback else ORIGIN
    relay = () if loopback else ('--connect-to', '8.166.101.20:443:127.0.0.1:443')
    method = ('-H', 'Content-Type: application/json', '--data-binary', '{}') if post else ()
    content, code, tls = command('curl', '--noproxy', '*', '-sS', '--max-time', '5',
                                 '-H', 'Accept-Encoding: identity', *relay, *method,
                                 '-w', '\n%{http_code}\n%{ssl_verify_result}', target + path).rsplit(b'\n', 2)
    return int(code), int(tls), content


def check_service(release):
    for _ in range(16):
        try:
            local = curl(HEALTH, loopback=True)
            if local[0] == 200 and json.loads(local[2]) == {'status': 'ok', 'mode': 'server'}:
                break
        except (OSError, subprocess.SubprocessError, ValueError):
            pass
        time.sleep(.3)
    else:
        raise RuntimeError('V2 loopback health failed')
    pid = int(command('systemctl', 'show', UNIT, '-pMainPID', '--value'))
    if (pid < 2 or (Path('/proc') / str(pid) / 'cwd').resolve(strict=True) != release or
            {row.split()[3] for row in command('ss', '-H', '-lnt', 'sport = :8791').decode().splitlines()}
            != {'127.0.0.1:8791'}):
        raise RuntimeError('V2 process does not match the selected loopback release')
    if curl('/together/v2/rooms', loopback=True, post=True)[0] != 401:
        raise RuntimeError('V2 creator credential gate failed')
    for path in ('/health', '/listen-live/health', HEALTH):
        if curl(path)[:2] != (200, 0):
            raise RuntimeError('HTTPS health failed')
    print(f'V2 process {pid} from {release.name} is healthy, loopback only, credential gate 401.', flush=True)


def check_web(release):
    for path, name in zip(('/', '/app.js', '/style.css'), FILES):
        code, tls, content = curl(path)
        if (code, tls) != (200, 0) or content != (release / 'public' / name).read_bytes():
            raise RuntimeError(f'HTTPS asset verification failed for {name}')
        print(f'{name} HTTPS 200, TLS verified, exact {len(content)} bytes.', flush=True)


def quiet_room():
    if STATE.is_symlink():
        raise RuntimeError('Unexpected symlink at v2 state')
    try:
        raw = STATE.read_bytes()
    except FileNotFoundError:
        return None, None
    state = json.loads(raw)
    touched = state.get('touched')
    if (state.get('intent') is not False or type(touched) not in (float, int) or
            not 300 <= time.time() - touched <= 86400 or not isinstance(state.get('id'), str)):
        raise RuntimeError('Production v2 activity or unknown room state. Upgrade stopped.')
    return (state['id'], touched), raw


def save_private(path, raw):
    descriptor = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    with os.fdopen(descriptor, 'wb') as stream:
        stream.write(raw)
        stream.flush()
        os.fsync(stream.fileno())


def select(release):
    with tempfile.TemporaryDirectory(prefix='.v2-current-', dir=V2) as private:
        candidate = Path(private) / 'current'
        candidate.symlink_to(release)
        candidate.replace(V2 / 'current')


def rollback_state(backup):
    if not STATE.is_file() or STATE.is_symlink():
        return
    raw = STATE.read_bytes()
    state = json.loads(raw)
    if 'waiting_for_next' not in state:
        return
    if not backup.exists():
        save_private(backup, raw)
    del state['waiting_for_next']
    owner = STATE.stat()
    with tempfile.NamedTemporaryFile(dir=STATE.parent, prefix='.room-') as stream:
        staged = Path(stream.name + '.restore')
        try:
            with staged.open('xb') as output:
                output.write(json.dumps(state, separators=(',', ':')).encode())
                output.flush()
                os.fsync(output.fileno())
                os.fchown(output.fileno(), owner.st_uid, owner.st_gid)
            staged.replace(STATE)
        finally:
            staged.unlink(missing_ok=True)


def prepare(previous, release, transaction, web):
    for directory in (LIVE, previous / 'public', release / 'public'):
        if {member.name for member in directory.iterdir()} != set(FILES):
            raise RuntimeError('Unexpected file in public directory')
    with tempfile.TemporaryDirectory(prefix='.v2-publish-', dir=transaction.parent) as private:
        stage = Path(private) / 'transaction'
        assets = stage / 'public'
        assets.mkdir(parents=True, mode=0o755)
        for name in FILES:
            old = LIVE / name
            new = release / 'public' / name
            if any(path.is_symlink() or not path.is_file() for path in (old, new)):
                raise RuntimeError('Nonregular public asset')
            shutil.copyfile(new, assets / name)
            (assets / name).chmod(0o644)
        assets.chmod(0o755)
        if assets.stat().st_dev != LIVE.stat().st_dev:
            raise RuntimeError('Static release must use the same filesystem')
        (stage / 'state.json').write_text(json.dumps([web.directory_identity(LIVE), web.directory_identity(assets)]))
        stage.rename(transaction)


def operate(action, from_id, to_id, web):
    os.umask(0o077)
    previous = V2 / 'releases' / from_id
    release = V2 / 'releases' / to_id
    transaction = V2 / 'promotion' / f'{from_id}-to-{to_id}'
    candidate = transaction / 'public'
    original, target = (release, previous) if action == 'rollback' else (previous, release)
    with (LIVE.parent / '.web-release.lock').open('a') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        if (V2 / 'current').resolve(strict=True) != original:
            raise RuntimeError('Current runtime does not match the requested change')
        if not all((version / '.release.json').is_file() for version in (previous, release)):
            raise RuntimeError('Expected two staged immutable releases')
        room_stamp, _ = quiet_room()
        print('Production room is absent or quiescent. Private state is retained.', flush=True)
        check_service(original)
        check_web(original)
        for name in FILES:
            src = target / 'public' / name
            old = LIVE / name
            change = 'same' if src.read_bytes() == old.read_bytes() else 'changed'
            print(f'{src} -> {old}: {src.stat().st_size} B ({change})', flush=True)
        print(f'Rollback directory {transaction}', flush=True)
        if action == 'preview':
            return
        config = CONFIG.read_bytes()
        if not transaction.exists():
            if action == 'rollback':
                raise RuntimeError('No retained web directory for rollback')
            prepare(previous, release, transaction, web)
        old_identity, new_identity = json.loads((transaction / 'state.json').read_bytes())
        expected = (new_identity, old_identity) if action == 'rollback' else (old_identity, new_identity)
        if (web.directory_identity(LIVE), web.directory_identity(candidate)) != expected:
            raise RuntimeError('Public files changed independently')
        switched = False
        stopped = False
        try:
            if quiet_room()[0] != room_stamp:
                raise RuntimeError('Production room changed before stop')
            command('systemctl', 'stop', UNIT)
            stopped = True
            latest, raw = quiet_room()
            if latest != room_stamp:
                raise RuntimeError('Production room changed during stop')
            private_backup = transaction / ('room-before-publish.json' if action == 'publish' else 'room-before-rollback.json')
            if raw is not None and not private_backup.exists():
                save_private(private_backup, raw)
            if action == 'rollback':
                rollback_state(transaction / 'r3-room-before-rollback.json')
            select(target)
            command('systemctl', 'start', UNIT)
            check_service(target)
            web.exchange(LIVE, candidate)
            switched = True
            check_web(target)
            if CONFIG.read_bytes() != config:
                raise RuntimeError('Caddy configuration changed independently')
        except (OSError, RuntimeError, subprocess.SubprocessError, ValueError):
            if switched:
                web.exchange(LIVE, candidate)
            if stopped:
                command('systemctl', 'stop', UNIT)
                if action == 'publish':
                    rollback_state(transaction / 'r3-room-before-rollback.json')
                select(original)
                command('systemctl', 'start', UNIT)
                check_service(original)
                check_web(original)
                print('Restored previously verified runtime and web directory.', flush=True)
            raise
        print(f'{action} verified with unchanged Caddy configuration.', flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action', choices=('preview', 'publish', 'rollback'))
    parser.add_argument('old_version')
    parser.add_argument('new_version')
    args = parser.parse_args()
    release_id = r'[A-Za-z0-9][A-Za-z0-9-]{0,59}'
    if not all(re.fullmatch(release_id, item) for item in (args.old_version, args.new_version)) or args.old_version == args.new_version:
        parser.error('Name two distinct immutable releases')
    directory = Path(__file__).resolve().parent
    def packed(name):
        return base64.b64encode(gzip.compress((directory / name).read_bytes())).decode('ascii')
    script = f'''#!/bin/bash
set -euo pipefail
python3 - <<'PIPO_PAYLOAD'
import base64,gzip,types
web=types.ModuleType('web'); exec(gzip.decompress(base64.b64decode({packed('web-switch.py')!r})), web.__dict__)
runner=types.ModuleType('runner'); exec(gzip.decompress(base64.b64decode({packed('v2-runtime-release.py')!r})), runner.__dict__)
runner.operate({args.action!r}, {args.old_version!r}, {args.new_version!r}, web)
PIPO_PAYLOAD
'''
    with tempfile.TemporaryDirectory() as scratch:
        payload = Path(scratch) / 'runtime-release.sh'
        payload.write_text(script)
        subprocess.run([sys.executable, str(directory / 'v2-cloud.py'), 'run', str(payload), '--timeout',
                        '125', '--label', 'pipo-v2-running-' + args.action], check=True)


if __name__ == '__main__':
    main()
