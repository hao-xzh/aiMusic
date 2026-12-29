#Requires -Version 5.1
$ErrorActionPreference = 'Stop'
$root = (Resolve-Path -LiteralPath "$PSScriptRoot\..\..").Path
$log = Join-Path $env:TEMP 'Pipo-Windows-Install.log'
$logging = $false
$exitCode = 0
try {
    try {
        Start-Transcript -LiteralPath $log -Force | Out-Null
        $logging = $true
    } catch { Write-Host '当前目录无法写日志，继续安装。' }

    if (-not [Environment]::Is64BitOperatingSystem -or [Environment]::OSVersion.Version.Major -lt 10) {
        throw '需要 64 位 Windows 10 或 Windows 11。'
    }
    $setup = Join-Path $root 'Pipo-Setup-x64.exe'
    $haveInstaller = Test-Path -LiteralPath $setup -PathType Leaf
    $haveChecksum = Test-Path -LiteralPath "$setup.sha256" -PathType Leaf
    if ($haveInstaller -ne $haveChecksum) {
        throw '安装程序或校验文件缺失，请重新完整解压。'
    }
    if (-not $haveInstaller) {
        if ($env:PROCESSOR_ARCHITECTURE -ne 'AMD64') { throw '源码构建需要 Windows x64 电脑。' }
        Write-Host '这是纯源码包。首次安装会联网准备 Flutter、Rust、Visual Studio C++、LLVM、Git 和 NSIS。'
        Write-Host '建议预留 30 GB 空间。请留意 Windows 的安装和授权提示。'
        & "$PSScriptRoot\build.ps1" -Bootstrap
        $setup = Join-Path $root 'build\windows-installer\Pipo-Setup-x64.exe'
    }

    $expected = (Get-Content -LiteralPath "$setup.sha256" -Raw -Encoding ASCII).Trim()
    if ($expected -notmatch '^[a-fA-F0-9]{64}$' -or (Get-FileHash -LiteralPath $setup -Algorithm SHA256).Hash -ne $expected) {
        throw '安装文件校验未通过，已停止。请重新下载完整包。'
    }
    Write-Host '正在安装 Pipo 到当前用户目录…'
    $proc = Start-Process -FilePath $setup -PassThru
    # Wait for setup only. Start-Process -Wait would also wait for Pipo to exit.
    $proc.WaitForExit()
    if ($proc.ExitCode -ne 0) { throw "安装已取消或失败，退出码 $($proc.ExitCode)。" }
    if (-not (Test-Path -LiteralPath "$env:LOCALAPPDATA\Programs\Pipo\app\Pipo.exe" -PathType Leaf)) {
        throw '未找到已安装的 Pipo。请查看安装程序提示。'
    }
    Write-Host 'Pipo 已安装，可从桌面或开始菜单打开。'
} catch {
    Write-Host $_.Exception.Message -ForegroundColor Red
    if ($logging) { Write-Host "本机安装日志保存在 $log" }
    $exitCode = 1
} finally {
    if ($logging) { Stop-Transcript | Out-Null }
}
exit $exitCode
