# 在 Windows 上安装 Pipo

适用系统为 Windows 10、Windows 11 的 x64 版本。安装位置为当前用户的 `%LOCALAPPDATA%\Programs\Pipo`。首次使用请登录自己的音乐账号。

## 双击安装

1. 右击 ZIP，选择「全部解压」。建议使用较短的本机路径，例如 `D:\Pipo`。
2. 在完整的 aiMusic 仓库里打开 `apple` 文件夹，双击 **[Install-Windows.cmd](../Install-Windows.cmd)**。不要从压缩包预览窗口里单独运行脚本。
3. 看到 Pipo 窗口即可使用。旧版本正在运行时，先正常退出，再点「重试」。

完整包中，安装程序与校验文件和脚本放在同一层。已有编译好的程序时，会跳过开发工具，按当前用户安装。QQ 音乐扫码需要 WebView2。如果电脑缺少它，安装过程中会用微软签名的引导程序联网补装，详见 [Microsoft 的 WebView2 分发说明](https://learn.microsoft.com/microsoft-edge/webview2/concepts/distribution)。

当前安装包没有商业代码签名。请只使用可信来源的文件，核对提供者给出的 SHA-256。随包的校验值可以识别传输损坏，无法单独证明发布者身份。请勿关闭 Windows 安全防护。

## 只有源码时

GitHub 的「Code → Download ZIP」和 `git clone` 取得的都是源码。请保留完整目录结构，`apple/native` 与 `android-native/native-bridge` 共用引擎源码和 Cargo.lock。使用同一个入口即可构建并安装，第一次会耗费较多时间和磁盘空间。请保持网络连接并留意系统授权提示。建议至少预留 30 GB，安装编译工具可能需要管理员确认。

构建脚本复用已安装的工具，缺少时通过 Windows 程序包管理器安装 Git、Visual Studio 2022 C++ Build Tools、LLVM、Rustup 和 NSIS。Flutter 3.41.6 按官方归档的 SHA-256 校验，Rust 使用 1.95.0 的 MSVC x64 工具链。构建使用仓库内的 Dart 和 Rust 锁文件。工具缓存在 `%LOCALAPPDATA%\PipoBuild\Tools`，现有 Flutter SDK 和默认 Rust 工具链保持不变。

开发者如只需生成安装包，在仓库的 `apple` 目录打开 Windows PowerShell，运行下列命令。

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\tool\windows\build.ps1 -Bootstrap
```

命令只影响本次脚本进程。去掉 `-Bootstrap` 可要求预先备好系统编译工具。结果在 `build\windows-installer\Pipo-Setup-x64.exe`，同目录提供 SHA-256 和安装文件清单。要制作可直接安装的完整包，将这个 EXE 和同名的 `.sha256` 一起放到干净的 `apple` 目录，保留 `tool\windows` 和 `Install-Windows.cmd`。不需要分发 `build`、`.dart_tool`、`.git`、本机账号文件或编译工具。

Windows 版沿用原桌面工程的 QQ 网站客户端标识。维护者可通过 `PIPO_QQ_CLIENT_ID` 指定自己的公开客户端 ID，`PIPO_WECHAT_APP_ID` 为可选的微信网站应用标识。请勿传入客户端密钥或个人令牌。

## 遇到问题

- **找不到 winget**　从 Microsoft Store 更新「应用安装程序」，然后重试。已经有完整包时无需 winget。
- **缺少 C++ 工具**　在 Visual Studio Installer 中检查「使用 C++ 的桌面开发」、MSVC、CMake 和 Windows SDK。可参考 [Flutter 的 Windows 开发环境说明](https://docs.flutter.dev/platform-integration/windows/setup)。
- **无法生成插件链接**　请将源码解压到本机 NTFS 磁盘。受管理设备不允许目录链接时，使用预编译的完整包。
- **文件校验不通过**　重新取得同一版本的完整压缩包，不要混用不同版本的 EXE 与校验文件。
- **安装未完成**　窗口会保留失败原因，可查看 `%TEMP%\Pipo-Windows-Install.log`。日志可能含本机路径，如需分享请先去除个人信息。

## 更新和卸载

先退出 Pipo，再双击新版本的安装入口。程序和用户数据分开保存。通过「设置 → 应用」卸载时会清理程序文件及快捷方式，保留音乐账号、偏好和缓存。需要清除账号时，请先在 Pipo 内退出登录。源码构建工具独立于播放器安装程序，卸载播放器不会移除其他项目可能在使用的工具。

## 维护者构建

[Windows 工作流源码](../tool/windows/windows.yml)以模板形式保留在工具目录，当前仓库没有启用该工作流。本地构建和安装不依赖 GitHub Actions。模板仅定义手动触发方式。输入收件人的 X.509 公钥证书（DER 文件的 Base64 文本），工作流将安装程序、校验值和文件清单打成 ZIP，并用 OpenSSL CMS 加密。只上传加密附件，保留 1 天。请在收件人本机保存私钥，切勿将私钥提交到仓库或粘贴到工作流输入框。

下载附件并解压外层 ZIP 后，使用与证书对应的私钥恢复安装包。

```sh
openssl cms -decrypt -binary -inform DER -in Pipo-x64.cms -inkey recipient.key -out Pipo-Windows.zip
```
