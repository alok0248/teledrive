@echo off
rem ============================================================================
rem  stop-drive.bat -- convenience launcher at the toolkit root.
rem
rem  The counterpart of start-drive.bat: stops the drive started by it (waits for
rem  pending uploads by default). Contains no logic of its own - it forwards every
rem  argument to bin\stop-drive.bat, which is the real entry point.
rem
rem  Usage:
rem    stop-drive.bat              stop the saved letter (default Z:)
rem    stop-drive.bat /letter:T    stop another letter
rem    stop-drive.bat /force       stop now, discarding unfinished uploads
rem    stop-drive.bat /nopause     do not wait for a key press at the end
rem    stop-drive.bat /help        the full option list
rem ============================================================================

setlocal EnableExtensions
title Tele2Drive - stop

set "HERE=%~dp0"

if not exist "%HERE%bin\stop-drive.bat" (
  echo.
  echo  This launcher must stay at the toolkit root, next to bin\:
  echo    %HERE%stop-drive.bat
  echo.
  echo  Looked for: %HERE%bin\stop-drive.bat
  echo.
  pause
  exit /b 1
)

rem Forward every switch/argument to the real script.
call "%HERE%bin\stop-drive.bat" %*
exit /b %errorlevel%