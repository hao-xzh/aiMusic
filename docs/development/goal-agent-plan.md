# Android Agent 围绕目标持续执行

2026-11-11 用户授权按六部分完成实现。执行队列唯一 owner 为 `android-native/agent-manifest.json`；本文件保存行为约定、参考和交付说明，不维护另一份状态队列。

## 完成用户目标，由模型选择工具和路线

- 当前用户要求及后续纠正决定目标、数量、顺序、时机和限制。移除关键词改写模型意图、固定 DJ 操作路线、整组一次/插播两次等业务上限。
- 工具覆盖现有播放、队列、歌曲/歌单、推荐和制作能力。推荐与制作引擎是可选工具，不能抢先执行整套用户未选择的流程。
- 简单任务直接操作；复杂任务可维护可更新的目标清单。工具调用成功不自动结束任务；模型根据真实回执继续或自然回复。无需固定结尾审查，也不新增隐藏的审查模型。
- 程序保留真实引用、用户明确约束、系统权限、账号、修订冲突、取消和幂等保护。不可把搜索、受理、保存、入队、播放出声、音频测量或用户接受互相替代。

## 队列修改与结果回执

- 支持有序多曲目、稳定锚点、明确数量和保留当前播放；选曲与修改分开，草稿无副作用。
- 同一任务内的依赖写操作等待真实应用；独立查询可并行。队列结果读回播放器实际状态，不按计划自行模拟已成功。
- 部分解析失败返回具体失败曲目，不按原计划宣称全量成功；指定曲目不能静默换歌。
- 操作 ID 跨重试复用，用户目标变化生成新操作；恢复不得重复已应用动作。

## 用户可在执行中补充要求

运行/等待时仍可提交消息，在工具边界接入同一任务；旧的未执行调用被新要求取代。用户可显式停止当前任务。跨会话的旧任务不继续产生副作用。

## 参考开源 Codex 的可迁移机制

官方仓库阅读范围：

- [session/turn.rs](https://github.com/openai/codex/blob/main/codex-rs/core/src/session/turn.rs)：工具结果送回模型；工具后续工作或 pending input 决定继续采样。
- [session/input_queue.rs](https://github.com/openai/codex/blob/main/codex-rs/core/src/session/input_queue.rs)：运行中输入排队，在合适边界消费。
- [compact.rs](https://github.com/openai/codex/blob/main/codex-rs/core/src/compact.rs)：压缩替换历史并保留继续任务所需状态。

以上是机制参考，不复制 Codex 的终端权限、固定流程或审查模式。项目已有检查点、压缩和模型暂态失败重试继续复用。

## 验证与交付边界

本轮实现与最小静态检查，并在稳定源码批次完成一次 Android Kotlin 编译（共享执行接口与队列状态变化，需编译验证调用链）。不新增或运行自动化测试，不主动扩展到真机、签名或发布。真实模型和设备行为如未实际执行，交付时如实标明。

必要手测路径：聊天插两首；指定 A→B 不打断当前；收藏当前再换歌；指定曲目中一首不可播放；调整队列中任意位置；制作中补充要求/停止；后台恢复不重做已成功动作。

## 交付说明

原六部分及用户随后追加的上下文、记忆、缓存与口味库优化已完成本轮源码实现和必要编译检查，同一 Manifest 的 AGENT-1～9 均已关闭。以下结论不代表真实模型或设备行为已验收。

## 上下文、缓存与口味记忆扩展

- 对话、执行检查点、长期偏好和行为画像各有唯一 owner。检查点用于恢复实际任务，不能当用户口味；临时点歌和情绪不升级为长期偏好。
- 稳定系统/工具、稳定历史在前，当前时间/播放快照等动态数据在后；不把历史和画像重复塞进每一条消息。缓存只优化模型前缀，实际队列仍实时读取，写操作不走结果缓存。
- 按真实服务返回记录 input/cached/uncached token；缺字段记 unknown。未实际请求模型前不宣称缓存命中提升，不向未知兼容服务强加缓存参数。
- 参考 Codex 的“提取候选→串行增量合并”“短索引→按需明细”。仅用户原句支持的持久偏好可写入，保留来源、证据、时间和可信度；无新信息时允许 no-op。
- 同一偏好新要求优先；忘记保留删除屏障，旧后台提取不能复活新近删除或推翻新纠正。明确偏好、歌单画像和近期行为分别保留，低频使用不自动删除明确偏好。

参考：[Codex 记忆管线](https://github.com/openai/codex/blob/main/codex-rs/memories/README.md)、[记忆提取原则](https://github.com/openai/codex/blob/main/codex-rs/memories/write/templates/memories/stage_one_system.md)、[渐进读取与整合](https://github.com/openai/codex/blob/main/codex-rs/memories/write/templates/memories/consolidation.md)、[OpenAI Prompt Caching](https://developers.openai.com/api/docs/guides/prompt-caching)。采用机制，不复制 Codex 的文件目录或把所有聊天永久存成偏好。

## 实际改动与文件

以当前工作区已有改动为基线，保留原有工作；未提交 Git 或操作外部发布。

| Owner | 改动文件与结果 |
| --- | --- |
| 目标与工具循环 | `data/agent/runtime/AgentRuntime.kt`、`AgentToolLoop.kt`；新增 `AgentToolCatalog.kt`、`GoalAgentPrompt.kt`。去除关键词意图覆盖、固定 DJ 路线、整组/插播调用次数限制、草稿自动提交与工具成功自动结束；自然回复结束，工具结果继续回传模型。目标清单可调整，无固定结尾审查。 |
| 选曲与契约 | `data/agent/domain/AgentDomain.kt`、`resolve/MusicResolver.kt`、`queue/AgentQueuePlanner.kt`、`QueueValidator.kt`。明确多首逐首解析，验证数量、版本与顺序，保留具体缺项，指定曲目不推荐补齐。`AgentMusicSkills.kt` 删除主对话旧路线说明。 |
| 真实播放 | 新增 `data/agent/execute/MediaControllerPlaybackTools.kt`，修改 `AgentActionExecutor.kt`、`PlayerAgentExecutor.kt`、`task/BackgroundAgentTaskGateway.kt`、`playback/PlayerViewModel.kt`、`PlaybackSessionClock.kt`、`ui/PipoNativeApp.kt`。前后台统一实际 Media3 读写；支持全队列查询、批量插入/追加/替换/移动/移除、播放/暂停/定位/模式/前后曲；版本与稳定锚点、防重操作回执，未知结果不重放。 |
| 续作与交互 | `task/AgentTaskStore.kt`、`AgentTaskCoordinator.kt`、`ui/NativeAiPet.kt`、`NativeAiPetState.kt`、`NativeAiPetComponents.kt`。运行中追加输入持久化，边界取消未执行旧调用；末尾输入原子检查；显式停止与旧会话取消。停止还向本任务记录、同一后端的等待制作作业发送取消请求，实际中止受底层作业的协作取消能力约束。 |
| 上下文与回执 | `runtime/AgentContextBuilder.kt`、`AgentContextWindow.kt`、`AgentContextCompactor.kt`、`StudioReceiptCodec.kt`、`ToolObservation.kt`；新增 `AgentPromptContext.kt`。历史真实 role 顺序、动态快照后置、完整当前目标、稳定 JSON、按 provider/model 隔离估算与窗口；历史/执行引用可按需查询。applied/partial/unknown/cancelled 保持区别。 |
| 口味记忆 | `data/UserTasteStore.kt` 及协调器学习函数。去除偏好关键词筛选；原请求与途中纠正均可提取。原话证据、来源次序、内容修订、检索与使用信息、纠正覆盖和遗忘屏障；写入成功后再更新内存，兼容旧记录。`taste_memory` 提供按需查找、记住、忘记。行为/歌单画像继续使用原 owner，不升级为明确长期偏好。 |
| 缓存计量 | `src-tauri/src/ai/openai_compat.rs`、`responses.rs`。统一 Chat Completions/Responses/兼容服务实际缓存用量；缺字段保持 unknown。未增加未知服务可能不支持的缓存请求参数。 |

表内 Android 文件位于 `android-native/app/src/main/java/app/pipo/nativeapp/`。完整补丁保留在当前工作区，未把先前已有的其它改动计为本轮成果。

## 检查结果与边界

- 最终源码批次 `git diff --check` 通过。
- 本机 JBR 21，执行 `:app:compileDebugKotlin --offline` 通过：[Kotlin 编译日志](../../output/goal-agent-20261111/compile-debug-kotlin.log)。这是编译检查，没有生成新的交付 APK。
- `cargo check --manifest-path android-native/native-bridge/Cargo.toml --offline --lib` 通过：[Rust 检查日志](../../output/goal-agent-20261111/cargo-check.log)。这是宿主目标类型检查，不是 Android arm64 产物；原有 dead-code 警告保留。
- 未新增或运行自动化测试，未进行真实模型请求、模拟器/真机、签名或发布。缓存命中率、提取准确率、多轮效果及后台恢复行为尚未测量，不能由编译结果推断通过。
- 本轮只生成上述仍需保留的检查日志；没有可确认无用的临时产物需要删除，既有 APK、诊断与回滚资料保留。

## 包含本次源码的后续测试包手测路径

1. 播放 C → 打开 AI 对话 → “按顺序插入 A、B 两首，不打断这首” → 打开实际队列，核对 C 仍在播放且后续为 A、B、原后续曲目。
2. “先收藏当前这首，再播放 A，下一首 B” → 核对收藏对象是操作前的 C，实际队列与顺序正确；一首无法解析时不能显示两首全部完成。
3. 任务运行/等待时发送“第二首换成 D” → 核对新消息可提交、旧未执行调用取消，已完成动作没有重放；点停止按钮后不再继续模型工具链，制作作业取消回执需另核对。
4. “记住我长期喜欢爵士” → `taste_memory` 搜索核对原话/来源 → 明确纠正 → 要求忘记 → 等待旧后台学习完成并重启，核对偏好未复活。另用“今晚听爵士”核对未产生长期偏好。
5. 同一对话连续操作并导出诊断 → 查看 `model_usage` 的 input/cached/uncached 与 `cacheUsageKnown`；服务未提供缓存字段时应保持 unknown。比较真实数据后才能评价命中率和延迟变化。
6. 长任务发生压缩/后台恢复后，核对目标与用户更正、工程/队列引用和已应用操作仍保留；已完成操作不得重复。跨进程未知写入窗口需先读取实际状态。

## 24 小时生命周期扩展（2026-11-11 用户修正）

AGENT-10～12 使用同一 Manifest。旧记录与成功制作的音频统一保留 24 小时；播放或制作中的文件以及工程实际输入受保护。

- 旧会话和终态工作记录、失效操作回执、无引用且可确认归属的遗留暂存文件，24 小时后回收。活跃及仍可恢复任务保留必要数据；新建对话不再继续旧任务。
- App 内成品、试听和派生最终渲染音频按生成时间保留 24 小时，到期同时清理失效列表/播放恢复引用。正在播放、处理或被工程编排引用的工作素材延后清理。工程结构、原始导入素材、长期口味及遗忘保护数据、用户另存到外部目录的文件保留。
- 不对 filesDir 作通用递归删除；候选来自实际拥有者的路径和元数据，拒绝符号链接、越界路径及用途不明的文件。先核对任务、工程、作业和播放引用；生产者与回收共用并发保护。后台受系统调度影响，到期后的下一次维护回收，不能承诺停机状态下精确到秒。
- 在 App 启动、新会话和本地周期维护触发；不依赖网络，不调用远端工作站删除接口。清理统计只记数量/字节/跳过原因，不记录聊天或素材路径。

实现位置：`data/agent/lifecycle/AgentRetentionPolicy.kt` 统一时长，`AgentStorageLifecycle.kt` 统一启动、新会话和每小时 WorkManager 维护；`AgentStorageGate.kt` 为制作、下载、作业执行和播放准备提供租约，独立试听由 `AgentAudioPins.kt` 保护。

- `PetMemory` 对归档会话登记时间，不再按 8 个会话提前截断。`AgentTaskStore` 保留活动与当前会话可恢复任务；旧会话终态快照退休，过期任务删除。播放器回执仅在其任务已不再保留且超过 24 小时时删除，未能确定归属的旧数据保守保留。
- `AgentStudioCleanup.kt` 只提交有明确 owner 的候选，扫描所有工程当前版本、undo/redo、实际输入和活动作业引用。最终渲染的素材登记本身不构成永久保留理由；真正用于编排、采样、冻结或其它素材来源的文件仍受保护。工程 SQLite、原始 `media`、工作台 take 不进入成品回收范围。
- 本地终态制作作业在 24 小时后清除大工程执行快照、旧错误详情和可执行提案，仅保留防重复执行的请求身份、音频回收 owner 与原始工作素材的必要描述。旧操作再次提交返回 `record_expired`，不能重放、重试或应用旧提案；可从保留工程使用新的操作 ID 重新制作。仍承载保留工作素材的精简索引继续可发现，其余旧工作记录退出正常列表。
- `StudioChatSources` 的旧会话工程绑定和归属明确的旧上传回执同样按 24 小时退休。回收上传回执后保留最小传递 ID 过期标记，防止旧请求再次上传；实际导入音源保留。旧绑定没有时间时首次登记后等待 24 小时；旧上传没有会话归属，或 AtomicFile 仍有恢复副本时，保守保留。
- 工作站交付副本以 `record.json` 的生成时间为准；原生 Mixtape 为 Ready 成品的生成接缝音频，owner sidecar 使列表数量淘汰后仍能回收。原曲源缓存不作为生成音频删除。远端只清本机已登记的可重新下载缓存副本，不删除远端工程或成品。
- 文件先移动到 App 私有隔离区，持久登记恢复 journal，更新过期状态和播放恢复引用后再释放空间；清理中断可以续做。若原路径已出现新的生产版本，旧 journal 延后处理，避免旧回收记录影响新音频。路径越界、符号链接、未知时间与引用扫描失败都保守跳过。
- `LastPlaybackStore` 同步移除失效生成音频及对应续播信息，并阻止此前排队的异步写入复活已退休条目。制作列表、本机试听缓存和聊天音频卡片响应维护通知；过期条目不再显示为正常可播放成品。

需用包含本批次的新包人工核对的路径（本轮未运行）：

1. 完成一次对话和制作，再点新对话：旧任务停止，当前会话独立，口味和工程保留；到期维护后旧归档与执行记录消失。
2. 制作试听版、正式成品和原生 Mixtape：到期后维护回收生成音频，列表与重启恢复不再指向已删文件；工程和原始导入仍可重新渲染。
3. 到期时持续播放/试听或执行作业：维护跳过对应文件；停止后下一次维护可回收。工程中真实引用、undo/redo 输入以及长期口味不受影响。
4. 清理隔离后中断进程再启动：journal 继续收尾；同一路径出现新生产版本时跳过旧退休动作。来源不明的旧文件保持原样。

本扩展检查结果：两批独立定向源码检查未发现明确 major/blocking；`git diff --check` 通过。最终 `:app:compileDebugKotlin --offline --no-daemon -Pkotlin.compiler.execution.strategy=in-process` 通过（使用 Android Studio JBR）：[生命周期编译日志](../../output/goal-agent-20261111/retention-compile-debug-kotlin.log)。源码编译不代表 24 小时删除、播放、恢复或列表刷新已在设备通过；本轮未新增/运行自动化测试，未执行 App 数据清理或模拟器/真机验证。检查日志保留，无可确认无用的本任务临时产物；既有构建与回滚资料保留。

最终交付：[签名 Release APK](../../android-native/release-apks/Pipo-0.4.11-40-goal-agent-24h-20261111-171456-arm64.apk)，包名 `app.pipo.nativeapp`、版本 `0.4.11 (40)`、arm64-v8a，约 59.0 MB；包含当前未提交源码。arm64 Rust release 重新构建、Android `assembleRelease`、APK 签名与 16KB 对齐检查、压缩包完整性及内嵌原生库对照均通过。保留 [mapping](../../android-native/release-apks/mapping/Pipo-0.4.11-40-goal-agent-24h-20261111-171456-arm64.txt) 和 [包验证说明](../../android-native/release-apks/Pipo-0.4.11-40-goal-agent-24h-20261111-171456-arm64.json)。构建日志：[原生库](../../output/goal-agent-20261111/native-arm64-release.log)、[APK](../../output/goal-agent-20261111/assemble-release.log)。已有 Kotlin、Rust 未使用代码与 R8 metadata 警告仍在；未安装、未发布，运行证据边界不变。

## 同一结果出现两张播放卡（2026-11-11）

用户提供的 17:48 诊断中，目标轮次 `d157ea68-16a0-4de8-81d8-56e8d46afecd` 记录一次 `publish_mixtape_workbench`、一次成功 `commit_queue` 和一次只读 `playback_tool`；最终 `resultTypes=publish_mixtape_workbench+play_queue`。两张卡来自逐工具追加回执，没有同一成品的展示聚合；日志没有本轮重复入队的证据。

- `AgentUiCard` 持久保存有序歌曲 ID，`AgentResultCards` 仅在完整顺序一致时合并成品卡与普通播放卡。同一成品反复发布保留最新一张；不同内容、不同成品、插播及其它动作不按数量/封面猜测合并。
- `NativeAiPet` 同步更新同一任务的卡片并移除被合并的旧槽位。旧版卡缺身份时，只使用该任务唯一、已确认成功且顺序读回一致的播放器替换回执补充身份；证据不足保留原记录。异步读取后重新核对会话 epoch，避免切新对话时旧卡回流。
- 另一条 `commit_queue` 留在“未返回”源于内部重复检查插入进度后，结束回执只尝试替换末行。`AgentTaskStore` 现在定位最后一条同名 running 行原位更新，保留真实的其它已完成调用。

涉及 `AgentDomain.kt`、新增 `AgentResultCards.kt`、`AgentToolLoop.kt`、`AgentTaskStore.kt`、`MediaControllerPlaybackTools.kt` 和 `NativeAiPet.kt`。待新包人工核对：覆盖安装后重开原对话卡片合并；新一轮制作并播放相同曲序仅一张成品卡、提交进度正常完成；不同曲序或插播结果仍独立保留。未新增或运行自动化测试。

## 执行步骤自动折叠（2026-11-11）

`ChatTranscriptRows.kt` 将同一任务内连续工具记录投影为操作组；用户消息、助手普通说明、最终回复和成品卡仍按原顺序独立显示。`PetMessage.taskPending` 传递真实任务生命周期，`NativeAiPetComponents.kt` 显示中文摘要、步骤数、状态和展开箭头：执行时默认展开，后续普通消息到来或任务结束自动收起；手动收起不会被每个新步骤重新打开。展开详情限高 240dp 并可滚动，旧对话默认收起。无额外模型请求，不改变实际工具执行。

操作组使用任务 ID 和首条进度的稳定 key；历史展开不会强制跳到底部，只在用户仍跟随最新内容时自动跟随新进度。步骤中的无结果、需调整、失败、未返回保留原回执，不统一伪装成功。助手说明不会因带有 progressIndex 被折进工具组。

双卡及折叠改动已一起完成 `assembleRelease`，并通过签名、16KB 对齐、压缩包完整性、内嵌原生库对照及 diff 检查：[新版 APK](../../android-native/release-apks/Pipo-0.4.11-40-chat-progress-20261111-181529-arm64.apk)，`app.pipo.nativeapp`、`0.4.11 (40)`、arm64-v8a、约 59.0 MB，含当前未提交源码。[构建日志](../../output/goal-agent-20261111/chat-ui-assemble-release.log)、[交付说明及人工核对路径](../../android-native/release-apks/Pipo-0.4.11-40-chat-progress-20261111-181529-arm64.json)。未新增/运行自动化测试，未进行模拟器、真机或真实模型复测；构建和源码检查不能代替折叠、滚动和旧记录恢复的设备运行证据。原生库本次未改，复用前一份已构建产物。最终 APK、mapping、日志及既有回滚包保留，无可确认无用的临时文件。

## 消息时间线、交付折叠和动画（2026-11-11）

修正 `AgentTaskStore`、`NativeAiPetState`、`NativeAiPet`：新补充与进度共享持久 `timelineOrder`，用户插话按出现位置显示；回执替换保留原位置，最终回复/卡片另标终态，重启可恢复。旧数据没有插入顺序时不能恢复未知的精确位置，保留原进度顺序并把旧补充置于已存工作记录之后，避免重新藏在回合最上方。进度窗口满 64 条后不再拒收，转为保留最近记录并优先保护未结束步骤。

`ChatTranscriptRows`、`NativeAiPetComponents` 使用不可变消息快照作为更新触发，覆盖组内回执变化；发送消息、重新打开和“回到最新”恢复跟随，用户拖动看历史可暂停。交付时汇总全部过程为“上 N 条工作消息”，最终回复/成品及中途用户消息不隐藏；手动展开恢复原位置的明细，同任务重试后的新交付重新收起。旧的逐工具折叠仍用于执行阶段。

折叠入口参照用户提供的 Codex 截图，改为灰色摘要、图标、细分隔线和箭头；步骤展开/收起有高度与淡入淡出，箭头旋转，整段工作记录有消息淡入淡出及位置过渡。中途补充的同一任务语义对照 [OpenAI Docs 的 Queue/Steer 说明](https://developers.openai.com/blog/mastering-codex-remote-for-engineering)，未声称获得或复制 Codex 桌面端私有 UI 实现。

最终 [APK](../../android-native/release-apks/Pipo-0.4.11-40-chat-motion-20261111-185113-arm64.apk) 为 `app.pipo.nativeapp` / `0.4.11 (40)` / arm64，约 59.0 MB，含未提交工作区源码；[Release 构建](../../output/goal-agent-20261111/chat-timeline-motion-assemble-release.log)、签名、16KB 对齐、压缩完整性、内嵌原生库对照及 diff 检查通过。详见 [交付说明和人工核对路径](../../android-native/release-apks/Pipo-0.4.11-40-chat-motion-20261111-185113-arm64.json)。没有新增或运行自动化测试，没有模拟器/真机交互或真实模型复测，不能把构建结果当作动画、滚动和重启顺序的运行证据。没有可确认需清理的临时文件；APK、mapping、验证日志和回滚包保留。

## Agent 后台持续执行（2026-11-11）

用户反馈切后台后疑似停止。源码确认原任务协调器不依赖页面生命周期，但只有音频制作 Worker 有前台执行保护，整个 Agent 的思考、联网和工具循环仍依赖进程与普通 WorkManager；首次模型请求前也没有检查点。本次没有收到对应的新诊断，因此不能据此断言该次手机停止的具体原因。

新增 `data/agent/task/AgentExecutionService.kt`，使用独立 `dataSync` 前台服务承载用户已发起的待办任务，显示“AI 正在工作”和停止入口；部分唤醒锁带超时续租，服务结束时释放。`AndroidManifest.xml` 声明服务不导出、移除最近任务卡不自动随之停止；`PipoApplication` 在回到前台时接续。`AgentTaskCoordinator` 从提交、追加要求和服务入口复用同一互斥锁及持久声明；`AgentTaskWorker` 保留为备用恢复，服务运行时不再争抢同一长期任务。任务结束自动撤销服务通知。

`AgentToolLoop` 在首次模型请求之前保存已准备的安全检查点。`AgentTaskStore` 为新任务显式记录准备期可重启标记，首次检查点写入后永久退出该豁免，旧数据默认不豁免；协调器的取消捕获覆盖声明后的准备窗口。安全检查点可续作，副作用结果未知时仍禁止重放，用户取消和新会话不因恢复重新启动旧任务。等待进度的原位更新保留 `timelineOrder`，满窗口保留最新记录。

实现参考 Android 官方的 [长任务与 JobScheduler 配额](https://developer.android.com/develop/background-work/background-tasks/persistent/how-to/long-running)、[前台服务启动边界](https://developer.android.com/develop/background-work/services/fgs/launch) 和 [dataSync 时间限制](https://developer.android.com/develop/background-work/services/fgs/timeout)。本项目 target 36；Android 15+ 的 dataSync 前台服务仍有后台总时长限制，触发系统超时后停止并保留可恢复状态，不能承诺无限后台运行或强行停止后自行唤醒。原有录音仍需满足前台启动和麦克风权限限制。

最终 [APK](../../android-native/release-apks/Pipo-0.4.11-40-background-agent-20261111-192542-arm64.apk) 为 `app.pipo.nativeapp` / `0.4.11 (40)` / arm64，约 59.0 MB，包含当前未提交源码及前述聊天改动。[稳定批次 Release 构建](../../output/goal-agent-20261111/background-agent-final-assemble-release.log)、签名、16KB 对齐、压缩包完整性、内嵌原生库对照和 diff 检查通过；产物 Manifest 与 mapping 已核对包含新服务。原生库本次未改，复用已构建产物。详见 [交付说明和手测路径](../../android-native/release-apks/Pipo-0.4.11-40-background-agent-20261111-192542-arm64.json)。

未新增或运行自动化测试，没有模拟器、真机后台/锁屏、通知停止、重启恢复或真实模型验证，构建不能证明这些行为已在设备通过。人工核对：覆盖安装 → 发起多步任务 → 检查 AI 任务通知 → 按 Home 或锁屏 → 回 App 核对进度与交付；另核对通知停止、途中补充和新会话隔离。没有可确认无用的临时文件；APK、mapping、构建/验包日志及既有回滚资料保留。

## 工具滚动、上下文、连接与网页音轨（2026-11-11）

`NativeAiPetComponents` 将工具详情改为按调用时间向下追加、在底部跟随；正文采用真实流式文本更新，取消整行位置补间和逐次更新反复定位。外层列表仅一个定位 owner，用户拖动或手动查看工作记录时暂停跟随，可“回到最新”。`ChatTranscriptRows` 保持交付前后的原始 row key，历史行在原位置作高度/透明度展开收起，不再删除重建所有邻行；隐藏行不占间距。本人消息、结果卡和最终正文外露。发送与停止合为同一按钮：执行中空输入显示停止，有有效输入显示发送，发送后恢复停止，任务结束后恢复普通发送；沿用原停止语义，未新增“暂停后自动恢复”状态。

读取实际诊断 `pipo-diagnostics-20261111-201346-177.txt`：20:11 起模型请求在约 3–5 秒内报告 `transport_connect:network`，不是 120/180 秒总请求时限；没有本次上下文超限证据。输入曾由 24972 增至 144820 tokens，但大上下文随后仍成功；最后一次成功为 148549 input / 148001 cached，约 99.63% 命中、4.43 秒。旧日志缺 DNS/TLS/代理细因，不能把这次断连归因为上下文增长。

参照官方 Codex 固定提交 [e58bf8f](https://github.com/openai/codex/commit/e58bf8f5233b51e7cd1679d947e3028c1ed91b06) 的 [完整记录与限长模型历史](https://github.com/openai/codex/blob/e58bf8f5233b51e7cd1679d947e3028c1ed91b06/codex-rs/core/src/context_manager/history.rs#L620-L680) 和 [续调前检查压缩阈值](https://github.com/openai/codex/blob/e58bf8f5233b51e7cd1679d947e3028c1ed91b06/codex-rs/core/src/session/turn.rs#L660-L786)，新增 `AgentToolOutputBudget`：大于 16KB 的工具回执原文放入同任务持久检查点 `archivedToolOutputs`，模型消息只放合法 JSON 投影和原始引用。保留调用/回执 ID、状态与原始对象类型，首尾样本明确标记非全量；`get_tool_result` 按 RFC6901 pointer 和分页读取原文，字符串默认 2000 Unicode 字符，压缩后索引和全文仍可用。新数据沿用现有任务生命周期，无独立永久缓存。

`AgentContextWindow` 将未知模型的请求预算设为 128k，明确是保守工作预算而非模型容量；压缩阈值为 90%，已有回复/推理余量仍计入。服务商报告的更小限制继续生效，一次请求内只允许一次超限压缩恢复。诊断新增消息数、模型输入 JSON 字节、工具 schema 字节、最大工具回执和投影前后字节，不记正文或密钥。完整回执不再反复带回模型，因此不能从旧包 99.63% 命中推断新版缓存指标一定更高，需实际 usage 测量。

Android Rust 传输在连接失败后丢弃聊天 HTTP 客户端，下一次有界重试使用新客户端。错误细分 DNS、TLS、代理、拒绝连接、路由不可达、重置和连接超时；Kotlin 将连接、响应格式和流式中断分别展示，不再统称断网。五次重试和未知副作用禁止重放的保护保留。重建客户端不能保证外部服务或手机路由始终可用，具体细因需要新版本诊断。

新增 `analyze_online_media`，由 `OnlineMediaAnalyzer`、`WebMediaResolver`、`WebMediaRuntime` 连接“公开文件/网页 → 实际音轨 → 临时下载 → 容器解码 → 真实声学测量”。优先获取视频的音轨；静态页面之外使用 [youtubedl-android 0.18.1](https://github.com/yausername/youtubedl-android/releases/tag/0.18.1) 提取支持平台的实际媒体 URL，不新增 FFmpeg/aria2 或电脑依赖。随包提供经过官方 SHA256 核对的 [yt-dlp 2026.10.26](https://github.com/yt-dlp/yt-dlp/releases/tag/2026.10.26) 及 EJS，Python/QuickJS 执行程序从安装后的原生库目录运行；不在首次调用临时下载脚本。SDK 运行程序独立保留，不属于用户临时音频。依赖、公开常量目录与固定资源版本由 `WebMediaRuntime` 管理；只生成固定解析参数，不接收模型提供的 shell 命令。

参考音频不注册为永久工程素材；分析后 finally 清理本次私有文件，中断遗留由原统一维护调用其 owner 的 24 小时清理。选区最多 600 秒、源下载最多 128MB、解码 PCM 最多 256MB，总处理 240 秒；原有解码/测量逻辑提取为 `LocalStudioAnalysis.measure` 共用，工程端身份复核、用户纠正和元数据写入语义保留。取消中断解析线程并尝试终止 SDK processId；派生进程清理不承诺全部成功。下载仍有逐跳公开地址检查，但 SDK 内部子请求不受自有 OkHttp DNS 规则控制，回执明确说明此边界。

能力范围为实际音轨的节拍、调性、和弦、响度和声学段落候选；语义听音及视频画面分析仍为 false。平台登录、访问令牌、DRM 或只有 HLS/DASH 分片时返回具体限制，没有接账号、PO Token 服务或分片合并。没有具体现场视频的运行结果，不能宣称已读到用户截图所指演唱会音轨。Codex 桌面界面自动访问受限，UI 参照用户截图；未声称取得其私有动画实现或测得动画参数。

最终 [APK](../../android-native/release-apks/Pipo-0.4.11-40-agent-web-media-20261111-210244-arm64.apk) 为 `app.pipo.nativeapp` / `0.4.11 (40)` / arm64，约 60.5 MB，含当前未提交源码。Android arm64 [Rust release](../../output/goal-agent-20261111/agent-reliability-final-native-release.log)、[完整 Release](../../output/goal-agent-20261111/agent-web-media-final-assemble-release.log)、签名 v2、ZIP 16KB 对齐、压缩包完整性、内嵌 Rust 库和 SDK 原生文件对照、固定解析资源及 diff 检查通过；无新增权限。新增解析器 142 个 ELF 的 LOAD 对齐均满足 16KB。整包仍含与旧包字节一致的 4KB 对齐 `libonnxruntime4j_jni.so`，所以不能声称整包通过 16KB 设备运行；详见 [ELF 静态报告](../../output/goal-agent-20261111/agent-web-media-20261111-210244-elf-alignment.json)。

没有新增或运行自动化测试，没有模拟器、真机、实际平台提取/下载/音轨分析、真实模型或连接复测。手测：覆盖安装 → 发起多工具任务核对底部追加和折叠 → 执行中输入并发送追加消息、再点停止 → 给具体公开音视频网页要求分析 0–30 秒并核对真实覆盖区间 → 按 Home/锁屏再返回 → 连接失败时导出新诊断。另核对大回执分页和压缩恢复后不重复写入。详见 [交付说明及手测路径](../../android-native/release-apks/Pipo-0.4.11-40-agent-web-media-20261111-210244-arm64.json)。删除本次 SDK 检查用 AAR/POM 和解包副本；源码内解析程序、APK、mapping、构建/验包/依赖来源/ELF 报告及旧回滚包保留。

## 原位工具记录与私有缓存修正（2026-11-11 23:26）

按用户补充重新核对真正公开的渲染代码，固定 [Codex e58bf8f 的 thread_transcript](https://github.com/openai/codex/blob/e58bf8f5233b51e7cd1679d947e3028c1ed91b06/codex-rs/tui/src/thread_transcript.rs#L129-L223)：条目按源顺序渲染，只合并兼容的连续调用，普通可见内容先结束 pending 组；[activity_group](https://github.com/openai/codex/blob/e58bf8f5233b51e7cd1679d947e3028c1ed91b06/codex-rs/tui/src/history_cell/activity_group.rs#L1-L30) 明确调用完成不改变位置。[layout 间隔](https://github.com/openai/codex/blob/e58bf8f5233b51e7cd1679d947e3028c1ed91b06/codex-rs/tui/src/transcript_view/layout.rs#L298-L306) 和 [DIM 输出](https://github.com/openai/codex/blob/e58bf8f5233b51e7cd1679d947e3028c1ed91b06/codex-rs/tui/src/exec_cell/compact.rs#L113-L127) 是终端展示规则。公开仓库未找到桌面 App/IDE webview 的 React/CSS 渲染，不能将终端空白行或 ANSI 色当成桌面 dp 或精确颜色。

`NativeAiPetComponents`、`ChatTranscriptRows` 保持事件本来顺序，只有相邻工具汇总；用户、正文或其它可见消息打断组。移除分界线、240dp 内层滚动区、额外缩进及远置状态栏，工具以淡色记录内联在对话中。使用自然方向列表；展开内容占据原时间段，不另外归拢工具。最终工作记录入口放在对应记录前，回执依稳定 `timelineOrder` 更新，普通回复和本人消息保持原位。列表统一负责间距与跟随，手动查看时保留锚点。组外 8dp、连续调用组内 4dp 是本项目按既有字号作出的 Android 取值，未声称来自 Codex 桌面测量；正文颜色保留。

用户提供的 `pipo-diagnostics-20261111-230832-625.txt` 第 2231–2232 行显示：22:56:54 两次 `analyze_online_media` 都在 5ms 内返回 `reference_cache_unavailable` / “无法创建私有参考媒体缓存”，前一步网页搜索成功。没有系统 permission denied、SecurityException 或媒体下载/解析/解码证据，不能把失败解释为用户未授予存储权限，也不能仅凭旧日志确认 mkdir 或具体校验分支。

`OnlineMediaAnalyzer.safeRoot` 原来比较完整路径的 canonical 与 absolute，可能把 Android 正常的可信父目录别名误拒。现以 App 提供的 `cacheDir.canonicalFile` 加固定子目录为锚点，允许系统父级别名，仍拒绝参考根目录和作业文件的符号链接。创建失败新增 create_root/validate_root/create_task/write_owner/io/access 阶段与布尔别名诊断，不记录私有实际路径。内部错误回执标注 `user_permission_required=false`、`repair_owner=app`，区分解析运行库缺失、本地访问与平台限制；没有新增权限，没有放宽到外部存储或更换清理范围。`GoalAgentPrompt` 约束按真实回执说明错误，不编造权限、未核实参考或擅改目标宣称完成。

最终 [APK](../../android-native/release-apks/Pipo-0.4.11-40-chat-inline-cache-20261111-232653-arm64.apk) 为 `app.pipo.nativeapp` / `0.4.11 (40)` / arm64，约 60.5 MB，含当前未提交源码。[Release 构建](../../output/goal-agent-20261111/chat-inline-cache-final-assemble-release.log)、v2 签名、ZIP 16KB 对齐、CRC、固定解析资源与 diff 检查通过；原生文件逐个与前一验证包字节相同，未重建 Rust，既有 ONNX JNI 4KB ELF 限制不变。权限与前包对比新增项为空，不能把 ZIP 对齐说成整包 16KB 设备运行通过。

未新增或运行自动化测试，没有模拟器、真机 UI/缓存失败路径、真实网页媒体或模型复测。请覆盖安装后重试原现场 URL，核对真正的 `audio_read/analysis_completed/covered_range`；若仍失败，用新日志中的 `private_cache_unavailable` 阶段定位，不清除工程、口味或要求新增存储授权。另核对时间顺序、组展开、正文间距、途中发送与停止、长文本/键盘后的跟随。详见 [交付说明](../../android-native/release-apks/Pipo-0.4.11-40-chat-inline-cache-20261111-232653-arm64.json)。本批没有可确认无用的临时产物；交付包、mapping、构建/验包日志和回滚包保留。




## 正文排版、成品卡片与自然表达（2026-11-12）

`ChatMarkdownText` 使用 CommonMark 0.24.0 AST 与 GFM 表格、删除线、自动链接扩展，接入助手正文。支持标题、粗斜体、引用、嵌套列表、分隔线、行内及块代码；正文可选中，代码可复制。两列表格按可用宽度换行，多列表格和代码横向滚动，未增加内部纵向滚动或打字/高度动画。链接仅开放 HTTP(S)，长裸 URL 简化显示但保留完整目标；HTML 显示原文，图片显示描述链接。超大、超深或超预算文档完整退回原文。

排歌与混剪卡统一紧凑深色封面布局，真实封面最多三张拼图，标题最多两行，来源曲名、歌手、版本、时长与真实试听/播放操作分层。无重播 handler 的操作回执不画假播放按钮。混剪继续使用独立 ID、文件 URI 与整轨总时长；`StudioMixPresentation` 保存紧凑的原曲身份和时间映射，新导入将来源快照嵌入资产。旧记录仅按同 workspace 的完成作业、真实产物与 render-time project_snapshot 补全，normalize/export 只沿可验证来源链继承，母带裁切使用真实 range 偏移；失败不打断可播记录，也不重置创建时间或24小时过期时间。

`PlayerViewModel` 用整轨时钟展示可确认的原曲标题、歌手、专辑与封面；歌词行、词、timingParts 和伴随行统一映射到混剪坐标，保留请求序号、取消和旧响应保护。剪切、线性变速和已知warp按真实映射处理，重叠按可验证 gain/fade 唯一主来源处理；静音、未选中及渲染范围外来源不展示。资料缺失、复杂路由/FX/自动化/冻结、逆序、未知派生和伴奏等场景不造词；不把原曲时钟用于整轨进度或歌词 seek。

`conversationVoice` 修正“成功回复由系统另行生成”的过时提示，让当前 Agent 在工作说明和最终回复中保持用户设置的性格：先说真实结果和限制，再顺着用户明确表达的话题自然接话。沿用现有五种性格，不新增固定口头禅、强制结尾或额外 persona 模型请求，不编造试听、歌曲事实和记忆写入。

最终 [APK](../../android-native/release-apks/Pipo-0.4.11-40-chat-rich-content-20261112-103837-arm64.apk) 为 `app.pipo.nativeapp` / `0.4.11 (40)` / arm64，约60.5MB，含当前未提交源码。[Release 构建](../../output/goal-agent-20261112/chat-rich-content-assemble-release.log) 用时2分59秒；v2签名、ZIP 16KB对齐、CRC、版本/ABI、固定解析资源及diff检查通过，权限新增为空。新增库的Java API引用及最终DEX核对未发现尚未转换的 List/Set/Map.of 或 Objects.requireNonNullElseGet 引用；这是静态产物检查，未声称旧系统运行通过。原生文件与前一验证包逐个字节相同，既有ONNX JNI的4KB ELF限制不变。

未新增或运行自动化测试，没有模拟器、真机、真实模型、制作音频或歌词运行复测。覆盖安装后先核对截图中的旧表格/链接，再核对新制作的原曲封面、片段切换、歌词点击seek与不同性格的完成回复。精确路径和降级边界见 [交付说明](../../android-native/release-apks/Pipo-0.4.11-40-chat-rich-content-20261112-103837-arm64.json)。已清理本批临时路径索引与重复检查摘要；交付包、mapping、日志、缓存及既有回滚资料保留。


## 语音共享记忆与音乐讨论（2026-11-12）

用户已授权按当前会话确认的方案实现：语音与聊天从现有 PetMemory、UserTasteStore、设置、任务和播放器 owner 组装同源上下文；语音启动使用历史 input，通话中按版本同步事实，逐轮归档和修订转写并避免重复执行。记忆查询与音乐讨论不误并入正在执行的任务，明确纠正绑定原任务；最新要求和已删除偏好的失效语义优先。

音乐讨论结合真实歌单/行为/用户描述作有根据的观察，用白话解释术语，保留自然追问和即时回应。扩展自然语言听感偏好，保存条件与例外并用于后续推荐；仅从明确稳定的用户原话学习，临时要求和助手推测不成为长期偏好。保存成功才确认，现有口味页面能查看和删除。

执行控制复用 android-native/agent-manifest.json 的 AGENT-13 至 AGENT-15。本轮完成实现、定点源码审查及稳定批次 Release 构建/验包；不新增自动化测试、不主动发起真实模型通话或设备操作。跨入口连续讨论、记忆准确性和语音延迟的实际运行结果列入交付说明，不用构建结果代替。


实现已接入统一的 `SharedConversationContext`：前后台聊天沿现有存储读取同源用户资料、历史与任务；Live 启动按预算发送角色标注的历史 input，运行中合并版本变化并更新口味、任务、播放器和外部历史。普通文字提交保留原有追加行为；Live 新委派独立分类为只读讨论、口味更新、新操作或精确原任务修正，分类失败不默认执行。工具层限制 discussion 与 memory_update 的可写范围，不只依赖提示词。

语音转写以 `live:call:turn` 与修订号逐轮保存，迟到片段更新原记录；同一原始来源用于显式口味工具及被动学习，保留第一次登记的顺序，避免任务重新编号绕过删除屏障。较晚删除会使旧语音来源失效，不能通过换一种描述重新写回；用户后来明确陈述使用新来源。独立源码审查发现“仅因关联任务而隐藏未被接收的迟到转写”的 P2，已改为只有实际任务文本覆盖整段语音时才去重，修复后纳入统一构建。清空会话会结束旧通话，后续拨打读取新 epoch。

自然语言 `listening_style` 保存完整短听感及条件、否定、例外，口味页可查看和删除。近期听感优先进入现有推荐短上下文，通过聊天 Agent 选曲和首页 AI 召回参与推荐，不当作无测量依据的声学阈值或确定性过滤。交流规则要求有依据地点评、白话解释、一次最多一个必要追问；临时要求不写长期偏好，保存成功才确认。

交付 [APK](../../android-native/release-apks/Pipo-0.4.12-41-live-shared-memory-20261112-161011-arm64.apk)：`app.pipo.nativeapp` / `0.4.12 (41)` / arm64，约 59.5MB，包含当前未提交源码。首轮 Kotlin 增量编译因无法解析多处仍存在的旧顶层符号失败；关闭本次增量编译后，Release 在 2分59秒内构建成功，无需修改这些旧业务符号。15个本轮 Kotlin 文件空白检查、Release/lint、签名同证书、版本/ABI、output-metadata、CRC、ZIP 16KB 对齐及新增功能 DEX 标记检查通过。原生库与前一验证包逐字节一致，无新增权限；既有 R8 Kotlin 元数据警告和 ONNX JNI 的4KB ELF限制保留，ZIP对齐不能证明16KB设备兼容。

本轮未新增或运行自动化测试，未运行模拟器、真机或真实模型通话，未安装或发布。转写稳定性使用静默/时间窗口判断，实际接话延迟、分类准确性、迟到转写处理、保存正确性与推荐听感仍待运行验证。偏好失效通知不能物理撤回模型已经收到的历史；要求严格清除时需挂断并重建通话。精确文件清单、构建/验包日志和八组手测路径见 [交付说明](../../android-native/release-apks/Pipo-0.4.12-41-live-shared-memory-20261112-161011-arm64.json)。未生成临时解包、截图或测试文件；本批交付物、证据和仍有用途的回退包保留，未发现可确认无用且可安全删除的历史产物。
