"""Command-line deployment of the isolated Pipo v2 service on Guangzhou ECS."""

import argparse
import base64
import fcntl
import gzip
import hashlib
import io
import json
import lzma
import os
from pathlib import Path
import re
import shlex
import subprocess
import sys
import tarfile
import tempfile
import time


# Host selection is operator-specific. Never commit the local deployment file.
_TARGET = Path(__file__).with_name(".env.pipo-ecs.json")
_defaults = json.loads(_TARGET.read_text(encoding="utf-8")) if _TARGET.is_file() else {}
REGION = os.environ.get("PIPO_ECS_REGION", _defaults.get("REGION"))
PROFILE = os.environ.get("PIPO_ECS_PROFILE", _defaults.get("PROFILE"))
INSTANCE = os.environ.get("PIPO_ECS_INSTANCE", _defaults.get("INSTANCE"))
BASE = "/opt/pipo-listen-together/v2"
DEPLOY = Path(__file__).resolve().parent
REPO = DEPLOY.parents[1]
SOURCE = REPO / "services/listen-together"
MODULES = ("server.py", "room_analysis.py", "room_audio.py", "room_catalog.py", "room_v2.py")
WEB = ("public/index.html", "public/app.js", "public/style.css")
PART_BYTES = 24000


class DeploymentError(Exception):
    pass


def call(action, *parameters):
    if not (PROFILE and REGION and INSTANCE):
        raise DeploymentError("Set PIPO_ECS_PROFILE, PIPO_ECS_REGION and PIPO_ECS_INSTANCE before deployment.")
    command = ["aliyun", "ecs", action, "--profile", PROFILE, "--region", REGION,
               "--RegionId", REGION, *parameters]
    try:
        result = subprocess.run(command, stdin=subprocess.DEVNULL, capture_output=True, text=True, timeout=25)
    except subprocess.TimeoutExpired:
        raise DeploymentError(f"{action} request timed out; check its state before resubmitting.") from None
    if result.returncode:
        error = re.search(r'"Code"\s*:\s*"([A-Za-z][A-Za-z0-9_.-]{1,96})"', result.stderr + result.stdout)
        code = error[1] if error else f"exit-{result.returncode}"
        raise DeploymentError(f"{action} failed ({code}); CLI response was withheld.")
    return json.loads(result.stdout)


def wait_result(invocation, file, timeout):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if file:
            records = call("DescribeSendFileResults", "--InvokeId", invocation, "--InstanceId", INSTANCE)
            invocations = records.get("Invocations", {}).get("Invocation", [])
            rows = invocations[0].get("InvokeInstances", {}).get("InvokeInstance", []) if invocations else []
        else:
            records = call("DescribeInvocationResults", "--InvokeId", invocation, "--InstanceId", INSTANCE,
                           "--ContentEncoding", "Base64")
            rows = records.get("Invocation", {}).get("InvocationResults", {}).get("InvocationResult", [])
        row = next((row for row in rows if row.get("InstanceId") == INSTANCE), None)
        if row is None or row.get("InvocationStatus") in {"Pending", "Running", "Scheduled"}:
            time.sleep(1.1 if file else 3)
            continue
        status = row["InvocationStatus"]
        output = "" if file else base64.b64decode(row.get("Output") or "").decode("utf-8", errors="replace")
        if output:
            print(output, end="" if output.endswith("\n") else "\n", flush=True)
        if row.get("Dropped"):
            raise DeploymentError(f"Invocation {invocation} output was truncated.")
        if status != "Success" or (not file and row.get("ExitCode") not in (0, "0", None)):
            raise DeploymentError(f"Invocation {invocation}: {status} ({row.get('ErrorCode') or row.get('ExitCode')}).")
        return output
    raise DeploymentError(f"Invocation {invocation} is still pending; query the existing invocation before retrying.")


def execute(script, timeout, label):
    encoded = base64.b64encode(script).decode("ascii")
    if len(encoded) > 24 * 1024:
        raise DeploymentError("RunCommand script exceeds 24 KiB after Base64 encoding.")
    result = call("RunCommand", "--InstanceId.1", INSTANCE, "--Type", "RunShellScript", "--KeepCommand", "false",
                  "--ContentEncoding", "Base64", "--CommandContent", encoded, "--Timeout", str(timeout),
                  "--TerminationMode", "ProcessTree", "--Name", label)
    invocation = result["InvokeId"]
    print(f"{label}: {invocation}", flush=True)
    return wait_result(invocation, False, timeout + 45)


def runtime_script():
    start = b'''#!/bin/bash
set -euo pipefail
install -d -m 0755 /opt/pipo-listen-together/v2
systemd-run --quiet --pipe --wait --collect --unit="pipo-v2-ffmpeg-prep-$$" \\
  -p CPUQuota=18% -p CPUWeight=5 -p Nice=19 -p IOSchedulingClass=idle -p IOWeight=5 \\
  -p MemoryMax=384M -p TasksMax=24 -p RuntimeMaxSec=900s -p PrivateTmp=yes \\
  -p ProtectSystem=strict -p ProtectHome=yes -p 'ReadWritePaths=/opt/pipo-listen-together/v2' \\
  /bin/bash -s <<'PIPO_V2_FFMPEG_PREP'
'''
    return start + (DEPLOY / "v2-ffmpeg.sh").read_bytes() + b"PIPO_V2_FFMPEG_PREP\n"


def native_metadata(executable):
    native = executable.resolve()
    if (not native.is_relative_to(REPO / "output/listen-together") or executable.is_symlink()
            or not re.fullmatch(r"pipo-room-splice-[0-9]+\.[0-9]+\.[0-9]+-linux-x86_64-musl\.xz", native.name)):
        raise DeploymentError("Use the approved native .xz artifact in output/listen-together.")
    checksum = native.with_name(native.name + ".sha256")
    if not native.is_file() or native.stat().st_size > 2 * 1024 * 1024 or not checksum.is_file():
        raise DeploymentError("The approved native archive or checksum file is missing or exceeds its byte limit.")
    archive = native.read_bytes()
    companion = checksum.read_bytes()
    fields = companion.decode("ascii").split()
    if len(fields) != 2 or fields[0] != hashlib.sha256(archive).hexdigest() or fields[1] != native.name:
        raise DeploymentError("The native archive does not match its approved .sha256 file.")
    with lzma.LZMAFile(io.BytesIO(archive)) as source:
        binary = source.read(8 * 1024 * 1024 + 1)
    if (binary[:6] != b"\x7fELF\x02\x01" or binary[18:20] != b"\x3e\x00" or len(binary) > 8 * 1024 * 1024):
        raise DeploymentError("Expected a bounded Linux x86-64 executable in the approved artifact.")
    return ({"version": native.stem, "archive": native.name, "size": len(binary),
             "digest": hashlib.sha256(binary).hexdigest()},
            {native.name: (native, archive), checksum.name: (checksum, companion)})


def release_payload(release, executable, extra_modules):
    if any(not re.fullmatch(r"room_[a-z0-9_]+\.py", name) for name in extra_modules):
        raise DeploymentError("Additional Python files must be explicitly named room_*.py modules.")
    names = (*MODULES, *extra_modules, *WEB)
    if len(set(names)) != len(names):
        raise DeploymentError("The release includes a module more than once.")
    native, _ = native_metadata(executable)
    files = {}
    for name in names:
        source = SOURCE / name
        if source.is_symlink() or not source.is_file():
            raise DeploymentError(f"Source not available or not a regular file: {source}")
        files[name] = source, source.read_bytes()
    print(f"{BASE}/native/{native['version']}/bin/pipo-splice -> {BASE}/releases/{release}/bin/pipo-splice (server-side copy)")
    return pack_release("application", release, files, native)


def pack_release(kind, release, files, native):
    buffer = io.BytesIO()
    sizes = {}
    namespace = "native" if kind == "native" else "releases"
    with tarfile.open(fileobj=buffer, mode="w") as packed:
        for name, (source, data) in files.items():
            if not data:
                raise DeploymentError(f"Refusing empty release source: {source}")
            sizes[name] = len(data)
            entry = tarfile.TarInfo(name)
            entry.size = len(data)
            packed.addfile(entry, io.BytesIO(data))
            print(f"{source} -> {BASE}/{namespace}/{release}/{name} ({len(data)} source bytes)")
    payload = gzip.compress(buffer.getvalue(), mtime=0)
    parts = {f"part-{i:03d}": payload[start:start+PART_BYTES]
             for i, start in enumerate(range(0, len(payload), PART_BYTES), 1)}
    plan = {"kind": kind, "release": release, "size": len(payload), "digest": hashlib.sha256(payload).hexdigest(),
            "files": sizes, "parts": {name: len(part) for name, part in parts.items()},
            "native": native}
    print(f"Private bundle: {len(payload)} bytes, {len(parts)} serial parts, native ELF {native['size']} bytes.", flush=True)
    return plan, parts


def native_payload(executable):
    native, files = native_metadata(executable)
    print(f"Private extraction: {BASE}/native/{native['version']}/bin/pipo-splice")
    return pack_release("native", native["version"], files, native)


def stage(plan, parts):
    def remote(action):
        definitions = f"PLAN = {plan!r}\nACTION = {action!r}\n".encode()
        body = definitions + (DEPLOY / "v2-release.py").read_bytes()
        return b"#!/bin/bash\nset -euo pipefail\npython3 - <<'PIPO_V2_RELEASE'\n" + body + b"PIPO_V2_RELEASE\n"

    readiness = execute(remote("begin"), 35, "pipo-v2-stage-begin")
    if "V2_ALREADY_STAGED" in readiness.splitlines():
        return
    marker = next((line for line in readiness.splitlines() if line.startswith("V2_PRESENT=")), None)
    if marker is None:
        raise DeploymentError("Remote staging did not confirm the approved manifest.")
    existing = set(marker.partition("=")[2].split(",")) - {""}
    namespace = "native" if plan["kind"] == "native" else "releases"
    destination = f"{BASE}/{namespace}/.incoming-{plan['release']}"
    for name, data in parts.items():
        if name in existing:
            continue
        token = f"v2-{plan['release'][:25]}-{plan['digest'][:20]}-{name}"
        result = call("SendFile", "--InstanceId.1", INSTANCE, "--TargetDir", destination, "--Name", name,
                      "--ContentType", "Base64", "--Content", base64.b64encode(data).decode(),
                      "--FileOwner", "root", "--FileGroup", "root", "--FileMode", "0600", "--Overwrite", "false",
                      "--Timeout", "30", "--ClientToken", token)
        wait_result(result["InvokeId"], True, 65)
        print(f"{name} delivered ({len(data)} bytes).", flush=True)
    execute(remote("assemble"), 55, "pipo-v2-stage-assemble")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    actions = parser.add_subparsers(dest="action", required=True)
    actions.add_parser("prepare-runtime")
    for name in ("preview-native", "stage-native"):
        actions.add_parser(name).add_argument("native", type=Path)
    for name in ("preview", "stage"):
        action = actions.add_parser(name)
        action.add_argument("release")
        action.add_argument("--native", required=True, type=Path)
        action.add_argument("--module", action="append", default=[])
    activate = actions.add_parser("activate")
    activate.add_argument("release")
    activate.add_argument("--replace-isolated", metavar="CURRENT_RELEASE", default="")
    run = actions.add_parser("run")
    run.add_argument("file", type=Path)
    run.add_argument("--timeout", type=int, default=90)
    run.add_argument("--label", default="pipo-v2-manual")
    args = parser.parse_args()
    if hasattr(args, "release") and not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9-]{0,59}", args.release):
        parser.error("Use a unique alphanumeric release identifier with optional hyphens.")
    if args.action == "preview":
        release_payload(args.release, args.native, args.module)
        return
    if args.action == "preview-native":
        native_payload(args.native)
        return
    scope = "-releases" if args.action in {"stage-native", "stage"} else ""
    lock_file = Path(tempfile.gettempdir()) / f"pipo-v2-ecs-{os.getuid()}{scope}.lock"
    with lock_file.open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        if args.action == "prepare-runtime":
            execute(runtime_script(), 960, "pipo-v2-private-ffmpeg")
        elif args.action == "stage-native":
            stage(*native_payload(args.native))
        elif args.action == "stage":
            stage(*release_payload(args.release, args.native, args.module))
        elif args.action == "activate":
            if args.replace_isolated and not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9-]{0,59}$", args.replace_isolated):
                parser.error("The isolated release to replace must be explicitly named.")
            values = f"RELEASE={shlex.quote(args.release)}\nREPLACES={shlex.quote(args.replace_isolated)}\n".encode()
            script = b"#!/bin/bash\n" + values + (DEPLOY / "v2-service.sh").read_bytes()
            execute(script, 85, "pipo-v2-start-loopback")
        else:
            if not 10 <= args.timeout <= 960 or not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9-]{0,59}", args.label):
                parser.error("Invalid Cloud Assistant timeout or invocation label.")
            execute(args.file.read_bytes(), args.timeout, args.label)


if __name__ == "__main__":
    try:
        main()
    except (DeploymentError, OSError, ValueError, KeyError) as error:
        print(str(error) if isinstance(error, DeploymentError) else type(error).__name__, file=sys.stderr)
        raise SystemExit(1)
