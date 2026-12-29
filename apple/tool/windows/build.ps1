#Requires -Version 5.1
[CmdletBinding()]
param([switch]$Bootstrap)

$ErrorActionPreference = 'Stop'
$Root = (Resolve-Path -LiteralPath "$PSScriptRoot\..\..").Path
Set-Location -LiteralPath $Root
. "$PSScriptRoot\toolchain.ps1"

Write-Host '[1/4] 准备 Windows x64 编译工具'
Initialize-Compiler
Initialize-Sdk
$env:CARGO_TARGET_DIR = "$Root\build\pipo_native\cargo"
$Native = "$Root\build\pipo_native\windows"
[void][IO.Directory]::CreateDirectory($Native)
Write-Host '[2/4] 解析锁定依赖并编译音频引擎'
& flutter.bat pub get --enforce-lockfile
if ($LASTEXITCODE -ne 0) {
    # Flutter creates symlinks for plugins. Without Developer Mode, make
    # directory junctions only for the plugins resolved by this project.
    $pluginsFile = "$Root\.flutter-plugins-dependencies"
    if (-not (Test-Path -LiteralPath $pluginsFile)) { throw '无法获取 Flutter 依赖。请检查网络后重试。' }
    $plugins = (Get-Content -LiteralPath $pluginsFile -Raw -Encoding UTF8 | ConvertFrom-Json).plugins.windows
    $links = "$Root\windows\flutter\ephemeral\.plugin_symlinks"
    [void][IO.Directory]::CreateDirectory($links)
    foreach ($plugin in $plugins) {
        if ($plugin.name -notmatch '^[a-z][a-z0-9_]*$') { throw '无效的插件目录名。' }
        $link = Join-Path $links $plugin.name
        if (-not (Test-Path -LiteralPath $link)) {
            [void](New-Item -Path $link -ItemType Junction -Target $plugin.path)
        }
    }
    Invoke-Checked 'flutter.bat' @('pub', 'get', '--enforce-lockfile')
}
# ZIP archives and Git checkouts without symlinks expose native/Cargo.lock
# as a link target string. Use the real shared lock without editing the tree.
$Shared = Join-Path $Root '..\android-native\native-bridge'
if (-not (Test-Path -LiteralPath "$Shared\src\lib.rs" -PathType Leaf)) {
    throw '请保留 aiMusic 完整源码，apple 与 android-native 两个目录需要放在一起。'
}
$CargoInput = Join-Path $Root 'build\pipo_native\windows-manifest'
[void][IO.Directory]::CreateDirectory($CargoInput)
$manifest = [IO.File]::ReadAllText("$Root\native\Cargo.toml")
$manifest = $manifest.Replace('[lib]', "[lib]`npath = `"../../../native/src/lib.rs`"")
[IO.File]::WriteAllText("$CargoInput\Cargo.toml", $manifest, [Text.UTF8Encoding]::new($false))
Copy-Item -LiteralPath "$Shared\Cargo.lock" -Destination "$CargoInput\Cargo.lock" -Force
Invoke-Checked 'cargo.exe' @('rustc', '--manifest-path', "$CargoInput\Cargo.toml", '--lib', '--locked', '--release', '--target', $Target, '--crate-type', 'cdylib')
$bridge = 'pipo_apple_bridge.dll'
Copy-Item -LiteralPath "$env:CARGO_TARGET_DIR\$Target\release\$bridge" -Destination $Native -Force
$exports = & dumpbin.exe /nologo /exports "$Native\$bridge"
foreach ($symbol in @('pipo_apple_bridge_invoke', 'pipo_apple_bridge_free')) {
    if (-not ($exports -match "\b$symbol\b")) { throw "音频引擎缺少 $symbol" }
}
Write-Host '[3/4] 构建 Pipo Release'
$buildArgs = @('build', 'windows', '--release', '--no-pub')
# The original desktop OAuth client ID is public. Never accept a secret here.
$qqClient = if ($env:PIPO_QQ_CLIENT_ID) { $env:PIPO_QQ_CLIENT_ID } else { '100497308' }
if ($qqClient -cnotmatch '^[0-9]+$') { throw '请填写 QQ 网站应用的公开客户端 ID。' }
$buildArgs += "--dart-define=PIPO_QQ_CLIENT_ID=$qqClient"
if ($env:PIPO_WECHAT_APP_ID) {
    if ($env:PIPO_WECHAT_APP_ID -cnotmatch '^wx[0-9a-fA-F]{16}$') {
        throw 'PIPO_WECHAT_APP_ID 格式不正确，请只填写微信网站应用的公开 AppID。'
    }
    $buildArgs += "--dart-define=PIPO_WECHAT_APP_ID=$env:PIPO_WECHAT_APP_ID"
}
Invoke-Checked 'flutter.bat' $buildArgs
Write-Host '[4/4] 检查运行库并创建安装程序'
& "$PSScriptRoot\package.ps1"
