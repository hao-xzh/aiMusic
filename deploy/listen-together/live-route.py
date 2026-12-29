"""Preview or gracefully change the single Caddy route for native live audio."""

import json
import os
from pathlib import Path
import re
import stat
import subprocess
import sys
import tempfile
import time


CONFIG = Path("/etc/pipo-listen-together/Caddyfile")
BACKUP = CONFIG.with_name("Caddyfile.before-listen-live")
CADDY = "/opt/pipo-listen-together/caddy"
UNIT = "pipo-listen-together-tls.service"
ORIGIN = "https://8.166.101.20"
LIVE_PATH = "/listen-live/*"
LIVE_HEALTH = "/listen-live/health"
LIVE_UPSTREAM = "127.0.0.1:8790"
ROOM_UPSTREAM = "127.0.0.1:8789"


def with_live_route(original):
    default = rb"(?m)^([ \t]+)reverse_proxy[ \t]+127\.0\.0\.1:8789[ \t]*$"
    if original.count(LIVE_PATH.encode()):
        raise SystemExit("The original file already defines the live path.")
    route = f"reverse_proxy {LIVE_PATH} {LIVE_UPSTREAM}".encode()
    updated, replacements = re.subn(default, lambda match: match[1] + route + b"\n" + match[0], original)
    if replacements != 1:
        raise SystemExit("Expected one existing room reverse proxy.")
    return updated


def reverse_proxy_routes(value):
    if isinstance(value, dict):
        for handler in value.get("handle", []):
            if handler.get("handler") == "reverse_proxy":
                paths = tuple(path for match in value.get("match", []) for path in match.get("path", []))
                yield (paths, tuple(upstream["dial"] for upstream in handler["upstreams"]))
        for child in value.values():
            yield from reverse_proxy_routes(child)
    elif isinstance(value, list):
        for child in value:
            yield from reverse_proxy_routes(child)


def validated_file(content, include_live, mode):
    with tempfile.NamedTemporaryFile(prefix="Caddyfile.live.", dir=CONFIG.parent, delete=False) as stream:
        stream.write(content)
        path = Path(stream.name)
    try:
        path.chmod(mode)
        result = subprocess.run([CADDY, "adapt", "--config", str(path), "--adapter", "caddyfile"],
                                check=True, capture_output=True, text=True)
        config = json.loads(result.stdout)
        expected = [((), (ROOM_UPSTREAM,))]
        if include_live:
            expected.insert(0, ((LIVE_PATH,), (LIVE_UPSTREAM,)))
        if not config.get("admin", {}).get("disabled") or list(reverse_proxy_routes(config)) != expected:
            raise SystemExit("Unexpected adapted reverse proxy order or administrative setting.")
    except BaseException:
        path.unlink(missing_ok=True)
        raise
    return path


def status(path, loopback=False):
    curl = ["curl", "--noproxy", "*", "-sS", "--max-time", "2", "-o", "/dev/null", "-w", "%{http_code}"]
    if loopback:
        url = f"http://{LIVE_UPSTREAM}{path}"
    else:
        curl.extend(("--connect-to", "8.166.101.20:443:127.0.0.1:443"))
        url = ORIGIN + path
    return subprocess.run([*curl, url], capture_output=True, text=True).stdout


def activate(candidate, expected_live):
    candidate.replace(CONFIG)
    subprocess.run(["systemctl", "kill", "--kill-whom=main", "--signal=USR1", UNIT], check=True)
    for attempt in range(15):
        if status("/health") == "200" and status(LIVE_HEALTH) == expected_live:
            return
        time.sleep(0.5)
    raise RuntimeError("Caddy did not expose the expected health routes after SIGUSR1.")


def main():
    mode = sys.argv[1]
    current = CONFIG.read_bytes()
    original = BACKUP.read_bytes() if BACKUP.exists() else current
    updated = with_live_route(original)
    if current not in (original, updated):
        raise SystemExit("Caddyfile has changes outside this release.")
    config_mode = stat.S_IMODE(CONFIG.stat().st_mode)
    include_live = mode != "rollback"
    intended = updated if include_live else original
    expected_live = "200" if include_live else "404"
    if mode == "preview":
        path = validated_file(updated, include_live=True, mode=config_mode)
        path.unlink()
        print(f"Route preview: {LIVE_PATH} -> {LIVE_UPSTREAM}. Default remains {ROOM_UPSTREAM}.")
        return
    if mode == "rollback" and not BACKUP.is_file():
        raise SystemExit("The previous Caddyfile is unavailable.")
    if include_live and status(LIVE_HEALTH, loopback=True) != "200":
        raise SystemExit("The sidecar is not healthy on loopback.")
    if status("/health") != "200":
        raise SystemExit("The current room health check failed. No config was changed.")
    if current == intended and status(LIVE_HEALTH) == expected_live:
        print(f"Caddy route already verified. Live health {expected_live}, room health 200.")
        return

    if not BACKUP.exists():
        descriptor = os.open(BACKUP, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        with os.fdopen(descriptor, "wb") as backup:
            backup.write(original)
    candidate = validated_file(intended, include_live, config_mode)
    try:
        activate(candidate, expected_live)
    except (OSError, RuntimeError, subprocess.SubprocessError):
        previous = validated_file(current, current == updated, config_mode)
        try:
            activate(previous, "200" if current == updated else "404")
        finally:
            previous.unlink(missing_ok=True)
        raise
    finally:
        candidate.unlink(missing_ok=True)
    print(f"Caddy SIGUSR1 complete. Live health {expected_live}, room health 200.")


if __name__ == "__main__":
    main()
