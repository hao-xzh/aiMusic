"""Cloud Assistant payload for validating and publishing WOFF2 files."""

import base64
import gzip
import hashlib
import json
from pathlib import Path
import sys
import tempfile


def main():
    live_raw, parts_raw, manifest_raw = sys.argv[1:]
    live, parts = Path(live_raw), Path(parts_raw)
    manifest = json.loads(manifest_raw)
    expected = {
        f"{name}.{number:04}"
        for name, (_, _, count) in manifest.items()
        for number in range(1, count + 1)
    }
    if {path.name for path in parts.iterdir()} != expected:
        raise SystemExit("Staged font part names do not match the selected files.")
    with tempfile.TemporaryDirectory(dir=live) as temporary:
        build = Path(temporary)
        for name, (length, digest, count) in manifest.items():
            compressed = base64.b64decode(b"".join(
                (parts / f"{name}.{number:04}").read_bytes().strip()
                for number in range(1, count + 1)
            ), validate=True)
            data = gzip.decompress(compressed)
            if not data.startswith(b"wOF2") or len(data) != length or hashlib.sha256(data).hexdigest() != digest:
                raise SystemExit(f"Integrity check failed for {name}.")
            (build / name).write_bytes(data)
            (build / name).chmod(0o644)
        fonts = live / "fonts"
        fonts.mkdir(mode=0o755, exist_ok=True)
        for name, (length, _, _) in manifest.items():
            (build / name).replace(fonts / name)
            print(f"Verified {name} ({length} bytes)")
    for name in expected:
        (parts / name).unlink()
    parts.rmdir()


if __name__ == "__main__":
    main()
