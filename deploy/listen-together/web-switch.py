"""Cloud Assistant payload for switching web asset directories on Linux."""

import base64
import ctypes
import fcntl
import gzip
import hashlib
import json
import os
from pathlib import Path
import stat
import sys
import tempfile


def directory_identity(directory):
    info = directory.lstat()
    if not stat.S_ISDIR(info.st_mode) or info.st_uid != 0:
        raise SystemExit(f"Expected a root-owned directory at {directory}.")
    return [info.st_dev, info.st_ino]


def assemble(transaction, candidate, live_identity, manifest):
    parts_dir = transaction / "parts"
    expected_parts = {
        f"{name}.{number:04}"
        for name, (_, _, count) in manifest.items()
        for number in range(1, count + 1)
    }
    if {part.name for part in parts_dir.iterdir()} != expected_parts:
        raise SystemExit("Staged web part names do not match the release manifest.")
    with tempfile.TemporaryDirectory(dir=transaction) as temporary:
        content = Path(temporary) / "public"
        content.mkdir(mode=0o700)
        for name, (size, checksum, count) in manifest.items():
            encoded = b"".join(
                (parts_dir / f"{name}.{number:04}").read_bytes().strip()
                for number in range(1, count + 1)
            )
            data = gzip.decompress(base64.b64decode(encoded, validate=True))
            if len(data) != size or hashlib.sha256(data).hexdigest() != checksum:
                raise SystemExit(f"Integrity check failed for {name}.")
            destination = content / name
            destination.write_bytes(data)
            destination.chmod(0o644)
            print(f"Verified {name} ({size} bytes)")
        content.chmod(0o755)
        updated = directory_identity(content)
        if live_identity[0] != updated[0]:
            raise SystemExit("The current and incoming web directories are on different filesystems.")
        content.rename(candidate)
        pending_state = Path(temporary) / "state.json"
        pending_state.write_text(json.dumps([live_identity, updated]) + "\n")
        pending_state.rename(transaction / "state.json")


def exchange(source, destination):
    at_fdcwd = -100
    rename_exchange = 2
    renameat2 = ctypes.CDLL(None, use_errno=True).renameat2
    renameat2.argtypes = (ctypes.c_int, ctypes.c_char_p, ctypes.c_int, ctypes.c_char_p, ctypes.c_uint)
    renameat2.restype = ctypes.c_int
    if renameat2(at_fdcwd, os.fsencode(source), at_fdcwd, os.fsencode(destination), rename_exchange):
        error = ctypes.get_errno()
        raise OSError(error, os.strerror(error))


def main():
    action, app_raw, transaction_raw, manifest_raw = sys.argv[1:]
    app, transaction = Path(app_raw), Path(transaction_raw)
    candidate = transaction / "public"
    live = app / "public"
    state = transaction / "state.json"
    os.umask(0o077)
    with (app / ".web-release.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        if action == "apply" and not state.exists():
            if candidate.exists():
                raise SystemExit("An existing candidate is missing its release state.")
            assemble(transaction, candidate, directory_identity(live), json.loads(manifest_raw))
        previous, updated = json.loads(state.read_text())
        live_identity = directory_identity(live)
        candidate_identity = directory_identity(candidate)
        if [live_identity, candidate_identity] not in ([previous, updated], [updated, previous]):
            raise SystemExit("The live directory is outside this release. No files were switched.")
        intended = updated if action == "apply" else previous
        if live_identity != intended:
            exchange(live, candidate)
        if action == "apply":
            parts = transaction / "parts"
            for path in parts.glob("*"):
                path.unlink()
            if parts.is_dir():
                parts.rmdir()
        print(f"{action}: live web directory {directory_identity(live)[1]}, retained directory {directory_identity(candidate)[1]}")


if __name__ == "__main__":
    main()
