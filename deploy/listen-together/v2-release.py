"""ECS-side verification and assembly of an isolated v2 release."""

import ast
import hashlib
import io
import json
import lzma
import os
from pathlib import Path
import stat
import tarfile
import tempfile


def private_directory(path):
    mode = path.lstat()
    return stat.S_ISDIR(mode.st_mode) and mode.st_uid == 0 and stat.S_IMODE(mode.st_mode) == 0o700


def matching_parts(directory, expected):
    present = set()
    for path in directory.iterdir():
        if path.name == "plan.json":
            continue
        data = path.lstat()
        if path.name not in expected or not stat.S_ISREG(data.st_mode) or data.st_uid != 0:
            raise SystemExit("Unexpected entry in the isolated release staging directory.")
        if stat.S_IMODE(data.st_mode) != 0o600 or data.st_size != expected[path.name]:
            raise SystemExit("A staged chunk differs from the approved size or mode.")
        present.add(path.name)
    return present


def assemble(incoming, release, plan):
    payload = b"".join((incoming / key).read_bytes() for key in plan["parts"])
    if len(payload) != plan["size"] or hashlib.sha256(payload).hexdigest() != plan["digest"]:
        raise SystemExit("Staged release archive failed integrity verification.")
    with tempfile.TemporaryDirectory(prefix=".assembly-", dir=release.parent) as temporary:
        tree = Path(temporary) / "release"
        tree.mkdir()
        with tarfile.open(fileobj=io.BytesIO(payload), mode="r:gz") as archive:
            members = archive.getmembers()
            if len(members) != len(plan["files"]) or {member.name for member in members} != set(plan["files"]):
                raise SystemExit("Release contents differ from the approved file manifest.")
            for member in members:
                if not member.isfile() or member.size != plan["files"][member.name]:
                    raise SystemExit("Unexpected file type or size in the release archive.")
                with archive.extractfile(member) as source:
                    data = source.read()
                target = tree / member.name
                if target.suffix == ".py":
                    ast.parse(data, filename=member.name)
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_bytes(data)
                target.chmod(0o600 if plan["kind"] == "native" else 0o644)
        native = plan["native"]
        tool = tree / "bin/pipo-splice"
        if plan["kind"] == "native":
            with lzma.open(tree / native["archive"], "rb") as source:
                elf = source.read(native["size"] + 1)
        else:
            binary = base_path() / "native" / native["version"] / "bin/pipo-splice"
            if not binary.is_file() or binary.is_symlink():
                raise SystemExit("The approved native runtime is not staged.")
            elf = binary.read_bytes()
        if len(elf) != native["size"] or hashlib.sha256(elf).hexdigest() != native["digest"]:
            raise SystemExit("Native executable failed integrity verification.")
        tool.parent.mkdir(exist_ok=True)
        tool.write_bytes(elf)
        tool.chmod(0o755)
        for directory, _, _ in os.walk(tree):
            Path(directory).chmod(0o755)
        (tree / ".release.json").write_text(json.dumps(plan, sort_keys=True) + "\n")
        tree.rename(release)
    for name in plan["parts"]:
        (incoming / name).unlink()
    (incoming / "plan.json").unlink()
    incoming.rmdir()
    print(f"Verified {len(plan['files'])} release files and native ELF. Staged at {release}.")

def base_path():
    return Path("/opt/pipo-listen-together/v2")


def main():
    os.umask(0o077)
    base = base_path() / ("native" if PLAN["kind"] == "native" else "releases")
    base.mkdir(parents=True, mode=0o755, exist_ok=True)
    base.chmod(0o755)
    release = base / PLAN["release"]
    incoming = base / (".incoming-" + PLAN["release"])
    plan_path = incoming / "plan.json"
    if release.exists():
        metadata = release / ".release.json"
        if not metadata.is_file() or json.loads(metadata.read_text()) != PLAN:
            raise SystemExit("This v2 release identifier is already in use for different content.")
        print("V2_ALREADY_STAGED")
        return
    if ACTION == "begin" and not incoming.exists():
        incoming.mkdir(mode=0o700)
        with plan_path.open("x") as file:
            json.dump(PLAN, file, sort_keys=True)
    if not private_directory(incoming) or json.loads(plan_path.read_text()) != PLAN:
        raise SystemExit("Existing staging plan differs from the approved v2 release.")
    present = matching_parts(incoming, PLAN["parts"])
    if ACTION == "begin":
        print("V2_PRESENT=" + ",".join(sorted(present)))
        return
    if ACTION != "assemble" or present != set(PLAN["parts"]):
        raise SystemExit("The isolated v2 release transfer is incomplete.")
    assemble(incoming, release, PLAN)


if __name__ == "__main__":
    main()
