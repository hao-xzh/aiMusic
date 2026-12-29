# QQ 音乐主版 3D 唱片架：样式与动画拆解

核查日期：2026-11-13。目标为 QQ 音乐主版 `20.9.8（21349）`，`com.tencent.QQMusic`，iPhone/iPad 通用发行包；不涉及 HD 版。本轮重点是用户截图中的封套、透视、横向拖动与转场，没有修改 Claudio 应用代码。

## 已找到唱片架的原生渲染组件和视觉参数

包内定位到以下宿主、参数桥接及对应场景资源：

`QMAdaptivePlayer3DPlaylistContentView` → `QMTekEngineEffectView` / `QMPlaylist3DParamHandler` → `qm_playlist_3d_input.json` → `qm_playlist_3d_component_graph.json` → `type: qm_playlist_3d`。

类属性类型、参数路径和 JSON 文件引用建立了这些静态对应关系，尚未构成已验证的运行调用链。

主程序还保留了编译源路径 `TekPlaylist3DComponent.cpp`、`TekPlaylist3DImageProcessor.mm`，位于 TekEngine 的 `Composition/Threepp` 和 `Render/iOS` 路径下。这些是二进制中的路径字符串，并非取得了对应 C++/Objective-C++ 源文件。

**静态证据支持采用三维封套对象、生成的书脊纹理、相机和光影来组织效果。** 几何顶点构造和运行时参数覆盖尚未读到，不能宣称已经恢复完整实现。此前按截图提出的 55°–65°只是复刻建议，不能继续当作原版角度；本轮以实际参数表为依据。

## 封套厚度和质感

主程序未加密的 `__RODATA,__cstring` 在文件偏移 `0x131afbfd` 保存了一份合法 JSON 参数规格，包含明确的 `default/min/max/step` 字段。

| 参数 | 包内声明的默认值 | 对样式的意义与边界 |
| --- | --- | --- |
| `thickness` | **0.045454545** | 明确标为“唱片厚度”；单位尚未确认，不能直接换算成屏幕像素或封面宽度百分比 |
| `lightingEnabled` | `true` | 存在半球补光开关 |
| 补光方向 / 强度 | `(0.05, 1.0, 0.8)` / **4.65** | 可调节封套的明暗层次；最终生效参数仍可能被宿主覆盖 |
| `pointLightingEnabled` | `true` | 存在点光源开关 |
| 点光源位置 / 强度 | `(0.46, 0.87, 3.2)` / **0.32** | 与立体对象的受光、投影有关 |
| `shadowEnabled` | `true` | 背景阴影开关 |
| 近端 / 远端阴影 Alpha | **0.14 / 0** | 阴影从近处向远处衰减 |
| 近端 / 远端阴影模糊 | **0.02 / 0.02** | 中文标签为“短边比例”，不是固定像素模糊半径 |
| `edgeAntialiasingEnabled` | `true` | 透明轮廓抗锯齿 |
| `opaqueEdgeAntialiasingEnabled` | `true` | 标签明确包括“书脊”，说明不透明接缝也有专门的边缘处理 |

[提取的原始参数规格](../../output/qqmusic-cd-teardown-20261113/analysis/playlist-visual-parameter-schema.json)

书脊的直接线索包括 `cannot render album spine`、`cannot render album metadata` 及 `TekPlaylist3DImageProcessor.mm`。同一组件的数据校验要求每张专辑具有本地 `coverPath`，并识别 `title`、`artist`。这些线索共同指向“从封面和文字准备纹理”的路径；尚未取得书脊裁切、字体排版、侧面 UV 和顶点生成函数，不能确定具体生成方法。

包内还保留了可读的阴影 GLSL：先把接收点变换到封套局部坐标，计算其到有方向的盒体边界的最近距离，再衰减阴影。柔化着色器采用 **25 次采样、±3 sigma 的高斯权重**，只模糊遮挡 Alpha；它不直接模糊封面颜色。该代码能解释为何需要让投影跟随封套位置和朝向，但未运行核实当前设备绑定了哪条渲染路径。

[相关字符串与内嵌着色器，保留原始文件偏移](../../output/qqmusic-cd-teardown-20261113/analysis/playlist-native-cstrings.json)

## 透视、大小和横向排列

实际打包的场景图包含以下明确值：

| 场景配置 | 值 |
| --- | --- |
| `cameraFovDegrees` | **30.0** |
| `cameraDistance` | **2.9856406** |
| `cameraNear / cameraFar` | **0.01 / 2000.0** |
| `useRenderTargetAspect` | `true` |
| `depthBuffer` | `true` |
| `renderScale` | **2.0** |
| `backgroundMode` | `transparent` |
| `bloomEnabled` | `false` |

这说明配置为相机提供了窄视角透视、渲染目标宽高比和深度缓冲。透明背景允许它与宿主播放页背景组合。是否存在运行时覆盖，仍需消费者代码或运行证据确认。

[原包场景配置副本](../../output/qqmusic-cd-teardown-20261113/analysis/bundle-resources/qm_threepp_composition/qm_playlist_3d_component_graph.json)

另外，从未加密的 `__DATA_CONST,__const` 恢复了连续 **20 条、每条 40 字节**的静态参数描述记录。每条由 key、中文标签、分组三个字符串指针及四个 float 组成，字符串与数值的关联可直接核对。

| 参数标签 | key | 记录首值 |
| --- | --- | --- |
| 唱片缩放 | `scale` | **0.74** |
| 唱片角度 | `angle` | **30** |
| 唱片间距 | `spacing` | **0.25** |
| 基础 FOV | `fov` | **32** |
| 选中间隙 | `selectionGap` | **0.52** |
| 本体 X/Y/Z | `bodyX/Y/Z` | **0 / 90 / 0** |
| 主选中 X/Y/Z | `selectedX/Y/Z` | **8 / −66 / 106** |
| 左侧选中 X/Y/Z | `leftFaceX/Y/Z` | **8 / −66 / 106** |
| 右侧选中 X/Y/Z | `rightFaceX/Y/Z` | **8 / −66 / 106** |

这张表的四个 float 高度符合“默认、最小、最大、步长”，但未取得明文结构声明或消费者代码，因此首值应称为**候选默认值**。场景相机 FOV 为 30，参数表 `fov` 首值为 32，两者同时存在，最终优先级不能擅自合并。

同理，不能把 `angle = 30` 或 `selectedY = −66` 单独视为截图中封套的最终转角。它们与本体姿态、其它轴旋转、父级变换共同作用；旋转顺序、坐标轴和实际单位尚未恢复。

[完整静态参数表及原始 float](../../output/qqmusic-cd-teardown-20261113/analysis/playlist-static-parameter-table.json)，原始文件区间 `0x0fc4bff8–0x0fc4c317`。

## 左右拖动和动画过渡

### 拖动有单独的距离映射与选中策略

明确的 JSON 规格声明：

| 参数 | 声明默认值 | 可确定的含义 |
| --- | --- | --- |
| `dragPixelsPerAlbum` | **56** | 标签为“单张拖动距离”；屏幕像素、逻辑坐标及画布缩放的换算尚未取得 |
| `dragThreshold` | **5** | 标签为“拖动阈值”；具体采用水平距离还是总位移尚未知 |
| `playButtonEnabled` | `false` | 默认不在当前封面上显示引擎内的播放按钮；不等于宿主底部没有播放按钮 |

另一份内嵌控件定义明确列出 `selectionMode` 三种选择：

- `release`：松手。
- `manual`：手动。
- `always`：始终居中。

同时有 `direction` 的正向 `1`、反向 `−1`，以及 `bindFaceAngles` 左右姿态绑定开关。没有找到当前页面实际选择了哪种模式，不能仅据此认定“松手便开始播放”。

原包 input 声明 `tap` 和 `pan`，最少一指，关闭同时识别。它没有给出减速率、甩动速度映射或吸附曲线。

[原包手势配置副本](../../output/qqmusic-cd-teardown-20261113/analysis/bundle-resources/qm_threepp_composition/qm_playlist_3d_input.json)

### 选中、摆动与详情转场分别有参数

| 动画参数 | 静态表首值 | 证据边界 |
| --- | --- | --- |
| `wobble`，选中摆动 | **2.5** | 可确认有摆动参数；不能认定是角度、振幅还是其它内部量 |
| `selectionTransitionDuration`，自动选中过渡 | **0.48** | 候选默认时长；单位及最终覆盖值未核实 |
| `detailTransitionDuration`，详情转场时长 | **0.77** | 候选默认时长；不能直接宣称实际动画耗时 770 ms |

主程序还保留了 `transitionDuration`、`transitionProgress`、`detailFadeStarted`、`detailEntered`、`detailExited`、`listTransitionCompleted`、`entryDetailShown` 等参数/事件名。由此可确认实现区分了进度、淡出、详情进出及列表过渡的概念；仅凭命名不能恢复完整状态机。

`grab`、`holdTick`、`swipeTick`、`settle`、`returnToList`、`playerLand` 也在相关字符串区域中出现，宿主桥接类含 `TekGesturePlugin`、`TekHapticController`。这些可能涉及手势、状态或触觉事件，不能全部直接解释成视觉动画片段。

### 浏览焦点与播放状态分开传递

已核实宿主相关字段包含 `pendingSelectedAlbumId`、`latestPlaybackStateJson`、`pendingAlbumScale`、`pendingEntryTransitionMode`。可读参数路径包括：

- `component.playlist.selectedAlbumId`
- `component.playlist.scale`
- `component.playlist.playbackStateJson`
- `component.playlist.entryTransitionState`
- `component.playlist.detailAreaJson`
- `component.playlist.detailTransitionEnabled`

因此，复刻时应把“浏览到/选中哪张封套”和“音频实际播放哪首”分开。包内有交互模式，并不证明当前 QQ 音乐页面会在每次划过中央时切歌。此前公开说明仍只支持“滑动浏览、点击切歌”的结论。

## 对这张截图的复刻判断

参考：[用户截图](~/Desktop/3a744f7958d5d20c29fc87d1aa3aa777.jpg)。以下属于依据包内证据形成的实现建议，不是已恢复的 QQ 音乐函数。

1. 封面正面、书脊、边缘组成同一个有厚度的对象，一起旋转和位移；书脊文字单独生成纹理。仅给平面封面加阴影，无法得到截图中的侧面厚度。
2. 用同一相机和空间坐标排列封套，处理真实遮挡；中央突出，两侧转折，远处逐层叠排。阴影跟随对象姿态变化，边缘单独抗锯齿。
3. 拖动阶段让连续位置驱动排列与姿态，松手后的选中过渡、选中摆动、详情/列表转场分别处理。不能把所有变化都套成同一段缩放动画。
4. 第一版可将已恢复的厚度、相机和距离参数作为标定依据，将 `0.48 / 0.77` 作为待核对的时长候选。不要先把这些首值当成已经实测的秒数或最终旋转角。
5. 当前 Claudio 可复用封面、队列和 `playCurrentQueueTrack`，但若目标是尽量接近原版，视觉实现应保留封套体积、独立书脊、投影、深度与连续姿态的关系。此前只用平面图层变换的建议不再足以描述原包证据。

本轮没有运行 QQ 音乐，也没有原版拖动录屏。因此惯性长度、回弹曲线、转动顺序、最终吸附时长和运行时生效值仍未验证；没有用自制演示冒充原版运行结果。

## 证据与产物

- [官方 IPA](../../output/qqmusic-cd-teardown-20261113/QQMusic-20.9.8-21349-iOS.ipa)：437,987,787 字节，全部 ZIP 条目 CRC 已通过。
- [REA 包图与安全解包证据](../../output/qqmusic-cd-teardown-20261113/analysis/rea-package-evidence.json)：inspection `ev_83a267499bfc5cca469eb0d4ece3a966d1ed2aeee4922acf6d72512c7ae4de51`；extraction `ev_9796f5a72245c9f86fb6c43acef94beeb0b8e57bd006ddcab457969e94f76f0e`。
- [REA Mach-O 证据](../../output/qqmusic-cd-teardown-20261113/analysis/main-macho-evidence.json)：`ev_c2cb9f55c76f0c87a45ba2c43d317940ebada89538c925ad9a143bc72efe4d9f`。arm64，iOS 15.0，SDK 27.1；`cryptid = 1`，加密区 `[32768, 232980480)` 覆盖主程序全部 `__text` 代码。
- 本轮只解析未加密的 `__RODATA` 字符串、`__DATA_CONST` 静态表和 Objective-C 元数据；没有把密文反编译结果当作函数证据。
- [宿主关键属性的核对记录](../../output/qqmusic-cd-teardown-20261113/analysis/playlist-host-properties.json)：确认 `effectView` 类型为 `QMTekEngineEffectView`、`pendingAlbumScale` 为 double、`gesturePlugin` 类型为 `TekGesturePlugin`。
- 相关原始资源只保留定向副本；完整 IPA 保留。本次安全解包的临时整包和空符号检索文件在证据保存后清理，项目已有其它产物保留。

官方版本依据：[App Store 主版版本历史](https://apps.apple.com/cn/app/id414603431)显示 20.9.6（2026-10-22）加入 3D 唱片架，20.9.8（11-04）继续列出；[发布说明及配图](https://tech.ifeng.com/c/8xSevXlUYua)描述横向浏览、点击切歌与传统列表切换。官方包于 2026-11-13 11:00 下载完成；对下载进程设置 `GODEBUG=http2client=0,tlsmlkem=0` 后成功，未修改系统网络配置。
