Unicode true
RequestExecutionLevel user
ManifestDPIAware true
!include "MUI2.nsh"
!include "LogicLib.nsh"
!include "x64.nsh"
!include "WinVer.nsh"
!include "${DIST}\files.nsh"
!define UNINSTALL_KEY "Software\Microsoft\Windows\CurrentVersion\Uninstall\PipoDesktop"
!define WEBVIEW_KEY "Software\Microsoft\EdgeUpdate\Clients\{F3017226-FE2A-4295-8BDF-00C3A9A7E4C5}"
!define MUI_ICON "..\..\windows\runner\resources\app_icon.ico"
!define MUI_UNICON "${MUI_ICON}"

Name "Pipo"
OutFile "${DIST}\Pipo-Setup-x64.exe"
InstallDir "$LOCALAPPDATA\Programs\Pipo"
SetCompressor /SOLID lzma
ShowInstDetails nevershow
AutoCloseWindow true
VIProductVersion "${VERSION}.${BUILD}"
VIAddVersionKey "ProductName" "Pipo"
VIAddVersionKey "FileDescription" "Pipo Windows x64"
VIAddVersionKey "LegalCopyright" "Pipo contributors"
VIAddVersionKey "FileVersion" "${VERSION}.${BUILD}"
VIAddVersionKey "ProductVersion" "${VERSION}"

!insertmacro MUI_PAGE_INSTFILES
!insertmacro MUI_UNPAGE_CONFIRM
!insertmacro MUI_UNPAGE_INSTFILES
!insertmacro MUI_LANGUAGE "SimpChinese"
!insertmacro MUI_LANGUAGE "English"

Var Stage
Var Previous

!macro CheckRunning
  System::Call 'kernel32::CreateMutexW(p 0, i 0, w "Local\PipoDesktop.Setup") p .r0 ?e'
  Pop $1
  ${If} $1 = 183
    MessageBox MB_OK|MB_ICONINFORMATION "Pipo 安装程序已在运行。"
    Abort
  ${EndIf}
  check_running:
  System::Call 'kernel32::OpenMutexW(i 0x00100000, i 0, w "Local\PipoDesktop.Running") p .r0'
  ${If} $0 != 0
    System::Call 'kernel32::CloseHandle(p r0)'
    MessageBox MB_RETRYCANCEL|MB_ICONINFORMATION "请先退出 Pipo，再点重试。" IDRETRY check_running
    Abort
  ${EndIf}
!macroend

Function .onInit
  ${IfNot} ${RunningX64}
  ${OrIfNot} ${AtLeastWin10}
    MessageBox MB_OK|MB_ICONSTOP "Pipo 需要 64 位 Windows 10 或 Windows 11。"
    Abort
  ${EndIf}
  !insertmacro CheckRunning
  SetRegView 64
  StrCpy $INSTDIR "$LOCALAPPDATA\Programs\Pipo"
  IfFileExists "$INSTDIR\*.*" 0 ready
  ReadRegStr $0 HKCU "${UNINSTALL_KEY}" "InstallLocation"
  ${If} $0 != $INSTDIR
    MessageBox MB_OK|MB_ICONSTOP "安装位置已被其他文件占用。请先检查 $INSTDIR。"
    Abort
  ${EndIf}
  ready:
FunctionEnd

Function un.onInit
  !insertmacro CheckRunning
  SetRegView 64
  ReadRegStr $0 HKCU "${UNINSTALL_KEY}" "InstallLocation"
  ${If} $0 != $INSTDIR
  ${OrIf} $INSTDIR != "$LOCALAPPDATA\Programs\Pipo"
    MessageBox MB_OK|MB_ICONSTOP "无法确认安装位置，未删除任何文件。"
    Abort
  ${EndIf}
FunctionEnd

Function EnsureWebView
  SetRegView 32
  ReadRegStr $0 HKLM "${WEBVIEW_KEY}" "pv"
  ${If} $0 == ""
  ${OrIf} $0 == "0.0.0.0"
    ReadRegStr $0 HKCU "${WEBVIEW_KEY}" "pv"
  ${EndIf}
  SetRegView 64
  ${If} $0 == ""
  ${OrIf} $0 == "0.0.0.0"
    DetailPrint "正在准备 Microsoft Edge WebView2…"
    InitPluginsDir
    File /oname=$PLUGINSDIR\MicrosoftEdgeWebview2Setup.exe "${DIST}\MicrosoftEdgeWebview2Setup.exe"
    ClearErrors
    ExecWait '"$PLUGINSDIR\MicrosoftEdgeWebview2Setup.exe" /silent /install' $0
    ${If} ${Errors}
    ${OrIf} $0 != 0
      MessageBox MB_OK|MB_ICONINFORMATION "WebView2 未能安装。Pipo 会继续安装，使用 QQ 音乐扫码登录前请联网重试。"
    ${EndIf}
  ${EndIf}
FunctionEnd

Section "Pipo" Main
  SetShellVarContext current
  Call EnsureWebView
  CreateDirectory "$INSTDIR"
  GetTempFileName $Stage "$INSTDIR"
  Delete "$Stage"
  SetOutPath "$Stage"
  File /r "${APPDIR}\*"
  SetOutPath "$INSTDIR"
  IfFileExists "$INSTDIR\app\*.*" 0 activate
    GetTempFileName $Previous "$INSTDIR"
    Delete "$Previous"
    ClearErrors
    Rename "$INSTDIR\app" "$Previous"
    IfErrors failed
  activate:
    ClearErrors
    Rename "$Stage" "$INSTDIR\app"
    IfErrors rollback
    StrCpy $Stage ""
    WriteUninstaller "$INSTDIR\Uninstall.exe"
    WriteRegStr HKCU "${UNINSTALL_KEY}" "DisplayName" "Pipo"
    WriteRegStr HKCU "${UNINSTALL_KEY}" "DisplayVersion" "${VERSION}.${BUILD}"
    WriteRegStr HKCU "${UNINSTALL_KEY}" "InstallLocation" "$INSTDIR"
    WriteRegStr HKCU "${UNINSTALL_KEY}" "DisplayIcon" "$INSTDIR\app\Pipo.exe"
    WriteRegStr HKCU "${UNINSTALL_KEY}" "Publisher" "Pipo"
    WriteRegStr HKCU "${UNINSTALL_KEY}" "UninstallString" '"$INSTDIR\Uninstall.exe"'
    WriteRegDWORD HKCU "${UNINSTALL_KEY}" "NoModify" 1
    WriteRegDWORD HKCU "${UNINSTALL_KEY}" "NoRepair" 1
    SetOutPath "$INSTDIR\app"
    CreateShortcut "$SMPROGRAMS\Pipo.lnk" "$INSTDIR\app\Pipo.exe"
    CreateShortcut "$DESKTOP\Pipo.lnk" "$INSTDIR\app\Pipo.exe"
    ${If} $Previous != ""
      !insertmacro RemoveAppFiles "$Previous"
    ${EndIf}
    Exec '"$INSTDIR\app\Pipo.exe"'
    Goto done
  rollback:
    ${If} $Previous != ""
      Rename "$Previous" "$INSTDIR\app"
    ${EndIf}
  failed:
    MessageBox MB_OK|MB_ICONSTOP "无法更新 Pipo，请退出正在运行的程序并检查可用空间。"
    Abort
  done:
SectionEnd

Function .onInstFailed
  SetOutPath "$TEMP"
  ${If} $Stage != ""
    !insertmacro RemoveAppFiles "$Stage"
  ${EndIf}
  RMDir "$INSTDIR"
FunctionEnd

Section "Uninstall"
  SetShellVarContext current
  Delete "$DESKTOP\Pipo.lnk"
  Delete "$SMPROGRAMS\Pipo.lnk"
  !insertmacro RemoveAppFiles "$INSTDIR\app"
  Delete "$INSTDIR\Uninstall.exe"
  DeleteRegKey HKCU "${UNINSTALL_KEY}"
  RMDir "$INSTDIR"
SectionEnd
