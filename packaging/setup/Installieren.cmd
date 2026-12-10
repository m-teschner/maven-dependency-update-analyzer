@echo off
"%SystemRoot%\System32\WindowsPowerShell\v1.0\powershell.exe" -NoLogo -NoProfile -ExecutionPolicy Bypass -File "%~dp0mdua.ps1" install
if errorlevel 1 (
    pause
    exit /b 1
)
