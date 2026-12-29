@echo off
setlocal EnableExtensions DisableDelayedExpansion
title Pipo - Windows x64
set "PS=%SystemRoot%\System32\WindowsPowerShell\v1.0\powershell.exe"
if exist "%SystemRoot%\Sysnative\WindowsPowerShell\v1.0\powershell.exe" set "PS=%SystemRoot%\Sysnative\WindowsPowerShell\v1.0\powershell.exe"
if not exist "%~dp0tool\windows\install.ps1" (
  echo Extract the complete Pipo ZIP to a folder before starting setup.
  pause
  exit /b 1
)
"%PS%" -NoLogo -NoProfile -ExecutionPolicy Bypass -File "%~dp0tool\windows\install.ps1"
if errorlevel 1 (
  echo.
  echo Pipo setup did not finish. See the message above.
  pause
  exit /b 1
)
exit /b 0
