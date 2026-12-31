<#
.SYNOPSIS
  Copy this toolkit (the source tree) to its target folder, leaving generated data alone.

.DESCRIPTION
  The source of truth is this folder; the target is where the scripts live and run
  (default E:\automation\telegram_drive). Re-running is safe and idempotent: only files
  that actually differ are rewritten.

  Never touched in the target (they are generated locally, not part of the source):

    engine\node_modules\        installed by bin\install.ps1
    engine\src\                 copied from repo\ by scripts\sync-engine.ps1
    engine\package*.json        engine dependency manifest
    repo\                       git checkout made by scripts\sync-engine.ps1
    config\settings.json        local settings
    logs\, tmp\                 run output and scratch files

  -Prune additionally removes stale files in the target that the source no longer has
  (anything outside the keep-list above), and reports each one.

.EXAMPLE
  powershell -NoProfile -ExecutionPolicy Bypass -File scripts\deploy.ps1
  powershell -NoProfile -ExecutionPolicy Bypass -File scripts\deploy.ps1 -Prune
  powershell -NoProfile -ExecutionPolicy Bypass -File scripts\deploy.ps1 -Dest 'D:\tools\telegram_drive'
#>
[CmdletBinding()]
param(
  [string]$Dest = 'E:\automation\telegram_drive',
  [switch]$Prune,
  [switch]$WhatIf
)

$ErrorActionPreference = 'Stop'
$Src = Split-Path -Parent (Split-Path -Parent $MyInvocation.MyCommand.Path)

# directories / files that are produced in the target and must never be copied from here
$skipDirs  = @('node_modules', 'repo', 'logs', 'tmp', '__pycache__', '.git')
$skipRoot  = @('engine\src')                       # generated from repo\; source is REPO-SOURCE.json
$keepDirs  = @('node_modules', 'repo', 'logs', 'tmp', '__pycache__', '.git', 'src')
$keepFiles = @('settings.json', 'package.json', 'package-lock.json')   # local/dep manifests

function Rel($base, $full) { $full.Substring($base.Length).TrimStart('\') }

function IsGenerated([string]$rel) {
  $parts = $rel -split '\\'
  if ($parts.Count -gt 1) {
    if ($parts[0] -eq 'engine' -and ($parts[1] -in @('src') -or $parts[1] -eq 'node_modules')) { return $true }
    if ($parts[0] -eq 'lib' -and $parts[1] -eq '__pycache__') { return $true }
    if ($parts[0] -in @('logs', 'tmp', 'repo')) { return $true }
  }
  if ($rel -match '^(engine\\)?package(-lock)?\.json$') { return $true }
  if ($rel -eq 'config\settings.json') { return $true }
  return $false
}

if (-not (Test-Path $Src)) { throw "source folder not found: $Src" }

Write-Host ''
Write-Host 'telegram_drive - deploy' -ForegroundColor White
Write-Host ("  from : {0}" -f $Src)
Write-Host ("  to   : {0}" -f $Dest)
Write-Host ''

$copied = New-Object System.Collections.Generic.List[string]
$same   = 0
$total  = 0

if (-not $WhatIf) { New-Item -ItemType Directory -Force -Path $Dest | Out-Null }

Get-ChildItem $Src -Recurse -File -Force | ForEach-Object {
  $rel = Rel $Src $_.FullName
  $top = ($rel -split '\\')[0]
  if ($skipDirs -contains $top) { return }
  if ($_.Name -like '*.pyc') { return }
  if (IsGenerated $rel) { return }

  $total++
  $target = Join-Path $Dest $rel
  if (Test-Path $target) {
    if ((Get-FileHash $_.FullName -Algorithm SHA256).Hash -eq (Get-FileHash $target -Algorithm SHA256).Hash) {
      $same++
      return
    }
    if ($WhatIf) { Write-Host ("  would update {0}" -f $rel) -ForegroundColor Yellow; return }
    Copy-Item -LiteralPath $_.FullName -Destination $target -Force
    $copied.Add($rel)
  } else {
    if ($WhatIf) { Write-Host ("  would create {0}" -f $rel) -ForegroundColor Yellow; return }
    $dir = Split-Path -Parent $target
    if (-not (Test-Path $dir)) { New-Item -ItemType Directory -Force -Path $dir | Out-Null }
    Copy-Item -LiteralPath $_.FullName -Destination $target -Force
    $copied.Add($rel)
  }
}

if (-not $WhatIf) {
  Write-Host ("  copied/updated : {0}" -f $copied.Count)
  $copied | Sort-Object | ForEach-Object { Write-Host ("      {0}" -f $_) }
  Write-Host ("  already current: {0}" -f $same)

  if ($Prune) {
    Write-Host ''
    Write-Host 'pruning stale files in the target'
    $removed = 0
    Get-ChildItem $Dest -Recurse -File -Force | ForEach-Object {
      $rel = Rel $Dest $_.FullName
      $parts = $rel -split '\\'
      if ($parts[0] -in $keepDirs) { return }
      if ($keepFiles -contains $_.Name) { return }
      if ($rel -match '^(engine\\)?package(-lock)?\.json$') { return }
      if (IsGenerated $rel) { return }
      if (-not (Test-Path (Join-Path $Src $rel))) {
        Write-Host ("      remove {0}" -f $rel) -ForegroundColor Yellow
        Remove-Item -LiteralPath $_.FullName -Force
        $removed++
      }
    }
    if (-not $removed) { Write-Host '      nothing stale' }
  }
} else {
  Write-Host ''
  Write-Host ("  {0} source file(s) checked" -f $total)
}

Write-Host ''
Write-Host 'done. verify with:' -ForegroundColor Green
Write-Host ("  powershell -NoProfile -ExecutionPolicy Bypass -File {0}\scripts\verify-toolkit.ps1" -f $Dest)
Write-Host ''
