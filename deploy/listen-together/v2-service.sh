#!/bin/bash
set -euo pipefail

base=/opt/pipo-listen-together/v2
unit=pipo-listen-together-v2.service
[[ $RELEASE =~ ^[A-Za-z0-9][A-Za-z0-9-]{0,59}$ ]]
release="$base/releases/$RELEASE"

test -s "$release/.release.json"
test -x "$release/bin/pipo-splice"
test -x "$base/runtime/bin/ffmpeg"
test -x "$base/runtime/bin/ffprobe"
test -r /etc/pipo-listen-together/server.env

switch_release() {
    local link="$base/.current-$$"
    ln -s "$1" "$link"
    mv -Tf "$link" "$base/current"
}

rollback=
if systemctl is-active --quiet "$unit"; then
    current=$(readlink -f "$base/current")
    if test "$current" != "$release"; then
        if [[ -z $REPLACES || $current != "$base/releases/$REPLACES" ]]; then
            printf 'Another v2 release is running. No files changed.\n' >&2
            exit 1
        fi
        public=$(curl --noproxy '*' --connect-to 8.166.101.20:443:127.0.0.1:443 --max-time 5 -sS -o /dev/null \
            -w '%{http_code} %{ssl_verify_result}' https://8.166.101.20/together/v2/health)
        state=/var/lib/pipo-listen-together-v2
        if [[ $public != '404 0' || ! -d $state || -e $state/room.json ]]; then
            printf 'Replacement requires loopback-only service with no stored room. No files changed.\n' >&2
            exit 1
        fi
        rollback=$current
        switch_release "$release"
        if ! systemctl restart "$unit"; then
            switch_release "$rollback"
            systemctl restart "$unit"
            exit 1
        fi
    fi
else
    test -z "$REPLACES"
    if [[ -n $(ss -H -lnt 'sport = :8791') ]]; then
        printf 'TCP 8791 is already occupied. No files changed.\n' >&2
        exit 1
    fi

    switch_release "$release"

    cat > "/etc/systemd/system/$unit" <<'UNIT'
[Unit]
Description=Pipo Listen Together authoritative v2 room
Wants=network-online.target
After=network-online.target

[Service]
DynamicUser=yes
User=pipo-listen-v2
UMask=0077
StateDirectory=pipo-listen-together-v2
StateDirectoryMode=0700
WorkingDirectory=/opt/pipo-listen-together/v2/current
EnvironmentFile=/etc/pipo-listen-together/server.env
Environment=PIPO_V2_BIND=127.0.0.1
Environment=PIPO_V2_PORT=8791
Environment=PIPO_V2_DATA_DIR=/var/lib/pipo-listen-together-v2
Environment=PIPO_V2_AUDIO_BPS=73728
Environment=PIPO_V2_FFMPEG=/opt/pipo-listen-together/v2/runtime/bin/ffmpeg
Environment=PIPO_V2_FFPROBE=/opt/pipo-listen-together/v2/runtime/bin/ffprobe
Environment=PIPO_V2_SPLICE=/opt/pipo-listen-together/v2/current/bin/pipo-splice
ExecStart=/usr/bin/python3 -B /opt/pipo-listen-together/v2/current/room_v2.py
Restart=on-failure
RestartSec=3
NoNewPrivileges=yes
PrivateTmp=yes
ProtectHome=yes
ProtectSystem=strict
RestrictAddressFamilies=AF_INET AF_INET6 AF_UNIX
CPUQuota=40%
CPUWeight=20
IOWeight=20
MemoryMax=384M
TasksMax=64
IPAccounting=yes

[Install]
WantedBy=multi-user.target
UNIT

    systemd-analyze verify "/etc/systemd/system/$unit"
    systemctl daemon-reload
    systemctl enable --now "$unit"
fi

for attempt in {1..16}; do
    if health=$(curl --noproxy '*' -fsS --max-time 3 http://127.0.0.1:8791/together/v2/health 2>/dev/null); then
        printf 'V2 health %s\n' "$health"
        ss -H -lnt 'sport = :8791' | awk '
            $4 == "127.0.0.1:8791" { found=1; next }
            { invalid=1 }
            END { exit !(found && !invalid) }'
        printf 'V2 socket checked: IPv4 loopback only.\n'
        systemctl show "$unit" -pActiveState -pMainPID -pActiveEnterTimestampMonotonic -pMemoryMax -pCPUQuotaPerSecUSec
        exit 0
    fi
    sleep 0.5
done
printf 'V2 loopback health check did not succeed.\n' >&2
if [[ -n $rollback ]]; then
    switch_release "$rollback"
    systemctl restart "$unit"
fi
exit 1
