#!/bin/bash
set -euo pipefail

app_dir=/opt/pipo-listen-together
config_dir=/etc/pipo-listen-together

IFS= read -r host_hash <&3
[[ $host_hash =~ ^[0-9a-f]{64}$ ]]
for file in server.py public/index.html public/app.js public/style.css; do
    [[ -s "$app_dir/staging/$file" ]]
done
python3 - "$app_dir/staging/server.py" <<'PYTHON'
import ast
import pathlib
import sys

source = pathlib.Path(sys.argv[1])
ast.parse(source.read_bytes(), filename=str(source))
PYTHON

install -d -m 0755 "$app_dir/app" "$app_dir/app/public"
for file in server.py public/index.html public/app.js public/style.css; do
    install -m 0644 "$app_dir/staging/$file" "$app_dir/app/$file.new"
    mv -f "$app_dir/app/$file.new" "$app_dir/app/$file"
done

(
    umask 077
    printf '%s\n' \
        'PIPO_BIND=127.0.0.1' \
        'PIPO_PORT=8789' \
        'PIPO_ORIGIN=https://8.166.101.20' \
        'PIPO_AUDIO_BPS=73728' \
        "PIPO_HOST_HASH=$host_hash" > "$config_dir/server.env.new"
)
mv -f "$config_dir/server.env.new" "$config_dir/server.env"

systemctl enable pipo-listen-together.service pipo-listen-together-tls.service
systemctl restart pipo-listen-together.service
systemctl start pipo-listen-together-tls.service
systemctl is-active pipo-listen-together.service pipo-listen-together-tls.service
rm -f "$app_dir/staging/server.py" "$app_dir/staging/public/index.html" \
    "$app_dir/staging/public/app.js" "$app_dir/staging/public/style.css"
