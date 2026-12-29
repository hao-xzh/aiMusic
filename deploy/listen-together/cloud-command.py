"""Compose scoped Cloud Assistant commands without sending the private host code."""

import argparse
import base64
import gzip
import hashlib
import os
from pathlib import Path
import re
import secrets
import stat
import sys


DEPLOY = Path(__file__).resolve().parent
REPO = DEPLOY.parents[1]
SOURCE = REPO / "services/listen-together"
HOST_CODE = REPO / "output/listen-together/host-code.txt"
DESTINATION = Path("/opt/pipo-listen-together/staging")
FILES = ("server.py", "public/index.html", "public/app.js", "public/style.css")


def host_fingerprint():
    HOST_CODE.parent.mkdir(mode=0o700, exist_ok=True)
    try:
        fd = os.open(HOST_CODE, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
    except FileExistsError:
        pass
    else:
        with os.fdopen(fd, "w", encoding="ascii") as file:
            file.write(secrets.token_urlsafe(32) + "\n")
    status = HOST_CODE.lstat()
    if not stat.S_ISREG(status.st_mode) or stat.S_IMODE(status.st_mode) != 0o600:
        raise SystemExit("Host code must be a regular file with mode 0600.")
    code = HOST_CODE.read_bytes().strip()
    if not re.fullmatch(rb"[A-Za-z0-9_-]{43}", code):
        raise SystemExit("Host code must be a 32-byte URL-safe token.")
    return hashlib.sha256(code).hexdigest()


def stage_files(files):
    lines = [
        "#!/bin/bash",
        "set -euo pipefail",
        "umask 077",
        f"install -d -m 0700 '{DESTINATION}' '{DESTINATION / 'public'}'",
    ]
    for name in files:
        source = SOURCE / name
        target = DESTINATION / name
        encoded = base64.b64encode(gzip.compress(source.read_bytes(), mtime=0)).decode("ascii")
        lines.extend([
            f"base64 --decode <<'PIPO_FILE' | gzip --decompress > '{target}.new'",
            encoded,
            "PIPO_FILE",
            f"mv -f '{target}.new' '{target}'",
            f"wc -c '{target}'",
        ])
    return "\n".join(lines) + "\n"


def cloud_command(action):
    if action == "server":
        return stage_files(FILES[:1])
    if action == "live-source":
        return stage_files(("live.py",))
    if action == "live-start":
        return (DEPLOY / "live-start.sh").read_text()
    if action in {"live-route", "live-route-preview", "live-route-rollback"}:
        route = (DEPLOY / "live-route.py").read_text()
        mode = action.removeprefix("live-route-") if action != "live-route" else "apply"
        return f"#!/bin/bash\nset -euo pipefail\npython3 - {mode} <<'PIPO_LIVE_ROUTE'\n{route}PIPO_LIVE_ROUTE\n"
    if action == "browser-script":
        return stage_files(("public/app.js",))
    if action == "public":
        return stage_files(("public/index.html", "public/style.css"))
    if action == "prepare":
        return (DEPLOY / "prepare.sh").read_text()
    script = (DEPLOY / "activate.sh").read_text()
    return (
        "#!/bin/bash\n"
        f"bash -s 3<<'PIPO_CONFIG' <<'PIPO_ACTIVATE'\n{host_fingerprint()}\nPIPO_CONFIG\n"
        + script
        + "PIPO_ACTIVATE\n"
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "action", choices=[
            "preview", "prepare", "server", "browser-script", "public", "activate",
            "live-preview", "live-source", "live-start", "live-route-preview", "live-route",
            "live-route-rollback",
        ],
    )
    args = parser.parse_args()
    if args.action == "preview":
        for name in FILES:
            source = SOURCE / name
            print(f"{source} -> {DESTINATION / name} ({source.stat().st_size} bytes)")
        return
    if args.action == "live-preview":
        source = SOURCE / "live.py"
        staged = DESTINATION / "live.py"
        print(f"{source} -> {staged} ({source.stat().st_size} bytes)")
        print(f"{staged} -> /opt/pipo-listen-together/live/live.py")
        print(f"{DEPLOY / 'live-start.sh'} -> /etc/systemd/system/pipo-listen-together-live.service (embedded unit)")
        print(f"{DEPLOY / 'live-route.py'} -> /etc/pipo-listen-together/Caddyfile (+ /listen-live/* on 127.0.0.1:8790)")
        return
    command = cloud_command(args.action).encode()
    if len(base64.b64encode(command)) > 24 * 1024:
        raise SystemExit("Command exceeds the immediate Cloud Assistant Base64 size limit.")
    sys.stdout.buffer.write(command)


if __name__ == "__main__":
    main()
