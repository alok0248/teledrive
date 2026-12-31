@echo off
rem ============================================================================
rem  control-panel.bat -- open the tele2drive control panel + tray icon.
rem
rem  A convenience launcher at the toolkit root. It starts the PowerShell panel
rem  (bin\control-panel.ps1) with no console window; the drive is started from the
rem  panel's "Mount drive" button (which runs bin\mount.ps1, same as start-drive.bat).
rem
rem  The panel shows a tray icon: green = the drive is mounted, grey = stopped.
rem  Right-click the tray icon for Mount / Unmount / Open drive / Quit. Closing the
rem  window hides it to the tray; Quit ends the panel (it never unmounts by itself).
rem
rem  Usage:
rem    control-panel.bat            open the panel (no console window)
rem    control-panel.bat /console   keep a console window (debugging)
rem    control-panel.bat /check     verify the panel script parses, then exit
rem ============================================================================

setlocal EnableExtensions
set "HERE=%~dp0"

if not exist "%HERE%bin\control-panel.ps1" (
  echo.
  echo  This launcher must stay at the toolkit root, next to bin\:
  echo    %HERE%control-panel.bat
  echo.
  echo  Looked for: %HERE%bin\control-panel.ps1
  echo.
  pause
  exit /b 1
)

set "PS=powershell.exe"
set "PSFLAGS=-NoProfile -ExecutionPolicy Bypass"

set "EXTRA="
for %%A in (%*) do (
  if /I "%%~A"=="/console" set "EXTRA=%EXTRA% -Console"
  if /I "%%~A"=="/check"   set "EXTRA=%EXTRA% -Check"
)

if /I "%EXTRA%"==" -Check" (
  "%PS%" %PSFLAGS% -File "%HERE%bin\control-panel.ps1" -Check
  exit /b %errorlevel%
)

if defined EXTRA (
  "%PS%" %PSFLAGS% -File "%HERE%bin\control-panel.ps1" %EXTRA%
) else (
  start "" "%PS%" %PSFLAGS% -WindowStyle Hidden -File "%HERE%bin\control-panel.ps1"
)
exit /b 0
