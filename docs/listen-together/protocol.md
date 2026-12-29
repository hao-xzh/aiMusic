# 双人一起听接口

同源 HTTPS JSON。安卓首次粘贴私有开房码，存在本机设置，以后直接开房。POST /api/rooms 使用 Bearer 开房码，返回 {id,hostToken,inviteUrl}。邀请链接 /#join=ROOM.INVITE，POST /api/rooms/ROOM/join {invite} 一次换取 {guestToken}。后续请求带 Authorization: Bearer 对应角色 token。结束房间 DELETE /api/rooms/ROOM。统一错误 {error}。无活动自动关闭。

安卓 PUT /api/rooms/ROOM/state，体为 {track:{id,title,artist,cover},queue:[同形曲目],playing,positionMs,durationMs,mediaUrl,lyrics:[{ms,text}],ack}。id 一律字符串，positionMs 为上传时位置。mediaUrl 仅允许可公开解析的受支持音乐 CDN HTTPS/HTTP 音频地址，绝不传 cookie。安卓可以省略不变字段，变更曲目时服务端清除旧媒体/歌词。ack 是已处理的最大命令序号，初始 0。服务端持有当前房间的取流地址，只给持有来宾短期票据的用户转发当前曲。安卓 GET /api/rooms/ROOM/commands?after=N 返回 {commands:[{seq,type,id?,positionMs?,query?}]}。来宾 POST /api/rooms/ROOM/commands {type,id?,positionMs?,query?}，type 是 select/play/pause/seek/search，其中 select.id 必须在 queue 或最近搜索结果。安卓用现有播放/搜索链路执行。PUT /api/rooms/ROOM/search {seq,tracks:[同形曲目]}。主端轮询建议 700ms，约每 2 秒发进度并在变更时立即发。

来宾 GET /api/rooms/ROOM/state 返回 {track,queue,playing,positionMs,durationMs,lyrics,mediaPath,searchResults,searchSeq,ack,updatedAt,serverTime,guestJoined}，positionMs 是服务端在 serverTime 折算的位置。mediaPath 是同源限当前曲目带票据的音频路径，支持 Range，空表示等待音源。cover 只包含公开图片地址。来宾在同一浏览器按房间保存身份，最长 24 小时；重新打开后用服务端状态确认仍可加入。原标签的 sessionStorage 可迁移为新版身份。控制仅对本房间生效。播放器不会把远端状态回送为用户操作。

state.catalogRev 用于差量轮询。携带 ?known=上一次版本时，版本相同的响应省略 track、queue、lyrics、mediaPath、searchResults，来宾与前态合并。命令成功返回 {seq}。服务端仅向当前房间转发同一首歌，限速并根据服务器网卡其他出站流量降低音频速率。当前 CDN 拒绝云机读取时，commands.uploadTrackId 通知安卓从其当前已获播放权限的音源补传。PUT /api/rooms/ROOM/audio-upload?track=ID (Bearer 主持人身份，音频，支持定长及 chunked，单曲上限 32 MiB)；成功后 mediaPath 更新，旧音频票据失效。邀请不能用于查询账号。

同一浏览器领取邀请时带随机 claimId，在 15 分钟内凭同一邀请与 claimId 重试可以恢复丢失的首次响应。来宾的 join/state 响应另设仅音频路径有效的 Secure、HttpOnly、SameSite=Strict Cookie，页面 fetch 使用同源凭据，复制单独的 mediaPath 不能收听。

## 原生接歌音频

仅新版安卓在有来宾时把 Pipo 实际播放链路的音乐编码为 AAC-LC ADTS（48 kHz、双声道、目标 128 kbps），不带其他应用或麦克风数据。旁路服务只监听 127.0.0.1:8790，沿用相同 HTTPS 域、原房间鉴权和成员边界。普通文件播放仍可用。

- 房主 PUT /listen-live/rooms/{id}/chunks/{epoch}/{index}，Authorization: Bearer 房主 token，Content-Type: audio/aac，单包最多 64 KiB，完整 ADTS 帧。epoch 是本轮编码的随机 UUID，index 起于 0 顺序递增。建议每包 约 1 秒；重复包应幂等，网络积压应丢弃过时数据并启用新 epoch。服务端按 AAC 帧计数累计媒体时戳，HLS 分段前加 ID3 PRIV。只有实时播放音频能进入此接口。
- 来宾 POST /listen-live/rooms/{id}/session，Bearer 来宾 token，返回 {ready,playlist}，并设置仅本房间直播路径可用的 Secure HttpOnly Cookie；playlist 是同源 /listen-live/rooms/{id}/index.m3u8。当有足够新鲜分段才 ready；旧房主/不支持的源仍走原 mediaPath。每次 GET 播放列表需有效的房间和成员，分段仅短时保存在内存。服务端不返回后台原 token。
- Safari 使用同一 audio 播连续 HLS，正常切曲不重新挂源。直播模式不对 HLS 调用按单曲位置 seek，歌词/选歌/进度仍走房间协议，用户 seek 通知房主。明确关房/长时间断流会停止，前端可回到原独立歌曲。安卓本机的时间与来宾直播存在短缓冲延迟。

## 来宾点歌与房主队列

在同一私有路径 /listen-live/rooms/{id} 下，GET /queue?after=N 仅供房主轮询，返回 commands、guestOnline 和 liveListening。来宾 POST /queue 提交 {type,id,requestId}，type 为 enqueue（队尾）或 next（下一首），id 必须仍在房间公开队列或最近搜索结果中。请求带可重用的 requestId，返回 seq。房主按序处理后 PUT /queue 提交 {seq,ok,message}，来宾 GET /queue/status?seq=N 获取 {done,ok,message}。旧房主继续支持原来的点击播放。/session 的 queueEnabled 表示新版房主最近是否轮询点歌。

房主 PUT /visual 发布当前歌曲的 {trackId,lyrics,colors}。逐词时间 ms/endMs 为整首绝对毫秒，colors 使用 #RRGGBB，缺少的字段省略。来宾 GET /visual 获取最新内容，按 trackId 匹配播放中的歌曲。各角色沿用原房间的 Bearer 身份。

## 网盘音源与弱网播放

房主的实时音频来自 Android 10 及以上系统的本应用媒体播放捕获。房主需要在房间里启用并完成系统授权。访客收听实时音频期间，安卓暂停同曲普通补传。服务器接收编码后的音频分段，不保存网易云账号或密码。

普通播放优先选择受支持的标准音源。需要手机补传时，安卓使用对应音质的播放器缓存键，边读边上传；原房间服务仍在整曲收齐后开放 Range，单曲上限 32 MiB。可重试的网络错误退避，播放状态与控制轮询保持独立。网页常规校时仅移动到同一段已缓冲的音频，用户跳转单独处理。直播进度根据浏览器可观察的直播边缘距离折算，不能作为精确端到端延迟测量。

## 服务端房间 v2

新版安卓与网页版使用同源 /together/v2。POST /rooms 以原开房码鉴权，body {queue,trackId,positionMs,playing}，返回 {id,hostToken,inviteUrl}，邀请片段为 #join2=ROOM.INVITE。POST /rooms/{id}/join {invite,claimId} 返回 {guestToken}。两个成员 GET /rooms/{id}/state，POST /rooms/{id}/commands {type,requestId,id?,positionMs?,beforeId?}。type 支持 play、pause、seek、previous、next、select、enqueue、playNext、remove、move。服务端串行裁定，重复 requestId 只执行一次，move 的 beforeId 缺省为队尾。GET /rooms/{id}/search?q=… 返回 {tracks}，搜索结果可直接点播。DELETE /rooms/{id} 需房主身份。所有 JSON 房间操作使用 Bearer。旧房间仍用原协议。

曲目包含 id（与现有 App 一致的跨平台字符串）、title、artist、cover、durationMs。state 包含 mode="server"、revision、track、queue、playing、positionMs、durationMs、serverTime、lyrics、mediaPath、mediaPositionMs、mediaEpoch、guestJoined、status。mediaPath 只指向本房间的同源媒体，网页用入房/状态返回的 HttpOnly Cookie，安卓可以 Bearer 鉴权。音频位置 mediaPositionMs 与单曲歌词位置 positionMs 分别计算，媒体尚未就绪时 status=buffering 并冻结房间时钟，可恢复失败时返回 mediaError。seek 还携带 expectedTrackId 和 expectedEpoch，过期操作返回 409；逐曲 M4A 回退使用 fallbackMediaPath 和 positionMs。暂停、跳转和自然接歌都由服务端时间轴决定。

只有房主在房间时也会预取队列中的下一首，按同一规则生成自然接歌。长时间连续播放使用滑动 HLS 清单，已发布分段在窗口内保持原序号。状态中的 mediaAbsolutePositionMs 表示本次媒体时间轴上的位置，mediaWindowStartMs 表示清单窗口的起点，mediaOriginAtMs 对应本次媒体时间轴的 UTC 零点。安卓可结合播放器已加载窗口的开始时间定位，Safari 可结合媒体元素的起始日期定位。旧安卓读取的 mediaPositionMs 是窗口内的坐标，访客读取的是本次媒体时间轴的坐标。歌词和拖动进度始终使用单曲的 positionMs。

房主以 PUT /rooms/{id}/sources {tracks:[{id,title,artist,cover,durationMs,mediaUrl,lyrics,...}]} 发布账号已授权的独立音源与逐词歌词，GET /rooms/{id}/state 的 hostNeeds 字符串数组提示优先补充的曲目。服务器负责预取和生成实际供两端收听的音频。客户端不会向网页暴露提供方的临时音源或账号凭据。

房主明确进入一起听时，可用本机保存的身份继续原房间。若活动房间存在且本机身份已丢失，POST /together/v2/rooms/resume 使用开房码换新的房主身份，保留队列、访客和时间轴。房主点击结束房间即删除它。双方连续 24 小时都没有访问房间或收听媒体时，服务端也会回收房间。网页仅保存自己的成员身份。

房主可以在本房间开放私人网盘的曲目信息供朋友搜索。默认只分享主动入队的曲目。PUT /rooms/{id}/library 只接受房主身份，按代次分批更新索引，最多 3000 首，撤销后清除搜索索引。音源授权和歌词通过单曲 /sources 发布，不包含平台的登录凭据。

iPhone 网页将封面、歌曲名、歌手、单曲总长和进度交给 Media Session。系统支持的播放、暂停、上一首、下一首、定位和快进/快退动作会控制房间。网页中可编辑完整队列和查看逐词歌词。iOS 决定系统「正在播放」及灵动岛可用控件。
