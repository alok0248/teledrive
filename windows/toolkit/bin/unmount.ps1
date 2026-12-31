# bin/unmount.ps1 - stop a drive mounted by bin\mount.ps1, after flushing pending writes.
#
#   bin\unmount.ps1              stop the saved letter (default Z:)
#   bin\unmount.ps1 -Letter T
#   bin\unmount.ps1 -Force       stop even if rclone reports unfinished uploads
#
# Upload mode keeps copies in a local cache and uploads them in the background, so stopping
# the mount while a big copy is still in flight would strand that data. This script asks
# rclone to flush first (rc "vfs/queue" + a graceful shutdown) and refuses to kill a mount
# that still has dirty files unless -Force is given.
[CmdletBinding()]
param(
  [string]$Letter,
  [switch]$Force
)

$ErrorActionPreference = 'Stop'
. (Join-Path (Split-Path -Parent (Split-Path -Parent $MyInvocation.MyCommand.Path)) 'lib\common.ps1')

$cfg = Get-ToolConfig
if (-not $Letter) { $Letter = Get-DriveLetter -Cfg $cfg }
$Letter = $Letter.ToUpper()

Show-ToolHeader 'Unmount'

$pf = Join-Path $script:LogsDir ("mount-{0}.json" -f $Letter)
$info = $null
if (Test-Path $pf) { try { $info = Get-Content $pf -Raw | ConvertFrom-Json } catch { } }

if (-not $info) {
  Write-Host '  no pid file - nothing we started is recorded' -ForegroundColor Yellow
  $j = Invoke-T2d -Arguments @('unmount', '--letter', $Letter)
  Write-Host ''
  Write-Host ("{0}: {1}" -f $Letter, $(if ($j.stopped) { 'not mounted' } else { 'still in use by something else' })) -ForegroundColor $(if ($j.stopped) { 'Green' } else { 'Red' })
  Write-Host ''
  exit 0
}

Write-Host ("  engine pid : {0}" -f $info.nodePid)
Write-Host ("  rclone pid : {0}  ({1})" -f $info.rclonePid, $info.rcloneFrom)
Write-Host ("  upload mode: {0}" -f $info.uploadMode)

# ---- 1. is anything of THIS mount still waiting to be uploaded?
$p = Invoke-T2d -Arguments @('unmount', '--pending', '--letter', $Letter)
$dirty = @($p.dirty)

if ($dirty.Count) {
  Write-Host ''
  Write-Host ("{0} file(s) are still being uploaded to Telegram:" -f $dirty.Count) -ForegroundColor Yellow
  $dirty | Select-Object -First 8 | ForEach-Object { Write-Host ("    {0}" -f $_) }

  if (-not $Force) {
    Write-Host ''
    Write-Host 'Waiting for the upload to finish before stopping (Ctrl+C to abort)...' -ForegroundColor Cyan
    $deadline = (Get-Date).AddMinutes(30)
    while ((Get-Date) -lt $deadline) {
      Start-Sleep -Seconds 5
      $q = Invoke-T2d -Arguments @('unmount', '--pending', '--letter', $Letter)
      $still = @($q.dirty).Count
      if ($still -eq 0) { break }
      Write-Host ("  still uploading: {0} file(s)" -f $still)
      if (-not (Get-Process -Id $info.nodePid -ErrorAction SilentlyContinue)) {
        Write-Host '  the mount process has gone; stopping the wait early' -ForegroundColor Yellow
        break
      }
    }
    $q = Invoke-T2d -Arguments @('unmount', '--pending', '--letter', $Letter)
    $remaining = @($q.dirty).Count
    if ($remaining) {
      Write-Host ''
      Write-Host ("{0} file(s) still unfinished after the wait." -f $remaining) -ForegroundColor Red
      Write-Host 'Leaving the mount running is safer than killing it.' -ForegroundColor Red
      Write-Host 'Re-run later, or use -Force to stop anyway (the upload will be lost).' -ForegroundColor Yellow
      Write-Host ''
      exit 1
    }
    Write-Host '  uploads finished.' -ForegroundColor Green
  } else {
    Write-Host ''
    Write-Host 'Stopping anyway (-Force): unfinished uploads will be lost.' -ForegroundColor Red
  }
}

# ---- 2. stop it
$j = Invoke-T2d -Arguments @('unmount', '--letter', $Letter)
$j | ConvertTo-Json -Depth 5 | Set-Content -Path (New-LogFile -Name 'unmount') -Encoding UTF8

Write-Host ''
if ($j.stopped) {
  Write-Host ("{0}: unmounted." -f $Letter) -ForegroundColor Green
  if ($j.killedPids.Count) { Write-Host ("  stopped pids: {0}" -f (($j.killedPids | ForEach-Object { $_ }) -join ', ')) }
  if ($j.cacheRemoved) {
    Write-Host ("  cache       : removed {0} abandoned folder(s), {1:N1} MB freed" -f $j.cacheRemoved, ($j.cacheBytes / 1MB))
  }
} else {
  Write-Host ("{0}: still in use - something else is holding the drive." -f $Letter) -ForegroundColor Red
  Write-Host '  Close Explorer windows/copies pointing at it and re-run, or use -Force.' -ForegroundColor Yellow
}
Write-Host ''