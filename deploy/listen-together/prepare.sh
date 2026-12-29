#!/bin/bash
set -euo pipefail

app_dir=/opt/pipo-listen-together
config_dir=/etc/pipo-listen-together
archive=caddy_2.11.9_linux_amd64.tar.gz
archive_sha=5b8cb7faf8726a2028ad96a66e54e6e81e8f361bc6175e5d22bbd997cc5177fb
archive_size=18020988
release_url="https://github.com/caddyserver/caddy/releases/download/v2.11.9/$archive"

[[ $(id -u) == 0 && $(uname -m) == x86_64 ]]
[[ -x /usr/bin/python3 ]]
for port in 443 8789; do
    if [[ -n $(ss -H -lnt "sport = :$port") ]]; then
        printf 'TCP %s 已被占用，停止部署。\n' "$port" >&2
        exit 1
    fi
done

download_dir=$(mktemp -d /tmp/pipo-listen-together.XXXXXX)
trap 'rm -rf "$download_dir"' EXIT
# This ECS needs parallel ranges for GitHub release downloads. Check each range
# by length and verify the assembled archive against the official release digest.
download_part() {
    local start=$1 end=$2 part=$3 expected http_code
    expected=$((end - start + 1))
    for attempt in 1 2; do
        if http_code=$(curl --disable -4 --fail --silent --location \
            --proto '=https' --proto-redir '=https' --connect-timeout 8 --max-time 55 \
            --max-filesize "$expected" --range "$start-$end" --write-out '%{http_code}' \
            -o "$download_dir/$part" "$release_url?pipo_offset=$start"); then
            if [[ $http_code == 206 ]] && (( $(wc -c < "$download_dir/$part") == expected )); then
                return
            fi
        fi
    done
    printf 'Caddy 下载区间 %s–%s 失败。\n' "$start" "$end" >&2
    return 1
}
export download_dir release_url
export -f download_part
part_size=524288
(
    for ((start = 0, part = 0; start < archive_size; start += part_size, part++)); do
        end=$((start + part_size - 1))
        if ((end >= archive_size)); then end=$((archive_size - 1)); fi
        printf '%s %s part-%03d\n' "$start" "$end" "$part"
    done
) | xargs -n 3 -P 8 bash -ec 'download_part "$@"' _
cat "$download_dir"/part-* > "$download_dir/$archive"
printf '%s  %s\n' "$archive_sha" "$download_dir/$archive" | sha256sum --check --status
tar -xzf "$download_dir/$archive" -C "$download_dir" caddy

install -d -m 0755 "$app_dir" "$config_dir"
install -d -m 0700 "$app_dir/staging" "$app_dir/staging/public"
install -m 0755 "$download_dir/caddy" "$app_dir/caddy"

cat > "$config_dir/Caddyfile" <<'CADDY'
{
    admin off
    auto_https disable_redirects
    default_sni 8.166.101.20

    servers {
        protocols h1 h2
        timeouts {
            read_header 8s
            read_body 330s
            idle 30s
        }
    }

    log default {
        exclude http.log.error
    }
}

https://8.166.101.20 {
    bind 0.0.0.0
    tls {
        issuer acme https://acme-v02.api.letsencrypt.org/directory {
            profile shortlived
            disable_http_challenge
        }
    }
    reverse_proxy 127.0.0.1:8789
}
CADDY

cat > /etc/systemd/system/pipo-listen-together.service <<'UNIT'
[Unit]
Description=Pipo Listen Together
After=network-online.target
Wants=network-online.target

[Service]
DynamicUser=yes
User=pipo-listen
WorkingDirectory=/opt/pipo-listen-together/app
EnvironmentFile=/etc/pipo-listen-together/server.env
ExecStart=/usr/bin/python3 -B /opt/pipo-listen-together/app/server.py
Restart=on-failure
RestartSec=3
NoNewPrivileges=yes
PrivateTmp=yes
ProtectHome=yes
ProtectSystem=strict
RestrictAddressFamilies=AF_INET AF_INET6 AF_UNIX
CPUQuota=25%
CPUWeight=20
MemoryMax=96M
TasksMax=48
IPAccounting=yes

[Install]
WantedBy=multi-user.target
UNIT

cat > /etc/systemd/system/pipo-listen-together-tls.service <<'UNIT'
[Unit]
Description=Pipo Listen Together HTTPS
After=network-online.target
Wants=network-online.target

[Service]
DynamicUser=yes
User=pipo-listen-tls
StateDirectory=pipo-listen-together-tls
StateDirectoryMode=0700
Environment=XDG_DATA_HOME=/var/lib/pipo-listen-together-tls
Environment=XDG_CONFIG_HOME=/var/lib/pipo-listen-together-tls
Environment=GOMEMLIMIT=64MiB
ExecStart=/opt/pipo-listen-together/caddy run --config /etc/pipo-listen-together/Caddyfile --adapter caddyfile
Restart=on-failure
RestartSec=3
NoNewPrivileges=yes
PrivateTmp=yes
ProtectHome=yes
ProtectSystem=strict
RestrictAddressFamilies=AF_INET AF_INET6 AF_UNIX
AmbientCapabilities=CAP_NET_BIND_SERVICE
CapabilityBoundingSet=CAP_NET_BIND_SERVICE
CPUQuota=25%
CPUWeight=20
MemoryMax=128M
TasksMax=64
IPAccounting=yes

[Install]
WantedBy=multi-user.target
UNIT

"$app_dir/caddy" adapt --config "$config_dir/Caddyfile" --adapter caddyfile >/dev/null
systemctl daemon-reload
printf 'Pipo HTTPS 配置与服务单元已就绪。\n'
