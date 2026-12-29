# Project-local Flutter SDK and build tools. No changes to the user's
# default Rust toolchain, Flutter channels, system policy, or Git settings.
$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
$FlutterVersion = '3.41.6'
$FlutterDigest = 'e30303d47ab13c17e0388303ade1a8a24bfe5698b4a28494e6cbee25fc073022'
$Toolchain = '1.95.0-x86_64-pc-windows-msvc'
$Target = 'x86_64-pc-windows-msvc'
$Tools = Join-Path $env:LOCALAPPDATA 'PipoBuild\Tools'
[void][IO.Directory]::CreateDirectory($Tools)

function Invoke-Checked([string]$Command, [string[]]$Arguments) {
    & $Command @Arguments
    if ($LASTEXITCODE -ne 0) {
        throw "$Command 执行失败，退出码 $LASTEXITCODE。请查看上方的第一条错误。"
    }
}

function Get-VerifiedFile([string]$Url, [string]$Path, [string]$SHA256 = '') {
    $temporary = "$Path.$([Guid]::NewGuid().ToString('N')).exe"
    try {
        $curl = Join-Path $env:SystemRoot 'System32\curl.exe'
        if (Test-Path -LiteralPath $curl) {
            Invoke-Checked $curl @('--fail', '--location', '--retry', '3', '--proto', '=https', '--output', $temporary, $Url)
        } else {
            Invoke-WebRequest -UseBasicParsing -Uri $Url -OutFile $temporary
        }
        if ($SHA256) {
            if ((Get-FileHash -LiteralPath $temporary -Algorithm SHA256).Hash -ne $SHA256) {
                throw '下载的文件校验失败，请检查网络并重试。'
            }
        } else {
            $signature = Get-AuthenticodeSignature -LiteralPath $temporary
            if ($signature.Status -ne 'Valid' -or $signature.SignerCertificate.Subject -notmatch '(^|, )O=Microsoft Corporation(,|$)') {
                throw '无法验证 Microsoft 文件签名，已停止安装。'
            }
        }
        Move-Item -LiteralPath $temporary -Destination $Path -Force
    } finally {
        if (Test-Path -LiteralPath $temporary) { Remove-Item -LiteralPath $temporary -Force }
    }
}

function Install-Tool([string]$Id, [string]$Override = '') {
    if (-not $Bootstrap) { throw "缺少构建工具 $Id。" }
    if (-not (Get-Command winget.exe -ErrorAction SilentlyContinue)) {
        throw '需要“应用安装程序”。请在 Microsoft Store 更新 App Installer，或直接使用包含安装程序的完整包。'
    }
    Write-Host "正在准备 $Id。请按系统提示确认安装。"
    $options = @('install', '--exact', '--id', $Id, '--source', 'winget')
    if ($Override) { $options += @('--override', $Override) }
    Invoke-Checked 'winget.exe' $options
    $env:Path = "$env:Path;$([Environment]::GetEnvironmentVariable('Path','Machine'));$([Environment]::GetEnvironmentVariable('Path','User'))"
}

function Find-VisualStudio {
    $vswhere = "${env:ProgramFiles(x86)}\Microsoft Visual Studio\Installer\vswhere.exe"
    if (Test-Path -LiteralPath $vswhere) {
        & $vswhere -latest -products '*' -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 Microsoft.VisualStudio.Component.VC.CMake.Project -property installationPath
    }
}

function Initialize-Compiler {
    $vs = Find-VisualStudio
    if (-not $vs) {
        Install-Tool 'Microsoft.VisualStudio.2022.BuildTools' '--wait --passive --norestart --add Microsoft.VisualStudio.Workload.VCTools --includeRecommended'
        $vs = Find-VisualStudio
    }
    if (-not $vs) { throw '请在 Visual Studio 安装程序中添加“使用 C++ 的桌面开发”、MSVC、CMake 和 Windows SDK。' }
    $dev = Join-Path $vs 'Common7\Tools\VsDevCmd.bat'
    $lines = & "$env:SystemRoot\System32\cmd.exe" /d /c "call `"$dev`" -no_logo -arch=x64 -host_arch=x64 && set"
    if ($LASTEXITCODE -ne 0) { throw '无法载入 Visual Studio x64 编译环境。' }
    foreach ($line in $lines) {
        if ($line -match '^([^=]+)=(.*)$') { [Environment]::SetEnvironmentVariable($Matches[1], $Matches[2], 'Process') }
    }
    if (-not $env:WindowsSdkDir -or -not $env:VCToolsRedistDir) { throw '缺少 Windows SDK 或 MSVC x64 运行库。请通过 Visual Studio 安装程序补齐。' }
    $clangDirs = @($env:LIBCLANG_PATH, "$env:ProgramFiles\LLVM\bin", "$vs\VC\Tools\Llvm\x64\bin")
    $clang = $clangDirs | Where-Object { $_ -and (Test-Path -LiteralPath "$_\libclang.dll") } | Select-Object -First 1
    if (-not $clang) {
        Install-Tool 'LLVM.LLVM'
        $clang = "$env:ProgramFiles\LLVM\bin"
    }
    if (-not (Test-Path -LiteralPath "$clang\libclang.dll")) { throw '未找到 64 位 LLVM 的 libclang.dll。' }
    $env:LIBCLANG_PATH = $clang
    $env:CLANG_PATH = Join-Path $clang 'clang.exe'
    $env:CMAKE_POLICY_VERSION_MINIMUM = '3.5'
}

function Initialize-Sdk {
    if (-not (Get-Command git.exe -ErrorAction SilentlyContinue)) { Install-Tool 'Git.Git' }
    if (-not (Get-Command rustup.exe -ErrorAction SilentlyContinue)) { Install-Tool 'Rustlang.Rustup' }
    if (-not (Get-Command nuget.exe -ErrorAction SilentlyContinue)) {
        Get-VerifiedFile 'https://dist.nuget.org/win-x86-commandline/v6.14.0/nuget.exe' "$Tools\nuget.exe"
        $env:Path = "$Tools;$env:Path"
    }
    $env:Path = "${env:ProgramFiles(x86)}\NSIS;$env:ProgramFiles\NSIS;$env:Path"
    if (-not (Get-Command makensis.exe -ErrorAction SilentlyContinue)) { Install-Tool 'NSIS.NSIS' }
    Invoke-Checked 'rustup.exe' @('toolchain','install',$Toolchain,'--profile','minimal','--no-self-update')
    $env:RUSTUP_TOOLCHAIN = $Toolchain
    $sdkRoot = Join-Path $Tools "flutter-$FlutterVersion"
    $sdkBin = Join-Path $sdkRoot 'flutter\bin'
    $known = Get-Command flutter.bat -ErrorAction SilentlyContinue
    if ($known) {
        $versionFile = Join-Path (Split-Path $known.Source) 'cache\flutter.version.json'
        if ((Test-Path -LiteralPath $versionFile) -and ((Get-Content -LiteralPath $versionFile -Raw | ConvertFrom-Json).frameworkVersion -eq $FlutterVersion)) {
            $sdkBin = Split-Path $known.Source
        }
    }
    if (-not (Test-Path -LiteralPath "$sdkBin\flutter.bat")) {
        Write-Host "正在下载 Flutter $FlutterVersion Windows SDK，首次构建耗时较长。"
        $stage = Join-Path $Tools ([Guid]::NewGuid().ToString('N'))
        [void][IO.Directory]::CreateDirectory($stage)
        try {
            $archive = Join-Path $stage 'flutter.zip'
            Get-VerifiedFile "https://storage.googleapis.com/flutter_infra_release/releases/stable/windows/flutter_windows_$FlutterVersion-stable.zip" $archive $FlutterDigest
            Invoke-Checked "$env:SystemRoot\System32\tar.exe" @('-xf', $archive, '-C', $stage)
            Remove-Item -LiteralPath $archive
            Move-Item -LiteralPath $stage -Destination $sdkRoot
        } finally {
            if (Test-Path -LiteralPath $stage) { Remove-Item -LiteralPath $stage -Recurse -Force }
        }
    }
    $env:Path = "$sdkBin;$env:Path"
    $env:FLUTTER_ROOT = Split-Path $sdkBin
    $env:FLUTTER_SUPPRESS_ANALYTICS = 'true'
    $env:DART_SUPPRESS_ANALYTICS = 'true'
    $env:CI = 'true'
}
