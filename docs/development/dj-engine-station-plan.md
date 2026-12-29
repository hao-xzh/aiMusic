# DJ 接缝引擎 + DJ 电台模块（设计与执行依据）

**日期：** 2026-10-27 · **执行队列：** `android-native/dj-manifest.json` · **范围：** 仅 `android-native/`（Kotlin + `native-bridge` Rust）

**用户授权（2026-10-27）：** 开工并一次完成全部功能；场景名称由 AI 自拟；候选歌搜不到就换搜得到的歌。
**硬约束：** 默认无缝切歌（`Profile.Normal`、7 种普通风格、实时交叉链路）是默认功能，一律不动；DJ 是高级功能，只走 `Profile.Dj`、`djOnly` 风格、拼接渲染这条独立路径。

## 1. 结论与依据（来自 2026-10-27 调研，细节见对话与 `ai-dj-feasibility.md`）

现有 DJ 模式听感生硬的根因：拍点/乐句分析是启发式且 4/4 写死；DJ 变速放到 ±16%（真实 DJ 过渡 86% <5%、94.5% <10%，Kim 等 ISMIR 2020）；低频交换固定在重叠进度 50% 而不是音乐事件；无过渡窗口响度匹配；选曲只按口味准入、可混性仅排序；华语抒情歌接缝处常常没有鼓，没有鼓就没有"鼓点融合"的素材（Apple AutoMix/Spotify Automix 遇到不兼容配对也放弃对拍）。

接缝质量的可量化定义（每个接缝都按此打分，低于门槛不进电台）：

| 项 | 度量 | 门槛 |
|---|---|---|
| 拍点锁死 | 重叠段 A/B 低频起音互相关的相位误差 | 校正后 ≤15 ms，置信度足够 |
| 乐句对齐 | 出入点落在乐句起点，重叠 8/16/32 拍 | 事件锚在 B 段落起点或 A 乐句末 |
| 变速 | DJ 对拍速度差 | 无人声 ≤8%，接缝有人声 ≤4%，超出走半/倍速或切法 |
| 频谱 | 低频同一时刻只一条；双主唱重叠 | 0 小节双主唱；过渡窗口响度差 ≤2 dB |
| 有鼓才融合 | 段落打击感指标 | 两侧接缝都有鼓才允许 ≥16 拍长融合；否则循环床或切法 |

## 2. 引擎设计（只改 DJ 分支）

- **ENGINE-TEMPO**：`TransitionPlanner` 的 `DJ_MIX_TEMPO_DELTA` 0.16→0.08、`DJ_MIX_VOCAL_TEMPO_DELTA` 0.10→0.04；`DjSetPlanner.tempoScore` 超过 8% 的配对只给切法分。`tempoRatio()` 已折算半拍/倍拍。
- **ENGINE-ANCHOR**：DJ 风格 JSON 加 `anchor:"incoming-section"` 与名义 `anchorT`；规划器为每个方案算出实际锚点进度（B 入点之后第一个段落/乐句起点在重叠内的位置），通过 `SpliceArgs.eventAnchorT` 传给 Rust；渲染把自动化进度 t 按 [0,名义]→[0,实际]、[名义,1]→[实际,1] 分段重映射。B 段落起点落在锚点、A 乐句末落在重叠终点时加分。
- **ENGINE-GATE**：`splice.rs` 变速后对重叠段 A/B 低频起音做互相关：|误差| ≤80 ms 时平移 B 重新变速（真正把鼓点对上），残差与置信度写进 `SpliceOutput`；Kotlin 侧对拍风格残差 >15 ms 或置信度不足时不提交，并把该风格记入本配对的排除表，让下一次规划选不对拍的 DJ 切法。
- **ENGINE-LOUDNESS**：仅 DJ 风格：按 A 重叠段与 B 重叠段的 RMS 给 B 一个 ±6 dB 内的窗口匹配增益，重叠后在尾段 2 s 内滑回 B 的整曲增益；限幅器已有。
- **ENGINE-PERCUSSIVE**：`structure.rs` 每小节新增 `percussive`（拍点处低频起音能量占比 × 周期性，0..1），字段可选，不升缓存版本（老缓存缺字段=未知，不门控）；DJ 规划器：两侧接缝打击感 ≥0.5 才允许 ≥16 拍长融合，否则 ≤8 拍或切法；`DjSetPlanner.mixability` 加接缝打击感项。
- **ENGINE-METER**：`structure.rs` 增加 3 拍/4 拍拍号判定（只作附加字段，小节网格不变，默认路径不读）；DJ 对非 4/4 或低置信度的歌不对拍。
- **ENGINE-LOOPBED**：新 DJ 风格 `dj-loop-bed`：A 末尾 2 小节用现有 `roll` 参数循环作节拍床，B 的无鼓前奏在高通打开中进入；条件 A 侧有鼓、B 侧无鼓。
- **ENGINE-STRETCH（spike，允许 blocked）**：`signalsmith-stretch` crate 替换 DJ 分支的 WSOLA/变调；NDK 交叉编译失败则保留 WSOLA 并记录精确阻塞。

## 3. 电台模块设计（独立 Tab，不经对话）

- **数据模型**（`data/dj/station/`）：`DjStation{id,name,tagline,sceneKey,params(DjMode.Params),tracks[],boundaries[],status,progress,createdAt,builtAt}`；`DjBoundary{outgoingStartMs,outgoingEndMs,incomingStartMs,durationMs,bars,styleId,tempoRatio,pitchSemitones,recoveryMs,eventAnchorT,score,check}`；`DjStationStore` 持久化到 `filesDir/dj/stations.json`，`StateFlow` 供 UI。
- **构建管线**（`DjStationBuilder`）：场景简报（LLM 一次，JSON：名称、一句话、语种配比、能量、BPM 区间、40–60 首候选歌名/歌手；固定场景种子 + 1–2 个按口味/时段自拟，名字全部由 AI 起）→ 多平台解析（`MusicResolver` 批量搜索，剔除衍生版本和只有试听的，搜不到就丢，不够则让 LLM 补一批）→ 分析（复用 `LibraryAnalysis`，默认仅不计费网络）→ 排歌（`DjSetPlanner`，可混性作准入）→ 逐接缝 `TransitionPlanner(Dj, djRender=true)` + 音频就绪时 Rust 干跑自检 → 不合格换邻居/出入点/风格/歌 → 冻结。
- **触发**：每天首次前台启动；进程级协调器 + WorkManager 续跑；进度写入 store；昨天的电台保留到新的建好。
- **播放**：按冻结计划播放：`DjMode` 会话携带 `stationId`，`SmartAutoMixer` 对冻结配对直接采用计划（结构不匹配才重规划）；电台结束后由 `DjContinuousSource` 按场景参数续播。
- **默认值**：每个电台 12–16 首、约 45–60 分钟；仅 Wi-Fi 构建；每首可剪但 ≥60 s，剪点不在歌词句中；Tab 名"串烧"。

## 4. 验收

静态：`compileDebugKotlin`、`cargo check`；稳定批次结束 `cargo ndk` 三 ABI + 打包一次。真机听感、耗时与电量由用户在真机验证（diagnostics `area=dj`：`dj_boundary_planned`、`st_render_*`、`beat_phase_*`）。

## 5. 2026-10-27 第三轮调整（真机日志 23:26 复盘）

- 规划器：DJ 专用风格优先，但最好方案低于 `DJ_GROUP_MIN_SCORE`（0.5）时让普通风格（带 0.6 惩罚）一起比，不再让负分 DJ 方案硬上；接缝一侧没鼓（打击感 <0.35）时 `beatmatch=required` 的 DJ 风格不成立；带 roll 自动化的风格（循环滚动/循环床）要求上一首有鼓、人声占比 ≤0.35（恰在句尾除外）。
- 对拍自检两档（播放拼接与电台干跑同一把尺）：置信度 ≥0.25 残差 >15ms，或置信度 ≥0.12 残差 >50ms，均不提交对拍，改用不对拍切法。
- 排歌：简报按场景限制同一歌手曲数（口味场景 3、其它 2），构建器按口味排名截断（凑不满 16 首逐档放宽到 4）；相邻两首相对速度差 >12% 扣 0.5、>8% 扣 0.2。
- 电台计划版本 `DjStation.planVersion` / `DjStationBuilder.PLAN_VERSION`：规划规则变化时 +1，已建好的电台在下次前台只重排接缝（复用曲目与分析），全程保持可播。
- 模块对外名称改为「Mixtape」（Tab 与页面），阶段/失败提示改为正式产品文案。
- 诊断导出是各轮转文件尾部的拼接（预算 820KB），中段缺失是导出采样，不代表进程冻结。

## 6. 2026-10-28 上午调整（“还在唱就切走 / 进来已唱半句 / 主题全是时段”）

- 规划器（DJ 分支，有歌词时间轴时为硬约束；`PLAN_VERSION` 3）：切断点与融合的后 40% 不能压在歌词句上（句尾留 500ms 拖音余量，回声/刹车类 250ms）；下一首真正出声的时刻（锚点风格在切断点，融合在淡入起点）不能落在句中，融合淡入前 25% 不能开口；循环床两小节与循环滚动段零人声。
- 构建器取到歌词后再做音频对齐精修，句边判断用精修后的行。
- 场景每批固定 5 张：猜你喜欢 + 2 个曲风/年代/语种 + 1 个心情 + 1 个 AI 从用户歌单自拟（不以时段/季节为题）。曲风/心情按（日期，批次）确定性抽取并避开最近几批用过的。
- 页面「换一批」：批次号 +1 落盘后立即撤下今天的上一批，并把新一批 5 个占位（「等待编排」）放进列表，逐张变成生成中/就绪（2026-10-28 用户要求点下去就清空重排；网络不允许时在清空前就推迟，不会留下空列表）。
- 页面左滑删除（2026-10-28）：就绪卡与未完成行左滑露出「删除」，点一下移除电台、清掉伴奏文件，并把 id 记进 `deleted_<day>`；当天的每日自动、续跑、重试都不再把它建回来。手动「立即生成」时这一批已全被删光则当成换一批。

## 7. 2026-10-28 中午调整（“切歌有明显处理感、重复齿音”）

- 用户裁决：切歌要自然。回声冻结、循环滚动、刹车、倒带、一拍硬切、循环床这类一听就是效果器的接法在风格目录里标为显性效果，规划器默认不用（`allowObviousFx` 预留给将来的偏好开关），旧电台里冻结的显性接法也不再执行；滤波扫频的谐振调柔。`PLAN_VERSION` 4。
- 重排修复：持久化的曲目不带流地址，重排前先重新解析可播放地址再补分析，否则结构全缺、重排得到 0 首。

## 8. 2026-10-28 下午：Mixtape 的目标重新定义——“一整首歌”，不是“切歌效果集”

### 8.1 为什么越改越差
- 第一版默认无缝切歌只有一种事：在乐句边界做长融合。它平淡，但不出错。
- 之后为了“像 DJ”，加进了回声冻结、刹车、倒带、循环滚动、硬切、滤波扫频，并让 DJ 风格优先。每种接法都是一次“听得出来的事件”，连续十几首就成了切歌效果展示；接缝越短、越花，离“一首歌”越远。
- 规划器在条件不满足时倾向退而求其次（短融合、硬切、效果），而不是换一首能接上的歌。电台是离线整串规划，本可以“接不上就换歌”，之前没有这样用。

### 8.2 “一整首歌”的操作定义
1. 接缝只有一种形态：长融合（至少一个乐句，4 小节起，优先 8–16 小节），上一首的无人声尾段叠在下一首的无人声前奏上，在乐句边界换低音。两首都有鼓且速度差 ≤6% 时对拍，否则只在两边都没有鼓的段落做自然融合。
2. 没有任何效果器事件：不回声、不刹车、不倒带、不滚动、不硬切、不扫频。
3. 人声规则：上一首切走/淡出时不压在任何一句歌词上；下一首在换低音之前只能是伴奏，换完低音再开口；两路人声从不同时唱。
4. 速度与调性在整串层面连续：相邻两首速度差 ≤6%（含 1:2 关系）、调性在五度圈相距 ≤2 步；排歌时按硬约束处理，而不是靠接缝补救。
5. 接不上就换歌，不做差的接缝：某首歌找不到合格的长融合就从这串里拿掉，用备选顶上。
6. 播放时只执行冻结好的计划；来不及执行时退回默认的长渐变融合，仍然不用任何效果。

### 8.3 本次落地
- 规划器 DJ 分支：最短 4 小节；下一首在换低音点之前零人声；对拍变速上限 6%（人声附近 3%）；滤波扫频归入显性效果，默认不用。
- 排歌：电台整串排歌开 `strictChain`，相邻速度差 >6% 扣 4.0、调性相距 ≥3 步扣 0.8，这两类组合几乎不会相邻。
- `PLAN_VERSION` 5：已建好的电台在下次打开时按以上规则重排接缝。

## 9. 2026-10-28 下午：整串最优、AI 读歌、人声分离

- **整串最优排歌**：候选池两两之间先各规划一次接缝（不干跑）得到可行性与分数矩阵；束搜索（宽 48）成链，每步只允许接缝成立的相邻，总分 = 槽位分（口味 / 可混 / 语种 / 能量 / 歌手间隔 / 速度调性硬约束）+ 0.5 × 接缝分 + 读歌连贯分；凑不满 14 首取最长最优链。
- **AI 读歌**（`DjSongReader`）：每首歌一次 LLM 调用（持久缓存 `dj/readings.json`），按歌词理解主题、情绪、能量/情绪值、“唱完哪句之后送出”“从哪句进入”。规划器只在技术可行的出入点里给命中读歌位置的候选加分（+0.45）；主题/情绪连贯进入排歌分。
- **人声分离**（`VocalSeparator`，Open-Unmix umxhq vocals ONNX int8 + onnxruntime-android）：每个接缝把上一首与下一首的重叠窗口各分离一次（Rust 解码窗口 → Kotlin STFT/推理/ISTFT → 16 位 PCM 伴奏文件 `.inst.pcm16`）。只分离真正会换成伴奏的那段：A 从 60% 点前 2s 到结束后 2.5s，B 从开始前 1s 到换低音点后 2s（BiLSTM 需要上下文）；一个接缝两段约 20s ≈ 3.5 MB。渲染时（`splice.rs apply_stem`）上一首在过渡后 40% 换成伴奏（去残留人声/和声），下一首在换低音之前只出伴奏，边界 250ms 交叉。模型不在包里、采样率非 44.1k 或自检不过（伴奏比混音更响/NaN）就按原声渲染。
  - 模型资产：`app/src/main/assets/models/umx_vocals_int8.onnx`（8.7 MB，Open-Unmix UMX-HQ vocals，MIT，Zenodo DOI 10.5281/zenodo.3370489，训练集 MUSDB18-HQ），`quantize_dynamic(QInt8, per_channel=True)`；输入/输出 `(frames,1,2,2049)` 线性幅度，模型外不做缩放。导出脚本、精确 STFT/ISTFT 定义与误差/耗时数据在 `android-native/tools/umx-export/`（README.md）。onnxruntime-android 的 JNI 反向引用 Java 类，`proguard-rules.pro` 必须 `-keep class ai.onnxruntime.** { *; }`。
- 伴奏文件放 `filesDir/dj/stems/<stationId>/`，电台删除后一并清理；Rust 找不到文件时按原声渲染，不让拼接失败。

## 10. 2026-10-28 傍晚：日志复盘——“模型有在工作吗、为什么听不出好在哪”

日志 `pipo-diagnostics-20261028-144753`（0.4.11 (40)）的事实：

- 用户听的那张电台是上一个包建的（冻结计划 `blend-bass-swap`/`echo-out` 4 小节），新管线（接缝矩阵、读歌、分离）当时只跑到第一张 `mood_healing` 的接缝矩阵就被打断重跑，一张都没建完；全天没有一条 `dj_separate`——人声分离一次都没处理过音频。读歌正常（18 首，每首约 1s，主题/情绪/送出句/进入句都合理）。
- 听到的接缝：冻结的 `blend-bass-swap`（干跑就没过，checkPassed=false）在运行期再次被拍相门控否决（置信 0.19、残差 81ms），回退实时规划 → `no-vocal-clash` 又被否决（0.17/117ms）→ `reverb-wash`（0.14/47ms）提交。最终听到的是 5.3 秒混响交叉，和默认无缝切歌没有区别。
- 全天 26 个构建期接缝里只有 1 个用上 `dj-bass-swap`（对拍长融合），因为它 `beatmatch=required`，而用户的歌（华语流行/抒情/R&B）接缝处打击感普遍 0.1–0.2（阈值 0.35），“一侧没鼓则必须对拍的风格不成立”把唯一的长融合全部否决，只剩普通 4 小节风格。

改法（PLAN_VERSION=7）：

- **`dj-long-blend`**：和 `dj-bass-swap` 同一条自动化（长融合 + 低频交换），但 `beatmatch=optional`、8–16 小节、权重 1.1。规划器对 DJ 可选对拍风格：一侧接缝打击感 < 0.35 时这一候选按不对拍规划（不变速、不吸附小节，`Scored.beatSynced=false` → `tempoRatio=null`，运行期也就没有拍相校验）；不对拍的 ≥8 小节长融合只在至少一侧没鼓时成立（两套鼓不叠）。
- **拍相门控只在置信度 ≥0.25 时否决**（去掉 0.12/50ms 弱档）：低置信度 = 没有稳定鼓点可测，残差是噪声；之前那档是为已停用的循环滚动加的。
- **人声分离进入规划**（`Input.stemsAvailable`）：融合风格的句边约束改为“伴奏接管点（过渡 60%）不在句中”“人声回来点（换低音点）不在句中”，中间的人声会被伴奏替掉，不再要求“切断点前零人声 / 换低音前零人声”——这是长融合在有歌词的歌上成立的前提。用到放宽的计划带 `needsStems`；`attachStems` 做不出两侧伴奏时按不分离重新规划那对（`dj_station_stem_fallback`），运行期伴奏文件缺失则不按冻结计划播。
- **构建续跑**：解析完的候选落盘到 `DjStation.tracks`，被中断（Doze 停 Worker / 进程被杀）留 Planned，下次续跑直接从分析开始（分析、读歌各有缓存），不再重新简报、解析。
- 干跑不过时的替代规划用 `Input.allowBeatmatch=false`，保证替代方案真的不对拍（之前替代方案仍可能对拍并带着失败的校验被冻结）。

## 11. 2026-10-28 傍晚：理想效果的定义（用户原话）

> 用户听一首歌，听着听着旋律是连贯的，突然变成了另一首歌或者另一个歌手的声音了——惊艳又顺畅。

落成引擎规则（和 §8 的“一整首歌”并列，是接缝的北极星）：

- **旋律连贯**：长融合（≥8 小节）里两首调性明确不合（Camelot 距离 ≥3，移调也救不回）重罚 0.6；和声/衔接小节/调性评分不变。排歌束搜索已带速度与调性硬约束。
- **换声点 = 换低音点**：有人声分离时，上一首的人声最晚在换低音那一刻交给伴奏（`stemTailT = min(0.6, swapT)`，规划器与构建器同一公式），下一首的人声从换低音那一刻回来；两处都不能压在一句歌词上。换低音点本身锚在下一首的段落/乐句起点（`eventAnchorT` 现在在评分前就算好，句边约束、读歌“从这句进”、“从副歌进”、“下一首开口接上”都按换声点而不是重叠起点判断）。
- **换声接唱 +0.5**：上一首人声停下（或交给伴奏）之后半到四小节内，下一首人声开口——听众先听到旋律接着走，再忽然换了一个人唱。配合已有的“压尾奏开唱”“下一首开口接上”“在段落起点换低音”。
- 不做的事：不把两首歌的人声叠在一起（同时人声 ≤1 小节的硬约束不变），不加效果器。

## 12. 2026-10-28 傍晚第二次复盘：“连续感强了，但还是两条旋律叠着”

日志 `pipo-diagnostics-20261028-154730`：

- 人声分离在跑：47 个窗口（每个 0.3–2s），`2026-10-28_millennium` 13/13 个接缝都有伴奏、0 回退；新建/重排的接缝已是 `dj-bass-swap` / `dj-long-blend` / `dj-vinyl-blend` 8–16 小节，干跑通过。
- 但 **上一首的伴奏从来没进过渲染**：`SpliceCoordinator` 只在“上一首不是拼接条目”时传 outgoing stem，而 Mixtape 里除第一个接缝外上一首永远是拼接条目（R_B）。规划器按“会分离”放宽了句边约束，渲染却还放原声——上一首的人声在接缝里原样存在。修：回归段之后 R_B 与原声逐样本一致，伴奏起点按 `SplicedTransition.itemMsForSource` 换算（窗口落在回归段内才不用）；`st_render_start` 现在记 `outgoingStem/incomingStem/outgoingStemSkipped`。
- 用户听到的 3 个接缝都是重排前的旧 4 小节 `blend-bass-swap`；重排后的第一个 16 小节长融合（Kiss Me → Torn）在日志缺口里，无法确认。
- 根本问题：长融合把两首歌的整套编曲叠 8–16 小节，旋律当然是两条。真 DJ 能长叠是因为电子乐的 intro/outro 只有节奏和垫音；流行歌的钢琴/吉他进行一叠就是两首歌。**改为“换声切换”**：三段 EQ（250Hz / 2.5kHz）重写——换低音点之前下一首只透高频（0.1→0.45，踩镲与空气感），中频（旋律）为 0；换低音那一刻低/中/高一起进；上一首的中高频在换低音后约半到一小节内退到 0.12/0.3，再到 0。叠在一起的只有节奏，任一时刻只有一条旋律，换声点上同时换伴奏和歌手。`dj-bass-swap`、`dj-long-blend`、`dj-vinyl-blend` 同样处理。
- 如果 EQ 近似仍不够（高频里仍带旋律），下一步是加载 Open-Unmix 的 drums 模型做 4 轨分离，让换声点之前只进下一首的鼓。


## 12. 2026-10-28 傍晚：选歌先解决——内置 agent 要是懂歌的 DJ，从“已知能不能接”的歌里挑

**问题（日志复盘）：** 选歌是一次 LLM 调用凭记忆写 44 个歌名，看不到速度、调性、前奏尾奏、鼓点、开口时间；这些数据要等下载整曲分析之后才知道。按主题选出、能分析的 27 首里，348 对过初筛、300 对“能接”，但两张电台 26 个接缝只有 6 个称得上惊艳（≥4 分），11 个是 4 小节普通接法。补歌只按“搜到的歌够不够 18 首”触发。资料库后台每晚补算的分析结果（`TransitionAnalysisWorker`）从没被 Mixtape 用过。

**用户裁决（原话要点）：** 惊艳 = 上一句唱完，下一句换成另一首接着唱，两首伴奏在中间融在一起；人声来得快没关系，能接上就好，但不能在一个连续句的中间；前段接另一首的副歌也很好；中英文不限；最主要是过渡那一段伴奏要处理好。内置 agent 要是很厉害的音乐达人，不只是一句 remix 提示词。效果更好时可以增加处理模型。

**落地：**
- **可混曲库** `DjMixLibrary`（`filesDir/dj/mix_library.json`，进程内单例）：资料库里已有结构分析的歌（只读 Rust 缓存 `audioStructureCached`，不下载，每天最多探 1500 首新歌，没算过的当天不重探）+ 每次构建分析过的歌。每首存摘要：BPM、Camelot、前奏/尾奏小节、头尾鼓点、第一段副歌、时长。
- **简报 = 音乐达人**：系统提示写明接唱 / 主歌接副歌 / 同一套和弦 / 长融合 / 跨语种 / 不靠效果器的手艺与成立条件；按口味排序给 AI 至多 140 行曲库数据（同歌手 ≤4），AI 用 `{"id":"L12"}` 选曲库歌、`{"title","artist"}` 补新歌，另给 `bench`（曲库备选 ≤30）和 `pairs`（最有把握的相邻接法 4–8 对）。
- **排歌质量门**：接缝矩阵分 ≥3.0 才算好接缝，束搜索只让好接缝相邻；只用好接缝排不到 10 首才放宽到 ≥2.0；逐接缝规划时 <2.0 一律不接（换备选或拿掉这首）。中英文不再成块（`languageBlocks=false`）。AI 的 `pairs` 在技术可行时 +0.6。
- **定向补歌** `fillGaps`：串不够 14 首或还有 <3.0 的接缝时，先把 `bench` 放进池子，再把缺口（两边实测数据）交给 AI（`DjSceneBriefer.bridge`）找能放进去的歌；新歌分析、读歌、增量补算接缝后重排，更好才换。日志 `dj_station_gap_fill`。
- **接缝规则（规划器 DJ 分支，仅 Mixtape 传 `stemsAvailable`）**：有人声分离且有歌词时间轴时，上一首可以唱到伴奏接管点（接管点不在句中仍是硬约束），不再按 `DJ_HARD_OUTGOING_VOCAL` 拦、人声扣分 2.0→0.3，有人声的重叠上限 15s→22s；“接唱”：上一首最后一句唱完后一拍到 1.5 小节内下一首开口 +0.9（1.5–4 小节仍是“换声接唱” +0.5）；“主歌接副歌”：从副歌进、且上一首交出人声后 3 小节内本该进它自己的副歌、调性相容 ≥0.6 时 +0.9；读歌“这句之后送出”按人声交出点比。
- **Mixtape 风格**：回声/混响类、靠效果送走人声的（`outroVocal`）、扫频 `filter-high-to-low`、显性效果一律不进（之前 echo-out / reverb-wash / no-vocal-clash 会作为普通风格被选回来）。
- `PLAN_VERSION` 8：已建好的电台下次打开只重排接缝；选歌改动只对新生成（或换一批）生效。

**未验证：** 真机听感、构建耗时（池子 40 首的接缝矩阵约为原来 1.5–2 倍，补歌还会多 1–2 轮分析）、AI 对曲库 ref 的引用准确率。下一步可加的模型：4 轨分离（鼓/贝斯/其它/人声），让过渡段伴奏分层交接（先换鼓、再换贝斯、旋律层叠），这是“伴奏处理好”最直接的增益。

## 13. 2026-10-28 傍晚：4 轨分层交接 + 生成提速

**4 轨（用户：“效果更好可以加处理模型”）：** 在 vocals 之外加 Open-Unmix UMX-HQ 的 drums / bass / other 三个模型（同一套 Zenodo 3370489 权重，MIT，导出方式与 vocals 相同，`tools/umx-export/export_layers.py`，int8 per_channel 各约 8.7 MB）。`VocalSeparator.separateLayers`：四个模型各估一份幅度，按幅度平方占比做软掩码（四层相加 = 原混音），两两并行推理，写出伴奏层（鼓 + 贝斯 + 其它）与和声层（只剩旋律/和声）。
- 新风格 `dj-stem-swap`（`stemLayers: true`，权重 1.3，4–16 小节，可选对拍，锚点 = 下一首段落起点）：上一首从换声点起换成伴奏、换段之后只剩和声层并淡出；下一首换段之前只放和声层（淡入），换段那一拍鼓、贝斯、人声整组回来。任何时刻只有一套鼓、一条贝斯，所以不对拍时两边都有鼓也能做长融合（普通长融合仍不行）。
- 数据：`StemRef.next`（Kotlin）/ `StemArgs.next`（Rust `apply_stem` 逐层叠加，后一层在自己的区间内替代前一层结果），上一首 = 伴奏 [tailT,1] → 和声层 [swapT,1]，下一首 = 和声层 [0,swapT]。规划器 `Input.stemLayersAvailable`（四个模型都在包里）才考虑这种风格，计划恒 `needsStems`，分离失败时按不分离重排那对。
- 存储：每个分层接缝比原来多一份上一首的和声层文件（窗口不变），约为原来的 1.5 倍。

**提速（依据 16:23 日志：`甜度刚好` 一张 14.6 分钟，分离 4.3 分钟里推理每窗口 <1 s，其余是每个窗口都重新下载整首 QQ 歌——QQ CDN 单连接约 200 KB/s、一首 15 s；接缝矩阵约 5–6 分钟）：**
- `StationAudioPrefetcher`：分析前把候选曲并发 4 路整曲灌进 Media3 播放缓存（唯一的整曲存储，最终播放也读它）；分析、干跑、分离解码窗口都按同一个 cache key 读本地。曲库里选中的歌、续建/重排的落盘曲目先 `DjStationResolver.playableTrack` 解析地址 + 版本化缓存 key。补歌、重排同样先缓存。
- 接缝矩阵按核数并行（最多 6 路，`TransitionPlanner` 无共享可变状态），Mixtape 风格减少后每对也更快。
- 读歌 4 路并发。
- `dj_station_stage`：brief / resolve / prefetch / analyze / read / seams / gapFill / boundaries / stems 各阶段耗时与累计，下次日志直接看瓶颈；`dj_station_prefetch` 记缓存曲数、下载字节与耗时。
- `PLAN_VERSION` 9：已建好的电台下次打开重排接缝（会先缓存再分离，分层接缝做 4 轨）。

**未验证：** 真机分离耗时与内存（4 轨一个 20 s 窗口约 80–100 MB 峰值）、分层交接听感、整张生成时长。还可做：夜间充电 + Wi‑Fi 时预生成（打开就有）。

## 14. 2026-10-28 傍晚：能量与情绪衔接、不跳进歌的中间（用户两条真机反馈）

**反馈与日志：**
- 「梦龙直接过渡到 Ariana，上一秒高亢、突然平淡」：Imagine Dragons《Wrecked》→ Ariana《hate that i made you love me》，播放时现场规划（不是冻结接缝），用了回声送出，在《Wrecked》2:30、离结尾 66 s、最后一遍副歌之前切走，接进 Ariana 0:02 的安静开头。
- 「We Don't Talk Anymore 突然跳到 Lust for Life，快歌跳到快歌中间，情绪和听感全接不上」：冻结接缝 `dj-vinyl-blend`，评分 4.28（和声贴合 + 人声分离 + 接唱 + 副歌唱完送出 + 节拍对齐），但入点在 Lust For Life 的 0:59——跳过了前奏和整段主歌，从中间一句接进去。上一轮加的“接唱”加分让“下一首中间任意一句”变得更有吸引力，而跳过人声每 10 s 只扣 0.08。
- 共同根因：规划器只量技术对齐（和声、拍子、句边），不量听众感知的“在歌里的位置”和能量/情绪走向；响度连贯每 dB 只扣 0.04，排歌能量权重也很小。

**规则（DJ 档，Mixtape 构建与播放现场规划都用；默认无缝切歌不变）：**
- **能量衔接** `TransitionPlanner`：接缝一侧的能量 = 这几小节在本曲的相对强度（比本曲 80 分位响度低 12 dB 以上记 0）与整曲能量 `TrackEnergy.song`（母带响度、频谱重心、速度）各半。上一首取过渡开始（被切断的风格取切断前）前后 2 小节，下一首取过渡结束（或切断后出声）后 4 小节。掉 > 0.35 或冲 > 0.45 的出入点组合不成立；容差 0.12 外按掉 ×3.0、冲 ×2.0 扣分；±0.06 内 +0.2「能量衔接」。日志字段 `djEnergyStep`。
- **不跳进下一首的中间**：下一首入点跳过的、听得见的人声（分离时换声点之前的人声也算）超过 4 s 就不成立；**不在上一首副歌没唱完时切走**：交出人声之后还有副歌（没有副歌信息时跳过人声 >15 s）就不成立。唯一例外是「主歌接副歌」（上一首几小节内本该进自己的副歌、下一首从副歌开口、调性相容 ≥0.6）。“副歌唱完后接下一首副歌”也不再允许。
- **排歌情绪/能量**：相邻整曲能量差 > 0.15 起按每 0.15 扣 1.5（`DjSetPlanner.chainPenalty`）；AI 读歌的能量或悲喜差两档以上每多一档扣 0.8（`DjSongReading.moodGap`）。
- **播放时只用自然接法**：Mixtape 会话里冻结计划是效果类风格（回声送出、混响冲刷、扫频、显性效果）就不执行，现场规划也只在 `TransitionStyle.naturalForMixtape` 的风格里找。
- `PLAN_VERSION` 10：已建好的电台下次打开按新规则重排接缝（接不上的歌会被拿掉）；排歌顺序的改动对新生成/换一批生效。

**未验证：** 真机听感；阈值（0.35/0.45/4 s/15 s）是按两条反馈定的，可能让一些电台变短，需要看 `dj_station_seams` 的 good 数与成串长度再调。

## 15. 2026-10-28 傍晚：夜间预生成（打开就有）

- `DjStationNightlyWorker`（`DjStationScheduler.kt`）：每天本地 3 点之后、**充电 + 不计费网络 + 电量不低**时执行 `DjStationScheduler.runNightly` → 与白天首次打开同一条 `runToday(reason = "nightly")`（建今天的几个场景、重排旧版本接缝、清理旧电台）。跑完用 `APPEND_OR_REPLACE` 把下一夜接在自己后面；前台 `onAppForeground` 每次用 `KEEP` 确保任务链在排着。
- 被系统停掉（单次执行上限、拔电、断 Wi‑Fi）时 WorkManager 会在条件满足后再跑同一个任务，构建从落盘的候选续跑；只有正常跑完才排下一夜，不会叠出多条链。
- 最近 48 小时没打开过 App 就跳过当夜（`dj_station_nightly_skipped reason=inactive`），不为不听的日子花 AI 调用和电；仍会排下一夜。
- 白天首次打开的触发不变：夜里没赶上（没充电/没连 Wi‑Fi）就照旧在首次打开时生成。页面文案改成“每天夜里充电并连着 Wi‑Fi 时自动编排，早上打开就能听”。
- 日志：`dj_station_nightly_scheduled`（delayMin）/ `_started` / `_finished`（ready、elapsedMs）/ `_skipped` / `_failed`。

**未验证：** 真机夜间是否按时触发（厂商省电策略可能推迟 WorkManager）、整晚生成 5 张的耗时与发热。

## 16. 2026-10-28 夜：选曲排曲接入 AI 判断——接缝评审、故事排序、修复回路、听众反馈、和弦数据卡

**依据：** 用户评审结论“音频处理够了，agent 不懂这几首合不合、接起来惊不惊艳、用户会不会喜欢”；参考 DJustify（arXiv 2610.33434，reason–propose–verify–repair：LLM 在带锚点和歌词的 cue card 上提案，确定性 checker 返回可执行修复，set 层按歌词与 valence/arousal 排故事弧；实证切点选择是主要增益、checker 只提可靠性、Story 版故事连贯 +1.9 分且过渡不掉）。我们的分工与论文相反处：规划器枚举可行出入点比模型准，所以保持“规划器出候选、模型在候选里选和评”，不让模型直接定切点。用户裁决：P1–P5 全做；云端模型比论文的 35B 量化模型强，但强在判断不在听，关键是把“一对歌怎么接”摆到它面前。

**P1 接缝评审** `DjSeamReview.kt`（`DjSeamCard` / `DjSeamReviewer` / `DjSeamReviewStore`）：
- 位置：接缝矩阵之后、成链之前（补歌后对新歌增量再评）。每首歌出边里矩阵分 ≥3.0 的前 4 条送审（好接缝不足 2 条时补到 2 条 ≥2.0）；40 首池子约 100–160 对，每次调用 16 张卡、4 路并发。
- 接缝卡：规划器计划的实际交接句（上一首人声交出点 `Plan.outgoingVocalEndMs` 之前最后一整句、下一首换声点 `Plan.incomingVocalStartMs` 之后第一句，各带上下文行，行号 a/b 全曲序号）、手法、小节数、调性相容、能量台阶、规划分、两首的读歌摘要与交出/进入段和弦。
- 输出：惊艳度 wow 1–5、avoid、理由、可选修复（改在 a 行号之后送出 / 从 b 行号进）。排歌：avoid 的边直接不用；wow 进相邻分 5→+2.0、4→+1.2、3→+0.3、2→−0.8、1→−2.0（与接缝分 0.5×≤4 同量级）。
- 修复：按建议位置重算那一对（`Input.preferredCueWeight`=3.0 强力偏向，仍受全部硬约束），可行、≥2.0 分、交接句真的挪到建议句才替换矩阵计划并记 `cuePrefs`，逐接缝规划时同样偏向。缓存 `dj/seam_reviews.json` 按 pairKey + 交接句行号（cueKey），交接句变了才重评。
- 冻结计划 `DjBoundaryPlan.wow / reviewReason` 持久化，播出后的去留对着它看就是评审准确率。

**P2 故事排序** `DjStoryArranger.kt`：补歌完成后，候选歌（读歌摘要）+ 可用边（矩阵分 ≥ 本轮下限、评审未 avoid；每首最多 6 条出边）交给 AI 排开场→铺垫→高潮→收束，输出顺序、每幕、高潮接缝、一句话故事。校验相邻必须是可用边，违约最多修 1 轮；采用条件：全部合法、长度 ≥ 束搜索链 −1、`DjSetPlanner.scoreChain` 总分 ≥ 束搜索分 − max(3.0, 10%)。否则保留束搜索结果。

**P3 修复回路语义化** `TransitionPlanner.Input.rejections`：规划器每个否决按原因计数（window / exit_lead / outgoing_vocal / outgoing_line_cut / outgoing_tail_vocal / incoming_line_cut / incoming_vocal_early / vocal_overlap_long / concurrent_vocals / no_drums / both_drums / loop_vocal / roll_vocal / too_short / incoming_mid_song / chorus_unfinished / energy_drop / energy_rise），`DjSeamRejections` 译成中文。补歌缺口文案带“目前只能怎么接 + 更好的接法被否决主要因为…”，补歌提示词要求针对原因找歌；AI 补歌轮最多 2 轮（bench 轮不计），一轮没改善就停。

**P4 听众反馈闭环** `DjSeamFeedback.kt`（`PipoGraph.djSeamFeedback`，`dj/seam_feedback.json`）：
- 拼接路径：`SpliceCoordinator` 在 `st_auto_advance`（接缝真的播出）后记下该拼接条目，离开时 AUTO=kept、SEEK 且 ≤ 过渡时长+20s=skipped（换队列不算）→ `onSeamOutcome`；实时路径：`SmartAutoMixer.settleStyleFeedback` 同口径。只在电台会话（`DjMode.current().stationId`）里记，带 pairKey、手法、风格、该接缝的 wow。
- 用途：排歌相邻分 += 1.5 × 这对歌口碑（−1..0.5）+ 手法口碑（−0.5..0.3）；简报、补歌、评审、故事排序的提示词都带最近 30 天的“很快跳过了《A》→《B》（接唱）/ 听完了…”当口味证据。权重校准等数据够了再做。

**P5 数据卡增强** `DjChords.kt` + `DjMixEntry`：
- 每首歌从逐小节 chroma 推前奏（开口前 8 小节）/ 尾奏（最后一句后 8 小节）/ 第一段副歌 8 小节的和弦进行：24 三和弦模板匹配 → 相对调级数（小调按关系大调，Am–F–C–G=6415），两小节一换压成一小节、重复两遍只留一遍。`DjMixEntry.chordMatch`（相同 1.0 / 同循环不同起点 0.85 / 逐小节比例）≥0.75 排歌 +0.4“同和弦”。曲库 VERSION 2，旧库从 Rust 缓存整体重建（只读缓存不下载）。
- 数据行新增“和弦 前奏/尾奏/副歌”和“主题·情绪·燃x/喜y·「hook 句」”（读歌新增 `hook`，不升版本、旧读歌为空）。简报提示词改为“同一套和弦直接比字段，不要凭记忆”。

**日志（真机测试后分析准确率用，全部 `area=dj`）：**
- `dj_seam_review_item`：每条评审一行——歌对、手法、交接句原文（exitLine/entryLine）、规划分、wow、avoid、理由、修复、status（fresh/cached/missing）。
- `dj_seam_review`（批次统计）、`dj_seam_repair`（修复是否被规划器接受、前后分数）、`dj_station_review`（送审/卡片/缓存/无歌词/avoid/4–5 分/修复数/耗时）。
- `dj_station_boundary` 新增 titles、move、wow、reviewReason、cueRepaired、实际交接点毫秒与交接句原文。
- `dj_seam_outcome`：播出后 kept/skipped + listenedMs + 该接缝的 wow + titles——评审准确率 = wow 高的被听完、wow 低的被跳过的比例。
- `dj_track_chords`：每首分析过的歌的前奏/尾奏/副歌和弦进行，对着已知歌曲核对。
- `dj_station_seams` 新增 rejections（本轮所有歌对否决原因 top6），`dj_story_arrange` / `dj_story_violations` / `dj_station_story`（是否采用、两种排法分数、幕、高潮、最终顺序）、`dj_station_stage` 新增 review / story 阶段耗时。

**未验证：** 全部只做了 `compileDebugKotlin` 级别检查，未真机。待看：评审调用耗时与成本（估计每张电台 8–12 次 + 故事 1–2 次）、AI 对 a/b 行号的引用准确率、修复被规划器接受的比例、故事排序被采用的比例、和弦推断在华语流行歌上的准确率、skipped 阈值（过渡时长 + 20 s）是否把“不喜欢下一首歌”误记成“不喜欢接缝”。`PLAN_VERSION` 未升：评审/排序只影响新生成的电台，已建好的电台不重排。

### 16.1 2026-10-28 18:32 真机日志复盘（`pipo-diagnostics-20261028-183251-228`，新包 0.4.11 (40) 第一张 `2026-10-28_b1_ai_1`）与修法

**日志事实：**
- 评审生效：97 条（94 新评、3 缓存），wow 4–5 共 53 条，8 条不该接（全是情绪对撞 + 一条“下一首开口是录音室名单”）；告白气球作下一首有 5 条被判不该接，整首被挤出串。冻结 13 个接缝里评过的 7 个均分 4.1，**6 个没评过**（束搜索选的边不在每首歌送审的前 4 条里）。模型 0 条修复建议。评审阶段 8.4 s、故事 3.7 s，整站到冻结 105 s。
- 故事排序没生效：两轮都排出不可用相邻（5 处、3 处，其中一处两轮坚持），`dj_station_story accepted=false`，最终顺序是束搜索的；情绪一致但没有起落。
- 和弦推断几乎全空：27 首副歌全 null、前奏只有 2 首——24 模板 + 50% 能量门槛在混音上认不出。
- **“交接处还是两个声音”**：对时间是第一个接缝 慢冷→知足（`dj-stem-swap` 8 小节 13.7 s，18:32:38 播出，18:32:51 导出）。两侧伴奏轨都在（`outgoingStem/incomingStem=true`）。分离占比：慢冷窗口人声 0.02 / 和声层 0.99，知足换声前窗口人声 0.12 / 和声层 0.96——两首都是没鼓没贝斯的钢琴弦乐歌，“和声层”就是整首编曲；`dj-stem-swap` 原来没有 EQ 自动化，下一首和声层在换声前就升到满音量、上一首和声层换声后还要 4 小节才淡完，于是两套编曲叠了约 8 小节；加上知足换声前已经在唱（规划器因“有分离”放宽），和声层里的人声残留听成另一把声音。

**修法（PLAN_VERSION 11）：**
- 故事排序改为**引导束搜索**：模型给的相邻 +1.2、高潮接缝 +0.8、幕按开场→铺垫→高潮→收束推进 ±0.3 进相邻分，合法性由束搜索保证；引导链的好接缝数、长度不比原链差超过一首才采用。首轮提示词就给 `allowedNext` 邻接表；带违约的结果也用于引导；模型结果按 ref 映射缓存（`BuildState.story`），补评后重排不再请模型。日志 `dj_station_story` 带 storyAdjacencyKept / climaxKept / 违约歌名 / 两种顺序。
- 成链后**补评串上的接缝**（`reviewSeams(onlyPairs)`，一次调用十来张卡），出现不该接或 ≤2 分就带新评审重排，最多 2 轮（`dj_station_chain_review`）。送审每首前 6 条、整站上限 200 张。
- 和弦推断改为**调内七和弦**模板（关系大调 I–vii°），三和弦音能量占比 ≥30%、比第二名高 6%，最多一半小节认不出。
- 分层交接改为**任一时刻只有一条旋律**：`dj-stem-swap` 加入与长融合相同的三段 EQ（换声前下一首中频 0、高频 0.1→0.45；换声那一刻低/中/高一起进），上一首换声后中高频 0.56 退到 0.12/0.3、增益到 0.58 归零（8 小节约 0.6 小节）；规划器：**换声前不允许下一首有人声，不因分离放宽**（`incoming_vocal_early`）；两边都没鼓的分层交接最长 4 小节（`DJ_STEM_NO_DRUMS_MAX_BARS`）。已建电台下次打开重排接缝；风格 EQ 对旧冻结计划在播放时直接生效。

**未验证：** 真机听感；引导后故事相邻保留比例；补评轮数与耗时；和弦推断准确率（看 `dj_track_chords`）；是否因换声前人声约束变严而让接缝变少、电台变短（看 `dj_station_seams.rejections` 里 `incoming_vocal_early` 的占比与 good 数）。

### 16.2 2026-10-28 22:35 真机日志复盘（`pipo-diagnostics-20261028-223512-755`）与长期修法

- 现象（用户原话）：“顺了很多，切了歌之后好像开头重复播放了一段，不是很稳定”。
- 事实：拼接渲染的三次接缝（慢冷→知足 ×2、知足→外面的世界）都正常 gapless 续播，`dj_seam_outcome` 两条 kept。出问题的两次（22:32:57、22:35:05）都是双播放器实时兜底：试听时把进度拖到切点前 4–10 秒或切点之后，低于 `RENDER_MIN_LEAD_MS`（当时 12 s）渲染不启动。兜底里主播放器在静音对齐阶段（每 33 ms 微调一次速度）抛 `ArrayIndexOutOfBoundsException`：按 R8 mapping 反混淆落在 Media3 1.5.1 `Sonic.copyToOutput`，`queueEndOfStream` 在 speed<1 时把 `outputFrameCount` 夹成负数（本例 −217），两次进入对齐两次都崩；崩后 `cancel("main-error")` 重拉主播放器并与辅播放器交叉，B 开头约 100 ms 错位叠播，就是“重复了一段”。另外 `OUTGOING_END_GUARD_MS`（1.2 s）在 3 s 淡变里让 A 在进度 0.6 处被硬切，B 之后停在六成音量等对齐。
- 修法（用户裁决走长期方案）：
  - Media3 1.5.1 → 1.11.1：新版 `Sonic.queueEndOfStream` 已 `max(expected, 0)`（反编译 1.11.1 AAR 核对），负帧数不再出现；Kotlin/Compose 插件 2.0.21 → 2.2.21（Media3 1.11 带 kotlin-stdlib 2.2 元数据，2.0 编译器拒绝）。AGP 8.7.3 不动。
  - 交权后辅播放器按淡变剩余时间继续升到满（`HANDOFF_AUX_RAMP_MIN/MAX_MS` 200–1500 ms），最终 180 ms 淡出从它的实际音量起，不跳回满音量。
  - `RENDER_MIN_LEAD_MS` 12 s → 6 s（渲染实测约 0.5 s，提交门槛仍 4 s）；拼接提交时实时过渡只要还没让 B 出声（armed / 辅播放器准备中）就让位：`SpliceCoordinator.onCommitting` → `SmartAutoMixer.yieldToSplice`，取消原因 `splice-committed` 不计指标和重试；B 已出声（`CrossfadeController.isAudible`）才拦住提交。
  - 新日志 `realtime_crossfade_handoff_start`：原因、淡变进度、A/B 位置、目标落点、学习到的 seek 滞后、辅播放器音量与续升时长。
- 未做：交接对齐仍是静音侧变速微调（引擎修好后保留）；新包若再出现 `main-error`，下一步改成只 seek 对齐。
- 导出日志建议：电台建完立刻导出，否则 `dj_station_story` / `dj_station_chain_review` / `dj_track_chords` 会落在被裁掉的区间。

### 16.3 2026-10-29 11:14 真机日志复盘与“音色不变”裁决（`pipo-diagnostics-20261029-111419-991`）

- 新包（Media3 1.11.1）首个真机日志：无崩溃、无 `player_error`。11:10:30 低潮期→Young And Beautiful 走了实时兜底（渲染证据被导出裁剪掉，起因未知），静音侧变速对齐 2 次 reseek（-501 → -257 ms）后 55 ms 内交权成功，没有再出现 Sonic 负帧数崩溃；11:14:04 Young And Beautiful→Afterglow 的 `blend-bass-swap` 拼接 gapless 续播，无缓冲、不重建 AudioTrack。
- 电台侧：`2026-10-29_taste` 是 08:06–08:55 断网期间建成的——评审 0 次、故事 0 次、串评审 0 次、分离 0 条（`dj_separate_skipped decode×33`，9 个接缝回退），boundaries 阶段卡了 49 分钟；之后网络恢复也没有增量补评/补分离，用户当天听的就是这张“纯规划器”电台（接缝 wow 全 null）。`mood_chill`/`ai_1` 正常（评审 123–189 张、故事引导、链评审 1 轮修复）。故事相邻保留 2–5/13、高潮 0–1/2：引导分 1.2 相对接缝分偏弱。`dj_track_chords` camelot 空 2/40、7/39。
- 导出裁剪：每个日志块只保留末尾 117 KB（820 KB ÷ 7 块），当前块只剩 4 分钟；`network_capabilities`×431、`source_resolve`×434、`dj_seam_review_item`×351 占了大头。顶部“seamless transitions (recent 20)”只收 queue_commit/transition_prepare_report/transition_summary，不含 `st_*`/`realtime_crossfade_*`/`dj_seam_outcome`。
- **用户裁决（最高优先）：“旋律可以为了融合来改，但是音色不能改。”** 排查到的改音色环节与修法：
  1. 移调（`移调和声`，B ±1/±2 半音并在回归段滑回）用 Signalsmith `setTransposeFactor` 但没开共振峰补偿→频谱包络跟着音高移，歌手像换了人。现在 `stretch.rs` 固定 `set_formant_factor(1.0, compensatePitch=true)` + 8 kHz 调性上限：音高按计划移、包络留在原位。不调 `set_formant_base`（0.1.3 Rust 封装把它接错到 `setFormantSemitones`，会清掉补偿标志）。
  2. 唱机式“音高跟速度走”（`dj-vinyl-blend` `incomingKeyLock:false`）停用：`splice.rs` 永远锁调，风格 JSON 同步改 true；任何移调一律走 Signalsmith（原 WSOLA+重采样变调路径不再调用）。
  3. 效果链扫进人声频段：`blend-bass-swap` 下一首高通 1200→250 Hz、上一首低通→400 Hz、`dj-filter-sweep`/`dj-loop-bed` 的 600–900 Hz 高通、回声/混响送出都会改人声音色。新增“音色保护”：规划器 `TransitionPlanner.vocalGuard` 按歌词/人声特征算出上一首人声最后可闻、下一首人声最早可闻的源时刻（两头各留 400 ms；分离伴奏替代的那段按无人声），Kotlin 经 `SpliceCoordinator.Offer` → Rust `SpliceArgs.outgoing_vocal_until_ms / incoming_vocal_from_ms`，`render::apply_deck` 在人声可闻权重下把高通最多掐到 100 Hz（只去低音）、低通回直通、谐振回 Butterworth、干声回满、回声/混响不送、EQ 回中性，权重 250 ms 平滑；实时兜底 `CrossfadeController.applyStyleFx` 同一规则。只作用于 DJ/Mixtape（非 DJ 不传边界，默认无缝不动）。
  4. 保留：对拍变速（锁调，Signalsmith 保共振峰）、分离伴奏替代、换声接唱——都不改歌手音色。
- 未验证：真机听感（移调后嗓音是否还是同一个人、换低音是否还够明显）；100 Hz 高通是否足以避免低音打架；非歌词人声检测（barVocal）对无歌词歌的边界准确度。

### 16.4 2026-10-29 中午：诊断导出规则调整（接缝事件不再被裁掉）

针对 16.3 里“渲染证据被导出裁剪掉、起因未知”的问题，改 `DiagnosticsLogStore.snapshotText`（分享导出 820 KB，设置页预览 360 KB 同规则）与 `StabilityDiagnostics` 的记录点。只做了 `compileReleaseKotlin`，没有打包、没跑 App。

- **预算分配**：`diagnostics-current.ndjson`（正在写的会话）至少拿总预算的一半（820 KB 导出里是 410 KB）；顶部接缝节的实际占用和当前块用不满的部分一起从历史块里扣，历史块平分剩余、每块不低于 48 KB。之前按块数平分，7 块时当前块只剩 117 KB。另外 `... trimmed N bytes ...` 这行原来打印的是**保留**字节数（所以 16.3 那份每块都显示 117142），现在打印真正裁掉的字节数并附保留字节数。
- **顶部“seam key events”节**（替代原 “seamless transitions (recent 20)”）：从所有块（含当前块）尾部 220 KB 里筛，按 `ts` 排序、每行截到 400 字符、总量上限 60 KB、从最新往回收，表头给出行数和 pairKey 去重后的接缝数。关键事件按代码里实际事件名核对：`automix/st_*`（`SpliceCoordinator`：`st_render_start / st_render_ready / st_render_failed`、`st_commit / st_commit_skipped / st_uncommit`、`st_auto_advance`、`st_retired`、`st_swap_back`、`st_render_discarded`、`st_late_queue_change`；代码里没有 `st_render_fail`，实际名是 `st_render_failed`）、`automix/realtime_crossfade_*`（`CrossfadeController` 全部 11 个）、`automix/smart_transition_*`（planned / plan_failed / render_requested / render_error）、`automix/cancel`、`automix/committed_transition_downgraded`、`dj/dj_seam_outcome`、任意 area 的 `player_error`（现有 `playback` 与 `playback_service` 两处）、原有的 `queue_commit` / `transition_prepare_report` / `transition_summary` / `stale_transition_cancel`。`arm_diag`、`features_ready`、`structure_ready` 不算。每行先输出 pairKey / style / renderId / reason / mode / spliceMode / success / outcome / renderReady / renderCandidate / checkPassed… 这些决定走向的字段，再按字母序输出其余字段，`reasons` / `message` / `cause` / `stack` 放最后，截断时先丢。
- **`stability/network_capabilities` 降噪**：只在字段集合相对上一条记录变化时写；`upKbps` / `downKbps` 不计入比较，只有相对上一条记录变化 ≥4 倍才算变化（这份日志里是 63276/80491 ↔ 86354/86205 两组估计值在同一毫秒内来回抖）。被吞掉的重复在下次状态变化或 `network_lost` 时合并为一条带 `repeats`（吞掉的条数）/ `spanMs` 的同名记录，字段取最后一次回调的值。`dj_seam_review_item`、`lyrics/source_resolve` 不动。
- **对照 `pipo-diagnostics-20261029-111419-991`（旧规则导出，每块只剩 117 KB 尾部）**：把这份导出里的事件按新规则重筛，顶部一节能收 56 行 / 8 对接缝（约 18.5 KB，远低于 60 KB 上限），含 `smart_transition_planned`×20、`st_render_start`×7、`st_render_ready`×6、`st_commit`×6、`st_auto_advance`×5、`st_retired`×3、`dj_seam_outcome`×4、`cancel`×1，以及 11:10:24–11:10:30 兜底的 `realtime_crossfade_handoff_reseek`×2 + `realtime_crossfade_takeover` + `transition_summary`；旧规则只收到 3 行。56 行里 26 行原文超过 400 字符，截掉的是字母序靠后的次要字段和 `reasons` 长文本。当前块预算 117 KB → 410 KB；按这份导出里当前块的写入速率（4 分钟 117 KB）至少覆盖导出前 14 分钟，11:10:30 那次兜底之前约 1 分钟内的 `st_render_*` / `smart_transition_planned` / `realtime_crossfade_handoff_start` 都在范围内，顶部接缝节再从尾部 220 KB 里兜一层。这些行不在旧导出里，所以只能说“会保留”，看不到具体内容。`network_capabilities` 431 条按新规则重放只剩 55 条（31 条状态变化 + 24 条合并行）。
- 未验证：实际保留比例和 `repeats` 合并行的可读性要看下一份新包导出。

### 16.5 2026-10-29 下午：降级构建的标记与补齐、boundaries 阶段断网不再空等

来源：§16.3 的 `2026-10-29_taste`——08:06–08:55 断网期间建成，评审 0 次、故事 0 次、串评审 0 次、`dj_separate_skipped decode×33`、9 个接缝回退、boundaries 阶段 2,925,341 ms；之后 09:58 的运行建了别的电台也没回头补这张，用户当天听的就是这张接缝 `wow` 全 null 的“纯规划器”电台。

- **49 分钟在等什么**：`planBoundaries` 对每个候选接缝干跑一次（`dryRun` → `repository.audioRenderSplice`）。干跑先经 `RustBridgeRepository.withAnalysisAudio` → `MediaCacheAudioFiles.acquire`（每个 deck 45 s 上限）把整曲从 Media3 缓存导出，缓存不全的区段向网络取；没网时每个 deck 都等满 45 s，两个 deck ≈ 90 s，正好等于 Builder 自己的 `DRY_RUN_TIMEOUT_MS`。`check == null` 一直被当“未知”照常冻结、接着试下一对，于是一对对地等下去：2,925,341 ms ÷ 90 s ≈ 32.5 次干跑。原注释“缓存里真没有、网络也没有时 Rust 会很快失败”不成立——Rust 侧 `ensure_audio_file` 根本没被问到，卡在 Kotlin 的缓存导出。
- **修法（`DjStationBuilder`）**
  1. boundaries 阶段入口与 analyze 阶段一样过 `unmetered()` 门：没网 / 不该用流量就 `defer()`（Planned，“等待网络连接后继续校验衔接”），由调度器在合适的网络下续跑；续跑从落盘候选起，分析、读歌、评审都有缓存。
  2. 干跑返回 null 时看 `hasInternet()`：没网立刻 `Planned(deferred = "offline")` 交回 `build()` 推迟，不再试下一对；有网但连续 2 次等够 60 s 没结果（`DRY_RUN_STALL_MS` / `DRY_RUN_MAX_STALLS`，CDN 或分析队列卡住）就熔断：这次构建不再干跑，剩下的接缝按未校验冻结、记降级 `boundaries`（`dj_station_dry_run_tripped`），补齐时再校验。
  3. 所有 `defer()` 记 `dj_station_deferred`（station、stage = start / brief / analyze / boundaries / offline、hasInternet、unmetered），日志里能看到一张电台在哪一步被推迟。
- **降级标记**：`DjStation.degraded: Set<String>` + `repairAttempts: Int`，随 `stations.json` 持久化；冻结时写入并记 `dj_station_degraded`（station、source = build / replan / repair、stages、reasons = `stage=network|ai|decode|dry_run_stalled`），`dj_station_built` 也带 `degraded` 字段。判定（都在 `DjStationBuilder.BuildState` 里按这次运行统计）：
  - `read`：有歌词可读的歌（`DjSongReader.readable`，主唱行 ≥ 4）里没读成（请求失败 / 超时 / 解析失败）的 ≥ 读成的，且至少 1 首；没歌词的歌不算。
  - `review` / `chainReview`：有接缝要评但没网（原来 `reviewSeams` 静默返回空）；或送审的卡一半以上没拿到结果（AI 不可达 / 解析失败）。全池评审、补歌增量、补齐时补评记 `review`，成链后补评串上接缝记 `chainReview`（`reviewSeams(stage =)`）。
  - `story`：没网跳过，或 `DjStoryArranger.arrange` 第一轮就没有可解析结果；排出来被束搜索否决不算。
  - `boundaries`：干跑熔断（见上）。
  - `stems`：分离窗口解码失败 ≥ 1 次（`dj_separate_skipped reason=decode`）且因此有接缝回退（`fallbacks > 0`）或整站 `withStems = 0`；没模型、超预算不算。`dj_station_stems` 多一个 `decodeFailures`。
  - 没歌词（卡片 `noLyrics`）、模型给了结果但被规则否决，都不算降级：那是正常结果，不是没做成。
- **补齐（`DjStationBuilder.repair`）**：曲目与分析结果复用，只按缺失阶段重做，全程保持 Ready、随时可播，最后一次 `update` 原子换入新曲序 / 接缝。
  - 缺 `read` / `review` / `story` / `chainReview` 任一（`AI_STAGES`）：`prefetch` + 补分析 → `readSongs`（有缓存不重读）→ 只对串上这十几首算 `seamMatrix` → `reviewSeams(onlyPairs = 现有相邻)` → `arrangeStory` 故事引导重排 → `reviewChain`（串评审最多 2 轮；从 `build()` 抽出来与首次构建共用）→ `planBoundaries` → `attachStems`。候选池只有串上的歌，评审否决的边不再相邻，串可能短一两首；不足 6 首保留原顺序。
  - 只缺 `boundaries` / `stems`（`REPLAN_STAGES`）：只重做 `planBoundaries` + `attachStems`，与 `replan` 相同。
  - 做成的阶段从标记去掉、这次又没做成的保留，`repairAttempts + 1`，记 `dj_station_repaired`（missing / remaining / attempt / accepted / reordered / reviewed / withStems / checked / elapsedMs）。排出来不足 6 首保留原计划（计次）；中途没网 `dj_station_repair_deferred`（标记、次数都不动）；异常 `dj_station_repair_failed`（计次）。
  - `replan` 按同一规则刷新 `boundaries` / `stems` 两项标记（读歌 / 评审 / 故事的标记原样带着）；中途没网保留原计划、版本不动。
- **什么时候补（`DjStationScheduler`）**
  - `onAppForeground`：今天已建完也不再提前 return，只要还有可补的电台（今天 Ready、`degraded` 非空、`repairAttempts < MAX_REPAIRS_PER_DAY = 2`）就 `start()`。
  - `runToday` 末尾、replan 之后：网络允许（`networkAllows`）且 AI 配着（run 开头已查 `aiAvailable()`）时逐张 `builder.repair`。这次运行里刚建成、之后又没有一张 AI 判断齐全的电台建成的（AI 多半还没恢复）先不试；循环后仍有可补的，排 `dj-station-repair` Worker（30 分钟后、不计费网络、电量不低，KEEP，`reason = repair` 重走 `runToday`）。每张每天最多 2 次，用完就留着标记不再试。`dj_station_run_finished` 多一个 `degraded` 计数。
  - 对照 10-29：若当时就有这套逻辑，08:06 的构建在 boundaries 入口因没网推迟、09:58 的 worker 续跑在有网时做完整条链；退一步即便建成了带标记的 taste，09:58 那次运行建完别的电台后也会在末尾对它 `repair`（不是本次运行建成的，直接补）。
- **未做 / 未验证**：只做了 `./gradlew :app:compileReleaseKotlin`（通过），没有打包、没跑 App，补齐链路与熔断时序未在真机验证。补齐时 `attachStems` 仍按序号覆盖同一目录下的伴奏文件（与 `replan` 一样），若用户恰好在放这张电台的某个接缝，有小概率读到正在写的文件。`hasInternet()` 为 true 但完全不通（门户 Wi‑Fi）的情况靠干跑熔断兜底（最多多等 2 × 90 s），评审 / 故事按 AI 请求失败记降级。UI 不显示降级标记（卡片不变），只在诊断日志可见。
- **2026-10-29 用户裁决补充（“都让 AI 排歌了，还有降级的情况，很不好”）**：AI 阶段（`read` / `review` / `story` / `chainReview`）任何一步没做成的电台**不上架**——`build()` 在串评审之后、接缝校验之前检查 `state.degraded`，缺 AI 阶段就记 `dj_station_degraded(source=build)` 并 `defer(stage="ai:<缺失阶段>")`，电台留在 Planned（卡片显示“等待网络恢复后由 AI 评审排歌”），调度器 `enqueueWorker` 在网络允许时续跑（读歌 / 评审 / 故事都有缓存，只补缺的几步），不再先花几分钟做干跑和分离。只有接缝校验（`boundaries`）和人声分离（`stems`）仍允许带降级标记发布并由 `repair` 回头补。`repair` / `replan` 路径不变，仍用于处理已存在的带标记电台（如 10-29 的 taste）。未验证：真机上断网建台是否按预期停在“等待网络恢复”并在联网后完成。

### 16.6 2026-10-30：AI 用量——不再每次进入 App 就重跑、能复用的不再问第二遍

**用户反馈：**“每次重新进入 App 好像都会重新发起 Mixtape 请求，AI 消耗非常快；原本每天只需要五次自动调用，不要每次进去就获取。”

**根因（代码走读）：**
1. `DjStationScheduler.onAppForeground` 只用进程内的 `attemptedDay` 挡重复；进程被杀后再进就重新判断——只要今天还有没建完（Planned，含 §16.5 的“AI 阶段没完成不上架”推迟）或待补齐（degraded）的电台，每次进入都 `runToday`。
2. 每次 `runToday` 都 `briefer.seeds()` → `inventScenes` 向 AI 自拟场景一次，结果不落盘。
3. 续跑一张未完成的电台：读歌只缓存成功的，解析失败的歌每次都重读（最多几十次调用）；故事排序结果只在 `BuildState` 里（进程内），每次重新请求；评审有 cueKey 缓存基本不重复。
4. AI 阶段确定性失败（某些歌词让模型给不出合规 JSON、或故事排序总解析失败）会让电台永远停在推迟状态——每次进入都把整串 AI 链再跑一遍。

**修法：**
- **自动运行冷却**：`KEY_LAST_AUTO_RUN_MS` 落盘，前台触发距上次自动运行不足 `AUTO_RUN_COOLDOWN_MS`（30 分钟）直接跳过（`dj_station_run_skipped reason=cooldown`）；续跑交给 Worker（不计费网络）。手动“立即生成 / 重试 / 换一批”（force）不受冷却、也不刷新冷却时间。
- **AI 自拟场景落盘**：`invented_<day>_<batch>` 存进 prefs，`DjSceneBriefer.seeds(…, cachedInvented)` 有缓存就不再调 AI；同一批续跑 / 补齐 / 重试都复用。
- **读歌负缓存**：`DjSongReader.read` 返回 `ReadOutcome`（请求失败 / 解析失败分开）。解析失败记进 `readings.json` 的 `failures`（时间戳），24 小时内最多再试 `MAX_READ_FAILURES = 2` 次，之后按无读歌处理且不算降级；只有请求失败 / 超时（AI 或网络不可达）才计入 `read` 降级判断。
- **故事排序落盘**：`DjStoryCache`（`dj/story_cache.json`，电台 id + 候选集签名），`arrangeStory` 先查缓存，`repair` 同样受益。
- **AI 推迟次数上限**：`DjStation.aiDeferrals`（持久化）；`build()` 因 AI 阶段缺失推迟一次就 +1，当天到 `MAX_AI_DEFERRALS_PER_DAY = 3` 调度器不再自动重跑，标成失败（`ai_deferrals_exhausted`，“AI 评审多次未完成，今天不再自动重试”），运行得以收尾（`last_built_day` 写上，前台不再重跑）；手动重试（force）不受限。
- **用量可见**：`bridge_ai_stage` 多记 `promptChars` / `responseChars` / `maxTokens`，导出里能按时间看每次调用的体量。
- 没动：评审缓存（cueKey）、补歌 AI（受上面的冷却和次数上限约束）、首页 / 口味等其它 AI 调用（各有自己的 TTL）。

**预期：** 正常一天 = 夜间或首次打开一次 `runToday`（5 张电台的完整 AI 链）+ 最多几次受冷却约束的续跑；不再因为反复进入 App 重复花调用。未验证：真机上冷却 / 负缓存 / 故事缓存命中与 `dj_station_run_skipped` 日志。

### 16.7 2026-11-02：题目是硬约束、AI 曲序为主、文案成串后写、真对拍（`pipo-diagnostics-20261102-104635-556`，PLAN_VERSION 12）

**用户反馈：**“文案和实际编排的歌曲都对不上，然后衔接的也比较一般。”格莱美节奏带（简报方向 pop/funk/R&B）能确认的前 6 首全是华语慢歌；今天新建的爵士人声慢板 14 首里 11 首华语流行、只有 L-O-V-E 算爵士，Norah Jones 三首全没进串。

**根因：** 场景只影响第一步。① 简报只看按口味排序的前 140 行曲库，还要凑 44 首，新歌长期 0 首；② 排串的分里没有贴题这一项，熟悉的华语歌靠接缝和口味分胜出；③ 名字和简介在选歌第一步写好，之后不更新；④ AI 的故事曲序只当 1.2 分引导，13 个相邻里 10 个合法却只留下 1–4 个，高潮接缝 0/2。衔接：⑤ 两张新电台 26 个接缝只有 3 个真正对拍，弱鼓点门槛 0.35 对这批歌过严（接缝打击感普遍 0.1–0.2），9 个标“节拍对齐”的有 6 个没对拍却仍拿 +0.5；⑥ 评审提示词让 AI 不管节拍，雨天接 Focus（116 对 87 BPM，8 小节）拿 5 分；⑦ 响度窗口拿抽薄的和声层和上一首比，把克卜勒抬到 +6 dB，开口时正在回落；⑧ 换声接唱的窗口到 4 小节，中间可空约 7 秒。另发现 ⑨：跑完一批后 Worker 接着跑，`recentKeys` 变了抽出另一组场景，一天建 8 张（10-29 日志），比“每天 5 张”多花一轮 AI。

**修法：**
- **题目硬约束**（除“猜你喜欢”外的场景，`DjSceneSeed.strict`）：简报提示词要求每首真属于场景、不贴题不放、不凑数，曲库不够直接写新歌，`wantCount` 是上限；每首标 `fit`（2 贴题 / 1 沾边，`DjStation.sceneFit` 落盘，续跑补齐沿用）。贴题不足 14 首再要一批；不足 `MIN_SCENE_CORE=10` 首 `fail(scene_too_thin)`，调度器换场景（`replacementSeed`，一次运行最多 3 次，`thin_<day>` 记录，`dj_station_scene_replaced`）。贴题 ≥ `SCENE_CORE_ENOUGH=20` 首时只用贴题的歌排串，沾边的只作备选。`DjSetPlanner.Candidate.sceneFit` 进槽位分，权重 1.5。`dj_station_scene` 记 pool / chain 的贴题与沾边数。
- **AI 曲序为主**：`repairStoryOrder` 按合法相邻切片段依次接回，接不上先搭桥、再去掉片段头或尾巴最多 2 首，实在接不上放到最后再试，不足目标从没用上的歌里续。不合法 = 接缝不成立 / 低于链的下限 / 评审 avoid 或 ≤2 分。修完比束搜索短超过 2 首才退回引导束搜索（`dj_station_story.followsAi`）。
- **文案成串后写**：`DjSceneBriefer.writeCopy`（每张一次小调用，最多 160 token）在接缝和分离都定了之后按真实曲目写，提示词禁止写串里没有的曲风、奖项、年代。没写成保留简报文案、记 `copy` 降级（不算 AI 阶段，不挡发布），`repair` 只补这一步；曲目变了或 `planVersion < 12` 的电台重排时也重写（`dj_station_copy`）。
- **真对拍**：`weakBeatPair` 门槛从 0.35 降到 `DJ_BEAT_LOCK_MIN=0.08`（只有基本没节奏型才不对拍），未知不算弱；DJ 可选对拍风格鼓弱也能对拍叠长；只有真对拍才加分和标“节拍对齐”。
- **没对拍的速度差**：长融合（非分层）速度差 >6% 且两边都有节奏型否决（`tempo_gap`），其余 3% 起线性扣分，13% 扣满 1 分。
- **评审看听感**：卡片写速度差和是否对拍，提示词规定没对拍且差 >6% 最高 3 分。旧评审缓存按 cueKey 保留，不重评（省 AI）。
- **响度窗口**（`splice.rs`）：上一首看换声前（伴奏接管前）、下一首看换声后到内存段结束，上限 ±6 dB 收到 ±3 dB。
- **换声接唱**收紧到空 2 小节内；2–4 小节只给 0.4 倍加分，不算接唱。
- **每批场景落盘**（`seeds_<day>_<batch>`，代替 `invented_`）：同一批的续跑、补齐、重试不再换场景也不再问 AI；升级时当天已建齐的沿用现有电台。

**未验证：** 全部真机听感；AI 标 fit 的诚实程度（看 `dj_station_scene` 和实际曲目）；新歌变多后的构建耗时和流量；`repairStoryOrder` 的相邻保留率（看 `storyAdjacencyKept`）；弱鼓点对拍后的变速听感与干跑通过率（看 `dj_station_boundary.tempoRatio` 和 `checkPassed`）；`DJ_BEAT_LOCK_MIN=0.08` 只凭“普遍 0.1–0.2”定的，没有全量分布。

## 17. 对话 Mixtape 制作工作台

聊天 AI 负责这段 Mixtape 的制作。它读取上一轮的编辑记录，决定选曲、出点、入点、重叠长度、分轨和效果。它可以逐对渲染试混，结合实际声部覆盖、响度、限幅和可听重叠判断是否调整。准备好的曲序由它提交。播放器仍复核同一音源版本、实际文件和安全时间线。

- 「再试试」可以继续已保存的草稿，保留此前的失败记录和试混版本。已发布的 Mixtape 则以原请求为基础另开一版。重试继承已确认的曲目范围与限制，用户明确改动的部分以本轮为准。
- 编辑作用在独立的片段文件上。首批支持局部移调、保调变速、进场对齐、增益、高低通、参数均衡、压缩、混响和声像。每个可选效果使用明确的参数，渲染后回报实际应用值。
- 工作台保存曲对、剪辑坐标、处理参数和试混版本。模型可直接使用实测结果决定发布、换版本或继续找歌。独立的主观评分调用由模型选择。
- 过桥素材用可编辑音符、拍速和音色在本地合成，再混入出场旋律的有效窗口。音符由 AI 创建和修改，效果写入供试混和播放复用的派生文件。整首原录音的多声部自动转谱、桌面插件宿主与手机触控钢琴卷帘另行规划。
- 验收包含截图中的续调、本机实际 DSP、工作台跨轮恢复和真实歌曲融合。用可复听的示范证明音频效果，通过后构建并验签 Release APK。

工具组织与编辑对象参考 [ACE Studio 官方 Agent 接入](https://docs.acestudio.ai/ai-agent/external-agent-access)、[轨道混音器](https://docs.acestudio.ai/project/mixing/mixer) 和 [音符编辑](https://docs.acestudio.ai/instruments/create-instrument-sounds/editing-notes)。
