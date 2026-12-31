@echo off
rem ============================================================================
rem  stop-drive.bat -- stop the drive started by start-drive.bat.
rem
rem  Kept as its own file because "stop" is the thing people look for in a
rem  folder. It forwards straight to bin\unmount.ps1, which waits for any
rem  in-flight upload to finish before letting go (a copy that has already
rem  returned is NOT necessarily uploaded yet).
rem
rem  Usage:
rem    stop-drive.bat              stop the saved letter (default Z:)
rem    stop-drive.bat /letter:T    stop another letter
rem    stop-drive.bat /force       stop now, discarding unfinished uploads
rem    stop-drive.bat /nopause     do not wait for a key press at the end
rem    stop-drive.bat /help        this text
rem ============================================================================

setlocal EnableExtensions
title Tele2Drive - stop

set "HERE=%~dp0"
for %%I in ("%HERE%..") do set "ROOT=%%~fI"

set "LETTER="
set "UNMOUNTARGS="
set "ERRORS=0"
set "NOPAUSE="
set "ACTION=stop"

:parse
if "%~1"=="" goto parsed
set "A=%~1"
rem NOTE: set the action and keep parsing -- a goto here would skip /nopause.
if /I "%A%"=="/?"       set "ACTION=usage"
if /I "%A%"=="/help"    set "ACTION=usage"
if /I "%A%"=="/h"       set "ACTION=usage"
if /I "%A%"=="/force"   set "UNMOUNTARGS=%UNMOUNTARGS% -Force"
if /I "%A%"=="/nopause" set "NOPAUSE=1"

set "KEY=%A%"
set "VAL="
for /f "tokens=1,* delims=:" %%X in ("%A%") do (
  set "KEY=%%X"
  set "VAL=%%Y"
)
if /I "%KEY%"=="/letter" set "LETTER=%VAL%"
if /I "%KEY%"=="/l"      set "LETTER=%VAL%"

shift
goto parse

:parsed
if /I "%ACTION%"=="usage" goto usage
if not exist "%ROOT%\bin\unmount.ps1" (
  echo.
  echo  This file must stay next to the toolkit's other scripts:
  echo    %ROOT%\bin\stop-drive.bat
  echo.
  set "ERRORS=1"
  goto done
)

if not "%LETTER%"=="" set "UNMOUNTARGS=%UNMOUNTARGS% -Letter %LETTER%"

echo.
echo  Stopping the Tele2Drive drive...
echo.

powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%ROOT%\bin\unmount.ps1" %UNMOUNTARGS%
if errorlevel 1 set "ERRORS=1"

goto done

:usage
echo.
echo  stop-drive.bat - stop the Tele2Drive drive
echo.
echo    stop-drive.bat              stop the saved letter (default Z:)
echo    stop-drive.bat /letter:T    stop another letter
echo    stop-drive.bat /force       stop now, discarding unfinished uploads
echo    stop-drive.bat /nopause     do not wait for a key press at the end
echo    stop-drive.bat /help        this text
echo.

:done
echo.
if "%ERRORS%"=="1" (
  echo  Finished with errors.
) else (
  echo  Finished.
)
if not "%NOPAUSE%"=="1" (
  echo  Press any key to close this window.
  pause >nul
)
endlocal
exit /b %ERRORS%
