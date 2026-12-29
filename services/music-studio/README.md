# Pipo 本地制作工作站

工程与作业数据默认保存到 `/Volumes/soft/Claudio-data/studio`；使用 `PIPO_STUDIO_DATA_ROOT` 可指定另一个绝对路径。服务与 Android 播放队列分离，工程保存素材、轨道、片段、音符、tempo map 和非破坏性编辑修订。

## 工程协议

`ProjectStore` 使用 SQLite 事务保存快照、历史位置和操作回执。`apply/undo/redo` 必须携带 `project_id`、`expected_revision`、`operation_id`。相同操作 ID 和参数返回原回执；改变参数复用 ID 会失败。版本冲突应先读取最新工程再制定操作，不能盲目覆盖。撤销/重做同样产生递增修订。

`project.py` 是唯一时间转换与工程校验 owner：960 PPQ；tempo map 以精确分数累积，最终转换采样帧时才取整。所有素材路径相对数据根，原文件不得原地改写；路由拒绝悬空目标和环。

## 验证边界

2026-11-09：工程模型和存储已完成源码检查及 Python 语法编译。尚未执行保存重开、并发冲突、撤销重做和变速位置的运行验证；此记录不代表运行、音频产物、试听或设备验收通过。后续稳定批次继续补充已授权层级的检查。

开发执行状态仅保存在 [DJ / 制作 Manifest](../../android-native/dj-manifest.json)，需求以[专业制作规划](../../docs/development/pro-music-production-plan.md)为准。

## 安装与配对

要求 Python 3.11+，当前作业隔离实现使用 macOS/POSIX 进程组。本机已将服务以 editable 方式安装到 `/Volumes/soft/Claudio-data/studio/.venv`；新环境在本目录执行 `pip install -e .`。`pipo-studio serve` 默认只监听 `127.0.0.1:4341`；手机使用受控局域网时显式传 `--host 0.0.0.0`。`pipo-studio pairing` 在本机终端显示配对令牌，不要将它粘贴到公开日志。令牌也可通过 `PIPO_STUDIO_TOKEN` 指定，至少 24 字符。

除 `/healthz` 外，API 均要求 `Authorization: Bearer <token>`。`POST /v1/uploads?filename=...` 接受原始文件流；`POST /v1/tools` 接受 `{tool, project_id, expected_revision, operation_id, arguments}`；`GET /v1/artifacts/media/...` 和 `renders/...` 下载实际文件。上传不等于工程导入，作业接受不等于完成，生成建议操作不等于已应用。

## 作业恢复

SQLite 队列保存提交快照、进度、结果和具体失败。取消、超时和结束都会清理作业进程组；工作站重启将遗留运行作业标记为 `interrupted`。重试复用原快照，产物位于新的 attempt 目录，不覆盖原工程。查询 `get_job` / `list_jobs` 后才能判断终态；`retry_job` 仅允许明确可重试的失败或取消/中断。若工程已有新修订，先读回再决定是否应用建议操作。

服务入口、令牌鉴权、持久队列和进程边界已做源码及语法检查。HTTP 配对、上传、断线、取消、超时、重启恢复尚未运行验收；当前不宣称这些行为已通过。

## 素材导入与 MIDI

上传后调用 `import_audio`，传 `path`，可选择 `create_track: true` 或现有 `track_id`。作业产出新的浮点 WAV、源信息和 `proposed_operations`。通过 `apply_job_result` 在原修订上应用，随后 `get_waveform` 获取分桶峰值。原素材和处理中间文件不会作为已完成结果发布。导入限制 1 小时/1 GiB PCM，单次 PCM 内存读取上限 128 MiB；更大作品可拆分素材。

`import_midi` 导入同步 type 0/1 的 PPQ MIDI，保留 CC、pitch bend、SysEx 和未知事件。空工程默认采用源 tempo map；已有工程默认保留当前 tempo，并明确提示。`export_midi` 使用当前音符、工程 tempo/拍号/轨道名，原始导入事件仍保存在工程中。异步 type 2 和 SMPTE 明确返回不支持，不静默转换。

`edit_midi` 支持按音轨、区间和音符 ID 移调、音阶约束、量化、swing、固定种子人性化、删除音符与追加 CC/滑音/触后。锁定音轨拒绝批量改写，超音域使整批失败；未编辑的原始 MIDI 事件保持不变。这些编辑只生成建议操作，仍需应用并可撤销。

基础环境已在数据盘虚拟环境安装 NumPy、SciPy、SoundFile、Mido、FastAPI、Uvicorn 及 imageio-ffmpeg（提供 FFmpeg 可执行文件）。[imageio-ffmpeg 官方说明](https://github.com/imageio/imageio-ffmpeg)区分 Python 包与所附 FFmpeg 构建；部署分发时保留各自许可。依赖安装不代表解码、重采样、MIDI 往返或音频听感已通过。本批仅完成源码/语法检查。

## 素材库

`search_assets` 按当前工程的名称、标签、音色文本、收藏和已记录的 BPM/调性检索。`tag_assets` 返回可撤销的元数据修改；`preview_asset` 返回真实素材文件。`remove_assets` 拒绝移除仍被片段或采样器引用的资产，仅修改当前修订登记，不删除历史修订需要的文件。

素材库已完成源码和语法检查；搜索、预听与撤销联动尚未运行验收。

## 结构分析

`analyze_audio` 流式处理真实 PCM，提供采样峰值、RMS、DC、静音与能量曲线，以及起音、BPM/拍点、chroma 调性/三和弦和能量变化候选。所有音乐结构候选标记方法、启发式置信度及待复核；声学能量不等于人声检测。位置以绝对源采样帧表示，可通过 `correct_analysis` 修正拍点、BPM、调性和段落，保留原估计。当前单次最多 20 分钟、2 亿采样值，候选抽样会显式标记。

结构分析仅完成源码/语法检查，未验证分析精度、性能或真实作品质量。

## 变速与移调

`stretch_pitch` 对指定素材帧范围调用 [Pedalboard time_stretch](https://spotify.github.io/pedalboard/reference/pedalboard.html#pedalboard.time_stretch)，支持独立速度/半音、共振峰保持和局部 warp 标记。速度 2 表示时长减半；映射点包含所选范围首尾，坐标以采样帧表示。局部处理保留预卷及 10ms 边缘混合，成品记录实际映射。原声保留，结果作为新资产应用。安装 `.[plugins]` 提供此后端，缺失时明确返回不可用。

变速与移调仅完成源码/语法检查；延迟、边界、极端参数与人声音质需要实际回听验收，当前没有听感通过结论。

## Android AI 工具连接

Android 新增 `get_studio_capabilities` 与 `studio_tool`，调用同一工作站协议。令牌由 AndroidKeyStore 加密，工程快照在 App 私有目录缓存；断线后的缓存明确标记不是当前修订。作业受理显示“已受理”，不会当作渲染完成。配对、上传与下载接口已接线，工作台 UI 在后续项提供入口。

所有现有 AI 工具经统一 `ToolObservation` 返回具体错误码、阶段、失败对象、脱敏异常/原因及修复方向；托管搜索失败单独反馈。曲名统一直弯撇号，完整乐队署名优先匹配，Agent 和播放器二次校验共用规则。旧 21 个工具的注册/分派及 Kotlin PSI 静态检查已通过；包含新工作站工具与 UI 的 Android Kotlin 编译已通过。本轮没有运行或复测原排歌场景。

## 分轨与转录模型

`list_models` 读取数据根 `models/registry.json`，`separate_stems` 使用已登记 Audio Separator 模型，`transcribe_notes` 使用已登记 Basic Pitch 模型。安装 extras `.[separation]` / `.[transcription]`，再按具体模型官方说明将权重、YAML 及配套文件放到数据盘；当前未安装这两个推理包、未下载新权重，也未执行分轨或转录。

登记格式为 JSON 数组，每项包含 `id, backend, path, files, version, source, license`；`backend` 为 `audio_separator` 或 `basic_pitch`，`path/files` 为数据根下相对路径。分轨项另需 `stems`，名称须与实际模型输出相同。示例结构如下，尖括号内容须替换为实际选择，不能作为可用模型声明：

```json
[{"id":"chosen-model","backend":"audio_separator","path":"models/<model-file>","files":["models/<model-file>","models/<config-file>"],"version":"<actual-revision>","source":"<official-source>","license":"<verified-model-terms>","stems":["Vocals","Instrumental"]}]
```

返回声部名来自登记并与实际输出路径核对，不从任意文件名猜测。分轨格式/长度不对齐或包含 NaN 即失败；转录保留原始 MIDI/音符 CSV、置信度及滑音数据。`edit_stems` 将同组素材对齐放到独立轨，支持指定轨道静音/独奏和等长替换。输出质量仍需回听。

## 采样、编曲与录音

`detect_slices` 支持起音、拍点、等分、手工和已提供的歌词候选边界；`edit_audio_clips` 非破坏地重复、移动、倒放、增益和淡化，跨 tempo map 的自动重复逐个换算时长。`map_sampler` 用 MIDI 触发真实素材切片，提供 one-shot/gate/loop、力度、包络、choke 和移调；不支持的 MIDI 控制会返回警告。

`compose_parts` / `arrange_sections` 生成可编辑鼓、贝斯、和弦与旋律，包括固定种子、拍号、和弦连接、fill、swing、微时序、参考与锁定轨。不是把文字或已有曲单当成新歌；生成音符随后由 `render_song` 执行实际渲染。单次编曲最多 128 小节、32 段、16000 音符，内置九种算法音色不依赖商业音源。既有区间默认不覆盖，定点替换须明确选择。

`register_take` / `select_take` 管理已导入录音；`compose_vocals` 从多个 take 的指定源范围建立独立 comp 轨。`edit_vocals` 提供逐区间音高/时间/增益修整和独立和声素材；`repair_audio` 提供 DC、去嗡、保守去爆点、频谱降噪、去齿与噪声门，保留原声。录音延迟偏移为显式元数据，未做外置设备校准。

可选 `.[recording]` 提供工作站本地 PortAudio 输入。`list_audio_inputs` 枚举实际设备；`record_take` 需要用户明确启用麦克风，支持倒数、循环 take 和设备中断原因。取消或中断后的已写 WAV 可由 `recover_recordings` 找回。当前没有安装该可选录音包，也没有请求/使用麦克风。Android 工作台支持导入录音，不将其标成手机实时录音。

## 效果、路由和渲染

数据盘虚拟环境已安装 Pedalboard 0.9.26。`scan_plugins` 只加载 `plugins/registry.json` 白名单；每项使用 `id,path,kind,version`，可选 `plugin_name,identifier`，其中 `path` 是实际插件绝对路径、`kind` 为 `effect` 或 `instrument`。未登记任何商业插件，也未加载或验证第三方插件。VST3/AU 的许可与激活由所选插件决定。

`set_fx_chain` 支持高低通/搁架/峰值 EQ、压缩、门限、去齿、混响、延迟、饱和、宽度、限幅和侧链；效果项形如 `{id,kind,params,bypass,mix}`，外部项为 `kind: external` 并指定 `plugin_id`，预设可用 Base64 `preset_data` 或 `plugins/presets/` 中的合法预设文件。`set_routing` 校验轨道/总线/发送和侧链无环。侧链单独处理所需输入，独奏不会把检测信号混入主输出。

`write_automation` 使用 `{target,points:[{tick,value,curve}]}`，目标为 `gain_db`、`pan`、`fx.<effect_id>.<parameter>`；增益与声像采样级插值，FX 参数每 128 帧更新，侧链检测每 64 帧更新。这是当前精度边界，不称所有插件参数采样级自动化。

`render_song` / `render_preview` 生成浮点 WAV，可选区间/轨道/尾音和同起点 stems。默认保留 2 秒尾音，可明确配置 0–30 秒；插件声明更长尾音时不足会报错。当前单次最多 600 秒、64 轨、单轨 PCM 128MiB，每轨最多两个独立侧链源。超限会要求缩小范围；浮点主混超 0dBFS 会提示降低增益/母带处理，不静默削波。`freeze_track` 依据源数据、内容终点、总帧数及实际输入范围复用，变更后重渲染；解冻可撤销。

`measure_audio` 记录 LUFS、真峰值、LRA、RMS、DC、静音与双声道相关。`normalize_master` 要求明确目标 LUFS/真峰值/LRA，使用两遍处理并重新测量编码后的 WAV，可指定采样率、16/24 位和 dither。`compare_versions` 生成相同范围的等响 A/B，不代替审美选择。

## DAW 交换与工程交付

`save_daw_project` 生成固定 ReaScript、媒体、MIDI 与 CUE。使用 `PIPO_STUDIO_REAPER` 指定可执行程序；没有可用程序/桌面会话时返回 `not_run` 和脚本，只有实际保存重开并读回才称 `.rpp` 已保存。白名单插件映射还需要 `reaper_fx_name,reaper_fx_ident,reaper_parameter_indices`。内置合成器、未映射 FX/预设及特殊 MIDI 会明确报告，不能保证与原生工作站声音等价。当前没有执行 REAPER。

`export_deliverables` 输出主混/可选母带、对齐分轨、可选人声/伴奏组合、MIDI、工程 ZIP 和交付 JSON。`archive_project` 收集实际媒体与经验证的插件预设状态，不复制插件/模型本体或凭据。`restore_project` 只恢复到相同采样率/声道的空工程，限制 ZIP 路径、条目和解压容量；插件缺失可使用未失效冻结轨。通用 WAV/MIDI/CUE 可交给 Ableton/Simpler 等继续制作，没有宣称支持 `.als` 往返。

## AI 制作与使用路径

Android：**设置 → AI 与偏好 → 歌曲制作工作台**。配对后新建工程，导入音频/MIDI/录音；编辑区提供真实轨道时间线、波形、钢琴卷帘、鼓格及对象表单，混音区改增益/声像/静音/独奏。作业受理后查询到完成，再应用建议操作；成品下载后可试听，离线快照明确标旧。离开页面释放试听播放器。

AI 自行选择工具及顺序。`plan_song`、`produce_song`、局部音频/MIDI 编辑都是可选能力；使用整曲计划工具时，模型把简报转换为调性、声部、段落和结构化约束。支持排除声部、锁定轨道、音域和时长上限，不认识的约束拒绝而非悄悄忽略。`revise_song` 只接受指定轨道的对象编辑，保留修订前后真实渲染；待听候选默认最多 3 个。用户实际选择后 `record_preference` 保存项目内偏好，可撤销。

`analyze_render_audio` 无 provider 时只返回本地测量和人工试听路径。可选 `audio-review.json` 定义 HTTPS `endpoint,model,token_env,max_bytes`；适配器 POST 本项目协议 `{schema_version,model,audio:{mime_type,data_base64},task,focus}`，要求服务返回 `{audio_consumed:true,summary,segments?}`。这是需用户自行配置的适配协议，不代表任意现有模型 API 自动兼容。上传素材需要明确许可，最大 16MiB，不跟随重定向；收到实际分析后仅标记模型分析完成，不把它当作用户试听通过。

## 本批验证与未验证项

2026-11-09 本批交付了 50 个制作作业入口及 12 个直接工程/作业工具。静态解析已核对所有入口对应真实函数；全部 Python 源码语法编译与 Ruff F/E9 检查通过。独立源码审查发现的冻结范围、侧链依赖、预设归档、录音恢复分页、制作约束和变速重复问题已修正。Android 使用本机已有 JDK 执行 `:app:compileDebugKotlin --offline` 成功，未打 APK、签名或发布。

以上为 2026-11-09 13:10 的源码交付边界；当时未运行工作站、App 或 REAPER。随后用户明确授权本地启动、完整调用工具并制作一首歌，运行结果如下。未新增自动化测试。

### 本地代表作品：午后航线

2026-11-09，通过本机 `127.0.0.1:4341` 的真实 HTTP 工具接口完成：`open_project → plan_song → apply_job_result → produce_song → apply_job_result → set_fx_chain / set_routing / write_automation → render_song → export_deliverables → apply_job_result`。长作业均查询到 `completed`，没有把受理回执当作完成。随后在独立空工程执行 `restore_project → apply_job_result → render_song`，并上传、重新导入导出的 MIDI。

- 作品：96 BPM、A 小调、4/4；前奏 4 小节、主段 8 小节、副歌 8 小节、尾奏 4 小节。鼓组 288、贝斯 56、和弦 113、旋律 94 个音符，共 551 个；另有空间混响总线。包含贝斯侧链、混响发送、旋律延迟和音量包络。
- [母带 WAV](../../../Claudio-data/studio/renders/master-4975b666-b9da-4645-8fc2-ac05120d1867/master.wav)：62.89975 秒、48 kHz、双声道、24-bit；实测 -15.83 LUFS、-1.71 dBTP、LRA 7.9 LU，满足本次 -16 LUFS / -1.5 dBTP 目标与已声明容差。
- [MIDI](../../../Claudio-data/studio/renders/d70c96e3-f118-49fe-8230-4698f7bfd850.mid)：中文轨名、551 个音符的起拍/音高/力度/通道、96 BPM 与 4/4 逐项核对通过。真实 `import_midi` 作业也保留了中文轨名和全部音符；导出使用 UTF-8，导入默认 UTF-8，非 UTF-8 文件回退 Latin-1 并提示核对。
- [交付清单及五条分轨](../../../Claudio-data/studio/runs/20261109-first-song/delivery.json)：与主混、母带均为 3,019,188 帧；逐块读取全部分轨样本，均为有限值且非静音。分轨是各轨及混响返回的输出，含路由效果。
- [可恢复工程 ZIP](../../../Claudio-data/studio/renders/d91a2c0d-5e5c-4d89-a910-4c93f47a90c2-project.zip)：源工程 `26c4cd7b-ec92-4850-ad85-ff8e88d78bd4`。音频基于 revision 15 渲染，ZIP 包含登记成品后的 revision 16。已恢复到独立工程 `a90641d2-7e1f-49f8-9ee1-691325c9d9b9`，重新渲染的 3,019,188 帧与导出原混音逐样本最大差异为 0。

本次运行暴露并修复了三个问题：[jobs.py](pipo_studio/jobs.py) 中短作业完成后的进程组回收竞态及异常诊断、[metering.py](pipo_studio/metering.py) 中最终重采样产生的真峰值越限、[midi.py](pipo_studio/midi.py) 中中文轨名导出失败和导入乱码。[errors.py](pipo_studio/errors.py) 与 [capabilities.py](pipo_studio/capabilities.py) 同步补齐脱敏原因与编码参数说明。原失败的效果链、母带和 MIDI 导出路径已用修复后的 worker 重新执行成功；受影响的工程恢复和 MIDI 导入通过。相关 Python 语法检查通过，本轮不涉及 Android 源码，因此复用此前 Kotlin 编译结果。

[实际调用和作业回执](../../../Claudio-data/studio/runs/20261109-first-song/)保留失败原因及成功结果。此次由本地客户端提交结构化计划并编排工具，未验证 Android 聊天模型自主规划、手机配对、原排歌失败场景或全部 50 个作业入口。未运行 REAPER、第三方插件、分轨/转录模型、麦克风或真机，未进行模型听评和专业人工听评，`listening_verified` 仍为 `false`。后续可在工作台导入/编辑/试听这份工程；声学指标通过不代表主观音乐质量通过。

### 双歌曲采样作品：月光折返

用户随后要求采样已有歌曲，并让模型自行决定一首英文、一首中文及制作方式。通过当前会话的 `gpt-6.1-sol` 选定 [Billie Eilish《ocean eyes》](https://music.apple.com/us/song/ocean-eyes/1440899467) 和 [邓丽君《月亮代表我的心》](https://music.apple.com/us/song/1442222789)，并给出 [8 个采样窗口与完整 18 小节编排](../../../Claudio-data/studio/runs/20261109-sampled-song/model-plan.json)。本机原来的模型网关未运行，因此此处验证的是模型决策与本地工具执行，未验证 Android App 的模型连接。原料为 Apple 官方约 30 秒试听中的短片段，包含原曲伴奏，未分离为纯人声；不能据此推定商业采样许可。

真实链路为 `import_audio → analyze_audio → detect_slices → stretch_pitch → map_sampler → apply_project_ops → set_fx_chain → write_automation → render_song → export_deliverables → apply_job_result`。中文切片 67 次、英文切片 36 次，17/18 小节两源都有触发，另有 167 个鼓音符。模型采用 76 BPM、轻微变速、部分中文切片移调及跨源问答/叠加，没有使用原曲整段顺序排播。原曲 BPM、调性仍是低置信度分析候选，参数选择不表示已通过听评。

- [采样版母带 WAV](../../../Claudio-data/studio/renders/master-022e3891-dd91-4f3b-841c-14950ad1bc23/master.wav)：56.842104 秒、48 kHz、双声道、24-bit；实测 -16.07 LUFS、-1.77 dBTP、LRA 4.0 LU，通过本次 -16 LUFS / -1.5 dBTP 目标复测。
- [分轨与交付清单](../../../Claudio-data/studio/runs/20261109-sampled-song/sample_delivery.json)：三条独立声部及一条总线打印，与主混均为 2,728,421 帧，全部样本有限且非静音。总线打印已包含三条声部，接入 DAW 时不要再与三条声部相加。
- [MIDI](../../../Claudio-data/studio/renders/b5c01be6-d560-4416-9a2f-c97098607a46.mid) 和 [工程 ZIP](../../../Claudio-data/studio/renders/001892dd-3094-4bd1-b134-43b55e5421c2-project.zip)：中文轨名与 36/67/167 音符读回一致，ZIP CRC 通过；工程 `f5ccb712-9189-4d52-9c5b-ab4801009763` 已登记成品至 revision 19。此采样包未另行恢复重渲染；前述原创工程已完成恢复重渲染验证。

本次修正 [sampler.py](pipo_studio/sampler.py) 中 Gate 释放起点：note-off 早于后续 choke 时，应从 note-off 释放。使用本工程中文 C1 真实事件局部运行核验，note-off 第 99,474 帧，释放 576 帧（12 ms），第 100,050 帧起归零，早于下次 choke 第 113,684 帧；完整采样曲已使用修复后的源码渲染。Python 语法检查通过。淡出自动化首次请求低于允许的 -100 dB 时，工具返回具体字段和范围，修正参数后完成；没有改变硬限制。

保留 [采样运行记录](../../../Claudio-data/studio/runs/20261109-sampled-song/)、两首官方试听、派生采样、成品及工程。清理范围仅为这两次制作已终态作业的中间 mix/detector WAV 和一次性客户端字节码；其它既有产物、引用素材和有效回执保留。两首交付均未进行主观听评，`listening_verified=false`。


### 聊天 Mixtape 接通（2026-11-09）

聊天 Agent 可独立调用素材传递、任意已安装制作工具、成品交付和播放。工具选择、顺序、参数与是否继续修改由模型根据对话和真实回执决定；`plan_actions` 和整曲计划工具均不是必经步骤。`prepare_mixtape_audio` 取得确定版本的完整音频并传到已配对工作站，上传不自动导入或剪辑。工程按工作站和对话绑定，后续要求“把这版再短一点”等编辑继续使用原工程；旧成品保留。

长作业保存当前工具轮、调用参数、操作 ID、作业 ID 和结果状态。任务等待后继续把真实结果交回模型，不自动串联应用、渲染或发布。上传和工程修改可用原操作身份重放；`retry_job` 使用 `expected_attempt` 防止断线重放多跑一次。系统停止同一会话中的可恢复 Worker 时保留检查点；无法确认执行结果的播放操作不自动重放。

`deliver_studio_mixtape` 核对已完成渲染作业、已应用素材、工程修订及 WAV 格式，下载成独立版本。聊天成品卡提供试听和主播放器播放；只要求试听不会授权内容编辑，指定的版本不存在时不会播放最新版。普通渲染音频保留自身身份，不冒充原生 Mixtape 接缝。

主要源码：Android 的 `AgentToolLoop.kt`、`StudioReceiptCodec.kt`、`AgentTaskCoordinator.kt` / `AgentTaskStore.kt` / `AgentTaskWorker.kt`、`StudioChatSources.kt`、`StudioMixtapeDelivery.kt`、`MusicStudioClient.kt`、`PipoGraph.kt`，以及 `AgentDomain.kt`、`NativeAiPet*`、`PipoNativeApp.kt` 的成品卡；服务端为 `service.py`、`jobs.py`、`capabilities.py`、`media.py`。

本地真实 HTTP 核验完成音频上传/回执读回/重复上传去重、身份冲突与未授权拒绝、导入并应用、裁取 5 秒后渲染并应用、重复编辑仅产生一次修订，以及成品下载和 WAV/工程元数据核对。[核验记录](../../../Claudio-data/studio/runs/20261109-chat-mixtape/verification.json)保留实际工程和作业 ID。独立源码复核发现的中间动作误完成、取消丢状态、试听误授权、错误版本回退及重试重复执行问题已修正；Android Kotlin 编译与修改范围 Python 语法检查通过。未新增自动化测试。

手机验收路径：设置 → AI 与偏好 → 歌曲制作工作台完成一次配对；回到 AI 聊天要求制作 Mixtape，等待工作站完成；点击成品卡“试听”或“播放”；继续要求局部修改并对比旧版。电脑服务需使用手机可达的地址，默认 `127.0.0.1` 只用于本机验证。手机配对、真实聊天模型自主连续调用、后台中断恢复、旧版切换和播放器联动尚未运行验证；上述本地 HTTP 和编译结果不代表这些路径已通过，也不代表音乐听感通过。


用户随后要求交付 APK，本批已按现有签名生成 [Pipo 0.4.11 / 40 arm64 Release APK](../../android-native/release-apks/Pipo-0.4.11-40-chat-mixtape-20261109-164226-arm64.apk)（58,732,384 字节，含当前未提交改动）。原生 arm64 Rust release 编译和 `:app:assembleRelease --offline` 成功；`apksigner verify` 的 v2 签名校验通过，`aapt` 读回包名 `app.pipo.nativeapp`、版本 `0.4.11` / `40`、ABI `arm64-v8a`。构建存在 R8 Kotlin 元数据兼容及 Gradle 弃用警告，未据此宣称设备行为通过。未安装到真机或发布到外部平台。保留对应 mapping 和产物元数据；仅删除本次已完成预览的临时混音 WAV 及一次性工作检查点，原始素材、正式音频、核验记录和其它用途未明的旧产物均保留。


### Android 手机本地制作（2026-11-09）

用户要求新增工具也放进手机后，执行默认值改为 Android 本地，不再以配对电脑作为前置。`MusicStudioClient` 统一转到 App 私有目录的本地工程、持久作业和媒体；电脑工作站保留为显式可选。工程、当前工程 ID、待确认请求和聊天结果按执行空间隔离。已有远程素材不会伪装成手机文件。聊天模型仍自由选择工具和处理顺序，AI 推理及在线歌曲来源继续使用 App 原有在线服务，这不等于整个 App 离线运行。

本地实现覆盖原有 50 个作业工具入口与 12 个直接工程/作业入口：媒体导入和素材库、分析/校正、真实四声部分离、切片/采样/音频编辑、保调变速/移调、MIDI/编曲与九种内置乐器、多轨混音/总线/发送/侧链/自动化/冻结、录音 take/人声编辑、响度/母带/A-B、导出和归档。普通多轨渲染、导入、计量、母带及版本比较使用有界分块和磁盘缓存；不会将不到一分钟的单缓冲容量冒充整曲长度上限。局部音频修复和采样器缓冲仍受明确内存预算限制，超限返回错误。

实现位置为 Android `data/studio/local/` 的工程/作业、音频/效果、MIDI/编曲、媒体/分析/分轨、母带/交付/人声模块；`native-bridge/src/studio_transform.rs` 新增可取消的 Signalsmith 流式变速/移调 JNI。`VocalSeparator.kt` 复用已有 UMX 模型掩码输出人声、鼓、贝斯和其他四轨，原有接缝调用参数及默认行为保留。`MusicStudioScreen.kt` 默认显示手机制作，电脑连接折叠为可选；手机麦克风权限只由用户主动点击申请，录音作业还要求 App 前台及对应前台服务。

手机能力与桌面能力的差异按实际反馈：音符转录采用 YIN 单旋律基频估计，输出 MIDI/CSV，不是 Basic Pitch 多音模型；桌面 VST/AU 二进制不能加载，使用内置效果；REAPER 只生成交换脚本与真实媒体/MIDI/CUE，没有手机桌面宿主；音频听评未配置外部模型，提供本地测量且 `listening_verified=false`。这些方法差异出现在能力与工具结果中，不能把入口数量当作专业听感验收。

手机工程与输入 WAV 的采样率范围为 8–384 kHz；母带输出为 8–192 kHz，输入更高时默认重采样至 192 kHz。普通渲染从工程起点计最多 600 秒（包含尾音）、64 轨；单作业最多运行 8 分钟，产物总量上限 4 GiB 且受实际磁盘剩余量约束，保留至少 64 MiB。以上为源码中的资源门禁，未代表真实手机达到这些极限的性能。取消、超时和进程中断保留真实终态；明确失败终态后清理本次新建输出，录音有效片段和写回结果不明确的产物保留供恢复。导入重放校验实际内容，归档恢复重建文件身份并停用旧冻结缓存。

本轮完成 Kotlin 语法/静态核对与独立源码审查，修正了上传发布与回执之间的恢复缺口、失败产物清理、归档身份迁移及采样率边界不一致。构建及 APK 核验结果在下文更新。未新增或运行自动化测试，未运行 Android 模拟器/真机，因此手机工具的完整运行、后台续作、录音权限、性能、音质和听感均未标为通过；前面的电脑 HTTP 核验不替代本地 Android 后端运行验证。

安装后手测路径：直接进入 AI 聊天，要求制作 Mixtape → 等待手机作业 → 点击成品卡试听/播放 → 对话修改局部并比较旧版本。需要手工编辑时进入设置 → AI 与偏好 → 歌曲制作工作台，确认顶部“手机本地”状态，再导入素材/编辑/查看作业；录音先在该页主动授予麦克风权限，再于 App 前台发出明确录音指令。归档恢复、取消后恢复录音、后台中断续作和长歌曲渲染仍需在实际手机验证。


本批 Android arm64 原生库 release 和 `:app:assembleRelease --offline` 均已构建成功，产物为 [Pipo 0.4.11 / 40 手机制作版 APK](../../android-native/release-apks/Pipo-0.4.11-40-phone-studio-20261109-171833-arm64.apk)（58,962,354 字节）。`apksigner` v2 签名校验通过；`aapt` 读回包名 `app.pipo.nativeapp`、版本 `0.4.11` / `40`、ABI `arm64-v8a`。包内工具协议及经 Gradle strip 后的本批原生库已核对，JNI 类名保留。构建仍有此前的 R8 Kotlin 元数据和 Gradle 弃用警告。[最终构建日志](../../../Claudio-data/studio/runs/android-local-studio-build.log)与对应 mapping/元数据保留。未安装真机、未外部发布。各代理的一次性语法检查文件已清理；当前项目没有其它可确认无用且可安全删除的产物，旧 APK、有效媒体、回执及构建缓存保留。
