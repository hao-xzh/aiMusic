"""Send and atomically switch only the three Listen Together web assets."""

import argparse
import base64
import gzip
import hashlib
import json
from pathlib import Path, PurePosixPath
import re
import shlex
import sys


DEPLOY = Path(__file__).resolve().parent
SOURCE = DEPLOY.parents[1] / "services/listen-together/public"
APP = PurePosixPath("/opt/pipo-listen-together/app")
NAMES = ("index.html", "app.js", "style.css")
PART_SIZE = 16000
MAX_COMMAND_BYTES = 18 * 1024


def encoded_parts(data):
    encoded = base64.b64encode(gzip.compress(data, mtime=0)).decode("ascii")
    return [encoded[i:i + PART_SIZE] for i in range(0, len(encoded), PART_SIZE)]


def part_command(transaction, name, part):
    data = (SOURCE / name).read_bytes()
    parts = encoded_parts(data)
    if not 1 <= part <= len(parts):
        raise SystemExit(f"{name} has {len(parts)} parts.")
    transaction_directory = shlex.quote(str(transaction))
    directory = shlex.quote(str(transaction / "parts"))
    filename = shlex.quote(f"{name}.{part:04}")
    return (
        "#!/bin/bash\nset -euo pipefail\numask 077\n"
        f"cd {shlex.quote(str(APP))}\n"
        f"install -d -m 0700 {transaction_directory} {directory}\ncd {directory}\n"
        f"cat > {filename}.new <<'PIPO_WEB_PART'\n{parts[part - 1]}\nPIPO_WEB_PART\n"
        f"mv -f {filename}.new {filename}\nwc -c {filename}\n"
    )


def switch_command(action, transaction):
    manifest = {}
    if action == "apply":
        for name in NAMES:
            data = (SOURCE / name).read_bytes()
            if not data:
                raise SystemExit(f"Empty source asset {name}.")
            manifest[name] = [len(data), hashlib.sha256(data).hexdigest(), len(encoded_parts(data))]
    arguments = shlex.join((action, str(APP), str(transaction), json.dumps(manifest)))
    implementation = (DEPLOY / "web-switch.py").read_text()
    return f"#!/bin/bash\nset -euo pipefail\npython3 - {arguments} <<'PIPO_WEB_SWITCH'\n{implementation}PIPO_WEB_SWITCH\n"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("preview", "part", "apply", "rollback"))
    parser.add_argument("release")
    parser.add_argument("name", nargs="?", choices=NAMES)
    parser.add_argument("number", nargs="?", type=int)
    args = parser.parse_args()
    if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9-]{0,59}", args.release):
        parser.error("Use an alphanumeric release identifier with optional hyphens.")
    transaction = APP / f".web-release-{args.release}"
    if args.action == "preview":
        for name in NAMES:
            source = SOURCE / name
            data = source.read_bytes()
            print(f"{source} -> {transaction / 'public' / name} ({len(data)} bytes, {len(encoded_parts(data))} parts)")
        return
    if args.action == "part":
        if args.name is None or args.number is None:
            parser.error("Specify the file name and 1-based part number.")
        command = part_command(transaction, args.name, args.number)
    else:
        command = switch_command(args.action, transaction)
    encoded = command.encode()
    if len(encoded) > MAX_COMMAND_BYTES:
        raise SystemExit("Command exceeds the immediate Cloud Assistant size limit.")
    sys.stdout.buffer.write(encoded)


if __name__ == "__main__":
    main()
