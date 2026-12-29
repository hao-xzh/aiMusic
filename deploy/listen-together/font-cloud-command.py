"""Deploy only the explicitly selected WOFF2 files through Cloud Assistant."""

import argparse
import base64
import gzip
import hashlib
import json
from pathlib import Path, PurePosixPath
import shlex
import sys


DEPLOY = Path(__file__).resolve().parent
SOURCE = DEPLOY.parents[1] / "services/listen-together/fonts"
LIVE = PurePosixPath("/opt/pipo-listen-together/live")
PARTS = LIVE / ".font-parts"
NAMES = ("inter-bold.woff2", "inter-regular.woff2", "inter-variable.woff2")
PART_SIZE = 16000


def encoded_parts(data):
    encoded = base64.b64encode(gzip.compress(data, mtime=0)).decode("ascii")
    return [encoded[index:index + PART_SIZE] for index in range(0, len(encoded), PART_SIZE)]


def source_bytes(name):
    data = (SOURCE / name).read_bytes()
    if not data.startswith(b"wOF2"):
        raise SystemExit(f"{name} is not a WOFF2 file.")
    return data


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    actions = parser.add_subparsers(dest="action", required=True)
    for action in ("preview", "install"):
        actions.add_parser(action).add_argument("names", nargs="+", choices=NAMES)
    part = actions.add_parser("part")
    part.add_argument("name", choices=NAMES)
    part.add_argument("number", type=int)
    args = parser.parse_args()
    if args.action == "preview":
        for name in args.names:
            data = source_bytes(name)
            print(f"{SOURCE / name} -> {LIVE / 'fonts' / name} ({len(data)} bytes, {len(encoded_parts(data))} parts)")
        return
    if args.action == "part":
        parts = encoded_parts(source_bytes(args.name))
        if not 1 <= args.number <= len(parts):
            parser.error(f"{args.name} has {len(parts)} parts.")
        filename = shlex.quote(f"{args.name}.{args.number:04}")
        directory = shlex.quote(str(PARTS))
        command = (
            "#!/bin/bash\nset -euo pipefail\numask 077\n"
            f"install -d -m 0700 {directory}\ncd {directory}\n"
            f"cat > {filename}.new <<'PIPO_FONT_PART'\n{parts[args.number - 1]}\nPIPO_FONT_PART\n"
            f"mv -f {filename}.new {filename}\nwc -c {filename}\n"
        )
    else:
        manifest = {}
        for name in args.names:
            data = source_bytes(name)
            manifest[name] = [len(data), hashlib.sha256(data).hexdigest(), len(encoded_parts(data))]
        arguments = shlex.join((str(LIVE), str(PARTS), json.dumps(manifest)))
        implementation = (DEPLOY / "live-font-install.py").read_text()
        command = f"#!/bin/bash\nset -euo pipefail\npython3 - {arguments} <<'PIPO_FONT_INSTALL'\n{implementation}PIPO_FONT_INSTALL\n"
    payload = command.encode()
    if len(payload) > 18 * 1024:
        raise SystemExit("Command exceeds the immediate Cloud Assistant size limit.")
    sys.stdout.buffer.write(payload)


if __name__ == "__main__":
    main()
