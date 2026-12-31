# bin/status.ps1 - where everything stands, in one screen.
# Read-only: prints no secrets.
[CmdletBinding()]
param()

$ErrorActionPreference = 'Continue'
. (Join-Path (Split-Path -Parent (Split-Path -Parent $MyInvocation.MyCommand.Path)) 'lib\common.ps1')

$cfg  = Get-ToolConfig
$py   = (Get-Python)

Show-ToolHeader 'telegram_drive status'

Write-Host 'toolkit'
Write-Host ("  root        : {0}" -f $script:ToolRoot)
$nmOk = Test-Path (Join-Path $script:EngineDir 'node_modules\telegram')
Write-Host ("  engine deps : {0}" -f $(if ($nmOk) { 'installed' } else { 'MISSING - run bin\install.ps1' }))
$srcOk = Test-Path (Join-Path $script:EngineDir 'src\webdav.js')
Write-Host ("  engine src  : {0}" -f $(if ($srcOk) { 'present' } else { 'MISSING - run scripts\sync-engine.ps1' }))
Write-Host ("  index       : {0}" -f $(if ($cfg.dataDir) { $cfg.dataDir } else { Join-Path $script:ToolRoot 'data' }))

Write-Host 'login'
& $py (Join-Path $script:LibDir 'vault.py') --check 2>&1 | ForEach-Object { Write-Host ("  {0}" -f $_) }
$appCfg = Join-Path (Get-AppDataDir -Profile $cfg.profile) 'config.json'
Write-Host ("  app login   : {0}" -f $(if (Test-Path $appCfg) { 'available' } else { 'not available' }))
Write-Host ("  authSource  : {0}" -f $cfg.authSource)

Write-Host 'installed app'
Write-Host ("  installed   : {0}" -f (Test-Tele2DriveInstalled))
Write-Host ("  running     : {0}" -f (Test-Tele2DriveRunning))
Write-Host ("  data dir    : {0}" -f (Get-AppDataDir -Profile $cfg.profile))
$log = Join-Path (Get-AppDataDir -Profile $cfg.profile) 'registro.log'
if (Test-Path $log) {
  $mount = Select-String -Path $log -Pattern 'Mounting with rclone' | Select-Object -Last 1
  if ($mount) { Write-Host ("  last mount  : {0}" -f $mount.Line.Trim()) }
} else {
  Write-Host '  last mount  : (no log)'
}

Write-Host 'drive'
$letter = Get-DriveLetter -Cfg $cfg
$our = Test-DriveMounted -Letter $letter
Write-Host ("  letter      : {0}:" -f $letter)
Write-Host ("  mounted     : {0}" -f $our)
$rc = Get-RclonePath -Cfg $cfg
Write-Host ("  rclone      : {0}  [{1}]" -f $rc.From, $(if ($rc.Owned) { 'yours' } else { 'from the app - vendor it before uninstalling' }))
Write-Host ("  WinFsp      : {0}" -f (Test-WinFsp))
$appRc = Get-CimInstance Win32_Process -Filter "Name='rclone.exe'" -ErrorAction SilentlyContinue
if ($appRc) {
  $mode = ($appRc.CommandLine -join ' ') -replace '.*(--vfs-cache-mode=\w+).*', '$1'
  Write-Host ("  rclone now  : running, {0}" -f $mode)
}

Write-Host ''
Write-Host 'next steps'
if (-not $nmOk)          { Write-Host '  bin\install.ps1                        install the engine dependencies' }
if (-not $srcOk)         { Write-Host '  scripts\sync-engine.ps1                copy engine\src from repo\' }
if (-not (Test-Path (Join-Path $script:ConfigDir 'vault.dat'))) { Write-Host '  bin\vault.ps1 -Import                  keep the login (do this BEFORE uninstalling the app)' }
if (-not $rc.Owned)      { Write-Host '  scripts\vendor-rclone.ps1              keep your own rclone BEFORE uninstalling the app' }
if (-not (Test-Path (Join-Path $script:ToolRoot 'data\indice.json'))) { Write-Host '  bin\index.ps1 -Import                  seed the drive index' }
Write-Host '  bin\test-connection.ps1                check the login end to end'
Write-Host ''