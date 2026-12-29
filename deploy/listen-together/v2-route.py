"""Preview, publish or roll back the v2 HTTPS route and its three guest assets."""
import argparse
import base64
import fcntl
import gzip
import json
from pathlib import Path
import re
import shutil
import stat
import subprocess
import sys
import tempfile
import time
import types

BASE = Path("/opt/pipo-listen-together")
CONFIG = Path("/etc/pipo-listen-together/Caddyfile")
UNIT = "pipo-listen-together-tls.service"
API = "/together/v2/*"
HEALTH = "/together/v2/health"
UPSTREAM = "127.0.0.1:8791"
FILES = ("index.html", "app.js", "style.css")


def with_route(original):
    anchor = rb"(?m)^([ \t]+)reverse_proxy[ \t]+127\.0\.0\.1:8789[ \t]*$"
    if API.encode() in original:
        raise ValueError("A v2 route already exists outside this promotion")
    def insert(match):
        return match[1] + f"reverse_proxy {API} {UPSTREAM}\n".encode() + match[0]
    content, count = re.subn(anchor, insert, original)
    if count != 1:
        raise ValueError("Expected exactly one existing room upstream")
    return content


def validated(content, mode, caddy):
    with tempfile.NamedTemporaryFile(dir=CONFIG.parent, prefix="Caddyfile.v2-", delete=False) as f:
        f.write(content)
        candidate = Path(f.name)
    try:
        candidate.chmod(mode)
        result = subprocess.run([caddy.CADDY, "adapt", "--config", str(candidate), "--adapter", "caddyfile"],
                                capture_output=True, check=True)
        routes = list(caddy.reverse_proxy_routes(json.loads(result.stdout)))
        return candidate, routes
    except BaseException:
        candidate.unlink(missing_ok=True)
        raise


def change_route(content, mode, enabled, caddy):
    candidate, _ = validated(content, mode, caddy)
    candidate.replace(CONFIG)
    subprocess.run(["systemctl", "kill", "--kill-whom=main", "--signal=USR1", UNIT], check=True)
    for _ in range(20):
        if (caddy.status(HEALTH) == ("200" if enabled else "404")
                and caddy.status("/health") == caddy.status("/listen-live/health") == "200"):
            return
        time.sleep(0.4)
    raise RuntimeError("The HTTPS routes did not pass health verification")


def initialize(transaction, original, source, live, web):
    transaction.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=transaction.parent) as scratch:
        staging = Path(scratch) / "transaction"
        staging.mkdir(mode=0o700)
        content = staging / "public"
        shutil.copytree(live, content, symlinks=True)
        for name in FILES:
            destination = content / name
            if not destination.is_file() or destination.is_symlink():
                raise RuntimeError("Unexpected existing public asset")
            shutil.copyfile(source / name, destination)
        (staging / "Caddyfile.before").write_bytes(original)
        identities = [web.directory_identity(live), web.directory_identity(content)]
        (staging / "web.json").write_text(json.dumps(identities))
        staging.rename(transaction)


def operate(action, release, caddy, web):
    app = BASE / "app"
    live = app / "public"
    staged = BASE / "v2/releases" / release
    source = staged / "public"
    transaction = BASE / "v2/promotion" / release
    if (BASE / "v2/current").resolve(strict=True) != staged or not all(
            (source / name).is_file() and not (source / name).is_symlink() for name in FILES):
        raise RuntimeError("Expected the selected v2 release to be running and staged")
    with (app / ".web-release.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        current = CONFIG.read_bytes()
        original = (transaction / "Caddyfile.before").read_bytes() if transaction.exists() else current
        updated = with_route(original)
        if current not in (original, updated):
            raise RuntimeError("Caddyfile was modified independently")
        mode = stat.S_IMODE(CONFIG.stat().st_mode)
        before, old_routes = validated(original, mode, caddy)
        before.unlink()
        after, new_routes = validated(updated, mode, caddy)
        after.unlink()
        new_handler = ((API,), (UPSTREAM,))
        other_routes = [r for r in new_routes if r != new_handler]
        if (new_routes.count(new_handler) != 1 or other_routes != old_routes or
                not any(r == ((), ("127.0.0.1:8789",)) for r in old_routes) or
                new_routes.index(new_handler) > new_routes.index(((), ("127.0.0.1:8789",)))):
            raise RuntimeError("Unexpected change in the adapted Caddy routing table")
        for name in FILES:
            print(f"{source / name} -> {live / name} ({(source / name).stat().st_size} bytes)", flush=True)
        if action == "preview":
            print(f"Change only {API} -> {UPSTREAM}. Retain the current guest directory in {transaction}.")
            return
        if action == "rollback" and not transaction.exists():
            raise RuntimeError("No saved promotion")
        if not transaction.exists():
            initialize(transaction, original, source, live, web)
        old_id, new_id = json.loads((transaction / "web.json").read_bytes())
        candidate = transaction / "public"
        current_id, other_id = web.directory_identity(live), web.directory_identity(candidate)
        if (current_id, other_id) not in ((old_id, new_id), (new_id, old_id)):
            raise RuntimeError("An independent web release changed the active directory")
        enable = action == "publish"
        desired_id, desired_config = (new_id, updated) if enable else (old_id, original)
        switched_web = False
        try:
            if current != desired_config or caddy.status(HEALTH) != ("200" if enable else "404"):
                change_route(desired_config, mode, enable, caddy)
            if desired_id != current_id:
                web.exchange(live, candidate)
                switched_web = True
            if enable:
                for name in FILES:
                    if (live / name).read_bytes() != (source / name).read_bytes():
                        raise RuntimeError("The selected guest assets are not active")
            print(f"{action} complete. Room, legacy live and v2 routes verified.")
        except BaseException:
            if switched_web:
                web.exchange(live, candidate)
            if CONFIG.read_bytes() != current:
                change_route(current, mode, current == updated, caddy)
            raise


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("preview", "publish", "rollback"))
    parser.add_argument("release")
    args = parser.parse_args()
    if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9-]{0,59}", args.release):
        parser.error("Invalid release identifier")
    directory = Path(__file__).resolve().parent
    def packed(path):
        return base64.b64encode(gzip.compress(path.read_bytes())).decode("ascii")
    modules = "\n".join(
        f"{name}=types.ModuleType('{name}'); exec(gzip.decompress(base64.b64decode('{packed(directory/file)}')), {name}.__dict__)"
        for name, file in (("caddy", "live-route.py"), ("web", "web-switch.py"), ("promotion", "v2-route.py")))
    script = ("set -eu\npython3 - <<'PIPO_ROUTE'\nimport base64,gzip,types\n" + modules +
              f"\npromotion.operate({args.action!r}, {args.release!r}, caddy, web)\nPIPO_ROUTE\n")
    with tempfile.TemporaryDirectory() as scratch:
        payload = Path(scratch) / "route.sh"
        payload.write_text(script)
        subprocess.run([sys.executable, str(directory/"v2-cloud.py"), "run", str(payload),
                        "--timeout", "110", "--label", "pipo-v2-https-" + args.action], check=True)


if __name__ == "__main__":
    main()
