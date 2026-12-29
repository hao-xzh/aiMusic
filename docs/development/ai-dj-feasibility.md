# AI DJ 模式可行性研究（Android，修订版）

**范围：** 只做调研和分析。没有改项目文件，没有构建，也没有下载 APK 或二进制。依据来自四份研究简报（竞品、技术、Apple 本机拆解、本仓库代码地图）、一轮评审，以及本次对源码和网页的少量抽查。按你此前的要求，网易云没有作为设计参考。

**证据标注：** 【官方】厂商公告或文档 · 【厂商宣称/自报】厂商自己给出的性能数字 · 【报道】媒体或二手资料 · 【本机拆解】在这台 Mac 上只读导出的 Apple 框架字符串和资源，没有反编译控制流 · 【源码】本仓库源码只读结论 · 【记忆】此前会话的结论，本次没有复核 · 【推断】从证据推出、尚未验证 · 【未验证】只有单一或二手来源，或属于估算

---

## 1. 结论

**先做"阶段 0"，再加 DJ。** 现有智能切歌刚重构过【记忆】。结构分析、渲染、交接爆音、弱网降级的真机效果都还没验收，DJ 模式不应该直接叠在一条没验证过的链路上。阶段 0 用 diagnostics 统计现有过渡的质量并设定 go/no-go 阈值，约 3–5 天【推断】。

**Tier 1：DJ 模式 set，可以做。** 用户说"开 DJ 模式"后，系统持续选中英文歌，首尾修剪，每首都按 DJ 方式接起来。分两步：
- **MVP（约 2–3 周）：**
  - `set_dj_mode` 状态
  - 分析和行为跟踪搬到 Service
  - DJ 规划参数，按配对条件决定重叠长度
  - 意图化续播，包括语种块和衍生版本过滤
  - 华语歌的护栏：拍号、局部调性、速度比
  - 音源一致性
  - 口味学习修正
- **增强（约 3–5 周）：** Repeater 风格、set 级编排、冻结计划的 N+1 预渲染、重采样、DJ 式跳歌。

需要的积木大多已有【源码】：工具环 agent、AI 电台兜底链、Rust 结构分析、TransitionPlanner、风格目录、离线渲染和双播放器混音。工作量都依赖阶段 0 的结论【推断】。

**Tier 2：段落级剪辑，较难但能做，约 5–8 周【推断】。** 包括剪短版、跳到副歌、乐句循环。难点有四个：
- 没有段落标签，副歌识别要新写重复段检测。
- mediaId 改动面大：11 个文件约 111 处引用。
- 歌曲内跳段需要新写"同条目 seek 交接"路径。
- 歌词时间轴要映射回源坐标。

**Tier 3：分轨混搭，研究级。** 例如 A 的伴奏叠 B 的人声。阻碍有三个：
- 权重授权：Demucs 系列上游没有授予权重许可，UMX-L 不可商用。
- 质量：Spleeter 只到 11 kHz，单独露出的人声轨会发闷。
- 耗时：没有任何公开的 Android 实测数据。

有一条不需要模型的近似路线：官方伴奏版和原版对齐后反相相减。可以先做 1 周 spike，验证混搭听感值不值得投入。

**手机上不现实的：**
- 整首高质量实时分轨后持续混搭
- 任意两首的任意段落都能叠得好听
- 复刻现场乐队重新编曲的效果

行业里也没有消费级流媒体把"AI 选歌 + 深度混音 + 混搭"都做深的公开证据。

---

## 2. 同类产品怎么做

### 2.1 "盆栽"是谁，他的现场怎么接歌

**身份：** "盆栽 / 盆栽哥"是中文歌迷对 The Weeknd 的昵称，B 站、微博、新浪都这么用【报道】。外号通常被认为来自他早期像盆栽一样竖起的招牌发型。这个发型在 2016 年 Starboy 时期剪掉了（[MTV](https://www.mtv.com/news/2wq9no/the-weeknd-starboy-cover-haircut)）。外号和发型的对应没有找到可靠出处【未验证】。

**你看到的现场：** 很可能是 After Hours til Dawn 巡演。2026 年亚洲站有韩国高阳 10/7–8（有 Jennie 合唱）和香港启德 10/24–25【报道】。也可能是第三方剪的串烧视频【未验证】。

| 手法 | 证据 | App 里怎么近似 |
|---|---|---|
| 约两小时唱 37–40 首，歌和歌之间几乎不停 | 京乡新闻、新浪【报道】 | set 级能量曲线，不留空档 |
| 下一首直接压在上一首尾奏上开唱，例如 Opening Night 压 After Hours 的 outro | setlist / Secret LA【报道】 | 短重叠，入点贴着上一首无人声的尾奏。无人声判断优先用歌词人声区，音频代理只做兜底（见 3.2） |
| 大量剪短版，例如 Starboy、Faith；Often 拆成两半 | setlist.fm 摘要【报道，未逐场核对】 | Tier 2 段落计划 |
| 中途变速或变调接下一首 | 京乡新闻【报道】 | 变速已有；±1–2 半音可以先试 `PlaybackParameters.pitch` 或 WSOLA 加重采样（见 4.2） |
| 用没演唱的歌的元素做过门 | 新浪稿【报道，可信度低：页面自注"本文由AI生成"】 | 无分轨时，用下一首的纯器乐前奏做循环【推断】 |
| Mike Dean 用合成器铺底过渡 | Variety、Complex【报道】 | 在共同调上铺 pad 或 riser【推断】 |
| 阿卡贝拉开头、ad-lib 桥接 | setlist 摘要、京乡新闻【报道】 | 需要分轨（Tier 3） |

这些效果的本质是乐队在现场重新编曲，App 只能用录音近似。前三行可以变成规则，后几行要么需要分轨，要么需要合成。

### 2.2 产品逐个拆解

行业里的"AI DJ"是两件事：
- **选曲 + 主持：** Spotify DJ、YouTube Music AI hosts、Alexa+、酷狗"音乐DJ"
- **自动混音过渡：** Apple AutoMix、Spotify Automix/Mix、QQ音乐 Automix、djay Automix AI

| 产品 | 关键实现 | 对我们的启发 |
|---|---|---|
| **Spotify DJ**（[2023-02](https://newsroom.spotify.com/2023-02-22/spotify-debuts-a-new-ai-dj-right-in-your-pocket/)） | 个性化推荐混合三类歌：常听的、被遗忘的老歌、新歌。按跳过反馈刷新。解说词起初用 OpenAI 生成，后改为领域微调的 Llama；声音用 Sonantic TTS【官方/报道】。2025 年起支持语音和打字点歌【官方】 | 选歌由个性化引擎负责，LLM 负责意图和叙事。**"熟悉 / 重温 / 新歌"的配比要采用**（见 3.2-4） |
| **Spotify Automix / Mix** | Automix 只在部分歌单上做对拍过渡【官方】。Mix（2025-08）提供 Auto/Fade/Rise 预设，显示 BPM 和 Camelot 调号【报道】 | DJ 档用更激进的过渡 |
| **Spotify 研究与客户端** | ISMIR 2017：排序按最短 Hamiltonian 路径，切点放在 downbeat 并偏向段落边界【二手摘要】。客户端：过渡不超过 16 小节且不超过曲长 20%，速度差不超过 10%【记忆，未复核】 | 16 小节是 EDM 的数字，华语流行歌不能照搬（见 3.2-3） |
| **Apple Music AutoMix**（iOS 26） | 分析在服务端预计算，端上只做规划和渲染。规划器按 regionPair × 速度比 × 兼容度打分。降级梯为对拍 → 智能交叉 → 去静音 → 普通交叉。24 种风格用 JSON 描述【本机拆解】 | 我们的风格目录、规划器、渲染桥接已经是这套架构的同构实现 |
| **Apple FlexMusicKit** | 歌曲分成 INTRO/BODY/TRANS/OUTRO 段，每段标有可切片、循环点、允许跳转的段，并支持 `OutroCanBeShortened`【本机拆解】 | 剪短版最直接的参考模型（Tier 2） |
| **Apple Music Sing** | 端上实时人声衰减，有发热、低电量、卡顿三种降级策略。**和歌曲过渡互斥**【本机拆解】；互斥的原因不明【推断】 | 只借鉴降级策略。Tier 3 走离线的理由在 3.5，不靠这条推 |
| **iOS 27 AutoMix** | 可以重混前奏和尾奏、重复段落【报道，没有找到 Apple 原文】 | 行业在从"边界过渡"走向"段落级编辑" |
| **djay Automix AI** | 机器学习模型找出最佳 intro/outro 段【官方，2017】。Android 版有 Tempo blend 和 **Maximum song play duration**（每首最多播多久）【官方手册】 | "每首最多播多久"就是剪短版的产品形态 |
| **djay Neural Mix** | Android 和 Chromebook 64 位设备支持实时分离（5.2.8，2025-01）【官方】。Apple 平台版本用的是 AudioShake 技术（[djay Pro 5，2023-12](https://audioshake.ai/post/algoriddim-djaypro-neural-mix)）；**Android 版的实现未公开** | 证明手机端分轨可行，但不等于 Android 上已有 AudioShake 的商用先例 |
| **Pacemaker** | 2020 年 Spotify 切断第三方 DJ App 的访问后，改为自己授权曲库；2023 年被 Tuned Global 收购【报道】 | 平台依赖和版权是主要风险 |
| **QQ音乐 Automix 2.0 / MIR-CUE** | 先分析结构、速度、调性再选切点；歌单有三种模式：基础衔接、分频、滤波。MIR-CUE 是"自研专家系统"，也就是规则系统【报道】 | 国内头部产品也是规则系统 |
| **酷狗 / 汽水** | 酷狗"音乐DJ"是语音解说；"一键DJ"给单曲套电音效果【未验证】。汽水音乐没有找到相关功能 | 国内"DJ版/串烧"多为预制音频，**而且会污染召回**（见 3.2-4） |
| **rekordbox / Serato / VirtualDJ** | 4 轨分离，用分轨做过渡【报道】 | Tier 3 的过渡形态参考 |

### 2.3 研究里能直接用的数字

| 来源 | 结论 |
|---|---|
| Kim 等 ISMIR 2020（20,765 次 DJ 过渡） | 94.5% 的过渡变速小于 10%；只有 2.5% 移过调；过渡长度按 32 拍出现峰值【二手摘要】 |
| Zehren 2020 | cue 点三条规则：novelty、落在 4 小节周期的强拍、后段站得住 |
| AutoMashUpper（ISMIR 2013） | 在允许的移调和变速范围内，用拍同步 chroma 的相似度给混搭度打分，规则即可 |
| COCOLA / AutoMashup 2025 | 学习型分轨兼容度；兼容度不对称，谁出人声、谁出伴奏结果不同 |

这些数据大多来自 EDM 器乐段。华语流行歌的不同点（拍号、升调、速度比）在 Tier 1 就会出现，见 3.2-5。

---

## 3. 分层架构

整体链路如下，括号里标出现状：

```
[Agent 工具环] set_dj_mode（新）→ draft_queue/commit_queue
      ↓ 显式参数：语种配比、能量带、BPM 区间、熟悉/新歌配比、激进度
[选曲] 续播源 → RecommendEngine 兜底     ← 已有；fetchMore 没有意图参数，池子只有 8 首
      ↓ 过量召回 + 口味准入 + 版本过滤
[Set 编排] 已有贪心 + 局部交换（只用 AudioFeatures 标量，重排距离 ≤4）
      ↓ 新增 key/能量/语种块打分，窗口放大
[分析] 结构/调性/人声代理/歌词人声图    ← 只在 ViewModel 跑；4 拍写死；全曲一个调；没有段落标签
[规划] TransitionPlanner（DJ 档）       ← 参数保守；重叠长度没有按配对给
[渲染] Rust 离线 / 双播放器实时         ← 缺 Repeater、重采样、多轨
[分轨]（可选）过渡窗口离线 2 轨          ← 全新
```

### 3.1 阶段 0：现有智能切歌真机验收（前置）

- **统计项：** 对拍/渲染方案占比、渲染在截止前就绪率、降级原因分布、交接漂移 `handoffInDriftMs`、空播次数。用现有 diagnostics，缺的字段补齐。
- **go/no-go：** 以上指标作为 DJ 档的基线和阈值（见 3.3）。不达标先修基础链路，不叠 DJ。

### 3.2 Tier 1：DJ 模式 set

**复用【源码】：**
- `AgentToolLoop`，以及 `draft_queue(continuation_mode=same_intent)` → `commit_queue` → `MusicResolver.continuousSourceFor` → `PlaybackQueueMode.AiRadio` 这条链
- AI 电台兜底链：要保持兜底，不能改回"跑空即拆"【记忆】
- `BackgroundAgentContinuation`、`SmoothQueue`、`PlaybackOrchestration.optimizeSegment`
- `TransitionPlanner`、`transition_styles.json`、`render.rs`、`CrossfadeController`、`TransitionFxProcessor`
- 枚举里已有但从未赋值的 `TransitionFeel.DJ`

**MVP 新建：**

1. **`set_dj_mode` 工具和状态**
   - 参数由 LLM 显式给出，支持部分更新。每次更新触发重新规划窗口，并作废已渲染但未播放的过渡。
   - **schema 写明：DJ 是播放方式，不是曲风关键词，不得写进搜索 query。**
   - 状态持久化（挂在 `AiQueueContinuationSnapshot` 或 `LastPlaybackStore` 上），并下发到 Service 侧的 `SmartAutoMixer`。
   - **和关键词推断的关系【源码】：** `MixPolicy.fromUserText` 的结果现在会被真正消费（`PlaybackOrchestration.kt:32/335`）：
     - `enabled`/`mode` 会被 `SmartAutoMixer.kt:749–751` 读取，可以直接关掉混音。
     - `enabled`/`mode`/`allowReorderSoftSlots` 会被 `PlaybackOrchestration.kt:636、679–680` 读取，决定是否生成过渡计划、是否重排。
     - 只有 `transitionFeel` 只进诊断和文案。
   - 所以 DJ 状态必须优先于 `fromUserText`。例如"按顺序放，开 DJ"今天会被关键词关掉重排。这条关键词路径要收敛到工具参数；同文件的 `QueueHardConstraints`/`QueueSoftPreferences.fromUserText` 一并评估。

2. **分析和行为跟踪搬到 Service**
   - 结构分析和歌词人声图现在只在 `PlayerViewModel` 里跑。锁屏只剩 Service 续播时，新追加的歌可能拿不到结构，退回默认的 `blend-bass-swap`【推断，需真机验证】。
   - `PlaybackBehaviorTracker` 挂在 `viewModelScope`（`PlayerViewModel.kt:240`）。长时间锁屏的 DJ 会话里，口味事件可能整段丢失，同样要搬到 Service 或在 Service 侧补记。
   - 补歌阈值从剩 3 首提高到约 6 首。

3. **DJ 规划档：重叠长度按配对条件给，写成规划器约束，不只改全局常量**

   | 项 | 现值【源码】 | DJ 档建议【推断，需真机调参】 |
   |---|---|---|
   | 重叠时长（`MAX_RENDER_DURATION_MS`） | 35 s | 只有出曲尾段和入曲前段**都没有人声**时，才允许 8–16 小节；有人声的配对上限 4–8 小节或约 15 s。长重叠还会拉长"界面显示 A、耳朵听到 B"的时间 |
   | 出点（`MAX_EXIT_SEARCH_MS`） | 末声前 75 s | 允许"最后一遍副歌结束"作为出点，修掉长尾奏 |
   | 入点（`MAX_ENTRY_SEARCH_MS`） | 首声后 45 s，且不越过第一句人声 | 保留；允许贴着上一首无人声的尾奏开唱 |
   | 人声冲突 | 有跳过人声罚分 | 禁止两路主唱重叠超过 1 小节 |
   | 速度差 | 渲染 0.08，实时 ±3.5%（`BeatPhaseAlignment` 0.965/1.035） | 变速只放在重叠窗口或无人声段；有人声段上限约 4%，无人声段上限 8%，超出就改用不对拍风格 |

   **人声判断的可靠性：** `structure.rs` 的"人声"是代理指标：250–3500 Hz 谐波谱通量加频带能量比，不是人声检测。吉他、合成器 lead、钢琴会被误判成人声，人声被伴奏盖住时又会漏判【源码】。`TransitionPlanner.firstVocalMs` 只有在没有 `LyricVocalMap` 时才退回这个代理（阈值 0.5）。所以"禁止双主唱"只在有准确逐字歌词的歌上能保证，和声和 ad-lib 也不在歌词里。在无歌词或只有行级歌词的歌上，代理的可靠性【未验证】。

4. **意图化选曲：口味准入，可混性排序**
   - **兜底的局限：** `RecommendEngine.fetchMore(anchor, excludeIds: Set<Long>, wantCount=8)` 没有语种、能量、BPM 参数。agent 的静态续杯源枯竭后，整场会回落到这条兜底，"中英文混放"会漂掉。
   - **给兜底和续播源加 DJ 意图参数：** 语种配比、能量带、BPM 区间、熟悉/重温/新歌配比。再加艺人间隔，以及 `RecommendationLog` 的沉底去重。
   - **过量召回：** 候选池至少是编排窗口的 3–4 倍，约 30 首。
   - **取舍规则：**
     - 口味分是准入门槛，只有过线的候选进池；可混性只用于排序。
     - 限制最大让位：被选中歌曲的口味分不低于池内 top-k 的某个分位。
     - 难接但口味分高的歌不丢，用 echo-out、filter 这类不对拍风格接。
   - **语种块：** 同语种连放 2–4 首，只在可混性最高的边界换语种，并按滑动窗口约束配比（例如每 10 首中英约 6:4，由 LLM 参数给出）。
     - 现有语种语义只是硬过滤（`TagRecall` 的 `hardLanguages`/`excludeLanguages`），配比要在编排层新做。
     - 语种为 unknown 时，先用标题或歌词字符集推断；推断不了的不计入配比。
   - **衍生版本过滤：** 在续播、在线兜底、`fetchMore` 三个无人值守入口加过滤。标题含 DJ版、抖音版、车载、Remix、Live、伴奏、Instrumental、片段、加速、降速、Sped up、0.8x、铃声等标记时，除非用户明确要求，否则剔除或沉底；同曲多版本时优先原版录音室版。现有 `FunctionalMusicFilter` 只拦助眠和养生类，管不到这些。

5. **华语歌在 Tier 1 就要处理的三件事**
   - **拍号：** `BEATS_PER_BAR=4` 写死【源码】。中文抒情歌常见 6/8、12/8、3/4，按 4 拍吸附小节和乐句会错位。要加拍号检测：非 4/4 或置信度低的歌，不进对拍和乐句吸附，直接走不对拍风格。
   - **调性：** 全曲只记一个调，最后一遍副歌升调很常见。调性距离要改用出点窗口和入点窗口的局部 chroma，不用全曲 key。
   - **速度比：** 中文抒情约 60–80 BPM，英文流行约 100–128 BPM，比例约 1.5–1.8。这既不是 1:1 也不是 2:1，半速/倍速覆盖不到。速度比不在 {1, 2, 0.5}±8% 内的配对，直接选不对拍风格；在 set 编排里给这类配对加惩罚，尽量放到语种块之间。

6. **音源一致性和响度**
   - **分析和播放可能不是同一份音频：** 向前分析走 `fetchPlayable(neteaseId)`（`PlayerViewModel.kt:3081–3113`），只有试听时会拿到 `trialFallback`（`PlaybackUrlResolver.kt:49–81`）。结构按 trackId 存（`TrackStructure.kt:199`）。真正播放时可能回落到云盘或他平台的完整版。时长一致性检查能拦住试听，但这首歌会静默降级成默认 blend【源码】。
   - **不同音质的起点偏移：** 同曲不同音质的时长一致、能通过检查，但不同编码的起点可能差 25–50 ms【记忆】，对拍时会听出拍子打架。
   - **改法：**
     - 结构和特征缓存键改为"曲目 + 实际音源/音质 cache key"，或在结构里记录分析所用的 source key；播放源不同就重新分析或校验偏移。
     - DJ 候选池排除只能拿到试听的歌。
     - 日志记录两首的音质等级。
   - **响度：** `PlaybackGain` 只做整曲 RMS，而且只衰减不放大（`TARGET_RMS_DB=-16`）【源码】。安静的老歌和抒情歌抬不上来，整曲 RMS 也不代表过渡窗口的实际响度。DJ 的长重叠会放大这种落差。改为按过渡窗口匹配响度：用 `barLoudnessDb` 或补短时 LUFS，放进规划器的增益曲线；渲染路径允许有限抬升，并加限幅器。

7. **口味学习修正**
   - **完成判定：** 现在按整首时长算，要求收听 ≥ 80%（`PlaybackBehaviorTracker.kt:85/155`、`BehaviorPreference.kt:144`）。DJ 修尾奏、Tier 2 剪短版之后，被"完整放完"的歌会低于 80%，正反馈变成 0。改为按计划播放窗口（entry→exit 源坐标）计算。事件加 `djMode`、`planned_window_ms`、`transition_style` 字段。
   - **跳过归因：** 过渡窗口内或接管后约 5 s 内的跳过记给过渡，之后的跳过才记给口味。
   - **风格反馈：** `StyleFeedbackStore` 每种风格只存一个有界 float（-0.6..0.3），没有计数【源码】。它算不出比例，也分不清"接得难听"和"不喜欢这首歌"。改为按 normal/dj 分开存，比例指标从 diagnostics 事件计算。

8. **网络与就绪**
   - **候选准入：** 候选池只收已整曲缓存的曲目，或能在过渡前 N 秒确认可播的曲目。版权变灰、VIP 失效、地区不可用的歌跳过，并记 diagnostics。
   - **签名 URL 过期：** 按 cache key 复用缓存，URL 过期就重新取址。
   - **过渡前就绪检查：** 下一首没缓冲好时，延长当前曲（循环最后一个乐句或推迟出点），不进空播。连续失败就跳过这个候选。
   - **离线或飞行模式：** agent 不可用时，自动切到"仅缓存曲目"的 DJ 子模式，由确定性编排继续，并在 UI 上标明。

**增强（MVP 稳定后）：**
- **Repeater / loop roll：** 这是唯一真正缺的风格。它需要按拍切片重复，并修改源坐标映射（歌词和"相同内容交接"都依赖这个映射），光靠现有的 Biquad/DelayLine/Reverb 不够。另外两种不用新建：
  - Delay out 就是现有的 `echo-out`。
  - Any Key（用效果掩盖调性冲突）已经由 `echo-out`、`no-vocal-clash`、`reverb-wash` 的 `keyClash:true` 覆盖，先调这几种风格的参数和权重。现有 7 种风格见 `transition_styles.json`【源码】。
- **Set 编排：** 搜索算法已经有了（贪心加 `localSwapImprove`，40 轮，`maxReorderDistance=4`）。要新增的是打分项（局部 key、能量弧线、语种块、速度比惩罚）和更大的窗口。手动跳歌或拖动后，对后面的 set 重新规划。
- **N+1 预渲染：** 渲染结果按 signature 匹配：曲对 + 风格 + 出点 + 入点 + 时长。规划输入里的 `recentStyleIds`（`RECENT_STYLE_PENALTY=0.3`）和风格反馈会在过渡 N 前后变化，N+1 会被重新打分、换风格，预渲染就白算了。改法有两种：
  - 预渲染时冻结 N+1 的计划（存为 committed plan，只有队列或裁剪变化才重算）。
  - 规划 N+1 时，预先把 N 已选的风格放进 `recentStyleIds`。

  日志加预渲染命中率。缓存数量上限不是瓶颈，命中率才是。
- **重采样：** 两轨采样率不同时，`render.rs` 会报 `sample rate mismatch`，然后退回实时方案。
- **DJ 式跳歌：** 跳歌就是一次 seek，seek 会 flush 音频处理器，`TransitionFxProcessor.onFlush` 会清空回声缓冲，所以主播放器上做不出 echo-out。可行路径是：跳歌瞬间由辅播放器接管上一首、播 echo/filter 尾巴，主播放器立即切到下一首。辅播放器起播有延迟（规划器为此留了 1.5 s 的 `ITEM_END_GUARD_MS`），下一首没缓存时还要等缓冲；这两种情况退回快速淡出。

**DJ 模式交互表（建议默认，可逆、可自主实现）：**

| 场景 | 规则 |
|---|---|
| 入口 | 对 agent 说，或在播放页点按钮；两种入口进同一个 `set_dj_mode` |
| 状态 | 播放页、通知、锁屏都显示 DJ 标识，并提供一键关闭（不经过 agent） |
| 关闭 | 保留当前曲，停止 DJ 续播，切回普通过渡，清掉未播放的 DJ 计划尾部。不恢复开启前的旧队列 |
| 中途调方向 | "多来点英文""嗨一点""不喜欢这首"走 `set_dj_mode` 部分更新或反馈，触发重新规划 |
| 手动点歌 / agent insert_next | 插入后按 DJ 方式接入，并以这首为种子继续 DJ |
| 切换歌单 | 退出 DJ |
| 重叠期间的归属 | 以 handoff 或下一首人声进入为界，切换通知、蓝牙 AVRCP 元数据和歌词页；点赞和跳过作用于当前显示的曲目 |
| 跳歌 | 第一次约 2 s 快速出；N 秒内再跳就硬切 |
| 冷启动 | 开启时立即选并分析下一首；当前曲剩余不足约 60 s 时，第一个 DJ 过渡顺延一首 |

**主要风险：**
- **流量：** `MediaCacheAudioFiles.materialize` 用 HTTP Range 把缺失区段下载到临时文件，不写播放缓存；租约释放 20 s 后删除。所以存储不增加，但分析过的曲目流量约为体积的 2 倍：分析一次，播放时 `CacheDataSource` 再下一次（`NextTrackPrewarmer` 只预热下一首）。预渲染 N+2 时再加一次，而且受 45 s 的 `ANALYSIS_AUDIO_READ_TIMEOUT_MS` 限制【源码】。现在不计费网络的向前窗口是 offset 0..30，共 31 首。省流量有两条路：让前瞻分析写进播放缓存（CacheWriter），或者 DJ 模式只深度分析即将播放的 3–4 首。
- 结构分析和渲染在真机上的耗时、电量都没有埋点。
- Service 被系统回收后，需要恢复 DJ 状态。

### 3.3 Tier 1 验收（数值待阶段 0 校准）

**设备：** 小米 17 Ultra，骁龙 8 Elite Gen 5（主频最高约 4.6 GHz，Adreno 840），12/16 GB LPDDR5X（[91mobiles](https://www.91mobiles.com/xiaomi-17-ultra-price-in-india?ty=specs)、[ETV Bharat](https://www.etvbharat.com/en/technology/xiaomi-17-ultra-launch-specifications-camera-price-availability-enn25122602433)）。

**量化门槛：**
- 空播或断流：每小时 0 次。
- 4/4 且速度兼容的配对中，对拍或渲染方案占比 ≥ X%。
- 过渡期两路主唱重叠超过 1 小节：0 次。
- `|handoffInDriftMs| ≤ 20 ms` 的占比 ≥ 95%。
- 不计费网络下，渲染在截止前就绪 ≥ 90%。
- 预渲染命中率 ≥ Y%。
- 相对普通播放，DJ 模式每小时耗电和流量的增量有上限。

**口味侧：** 按计划窗口算的完成率、点赞率、会话时长，对比普通 AI 电台。

**测试矩阵：**
- 输出：蓝牙和有线。蓝牙 seek 后位置会冻结约 300 ms【记忆】。
- 锁屏 1 小时，至少 50 个过渡。
- 配对覆盖：中文抒情接英文流行、快歌接慢歌、6/8 拍、最后一遍副歌升调、无歌词或只有行级歌词的歌（统计人声冲突率）、跨平台或跨音质的音源。
- 交互：手动跳歌和连跳、拖动、切到计费网络、离线。
- 听感：有人声时变速的听感评分。debug 包加"这次接得好/不好"的一键打分。

### 3.4 Tier 2：段落级 DJ 编辑（约 5–8 周【推断】）

目标是剪短版、跳到副歌、乐句循环，也就是 The Weeknd 式的"每首约 3 分钟"。

**复用：**
- 持久化的 `bar_chroma`、`barLoudnessDb`
- `LyricVocalMap`
- 离线渲染链
- FlexMusicKit 的段落模型作为设计参照

**新建：**
1. **段落标签：** 自相似矩阵只在 `sections_and_phrases` 内部临时计算（用 Foote 核找段落边界），不持久化【源码】。可以用 `bar_chroma` 重建；副歌识别需要新写重复段（lag/recurrence）检测，再结合歌词重复行。
2. **每首的段落计划：** 例如"intro hook → 主歌 1 → 副歌 → 第二遍副歌后出"，相当于 djay 的 Maximum song play duration。
3. **片段标识：** `.mediaId` 在 11 个文件里约有 111 处引用【源码】。几处关键依赖：
   - `SmartAutoMixer.kt:693–698` 按 mediaId 查 features、structure、vocals。
   - `SmartAutoMixer.kt:123/479/608` 用 `mediaId == plan.nextId` 判断交接。
   - `BackgroundAgentContinuation.kt:159/266` 用 `String::toLongOrNull` 把时间线 id 转成网易 id 做排除。`123#seg` 会解析失败，排除静默失效，导致重复推歌。QQ 和酷狗的非数字 id 现在已经有这个盲区。

   建议把段信息放进 MediaItem extras，并用集中的映射函数取原曲 id，不要改 mediaId 格式。
4. **乐句循环：** Media3 可以用多个"同一 URI、不同 ClippingConfiguration"的条目实现，但有三个限制：压缩格式的边界只到帧级；有头裁剪时不裁 encoder delay（见 `render.rs` 头注释），按拍循环会逐次漂移；还会被 mediaId 去重拦住。所以选离线渲染。
5. **歌曲内跳段：** 交接靠 mediaId 变化触发，同一条目内 seek 不会触发，渲染 signature 也会出现 A→A 冲突。需要新写"同条目 seek 交接"路径，不能直接复用。
6. **无分轨过门：** 下一首有纯器乐前奏时，循环 2–4 小节，垫在上一首最后一段副歌下面【推断】。

**风险：**
- 副歌识别在中文流行歌上的准确率没有数据。
- 剪在乐句或歌词中间会非常刺耳。
- 歌词时间轴映射能否覆盖循环，没有核对【未验证】。
- 你可能会觉得"歌被剪了"，需要可以关闭。

### 3.5 可选 spike：官方伴奏相减（Tier 2 和 Tier 3 之间，约 1 周）

- **做法：** 挑 10 首有官方"伴奏/Instrumental"版本的中文歌。在离线渲染里做互相关对齐，再反相相减得到近似干声；伴奏版直接当伴奏轨。用 AutoMashUpper 式规则挑配对试听。
- **优点：** 不需要模型权重，也不消耗手机算力，可以先验证混搭听感值不值得做。
- **局限：** 只对同一母带有效；母带或限幅器不同时残留明显。只覆盖有伴奏版本的歌。法律风险和分轨相同，属于改编，仅限个人播放。

### 3.6 Tier 3：分轨混搭

目标是 A 的伴奏叠 B 的人声、用下一首的 hook 或鼓组做过门、阿卡贝拉桥接。

**走离线的理由：** 手机端没有任何实测 RTF，而过渡窗口可以在上一首播放期间提前算好。不以 Apple Sing 和过渡互斥作为理由。

**新建：**
- 推理运行时：Rust `ort` crate（执行后端要显式开启，不可用时会静默回落 CPU）或 LiteRT；NPU 路线按 Qualcomm QNN 委托规划。
- 2 轨分离，只处理过渡窗口，结果按"曲目 + 窗口"缓存。
- 多轨渲染器：现在 `render.rs` 固定两轨，`CrossfadeController` 只有一个辅播放器。
- 混搭度打分：先用 AutoMashUpper 式规则（±2 半音、±8% 速度内拍同步 chroma 的最大相关），之后再考虑 COCOLA。
- 新风格：阿卡贝拉叠伴奏、hook 或鼓组垫底、人声交接。
- 设备分档：发热、低电量、卡顿时降级。

**低成本副产品：** 2 轨分离可以只输出"人声活动度"，用来替代不可靠的人声代理，服务 Tier 1 的"禁止双主唱"。

**spike（1–2 周），每项记录后端是 CPU、GPU 还是 QNN：**
- htdemucs 单模型做 2 轨，或只用 htdemucs_ft 的 vocals 专家，测 60 s 音频的 RTF。
- 连续运行 10 分钟降频后的 RTF、峰值内存、温度、播放期间是否卡顿。
- 主观听测：单独人声轨的高频是否完整。

**风险：**
- 授权（见 4.1）。
- 伪影：单独露出人声时最明显。
- 好听的组合少：调性或速度不合时混搭往往难听，大部分歌对要退回 Tier 1 的过渡。
- 法律风险更高（见第 5 节）。
- 完整实现约 6–12 周以上，前提是 spike 可行【推断】。

---

## 4. 关键技术选型

### 4.1 分轨模型（仅 Tier 3）

质量统一用 MUSDB18HQ 上的**人声** SDR；不是这个口径的数字，在表里注明。

| 选项 | 人声质量 | 体积 / 速度 | 授权 | 说明 |
|---|---|---|---|---|
| [Spleeter](https://github.com/deezer/spleeter) 2-stem | 6.86 dB（MVSep 测）；**发布的模型只训练到 11 kHz，11 kHz 以上不预测，输出发闷**（16 kHz 配置也只到 16 kHz） | 2 轨的体积和耗时【未验证】。常被引用的"每轨约 20 MB、30 s 音频 1.69 s"来自第三方 4 轨 ONNX 导出、桌面 CPU、只有 fp16/fp32 | 代码 MIT；权重有争议（[issue #898](https://github.com/deezer/spleeter/issues/898)） | 纯卷积，适合 NPU 委托；sherpa-onnx 有收录。**只适合"压低人声、伴奏垫底、人声活动度"，不适合露出人声轨的混搭** |
| [Demucs](https://github.com/facebookresearch/demucs) v4（htdemucs） | 约 9.0 dB | fp32 约 168 MB / fp16 约 81 MB（[demucs.cpp](https://github.com/sevagh/demucs.cpp)）/ [GGUF](https://huggingface.co/cstr/htdemucs-GGUF) Q8_0 53 MB、Q4_K 38 MB（只量化了 transformer，卷积仍是 F16）。README 称 CPU 耗时约为曲长 1.5 倍。M4 Pro 上唯一能查到的数据是 StemSplitio 自报：htdemucs_ft 4 模型集成，PyTorch MPS GPU，RTF 0.26、峰值 3.1 GB【厂商自报】。**Android 耗时未知，不能从这个 GPU 集成基线推出** | 代码 MIT；htdemucs、htdemucs_ft、htdemucs_6s 的权重上游都没有授予许可，作者称仅供研究用途（受 MusDB 条款约束）。HF 下游仓库标的许可不算上游授权 | 导出 ONNX 要打补丁；htdemucs_ft 的算力约是单模型的 4 倍 |
| MDX-Net / MDX23C | 10.17 dB（很可能是 MVSep MultiSong 数据集，和上面不可比） | CoreML 版 15–32 MB；没有手机数据 | 上游权重【未验证】 | — |
| HS-TasNet | 4.65 dB（MUSDB 4 轨平均，非人声单项） | 23 ms 延迟，真实时 | — | 只够压低人声 |
| [AudioShake](https://audioshake.ai/post/algoriddim-djaypro-neural-mix) SDK | 商用级（djay 的 Apple 平台在用） | <50 ms、最高 200 倍实时【厂商宣称】 | 需要单独商务授权 | 官方称支持 Android ARM64；djay Android 版是否使用未公开 |
| 自建服务端预分离 | 不受手机限制 | 需要服务器 | 上传音频涉及复制，法律风险更高 | — |

**建议：**
- Tier 1 和 Tier 2 不引入分轨。
- 进入 Tier 3 前，先做 3.5 的伴奏相减 spike 和 3.6 的模型 spike。
- 公开分发时，只有拿到明确授权的权重或商用 SDK 才能上线。

### 4.2 变速 / 变调

| 选项 | 授权 | 说明 |
|---|---|---|
| Media3 Sonic（`PlaybackParameters`） | Apache 2.0 | **已经用于实时路径 ±3.5% 的对拍变速和漂移校正**【源码】。自带 pitch 参数，可以先试 ±1–2 半音 |
| 自研 WSOLA（`render.rs`） | 自有 | 只变速（帧长 1024、搜索 256、在降采样单声道上算相关）。人声密集段做 6–8% 拉伸容易出现颤音和相位伪影；"0.08 内可用"【推断】，需要真机 A/B 听测。加上重采样即可离线变调 |
| [Signalsmith Stretch](https://github.com/Signalsmith-Audio/signalsmith-stretch) | MIT | 能变调。已有社区 Rust 绑定：[signalsmith-stretch](https://crates.io/crates/signalsmith-stretch)（Colin Marc 写，上游 README 列出）和 ssstretch（基于 cxx）。需要评估维护状况和 NDK 交叉编译 |
| Bungee | MPL-2.0 | 每个 grain 可单独设速度和音高；有 Android 预编译；bungee-rs 要用 CMake 加 C++17 从源码构建 |
| Rubber Band | GPL 或商业授权 | 闭源分发要买授权 |
| SoundTouch | LGPL 2.1 | 质量一般 |

**建议：** 先用 `PlaybackParameters.pitch`（实时）和 WSOLA 加重采样（离线）试听。质量不够时，再引入 Bungee 或 Signalsmith。真实 DJ 只有 2.5% 移调，变调优先级低。

### 4.3 分析放在哪里

- **建议：** 端上，由 Service 常驻执行（见 3.2-2），并配套预算策略。
- **不选服务端预计算：** Apple 是这么做的【本机拆解】，但我们没有曲库授权，上传音频涉及复制。
- **音源一致性：** 见 3.2-6。Apple 专门维护 `spatialTimingInformation` 和 `timeDrift` 来对齐不同版本【本机拆解】，说明版本间偏移是真实问题。

### 4.4 提前准备多远

| 环节 | 现状【源码】 | DJ 模式建议【推断】 |
|---|---|---|
| 补歌阈值 | 剩 3 首 | 剩约 6 首，召回池约 30 首 |
| 结构 + 歌词人声图 | 计费网络向前 4 首，不计费网络 31 首（ViewModel 侧）；分析下载不进播放缓存 | Service 侧深度分析即将播放的 3–4 首，前瞻下载写进播放缓存；不计费网络或充电时再加深 |
| 过渡渲染 | 只渲染当前一对，离过渡不足 8 s 就退回实时 | 冻结计划后预渲染 N+1；不计费网络或充电时加 N+2 |
| 分轨（Tier 3） | 无 | 只做下一个过渡窗口；发热或低电量时跳过 |
| 计费网络 | 同上 | 降低深度，必要时降级为实时过渡，策略由你确认（问题 4） |

### 4.5 选曲和排序的分工

- **LLM：** 只给意图参数（语种配比、能量、BPM 区间、熟悉/新歌配比、激进度），符合"只走工具环、不做正则意图兜底"的约定【记忆】。
- **确定性代码：** 召回（续播源加 RecommendEngine，只走自有口味路线【记忆】）、版本过滤、口味准入、编排排序。这是编排逻辑，不是意图兜底。

---

## 5. 法律与产品约束

以下都不构成法律意见。

**播放边界：**
- DJ 模式只做 App 内即时播放、只给本人听，不录制、不导出、不分享音频。这种用法最接近《著作权法》第二十四条的"个人欣赏"。
- 一旦导出、分享或公开播放，就同时涉及词曲的改编权、汇编权，以及录音制作者的复制权和信息网络传播权（第十条、第四十四条），需要授权。
- Spotify 也明确禁止在公开场合播放混音【官方】。
- **"分享"的合规替代：** 只分享曲目列表或歌单链接，不分享音频。

**缓存与技术措施：**
- 渲染缓存和分轨缓存只做私有、短期保存，并自动清理。
- 不绕过加密格式，例如 .qmc、.mflac（第四十九条保护技术措施）。

**平台协议：**
- QQ、酷狗用户协议里是否限制修改音频，原文没有检索到【未验证】。
- Spotify 2020 年切断第三方 DJ App 的先例说明，依赖平台音源的 DJ 功能有被限制的风险。

**组件授权：**
- 公开分发时，排除 GPL 的 Rubber Band，除非买授权。
- 排除不可商用或没有授权的权重：UMX-L（CC BY-NC-SA 4.0）、Demucs v4 全系权重（上游未授权，作者称仅供研究）、madmom 模型、Essentia 模型。
- 代码是 MIT 不等于权重可商用，也不等于对被处理的音频有任何权利。

**命名与人格权益：**
- 功能命名和宣传文案不用真实艺人名或昵称，例如不叫"盆栽模式"。
- 不模仿艺人声音。这涉及姓名权、声音权益和商标。

**AI 标识：**
- 《人工智能生成合成内容标识办法》2025-09-01 起施行。
- DJ 过渡算不算"生成合成内容"没有定论【未验证】，只自用时影响小。
- 如果加 TTS 主持，合成语音需要显式标识"AI 合成语音"。主持词按人声包络排在无人声段，并对音乐做 ducking；频率可调，也可关闭。

**产品约束：**
- DJ 模式明显更耗流量、电量，发热更高，需要单独的预算策略。
- 剪短版会改变"完整听一首歌"的体验，需要可以关闭。

---

## 6. 需要你拍板的问题

1. **App 只给自己用，还是会公开分发或商业化？**
   这决定能不能用 GPL 或授权不清的模型，Tier 3 选哪种分轨方案，以及法律边界划多严。

2. **DJ 模式下可以剪短歌吗？**
   - A：像盆栽现场那样每首约 3 分钟、只留 hook 到副歌。
   - B：基本放完，只修首尾、做好衔接。

   选 A，Tier 2 要提前；选 B，Tier 1 基本满足。

3. **"片段混搭"是第一版必须有，还是 Tier 1 稳定后再做？**
   这决定现在要不要投入伴奏相减 spike（约 1 周）和分轨 spike（1–2 周）。

4. **移动数据下，是否允许提前下载并分析后面几首？**
   分析流量约为体积的 2 倍。这决定计费网络下的向前深度和降级策略。

5. **（可选）要不要语音主持？**
   你没提过这一点，仓库目前只有文字气泡（`AiCaptionBus`）。需要的话，会单独加 LLM 解说词、TTS 和 ducking。

另外，方便的话发一下你看到的"盆栽"视频链接，可以确认那是现场本身还是剪辑版，以及你最想要哪种接法。

---

## 关键文件

前缀 `/Volumes/soft/Claudio/android-native/app/src/main/java/app/pipo/nativeapp/`：
- `data/agent/runtime/AgentToolLoop.kt`
- `data/agent/resolve/MusicResolver.kt`
- `playback/PlayerViewModel.kt`（`:240`、`:3081–3113`）
- `playback/BackgroundAgentContinuation.kt`（`:159`、`:266`）
- `playback/orchestrator/PlaybackOrchestration.kt`（`:32/335/636/679–680`）
- `playback/SmartAutoMixer.kt`（`:123/420–422/479/608/693–698/749–751`）
- `playback/transition/TransitionPlanner.kt`
- `playback/transition/TransitionStyles.kt`
- `playback/transition/StyleFeedbackStore.kt`
- `playback/CrossfadeController.kt`
- `playback/TransitionFxProcessor.kt`
- `playback/BeatPhaseAlignment.kt`
- `playback/PlaybackGain.kt`
- `playback/MediaCacheAudioFiles.kt`
- `playback/NextTrackPrewarmer.kt`
- `playback/PlaybackUrlResolver.kt`
- `playback/PlaybackCacheKeys.kt`
- `playback/PlaybackBehaviorTracker.kt`
- `playback/PlayerMediaFactory.kt`
- `data/BehaviorPreference.kt`
- `data/RecommendEngine.kt`
- `data/RecommendationLog.kt`
- `data/TagRecall.kt`
- `data/FunctionalMusicFilter.kt`
- `data/SmoothQueue.kt`
- `data/TrackStructure.kt`
- `data/RustBridgeRepository.kt`（`ANALYSIS_AUDIO_READ_TIMEOUT_MS`）

其他：
- `/Volumes/soft/Claudio/android-native/app/src/main/assets/transition_styles.json`
- `/Volumes/soft/Claudio/android-native/native-bridge/src/audio/structure.rs`
- `/Volumes/soft/Claudio/android-native/native-bridge/src/audio/render.rs`
- `/Volumes/soft/Claudio/docs/development/smart-transition-plan.md`
- `/System/Library/PrivateFrameworks/_SonicKit_MusicKit.framework/Versions/A/Resources/TransitionStyles.json`

这次分析没有新建或修改任何项目文件。之前研究员在 scratchpad `sonic/` 目录里留下的中间导出，可以视需要删除。

---

## 未核实/待验证

- **"盆栽"：** 外号源自发型的说法没有可靠出处；你看到的具体视频；各场的串烧点只来自 setlist 摘要和标注"AI生成"的新浪稿。
- **现有链路的真机表现：** 结构分析、渲染、`fetchMore` 的耗时和电量；锁屏只剩 Service 时是否拿不到结构；音频人声代理在无歌词歌曲上的误判率；预渲染的实际命中率。以上都要靠阶段 0 和真机日志确认。
- **音频质量：** 同曲不同音质的起点偏移 25–50 ms【记忆】；跨平台音源采样率不一致的频率；WSOLA 在人声段 4–8% 变速时的听感；`PlaybackParameters.pitch` 做 ±1–2 半音的音质。
- **分轨：** 任何模型在骁龙 8 Elite Gen 5 上的 RTF、内存、发热（CPU、GPU、QNN 各后端）；Spleeter 2-stem 的体积和耗时，以及 sherpa-onnx 是否有 int8 版本；MDX23C 10.17 dB 的数据集口径；MDX 和社区 RoFormer 权重的授权；Spleeter 权重授权争议；djay Android 版 Neural Mix 的实现；AudioShake 的性能数字（厂商宣称）。
- **变速变调库：** ssstretch 和 bungee-rs 的维护状况，以及能否用 NDK 交叉编译。
- **伴奏相减：** 在国内平台曲库上的残留水平。
- **竞品：** Spotify 客户端参数【记忆】、2017 论文细节；Apple `softSkip` 语义、Sing 和过渡互斥的原因、iOS 27 新能力（没有 Apple 原文）；QQ Automix 2.0 是内测还是全量；酷狗"一键DJ"的实现。
- **法律：** QQ、酷狗协议里有关修改音频的条款；DJ 过渡是否算 AI 生成合成内容。
- **交互默认值：** 交互表里的跳歌间隔 N 秒、冷启动阈值 60 s、归因窗口 5 s、验收门槛的 X、Y 值，都要在阶段 0 后校准。
- **工作量：** 所有阶段和 Tier 的工作量都是粗估。