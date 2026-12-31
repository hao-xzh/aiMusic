# Pipo · Flutter

Pipo 是一款以唱片为浏览入口的音乐播放器。它把歌单、逐字歌词、播放队列和音乐助手放在同一个工作区，界面使用简体中文。iPhone、iPad、Android、Mac 和 Windows 共用本目录的 Flutter 工程。桌面端复用同一组页面，平台入口处理窗口、媒体控制、文件选择和登录。原生 Android 应用保留在 [android-native](../android-native/)。

## Windows 10 / 11 x64

请下载或克隆完整的 [aiMusic](https://github.com/hao-xzh/aiMusic) 仓库，保留 `apple/` 和 `android-native/` 的相对目录。打开 `apple/`，双击 [Install-Windows.cmd](Install-Windows.cmd)。首次从源码安装需要准备工具链。详见 [Windows 构建和安装](docs/windows.md) 与 [第三方声明](THIRD_PARTY_NOTICES.md)。

Windows 入口从 Pipo-Mac 并入。后续在本工程维护，保留同一应用目录、账号存储和播放器操作。安装脚本从共享源码生成音频 DLL，构建时在临时目录应用播放插件补丁。

## Apple 平台本地调试

在完整的 Claudio 工作区中使用 Flutter 3.41.6、Rust、CocoaPods 和 Xcode。此次使用 Apple Silicon。iOS 部署目标为 15.0，macOS 部署目标为 13.0。各端音乐平台统一为网易云音乐和 QQ 音乐。调试标识为 `app.pipo.flutter`，未绑定开发团队。

从本目录执行以下命令。Rust 静态库按 SDK 缓存在 `build/pipo_native` 下。切换机器、清理 build 目录或修改共享 Rust 源码后重新生成对应切片即可。Xcode 工程已有链接设置。

```sh
flutter pub get
rustup target add aarch64-apple-ios-sim
bash tool/build_native.sh macos
bash tool/build_native.sh ios-sim
flutter build macos --debug --no-pub
flutter build ios --debug --simulator --no-pub --no-codesign
```

可以用 `open build/macos/Build/Products/Debug/Pipo.app` 启动 Mac 版。本机性能验证使用 `flutter build macos --profile --no-pub` 和对应的 `Products/Profile/Pipo.app`，保留本地沙盒和登录存储。启动一个 iOS 模拟器后，用 `xcrun simctl install booted build/ios/iphonesimulator/Runner.app` 安装，然后用 `xcrun simctl launch booted app.pipo.flutter` 启动。若有多台设备已启动，请将两处 `booted` 换成相同的设备 UDID。

本仓库的 Mac 桌面入口在 `apple/`。网易云、音频分析和 AI 的共享 Rust 源码集中在 `../android-native/native-bridge/src`，原生服务复用该桥接库和 Cargo.lock，不能只复制 apple 子目录构建。Flutter 客户端不再加载或打包分轨模型与 ONNX Runtime。原始模型和许可保存在仓库。

### Flutter 手机界面 Android 试用包

[Android 入口](android/app/src/main/AndroidManifest.xml)与 iPhone 共用 `lib/main.dart` 和手机组件。试用包名为 `app.pipo.flutter.preview`，手机桌面名称为 `pipo`，使用本地 Android 调试签名。可与原生 Pipo 并存，账号与缓存各自独立。本次试用目标为小米 17 Ultra，只生成 arm64-v8a 包。Android 最低版本为 8.0。Android 14 起，逐字歌词会在支持 HDR 且有亮度余量时叠加原生增益图高光。其余情况下保留 Flutter 歌词。

在 `apple/` 下使用 JDK 21、Android SDK 36、NDK 29.0.14206865、cargo-ndk 和 Rust 的 `aarch64-linux-android` 目标。首次构建、清理构建目录或更新共享 Rust 源码后，先生成 Android 动态库。手机端默认使用项目已有的 QQ 音乐扫码配置，构建号只覆盖 Android 试用包。

```sh
flutter pub get
bash tool/build_android_bridge.sh
build_number=79
flutter build apk --release --target-platform android-arm64 --no-pub \
  --build-number="$build_number" \
  --split-debug-info="$PWD/../release-apks/Pipo-Flutter-Xiaomi17Ultra-0.4.34-$build_number-symbols"
```

「设置 → 播放 → 允许与其他应用同时播放」默认关闭。Android [音频焦点插件](packages/pipo_playback_focus/android/src/main/kotlin/app/pipo/flutter/focus/PlaybackFocusPlugin.kt)跟随播放引擎注册。开启并播时不向其他媒体申请独占播放，仍处理系统报告的语音录制、来电、闹钟和耳机断开。iPhone 使用同一个开关控制音乐会话的混音选项。手动暂停或断开耳机后，音乐不会因中断结束而自行恢复。

产物位于 `build/app/outputs/flutter-apk/app-release.apk`。Release 提供优化编译，签名仅供本地试用。上例使用 0.4.34 的试用构建号 79，后续交付要按实际版本和构建号分别归档 APK 与同批次的符号文件。符号文件供 `flutter symbolize` 还原对应版本的崩溃栈，无需安装到手机。Android 动态库保留从 APK 直接加载的打包方式，和 Xcode 静态库使用独立的构建目录。

### 登录与一起听的本地配置

在 `apple/.pipo.local.json` 中按需填写以下字段，构建时追加 `--dart-define-from-file=.pipo.local.json`。该文件已被 Git 忽略。也可以用 Flutter 的 `--dart-define` 单独传入各项。

- Android 手机和 iPhone 共用[扫码页与前后台处理](lib/qq_scan.dart)和[QQ 音乐登录流程](lib/qq_phone_login.dart)。手机默认采用[原生安卓版](../android-native/app/src/main/java/app/pipo/nativeapp/data/qqnative/QqHttpQrLogin.kt)已有的公开客户端 ID，两端均可通过字符串 `PIPO_QQ_CLIENT_ID` 指定已获授权的配置。iPad 和桌面端保留按配置启用的网页授权。
- 进入 QQ 音乐后可截图，在 QQ 的「扫一扫 → 相册」选择二维码并确认，再回到 Pipo。切出时暂停查询，切回时继续检查原码。二维码最多保留三分钟，过期后手动刷新。扫码过程只保存在内存中，应用进程终止后需要重新扫码。登录成功以账号验证和本地保存完成为准。
- `PIPO_WECHAT_APP_ID` 用于开启微信扫码。iPad 和桌面端均未配置两种登录方式时，应用会提示 QQ 音乐登录未配置。
- `PIPO_ROOM_ORIGIN` 是一起听服务的 HTTPS 地址。iPad 保留原有房间入口。手机和桌面端不显示一起听，本次 Android 包不包含该服务配置。

这些配置会编入应用。请勿在这里填写登录凭据、应用密钥、访问令牌或房主口令。

### 音源与推荐

- [首页和换一批](lib/app_state.dart)使用已启用且账号可用的首选平台。先按口味和可用性筛选，再优先摆放该平台的真实曲目，其他平台补齐。自动排歌和续播沿用此规则。用户点选的首曲、指定歌单或网盘、已经确认的队列和手动排序保持原意。
- QQ 音乐使用已载入的收藏、曲库、历史及按偏好歌手查询的真实曲目。换批最多查询两位歌手。QQ 没有可用收藏或历史时，可从一个已有歌单取至多 24 首作为初始候选，这一页不作为完整歌单缓存。网易云使用其日推与私人 FM。首屏需要其他平台补位时，[同曲查找](lib/engine/preferred_recordings.dart)每批最多核对六首，用曲名、艺人、版本和时长等确认，歧义时保留原曲。每个账号最多并发两次此类查询，切换账号或首选后丢弃旧结果。
- 播放器可通过[公开目录与专辑页](lib/public_artwork.dart)匿名补齐缺失的封面。查询只发送曲名、艺人和专辑等公开信息，不发送账号、凭据或音源歌曲 ID。沿用旧版已开启的动态封面偏好。只在前台播放器请求，排除本地文件、云盘和一起听。原封面、队列及播放历史不被替换。

### 手机显示和播放

- iPhone 和 Android 手机共用[横竖屏判断](lib/core.dart)。竖屏使用底部导航，横屏复用 [Mac 侧栏](lib/desktop_bar.dart)，顶部及两侧按系统安全区避让。迷你条在横屏支持拖动进度，窄屏优先保留滑动区域。欢迎、登录、设置、搜索、资料库、音乐口味和助手按剩余空间布局。
- [横屏播放器](lib/player/phone.dart)将唱片放大至左下，右侧显示歌词，聚焦时保留左侧盘沿。横屏歌单详情将歌名提到返回按钮同一行。播放页和全屏队列底部复用[桌面横向控制布局](lib/player/desktop.dart)。手机转屏时保留歌曲、选中项和歌词状态，取消基于旧视口的进行中手势。横屏可点「返回竖屏」，手机握回竖向或离开播放器后释放临时锁定。
- 手机仅在横屏将歌词字号乘以 32/34。横屏歌词列或聚焦歌词可见时保持屏幕常亮，切回竖屏、离开页面或进入后台后释放请求。手机和桌面的播放页控制栏使用专辑取色的半透明毛玻璃。手机歌单有待同步项时，详情入口放在滚轮与播放条之间。
- [各端动态背景](lib/player/backdrop.dart)与 [Mac Metal 着色器](macos/Runner/PlayerBackdrop.metal)共用四层封面运动、模糊和配色规则。长边为 192 像素，播放时独立按每秒 15 帧更新，换图用 1.66 秒交叉渐变。暂停保留当前角度，遮挡或转入后台后停绘。减少动态效果时停止运动。背景按自己的节奏绘制，歌词、唱片、滚动与飞行保持原有刷新方式。
- 普通队列优先使用完整音源。只有试听片段时，按实际播放结束事件切到下一首，单曲循环不会反复试听。平台明确返回无可用链接时继续找可播放曲目。登录或网络请求失败保留错误反馈。试听片段不作为整曲进入音频缓存、听完记录或智能衔接。
- AI 可选歌和排歌，新队列按用户的智能无缝设置播放。停用分轨、制作、编辑和自定义过渡，已保存的历史作品保留回放入口。
- 「设置 → 播放 → 智能无缝接歌」开启时，普通播放共用[选段逻辑](lib/engine/normal_transition.dart)和[预渲染调度](lib/engine/normal_seamless.dart)。在线首播可以沿用播放缓存。两首歌准备好后，播放器按人声、节拍和首尾静音选择衔接区间。原生队列确认当前歌曲、过渡和下一首原声后才应用切点。格式不支持、准备超时或曲目变动时保留原音。手动点歌从所选歌曲开始。
- iOS 与 macOS 共用 [AVQueuePlayer 音源校验和时钟](darwin/PipoSeamless.swift)。Mac 继续独立使用 PCM 输出。Android 在构建目录接入 [Media3 动态裁剪](android/just_audio_patch/com/ryanheise/just_audio/PipoClippingMediaSource.java)。更新 just_audio 版本时需复核 [Gradle 接入点](android/app/build.gradle.kts)和 iOS、macOS 的桥接声明。
- 首页与迷你条选歌后先完成唱片转场，再从下方展开控制区。自动跟唱时，当前句始终落在歌词区第一行。点歌词或唱片聚焦时，唱片下移，底部露出更多后续歌词和一小段可点的唱片上缘。迷你条上的队列从原位置展开，播放器内的队列在全屏封面上显示。浏览只改变焦点，点歌才切换，返回前对齐正在播放的唱片。
- [系统媒体会话](lib/engine/media.dart)把封面、歌曲、进度和播放动作交给 iOS 正在播放与 Android 媒体通知。岛上是否展示、可用按钮和尺寸取决于设备、系统设置和后台策略。小米按[媒体通知接入规则](https://dev.mi.com/xiaomihyperos/documentation/detail?pId=2131)由系统展示。

## 维护边界

- `lib/core.dart` 定义共用数据及接口。账号、播放源、歌单和导航由 `lib/app_state.dart` 汇总。大歌单在 `lib/catalog_cache.dart` 分开存储，按需加载。
- `lib/main.dart` 和 `lib/navigation.dart` 负责视口、路由与迷你播放条。iPad 和 Mac 共用固定左侧栏、唱片墙、资料库、播放器和队列。iPad 缩窄分屏窗口时保留侧栏，控件按可用空间和安全区调整，长按唱片可打开菜单。Mac 窄窗口播放页将进度条移到控制区第一行。
- `lib/player/` 共用歌词时序解析、封面取色与唱片架渲染。播放时钟只通知需要更新的组件。Apple 平台 HDR 通过 `darwin/PipoHDR.swift` 合成，Android 逐字高光通过 [LyricHdrSurface.kt](android/app/src/main/kotlin/app/pipo/flutter/preview/LyricHdrSurface.kt) 合成。两端在亮度余量不足时保留 Flutter 图层。
- `lib/engine/` 处理音频、缓存、推荐、智能衔接与历史作品回放。`lib/assistant/` 和 `lib/room/` 接入会话、工具、语音和一起听。原生接口位于 `darwin/PipoChannels.swift` 与 `native/src/lib.rs`。
- iOS 实机需要对应的 Rust 切片、签名、应用标识及实际使用的能力配置。模拟器和本机调试结果不代表真机 HDR、受订阅约束的播放、后台恢复和发行签名已通过。

## Mac 桌面设计

欢迎页使用动态飘带。首页、资料库、搜索、音乐口味、音乐助手和设置共用[固定左侧栏](lib/desktop_bar.dart)，切页时内容区叠化，画幅轻微回落，侧栏不参与缩放。点黑胶标志返回首页，下方依次为资料库、搜索、音乐口味和助手，设置固定在底部。侧栏与播放条共用当前专辑取色和毛玻璃，选中项有圆角高亮，悬停显示名称。

- [桌面首页](lib/browse/desktop_home.dart)与[手机首页](lib/browse/home.dart)共用投影和惯性。五张不同封面起，透明 CD 盒错开半格铺满窗口，延伸到标题栏、左栏与底栏下方。少量推荐改用横排。悬停时，盒子和正下方的无底色歌名按同一倾角上浮，移开时一同下落，文字淡出。右击或点右下角三点可打开[随专辑取色的操作菜单](lib/browse/desktop_song_menu.dart)，在原处选择目标歌单和返回。点选后从盒口抽出 CD，再放大到播放页。
- [首页推荐](lib/engine/recommendations.dart)综合当前账号的听歌行为、音乐口味、收藏、网易云日推和私人 FM。优先使用组合账号的口味档案，缺失时限于已连接的同一账号且资料完整的单来源档案。前 24 首优先尚未听过和收藏的候选，前 48 首分散艺人和封面，选择不足时逐步补位。后续位置按艺人和封面预留间隔，稀疏尾段只在互换后两处都不冲突时调整。CD 墙优先从中央显示前排推荐，拖动与选曲沿用同一套位置映射。旧首页缓存也会重新排序。
- 本地结果先展示。当前模型、地址和密钥均已配置时，首页可异步发送最多 18 首候选的序号、歌名、艺人和最多各 4 项的流派与艺人口味摘要。模型只能重排已有候选。会话内请求至少相隔 5 分钟，忽略过期、重复、格式错误和超时结果。歌单内明确点播与队列的 AI 续播保留原行为。
- [Mac 歌单首播](lib/engine/media.dart)在本机流式缓存代理上纠正误报为通用二进制或 MP3 的 FLAC 类型。系统请求部分字节而上游返回已知长度的整首时，代理按请求区间返回相符的长度和字节流。原音源继续写入完整缓存，全程不转码。遇到播放错误或持续空闲时，[播放引擎](lib/engine.dart)优先复用已完成的原音质缓存，最多自动恢复一次。只有末段到达系统报告的实际终点、650 毫秒后仍处于播放状态且未切换时，才会补一次自然切歌。暂停、跳转和换曲会撤销过期检查。
- [Mac 歌单页](lib/browse/desktop_library.dart)首次进入和切换来源时展开第一张歌单，详情返回时保留选中的封面。横排[透明 CD 盒](lib/browse/jewel_case.dart)的正面和盒脊用同一张歌单封面，透明边缘与盘面使用同色反光。鼠标悬停只抬起盒脊。点击盒脊、底部刻度或按左右键时，目标盒子一边滑向中央一边翻到正面，原盒子同步转回侧面。滚轮或触控板横滑会先收拢正面，再横向浏览盒架，经过中间的盒脊依次上浮，滚动结束后维持侧立。按住下方刻度横拖也能浏览，松手吸附到最近的盒脊，单击刻度可直接翻面。点中央封面或按回车看歌曲，点播放键原地播放。右上角可切换默认顺序和标题排序。
- [桌面播放条](lib/desktop_dock.dart)在所有带侧栏的页面复用同一套缩小 CD、当前歌词、切歌、播放、进度和队列操作。播放页只显示主唱片，控制条与首页玻璃上沿对齐并铺至窗口底边。退出时歌词和背景收至播放条，CD 落到上一页实际控件的位置。
- [全局提示](lib/main.dart)在窗口顶部安全区内居中，背景半透明，水平内边距 14、垂直内边距 7 个逻辑像素。宽度随文字变化，最长到 380 或窗口两侧各留 16 时换行。新提示直接替换旧提示，不拦截任何点击。页面内需要用户操作的重试、登录和空状态保留原位置。
- Mac 的 QQ 音乐授权暂时不可用时，[点播](lib/engine.dart)先检查当前账户的本地缓存。能使用缓存的歌可以播放，其他歌曲提示登录并保留原播放队列。
- 歌单、云盘和队列用相同的[曲目](lib/desktop_disc_catalog.dart)入口、封面、曲序、歌名、歌手和时长。歌单和云盘选中后定位 CD，队列保留点击播放和拖动排序。长按或右击时，选中的唱片移到暗色遮罩上层并保留晃动、反光和原来的手绘双线。提亮时保留已完成的描边，不再重播绕线动画。沿同一盘缘依次展开操作按钮。点空白处或按 Esc 收回。系统减少动态效果时直接切换。
- [Mac 歌单详情](lib/browse/desktop_playlist_detail.dart)打开时盒盖始终闭合，一叠 CD 从封面右侧水平抽出。首张到达主位后保持原位、角度和大小。数字环绕进度走完，后续 CD 从前一张背后逐张向右上滑出。抽出时主盘后按曲目数最多露出四层盘边，详情未返回时沿用歌单封面。后盘跟随正在滑出的唱片，到达最后一个可见位置时多余的盘边收拢。歌单封面铺满背景，只在文字和刻度附近加深，光色随浏览的歌曲变化。左上用细线分隔歌曲资料。不同宽度的 Mac 歌单详情均让 [CD](lib/desktop_disc.dart) 从右上往左下沿弧线排列，窗口变窄时缩短焦距。当前唱片轻微晃动，鼠标命中按未晃动的盘面投影计算。滚动、拖动、刻度和左右键翻看，点击唱片或按回车播放，右击操作歌曲。点「曲目」可直接定位歌曲。环绕数字表示载入与选歌的动画进度，完成段等待实际请求返回，数值不代表网络下载百分比。切歌、打开队列时保留详情，返回歌单架时才收起背景。 登录网易云后点击云盘图标直接进入同款横向唱片详情。「曲目」里可以按歌名、歌手搜索，结果保留原曲序。刷新重读云盘，返回保留之前的歌单架位置。
- [桌面播放器](lib/player/desktop.dart)复用[手机播放页](lib/player/screen.dart)的封面、取色、视频、歌词时钟和 HDR。选歌后 CD 移到歌词区下半部，旋转盘面遮住与它相交的后排歌词。Flutter 和原生 EDR 高光均按同一层次绘制。播放页使用较浅的独立角度，以可见上半圈的弦中点对齐歌词，盘面保持左远右近的倾斜，播放时约 45 秒转一圈。[Metal 背景](macos/Runner/PlayerBackdrop.metal)把同一封面以四种比例缓慢旋转、扭转、柔化并调色，切歌时交叉淡化。背景没有歌名水印。白色歌词用透明度和逐字高亮区分进度，暂停或开启减少动态效果时停止移动。暂停保留角度，继续播放时从原位转动。控制区与悬浮小播放条共用上沿，毛玻璃延伸到窗口底边，窄窗口把进度条放在控制区第一行。退出时播放页沿上沿整体缩回小播放条，唱片单独飞回当前曲目的实际缩略位置。
- 点击唱片或歌词聚焦键切换聚焦状态，双击唱片打开助手。聚焦时按 Esc 返回合并页，再按一次退出播放器。小播放条和播放页共用[弹性进度条](lib/player/elastic_controls.dart)。悬停显示时间和对应歌词。拖动时抓点按指针纵向位移等量弯起，不设高度上限，整条线随之拉伸，靠近两端仍能带起端头。松手后按横向位置跳转一次，线条阻尼回弹。
- [逐字歌词](lib/player/lyric_view.dart)复用手机时间轴。播放时当前句在歌词区首行居中放大。手机和桌面都将歌词排到 CD 后方，盘面按实际轮廓遮住相交的部分，弧线两侧继续显示。手机的 HDR 高亮同步避开盘面并保留中孔。手动浏览可回看之前的歌词。[扫色](lib/player/lyric_sweep.dart)按实际换行和文字方向逐段推进。完成的歌词保持白色直到滚出可视区，拖回先前时间点会重新计算高亮。跟随播放时按[逐行错时滚动](lib/player/lyric_cascade.dart)依次启动各行，快句缩短间隔，手动浏览时保持整列跟手。单击歌词暂缓跟随，在 2.8 秒内再点同一句跳转。
- 播放页和播放条复用同一份封面采样。Mac 将不同分辨率共用的压缩封面暂存在内存中，最多 128 份、合计 12 MiB。歌词亮部和扫色使用同一进度。支持 EDR 的屏幕在背景两侧叠加线性扩展亮度层，避开歌词和主唱片，输出随系统可用亮度变化。缩放窗口时复用同尺寸的 Metal 纹理和像素缓冲池。暂停时仅调整色调或屏幕亮度可沿用已模糊的背景。原生纹理不可用时由 Flutter 着色器绘制动态背景，缺少封面或渲染不可用时使用静态渐变。
- [播放队列](lib/player/queue.dart)从当前迷你播放条或播放页底栏上沿向上展开，下方原控制区保持可用。[横向唱片架](lib/player/shelf.dart)直接使用歌单详情的同一条三维弧线、透视、翻动节奏、指针命中和信息布局。唱片大小由展开区尺寸决定。队列以在播封面铺底，沿用专辑色玻璃，预览相邻唱片时更新歌曲资料和光色。滚动、拖动、方向键或点邻盘预览，点中央唱片或按回车播放。点「曲目」查看可排序列表，收起面板保留当前浏览位置。再次点队列键、点外侧或按 Esc 收起。
- 打开、预览、收起队列和点选当前歌曲时保留播放页封面。选中另一首后，[单向封面转场](lib/player/queue_flight.dart)从唱片架的实际投影飞向播放页，时长 770 毫秒。开启减少动态效果时跳过飞行动画。
- [音乐助手](lib/assistant/surfaces.dart)作为桌面常驻 Tab 打开。消息和输入区以整窗宽度的 80% 排布。AI 歌单复用首曲封面，合并为一张可播放的卡片，沿用已保存的曲序。
- Mac 本地签名的 Debug、Profile 和显式启用本机存储的 Release 包共用[静默恢复 QQ 音乐登录](macos/Runner/DebugQQAccount.swift)的路径。旧授权不可用时，保留资料库缓存，在设置中重新登录。macOS 14 及以上且有安全隔区时，下次扫码成功后用 CryptoKit HPKE 加密保存到本机应用沙盒，原条目不改。此后退出登录不回读旧账号。其他 Mac 沿用受保护的钥匙串。
- 仅在原账号所在的 Mac 上构建本地签名 Release 时，同时给 Flutter 传入 `--dart-define=PIPO_LOCAL_RELEASE=true` 并在 Swift 的 `SWIFT_ACTIVE_COMPILATION_CONDITIONS` 中定义 `PIPO_LOCAL_RELEASE`。本机通过 `bash tool/build_native.sh macos` 生成 arm64 静态库时，临时 Xcode 配置也使用 `ARCHS = arm64`、`ONLY_ACTIVE_ARCH = YES` 和 `EXCLUDED_ARCHS[sdk=macosx*] = x86_64`。签名使用 `Runner/Release.entitlements`，不保留 JIT 或调试器附加权限。未启用该选项的发行包及 iOS 沿用原有安全存储。

[光盘目录](https://a24.raviklaassens.com/)和[影片详情](https://a24.raviklaassens.com/production/the-invite)是本轮 Mac 版的视觉参考。参照该站[公开前端](https://a24.raviklaassens.com/_astro/Layout.astro_astro_type_script_index_0_lang.Dblq-KOl.js)的 40° 视角、双轴倾斜和两套排布，在 Flutter 中把圆形印刷面投影到屏幕。盘面、中心孔和反光分层，只有盘面跟随播放旋转。[目录与索引](lib/desktop_disc_catalog.dart)使用 Pipo 真实曲目信息，[纹理](lib/desktop_film.dart)由程序生成并复用，页面交接与色光采用 Pipo 自己的实现。没有引入影片素材或站点运行代码。
