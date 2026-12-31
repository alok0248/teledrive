@echo off
rem ============================================================================
rem  start-drive.bat -- convenience launcher at the toolkit root.
rem
rem  Sits here so the drive can be started with one double-click from the top
rem  folder. It contains no logic of its own: it forwards every argument to
rem  bin\start-drive.bat, which is the single real entry point.
rem
rem  Usage: same as bin\start-drive.bat, e.g.
rem    start-drive.bat                 mount the drive and open it in Explorer
rem    start-drive.bat /letter:T       use another drive letter
rem    start-drive.bat /restart        stop, then mount again
rem    start-drive.bat /status         show the toolkit status and exit
rem    start-drive.bat /unmount        stop the drive (waits for pending uploads)
rem    start-drive.bat /foreground     keep the window open showing live output
rem    start-drive.bat /noexplorer     do not open an Explorer window
rem    start-drive.bat /nopause        do not wait for a key press at the end
rem    start-drive.bat /help           the full option list
rem ============================================================================

setlocal EnableExtensions
title Tele2Drive

set "HERE=%~dp0"

if not exist "%HERE%bin\start-drive.bat" (
  echo.
  echo  This launcher must stay at the toolkit root, next to bin\:
  echo    %HERE%start-drive.bat
  echo.
  echo  Looked for: %HERE%bin\start-drive.bat
  echo.
  pause
  exit /b 1
)

rem Forward every switch/argument to the real script.
call "%HERE%bin\start-drive.bat" %*
exit /b %errorlevel%
