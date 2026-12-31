# bin/mount.ps1 - mount the drive WITHOUT the Tele2Drive app.
#
# Starts our own engine in the background: it serves the drive over local WebDAV and
# rclone+WinFsp mounts that as a Windows letter. Upload mode is "cache" (the setting that
# fixed the shell freeze: copies return immediately and upload in the background).
#
#   bin\mount.ps1                 mount on the saved letter (default Z:)
#   bin\mount.ps1 -Letter T       use another letter
#   bin\mount.ps1 -ReadOnly       mount the phone-hosted listing instead (php/)
#   bin\mount.ps1 -Foreground     stay in this window (see rclone output, Ctrl+C to stop)
[CmdletBinding()]
param(
  [string]$Letter,
  [switch]$ReadOnly,
  [switch]$Foreground,
  # Advanced: mount on a different letter while the app keeps running (both drives coexist).
  [switch]$AllowWhileAppRuns
)

$ErrorActionPreference = 'Stop'
. (Join-Path (Split-Path -Parent (Split-Path -Parent $MyInvocation.MyCommand.Path)) 'lib\common.ps1')

$cfg = Get-ToolConfig
if (-not $Letter) { $Letter = Get-DriveLetter -Cfg $cfg }
$Letter = $Letter.ToUpper()

Show-ToolHeader 'Mount'

# NOTE on the parentheses below: inside if (...), a bare command call followed by an
# operator ("Test-Foo -and $x") binds -and as an ARGUMENT to the function, silently
# dropping the operator. Always parenthesise the call: ((Test-Foo) -and $x).
if ((Test-Tele2DriveRunning) -and -not $AllowWhileAppRuns) {
  Write-Host 'Tele2Drive is running and already mounts the drive.' -ForegroundColor Yellow
  Write-Host 'Stop the app before mounting with the toolkit on the same letter.' -ForegroundColor Yellow
  Write-Host 'To mount on a different letter anyway (advanced): -AllowWhileAppRuns' -ForegroundColor Yellow
  Write-Host ''
  exit 1
}
if (Test-DriveMounted -Letter $Letter) {
  Write-Host ("{0}: is already mounted. Use bin\unmount.ps1 first to remount." -f $Letter) -ForegroundColor Yellow
  Write-Host ''
  exit 1
}
if ((Test-Tele2DriveRunning) -and ($Letter -eq (Get-DriveLetter -Cfg $cfg))) {
  Write-Host ("{0}: is the letter the app is using. Pick another one, or stop the app first." -f $Letter) -ForegroundColor Red
  Write-Host ''
  exit 1
}
if (-not (Test-WinFsp)) {
  Write-Host 'WinFsp is not installed - a drive letter cannot be mounted without it.' -ForegroundColor Red
  Write-Host 'Install WinFsp (winfsp.dev), or keep using the installed app to mount.' -ForegroundColor Red
  Write-Host ''
  exit 1
}
$rc = Get-RclonePath -Cfg $cfg
if (-not $rc.Path) {
  Write-Host 'rclone.exe not found.' -ForegroundColor Red
  Write-Host 'While the app is still installed, keep your own copy with:' -ForegroundColor Yellow
  Write-Host '  powershell -NoProfile -ExecutionPolicy Bypass -File scripts\vendor-rclone.ps1'
  Write-Host ''
  exit 1
}
if (-not $rc.Owned) {
  Write-Host ("using rclone from: {0}" -f $rc.From) -ForegroundColor Yellow
  Write-Host 'That copy belongs to the app - keep your own with scripts\vendor-rclone.ps1 before uninstalling.' -ForegroundColor Yellow
}
if ($ReadOnly -and ((-not $cfg.phpIndexUrl) -or (-not $cfg.phpDataUrl))) {
  Write-Host 'Read-only listing mode needs phpIndexUrl and phpDataUrl in config\settings.json.' -ForegroundColor Red
  Write-Host 'See docs\STANDALONE.md - the phone hosts php\ and shares only URLs plus a code.' -ForegroundColor Red
  Write-Host ''
  exit 1
}

$engineArgs = @('mount', '--letter', $Letter)
if ($ReadOnly) { $engineArgs += '--listing' }

Write-Host ("  letter : {0}:" -f $Letter)
Write-Host ("  mode   : {0}" -f $(if ($ReadOnly) { 'read-only phone listing' } else { 'Telegram drive (read/write)' }))
Write-Host ("  rclone : {0}  [{1}]" -f $rc.Path, $rc.From)
Write-Host ''

if ($Foreground) {
  $reply = Invoke-T2d -Arguments $engineArgs -AllowFailure
  exit $(if ($reply.ok) { 0 } else { 1 })
}

$node  = Get-Node -Command $cfg.engineCommand
$entry = Join-Path $script:EngineDir 't2d.js'
$outFile = Join-Path $script:LogsDir ("mount-{0}.log" -f $Letter)
$errFile = Join-Path $script:LogsDir ("mount-{0}.err.log" -f $Letter)
Remove-Item $outFile, $errFile -Force -ErrorAction SilentlyContinue

# The engine reads the login itself from config\vault.dat, so nothing secret has to be
# handed over and this process can be started detached - it must outlive this window,
# because it is also the process serving the mounted drive.
$common = @{
  FilePath               = $node
  ArgumentList           = @($entry) + $engineArgs
  WorkingDirectory       = $script:EngineDir
  WindowStyle            = 'Hidden'
  PassThru               = $true
  RedirectStandardOutput = $outFile
  RedirectStandardError  = $errFile
}
$started = Start-Process @common

Write-Host ("mount process started (pid {0}); waiting for {1}:" -f $started.Id, $Letter)
$ok = $false
for ($i = 0; $i -lt 60; $i++) {
  Start-Sleep -Milliseconds 500
  if (Test-DriveMounted -Letter $Letter) { $ok = $true; break }
}

if (-not $ok) {
  Write-Host ("{0}: did not appear." -f $Letter) -ForegroundColor Red
  foreach ($f in @($outFile, $errFile)) {
    if (Test-Path $f) {
      Write-Host ("--- {0} ---" -f (Split-Path -Leaf $f)) -ForegroundColor DarkGray
      Get-Content $f | Select-Object -Last 12 | ForEach-Object { Write-Host "  $_" }
    }
  }
  Write-Host ''
  Write-Host 'Run with -Foreground to see everything live.' -ForegroundColor Yellow
  exit 1
}

$pidInfo = $null
$pf = Join-Path $script:LogsDir ("mount-{0}.json" -f $Letter)
if (Test-Path $pf) { try { $pidInfo = Get-Content $pf -Raw | ConvertFrom-Json } catch { } }

Write-Host ''
Write-Host ("{0}: mounted without the app." -f $Letter) -ForegroundColor Green
if ($pidInfo) {
  Write-Host ("  engine pid : {0}   rclone pid: {1}" -f $pidInfo.nodePid, $pidInfo.rclonePid)
  Write-Host ("  upload mode: {0}  (writes return at once, uploads continue in the background)" -f $pidInfo.uploadMode)
}
Write-Host ("  log        : {0}" -f $outFile)
Write-Host ("  stop       : powershell -NoProfile -ExecutionPolicy Bypass -File bin\unmount.ps1 -Letter {0}" -f $Letter)
Write-Host ''
Write-Host 'Give a large copy a moment before unmounting: the bytes are still going to Telegram.' -ForegroundColor DarkGray
Write-Host ''
