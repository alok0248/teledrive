@echo off
rem ============================================================================
rem  build-teledrive.bat -- build the TeleDrive installer + portable.
rem
rem  Runs electron-builder on this folder (windows\) with the PUBLIC config
rem  (user supplies their own Telegram app key). --publish never avoids the
rem  CI auto-publish error.
rem
rem  Output: dist-public\TeleDrive-<version>-setup.exe  and  -portable.exe
rem ============================================================================
setlocal EnableExtensions
set "APP=%~dp0"

if not exist "%APP%\package.json" (
  echo.
  echo  package.json not found next to this script:  %APP%
  echo.
  pause
  exit /b 1
)

cd /d "%APP%"

if not exist "node_modules\electron-builder" (
  echo Installing build dependencies...
  call npm install
  if errorlevel 1 goto fail
)

echo Bumping version...
node build\bump-version.js
if errorlevel 1 goto fail

echo Building TeleDrive...
call "node_modules\.bin\electron-builder.cmd" --win nsis portable --config build/public.config.js --publish never
if errorlevel 1 goto fail

node build\prune-installers.js

echo.
echo  Done. Artifacts in %APP%dist-public :
dir /b "%APP%dist-public\TeleDrive-*-setup.exe" "%APP%dist-public\TeleDrive-*-portable.exe" 2>nul
echo.
pause
exit /b 0

:fail
echo.
echo  Build failed. See the output above.
echo.
pause
exit /b 1
