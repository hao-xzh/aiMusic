# Called by build.ps1 after a successful x64 Release build.
$ErrorActionPreference = 'Stop'
$release = "$Root\build\windows\x64\runner\Release"
$dist = "$Root\build\windows-installer"
$stage = Join-Path $dist "stage-$([Guid]::NewGuid().ToString('N'))"
[void][IO.Directory]::CreateDirectory($stage)
try {
    # Stage only shipping files. Never include intermediate objects, PDBs,
    # local preferences, a WebView profile or the rest of the checkout.
    Get-ChildItem -LiteralPath $release -File | Where-Object {
        $_.Name -eq 'Pipo.exe' -or ($_.Extension -eq '.dll' -and $_.Name -ne 'onnxruntime.dll')
    } | Copy-Item -Destination $stage
    Copy-Item -LiteralPath "$release\data" -Destination $stage -Recurse
    # An incremental build may leave retired assets in the previous release.
    $stagedModels = Join-Path $stage 'data\flutter_assets\assets\models'
    if (Test-Path -LiteralPath $stagedModels -PathType Container) {
        Remove-Item -LiteralPath $stagedModels -Recurse -Force
    }
    Copy-Item -LiteralPath "$Root\windows\LICENSE","$Root\THIRD_PARTY_NOTICES.md" -Destination $stage
    $crt = Get-ChildItem -Path "$env:VCToolsRedistDir\x64\Microsoft.VC*.CRT" -Directory |
        Sort-Object Name -Descending | Select-Object -First 1
    if (-not $crt) { throw 'MSVC x64 CRT 文件缺失。' }
    Get-ChildItem -LiteralPath $crt.FullName -Filter '*.dll' | Copy-Item -Destination $stage -Force
    $required = @(
        'Pipo.exe', 'flutter_windows.dll', 'pipo_apple_bridge.dll',
        'msvcp140.dll', 'vcruntime140.dll', 'vcruntime140_1.dll',
        'just_audio_windows_plugin.dll', 'audio_service_win_plugin.dll',
        'WebView2Loader.dll', 'flutter_inappwebview_windows_plugin.dll', 'flutter_secure_storage_windows_plugin.dll',
        'data\icudtl.dat', 'data\app.so', 'data\flutter_assets\AssetManifest.bin'
    )
    foreach ($name in $required) {
        $file = Join-Path $stage $name
        if (-not (Test-Path -LiteralPath $file -PathType Leaf) -or (Get-Item -LiteralPath $file).Length -le 0) {
            throw "安装包缺少 $name"
        }
    }
    $inventory = foreach ($file in (Get-ChildItem -LiteralPath $stage -File -Recurse)) {
        $relative = $file.FullName.Substring($stage.Length + 1)
        if ($relative -match '["$]|[\r\n]' -or $file.Extension -in '.pdb','.log','.pem','.key','.env') { throw "不可打包的文件 $relative" }
        if ($file.Extension -in '.exe','.dll') {
            $headers = & dumpbin.exe /nologo /headers $file.FullName
            if (-not ($headers -match '8664 machine')) { throw "$relative 不是 x64 文件" }
        }
        [PSCustomObject]@{ Path = $relative; Bytes = $file.Length; SHA256 = (Get-FileHash -LiteralPath $file.FullName -Algorithm SHA256).Hash }
    }
    $inventory | ConvertTo-Json | Set-Content -LiteralPath "$dist\inventory.json" -Encoding UTF8
    # Remove only files we ship. Uninstall never recursively deletes user data.
    $remove = @('!macro RemoveAppFiles Dir')
    foreach ($row in $inventory) { $remove += '  Delete "${Dir}\' + $row.Path + '"' }
    $remove += Get-ChildItem -LiteralPath $stage -Directory -Recurse | Sort-Object { $_.FullName.Length } -Descending |
        ForEach-Object { '  RMDir "${Dir}\' + $_.FullName.Substring($stage.Length + 1) + '"' }
    $remove += @('  RMDir "${Dir}"', '!macroend')
    [IO.File]::WriteAllLines("$dist\files.nsh", [string[]]$remove, [Text.UTF8Encoding]::new($true))
    $versionLine = Select-String -LiteralPath "$Root\pubspec.yaml" -Pattern '^version:\s+(\d+\.\d+\.\d+)\+(\d+)\s*$'
    $version = $versionLine.Matches[0].Groups[1].Value
    $build = $versionLine.Matches[0].Groups[2].Value
    $webview = "$dist\MicrosoftEdgeWebview2Setup.exe"
    Get-VerifiedFile 'https://go.microsoft.com/fwlink/p/?LinkId=2124703' $webview
    Invoke-Checked 'makensis.exe' @('/V3', '/INPUTCHARSET', 'UTF8', "/DVERSION=$version", "/DBUILD=$build", "/DAPPDIR=$stage", "/DDIST=$dist", "$PSScriptRoot\Pipo.nsi")
    $setup = Join-Path $dist 'Pipo-Setup-x64.exe'
    (Get-FileHash -LiteralPath $setup -Algorithm SHA256).Hash | Set-Content -LiteralPath "$setup.sha256" -Encoding Ascii
    Write-Host "已生成 $setup"
} finally {
    if (Test-Path -LiteralPath $stage) { Remove-Item -LiteralPath $stage -Force -Recurse }
}
