# 单播放器无缝拼接（Single-Player Splice）实施计划

> 状态：设计已定，实施中（2026-10-27）。本文件是该重构的设计事实唯一来源；进度见文末“实施进度”。

## 设计（工作流 handoff-architecture 产出）

**结论：Apple 的交接语义可以照搬，但它的结构在 Android 上照搬过来会更不稳。**

照搬的语义是：B 一开始播放就不再换播放器，队列在重叠起点就前进到 B，A 变成"隐藏尾声"播完后丢弃。Apple 的稳定靠的是两台 deck 共用一个主机时钟，B 按时间戳精确起播。Android 的 ExoPlayer / AudioTrack 没有这个能力，现在小米上 300ms 以上、而且忽长忽短的出声滞后，就是缺这个能力的表现。在 Android 上要让两路音频共用一个时钟，只能在进入 AudioTrack 之前把它们混好。所以等价做法是：**只用一个 ExoPlayer。到 A 的出点 E，队列自然前进到 B 的"渲染条目"（Rust 预先混好的重叠段，加上 B 余下部分的原声，在同一个文件里）**。整个过渡没有任何两个播放器之间的交接，也不需要 seek。

以下内容基于只读源码与反编译核对，没有构建，也没有上真机。标注【源码】的是本次直接核对过的，【报告】引自 Media3 选项报告，【推断】【需真机】按字面理解。

---

## 1. Apple 实际怎么做（证据强度）

1. 【事实，强】对外只有一个 `AVQueuePlayer`，下面是 `FigPlayerOverlap`，内部两个 sub-player 轮流使用。依据是字符串 `sub-players: [%p, %p] active index`，以及函数 `swapActiveSubPlayer`、`enterOutroForItem`、`exitOutroForItem`。
2. 【事实，强】B 提前在空闲的 deck 上准备好、定位到入点，然后**按主机时间锚点起播**。依据：`BossSetRateAndAnchorTime(… hostTime …)`、`mediaTime anchored in AQ at hostTime`。这是 Apple 对得准的根本原因。
3. 【事实，强】到重叠起点时队列就前进了：`CurrentItemDidChange`，原因是 `AdvanceForOverlappedPlayback`。A 被移出队列，在另一台 deck 上作为 outro 播完，到 `overlappedPlaybackEndTime` 后移除。
4. 【推断，较强】B 全程不再 seek，也不迁移到另一台 deck。非活动 deck 发出的通知会被直接丢弃。
5. 【事实】计划内容全是参数：`seekTime`、`advanceTime`、`overlappedPlaybackEndTime`、`speedRamp`（分段的源时间到目标时间映射）、`audioMix`，播放时实时执行。【推断】没有离线渲染音频。
6. 【事实】每首歌各有一条 1 入 1 出的效果链（`SmartTransitions` DSPGraph）。【推断】两首歌在系统输出端相加。
7. 【事实】门禁规则：B 必须紧跟在 A 之后；过渡中跳转或快进、快退一律取消；太晚、或落在冷启动余量内就不建立过渡；过渡中的用户操作先暂存，等过渡状态处理完再执行（`deferredUserEvent`）；回到 A 时重建整个播放栈。
8. 【事实】能否重叠的判断里没有采样率条件，开启 Hi-Res 时不提供过渡。【推断】44.1k 与 48k 可以混接，由各 deck 自己重采样。"正在播放"和统计以 pivot 为准（【推断】）。

**为什么 Android 不能照搬双 deck 的结构：**
- AudioTrack / ExoPlayer 没有"在某个主机时刻起播"的接口，起播延迟不可控（真机实测 300ms 以上且不稳定）。
- 一个 ExoPlayer 里不能同时开两个音频 renderer，会抛 `Multiple renderer media clocks enabled`【报告】。
- 自己写的门面不能用 `ForwardingSimpleBasePlayer`（它的底层 player 是 final），要自写 SimpleBasePlayer，并把服务里全部监听逻辑改为跟随活动 deck。

照搬结构（方案 D）只能去掉"交接"这一类故障，重叠期间的起播偏差和辅播放器卡顿仍然存在。

---

## 2. 选定架构：单播放器 + 渲染条目（下文称 R_B）

**做法**
- 队列里 A 后面的 B，在提交（commit）之后换成 `R_B`。它是一个本地 WAV：`[重叠段 D：A 从 E 起的尾段 × B 从 b0 起的头段，变速、效果、响度都已渲染进去]` 后面直接接 `[B 余下部分的原声，一直到结尾]`。
- A 条目用"动态尾裁剪"，在 E 处结束。
- 到 E 时 ExoPlayer 自然 gapless 前进到 R_B：同一条 AudioTrack、同一个时钟，没有 seek，也没有第二个播放器。
- 下一次过渡时，R_B 自己就是 A，它的 WAV 直接作为渲染输入。两边都由 Rust 解码，接缝是样本级的。

**对比**

| 方案 | 有无交接 | 主要不稳定来源 | 结论 |
|---|---|---|---|
| D 双 deck + SimpleBasePlayer 门面 | 角色互换，无交接 | 起播偏差几毫秒到几百毫秒；B 所在 deck 起播或卡顿；门面要完整实现 Player 语义；整个服务都要改为跟随活动 deck | 否 |
| S 组合条目：`[T][B 裁剪, 预滚包装]` | 无 | T→B 接缝涉及两个解码器，B 冷启动，VBR 的 seek 偏差，约 200 行 SampleStream 包装，B 还依赖网络 | 否 |
| **S-full：R_B = T + B 余段（选定）** | **无** | 只剩第一次 A→T 接缝涉及两个解码器（一次性标定解决）；占磁盘 | **是** |
| M1 混入 A 尾的旁路 | 无 | 旁路状态机复杂；B 必须保持 1 倍速 | 否 |
| S2 全部由 Rust 出 PCM | 无 | 工程量 2–3 周 | 作为后备升级路线 |

**S-full 稳定的原因：**
- 重叠期间只有一个本地文件在出声，不受网络影响，也不存在辅播放器卡顿。
- 暂停、变速、音频焦点都由单个播放器自然处理，不需要状态机。
- 可以直接删掉 seek 滞后学习、变速追平和 180ms 交接。
- A 的回声、混响尾巴可以自然延续到 B 的余段里，不会在接缝处被截断（每个流边界都会 flush 实时 processor，所以以前做不到）。

---

## 3. 数据流与时序

### 3.1 时间线（以 A 为当前曲）
1. **A 成为 current**（`onMediaItemTransition`）：`TransitionPlanner` 立刻为 (A, `nextMediaItemIndex` 对应的那首) 做规划。结构数据已经预取了 30 首，所以通常可以马上出结果。规划得到 E_plan、b0、D、风格、速度比、`pivot = handoffT·D`。
2. **发起渲染 v2**：条件是 A、B 都已整曲缓存（`TrackCacheWarmer` / `MediaCacheAudioFiles.acquire`），门禁通过，并且 `E − 当前位置 ≥ max(20s, 2×最近一次实测渲染耗时 + 3s)`。在 IO 线程执行，可取消。
3. **渲染完成立即提交**，前提是 `E − 当前位置 ≥ 3s` 且这一对仍然有效。提交分两步，都在播放线程上按先后顺序执行：
   - `player.replaceMediaItem(nextIndex, R_B)`
   - `DynamicClippingMediaSource(A).setEnd(E_clipUs)`：post 到播放 looper，先 `updateClipping`，再 `refreshSourceInfo`。

   【报告】A 的读取期还没读过新终点时，缩短正在播放的 period 不会触发 seek，只会重建已经预加载的下一个 period。读取期在 E 前大约"AudioTrack 缓冲 250–750ms + 解码在途"时才前进，所以留 3s 截止有约 3 倍余量。
4. **E − 3s**：冻结，不再提交。撤销提交（uncommit）一直允许到 E − 1.5s。
5. **到 E**：自动前进到 R_B，原因是 AUTO。session 和通知切换到 B，听到的是重叠段。
6. **E + pivot**：App 内 UI 切换标题和歌词（可选），播放统计在这里切点。
7. **E + D**：在同一个文件里从重叠段进入 B 原声，没有任何事件。

### 3.2 渲染 v2（改 `render.rs`）
**输入**
- `outgoing{ path | url+cacheKey, mode: exo-gapless | exo-raw | wav, startMs=E_plan, gain }`
- `incoming{ …, startMs=b0, gain }`
- `durationMs`、`tempoRatio`、`style`、`outputSampleRate`、`outputChannels=2`、`maxBytes`

**处理**
- **E 对齐到帧边界。** 用 Rust 解出的包时间戳，在 A 条目的坐标里取 E 之后第一个帧边界，记为 E_snap。压缩格式按实际包边界；WAV 按 ExoPlayer WavExtractor 的 100ms 块网格（【报告】）。返回 `outgoingClipEndUs = E_snap − 半帧`。ClippingSampleStream 保留 `timeUs < endUs` 的整帧，所以 A 的最后一个可闻样本正好落在 E_snap。
- **去掉导入段**（`leadIn = 0`）。A 那部分从 E_snap 开始。
- **B 写到结尾。** 重叠段结束后，从 WSOLA 映射到的输入位置起按原样写到 B 结束。必须**流式写 WAV**：整首用 f32 存在内存里约 85MB，不可接受。现在的 `write_wav` 是先整段放在内存再写。
- **采样率。** 去掉 `render.rs:122-125` 的"采样率不同就拒绝"。改为输出 A 实际播放时的采样率（读 A 的 sink 输入 Format），B 用 rubato 重采样。这样 AudioTrack 一直满足复用条件【源码：`DefaultAudioSink.handleBuffer` 只有 `canReuseAudioTrack` 为 false 时才会新建 AudioTrack】。
- **门禁。** 高解析度音源也拼接（2026-11-02 起，不再沿用 Apple 的 Hi-Res 规则，见文末实施进度）。A 输出不是双声道、或不是 16-bit 时不做。B 是单声道就在 Rust 里补成立体声。B 余段超过 12 分钟、或剩余空间不足 512MB 时不做。
- **输出**：`path`、`sampleRate`、`durationMs`、`transitionItemMs(D)`、`pivotItemMs`、`outgoingClipEndUs`、`restStartSourceMs`、`timeMap[[itemMs, sourceMs]…]`（Apple speedRamp 的等价物）、`limiterReductionDb`，以及解码、拉伸、写盘各自的耗时。

### 3.3 条目与媒体源（Kotlin）
- **新建 `PipoMediaSourceFactory`**，替换 `DefaultMediaSourceFactory(cacheDataSourceFactory)`：
  - 普通条目：先用完整的原 MediaItem 建 `ProgressiveMediaSource`，保证 `getMediaItemAt` 拿到的仍带 clippingConfiguration，再包一层 `DynamicClippingMediaSource`。
  - `file://` 的渲染条目走 `DefaultDataSource`，**不经过 CacheDataSource**。【源码】现在的 factory 会把本地文件也写进媒体缓存。
- **`DynamicClippingMediaSource` / `DynamicClippingMediaPeriod`**：按 Media3 的 Clipping 实现改写（Apache-2.0）。【源码】`ClippingMediaSource` 是 final，`ClippingTimeline` 是私有的。改写后：
  1. 结束点可变，并保留原条目的静态头尾去静音裁剪。
  2. 可过渡条目的 `encoderPadding` 一律置 0。否则 gapless 切换时会丢掉末尾 padding，A 提前 25–45ms 结束（【报告】）。
  3. 在 `readData` 改写 Format 时写入 `customData = StreamTag(itemUid, renderId?, gainLinear)`。

  同专辑连号的 gapless 对不做过渡，继续用普通裁剪条目。
- **R_B 条目**：
  - `mediaId = B.id`（队列、VM 的匹配逻辑不变），`uri = file://…/transitions/<renderId>.wav`。
  - metadata 用 B 的，extras 加 `RENDER_ID`、`ORIGINAL_URI`、`ORIGINAL_CACHE_KEY`、`ORIGINAL_CLIP_*`。
  - 进程内的 `RenderedItemRegistry` 用 renderId 保存 timeMap、pivot、文件路径和原始 MediaItem。

### 3.4 响度增益必须在流边界上精确切换（S 方案的硬前提）
- 【源码】现在是 `onMediaItemTransition` 回调里 `playbackGain.applyForRms`，这时处理器已经领先播放 0.25–0.75s。
- 渲染条目把增益烘焙在内部（tag 上的增益为 1.0），如果沿用现在的切法，重叠段开头约 0.5s 会被 A 的增益再压一次，最多 −12dB。
- **改法**：新建 `StreamTagAudioSink`（继承 `ForwardingAudioSink`），在 `configure(inputFormat)` 时读 `customData`，把增益暂存到 `LoudnessGainProcessor`。处理器在 `onConfigure` 时保存暂存值，在 `onFlush` 时生效。
- 【源码】依据：
  - `MediaCodecAudioRenderer` 构造 sink 输入 Format 时会带上 `setCustomData(format.customData)`。
  - `DefaultAudioSink.configure` 只生成 `pendingConfiguration`；`handleBuffer` 先把旧流排空，再换配置并 `setupAudioProcessors()`，后者会 flush 整条处理链。
- 用户 seek 时 `flush()` 改为恢复"当前条目"的增益。
- `TransitionFxProcessor` 不再参与过渡，第 6 步删除。效果全部由 `render.rs` 的 `apply_deck` 渲染：LP/HP/dry/echo/reverb/gain/tempo 加限幅。【源码】7 种风格都声明了 render 引擎。

### 3.5 用户看到什么
- **通知 / 锁屏**：到 E 切换到 B（同 Apple AV 层）。进度从 0 开始，时长是 R_B 文件长度，约等于 B 总长 − 入点 + 拉伸带来的差值。
- **App 内**：
  - VM 新增 `currentSourcePositionMs()`：渲染条目通过 timeMap 换算；普通条目是条目位置 + clipStart。
  - 歌词和进度条改用源时间。【源码】现在的歌词直接读 `MediaController.currentPosition`，也就是条目坐标，看不到 clipStart 补偿。去静音裁剪过的条目很可能已经存在歌词偏移，换算时一并修正。
  - 在重叠段里、B 的时间早于第一句时，歌词显示前奏状态。
  - 标题和封面可以选择在 pivot 才切换，不影响音频。
- **统计**（`PlaybackBehaviorTracker` / 风格反馈）：以 pivot 为准。

---

## 4. 各种情况怎么处理（兜底一律是普通 gapless，绝不 seek）

| 事件 | 处理 |
|---|---|
| 暂停 / 继续、变速、音频焦点与避让 | 单个播放器，不需要任何特殊处理 |
| 在 A 内 seek，目标 < E−3s | 正常执行。如果 A 是 Xing VBR MP3、ADTS 这类时间戳不精确的格式，本对过渡作废（撤销提交） |
| 在 A 内 seek，目标 ≥ E−3s，且已提交 | 先撤销提交（恢复 A 的结束点、换回原始 B），等 `onTimelineChanged` 后再执行这次 seek（即 Apple 的 deferredUserEvent） |
| 在 R_B 内 seek，目标 ≥ D | 在文件内直接 seek（本地、快） |
| 在 R_B 内 seek，目标 < D；或 seekTo(0)；或"上一首"且位置 > 3s | 换回原始 B，按 timeMap 换算后的源位置播放（相当于 Apple 的重建播放栈，用户操作本来就是一次切断） |
| 在 R_B 里按"上一首"且位置 ≤ 3s | 回到 A。A 的结束点仍是 E，重放时还会走同一个过渡，本对提交仍然有效 |
| 重叠中按下一首 | 正常跳到 C；R_B 进入清理流程 |
| 下一首变了（队列编辑、Agent、随机播放开关） | E−1.5s 之前：撤销提交。之后：接受变化，A 在 E（乐句边界）结束，新的下一首从头播放，并记一条日志 |
| 规划变化 | 每对只提交一次；提交之前可以重新规划 |
| 渲染迟到或失败 | 不提交，走普通 gapless |
| 断网 | 提交前：渲染拿不到完整文件，不做过渡。提交后：R_B 是本地文件，不受影响；A 从缓存播放 |
| A 换签 URL、坏源恢复、看门狗内部 seek | 先撤销提交，再走现有的恢复逻辑 |
| R_B 播放出错 | 本地恢复：换回原始 B 并跳到换算后的位置，不走换签 URL |
| 单曲循环 | 不提交；在 R_B 上开启单曲循环时，立即换回原始 B |
| 杀进程后恢复 | lastPlayback 保存原始条目和源时间位置；registry 不持久化 |
| 清理 | 最多保留 3 个渲染文件；已经落后 2 首以上的，换回原始条目再删文件 |

---

## 5. 实施步骤（每一步之后 App 都能正常工作）

**第 0 步：只加诊断。**
- 在主播放器上挂 `AnalyticsListener`，记录 `onAudioTrackInitialized`/`Released`、`onAudioUnderrun`、`onAudioSinkError`。
- `StreamTagAudioSink` 先只记日志。
- 文件：`PipoPlaybackService.kt`、新建 `playback/splice/StreamTagAudioSink.kt`。

**第 1 步：媒体源与按流边界切增益（行为基本不变，顺带修好现有 gapless 增益滞后）。**
- 新建 `playback/splice/PipoMediaSourceFactory.kt`、`DynamicClippingMediaSource.kt`、`StreamTag.kt`。
- 修改 `LoudnessGainProcessor.kt`、`PlaybackGain.kt`（暂存增益），以及 `PipoPlaybackService.kt`：主播放器换成新 factory 和新 sink，删掉主播放器上 `applyForRms` 这条回调路径。辅播放器先不动。

**第 2 步：Rust 渲染 v2（与 v1 并存）。**
- 修改 `native-bridge/src/audio/render.rs`：加 `render_v2`、帧对齐、流式写 WAV、timeMap。
- 新建 `resample.rs`；`Cargo.toml` 加 `rubato`；修改 `mod.rs` 和 JNI 命令。
- 修改 `data/TrackStructure.kt`（`RenderedTransitionV2`）、`JsonRustPipoBridge.kt`、`RustBridgeRepository.kt`、`PipoRepository.kt`、`EmptyPipoRepository.kt`、`transition/TransitionRenderer.kt`。

**第 3 步：提交逻辑（加开关，默认关闭）。**
- 新建 `playback/splice/TransitionCommitter.kt`（commit/uncommit/截止时间/deferred seek）和 `RenderedItemRegistry.kt`（含 `PlaybackTimeMap`）。
- 修改 `SeamlessFeatureFlags.kt`：加 `singlePlayerSpliceEnabled`。
- 修改 `SmartAutoMixer.kt`：开关打开时只走"规划 → 渲染 v2 → 提交 / 普通 gapless"，不启动 `CrossfadeController`。
- 修改 `TransitionPlanner.kt`：所有风格都按 render 处理；handoffT 改作 pivot；加门禁（B 紧跟 A、单曲循环、时长、声道、高于 48k、时间戳不精确且 seek 过）。

**第 4 步：会话层与 UI 接入。**
- `RecoveringNotificationPlayer.kt`：拦截 seek、上一首、单曲循环，实现 deferred seek。
- `PlayerViewModel.kt`：加 `currentSourcePositionMs`；歌词改用它；把 `CrossfadeController.protectsMediaItem` 换成 `TransitionCommitter.protects`；预热时跳过 `file://`。
- `PipoPlaybackService.trackForMediaItem`、`PlaybackCacheKeys.kt`、`BackgroundAgentContinuation`：渲染条目读 extras 里的原始 URI 和 cacheKey。
- `PlayerMediaFactory.kt`：给条目标记"可过渡"。

**第 5 步：开关打开，上真机验证并标定（见第 6 节）。**

**第 6 步：删除旧链路。**
- 删除 `CrossfadeController.kt`、`BeatPhaseAlignment.kt`、`TransitionFxProcessor.kt`。
- 删除服务里的辅播放器、`auxPlaybackGain`/`auxTransitionFx`、各处的 `ownsTransition` 分支，以及 `SmartAutoMixer` 的实时路径和 main-only 路径。
- `TransitionRuntime.kt` 里的 `TransitionVerifier` 改成校验接缝。删除 render v1 的导入段和尾段代码。
- 更新 `docs/development/smart-transition-plan.md` 的 §4.4 和项目记忆。

**第 7 步（按需）**：pivot 的 UI 切换；如果标定时发现某种编码的偏移不是常数，那种编码升级到 S2（Rust PCM MediaSource）。

粗估工作量 2–3 周，第 2、3 步最重。

---

## 6. 真机验证（只加诊断事件，不加自动化测试）

**新增事件**（写入 `files/diagnostics/diagnostics-current.ndjson`）：
- `st_plan`：pairKey、E、b0、D、风格、编码、采样率、坐标模式（gapless/raw/wav）。
- `st_render_start` / `st_render_ready` / `st_render_failed`：总耗时、解码/拉伸/写盘各自耗时、文件字节数、输出采样率、是否重采样、E_snap、帧长 N。
- `st_commit`：距 E 的余量、当时位置。`st_commit_skipped`：原因（太晚、未渲染、配对不符、单曲循环、声道、高于 48k、磁盘、时长、时间戳不精确）。
- `st_uncommit`：原因，以及是否带了延迟 seek。
- `st_stream_boundary`（sink 在播放线程上记）：tag、生效的增益、新流第一个 buffer 的 presentationTimeUs、AudioTrack 是复用还是新建。
- `st_auto_advance`：在 E 处前进的原因（应为 AUTO）、前后 1s 内的 underrun 次数。
- `st_user_event_in_overlap`：事件类型、条目时间、是否已过 pivot。
- 接缝采集（调试开关，只在标定时打开）：用 `TeeAudioProcessor` + `WavFileAudioBufferSink` 抓 E 前后各 200ms，与 Rust 解码结果做互相关，得出样本偏移。

**场景矩阵**：
- 编码：MP3 CBR、MP3 VBR（Xing）、AAC/M4A、FLAC，以及 44.1k↔48k 混接。
- 输出：小米 + 蓝牙、有线耳机。
- 操作：重叠中暂停、重叠中向回 seek、在 E−2s 编辑队列、重叠中下一首、提交后开飞行模式、连续 10 首级联、单曲循环开关、剩余空间不足。

**通过标准**：
- 在 E 处 AudioTrack 新建次数为 0，前后各 1s 内 underrun 为 0。
- 每种编码的接缝偏移为 0 个样本，或者是一个稳定的常数（写进 Rust 补偿）。
- 提交余量 ≥ 3s。
- 开关打开后不再出现任何 `realtime_crossfade_*` 事件。
- 用户试听：无停顿、无重复、无音量跳变。

**不会因为本方案自动消失、仍需真机确认的问题：**
- 第一次过渡的 A→T 接缝两边是不同解码器（MediaCodec 与 symphonia），偏移是否为 0 必须靠标定确认。
- 从 MediaCodec 解码切到 WAV bypass 时，排空、重新初始化之间会不会 underrun。
- WAV 块网格的常数取自报告，要用接缝采集确认。

相关文件：
- `/Volumes/soft/Claudio/android-native/app/src/main/java/app/pipo/nativeapp/playback/PipoPlaybackService.kt`（:566-583 主播放器处理链，:907-948 辅播放器与 CrossfadeController 的构造）
- `/Volumes/soft/Claudio/android-native/app/src/main/java/app/pipo/nativeapp/playback/SmartAutoMixer.kt`（:1006-1110 规划，:1112-1195 `readyRender`）
- `/Volumes/soft/Claudio/android-native/app/src/main/java/app/pipo/nativeapp/playback/CrossfadeController.kt`
- `/Volumes/soft/Claudio/android-native/native-bridge/src/audio/render.rs`（:122-125 采样率拒绝，:293 起 `decode_segment`，:895 起 `write_wav`）
- `/Volumes/soft/Claudio/android-native/app/src/main/java/app/pipo/nativeapp/playback/PlayerViewModel.kt`（:2601 `currentPlaybackPositionMs`）
- `/Volumes/soft/Claudio/docs/development/smart-transition-plan.md`


## 边界/产品审查（必须落实）

- **[blocker]** §4 表只覆盖了 R_B 内 seek、R_B 内上一首、重叠中下一首；§3.1 渲染完成立即提交，最早在 A 刚开始时就提交
  - 问题：提交后 R_B 一直占着 A 的下一首位置。只要不是自动前进进入 R_B，都会从 R_B 的 0 点开始播。具体包括：A 播放中点下一首、通知或耳机的 next、在 C 里点上一首、队列里点 B、Android Auto 当前队列点 B、Agent seekTo。用户会先听到刚刚想跳过的 A 尾声叠在 B 上，而且 B 是从 b0 起播（最深 45s），不是从头。跳歌是 AI 电台里最高频的操作
  - 处理：规则改成：R_B 只在从 A 以 reason=AUTO 前进时有效。在唯一入口处理：主播放器 onMediaItemTransition 里，reason≠AUTO 且落到渲染条目时，立即换回原始 B，定位到 clipStart（这是用户操作带来的切断，可以接受一次缓冲）。同时在 RecoveringNotificationPlayer 拦截 seekTo(index,…)/seekToNext*/seekToPrevious*，目标是已提交的 R_B 时先撤销提交再执行，避免先出声再换。渲染可以早做，提交推迟到 E−8~10s，缩小暴露窗口

- **[blocker]** §3.5 歌词和进度条改用源时间，只改读位置的地方
  - 问题：歌词请求本身用 player.duration 当曲目时长做匹配。R_B 的 player.duration = B 总长 − b0 + 拉伸差（b0 最深 45s），和在线歌词候选的时长差远超 2s 容差；预取请求按 1s 容差判定不匹配，会被丢弃重查。结果是每首经过过渡的歌，歌词都会缺失或退化成低质量来源。validTimings 也用这个时长做校验
  - 处理：凡是表示“曲目时长”的地方，都改用源时长（SOURCE_DURATION_MS_EXTRA，或 RenderedItemRegistry 里的原始 MediaItem），不再读 player.duration。至少包括：syncFrom 的 lyricTrack、PlaybackBehaviorTracker、seekTo(fraction)。registry 提供 sourceDurationMs(mediaItem)，再把 grep 到的 player.duration 调用逐个归类

- **[major]** §3.3 用 DynamicClippingMediaSource.setEnd 截 A；§4 写了“A 换签 URL…先撤销提交”
  - 问题：E 是 MediaSource 实例的运行时状态，不在 MediaItem 里。VM 有多条路径会替换 A 或 B。一是当前曲换签：refreshTrackUrlAndResume 用 getMediaItemAt(idx).buildUpon().setUri() 替换正在播的 A，新建的 source 没有 E，A 播完整首后再进入 R_B，A 的尾声会播两遍，正是现场的“重复”症状。二是 applyPreparedTracks、refreshTrackForPrewarm、updateResolvedAutoMixTrack 会把 R_B 换回原始 B，却不恢复 A 的终点，结果 A 在 E 硬切、B 从头播。现有保护只覆盖“下一首”这一个 id，也只在实时交接期间有效；新方案的提交会持续整首 A。而且这些替换是 VM 通过 MediaController 发出的，服务端只能看到一次 timeline 变化
  - 处理：TransitionCommitter.protects(id) 在整个提交期间同时保护 A 和 B 的 id。committer 在 onTimelineChanged 时校验两件事：A 的 period/source 仍是被 setEnd 的那个实例，A 的下一首仍是 R_B。任一条件不成立，就把两半一起撤销。工厂创建 DynamicClipping source 时，按 mediaId+uri 从 registry 读出已提交的 E，保证重建后的 source 状态一致

- **[major]** §4 清理：最多保留 3 个渲染文件；落后 2 首以上的换回原始条目再删文件
  - 问题：Rust 端已经有独立的删除逻辑：每次渲染后按 mtime 只保留 8 个；设置页“清除缓存”会整目录删除。一个 R_B 约 40MB（4 分钟、16-bit 立体声），8 个约 320MB，常驻 filesDir。快速跳歌产生的新渲染可能把正在播或已提交的 R_B 修剪掉。清缓存时正在播的 R_B 被删，当前 fd 还能继续读，但任何 seek 或重新打开都会 FileNotFound，进入恢复流程。缓存键是 md5(args)，同一对重新提交会复用同一个文件，Kotlin 按 renderId 删除时可能删掉另一个提交还在引用的文件。另外，“落后 2 首以上”的清理如果只换回 R_B、不恢复 A 的终点，REPEAT_MODE_ALL 循环回来时 A 会在 E 硬切
  - 处理：render v2 写到 Kotlin 传入的独立目录（例如 files/splice/），Rust 不对这个目录做 prune。Kotlin 用租约（当前、下一首、上一首的引用计数）作为唯一的删除者。清理时同一对的两半一起撤销。clearAudioCache 先撤销所有未播放的提交，跳过正在租用的文件。进程启动时清扫未租用的残留。设置页的占用统计把这个目录算进去

- **[major]** §3.5 通知/锁屏进度从 0 开始，时长取 R_B 文件长度；VM 新增 currentSourcePositionMs
  - 问题：(a) App 显示源时间（例如 B 0:45/3:30），锁屏、蓝牙 AVRCP、车机、手表显示条目时间（0:00/2:45），同一首歌有两套时间。(b) 提交那一刻，A 的时长在通知、锁屏和 App 里从全长跳成 E，最多短 75s；提交越早，用户越容易看到这个跳变。(c) 写入路径没有覆盖：歌词点句跳转 seekToMs 和进度条 seekTo(fraction) 都用 player.duration 夹取，再直接按条目坐标 seek，在 R_B 里会跳到错误位置。头部去静音的条目现在就已经有 clipStart 偏差
  - 处理：条目和源坐标的换算只放在一处：RecoveringNotificationPlayer 覆写 getCurrentPosition/getContentPosition/getBufferedPosition/getDuration/seekTo。渲染条目按 timeMap 换算，普通条目加 clipStart；A 已提交时仍报告原始时长，到 E 直接切下一首，不在曲中改时长。这样通知、锁屏、蓝牙和 App 的 MediaController 拿到的是同一套源时间，VM 不用再单独换算。所有 seek 写入路径都按源坐标交给 committer：目标 <D 换回原始 B，≥D 在文件内 seek，A 内 ≥E−3s 先撤销提交

- **[major]** §3.5 统计以 pivot 为准
  - 问题：现有的统计不是按 pivot 归属，而是按 onMediaItemTransition 加 listened/duration≥0.8 判定。(a) A 的会话时长在开始时取 player.duration（提交前的全长），之后不再更新；A 只听到 E，而 E 最早可以在结尾前 75s。比如 4 分钟的歌 E 在 3:00，比值 0.75 <0.8，自动接歌的 A 不会记 Completed。(b) 重叠段 [0,pivot) 里 A 还是主声音，收听时长却记给了 B。(c) committer 换回原始 B（在 R_B 里回拖到 <D、开单曲循环、出错恢复）会触发同 mediaId 的 onMediaItemTransition(PLAYLIST_CHANGED)：VM 多记一条 PlayStarted；tracker 关掉旧会话，新会话从 0 计时，B 播完也达不到 Completed；服务端同时取消预热、重设增益，SmartAutoMixer 按 manual-transition 取消。这些都会污染首页推荐和 ValueAwareCacheEvictor 的输入
  - 处理：提交时把 A 会话的有效时长改成 E，或者在 AUTO 进入 R_B 时直接把 A 记为 Completed。进入 R_B 后 [0,pivot) 的收听时长记给 A。committer 的同曲替换沿用 urlRefreshReplacement 那样的标记：VM 和服务看到这个标记时不记 PlayStarted、保留会话、不取消预热、不重置看门狗

- **[major]** §4 下一首变了，E−1.5s 之后：接受变化，A 在 E 结束，新的下一首从头播放
  - 问题：E 最早在 A 结尾前 75s。Agent insert_next、AI 电台插歌、用户在曲尾编辑队列都很常见。这一条等于把 A 的尾声砍掉最多 75s 再硬切新歌，比现在的行为更差。另外，截止时间只考虑了 A 正在播的情况：如果用户已经离开 A（insertNext 带 jumpToInserted、点队列里的别的歌）而没有立即撤销，以后回到 A 时仍会在 E 截断，下一首也不再是 R_B
  - 处理：截止时间之后发生变化，也恢复 A 的原终点。延长 clip end 是放宽限制：读取期还没越过 E 时没有风险；即使已越过，代价也只是对本地缓存的一次重读，远小于丢掉 75s 的内容。确实来不及时退一步，把新插入的歌放到 R_B 之后，而不是砍 A。A 不是当前曲时，邻接关系一变就立即撤销两半

- **[major]** §3.1 渲染前提是 A、B 都已整曲缓存；§4 渲染迟到或失败就不提交，走普通 gapless
  - 问题：现在的实时路径不要求整曲缓存；新方案要求 A、B 全量落盘后再全量解码。播放档位首选 lossless（单曲 20–40MB）。计费网络下，当前曲要播满 20s 才开始整曲缓存；下一首预热有 60s 超时。弱网下很多歌对达不到前提，会静默退化成硬切，用户感受是“智能切歌时有时无”。第 6 步删掉旧链路后，就没有任何过渡兜底了
  - 处理：第 5 步标定时，按网络类型统计 st_commit_skipped(not_cached) 的比例，和旧链路的过渡成功率对比，达标前不做第 6 步。对达不到前提的歌对，提供单播放器内就能做的轻量兜底：用 LoudnessGainProcessor 的增益包络在 A 最后几秒淡出，再 gapless 接 B 去掉静音的开头，不需要第二个播放器

- **[major]** §3.2 B 余段从映射位置起“按原样”写到结尾；§3.4 渲染条目的增益烘焙在文件内，tag 增益为 1.0
  - 问题：这两句互相矛盾。如果余段按原样写入、tag 增益又是 1.0，B 剩下的约 3 分钟会以未归一化的响度播放；如果重叠段里的 B 已经乘了归一化增益，在 E+D 处就会出现最多 12dB 的音量跳变。级联时 R_B 会作为下一次的 A 输入，把这个错误继续带进下一段。另外，现有的 applyForRms 按 mediaId 查 rms，R_B 的 mediaId=B.id，会再命中 B 的 rms 衰减一次
  - 处理：明确规定：重叠段和余段里的 B 都乘同一个 incoming gain，A 部分乘 A 的 gain，整个文件就是归一化之后的结果，tag 增益为 1.0。实际使用的增益写进渲染 meta，之后以它为准，不再查 AudioFeaturesStore。接缝采集时加一项检查：E+D 前后各 1s 的 RMS 差小于 1dB

- **[minor]** §3.1 A 成为 current 时立即规划，渲染完成立即提交
  - 问题：一次渲染要全量解码 B、写约 40MB 的 WAV；MediaCacheAudioFiles 还会把 A、B 整曲各复制一份到临时目录。在 A 刚开始时就做，A 一旦被跳过就全部白做，而 AI 电台跳歌率高。按每天听 100 首估算，闪存写入在 GB 级，还有不必要的 CPU 唤醒。提交越早，前面几个问题（非自动进入 R_B、A 被替换、截断 A）的暴露窗口也越长
  - 处理：规划可以早做，渲染等到 E−45s 左右再开始（仍满足 ≥20s 余量），提交放在 E−10s 左右。A 被跳过时取消渲染并删除产物。Rust 尽量直接读 Media3 缓存分片或复用已有临时文件，避免每次整曲复制

- **[minor]** §4 在 R_B 上开启单曲循环时立即换回原始 B；seekTo(0) 按 timeMap 换算后的源位置播放
  - 问题：单曲循环是播放中途改一个设置，用户不期待声音有任何变化。立即替换当前条目，就是一次 replace 加 seek，在小米上意味着 300ms 以上的停顿，正是这次要消除的问题；Agent 的“循环这首”也会走到这里。另外，seekTo(0) 和重播当前曲的意图是 B 从头开始，而 timeMap(0)=b0（最深 45s），按换算会从 b0 播
  - 处理：R_B 上开单曲循环时不立即换：把原始 B 插到 R_B 后面，内部 repeat 暂时保持 OFF，会话层对外照常报告 ONE。等 R_B 播完、gapless 进入原始 B 后，再打开真正的 REPEAT_MODE_ONE，并移除多余条目。重播或 seekTo(0) 换回原始 B 时定位到 clipStart，而不是 timeMap(0)

- **[minor]** §4 杀进程后恢复：lastPlayback 保存原始条目和源时间位置；第 4 步只列了 trackForMediaItem
  - 问题：实际有三个保存点：VM refreshPosition 节流保存 state.queue 加 positionMs（条目坐标），VM :2861，以及服务 onEvents（BackgroundAgentContinuation 活跃时）用 trackForMediaItem(R_B) 保存，此时 streamUrl 是 file://，位置是条目坐标。恢复路径 resolvePlayableQueue 只重新解析空 URL，会把 file:// 条目原样恢复：要么开头带着 A 的尾声，要么文件已被删；位置还会把条目坐标直接套到原始 B 上，偏差为 b0 和 clipStart
  - 处理：在 LastPlaybackStore 的唯一写入口做映射：渲染条目一律写原始 track，位置写“源位置 − 原始 clipStart”。VM 的 trackFromMediaItem（:3766）和服务的 trackForMediaItem 都读 ORIGINAL_URI/ORIGINAL_CACHE_KEY。恢复时遇到 file:// 一律丢弃，重新解析 URL

- **[minor]** §3.5 标题和封面可以选择在 pivot 才切换；统计以 pivot 为准
  - 问题：VM 以 player.currentMediaItem.mediaId 为权威，歌词、点赞、Agent 的 likeCurrent、行为追踪都按它走。如果 pivot 前标题仍显示 A，点赞、“收藏这首”、分享却作用在 B 上：用户点的是看到的 A，收藏的是 B。歌词在 E 就切到 B，和标题对不上。而且只有 B 的 timeMap，没有 A 尾部的映射，pivot 前没法继续显示 A 的歌词进度
  - 处理：第一版不做 pivot 切换 UI，所有界面统一在 E 切换，和系统会话保持一致。以后要做时，先引入单一的 audibleTrack(position) 解析：[0,pivot) 返回 A 和 A 尾部的 timeMap。标题、歌词、点赞、Agent 上下文、统计全部走这一个解析

- **[minor]** §3.1 为 (A, nextMediaItemIndex 对应的那首) 做规划；第 1 节门禁：B 必须紧跟在 A 之后
  - 问题：服务默认 REPEAT_MODE_ALL。A 是队尾时，nextMediaItemIndex 会回绕到 0，SmartAutoMixer.nextIndex 不排除这种回绕。AI 电台续杯一般追加到队尾，失败时有退避重试；追加完成后 A 的下一首就变了，导致撤销或截断 A。此外，提交还会把一个已经播过的条目 0 替换成 R_0
  - 处理：门禁加两条：nextIndex <= currentIndex（回绕）时不提交；AI 电台模式下，续杯任务没完成，或剩余条目已低于续杯阈值时，也不提交

- **[minor]** §5 第 1 步“行为基本不变”，第 3 步才加开关，第 6 步删除旧链路；§3.3 可过渡条目的 encoderPadding 一律置 0
  - 问题：第 1 步一次性把所有播放的 MediaSourceFactory、改写的 Clipping 实现和 AudioSink 都换掉，没有开关，出问题无法回退。encoderPadding 置 0 只有在 A 被截到 E 时才需要；对所有可过渡条目一律置 0，会让没提交过渡的普通 gapless 边界多播 25–45ms 的编码器填充。第 6 步删掉旧链路后，如果覆盖率不足就没有退路
  - 处理：第 1 步的新 factory 和新 sink 也放在开关后面（关闭时完全走 DefaultMediaSourceFactory）。encoderPadding 只在 setEnd 生效时由 DynamicClippingMediaPeriod 置 0，撤销提交时恢复。第 6 步至少等一个版本周期的诊断数据确认覆盖率达标、没有回归后再做

- **[minor]** §4 R_B 播放出错时本地恢复：换回原始 B 并跳到换算后的位置，不走换签 URL
  - 问题：原始 B 能不能播，取决于 Media3 缓存里还有没有整曲。R_B 提交后播放不再读 B 的缓存，ValueAwareCacheEvictor 可以把它淘汰掉。B 的签名 URL 也可能已过期：PlaybackCacheKeys.forMediaId 恒返回 null，很多条目直接用签名 URL 当缓存键。这种情况下“不走换签”的本地恢复会失败，然后落到通用恢复流程，而通用流程按 player.currentPosition（R_B 坐标）恢复位置
  - 处理：提交期间给 B 的缓存键加淘汰保护，和渲染文件的租约同生命周期。换回原始 B 失败时允许走换签，但位置一律用 committer 给出的源位置换算，不用 player.currentPosition



## 附录 A：Apple 播放引擎拆解

Apple Music 的 AutoMix 结尾处不存在"同一段内容在两个播放器之间交接"。B 在哪个内部 deck 上开始播放，就在那个 deck 上一直播到自己结束，不会再迁移到另一个播放器。

结构是这样的：对外只有一个 `AVQueuePlayer`，下面是一个 `FigPlayerOverlap`，它内部有两个交替使用的 sub-player（相当于两台 deck）：
- B 事先加载在当前空闲的 deck 上，并定位到入点。
- 到了重叠开始时刻，B 按一个"主机时钟锚点"准时起播，同时 active 序号翻转。播放器的 current item 在这一刻就切换成 B。
- A 从对外队列里移除，降级为隐藏的 outro，在另一个 deck 上播完重叠段后被移除。
- 下一次过渡时角色互换：B 成为 outro，C 加载到空出来的 deck 上。

以下证据来自 dyld cache 里的符号、字符串和反汇编，没有做运行时跟踪。标注【事实】的是直接观察到的，【推断】是据此推出的结论。

## 1. macOS 27 上的调用链【事实】
- **Music.app 两条路径：**
  - 主路径是 `ITMPCPlaybackEngine` / `ITMPCHandler` → MediaPlaybackCore（MPC）的 `MPCPlaybackEngine`。
  - 旧路径是 `ITAVCFPlayer` + `CMCrossfadeHandler`。它用到 `AVCFPlayerItemSetAdvanceTimeForOverlappedPlayback`、`AVCFAudioMixInputParametersCreateMutableForCrossFadeWithTrack`、`AVCFPlayerCanOverlapPlaybackBetweenPlayerItems`，以及 `kPropertyName_ItemOverlappedPlaybackWillBegin/DidComplete`。两条路径底层是同一套 Fig 重叠播放机制。
- **MPC 中负责过渡的类：** `TransitionController`（字段 `smartTransitionOutroItemReference`、`currentTransitionTask`）、`SmartPlayerItemTransition`（`outgoingParameters`、`incomingParameters`、`hasReachedPivotPoint`、`appliedAdjustabilityMargin`）、`CrossFadePlayerItemTransition`，以及状态类 `OverlappedTransitionState`（`pivoted`、`outgoingItemRestored`、`deferredPlayerEvents`）和 `SkippingTransitionState`（`deferredUserEvent`）。
- **持有播放器的对象：** `UnifiedPlayer.current : AVQueuePlayer`。
- **提交过渡：** 日志为 `Committing smart transition plan for outgoing: %s, incoming: %s`，最终调用 `-[AVQueuePlayer commitTransitionPlan:outgoingItem:incomingItem:error:]`。
  - 相关报错：`commitTransitionPlan: requires AVQueuePlayer`、`AVErrorTransitionPlanItemsNotInExpectedQueueOrder`（B 必须紧跟在 A 后面）、`advanceTimeForOverlappedPlayback must be <= overlappedPlaybackEndTime`、`AVPlayerTransitionPlanCommitErrorPartialApplication/RequiresCleanup`。
- **没有找到的东西：** 过渡链路上没有 AVAudioEngine、`AVAudioPlayerNode`、`scheduleSegment`、`scheduleBuffer`、`MTAudioProcessingTap` 混音的证据。
  - 已核查：Music.app 的导入表里没有 AVAudioEngine 或 AVAudioPlayerNode。SonicKit 只链接 Foundation 和 SonicFoundation。
  - 未逐项核查：MPC 链接了 AVFAudio，但我没有逐个查它的导入。

## 2. 过渡计划的内容：全部是参数，实时执行【事实】
- **`AVPlayerTransitionPlanOutgoingItemParameters`：** `advanceTimeForOverlappedPlayback`（重叠起点）、`overlappedPlaybackEndTime`（A 的结束时间）、`forwardPlaybackEndTime`、`speedRamp`、`audioMix`。
- **`AVPlayerTransitionPlanIncomingItemParameters`：** `seekTime`（B 的入点）、`speedRamp`、`audioMix`。
- **对应的 MPC 日志：** `Setting seekTime to %f on incoming item parameters`、`Setting advanceTimeForOverlappedPlayback…`、`Setting overlappedPlaybackEndTime…`、`Setting speedRamp … with %ld time mappings`。
- **`speedRamp` 的格式：** 一个 `NSArray<CMTimeMapping>`，表示分段线性的"源时间 → 目标时间"映射。约束字符串为：`First time mapping must have zero source start time`、`Each time mapping's source start time must match the previous mapping's source end time`。
- **AVPlayerItem 上的相关属性：** `speedRampAdjustabilityMargin`、`transitionPlaybackEndStateSourceTime/TargetTime`。MPC 中对应 `previousTransitionOffsetData` / `currentTransitionResultingOffsetData`。
- **`AVAudioMix` 支持的效果：**
  - 音量斜坡 `setVolumeRampFromStartVolume:toEndVolume:timeRange:rampMode:`
  - `AVAudioMixSweepFilterEffectParameters`
  - `AVAudioMixProcessingEffect`（`DSPGraphText`、`properties`、`parameterSchedule`）
  - `AVAudioMixProcessingEffectScheduledParameterEvent`（`parameters` 为 fourcc/value 对，加一个 CMTime `time`）
- **每首歌各自一条效果链：** 资源文件 `/System/Library/PrivateFrameworks/_SonicKit_MusicKit.framework/Versions/A/Resources/DSPGraph.dspg`，图名 `SmartTransitions`，1 入 1 出，结构为：
  `Input → Gain1 → AURemixFX(aufx remx appl) → AUFilter → HP1 → LP1 →（Gain3 干声 | Gain2 → AUDelay → AUReverb → HP2 → LP2 → Gain4）→ Mixer → Output`
  - AURemixFX 位于 SonicAudioUnits 的 `CLiveRemixer`，包含随 BPM 同步的滤波、Repeater、混响、延迟、Gater、Flanger、Phaser、Tape Stop。
  - 【推断】这个图只处理单首歌，两首歌并不在这个图里混合。
- **分析数据和规划：**
  - 每首歌的分析数据来自服务端：Media API 的 `extend[audio-analysis]`、`flexml-analysis`，缓存在 sqlite 表 `mapi_transition_info`。
  - 规划在本机完成：`TransitionPlanner`、`smartTransitionRenderer`、`TransitionStyles.json`。
  - 相关字符串：`Too many playback rate ramps`、`Automation ramps not in chronological order`。
  - 【推断】renderer 产出的是速率斜坡和自动化参数，没有离线渲染音频。我没有找到任何渲染桥接文件的迹象。

## 3. Fig 层的执行过程（MediaToolbox `FigPlayerOverlap`）
**结构【事实】**
- 对象描述字符串：`<FigPlayerOverlap %p %s sub-players: [%p, %p] active index: %d, current item…, next item…, outro item…>`。
- 其他相关字符串：` -> overlap subplayer 1/2`、`item <%p> added in %s(active/inactive) sub-player`。
- 函数名：`playeroverlap_swapActiveSubPlayer`、`playeroverlap_enterOutroForItem`、`playeroverlap_exitOutroForItem`、`playeroverlap_removeOutroItemFromInactivePlayerQueue`。

**提前预备 B【事实】**
- `FigFilePlayer: configured for overlapped playback so skipping prepare of next item`
- `calling BossSetRateAndAnchorTime(rate, itemTime, hostTime <= current + transition) for next item early for transition`
- `FigPlayerOverlap: success, advance time %1.3f set as anchor time %1.3f (now + …) (source clock …) on sub-player %p`
- 底层渲染管线 FAQRP 的日志：`mediaTime anchored in AQ at hostTime`。也就是说，AudioQueue 是按指定的主机时间戳启动的。

**到达重叠起点时，按反汇编还原的流程**
函数 `playeroverlap_advanceTimeReached`，cache 地址约 0x194C26D24：
1. 依次检查：`already playing outro`、`does not have advance time`、`does not have next item`、`ActionAtEnd is not Advance`。【事实】
2. 依次发出通知：【事实】
   - `kFigPlaybackItemNotification_OverlappedPlaybackWillBegin`
   - `ItemStoppedBeingCurrent`
   - `ItemWasRemovedFromPlayQueue`
   - `kFigPlayerNotification_CurrentItemDidChange`，原因是 `kFigPlayerCurrentItemDidChangeReason_AdvanceForOverlappedPlayback`
3. 调用 `enterOutroForItem`，日志为 `beginning outro of <A> current time … overlapping with <B> … at host time …`，并在 A 自己的 timebase 上安排结束计时器（`itemoverlap_getEffectiveEndTime`）。【事实】
4. 【推断】`swapActiveSubPlayer`（会记录 next item 并在两个 deck 间同步 rate）是在"从内部队列移除"这条路径上被调用的。函数边界是按 function-starts 近似切分的，所以这一条不能完全确认。

**重叠结束【事实】**
- 调用链：`overlappedPlaybackEndTimeReached` → `exitOutroForItem`（日志 `ending outro of <A>, remove from sub-player flag`）。
- 发出通知 `OverlappedPlaybackDidComplete`，原因为 `PlayedThrough` 或 `Canceled`，参数带 `TimeReachedDuringOverlappedPlayback`。
- 随后调用 `removeOutroItemFromInactivePlayerQueue`。
- 非 active deck 发出的通知会被丢弃：`arrived from non-active sub-player %p and will be dropped`。
- 【推断】B 在整个过程中没有被重新 seek，也没有被迁移到另一个 deck。

**混音发生在哪里【推断】**
两个 sub-player 各有自己的渲染管线和 AudioQueue，由系统输出端求和。两者共用同一个主机/音频时钟，B 的起播按主机时间锚定。

## 4. "正在播放"由谁持有，何时切换
- **AV 层【事实】：** 在重叠开始时，current item 就已经变成 B。
- **MPC 层【事实】：**
  - 相关日志：`PlaybackStackController - overlappedPlaybackWillBegin with outgoingItem` 和 `PSYNC … updating target [expected natural transition]`。
  - A 的引用由 `setSmartTransitionOutroItemReference` 保留。
  - pivot 由边界时间观察器触发：`Observe transition pivot point` → `overlappingTransitionDidReachPivotPoint`。
  - 写入内容项的字段包括 `safeStartDownbeat`、`startTime`、`pivotTime`、`endTime`、`overlapBegin`、`duration`、`style`。
  - PlayActivity 按 outgoing/incoming 各自的 pivot 计算时长。
- **【推断】** 界面上的"正在播放"、统计和"哪首占主导"以 pivot 为准；队列层面早在重叠开始时就前进了。

## 5. 过渡中的 seek、跳曲和重新评估【事实】
- **取消条件：**
  - `Jump during an ongoing transition, cancelling transition`
  - `Jump in the new item, cancelling`
  - `Jump with a previousTransitionOffsetData, cancelling`
  - `overlapped transitions do not support FF` / `…RW`
- **pivot 之前取消：**
  - `Attempting to seek to 0.0 on incomingItem due to cancellation prior to pivot point`
  - `Resetting speedRamps to nil on incoming/outgoingItem`
  - `overlappedPlaybackEndTime … resetting to .invalid`
  - `Tearing down audio mixes`
- **跳曲：** 由 `SkippingTransitionState.deferredUserEvent` 先暂存，等过渡状态处理完再执行。
- **回到 A：** 日志 `Restoring overlapped outgoing item - time: %f`，对应的重置原因是 `restoreOverlappedOutgoingItem`。这是整个播放栈重建，不是无缝切换。
- **不再建立过渡的情况：**
  - `too late in outgoing song… currentTime, adjustabilityMargin`
  - `Effective start within cold-start margin of overlap start, cancelling`
- **重新评估：** `Backward seek detected … Re-evaluating transition`。
- **Fig 层的限制：**
  - `cannot change advanceTimeForOverlappedPlayback during overlapped playback`
  - `Setting SpeedRampData when anchor time is %f sec in future => will disturb playback`

## 6. 采样率怎么处理
- **【事实】** `canOverlapPlaybackFromPlayerItem:toPlayerItem:` 的拒绝条件只有以下几类，**没有采样率条件**：
  - ActionAtEnd 不是 Advance
  - 队列里剩余条目不足
  - 某个条目处于失败状态
  - 文件型条目不是恰好 1 条音轨
  - 立体声与多声道不同族
  - HLS 但未开启 advance time
  - 独占直通（exclusive passthrough）
  - Buffered AirPlay 且没有开启 SenderSideMixing
- **【事实】** 本地化文案：`To use song transitions, change audio quality from Hi-Res Lossless`，也就是开启 Hi-Res 时不提供过渡。
- **【事实】** DSPGraph 的格式写作 `format audioFormat ([sampleRate] [numIns])`，按每个实例参数化。
- **【事实】** MPC 会把 `audioFormatChange` 当作重置播放栈的原因，并且会"有意修改采样率后重启播放"。
- **【推断】** 每个 deck 的管线在自己的采样率下运行，转换到输出采样率由 AudioQueue/系统完成；44.1k 和 48k 可以直接重叠，高于 48k 则不提供过渡。

## 7. 对我们 Android 架构的含义【推断】
1. **去掉"主播放器 seek 进 B → 等真实出声 → 变速对齐 → 180ms 交接"这整段。** Apple 从不把 B 搬回主播放器。
   - 做法：做一个两台 ExoPlayer 交替使用的门面，MediaSession 绑在门面上（可以用 Media3 的 ForwardingPlayer 或 SimpleBasePlayer）。门面自己维护播放列表和 active 序号。
   - 在重叠开始时切换 active，必要时在 pivot 切换界面元数据。outgoing 那台播完 outro 后，用来加载 C。
2. **提前预备 B，并精确起播。** 提前 prepare，seek 到 seekTime，缓冲好后暂停待命。
   - ExoPlayer 没有按主机时间锚定起播的接口。要做到 Apple 那样的精度，最可靠的办法是两台 deck 的 PCM 进入同一个自定义 AudioSink/混音器，再输出到一个 AudioTrack，用样本位置控制起播点。
3. **用整曲时间映射代替运行时速度微调。** 为 A 的尾段和 B 的头段各预先算好分段速率映射，从一开始就应用。
   - 过渡结束后 B 的媒体时间和时间轴之间会有偏移，学 Apple 把偏移记下来（歌词和进度条用），不要再 seek 去校正。
4. **效果链保持每个 deck 各一条**（`TransitionFxProcessor` 现在就是这样），参数自动化按各自 deck 的媒体时间调度。
5. **渲染桥接文件 T 可以不要。** Apple 不离线渲染音频；去掉它也就避开了 44.1k/48k 配对被拒的问题，重采样由各 deck 或混音器自己做。高于 48k 时禁用过渡。
6. **补齐门禁规则：**
   - B 必须紧跟在 A 之后。
   - 太晚、处于 cold-start margin 内时不建立过渡。
   - 过渡中 seek 一律取消：pivot 前把 B 复位，pivot 后丢弃 A。
   - 回退到 A 时直接重建播放栈。
   - 向后 seek 时重新评估。

## 局限
- 二进制位于 dyld shared cache，局部函数符号已被剥离。函数地址是靠 `__func__` 和日志字符串的引用反推的，函数边界只是近似，所以第 3 节里调用关系的细节有一定误差。
- 没有运行 Music.app，也没有抓 `log stream` 或做 frida 跟踪。

证据文件都在 `/private/tmp/claude-501/-Volumes-soft-Claudio/9830b88a-889d-4902-9a0d-c0b2d0762b60/scratchpad/sonic/`：
- `avfcore_objc.txt`、`mpc_objc.txt`（ObjC 运行时导出）
- `MPC.oslog.txt`、`MPC.refl.s`、`MT.cstring.txt`、`MT.oslog.txt`、`overlap_funcmap.txt`
- `_SonicKit_MusicKit.*`、`SonicAudioUnits.cstring.txt`、`Music.strings.txt`、`Music.imports.txt`

分析脚本在同级的 `tools/` 目录。约 122MB 的反汇编临时文件已经删除。项目文件未修改，也没有构建。


## 附录 B：Media3 1.5.1 可选方案（源码依据）

**结论**：在 Media3 1.5.1 上，最接近 Apple/Spotify 那种单引擎、不交接的做法是 **S：只用一个 ExoPlayer 做无缝拼接**。现在不稳定的几个现象都出在两条 AudioTrack 之间的交接上：seek 后出声滞后、起播时位置冻结、辅播放器在交接中卡住、对齐变速。S 直接去掉了交接这一步。

S 有 4 个必须处理的工程点，否则会换成 20–90ms 级的新瑕疵：
- A 的结束点只能在建条目时给定。
- T→B 接缝是按压缩帧切的，B 从中段开始解码时第一帧解不全（冷启动）。
- 采样率或声道不一致会重建 AudioTrack，形成硬缝。
- 第 3 节第 1 点的提交截止时间：规划必须在 A 结束前约 3s 定下，过了就放弃本次过渡，绝不 seek。

D 做不到样本级对齐，门面工作量大。M 能做到样本级，但要自己写混音和时间戳旁路。长期最稳的是 S 的终态 S2：B 的剩余部分（乃至全部曲目）由 Rust 解码成 PCM，经自定义 MediaSource 交给 ExoPlayer。

**依据**：结论来自对 Gradle 缓存里 media3-exoplayer/common/session/extractor-1.5.1-runtime.jar 的反编译（用 Android Studio 自带的反编译器），行号取自 class 文件的行号表，等于 1.5.1 源码行号。全程只读，没有构建，也没上设备；文中凡是"设备上会怎样"的说法都是推断。

## 1. Media3 1.5.1 源码事实

### 裁剪（Clipping）
- **播放中的条目不能改裁剪。** `ClippingMediaSource.canUpdateMediaItem`（ClippingMediaSource.java:206）只有在 clippingConfiguration 完全相同时才返回 true，而 startUs/endUs 是 final。所以对当前条目调 `ExoPlayer.replaceMediaItems`（ExoPlayerImpl.java:755，`canUpdateMediaSourcesWithMediaItems`:2925）会走"先加后删"，当前 period 被替换并重新 prepare，可闻断档。`allowDynamicClippingUpdates` 只在子 timeline 刷新（直播）时生效，App 改不了。
- **可以自己实现"播放中再定结束点"。**
  - `ClippingMediaPeriod` 类、构造器和 `updateClipping(startUs,endUs)`（ClippingMediaPeriod.java:84）都是 public。
  - `ClippingSampleStream.readData`（:331-365）每次读取都实时读 endUs，`timeUs >= endUs` 就发 EOS（:353-361）。
  - 因此自写的 WrappingMediaSource 可以在播放线程上调 `updateClipping` 再 `refreshSourceInfo`。
- **结尾是帧粒度。** 保留所有 timeUs < E 的帧，最后一帧整帧输出，所以 A 实际结束在 E 之后的第一个帧边界。帧长：MP3 1152、AAC 1024、FLAC 常见 4096 样本，约 26/23/93ms。
- **起点也是帧粒度，并且 B 是冷启动。**
  - readData 读到格式信息时：startUs≠0 就把 encoderDelay 置 0，设了 endUs 就把 encoderPadding 置 0（:349-350）。
  - ProgressiveMediaPeriod 起播时调 `SampleQueue.setStartTimeUs`（:238），对音频这类全同步帧直接丢弃 timeUs < start 的整帧（SampleQueue.java:632）。
  - `MediaCodecRenderer` 另外丢弃 presentationTimeUs < lastResetPositionUs 的输出（MediaCodecRenderer.java:2034）。
  - 结果：B 从中段的第一帧开始冷解码。MP3 这一帧引用的比特池数据在被丢掉的前一帧里，约 26ms 解不出或是杂音；AAC 第一帧与零重叠相加，约 23ms 残缺。
- **WAV 每个 sample 是 100ms。** WavExtractor 的 `TARGET_SAMPLES_PER_SECOND=10`，所以 T 不要再裁剪，整段播放。
- **MP3 的 seek 精度取决于头部类型**（`Mp3Extractor.computeSeeker`:471）：
  - Info 头（CBR）用 ConstantBitrateSeeker。
  - Xing 头（VBR）用 100 点目录插值，误差可达数百 ms。
  - `FLAG_ENABLE_INDEX_SEEKING`（=4）精确，但需要顺序扫描，可用 `DefaultExtractorsFactory.setMp3ExtractorFlags` 打开。
  - MP4 和 FLAC 是精确的。

### ConcatenatingMediaSource2
- `canUpdateMediaItem` 恒为 true（:255），但 `updateMediaItem`（:260）只换元数据，子源不可变。要改 T 或 B 的裁剪只能整条替换。
- `Builder.add(MediaSource, initialPlaceholderDurationMs)`（:204）：ProgressiveMediaSource 子源必须给占位时长，否则抛异常；任一子源时长未知且没有占位时，整个 timeline 为 null（`maybeCreateConcatenatedTimeline`:405）。
- 整体是一个 window、多个 period。子 period 的时间偏移不能变，时长可以变。
- window 内的 period 切换只触发 `onPositionDiscontinuity(AUTO_TRANSITION)`，不触发 `onMediaItemTransition`（ExoPlayerImpl.java:2285 处的 `evaluateMediaItemTransitionReason`）。

### 队列推进与截止时间
- 下一个 period 只在当前 loading period 完全缓冲后才创建（`MediaPeriodQueue.shouldLoadNextMediaPeriod`:175）；`ExoPlayer.setPreloadConfiguration` 可以更早预加载。
- A 的所有 renderer 读到 EOS 后，读取期推进到下一个 period（`maybeUpdateReadingPeriod`:2243/2272/2284），再用 `BaseRenderer.replaceStream`（:168）无缝续读。这大约发生在 A 剩余可播时间 ≤ AudioTrack 缓冲 + 解码在途数据时；AudioTrack 缓冲由 `DefaultAudioTrackBufferSizeProvider` 决定，PCM 为 250–750ms。
- timeline 变化时由 `updateQueuedPeriods`（:497）处理：
  - 被替换的条目如果只是 loading period，静默重建，无影响。
  - 如果已经是 reading period，返回 false，进而 `seekToCurrentPosition`（ExoPlayerImplInternal.java:2071-2072）冲刷 AudioTrack，可闻卡顿。
  - 正在播放的 period 时长被缩短时，只要还没读过新终点就不会 seek。
- 插入或替换条目本身只要几毫秒到几十毫秒（应用线程立即生效，播放线程异步 prepare）。真正的约束是读取期截止时间。

### AudioSink
- **AudioTrack 复用条件很严。** `DefaultAudioSink.Configuration.canReuseAudioTrack`（DefaultAudioSink.java:2252）要求输出模式、编码、采样率、声道、帧大小等全部相同。不同时 `handleBuffer`（:899-902）会等旧数据全部播完，再 flush 并新建 AudioTrack，形成硬缝；新轨起播延迟就是小米+蓝牙上那 300ms 级的延迟。
- **每次切换流都会 flush 整条处理链。** 调用链：`onProcessedStreamChange`（MediaCodecAudioRenderer.java:773）→ `handleDiscontinuity`（DefaultAudioSink.java:888）→ 下一个 buffer 时 drain、重同步时间，再 `setupAudioProcessors()`（:1010-1020、:1683、:825）flush 全部 AudioProcessor。时间戳偏差超过 200ms 才算意外不连续（:1001），±1 帧会被吸收。
- **encoderDelay/encoderPadding 会传到 sink 并被裁掉。** `onOutputFormatChanged` 把两者传给 sink（MediaCodecAudioRenderer.java:610/646），`configure` 里调 `TrimmingAudioProcessor.setTrimFrameCount`（DefaultAudioSink.java:719）。新配置时去掉开头 delay，gapless 切换时丢掉末尾 padding（TrimmingAudioProcessor.java:169）。
- **处理链顺序：** ToInt16 → ChannelMapping → Trimming → 自定义 processor → SilenceSkipping → Sonic（`configure` 起于 :696）。如果打开 `setEnableFloatOutput(true)`，高精度 PCM 会跳过所有自定义 processor。
- **AudioProcessor 拿不到时间戳。** 1.5.1 的接口只有 configure/queueInput/queueEndOfStream/getOutput/flush/reset，没有时间戳也没有流信息。要拿只能包一层 `ForwardingAudioSink`：`handleBuffer`（:95）带 presentationTimeUs，`handleDiscontinuity`（:88）表示流边界，`flush` 表示 seek。
- **固定输出采样率：** `common.audio.SonicAudioProcessor.setOutputSampleRateHz`（:116）。
  - 只接受 16-bit，只在速度不为 1 或输入输出采样率不同时启用（:198）。
  - 重采样是线性插值（`Sonic.interpolate`:388），没有抗混叠，所以向上采到 48k 比向下采安全。
  - 接入方式：`DefaultAudioSink.Builder.setAudioProcessorChain(DefaultAudioProcessorChain(processors, SilenceSkippingAudioProcessor(), sonic))`（:349 / :173）。项目当前用的是 `setAudioProcessors`（PipoPlaybackService.kt:577、:919），要改成这个。
  - 单声道源需要加 `ChannelMixingAudioProcessor` 补成立体声。
  - `SilenceMediaSource` 固定为 44.1k。

### Session 与门面
- `ForwardingSimpleBasePlayer` 的底层 player 是 final（构造器 :76），不能换 deck。
- `SimpleBasePlayer` 可用的接口：`State.Builder.setPlaylist`(:563)、`setCurrentMediaItemIndex`(:623)、`setContentPositionMs(PositionSupplier)`(:685)、`setPositionDiscontinuity`(:789)、`invalidateState`(:3031)、`handleSeek`(:3473)、`handleReplaceMediaItems`(:3430)。
- `MediaSession.setPlayer`（:863）可以换 player，但要求同一个 looper，控制器会整体重新同步。
- 一个 ExoPlayer 里同时启用两个音频 renderer 会抛 "Multiple renderer media clocks enabled."（DefaultMediaClock.onRendererEnabled:95）。

## 2. 方案 S：单 ExoPlayer 无缝拼接（推荐）

**结构**
- A 条目：A 加尾部裁剪，结束点为 E。
- B 条目：`ConcatenatingMediaSource2.Builder().setMediaItem(B 的 MediaItem).add(T.wav, T 时长).add(B 裁剪[S, 末尾], 占位时长)`。用自定义 `MediaSource.Factory` 按 MediaItem 的 tag 组装，这样 `replaceMediaItems` 也能用。
- T 只包含"过渡 + B 尾段"，不再需要 A 导入段（导入段原本只为辅播放器校准用）。T 必须从 A 实际输出的最后一个样本之后开始。

**要求与做法**
1. **A 的结束点 E**
   - 如果 A 成为"下一首"时规划已经完成，建条目时直接写入裁剪。
   - 否则 A 条目统一用自写的 `DynamicEndClippingMediaSource`（继承 WrappingMediaSource，返回 ClippingMediaPeriod）。规划完成后 post 到 `getPlaybackLooper()`，调 `updateClipping(startUs,E)` 再 `refreshSourceInfo`。这只会丢弃并重建已预加载的 B 条目，不会 seek。
   - 截止时间：E 前约 3s 冻结，过期就放弃本次过渡，绝不 seek。EOS 发出后不能再延长。
   - 这个包装层必须把 encoderPadding 强制置 0（同 :349-350 的做法）。否则 gapless 切换时会丢掉末尾 padding，A 提前 25–45ms 结束。
2. **A 接缝对齐**
   - Rust 里 T 的 A 部分必须从 ExoPlayer 实际播出的最后一帧末尾开始，即原始解码样本 (k_last+1)·N。要用非 gapless 的原始包时间戳计算，或者明确换算 encoderDelay；现有"25–50ms 误差"就出在这里。
   - E 取帧中点（边界减 N/2），这样用户 seek 后 CBR 时间戳的亚帧误差不会改变被保留的帧。
   - A 是 Xing VBR MP3 且用户 seek 过时，要么对已整曲缓存的文件开 INDEX_SEEKING，要么这次不做 S 过渡。
3. **T→B 接缝（S 的主要风险）**，三选一：
   - **3a 预滚裁剪包装（推荐）**：B 的裁剪起点取 S0 = S 之前至少 2 帧的帧边界；在 ClippingMediaPeriod 外再包一层 MediaPeriod/SampleStream，读到格式时把 encoderDelay 设为 round((S−S0)·sr)。TrimmingAudioProcessor 会精确丢掉冷启动的帧，第一个可闻样本正好是 S，样本级。代价是 B 段 UI 位置与音频有约 50–80ms 的固定偏移，在歌词映射里补偿。约 150–250 行。
   - **3b 只对 FLAC 做**：FLAC 帧之间独立、没有冷启动，但粒度约 93ms，T 的尾部必须对齐到帧边界。
   - **3c 用 S2**（见本节末）。
   - T 是 WAV（不经解码器），切到 B 时要新建解码器。renderer 会提前读取，AudioTrack 里至少有 250ms 缓冲，正常不会出缝。
4. **固定输出格式**
   - Sonic 设为 48000，ChannelMixing 补成立体声，`enableFloatOutput` 保持 false。
   - Rust 端去掉"采样率不一致就拒绝渲染"，改为重采样；需要加重采样库，例如 rubato。
5. **Session 与 UI**
   - B 条目时长 = T + (B 总长 − S)；位置 0 = T 起点 = B 的入点 b0，歌曲时间 ≈ 位置 + b0。
   - 元数据在 T 起点切换；A 显示的时长 = E。
   - "切歌"逻辑只能挂在 `onMediaItemTransition` 上，不能挂在 AUTO_TRANSITION 上。
   - 在 B 条目里 seekTo(0)、上一首、单曲循环都会重放 T（含 A 尾）。用现有的 ForwardingPlayer（RecoveringNotificationPlayer）把这些映射到 B 本体；单曲循环时不要用组合条目。
6. **条目内 seek**：T 段 WAV seek 精确；B 段正常 seek，冷启动发生在 seek 点，听不出来。
7. **失败场景与处理**
   - 规划晚于截止时间：放弃过渡。
   - 渲染失败：退回普通 gapless，或在同一个播放器里用 processor 做短淡变。
   - B 没有整曲缓存：T 读完后立即需要 B，必须提前缓存好。
   - 采样率或声道没统一：硬缝。
   - VBR MP3 的 seek 偏差。
   - 旧代码把 AUTO_TRANSITION 当成切歌。
8. **精度**：只有一条 AudioTrack、一个时钟，没有相对漂移，起播延迟和蓝牙延迟都不再影响对齐。A 接缝在坐标一致的前提下是样本级；B 接缝做了 3a 或 3c 后是样本级，否则是帧级加冷启动瑕疵。
9. **工作量**：组合条目、Factory、截止守卫、Rust 对齐和重采样约 1–2 周；动态尾裁剪约 150 行；预滚裁剪约 200 行。可以删掉辅播放器、seek 滞后学习、追平变速和 180ms 交接，即 CrossfadeController.kt 的大部分代码。
10. **风格适配**：预渲染的风格完全适用。render.rs 已经离线做了低通/高通/回声/混响/增益/变速（`Param` :498-507，Reverb :818）以及 WSOLA。实时 processor 在每个流边界都会被 flush，回声尾巴跨不过接缝，所以风格应全部预渲染进 T。

**S2（S 的稳妥终态）**：自写一个 RustPcmMediaSource，以 `SilenceMediaSource`（自带 MediaPeriod/SampleStream、直接输出原始 PCM）为模板。
- Rust 按需输出 [T][B 从 S 开始] 的 48k/16bit/立体声 PCM，seek 用 symphonia 精确模式加 1s 预滚。
- 这样没有冷启动、没有 VBR 误差、没有 encoderDelay 坐标问题，也没有采样率切换。
- 如果 A 也用它播放，A 的结束点可以精确到任意样本，也可以任意晚才确定。
- 约 2–3 周。这就是"多解码源 → 单混音器按帧对齐"在 Media3 上的等价物。

## 3. 方案 D：双 deck 轮换 + SimpleBasePlayer 门面
- **做法**：自写 SimpleBasePlayer（不能用 ForwardingSimpleBasePlayer，原因见第 1 节）。播放列表由 App 自己维护，位置取活动 deck 的 PositionSupplier。重叠结束后不交接，B deck 直接成为主控，门面调 `invalidateState` 并带 `setPositionDiscontinuity(AUTO_TRANSITION)`。每次切换都调 `MediaSession.setPlayer` 不推荐，控制器会整体重同步。
- **精度**：两条 AudioTrack 没有共同时钟，相对偏移等于两者起播延迟之差（小米上 300ms 以上且波动）。只能"热启动"补救：B deck 提前 2–3s 播静音前置（SilenceMediaSource 是 44.1k，要配合固定输出采样率），等运行稳定后测偏差，在静音期内微调播放速度（听不出）。剩余误差仍有数 ms 到数十 ms。
- **收益**：没有"重叠后 seek 进 B + 180ms 交接"，消除了最大一类故障。重叠期间的卡顿和对齐误差仍然存在。
- **风险**：两个 player 抢音频焦点（deck 要用 `setAudioAttributes(attrs,false)`）、两个 audioSessionId、门面要完整实现 Player 语义、双解码器资源。把 T 放在 deck 上播，deck 之间仍然是跨轨拼接，不是样本级。
- **工作量**：高，1.5–3 周。
- **风格适配**：实时风格可以（每个 deck 有自己的 TransitionFxProcessor）；对拍、旋律接续这类精度要求不适合。

## 4. 方案 M：一个播放器内混入第二路流
- **M1（M 的推荐形态）**
  - 做法：A 条目在 E 处尾裁剪，B 条目从 b0 正常播放（B 起点处于淡入的静音端，冷启动听不出）。A 的尾段由 Rust 预热解码并完成变速和效果，通过 JNI 环形缓冲由一个混音 AudioProcessor 叠加上去。
  - 边界与时间戳：用 ForwardingAudioSink 获取，`handleDiscontinuity` 表示流边界，`flush` 表示 seek 并中止叠加。混音器放在 Trimming 之后、Sonic 之前。
  - 精度：A 接缝样本级（前提同第 2 节第 2 点），B 没有接缝。
  - 限制：B 必须保持 1.0 倍速，变速对拍只能拉伸 A 尾，需要改 render 的 rate_b。
  - 风险：叠加源欠载、seek/暂停/变速时帧计数失效、旁路状态机复杂、不能阻塞播放线程。
  - 工作量：1–2 周。
  - 风格适配：实时风格最好，B 侧可直接复用 TransitionFxProcessor。
- **M2**：MergingMediaSource 加第二个音频 renderer。会有两条 AudioTrack、时钟冲突，轨道之间无同步，不推荐。
- **M3**：完全自写 AudioSink。可行，但没有必要。

## 5. 对比
| 方案 | 接缝精度 | 交接 | 主要风险 | 工作量 |
|---|---|---|---|---|
| S + 3a | A 样本级；B 样本级（不做 3a 则为帧级 + 冷启动） | 无 | 截止时间、坐标约定、采样率统一 | 中 |
| S2 | 两侧都是样本级 | 无 | 自定义 MediaSource 工程量 | 中高 |
| D | 数 ms 到数百 ms | 角色互换 | 起播延迟、门面语义 | 高 |
| M1 | A 样本级，B 无接缝 | 无 | 旁路状态机 | 中高 |

"样本级"都以结束点按 ExoPlayer 帧边界和原始包时间戳计算为前提。

## 6. 落地顺序
1. **先做 S。**
   - B 条目 = ConcatenatingMediaSource2[T, B 裁剪 + 预滚裁剪包装]。
   - A 条目统一用 DynamicEndClipping（padding 置 0）。
   - 输出固定为 48k/立体声/16bit。
   - Rust 改为输出不含导入段的 T，并支持重采样。
   - E 前 3s 冻结，过期就放弃过渡。
   - 删除辅播放器的交接链。
2. **一次性校准。** 用 1.5.1 自带的 `TeeAudioProcessor` + `WavFileAudioBufferSink` 抓 ExoPlayer 实际输出的 PCM，与 Rust 渲染结果逐样本比对，确认 MP3（CBR/VBR）、AAC/M4A、FLAC 的偏移都为 0。这是诊断手段，不是新增自动化测试。
3. **如果真机上 MP3/AAC 接缝仍有瑕疵**，再升级到 S2。

## 文件
- 反编译源码和用于查行号的 class 文件都在 `/private/tmp/claude-501/-Volumes-soft-Claudio/9830b88a-889d-4902-9a0d-c0b2d0762b60/scratchpad/m3/`（`out/`、`out2/` 是源码，`cls*/` 是 class 文件），按行号查方法的脚本是同目录上一级的 `ln.sh`、`pin.py`。
- 清理：删掉了 `scratchpad/m3/androidx`，里面是一份可从 Gradle 缓存重新解出的重复 class 文件（含 datasource 缓存类，不是本次解出的）。
- 涉及的项目文件：
  - `/Volumes/soft/Claudio/android-native/app/src/main/java/app/pipo/nativeapp/playback/PipoPlaybackService.kt`（:569-583，处理链在这里配置）
  - `/Volumes/soft/Claudio/android-native/app/src/main/java/app/pipo/nativeapp/playback/CrossfadeController.kt`
  - `/Volumes/soft/Claudio/android-native/native-bridge/src/audio/render.rs`（:122-125 采样率不一致时拒绝；:292 起 `decode_segment` 的 gapless 坐标）


## 实施进度（MVP，2026-10-27）
MVP 取舍：开关 `SeamlessFeatureFlags.singlePlayerSpliceEnabled`（默认开）；只在拼接按时提交时取代旧链路，提交不了的歌对仍走实时双播放器过渡（不比现在差）。
- [x] Rust：`native-bridge/src/audio/splice.rs`（帧对齐切点：MP3/FLAC 按编码帧、拼接 WAV 按 ExoPlayer 0.1s 块；AAC/M4A 暂不拼接；B 流式解码 + Kaiser-sinc 重采样到 A 采样率；重叠 + 2s 尾段把效果链交回原声；余段流式写 WAV；timeMap）；命令 `audio_render_splice`（maxWork 90s）。
- [x] Kotlin 媒体层：`playback/splice/DynamicClippingMediaSource`（所有主播放器条目都包一层，可运行时缩短结束点；流格式 encoderPadding 置 0、拼接条目带 StreamTag）、`SpliceMediaSourceFactory`（拼接 WAV 直读文件不进缓存；重建源沿用已提交结束点）、`StreamTagAudioSink` + `PlaybackGain` 暂存/flush 生效（增益切在流边界）。
- [x] 协调器 `SpliceCoordinator`：E 前 60s～6s 内开始渲染（2026-10-28 前下限 12s）、≥4s 提交；实时过渡只要还没让 B 出声就让位（`onCommitting`），B 已出声才不提交；非自然进入 R_B / 单曲循环 / 拖回重叠段前 → 换回原始 B；离开 A / 队列变化（切点前≥1.5s）→ 撤销；文件按播放列表引用清理（最多 4 个）。
- [x] 会话映射：`RecoveringNotificationPlayer` 对 R_B 报告 B 源时间/时长、A 已提交时报告原时长；拖动按源时间换算。
- [x] 集成：SmartAutoMixer offerSplice/提交后不 arm、`sourceClipStartMs`（R_B 作为上一首时的坐标偏移）、CrossfadeController 偏移与替换保护、VM/Service 持久化读原始地址。
- [x] 音色保护（2026-10-29 用户裁决“旋律可变、音色不变”，详见 dj-engine-station-plan §16.3）：Rust 移调固定开共振峰补偿 + 8 kHz 调性上限、B 永远锁调；`SpliceArgs.outgoing_vocal_until_ms / incoming_vocal_from_ms`（Kotlin `TransitionPlanner.vocalGuard` 算出的人声可闻边界，仅 DJ 路径传）→ `render::apply_deck` 人声可闻时高通≤100 Hz、低通直通、回声/混响/EQ 回中性，250 ms 平滑。
- [x] 高解析度拼接（2026-11-02）：去掉“任一侧高于 48k 不拼接”，上限改为 AudioTrack 的 192k。R_B 始终是 A 的采样率、16-bit：A 是 88.2k 时低采样率的 B 升上去，A 是 44.1k 时高解析度的 B 降下来。项目没开浮点输出，A 的 AudioTrack 一定是 16-bit；Media3 1.11 复用条件是 `OutputConfig.equals`（编码/采样率/声道/bufferSize 等），PCM 的 bufferSize 只取决于采样率和帧大小，所以同采样率不重建音轨。R_B 作上一首时沿用它的采样率，整串都保持这个采样率，直到下一次非拼接换曲。按帧写死的时基（WSOLA 帧长/搜索、对拍起音块）按 `render::rate_scale` 放大；2 倍以上降采样时重采样抽头放大；接缝第一毫秒从干声交叉进效果链（只在高解析度，防 20kHz 低通冷启动瞬态）；伴奏轨固定 44.1k，轨道不是 44.1k 时先重采样。≤48k 的渲染路径除“上一首是重采样过的拼接条目 + 伴奏轨”（修错速）外不变。
- [ ] 已知未做：统计（A 完成率、重叠段收听归属）、LastPlayback 位置换算、B 缓存淘汰保护、按路由的增益/滞后、AAC/M4A 时间戳标定、非拼接 gapless 的 padding（统一置 0 会多播约 25ms 近静音）。
- [x] 对抗式审查三轮（Media3 机制 / Rust 精度 / 协调器集成）确认 25 条问题已全部修复，要点：
  - 时间线窗口保留原条目（含裁剪配置）；不再统一清 padding，改为 MP3 padding 下限 529（标记层在裁剪层外）+ 渲染按“切点 + 解码延迟 529 − padding”起接；A 非立体声/采样率不符不提交。
  - 拼接条目只在“正在播 / 已提交为下一首”时存在，离开即换回原条目、恢复上一首结束点（重播/上一首/回绕/点队列/单曲循环不再碰到残留条目）；切点存源坐标；seekToPrevious/seekBack/seekForward/seekToDefaultPosition 拦截；换签与手动恢复按原条目处理。
  - B 按原始坐标解码（与结构分析一致），入点随切点吸附同步平移；HE-AAC 速率不符拒绝；余段起点取尾段最后样本映射；余段 >15 分钟或剩余空间 <512MB 不渲染；取消后不留孤儿文件；VBR MP3 seek 过不提交；R_B 内 seek 落在 0.1s 网格，偏离网格不再作为上一首拼接。
- [ ] 5 真机标定（接缝偏移、underrun、AudioTrack 复用；平台 MP3 解码延迟 529 的假设需在设备上核对）
- [ ] 6 删除旧链路（至少一个版本周期后）
