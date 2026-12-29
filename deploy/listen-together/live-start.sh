#!/bin/bash
set -euo pipefail

root=/opt/pipo-listen-together
unit=pipo-listen-together-live.service
staged="$root/staging/live.py"
[[ $(id -u) == 0 && -s "$staged" ]]
if systemctl is-active --quiet "$unit" || [[ -n $(ss -H -lnt 'sport = :8790') ]]; then
    printf 'The live service or its port is already active.\n' >&2
    exit 1
fi
python3 - "$staged" <<'PYTHON'
import ast
import pathlib
import sys

source = pathlib.Path(sys.argv[1])
ast.parse(source.read_bytes(), filename=str(source))
PYTHON

install -d -m 0755 "$root/live"
install -m 0644 "$staged" "$root/live/live.py"
cat > "/etc/systemd/system/$unit" <<'UNIT'
[Unit]
Description=Pipo Listen Together Native Audio
After=network-online.target pipo-listen-together.service
Wants=network-online.target

[Service]
DynamicUser=yes
User=pipo-listen-live
WorkingDirectory=/opt/pipo-listen-together/live
ExecStart=/usr/bin/python3 -B /opt/pipo-listen-together/live/live.py
Restart=on-failure
RestartSec=3
NoNewPrivileges=yes
PrivateTmp=yes
ProtectHome=yes
ProtectSystem=strict
RestrictAddressFamilies=AF_INET AF_UNIX
IPAddressDeny=any
IPAddressAllow=localhost
CPUQuota=20%
CPUWeight=20
MemoryMax=64M
TasksMax=48
IPAccounting=yes

[Install]
WantedBy=multi-user.target
UNIT

systemctl daemon-reload
systemctl enable --now "$unit"
for attempt in {1..12}; do
    if curl --noproxy '*' -fsS --max-time 2 -o /dev/null http://127.0.0.1:8790/listen-live/health; then
        systemctl is-active "$unit"
        ss -H -lnt 'sport = :8790' | grep -E '127\.0\.0\.1:8790[[:space:]]'
        unlink "$staged"
        exit 0
    fi
    sleep 0.5
done
printf 'The live process did not pass its loopback health check.\n' >&2
exit 1
