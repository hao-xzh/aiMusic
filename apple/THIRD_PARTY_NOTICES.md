# 第三方组件与内容说明

从 Pipo-Mac 并入并适配的 Windows 代码及相关组件保留[原许可](windows/LICENSE)。以下组件按各自的许可证提供，使用和再分发时请保留其要求的声明。

## 随源码提供的资源

| 组件 | 在 Pipo 中的用途 | 来源与许可 |
| --- | --- | --- |
| Inter Display | 界面字体，包含 SemiBold 和 Bold 两种字重 | [Inter](https://github.com/rsms/inter) · [SIL Open Font License 1.1](assets/licenses/inter_ofl.txt) |
| Lucide | 界面图标与矢量路径 | [Lucide](https://github.com/lucide-icons/lucide) · [ISC 与适用的 MIT 声明](assets/licenses/lucide-license.txt) |
| Open-Unmix UMX-HQ | 仓库保留四个转换并量化的 ONNX 模型，Flutter 安装包不含这些模型 | [UMX-HQ 模型记录](https://zenodo.org/records/3370489) · [上游项目](https://github.com/sigsep/open-unmix-pytorch) · [MIT](assets/licenses/open-unmix-license.txt) |

## 构建时取得的依赖

Flutter、Dart、CocoaPods 和 Rust 依赖的具体版本分别见 [pubspec.lock](pubspec.lock)、[Podfile.lock](macos/Podfile.lock) 和 [Cargo.lock](native/Cargo.lock)。源码许可不改变第三方组件的使用条件。分发编译产物前，请按实际链接的版本检查并随附所需声明、许可和对应源码。

- [ONNX Runtime](https://github.com/microsoft/onnxruntime) 仅保留原有许可记录，Flutter 客户端已移除运行库。原版本适用 [MIT 许可](assets/licenses/onnxruntime-license.txt)。
- 音频变速与变调使用 [Signalsmith Stretch](https://github.com/Signalsmith-Audio/signalsmith-stretch) 和 Signalsmith Linear，见 [Stretch](assets/licenses/signalsmith-stretch.txt)、[Linear](assets/licenses/signalsmith-linear.txt) 及 [Rust 封装](assets/licenses/signalsmith-stretch-rs.txt) 的许可。
- [Symphonia](https://github.com/pdeljanov/Symphonia) 负责音频解码，适用 [Mozilla Public License 2.0](https://www.mozilla.org/MPL/2.0/)。各组件的源码和版本可按 Cargo.lock 中的包名及版本在 [crates.io](https://crates.io/) 查阅。
- Flutter SDK、Flutter 插件及其原生组件的许可证随相应依赖提供。可通过 [pub.dev](https://pub.dev/) 查阅插件的来源与许可。
- Windows 版使用 [just_audio_windows](https://pub.dev/packages/just_audio_windows) 和 [audio_service_win](https://pub.dev/packages/audio_service_win)。构建时在临时目录修正 just_audio_windows 0.2.4 的片段时间读取、Windows 媒体事件分发和异常处理，并为 audio_service_win 0.1.1 增加系统媒体控制接口可用性检查。保留上游许可，未改动共享的包缓存。
- Windows 安装程序由 [NSIS](https://nsis.sourceforge.io/License) 生成。应用目录中的 Microsoft Visual C++ 运行库按 [Microsoft 分发条款](https://learn.microsoft.com/cpp/windows/redistributing-visual-cpp-files) 提供。QQ 音乐的扫码窗口使用 [Microsoft Edge WebView2](https://developer.microsoft.com/microsoft-edge/webview2/)。Microsoft 组件各自适用其许可。

## 音乐和第三方服务

Pipo 是独立项目，与网易云音乐、QQ 音乐、Apple 和模型服务商没有隶属或背书关系。服务名称与标志用于说明支持的来源。截图中的封面、歌名及艺人信息只用于展示软件界面，相关权利归各自权利人所有。

本仓库不提供音乐文件、平台账号、订阅权益或模型密钥。请仅处理自己有权使用的内容。使用第三方服务时，应遵守相应服务条款、版权约定和当地法律。软件的缓存、音频处理及展示功能不会扩大你已有的授权范围。
