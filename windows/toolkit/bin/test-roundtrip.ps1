# bin/test-roundtrip.ps1 - end-to-end smoke test, no app required.
#
# Connects, uploads a small random file to a scratch path, checks the message really is on
# Telegram, then (optionally) cleans it up. Proves the vault login works end to end.
#
#   bin\test-roundtrip.ps1
#   bin\test-roundtrip.ps1 -SizeKB 512 -Keep
[CmdletBinding()]
param(
  [int]$SizeKB = 64,
  [switch]$Keep,
  [switch]$Purge
)

$ErrorActionPreference = 'Stop'
. (Join-Path (Split-Path -Parent (Split-Path -Parent $MyInvocation.MyCommand.Path)) 'lib\common.ps1')

$tmp = Join-Path (Get-ToolRoot) 'tmp'
New-Item -ItemType Directory -Force -Path $tmp | Out-Null
$stamp = Get-Date -Format 'yyyyMMdd_HHmmss'
$local = Join-Path $tmp ("roundtrip_{0}.bin" -f $stamp)
$remote = "/_selftest/roundtrip_{0}.bin" -f $stamp

Show-ToolHeader 'Round-trip test (upload + verify)'
Write-Host ("  local  : {0} ({1} KB, random data)" -f $local, $SizeKB)
Write-Host ("  remote : {0}" -f $remote)

$bytes = New-Object byte[] ($SizeKB * 1KB)          # random: Telegram must not dedupe it
(New-Object Random).NextBytes($bytes)
[IO.File]::WriteAllBytes($local, $bytes)

$ok = $false
$ids = @()
try {
  Write-Host ''
  $j = Invoke-T2d -Arguments @('upload', '--file', $local, '--remote', $remote)
  $parts = @($j.parts)
  Write-Host ("  uploaded      : {0} part(s), {1:N1} MB" -f $parts.Count, ($j.localSize / 1MB)) -ForegroundColor Green
  Write-Host ("  channel       : {0}" -f $j.channel)

  $ids = $parts | ForEach-Object { $_.msgId }
  $ej = Invoke-T2d -Arguments @('exists', '--ids', (($ids) -join ','))
  Write-Host ("  message check : {0}/{1} message(s) present" -f $ej.present, $parts.Count)
  if ($ej.present -ne $parts.Count) { throw 'the uploaded messages are not all on Telegram' }

  $ok = $true
  Write-Host ''
  Write-Host 'ROUND TRIP OK' -ForegroundColor Green
} catch {
  Write-Host ''
  Write-Host ("ROUND TRIP FAILED - {0}" -f $_.Exception.Message) -ForegroundColor Red
} finally {
  if (-not $Keep) { Remove-Item $local -Force -ErrorAction SilentlyContinue }
  else { Write-Host ("  kept local file: {0}" -f $local) }

  if ($Purge -and $ids.Count) {
    try {
      $pj = Invoke-T2d -Arguments @('purge', '--ids', ($ids -join ','))
      Write-Host ("  cleaned up    : {0} message(s) deleted from the channel" -f $pj.deleted)
    } catch {
      Write-Host ("  cleanup failed: {0}" -f $_.Exception.Message) -ForegroundColor Yellow
    }
  } elseif ($ids.Count) {
    Write-Host ("  test messages left in the channel: {0}  (re-run with -Purge to remove)" -f ($ids -join ','))
  }
}
Write-Host ''
exit $(if ($ok) { 0 } else { 1 })