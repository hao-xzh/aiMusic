# Android 智能切歌（Smart Transition）设计与执行依据

执行队列：`android-native/smart-transition-manifest.json`（唯一控制面）。本文件是需求、调研事实与架构决策的 owner；队列只引用本文件锚点。

## 1. 目标与授权（2026-10-26）

- 用户目标：切歌不是“无脑无缝接”，而是两首歌旋律接在一起、像同一首歌；参考 Apple Music AutoMix 与 Spotify Automix 并做得更智能。竞品只参考这两家（不看网易云/QQ）。
- 授权范围：阶段 0–3 全部实现（仅 `android-native/`，桌面/Tauri/Web 不改）。真机试听由用户完成；不新增自动化测试。
- 共享文件约束：`src-tauri/src/audio/analysis.rs` 被 native-bridge 以 `#[path]` 引入、桌面端同时使用——新分析放 native-bridge 自有模块，不改该文件行为。

## 2. 调研事实（证据来源见会话；结论级摘录）

### 2.1 Apple Music AutoMix（本机 macOS 27 系统框架，观察）
- 风格目录：`/System/Library/PrivateFrameworks/_SonicKit_MusicKit.framework/Versions/A/Resources/TransitionStyles.json`（24 种：Gapless、等功率交叉、BM 滤波扫频、No vocal clash、Hiphop/Pop Delay out、Dance Repeater/Any Key、Pop Reverb…）。每种 = 两轨各自效果链 + 按过渡进度(0–1)的参数自动化（gain/ts_rate/lp/hp/delay/reverb/remixfx），插值 linear/ease-in-x/ease-out-x。
- 每轨 DSP 图 `DSPGraph.dspg`：Gain→RemixFX→EQ(2.5k)→HP→LP→干声 / 发送(Delay→Reverb→HP→LP)→Mixer。
- 数据：服务端预计算 audioAnalysis（beats/bars/downbeats/segments/sections/phrases、key tonic+mode、loudnessCurve、vocalActivity(singing/rapping/speech+强度)、entryPoints/exitPoints、fades、energy/danceability）；客户端缓存 + backfill。
- 规划：regionPair（outgoing/incoming region，early→early / late→early）、tempoRatio(1:1/2:1/1:2)、调性兼容(identical/similar/compatible/incompatible)、maximumTransitionComplexity、genre allow/deny、候选 score + pseudoRandomSeed 选风格。
- 降级梯：beatMatched(HipHop/Dance/Pop) → smartCrossfade → deadAirRemoval → metadataMismatchCrossfade（分析与实际音频不符也退成普通交叉，不放弃）。
- 执行：单引擎重叠播放（advanceTimeForOverlappedPlayback / overlappedPlaybackEndTime），时间拉伸做速度 ramp（ts_rate 推断为“本曲速度↔对方速度”插值），安全余量、期望时长 vs 实际时长校验；AirPlay2/太短/下一首未就绪/设备不支持 → 不做。

### 2.2 Spotify（macOS 1.3.6 拆解，观察为主）
- 普通交叉门槛：两首都 ≥ 2×交叉时长即交叉；同专辑同碟连号走 gapless；设置 0–12s。
- Automix 过渡 = Overlap{start_a_ms,start_b_ms,duration_ms/duration_bars,speed_a/b,is_beatmatched,bpm_a/b} + Preset{FADE/CUT/BEATMATCHED_FADE/BEATMATCHED_CUT，音量/EQ/滤波/效果/循环曲线，点序列+Linear/Power 缓动}。
- 约束：≤16 小节、≤曲长 20%、上限约 35s；变速差 ≤10%，按约 0.5%/s 渐变；RubberBand R3。
- 无分析兜底：L = min(5s, 20%曲长, (曲长−30s)/2)，A 尾与 B 头重叠，速度 1.0。
- 执行：多解码源进单混音器按帧对齐；提前约 3s 挂上时间线；每曲先响度归一化→混→峰值限制。

### 2.3 公开资料（网络调研）
- Media3 无内置 crossfade（androidx/media#2 open）；开源 SimpMusic 用双实例 + 等功率 + 旧歌低通 20k→200Hz / 新歌高通 2k→20Hz。
- ISMIR 2020（~2 万次真实 DJ 过渡）：过渡长度峰值在 32 拍整数倍；86% 变速 < 5%。
- Mixxx：首声/末声按 −60 dBFS；Full Intro+Outro 取较短者为重叠。

## 3. 现状根因（代码证据）
1. 主路径 live-tail-cut = 淡出→seek→静音等 READY→淡入，无重叠（`SmartAutoMixer.updateActiveMix/jumpToNextForMix`）。
2. 真重叠几乎不可达：Soft 风格分数上限 0.76 < 门槛 0.80（`data/TransitionScore.fitScore`）；clashRisk/melodicTailRisk 一票否决；编排层 score<0.52 判 NoMix（`orchestrator/PlaybackOrchestration.buildTransitionPlans`）。
3. 尾部下沉门等不到 → 950ms 前 cancel 回默认硬切（`tailSignalAllowsMix`）。
4. 特征只分析网易曲（`PlayerViewModel.maybePrefetchAutoMixFeatures`、`TransitionPreparer`：`neteaseId ?: continue`）；时长不符即作废。
5. 特征是整曲标量摘要（`analysis.rs::Acoustics`），无节拍网格/小节/乐句/逐段人声 → 物理上无法“接旋律”。

## 4. 架构决策

### 4.1 阶段 0：让过渡听得见（P0-DECISION / P0-FX / P0-COVERAGE）
- 默认路径 = 双播放器真重叠等功率交叉（`CrossfadeController`）。SafeCut 只在下一首未就绪/缓冲不足时兜底；永不因“分析不够好”退回硬切。
- 无分析/分析不符：Spotify 兜底时长 `L = clamp(min(6s, 20%·min(durA,durB), (min(durA,durB)−30s)/2), 2s, 6s)`，A 尾段与 B 入点重叠（入点=头静音后）。
- 有分析：按 outro/intro 预算与 BPM 乐句（8/16 拍）取 3–12s；人声冲突只缩短重叠并加滤波，不否决。
- 仅以下情况不交叉：单曲循环、曲 < 35s、同专辑同艺人且边界紧（gapless）、用户/AI 明确关闭混音。
- 低频交换：两路播放器各挂 `TransitionFxProcessor`（biquad LP/HP，逐样本平滑截止频率）；出曲 LP 20k→~250Hz（ease-out），入曲 HP ~2k→20Hz、于中点完成低频交换。
- 分析覆盖所有平台：非网易曲用稳定派生数值 id 送 Rust 分析（store 仍按 track.id）。

### 4.2 阶段 1：结构分析（P1-STRUCTURE / P1-STORE / P1-BACKFILL）
- 新 Rust 模块 `native-bridge/src/audio/structure.rs` + 新命令（不改 `analysis.rs` 行为，可复用其解码）：输出 `TrackStructure`（版本化）：beats、downbeats/小节、bpm+稳定度、乐句/段落边界（小节同步自相似 novelty）、每小节 chroma(12)、全曲/局部调性（Krumhansl）、每小节响度、逐段人声概率（启发式，歌词可覆盖）、入点/出点候选、首声/末声（相对 −60dB）。
- Kotlin：`TrackStructure` 模型 + 持久缓存（按 track.id + 分析版本）；歌词逐字/逐行时间戳→人声区间（优先于音频启发式）。
- 后台补算：队列后续 N 首 + 资料库歌曲；不计费网络/充电或空闲优先；所有平台；限速可取消；复用已下载音频，避免重复下载。

### 4.3 阶段 2：规划器 + 风格目录（P2-STYLES / P2-PLANNER / P2-INTEGRATE）
- 风格目录 `app/src/main/assets/transition_styles.json`（自有格式，借鉴 Apple 结构）：id、名称、曲风/兼容等级约束、时长(小节)、每轨自动化（gain、lp、hp、tempo、echo_send、reverb_send）点 + 曲线。
- `TransitionPlanner`：A 出段候选(乐句边界/人声结束后/outro/末声) × B 入段候选(首个 downbeat/前奏/人声前乐句头)，early/late placement；评分 = 速度比(1:1/2:1/1:2，变速预算 ≤8%) + 调性(Camelot) + **局部和声相似度（出段末 vs 入段首 chroma）** + 人声重叠(歌词区间求交) + 能量走向 + 响度差；风格按约束过滤后打分 + 种子随机避免重复。
- 降级梯（永不“什么都不做”）：BeatMatched(渲染) → PhraseBlend(小节对齐+低频交换，不变速) → Crossfade(兜底公式) → Gapless(同专辑连号)。
- 超越竞品：局部和声匹配选段；歌词驱动“像下一句”（A 最后一句唱完的乐句起过渡，B 第一句落在下一乐句头）；反馈学习（过渡后短时切歌/回拖 → 该风格/该对降权）。
- 执行：非渲染风格由 `CrossfadeController` 按计划的 A 出点/B 入点/时长 + 每轨自动化（gain/LP/HP）执行。

### 4.4 阶段 3：渲染式节拍匹配（P3-ENGINE / P3-RENDER / P3-SPLICE / P3-BEATMATCH）
- 问题：两个 ExoPlayer 各自 AudioTrack，起播/时钟误差数十 ms，节拍匹配会“马蹄声”。
- 方向：Rust 离线渲染过渡片段 T（symphonia 解码 A 出段 + B 入段 → 时间拉伸速度 ramp → 自动化滤波/增益/延迟/混响 → 等功率）。
- 引擎定案（P3-ENGINE，2026-10-26，依据 media3-exoplayer/common 1.5.1 源码）：
  - 源码事实：DefaultAudioSink 的 PCM 管线 = ToInt16 → ChannelMapping → Trimming(encoder delay/padding) → 自定义处理器；`AudioProcessor.flush()` 无流元数据、处理器拿不到时间戳；`handleBuffer` 带渲染器时间戳（`setOutputStreamOffsetUs` 可换算），但数据在裁剪前；`ClippingMediaPeriod` 在有裁剪起点/终点时清空 encoderDelay/encoderPadding（同一首歌裁不裁剪，“时间↔采样”映射差 25–50ms）；同格式换曲复用 AudioTrack、不 flush。
  - 结论：放弃“主播放器音频链逐样本替换”（需要跨解码器（MediaCodec vs symphonia）样本偏移校准，无法在运行时可靠验证）。采用 **渲染桥接片段由辅播放器播放**：T = [上一首原声导入段 leadIn] + [过渡段 D：两轨变速对拍+效果] + [下一首原声尾段 tail]；开头在相同内容上做 主(A)→辅(T) 线性交接，结尾复用现有 辅→主 接管（seek + READY + ≤20ms 漂移校验 + 180ms 交接）。节拍匹配混音本身离线渲染、采样级精确。
  - 对齐规则：Rust 解码按条目是否有头裁剪决定是否做 gapless 裁剪（有头裁剪 → 不裁 delay，与 Exo 一致），保证 T 的导入段/尾段与主播放器同一时间轴。
  - 仅在主播放器 1x 速度、A/B 采样率一致、渲染在过渡前完成时启用；否则用同一规划的实时最佳方案。
- 时间拉伸：优先纯 Rust 实现（WSOLA，无授权风险）；质量不足再评估 Signalsmith Stretch(MIT)。RubberBand 为 GPL/商业授权，不引入。
- 仅在 A/B 采样率与声道一致、两曲结构可信、节拍稳定时启用；否则走 PhraseBlend。

## 5. 验证口径
- 每个稳定批次：`./gradlew :app:compileDebugKotlin`（Kotlin）、`cargo ndk` 构建 native-bridge（Rust 改动时）；阶段末 `:app:assembleRelease` 产出 APK。
- 诊断：`files/diagnostics/diagnostics-current.ndjson` 新增 `smart_transition_*` 事件（计划、模式、降级原因、执行结果）以统计覆盖率。
- 未验证项：真机听感、拼接无爆音、弱网下的降级——需用户真机试听；本仓库不新增自动化测试。
