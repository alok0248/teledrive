@echo off
rem ============================================================================
rem  start-drive.bat -- bring the Tele2Drive drive up with one double-click.
rem
rem  This file contains no logic of its own. It finds the toolkit it sits in and
rem  runs the PowerShell scripts in bin\, so the real behaviour lives in exactly
rem  one place and cannot drift away from the command-line tools.
rem
rem  It does NOT need the Tele2Drive app: the toolkit runs the drive itself
rem  (its own login, its own rclone, its own index) -- see docs\STANDALONE.md.
rem
rem  Usage:
rem    start-drive.bat                 mount the drive and open it in Explorer
rem    start-drive.bat /letter:T       use another drive letter
rem    start-drive.bat /restart        stop, then mount again
rem    start-drive.bat /status         show the toolkit status and exit
rem    start-drive.bat /unmount        stop the drive (waits for pending uploads)
rem    start-drive.bat /foreground     keep this window open showing live output
rem    start-drive.bat /noexplorer     do not open an Explorer window
rem    start-drive.bat /nopause        do not wait for a key press at the end
rem    start-drive.bat /help           this text
rem
rem  Options combine:  start-drive.bat /restart /noexplorer /nopause
rem ============================================================================

setlocal EnableExtensions
title Tele2Drive

rem --- locate the toolkit: this file lives in <root>\bin ----------------------
set "HERE=%~dp0"
for %%I in ("%HERE%..") do set "ROOT=%%~fI"

set "PS=powershell.exe"
set "PSFLAGS=-NoProfile -ExecutionPolicy Bypass"
set "ERRORS=0"

rem --- defaults ---------------------------------------------------------------
set "ACTION=mount"
set "LETTER="
set "MOUNTARGS="
set "NOEXPLORER="
set "NOPAUSE="

rem --- parse the switches -----------------------------------------------------
:parse
if "%~1"=="" goto parsed
set "A=%~1"
rem NOTE: never "goto usage" from here -- that would skip /nopause and /lastline
rem parsing for anything written after /help. Set the action and keep parsing.
if /I "%A%"=="/?"          set "ACTION=usage"
if /I "%A%"=="-h"          set "ACTION=usage"
if /I "%A%"=="/h"          set "ACTION=usage"
if /I "%A%"=="/help"       set "ACTION=usage"
if /I "%A%"=="/status"     set "ACTION=status"
if /I "%A%"=="/unmount"    set "ACTION=unmount"
if /I "%A%"=="/stop"       set "ACTION=unmount"
if /I "%A%"=="/restart"    set "ACTION=restart"
if /I "%A%"=="/foreground" set "MOUNTARGS=%MOUNTARGS% -Foreground"
if /I "%A%"=="/noexplorer" set "NOEXPLORER=1"
if /I "%A%"=="/nopause"    set "NOPAUSE=1"

rem /letter:T  and  /l:T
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
if not "%LETTER%"=="" (
  if not "%LETTER:~1%"=="" goto badletter
)

rem --- sanity: are we actually inside a toolkit? ------------------------------
if not exist "%ROOT%\bin\mount.ps1" goto no_toolkit
if not exist "%ROOT%\bin\status.ps1" goto no_toolkit

if /I "%ACTION%"=="usage"   goto usage
if /I "%ACTION%"=="status"  goto do_status
if /I "%ACTION%"=="unmount" goto do_unmount
if /I "%ACTION%"=="restart" goto do_restart

rem ============================================================================
rem  MOUNT
rem ============================================================================
:do_mount
if not "%LETTER%"=="" set "MOUNTARGS=%MOUNTARGS% -Letter %LETTER%"

echo.
echo  Starting the Tele2Drive drive...
echo.

"%PS%" %PSFLAGS% -File "%ROOT%\bin\mount.ps1" %MOUNTARGS%
if errorlevel 1 goto mount_failed

rem resolved letter (for the Explorer window)
set "LETTER="
call :foldletter
if "%LETTER%"=="" set "LETTER=Z"

if not "%NOEXPLORER%"=="1" start "" "%LETTER%:\"

echo  The drive is running in the background. Closing this window does not stop it.
echo  To stop it later, run:  "%~nx0" /unmount
echo.
goto done

:mount_failed
set "ERRORS=1"
echo.
echo  The drive did not start. Nothing was changed - the previous state is intact.
echo.
echo  What to try:
echo    - close Tele2Drive if it is running (it may own the same letter)
echo    - run:  "%~nx0" /foreground     to watch the engine's own output
echo    - run:  "%ROOT%\bin\status.ps1" to see what is missing
echo.
goto done

rem ============================================================================
rem  STATUS
rem ============================================================================
:do_status
"%PS%" %PSFLAGS% -File "%ROOT%\bin\status.ps1"
goto done

rem ============================================================================
rem  UNMOUNT
rem ============================================================================
:do_unmount
if not "%LETTER%"=="" set "MOUNTARGS=-Letter %LETTER%"

echo.
echo  Stopping the drive. If a copy is still uploading, this waits for it.
echo.

"%PS%" %PSFLAGS% -File "%ROOT%\bin\unmount.ps1" %MOUNTARGS%
if errorlevel 1 set "ERRORS=1"
goto done

rem ============================================================================
rem  RESTART
rem ============================================================================
:do_restart
if not "%LETTER%"=="" set "MOUNTARGS=-Letter %LETTER%"

echo.
echo  Stopping the drive first...
echo.
"%PS%" %PSFLAGS% -File "%ROOT%\bin\unmount.ps1" %MOUNTARGS%
if errorlevel 1 (
  set "ERRORS=1"
  echo.
  echo  Not remounting: the old mount is still finishing its uploads.
  goto done
)
set "MOUNTARGS="
goto do_mount

rem ============================================================================
rem  helpers
rem ============================================================================
:foldletter
rem Read the letter the toolkit will use: config\drive.json, else settings.json.
rem Print the letter in %LETTER%, forced upper-case and trimmed, no other noise.
set "LETTER="
for /f "usebackq delims=" %%L in (`%PS% %PSFLAGS% -Command "$l=''; foreach($f in @('%ROOT%\config\drive.json','%ROOT%\config\settings.json')){ if((Test-Path $f) -and -not $l){ try{ $j=Get-Content $f -Raw | ConvertFrom-Json; if($j.letter){ $l=[string]$j.letter } }catch{} } }; if($l){ Write-Output $l.Trim().ToUpper() }"`) do set "LETTER=%%L"
goto :eof

:no_toolkit
echo.
echo  This file must stay next to the toolkit's other scripts:
echo    %ROOT%\bin\start-drive.bat
echo.
echo  Looked for: %ROOT%\bin\mount.ps1
echo.
set "ERRORS=1"
goto done

:badletter
echo.
echo  "%LETTER%" is not a single drive letter. Use e.g.  /letter:Z
echo.
set "ERRORS=1"
goto done

:usage
echo.
echo  start-drive.bat - start the Tele2Drive drive (no app required)
echo.
echo    start-drive.bat                 mount the drive and open it in Explorer
echo    start-drive.bat /letter:T       use another drive letter
echo    start-drive.bat /restart        stop, then mount again
echo    start-drive.bat /status         show the toolkit status and exit
echo    start-drive.bat /unmount        stop the drive (waits for pending uploads)
echo    start-drive.bat /foreground     keep this window open showing live output
echo    start-drive.bat /noexplorer     do not open an Explorer window
echo    start-drive.bat /nopause        do not wait for a key press at the end
echo    start-drive.bat /help           this text
echo.
goto done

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
