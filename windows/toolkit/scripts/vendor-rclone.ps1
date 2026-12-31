# scripts/vendor-rclone.ps1 - keep the toolkit's OWN copy of rclone.
#
# Why: rclone is what turns the local WebDAV server into a Windows drive letter. The
# installed app ships one, but uninstalling the app takes it away. Run this once while the
# app is still installed (or point -Source at any rclone.exe you already have) and the
# toolkit keeps its own copy in vendor\, with a recorded hash and version.
#
#   scripts\vendor-rclone.ps1                      copy the app's rclone into vendor\
#   scripts\vendor-rclone.ps1 -Source D:\rclone.exe
#   scripts\vendor-rclone.ps1 -Check               report only, copy nothing
[CmdletBinding()]
param(
  [string]$Source,
  [switch]$Check,
  [switch]$Force
)

$ErrorActionPreference = 'Stop'
$Root = Split-Path -Parent (Split-Path -Parent $MyInvocation.MyCommand.Path)
$Vendor = Join-Path $Root 'vendor'
$Dest = Join-Path $Vendor 'rclone.exe'
$Props = Join-Path $Vendor 'rclone.json'

function Where-Rclone {
  if ($Source) { return $Source }
  $app = 'C:\Program Files\Tele2Drive Public\resources\vendor\rclone.exe'
  if (Test-Path $app) { return $app }
  $p = (Get-Command rclone -ErrorAction SilentlyContinue).Source
  if ($p) { return $p }
  return $null
}

Write-Host ''
Write-Host 'telegram_drive - vendor rclone' -ForegroundColor Cyan

if ($Check) {
  if (-not (Test-Path $Dest)) {
    Write-Host '  vendor\rclone.exe : MISSING' -ForegroundColor Yellow
    Write-Host '  -> other scripts fall back to the app''s copy while the app is installed'
    if (Test-Path $Props) { Get-Content $Props | ForEach-Object { Write-Host "  $_" } }
    exit 1
  }
  $h = (Get-FileHash $Dest -Algorithm SHA256).Hash
  $v = (Get-Item $Dest).VersionInfo.FileVersion
  Write-Host ("  vendor\rclone.exe : present, {0}, version {1}" -f $h.Substring(0, 16), $v) -ForegroundColor Green
  if (Test-Path $Props) { Get-Content $Props | ForEach-Object { Write-Host ("  {0}" -f $_) } }
  exit 0
}

$src = Where-Rclone
if (-not $src -or -not (Test-Path $src)) {
  Write-Host 'No rclone.exe found to copy.' -ForegroundColor Red
  Write-Host 'Pass one explicitly:  scripts\vendor-rclone.ps1 -Source <path-to-rclone.exe>' -ForegroundColor Yellow
  exit 1
}

New-Item -ItemType Directory -Force -Path $Vendor | Out-Null
$srcItem = Get-Item $src
$srcHash = (Get-FileHash $src -Algorithm SHA256).Hash

if ((Test-Path $Dest) -and -not $Force) {
  $curHash = (Get-FileHash $Dest -Algorithm SHA256).Hash
  if ($curHash -eq $srcHash) {
    Write-Host ("  vendor\rclone.exe already identical to {0}" -f $src) -ForegroundColor Green
    exit 0
  }
  Write-Host '  vendor\rclone.exe exists and differs - use -Force to replace' -ForegroundColor Yellow
  exit 1
}

Copy-Item -LiteralPath $src -Destination $Dest -Force
$meta = [ordered]@{
  copiedAt    = (Get-Date).ToString('s')
  source      = $src
  version     = $srcItem.VersionInfo.FileVersion
  sha256      = $srcHash
  sizeBytes   = $srcItem.Length
  note        = 'toolkit-owned rclone; lets the drive be mounted after the app is uninstalled'
}
($meta | ConvertTo-Json) | Set-Content -Path $Props -Encoding UTF8

Write-Host ''
Write-Host ("copied rclone.exe -> {0}" -f $Dest) -ForegroundColor Green
Write-Host ("  version : {0}" -f $meta.version)
Write-Host ("  sha256  : {0}" -f $srcHash.Substring(0, 24))
Write-Host ("  source  : {0}" -f $src)
Write-Host ''
Write-Host 'The toolkit now mounts the drive without the app:' -ForegroundColor Green
Write-Host '  bin\mount.ps1'
Write-Host ''
