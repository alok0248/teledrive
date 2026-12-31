# scripts/cleanup-selftest.ps1 - remove the toolkit's own test artifacts.
#
#   * test messages whose caption matches /_selftest/  (bin\test-roundtrip.ps1 creates them)
#   * the /_selftest entry in the drive index, if one was ever registered
#   * the scratch folder tmp\
#
# Test messages are NOT in the drive index (test-roundtrip uses --no-index), so deleting them
# cannot corrupt the drive. They ARE real Telegram messages in the channel, so the app must be
# closed for the index part -- or the app would simply rewrite indice.json from memory.
[CmdletBinding()]
param(
  # only report what would be removed
  [switch]$DryRun,
  # how many recent channel messages the purge scan should look at
  [int]$Limit = 200
)

$ErrorActionPreference = 'Stop'
$Root = Split-Path -Parent $PSScriptRoot
. (Join-Path $Root 'lib\common.ps1')

Show-ToolHeader 'Cleanup: /_selftest artifacts'

# ---------------------------------------------------------------- 1. channel messages
Write-Host 'channel messages matching /_selftest/'
try {
  $j = Invoke-Bridge -Arguments @('purge', '--match', '/_selftest/', '--limit', "$Limit")
  if ($DryRun) {
    Write-Host ("  would check the last {0} messages (run without -DryRun to delete)" -f $Limit) -ForegroundColor Yellow
  } else {
    Write-Host ("  deleted : {0}" -f $j.deleted) -ForegroundColor Green
    foreach ($m in $j.messages) { Write-Host ("     msg {0}  {1}" -f $m.id, $m.caption) }
  }
} catch {
  Write-Host ("  FAILED  {0}" -f $_.Exception.Message) -ForegroundColor Red
}

# ---------------------------------------------------------------- 2. index entry
Write-Host ''
Write-Host 'drive index'
$cfg = Get-ToolConfig
$appData = Get-AppDataDir -Profile $cfg.profile
$idx = Join-Path $appData 'indice.json'
if (-not (Test-Path $idx)) {
  Write-Host '  no indice.json found'
} elseif (Get-Process 'Tele2Drive Public' -ErrorAction SilentlyContinue) {
  Write-Host '  SKIPPED - Tele2Drive is running and owns the index; close it and re-run' -ForegroundColor Yellow
} else {
  $raw = Get-Content $idx -Raw
  if ($raw -notmatch '_selftest') {
    Write-Host '  clean - no /_selftest entry' -ForegroundColor Green
  } elseif ($DryRun) {
    Write-Host '  would remove the /_selftest entry' -ForegroundColor Yellow
  } else {
    $bak = "$idx.bak-$((Get-Date).ToString('yyyyMMdd_HHmmss'))"
    Copy-Item $idx $bak -Force
    # the index is { app, version, rev, savedAt, nodes: [ { path, type, ... } ], meta }
    $obj = $raw | ConvertFrom-Json
    $removed = @($obj.nodes | Where-Object { $_.path -match '^/_selftest(/|$)' }).Count
    $obj.nodes = @($obj.nodes | Where-Object { $_.path -notmatch '^/_selftest(/|$)' })
    ($obj | ConvertTo-Json -Depth 12) | Set-Content $idx -Encoding UTF8
    Write-Host ("  removed {0} node(s); backup {1}" -f $removed, (Split-Path -Leaf $bak)) -ForegroundColor Green
  }
}

# ---------------------------------------------------------------- 2b. toolkit index
Write-Host ''
Write-Host 'toolkit index (data\indice.json)'
$dataDir = if ($cfg.dataDir) { $cfg.dataDir } else { Join-Path $Root 'data' }
$own = Join-Path $dataDir 'indice.json'
if (-not (Test-Path $own)) {
  Write-Host '  no toolkit index'
} else {
  $rawOwn = Get-Content $own -Raw
  if ($rawOwn -notmatch '_selftest') {
    Write-Host '  clean - no /_selftest entry' -ForegroundColor Green
  } elseif ($DryRun) {
    Write-Host '  would remove the /_selftest entry' -ForegroundColor Yellow
  } else {
    $bakOwn = "$own.bak-$((Get-Date).ToString('yyyyMMdd_HHmmss'))"
    Copy-Item $own $bakOwn -Force
    $objOwn = $rawOwn | ConvertFrom-Json
    $removedOwn = @($objOwn.nodes | Where-Object { $_.path -match '^/_selftest(/|$)' }).Count
    $objOwn.nodes = @($objOwn.nodes | Where-Object { $_.path -notmatch '^/_selftest(/|$)' })
    if ($objOwn.meta -and $objOwn.meta.tombstones) {
      # keep tombstones, they stop a deleted path coming back from an older channel backup
    }
    ($objOwn | ConvertTo-Json -Depth 12) | Set-Content $own -Encoding UTF8
    Write-Host ("  removed {0} node(s); backup {1}" -f $removedOwn, (Split-Path -Leaf $bakOwn)) -ForegroundColor Green
  }
}

# ---------------------------------------------------------------- 3. scratch files
Write-Host ''
$tmp = Get-TmpDir
$strays = @(Get-ChildItem $tmp -File -ErrorAction SilentlyContinue)
Write-Host ("scratch files in tmp\ : {0}" -f $strays.Count)
if ($strays.Count -and -not $DryRun) {
  $strays | Remove-Item -Force -ErrorAction SilentlyContinue
  Write-Host '  removed' -ForegroundColor Green
} elseif ($strays.Count) {
  $strays | ForEach-Object { Write-Host ("  would remove {0}" -f $_.Name) }
}
Get-ChildItem (Join-Path $Root 'lib') -Directory -Filter '__pycache__' -ErrorAction SilentlyContinue |
  ForEach-Object {
    if (-not $DryRun) { Remove-Item $_.FullName -Recurse -Force; Write-Host '  removed lib\__pycache__' }
    else { Write-Host '  would remove lib\__pycache__' }
  }

Write-Host ''
Write-Host 'cleanup done' -ForegroundColor Green
if ($DryRun) { Write-Host '(dry run - nothing was changed)' -ForegroundColor Yellow }
Write-Host ''
