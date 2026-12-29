# Pipo 专业歌曲制作能力规划

日期：2026-11-09。唯一执行队列：[DJ / 制作 Manifest](../../android-native/dj-manifest.json)。

目标是让 AI 能创建、修改、试听和交付完整歌曲工程，覆盖原创编曲、采样重构、人声制作、混音与母带。复用现有 Mixtape 的真实执行链路，逐步扩展制作范围；专业水平必须由实际作品、操作正确性和试听结果共同判断，不能由工具数量或响度指标替代。

<a id="authorization"></a>
## 授权与本次交付

用户最初要求创建 Manifest、规划尽可能丰富的专业工具能力，并允许必要的参考 App 下载与拆解。2026-11-09 用户随后明确要求“开始 manifest 开发”，已授权连续实现整个新增范围；依然不新增自动化测试，不自动扩展真机、购买软件、签名或发布。旧项的 done 只表示其原有交付范围，不表示专业制作已完成。

本文件是新增阶段的需求、架构和验收依据，不保存执行状态。Manifest 保存唯一状态和依赖；不再建立第二份制作任务队列。开发已获授权，按依赖持续推进，不逐项请求确认。

<a id="chat-mixtape"></a>
## 聊天内工作站 Mixtape

2026-11-09 用户明确授权：聊天自动准备选中的歌曲素材、长作业完成后自动续作、直接交付可试听/播放的 Mixtape，并能继续用对话修改，无需单独规划页面。复用现有聊天 Agent 与本地工作站；配对仍使用已有安全配置。

源音频由已有完整音源解析和缓存租约取得，记录确定的歌曲版本后可导入同一会话工程。用户进一步明确：由 AI 自主决定选用哪些工具、顺序、调整和交付时机，不写固定制作路线；素材传递、分析、编辑、试听和交付均为独立可调用能力。异步等待只恢复当前模型工具轮及其真实回执，不替模型自动决定 apply/render/publish。稳定操作 ID、工程/工作站身份和实际回执持久化，恢复不得重放已完成播放/收藏或重复修改工程。工作站普通混音 WAV 作为独立成品版本交付，不伪装为带源时间映射的原生 splice；保留现有原生 Mixtape 路线。成品卡在聊天内试听和播放，后续修改关联本会话工程与修订，旧版保留。

本轮完成实现、受影响静态/编译检查与已有授权范围内可执行的本地工作站验证；手机配对、模型服务、设备播放与主观听感按实际环境分别说明，不以文件生成代替手机运行证据。

## 现有能力作为基线

- [VocalSeparator.kt](../../android-native/app/src/main/java/app/pipo/nativeapp/data/dj/station/VocalSeparator.kt)：Open-Unmix INT8 / ONNX 在过渡窗口内提取人声、合并伴奏和 other；鼓、贝斯参与掩码，未提供独立整曲四轨工程。
- [DjMixEdit.kt](../../android-native/app/src/main/java/app/pipo/nativeapp/data/dj/station/DjMixEdit.kt)：有限出入点、重叠和出场旋律层效果；已有移调、保调变速、声像、EQ、压缩、混响等参数。
- [DjBridgeClip.kt](../../android-native/app/src/main/java/app/pipo/nativeapp/data/dj/station/DjBridgeClip.kt)：真实短桥段合成，当前最多 24 音符 / 8 秒；不是完整 MIDI 工作站。
- [AgentToolLoop.kt](../../android-native/app/src/main/java/app/pipo/nativeapp/data/agent/runtime/AgentToolLoop.kt)：真实工具执行、试混、候选选择和播放交付；模型接收结构与指标 JSON，`listeningVerified=false`。
- [原 DJ 规格](dj-engine-station-plan.md)、[历史模拟器记录](../../output/mixtape-quality-20261107/verification-summary.json)保留原作用域。历史运行结果不能验证后来变化的源码或新能力。
- 默认听歌、普通无缝切换、现有 DJ/Mixtape、音乐账号与资料库保持各自 owner；新增制作工程不能复用播放队列作为唯一工程数据源。

## 架构：Android 操作端与本地制作工作站

这是本次规划的架构决定，不是现有能力声明。

1. **Android 操作端**：沿用 Kotlin / Compose、现有聊天 Agent 和播放能力，增加制作工程、波形、钢琴卷帘、混音控制、版本试听与作业进度。轻量预览继续使用已有 Rust DSP；不把桌面 VST3、REAPER 或 Python 直接塞入 Android 进程。
2. **独立工程模型**：`SongProject` 保存音轨、片段、音符、编排、路由和修订。Android 与工作站交换带版本的结构化操作，工程事实由该模型拥有；DAW 工程和音频是它的派生产物。外部 DAW 编辑必须显式导入为新修订，不能双向静默覆盖。
3. **本地制作工作站**：规划新增 `services/music-studio/`，先以本机 macOS 为实际运行目标。Python worker 承载分轨、转录、插件与 FFmpeg 作业；REAPER 适配器通过受控 ReaScript 执行完整工程操作。Windows/Linux 只定义能力与路径差异，不在未具备环境时宣称已验证。
4. **桥接服务**：Android 通过显式配对的工作站地址提交作业、查询结果、下载试听。默认仅本机/受控局域网、需要令牌，不暴露任意 shell、Python 或 Lua 给模型；固定模板将经过验证的操作转为 ReaScript。断线不等于作业失败，重试必须幂等。
5. **渲染后反馈**：工具返回工程修订、实际文件、参数、指标及可播放范围。可配置音频模型只在探测到真实音频输入能力且用户允许传输素材时启用；无可用模型仍提供用户试听和客观测量，绝不伪造“听过”。

### 工具接入选择

| 工具 | 规划职责 | 实际边界与默认路线 |
| --- | --- | --- |
| python-audio-separator | 整曲/指定区间分轨、批处理、模型适配 | 工作站 worker；显式固定模型及其输出声部，不按文件名推定四轨。 |
| BS-RoFormer / MelBand RoFormer / HTDemucs | 人声/伴奏和多声部候选 | 同一素材比较后选择；不全部默认下载，不承诺所有模型都更好。每个权重单独记录来源与使用条件。 |
| REAPER + ReaScript | 多轨时间线、MIDI、路由、自动化、插件和工程保存 | 首选桌面 DAW 适配器；Lua 内嵌，Python 在 REAPER 内另需配置。当前只完成包分析，没有运行接通。 |
| Pedalboard + VST3；macOS 可选 AU | 独立乐器渲染与效果链批处理 | 工作站独立进程；插件扫描、版本、状态、延迟、尾音和异常恢复逐个核实。库支持不代表任意插件可无界面运行。 |
| Signalsmith Stretch / Rubber Band | 保调变速、移调、不同质量档 | Android 保留 Signalsmith；Rubber Band 作可选离线后端，统一延迟、尾部刷新和时间映射；分发路线单独核实。 |
| Spotify Basic Pitch | 音频音符转录、滑音、MIDI/CSV | 优先输入单乐器分轨；结果可编辑、有置信度，不当作完整编曲生成器。 |
| FFmpeg | 解码/编码、响度真峰值统计、母带归一化、导出 | `ebur128` / `astats` / `loudnorm`；固定实际二进制、构建配置与采样率，归一化后重测。 |
| Ableton Live / Simpler | 切片模式、MIDI 触发和采样交互参考；音频/MIDI 交换 | 先实现通用 WAV/MIDI/片段元数据交换，不声称已存在通用远程编辑 API，不把购买 Live 设为核心依赖。 |
| 内置合成器与采样器 | 无第三方插件时仍能创作可听作品 | 扩展已有合成器、程序化鼓与用户提供采样；外部音源包缺失不能令核心工程不可用。 |

官方依据见文末。软件库、模型权重、插件、预设、IR 和采样素材分别登记许可与运行条件；通过子进程调用不自动改变许可要求。商业插件激活、REAPER 正式许可或有条件的模型分发不属于本次自动操作。

<a id="project-contract"></a>
## 工程与 AI 操作合同

### 工程事实

- `projectId/revision`、固定工程采样率与声道布局、TempoMap/拍号、调性、段落标记、音轨/总线、片段、音符、自动化、插件链及状态、素材来源、render profiles。
- 片段保存 source-in/out、工程起点、拉伸映射、淡入淡出、增益、声像和处理引用；永不原地覆盖输入。编辑器同时显示小节/拍与时分秒，音频边界最终落到采样位置；变速图不能靠反复毫秒舍入维护。
- 音符包含音高、拍位置、时值、力度、通道；保留 CC、pitch bend 和导入 MIDI 的未知/不支持事件，不能静默丢弃。跨 tempo map 的渲染使用同一个时间转换 owner。
- 每次批量编辑基于 `expectedRevision` 提交，可 undo/redo；候选分支和生成种子可复现。已有手工编辑的项目只能基于最新修订修改，冲突显式返回。
- 工程保存插件状态、版本、采样库引用、尾音和延迟；跨机器缺插件时可使用已冻结音轨，不静默替换音色。

<a id="tool-contract"></a>
### 受控工具协议

所有工具以 `projectId + expectedRevision + operationId` 定位。返回 `jobId/state/appliedRevision/artifacts/measurements/warnings/unavailableCapabilities`；成功编辑、成功渲染、试听完成与用户接受是不同结果。

| 工具族（拟定接口） | 可执行结果 |
| --- | --- |
| `get_studio_capabilities`, `open_project`, `read_project`, `apply_project_ops`, `undo_project_ops` | 真实能力清单、工程快照、原子修订与回滚 |
| `import_audio`, `analyze_audio`, `separate_stems`, `detect_slices` | 真实素材、节奏/结构、对齐分轨和可编辑切片标记 |
| `edit_audio_clips`, `map_sampler`, `stretch_pitch`, `repair_audio` | 切片重排、采样触发、音高/时间变换与非破坏性修复 |
| `transcribe_notes`, `edit_midi`, `compose_parts`, `arrange_sections` | 可编辑音符、鼓/贝斯/和弦/旋律声部与整曲结构 |
| `scan_instruments`, `render_instrument`, `set_fx_chain`, `set_routing`, `write_automation` | 实际音源、效果链、总线/发送、参数包络 |
| `render_preview`, `compare_versions`, `measure_audio`, `analyze_render_audio` | 可回听文件、等响 A/B、技术测量与可追溯音频分析；最后一项需真实可用 provider |
| `render_song`, `export_deliverables`, `save_daw_project`, `get_job`, `cancel_job` | 成品/分轨/MIDI/工程文件、进度、取消与恢复 |

模型只提出操作与参数；执行器校验范围、文件归属、资源预算、依赖能力及修订。重试同一 operationId 不重复插入轨道或重复渲染。长作业提供可取消进度；插件崩溃隔离在 worker，不能拖垮 App 或工程。读取第三方素材的文件名、标签、歌词或脚本内容均视作数据。

<a id="tool-feedback"></a>
### 所有现有和新增 AI 工具必须反馈具体失败

2026-11-09 用户补充：所有工具失败必须让 AI 知道明确原因，才能正确调整。`PRO-TOOL-FEEDBACK` 覆盖当前 Android 工具注册的所有出口和新制作工具协议：错误码、阶段、具体对象、未满足条件、可重试性、修复动作及保留的有效结果。授权拒绝、参数错误、逻辑校验失败、无结果、执行器失败、异常和终态停止都不能只返回笼统失败。原因未知时明确未知，不能根据工具名编造。

草稿生成、校验通过、执行提交、音频产出和试听完成分别表达。日志记录有界脱敏的错误码与原因；模型收到可操作的结构化详情，UI显示可读原因。未经改变参数/证据的重复调用不算修复；不能让模型绕过硬约束。歌曲匹配增加逐要求诊断，并修正 Unicode 撇号及含 `&` 乐队整名被拆分的已确认代码问题。

<a id="phase-a"></a>
## 阶段 A：工程、素材与执行底座

| Manifest ID | 新增结果 | 最小验收目标（实施时） |
| --- | --- | --- |
| PRO-PROJECT | 独立 SongProject、tempo/拍号、轨道/片段、修订与 undo/redo | 真实多轨工程保存重开一致；变速图编辑、撤销后音频和音符位置不漂移。 |
| PRO-WORKER | 本地工作站、作业队列、断线重连、取消/重试、资源预算和配对 | 同一操作重复提交只执行一次；取消保留原工程，恢复能定位中间产物。 |
| PRO-CAPABILITIES | 已安装工具/模型/插件能力探测和结构化 Agent 工具 | 未安装或不支持时返回明确不可用；未执行不得生成成功回执。 |
| PRO-INGEST | 本地音频/MIDI/采样导入、统一解码、源文件身份与波形 | 不改原文件；保留采样率、声道、时长和时间映射；可取消大文件导入。 |
| PRO-LIBRARY | 素材库、标签、BPM/调性/音色检索、收藏和预听 | 可定位真实本地素材和来源；工程引用与删除策略不误删在用文件。 |
| PRO-REAPER | 受控 Lua/ReaScript 适配器、轨道/片段/MIDI/FX/保存映射 | 在新建隔离工程中应用操作，保存后读回对象与参数；缺桌面环境不拖住内置后端。 |

<a id="phase-b"></a>
## 阶段 B：分轨、采样与音频编辑

| Manifest ID | 新增结果 | 最小验收目标（实施时） |
| --- | --- | --- |
| PRO-ANALYSIS | 整曲 BPM、拍点、调性、和弦候选、段落、人声/静音及响度 | 所有估计带置信度和可校正标记；低置信度不自动锁拍或替用户改曲。 |
| PRO-SEPARATION | Audio Separator worker、模型目录、整曲及区间分轨 | 返回实际声部名和对齐文件；分块边界、长度、采样率一致，失败不发布空分轨。 |
| PRO-STEM-EDIT | 独立人声/鼓/贝斯/other 音轨、静音/独奏、替换与重组 | 仅操作选中声部；保留对齐关系和输入身份，不把 other 标成准确旋律转录。 |
| PRO-SLICES | 瞬态/拍点/等分/歌词候选/手工切片、重复/倒放/重排 | 每段可追溯至原音频；边缘淡化、零点与空隙控制，词句边界可人工修正。 |
| PRO-SAMPLER | MIDI 映射采样器、one-shot/loop/gate、包络、音高、choke group | 按音符触发真正的切片；note-off、复音、力度和停止后无悬挂尾音。 |
| PRO-WARP | 任意片段保调变速/移调、局部 warp marker、后端选择 | 延迟和尾部补偿一致；原声保留，极端处理明确提示；共振峰仅后端真实支持时提供。 |
| PRO-REPAIR | 静音清理、DC/爆音检测、降噪/去齿/去嗡声及可逆修复 | 保存修复前后版本和变化区间；处理不破坏未选片段，不宣称可恢复所有削波。 |

<a id="phase-c"></a>
## 阶段 C：MIDI、乐器和整曲编曲

| Manifest ID | 新增结果 | 最小验收目标（实施时） |
| --- | --- | --- |
| PRO-MIDI | MIDI 导入导出、钢琴卷帘数据、音阶/移调、量化、swing、人性化、CC/滑音 | 导入—编辑—导出后音高、时值、力度与 tempo map 对齐；非支持事件保留或明确报告。 |
| PRO-TRANSCRIPTION | Basic Pitch 转录、人声/单乐器分轨到音符、阈值与人工纠错 | 产出真实 MIDI/CSV 和音符覆盖范围；混合音源的低置信度不作为完整乐谱。 |
| PRO-INSTRUMENTS | 内置和工作站乐器注册、真实 MIDI-to-audio、预设/状态 | 无商业插件也能生成实际音频；同版本同种子可复现，尾音不过早截断。 |
| PRO-DRUMS | 鼓组/步进节奏、fill、break、groove、力度/微时序和 bass duck 目标 | 不局限 8 秒桥段；生成可单独编辑和独奏的鼓轨，拍号/段落长度正确。 |
| PRO-HARMONY | 和弦进行、声部连接、贝斯、旋律、对位/回答句、音域约束 | 多个声部独立可编辑；尊重锁定主旋律、和弦和节奏，不以“成品”掩盖缺乐器。 |
| PRO-ARRANGEMENT | 前奏/主歌/预副歌/副歌/桥段/间奏/尾奏、重复与变化、能量曲线 | 从简报生成完整结构，并能只改某一段；原手工段落不被整曲重生成覆盖。 |
| PRO-INTERCHANGE | REAPER 工程映射、通用 WAV/MIDI/切片清单，供 Ableton/Simpler 等接续 | 导出明确包含/不包含的参数；没有验证的 .als 往返或实时控制不列已支持。 |

<a id="phase-d"></a>
## 阶段 D：录音、人声、插件和混音

| Manifest ID | 新增结果 | 最小验收目标（实施时） |
| --- | --- | --- |
| PRO-RECORDING | 录音轨、count-in、循环录音、take 管理、延迟偏移元数据 | 现有可用输入完成本地录入/导入；麦克风拒绝、设备中断和取消均保留有效 take。外置设备校准另作交付说明。 |
| PRO-VOCALS | 多 take comp、人声时间/音高修整、呼吸与齿音控制、双轨/和声层 | 主唱及候选独立、可撤销；修音强度可调并有原声对比；不默认增加真人声纹克隆。 |
| PRO-PLUGIN-HOST | Pedalboard、VST3/AU 插件扫描、白名单进程、预设与状态恢复 | 至少一个实际可用乐器/效果完成加载和渲染；失败插件隔离、无声/挂起能诊断，原工程可继续。 |
| PRO-ROUTING | 轨道/总线/发送返回、sidechain、声像、增益、延迟补偿 | 路由图拒绝无意反馈；串并联时延、左右声道、solo/mute 与实际音频一致。 |
| PRO-MIX-FX | EQ、压缩、gate、de-esser、混响、延迟、饱和、立体声与 limiter | 提供参数/旁通/顺序/湿干比；重开恢复，参数变化能听见且与测量对应。 |
| PRO-AUTOMATION | 音量/声像/FX 参数包络、节点/曲线、段落复制 | 包络随工程时间准确执行；插件参数单位和归一化映射一致，自动化与手工修改无静默冲突。 |
| PRO-FREEZE | 音轨 freeze/unfreeze、局部重渲染、尾音、素材缓存 | 只使受影响依赖失效；更换插件/参数/素材后不得复用旧音频冒充新结果。 |

<a id="phase-e"></a>
## 阶段 E：试听、母带和交付

| Manifest ID | 新增结果 | 最小验收目标（实施时） |
| --- | --- | --- |
| PRO-PREVIEW | 指定小节/声部/版本试听、循环、原声对比、等响 A/B | 未发布候选也有实际文件；比较相同区间及匹配电平，切换不改工程。 |
| PRO-METERING | FFmpeg ebur128/astats、LUFS/真峰值/LRA/RMS/DC/静音/相关性 | 输出输入身份、范围和单位；NaN、异常声道、空文件与技术故障不会判定通过。 |
| PRO-MASTERING | 可调目标响度/真峰值、两遍归一化、limiter、采样率/位深与 dither | 不把统一 -14 LUFS 当所有作品目标；编码后重测，处理强度与动态变化可对比。 |
| PRO-EXPORT | 整曲、分轨、伴奏、人声版、MIDI、工程包及版本说明 | 可独立打开交付文件；分轨同起点、尾音完整；文件名冲突与失败不覆盖已有成品。 |
| PRO-PORTABILITY | collect media、相对路径、缺插件恢复、工程归档与恢复 | 工程包迁移后可用现有后端或冻结轨重开；未获分发条件的插件/模型不随包复制。 |

<a id="phase-f"></a>
## 阶段 F：AI 制作闭环和用户工作台

| Manifest ID | 新增结果 | 最小验收目标（实施时） |
| --- | --- | --- |
| PRO-AGENT-PLAN | 制作简报、参考范围、段落/声部计划、预算和分步执行 | “写一首歌”落实到可编辑工程和可听文件；不能只返回文字建议或曲单。 |
| PRO-AGENT-REVISE | 基于真实试听产物的修订、受限候选比较、停止条件 | “副歌鼓更强，人声别动”只改目标参数/轨；保留前版，有实际音频差异与回执。 |
| PRO-AUDIO-REVIEW | 渲染音频送分析适配器、时段定位、用户试听反馈 | 仅真实提交并收到音频分析才标记模型听评；缺 provider 时走可用的测量+人工反馈，不虚报听感通过。 |
| PRO-PREFERENCES | 项目内 A/B 偏好、保留理由、参考音频对照 | 只学已接受反馈，可撤销；不把响度更大自动判作更好，不跨项目自动泄漏素材。 |
| PRO-UI-PROJECT | 工程入口、版本、素材、连接状态和作业进度 | 按既有 App 视觉约定补最小 UI contract；未接工作站仍能看工程和已有成品。 |
| PRO-UI-EDITORS | 波形/轨道时间线、钢琴卷帘、鼓格、混音台及人声 take 编辑 | 真实 handler 与同一修订数据；撤销、输入、缩放、滚动和长工程布局一致，禁止假预览。 |
| PRO-DELIVERY | 代表作品闭环、受影响回归、能力清单和使用说明 | 达成下文场景、如实列外部未配置与未验行为，不把构建成功叫作专业听感验收。 |

<a id="acceptance"></a>
## 里程碑与验收边界

依赖由 Manifest 唯一维护；这里仅定义可交付结果。

1. **可恢复的工程**：导入音频/MIDI，保存/重开/撤销；AI 能识别工具缺失、取消作业和恢复执行。
2. **可编辑采样作品**：整曲分轨后，将人声句子按不同拍位重排，生成鼓/贝斯/和弦伴奏，局部试听并导出对齐分轨。
3. **原创整曲**：依据简报生成多段落、多声部作品；每条 MIDI 和音频轨可继续编辑，不再受旧桥段 8 秒限制。
4. **混音与修订**：使用总线/发送/sidechain/自动化；只修订指定段落或声部；听前听后对比能定位效果。
5. **制作交付**：输出可播放母带、stems、MIDI、可恢复工程包，以及来源/参数/未验听感说明。

实施前不新增或运行自动化/模拟测试。本次仅检查 Manifest 结构、引用、依赖与文档差异。未来用户授权实现后按改动风险选择最小静态/构建层级；功能运行、模拟器与真机继续遵从届时的授权和项目规则。一个稳定批次只有一个 build owner；不因本规划新增必跑的全量构建或测试套件。

代表功能复核在获得运行授权的环境中用真实音频/工程进行：本地素材到多轨成品；人声切片重排；音频转 MIDI 后纠错；插件中断/取消恢复；混音自动化与渲染；仅改鼓轨的版本修订；工程移动后恢复。每条记录源码、静态、构建、产物、运行和试听证据的实际层级。未授权/不可用的真机、外置音频设备、主观作品评价留在交付说明，不设等待项或计完成率。

## 数据盘与参考 App

- 本轮下载、解包、取证和辅助解包工具全部在 `/Volumes/soft/Claudio-research/pro-music-20261109/`；[REAPER 静态拆解](../../../Claudio-research/pro-music-20261109/reaper/analysis.md)记录观察、推断与未知。
- 后续制作数据根规划为 `/Volumes/soft/Claudio-data/studio/`，通过 `PIPO_STUDIO_DATA_ROOT` 配置；模型、插件缓存、临时音频、下载、工程媒体和渲染均落此处。相关 worker 的 `TMPDIR`、`HF_HOME`、`TORCH_HOME`、`XDG_CACHE_HOME` 定向到该根下；不改系统 HOME。
- 工具按需下载；先估算模型和 float32 分轨空间，只保留实际使用的模型版本，低空间暂停大作业并保留可恢复结果。原始素材、引用中的渲染、有效证据不自动删除。
- 参考 App 只为解决具体实现缺口取证。已查看官方 REAPER 7.85 包；Ableton/Simpler 当前用官方手册即可确定切片模式，无需再下载大型安装包。以后若行为/格式不能从文档或源码确定，再下载对应官方版本到同一数据盘，不批量下载无关 App。
- REAPER 包内专有 DSP 未反编译或复制到项目；已读取的包内 JSFX 只用于理解接口和行为，不作为可无条件复用的源码。

## 外部条件与交付说明

### 制作工作台最小 UI 约定

新增页面复用现有 Android Compose 的 BrowseBackground、BrowseText、BrowseSubtext、BrowseAccent 与 Material 组件。入口置于设置的 AI 与偏好区域；页面顶部返回/标题，主体按安全区内纵向滚动，工程、编辑、混音、作业使用可横向滚动分区。连接地址/令牌、工程选择与新建、缓存状态、素材导入、修订/撤销重做、作业进度/取消/应用、成品试听使用真实工作站结果。令牌遮蔽，离线快照明确标旧；未配对不显示伪造工程或波形。

编辑区的时间线、波形、钢琴卷帘和鼓格按音轨与实际 tick/采样数据绘制在局部可缩放、可滚动区域，选中对象用表单修改真实位置/长度/音高/力度；混音区提供每轨增益/声像/静音/独奏。长名称可换行，控件不超出可用宽度；屏幕适配由 flow/Column/Row/权重容器完成。录音和人声 take 通过真实素材导入/选择与工作站操作进入工程，试听独立播放器离开页面释放。此约定补足新增页面布局，不改既有播放器视觉。

这些条件不建立 pending/blocked 配置任务，也不作为独立本地实现的前置依赖：付费 DAW/插件正式授权和激活；所选模型/音色的分发条件；未提供的音频模型 endpoint/凭据；用户自己的参考音频/录音素材；真机、外置声卡和专业人工听感确认。

相关适配器、能力探测、错误处理、可用内置后端、文件交换和用户试听仍要实现。只有实际可用且有证据的 provider/模型/插件才出现在“已接通”能力中；没有合法可用权重时不虚构分轨运行成功，其他制作链继续推进。首次执行工具项时核实具体版本和可用条件，不以本规划中的候选名称代替实际选择。

## 官方来源与研究依据

核验日期 2026-11-09；以下是外部能力依据，实际 Pipo 接入状态以源码和 Manifest 为准。

- [REAPER 官方下载](https://www.reaper.fm/download.php)：7.85 官方包；[ReaScript](https://www.reaper.fm/sdk/reascript/reascript.php)及[API](https://www.reaper.fm/sdk/reascript/reascripthelp.html)：Lua/EEL/Python、工程与插件操作；[OSC](https://www.reaper.fm/sdk/osc/osc.php)：控制面映射。采用 Lua 模板是本项目架构选择，不能把文档中的 API 当作已接通服务。
- [Audio Separator](https://github.com/nomadkaraoke/python-audio-separator)与[Demucs](https://github.com/facebookresearch/demucs)：CLI/API 分离与模型输出边界。HTDemucs 常规四轨与实验六轨分开，音源质量和权重条件需实测/核实。
- [Pedalboard](https://github.com/spotify/pedalboard)与[VST3 SDK](https://github.com/steinbergmedia/vst3sdk#license--usage-guidelines)：桌面插件、MIDI 乐器和效果处理。Pedalboard GPL-3.0、VST3 SDK 当前 MIT 及第三方插件条件分别管理，不以 SDK 许可代替插件许可。
- [Basic Pitch](https://github.com/spotify/basic-pitch)：音频到 MIDI，支持复音但单乐器输入更适合；提供的模型格式不等于已完成 Android 集成。
- [Signalsmith Stretch](https://github.com/Signalsmith-Audio/signalsmith-stretch)、[Rubber Band API](https://breakfastquay.com/rubberband/code-doc/)和[许可说明](https://breakfastquay.com/rubberband/license.html)：延迟/离线两遍等处理要求与后端选择依据。
- [FFmpeg filters](https://ffmpeg.org/ffmpeg-filters.html)及[构建许可说明](https://ffmpeg.org/legal.html)：响度/统计/归一化；必须读实际构建选项，指标不等于音乐审美。
- [Ableton Simpler](https://www.ableton.com/en/live-manual/12/live-instrument-reference/#simpler)及[Clip View](https://www.ableton.com/en/live-manual/12/clip-view/)：采样切片、音频/MIDI片段和包络交互参考；本轮未下载或运行 Ableton。


<a id="android-local-studio"></a>
## 专业制作工具 Android 本地执行

2026-11-09 用户要求新增专业制作工具也放进手机。默认在 Android 本地执行并直接服务聊天；已有电脑连接改为显式可选。复用原工程 schema v1、960 PPQ、修订/幂等/撤销、作业和产物协议，使聊天的自主工具选择、持久续作与版本试听无需配对电脑。实现本地素材导入、工程编辑、分析、分轨、变速移调、采样、多轨/乐器渲染、MIDI、编曲、人声编辑、内置效果与路由自动化、响度/母带、版本比较和导出归档。手机资源上限和估算类结果明确返回；不静默忽略不支持参数。桌面 VST/AU 二进制与 REAPER 执行宿主不伪装为 Android 可用，保留通用媒体/MIDI/工程及 ReaScript 导出。模型能力仅使用实际可用权重和后端，设备/录音及主观听感验证独立陈述。沿用当前 APK 交付授权，由主 agent 唯一构建。
