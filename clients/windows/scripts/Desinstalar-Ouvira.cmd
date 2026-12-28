@echo off
setlocal
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0uninstall-ouvira.ps1" %*
set EXITCODE=%ERRORLEVEL%
if not "%EXITCODE%"=="0" (
  echo.
  echo A desinstalacao foi interrompida (codigo %EXITCODE%).
  pause
)
exit /b %EXITCODE%
