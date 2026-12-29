# 部署 Pipo 一起听

广州 ECS `<PIPO_ECS_INSTANCE>` 对外提供 `https://8.166.101.20`。Caddy 通过 TCP 443 申请和续签 Let's Encrypt 公信 IP 证书，Python 应用监听 `127.0.0.1:8789`。两个服务由独立的 systemd 动态用户运行，各有 CPU、内存和任务数上限。[Let's Encrypt IP 证书说明](https://letsencrypt.org/2026/01/15/6day-and-ip-general-availability) · [Caddy ACME 配置](https://caddyserver.com/docs/caddyfile/directives/tls#issuer)

云端操作从环境变量 `PIPO_ECS_PROFILE`、`PIPO_ECS_REGION` 和 `PIPO_ECS_INSTANCE` 读取阿里云 CLI 配置名、地域和目标实例。也可在本目录已忽略的 `.env.pipo-ecs.json` 中填写对应的 `PROFILE`、`REGION` 和 `INSTANCE` 字段。环境变量优先，文件中无需保存访问密钥。请在部署前单独核对目标安全组。

## 首次部署

1. 在 ECS 云助手核对 `rustdesk-oss-hbbs.service`、`rustdesk-oss-hbbr.service` 的运行状态、PID 和启动时间，以及 `ss` 中的 TCP 21115–21117 和 UDP 21116。确认 443 和 8789 空闲，安全组 `<目标安全组 ID>` 只关联这台 ECS，新增 IPv4 来源 `0.0.0.0/0` 到 TCP 443 的入站允许规则。
2. 在 Claudio 项目根目录运行 `python3 deploy/listen-together/cloud-command.py preview`，核对四个源文件、目标路径与大小。依次用同一命令将 `preview` 替换成 `prepare`、`server`、`browser-script`、`public`、`activate`，把各自输出粘贴到同一实例的云助手 Shell 编辑器，逐条立即执行。给 `prepare` 330 秒执行时间。每次先确认上一步成功，再运行下一步。[阿里云云助手执行命令](https://help.aliyun.com/zh/ecs/user-guide/use-the-immediate-execution-feature)
3. 用 `curl -fsS https://8.166.101.20/health` 校验公网证书和后端，再检查 `/`、`/app.js`、`/style.css`。复核部署前后的 RustDesk 服务 PID、启动时间和端口，以及入站规则。

生成 `activate` 命令时会在本地 `output/listen-together/host-code.txt` 创建权限为 `0600` 的开房码。将文件中的开房码填入安卓端，仅分享 App 生成的邀请链接。云助手命令和 ECS 配置只使用开房码的 SHA-256 指纹。提交代码时保留开房码在本地。

再次部署应用代码时，从四文件预览开始，依次执行 `server`、`browser-script`、`public`、`activate`。该步骤会关闭进行中的一起听房间。

## 热更新网页

1. 在项目根目录运行 `python3 deploy/listen-together/web-hot-update.py preview <版本号>`，核对 `index.html`、`app.js` 和 `style.css` 的目标路径、字节数与分片数量。使用唯一版本号。
2. 为每个文件运行 `python3 deploy/listen-together/web-hot-update.py part <版本号> <文件名> <分片编号>`，从 1 开始。将输出粘贴到广州 ECS 云助手，逐条立即执行。
3. 运行 `python3 deploy/listen-together/web-hot-update.py apply <版本号>`，通过云助手校验并原子交换网页目录。复核公网网页、静态资源及 `/health`，并对比四个服务的 PID 与启动时间。已经打开的页面继续运行，重新打开页面时获取新版资源。

需要回退时，通过云助手执行 `python3 deploy/listen-together/web-hot-update.py rollback <版本号>` 的输出，交换本次更新前后两个已保留的目录。热更和回退都在现有服务运行期间执行。

## 发布原生接歌音频

1. 运行 `python3 deploy/listen-together/cloud-command.py live-preview` 核对源文件与目标路径。通过广州 ECS 云助手执行同一工具的 `live-route-preview` 输出，确认新增路由只覆盖 `/listen-live/*`。
2. 用云助手依次执行 `live-source` 和 `live-start` 的输出，确认独立进程在 `127.0.0.1:8790` 的健康检查通过。随后执行 `live-route` 的输出，由 Caddy 读取原配置文件路径并以 SIGUSR1 平滑生效。 [Caddy 信号重载说明](https://caddyserver.com/docs/command-line#signals)
3. 先核对公网 `/listen-live/health` 和 `/health`。网页使用同源 Inter 字体时，调用 `font-cloud-command.py preview <已选 WOFF2 文件名>` 核对路径，再依次执行 `part <文件名> <分片编号>` 和 `install <已选 WOFF2 文件名>` 的输出。核对公网字体后执行网页热更。

需要撤回时，先回退网页，再执行 `live-route-rollback` 的输出，恢复 Caddy 旧路由。此后可以通过 `systemctl disable --now pipo-listen-together-live.service` 停用独立进程。

## 预置 v2 服务端房间

在项目根目录使用已授权的 `<PIPO_ECS_PROFILE>` 阿里云 CLI profile。`python3 deploy/listen-together/v2-cloud.py prepare-runtime` 将 Ubuntu 签名的软件包提取成私有 FFmpeg/ffprobe，并实际生成 AAC/MPEG-TS HLS 验证运行时。提取不改变系统软件包。 [APT 软件包认证](https://manpages.ubuntu.com/manpages/noble/man8/apt-secure.8.html)

1. 用 `v2-cloud.py preview-native <原生.xz>` 核对 xz 和 `.sha256` 映射，用 `stage-native <原生.xz>` 分片传输并验证 Linux ELF。
2. 用 `v2-cloud.py preview <版本号> --native <原生.xz>` 核对发布清单。需要附加模块时逐个传 `--module <模块名>`。用同样参数执行 `stage`，将固定清单写入独立发行目录。
3. 用 `v2-cloud.py activate <版本号>` 首次启动 `127.0.0.1:8791` 上的 v2 服务，并核对 `/together/v2/health`。替换尚未发布的候选时，额外传入 `--replace-isolated <上一候选版本号>`。只有公网健康路由仍为 404 且没有保存房间时才切换独立 v2 服务。

发行目录内的三份静态文件为站点根的待发布版本，包内 v2 JSON API 路径为 `/together/v2/*`。先完成隔离验收，再发布 API 路由与根网页。手工检查通过 `v2-cloud.py run <本地 Shell 脚本> --timeout <秒> --label <调用名>` 走同一 CLI。 [云助手 RunCommand](https://help.aliyun.com/zh/ecs/developer-reference/api-ecs-2014-05-26-runcommand)

## 停用一起听

在云助手运行 `systemctl disable --now pipo-listen-together.service pipo-listen-together-tls.service`，再移除本次新增的 TCP 443 安全组规则。用部署前的 PID 和监听端口复核 RustDesk。

## 服务端主持的双人房间

V2 使用独立单元 `pipo-listen-together-v2.service` 和回环端口 8791。Caddy 将 `/together/v2/*` 转给它。旧房间由 8789 和 8790 继续提供。安卓与 iPhone Safari 从 V2 读取同一个 AAC/HLS 节目，完整队列、歌词和媒体时间轴由房间服务管理。

运维命令使用本机阿里云 CLI 的 `<PIPO_ECS_PROFILE>` OAuth 配置。首次部署用 `v2-cloud.py prepare-runtime` 在私有目录提取 Ubuntu 官方 FFmpeg 和 ffprobe。使用 `preview-native`、`stage-native` 预置原生普通接歌工具和同名校验文件，再用 `preview`、`stage` 核对并传输明确的文件清单。每版使用独立发行目录，下载的音乐和成员票据不进入发行目录。

在项目根目录运行以下命令可预览这一版的公网切换。

```sh
python3 deploy/listen-together/v2-route.py preview 20261127-v2-r2
```

首次启动使用 `v2-cloud.py activate <发行标识>`。确认回环健康和独立房间的双成员控制、媒体与自然接歌后，用上述入口的 `publish` 平滑加载 Caddy 路由并原子替换三个网页文件。`rollback` 恢复该次保存的原网页目录和代理配置。发布后分别检查 `/health`、`/listen-live/health`、`/together/v2/health` 及三个网页文件。更新已对外运行的房间服务前，需单独安排切换窗口。

接歌诊断可查看 `journalctl -u pipo-listen-together-v2.service --since '15 min ago'`。自然交接的 `room playback` 记录包含房间成员数、实际过渡方式和音频重叠毫秒数。每次过渡的 `transition_media_sent` 分角色记录服务端首次完成混合分段响应。手机是否解码、扬声器是否连续发声，仍需结合端上表现判断。

长房间修复版沿用现有 V2 路由，只需在确认的窗口内切换房间进程与网页。切换前为私有 `room.json` 保留同权限快照。若回退到 r2，先停新版进程，从最新状态副本移除仅新版识别的 `waiting_for_next` 字段，保留原有文件权限、成员、队列和位置，再启动 r2。

2026-11-27 已发布 `20261127-v2-r3c`。本次升级的回滚资料位于 `/opt/pipo-listen-together/v2/promotion/20261127-v2-r2-to-20261127-v2-r3c`。广州隔离单人房用七首真实曲目完成六次自然交接，同一 HLS 序列持续到 322.831 秒。三次音频重叠分别为 1.8、1.0、1.0 秒，另三次为保护性衔接，六组过渡分段均完成房主端请求。发布后已核对三个公网健康入口和三个网页文件。
