# lib/common.ps1 - shared helpers for the telegram_drive toolkit.
# Dot-source this. It never prints secrets and never writes them to disk.
#
# The login handling lives in lib\relay.ps1 (vault first, installed app as fallback) and is
# dot-sourced at the end, so every script that loads common.ps1 gets those functions too.

$script:ToolRoot   = Split-Path -Parent (Split-Path -Parent $MyInvocation.MyCommand.Path)
$script:EngineDir  = Join-Path $script:ToolRoot 'engine'
$script:LibDir     = Join-Path $script:ToolRoot 'lib'
$script:LogsDir    = Join-Path $script:ToolRoot 'logs'
$script:ConfigDir  = Join-Path $script:ToolRoot 'config'
$script:TmpDir      = Join-Path $script:ToolRoot 'tmp'
$script:CacheDir   = Join-Path $script:ToolRoot 'cache'
$script:DataDir    = Join-Path $script:ToolRoot 'data'

function Get-ToolRoot { $script:ToolRoot }
function Get-LibDir   { $script:LibDir }
function Get-TmpDir   { $script:TmpDir }

function Get-ToolConfig {
  $p = Join-Path $script:ConfigDir 'settings.json'
  $defaults = [ordered]@{
    profile           = 'tele2drive-public'
    engineCommand     = 'node'
    nodeModulesPath   = $null
    uploadPartSize    = 524288
    verifyAfterUpload = $true
    # ---- new in the standalone toolkit ----
    authSource        = 'auto'    # auto | vault | app
    dataDir           = $null     # null = <root>\data  (our own index)
    letter            = 'Z'
    cacheSizeGB       = 12
    rclone            = $null     # explicit rclone.exe path; null = vendor\ or the app's copy
    phpIndexUrl       = $null     # phone listing mode
    phpDataUrl        = $null
  }
  if (Test-Path $p) {
    try {
      $j = Get-Content $p -Raw | ConvertFrom-Json
      foreach ($k in $j.PSObject.Properties.Name) { $defaults[$k] = $j.$k }
    } catch { Write-Warning "settings.json unreadable, using defaults: $($_.Exception.Message)" }
  }
  return $defaults
}

function Get-AppDataDir {
  param([string]$Profile = 'tele2drive-public')
  return (Join-Path $env:APPDATA (Join-Path $Profile 'dados'))
}

function Test-Tele2DriveInstalled {
  return ((Test-Path 'C:\Program Files\Tele2Drive Public\Tele2Drive Public.exe') -or
          (Test-Path 'C:\Program Files (x86)\Tele2Drive Public\Tele2Drive Public.exe'))
}

function Test-Tele2DriveRunning {
  return [bool](Get-Process 'Tele2Drive Public' -ErrorAction SilentlyContinue)
}

function Test-WinFsp {
  return ((Test-Path 'C:\Program Files (x86)\WinFsp\bin\winfsp-x64.dll') -or
          (Test-Path 'C:\Program Files\WinFsp\bin\winfsp-x64.dll'))
}

function Get-RclonePath {
  <# Where the toolkit's rclone comes from: settings, our vendor folder, or the app. #>
  param([object]$Cfg)
  if (-not $Cfg) { $Cfg = Get-ToolConfig }
  if ($Cfg.rclone -and (Test-Path $Cfg.rclone)) { return @{ Path = $Cfg.rclone; From = 'settings'; Owned = $true } }
  $vend = Join-Path $script:ToolRoot 'vendor\rclone.exe'
  if (Test-Path $vend) { return @{ Path = $vend; From = 'vendor (yours)'; Owned = $true } }
  $app = 'C:\Program Files\Tele2Drive Public\resources\vendor\rclone.exe'
  if (Test-Path $app) { return @{ Path = $app; From = 'installed app'; Owned = $false } }
  $onPath = (Get-Command rclone -ErrorAction SilentlyContinue).Source
  if ($onPath) { return @{ Path = $onPath; From = 'PATH'; Owned = $true } }
  return @{ Path = $null; From = 'missing'; Owned = $false }
}

function Get-DriveLetter {
  param([object]$Cfg)
  if (-not $Cfg) { $Cfg = Get-ToolConfig }
  $d = Join-Path $script:ConfigDir 'drive.json'
  if (Test-Path $d) {
    try { $j = Get-Content $d -Raw | ConvertFrom-Json; if ($j.letter) { return ([string]$j.letter).ToUpper() } } catch { }
  }
  return ([string]$Cfg.letter).ToUpper()
}

function Test-DriveMounted {
  param([string]$Letter)
  if (-not $Letter) { $Letter = Get-DriveLetter }
  $pf = Join-Path $script:LogsDir ("mount-{0}.json" -f $Letter)
  if (Test-Path $pf) {
    try {
      $j = Get-Content $pf -Raw | ConvertFrom-Json
      if ($j.rclonePid -and (Get-Process -Id $j.rclonePid -ErrorAction SilentlyContinue)) { return $true }
    } catch { }
  }
  return [bool](Get-PSDrive -Name $Letter -PSProvider FileSystem -ErrorAction SilentlyContinue)
}

function Show-ToolHeader {
  param([string]$Title)
  Write-Host ''
  Write-Host ("=== {0} ===" -f $Title) -ForegroundColor Cyan
}

function New-LogFile {
  param([string]$Name)
  New-Item -ItemType Directory -Force -Path $script:LogsDir | Out-Null
  return (Join-Path $script:LogsDir ("{0}_{1}.json" -f $Name, (Get-Date -Format 'yyyyMMdd_HHmmss')))
}

function Save-Reply {
  <# Write an engine reply to logs\ as pretty JSON (no secrets are ever in it). #>
  param([object]$Reply, [string]$Name = 'run')
  $p = New-LogFile -Name $Name
  ($Reply | ConvertTo-Json -Depth 8) | Set-Content -Path $p -Encoding UTF8
  return $p
}

. (Join-Path $script:LibDir 'relay.ps1')
