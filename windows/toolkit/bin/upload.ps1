# bin/upload.ps1 - upload a local file to the Telegram drive.
#
#   powershell -NoProfile -ExecutionPolicy Bypass -File bin\upload.ps1 `
#       -File 'D:\video.mkv' -Remote '/Uploads/video.mkv'
#
# Works with the installed app or without it: the login comes from the toolkit vault when
# one exists (bin\vault.ps1 -Import), otherwise from the app.
#
# By default the file is sent to the Telegram channel only. Use -Register to also add it to
# the toolkit's own drive index, so it shows up on the drive mounted by bin\mount.ps1.
[CmdletBinding()]
param(
  [Parameter(Mandatory)][string]$File,
  [Parameter(Mandatory)][string]$Remote,

  # Also record the file in the toolkit's index (data\indice.json).
  [switch]$Register,

  # Do everything except actually sending the bytes.
  [switch]$DryRun,

  # Write the engine's JSON reply to logs\<name>.json
  [string]$LogName = 'upload'
)

$ErrorActionPreference = 'Stop'
. (Join-Path (Split-Path -Parent (Split-Path -Parent $MyInvocation.MyCommand.Path)) 'lib\common.ps1')

if (-not (Test-Path -LiteralPath $File)) { throw "local file not found: $File" }
$item = Get-Item -LiteralPath $File
if ($item.Length -eq 0) { throw 'refusing to upload an empty file (Telegram cannot store one)' }

$engineArgs = @('upload', '--file', $item.FullName, '--remote', $Remote)
if ($Register) { $engineArgs += '--register' }
if ($DryRun)   { $engineArgs += '--dry-run' }

Show-ToolHeader 'Upload'
Write-Host ("  local  : {0}  ({1:N1} MB)" -f $item.FullName, ($item.Length / 1MB))
Write-Host ("  remote : {0}" -f $Remote)
Write-Host ("  mode   : {0}" -f $(if ($Register) { 'send + add to the toolkit index' } else { 'send to Telegram channel only' }))
Write-Host ''

$sw = [Diagnostics.Stopwatch]::StartNew()
$j = Invoke-T2d -Arguments $engineArgs
$sw.Stop()

$logPath = New-LogFile -Name $LogName
($j | ConvertTo-Json -Depth 6) | Set-Content -Path $logPath -Encoding UTF8

if ($DryRun) {
  Write-Host 'arguments are valid; nothing was sent' -ForegroundColor Yellow
  Write-Host ("  bytes read : {0:N1} MB" -f ($j.localSize / 1MB))
  Write-Host ("  channel    : {0}" -f $j.channel)
  Write-Host ''
  exit 0
}

$mbps = if ($sw.Elapsed.TotalSeconds -gt 0) { ($item.Length / 1MB) / $sw.Elapsed.TotalSeconds } else { 0 }
Write-Host ''
Write-Host 'uploaded to Telegram' -ForegroundColor Green
Write-Host ("  parts      : {0}" -f @($j.parts).Count)
foreach ($p in $j.parts) { Write-Host ("     msg {0}  {1:N1} MB" -f $p.msgId, ($p.size / 1MB)) }
Write-Host ("  bytes      : {0:N1} MB in {1:N1}s ({2:N2} MB/s)" -f ($j.localSize / 1MB), $sw.Elapsed.TotalSeconds, $mbps)

if ($j.registered) {
  Write-Host ("  index      : updated ({0}, revision {1})" -f $j.registered.index, $j.registered.rev)
  Write-Host '  -> restart bin\mount.ps1 (or bin\unmount.ps1 + bin\mount.ps1) to see it on the drive'
} elseif ($j.registerError) {
  Write-Host ("  index      : NOT updated - {0}" -f $j.registerError) -ForegroundColor Yellow
} else {
  Write-Host '  index      : not updated (use -Register to add it to the drive)'
}
Write-Host ("  details    : {0}" -f $logPath)
Write-Host ''