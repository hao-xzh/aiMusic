#!/bin/bash
set -euo pipefail

base=/opt/pipo-listen-together/v2
runtime="$base/runtime"

smoke() {
    local vendor=$1 media=$2 format
    "$vendor/bin/ffmpeg" -version | sed -n '1p'
    "$vendor/bin/ffprobe" -version | sed -n '1p'
    "$vendor/bin/ffmpeg" -hide_banner -protocols | awk '$1 == "https" { ok=1 } END { exit !ok }'
    "$vendor/bin/ffmpeg" -hide_banner -filters | awk '
        $2 == "acrossfade" || $2 == "afade" || $2 == "aresample" || $2 == "alimiter" ||
        $2 == "anull" || $2 == "asetpts" || $2 == "atempo" || $2 == "lowpass" || $2 == "volume" { present[$2]=1 }
        END { for (name in present) count++; exit count != 9 }'
    "$vendor/bin/ffmpeg" -nostdin -hide_banner -loglevel error -threads 1 \
        -filter_threads 1 -filter_complex_threads 1 \
        -f lavfi -i 'sine=frequency=440:duration=0.8' \
        -f lavfi -i 'sine=frequency=660:duration=0.8' \
        -filter_complex '[0:a]aresample=48000[a];[1:a]aresample=48000[b];[a][b]acrossfade=d=0.2,volume=0.6,alimiter=limit=0.9[out]' \
        -map '[out]' -c:a aac -b:a 96k -f hls -hls_time 1 -hls_list_size 0 \
        -hls_segment_type mpegts "$media/playlist.m3u8"
    format=$("$vendor/bin/ffprobe" -v error -select_streams a:0 \
        -show_entries stream=codec_name,sample_rate -of json "$media/playlist.m3u8")
    python3 -c 'import json,sys; s=json.load(sys.stdin)["streams"]; assert s and all(x == {"codec_name":"aac", "sample_rate":"48000"} for x in s)' <<< "$format"
    printf 'Offline filtered AAC/MPEG-TS HLS and ffprobe verified; HTTPS protocol available.\n'
}

test "$(id -u)" = 0
. /etc/os-release
test "$ID:$VERSION_ID:$(dpkg --print-architecture)" = ubuntu:24.04:amd64
test -r /usr/share/keyrings/ubuntu-archive-keyring.gpg
install -d -m 0755 "$base"
media=$(mktemp -d "$base/.ffmpeg-smoke.XXXXXX")
trap 'rm -rf -- "$media"' EXIT

if test -d "$runtime"; then
    smoke "$runtime" "$media"
    exit 0
fi

temporary="$base/.ffmpeg-prep"
archives="$temporary/archives"
candidate="$temporary/runtime"
install -d -m 0755 "$temporary" "$archives" "$candidate/root" "$candidate/bin"
install -d -m 0700 -o _apt -g root "$archives/partial"

if ! test -f "$temporary/extracted"; then
apt_read=(apt-get -o Debug::NoLocking=1 -o Dir::Cache::pkgcache= -o Dir::Cache::srcpkgcache=)
"${apt_read[@]}" -s --no-install-recommends install ffmpeg > "$temporary/simulation"
"${apt_read[@]}" --assume-yes --print-uris --download-only --no-install-recommends \
    install ffmpeg > "$temporary/archive-plan"
package_count=$(python3 - "$temporary/simulation" "$temporary/archive-plan" <<'PY'
from pathlib import Path
import re
import sys
from urllib.parse import urlsplit

plan, downloads = (Path(arg).read_text() for arg in sys.argv[1:])
if re.search(r"^Inst \S+ \[|^Remv ", plan, re.MULTILINE):
    raise SystemExit("The private package plan requires changing installed packages.")
entries = re.findall(r"^'([^']+)'\s+\S+\s+(\d+)\s+", downloads, re.MULTILINE)
hosts = {urlsplit(entry[0]).hostname for entry in entries}
official_mirror = "mirrors.cloud.aliyuncs.com"
if not entries or hosts != {official_mirror} or sum(int(x[1]) for x in entries) > 160 * 1024 * 1024:
    raise SystemExit("The Ubuntu dependency plan exceeds the approved archive or byte limit.")
print(len(entries))
PY
)
printf 'Private APT plan: %s Ubuntu packages, archive download capped at 256 KiB/s.\n' "$package_count"

if ! "${apt_read[@]}" -qq -o "Dir::Cache::archives=$archives" \
    -o APT::Get::AllowUnauthenticated=false -o Acquire::Retries=1 \
    -o Acquire::http::Dl-Limit=256 -o Acquire::https::Dl-Limit=256 \
    --assume-yes --download-only --no-install-recommends install ffmpeg > "$temporary/apt.log" 2>&1; then
    sed -n '/^E: /p' "$temporary/apt.log" >&2
    exit 1
fi
shopt -s nullglob
packages=("$archives"/*.deb)
test "${#packages[@]}" = "$package_count"
> "$candidate/packages.tsv"
for package in "${packages[@]}"; do
    dpkg-deb --showformat='${Package}\t${Version}\t${Architecture}\n' --show "$package" >> "$candidate/packages.tsv"
    dpkg-deb -x "$package" "$candidate/root"
done
test "$(du -sk "$candidate" | cut -f1)" -le 786432
printf '%s\n' "$package_count" > "$temporary/extracted"
fi

python3 - "$candidate" <<'PY'
import os
from pathlib import Path
import re
import subprocess
import sys

candidate = Path(sys.argv[1])
root = candidate / "root"
standard = [root / "usr/lib/x86_64-linux-gnu", root / "lib/x86_64-linux-gnu"]
directories = set()
while True:
    environment = dict(os.environ, LD_LIBRARY_PATH=os.pathsep.join(map(str, [*standard, *sorted(directories)])))
    missing = set()
    for program in ("ffmpeg", "ffprobe"):
        result = subprocess.run(["ldd", str(root / "usr/bin" / program)], env=environment,
                                text=True, capture_output=True, check=True)
        missing.update(re.findall(r"^\s*(\S+)\s+=>\s+not found$", result.stdout, re.MULTILINE))
    if not missing:
        break
    additions = set()
    for library in missing:
        if not re.fullmatch(r"[A-Za-z0-9_.+-]+\.so(?:\.[A-Za-z0-9_.+-]+)?", library):
            raise SystemExit("Unexpected shared-library filename from the loader.")
        paths = {item.parent for item in root.rglob(library) if item.is_file()}
        if len(paths) != 1:
            raise SystemExit(f"Private Ubuntu runtime cannot uniquely locate a required library: {library}")
        additions.update(paths)
    if not (additions - directories - set(standard)):
        raise SystemExit("The private dynamic-library search paths did not resolve the remaining dependencies.")
    directories.update(additions)
(candidate / "extra-libraries").write_text("".join(f"{directory.relative_to(root)}\n" for directory in sorted(directories)))
print(f"Private dependency closure linked; extra library directories={len(directories)}.")
PY

cat > "$candidate/bin/media-launcher" <<'WRAPPER'
#!/bin/sh
set -eu
directory=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
program=$(basename -- "$0")
case "$program" in ffmpeg|ffprobe) ;; *) exit 126 ;; esac
library_path="$directory/root/usr/lib/x86_64-linux-gnu:$directory/root/lib/x86_64-linux-gnu"
while IFS= read -r relative; do
    library_path="$library_path:$directory/root/$relative"
done < "$directory/extra-libraries"
export LD_LIBRARY_PATH="$library_path"
exec "$directory/root/usr/bin/$program" "$@"
WRAPPER
chmod 0755 "$candidate/bin/media-launcher"
ln -sf media-launcher "$candidate/bin/ffmpeg"
ln -sf media-launcher "$candidate/bin/ffprobe"
smoke "$candidate" "$media"
mv -T "$candidate" "$runtime"
rm -rf -- "$temporary"
printf 'Private FFmpeg runtime ready (%s KiB). Global FFmpeg remains absent.\n' "$(du -sk "$runtime" | cut -f1)"
test ! -e /usr/bin/ffmpeg && test ! -e /usr/bin/ffprobe
