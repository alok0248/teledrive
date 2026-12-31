# bin/db-backup.ps1 - snapshot a LOCAL database to the Telegram drive (the safe way).
#
# The database lives on local disk. This script makes a consistent snapshot and copies it
# to the drive as a NEW file each time - it never edits the database file in place on the
# mounted drive, which is exactly what would corrupt it (see docs\ARCHITECTURE.md: a write
# on the drive re-uploads the whole file and its locks are not real).
#
#   bin\db-backup.ps1 -File D:\data\app.db
#   bin\db-backup.ps1 -File D:\data\app.db -Dest 'Z:\DB-Backups' -Retain 14
#   bin\db-backup.ps1 -File D:\data\app.db -Upload        (send via bin\upload.ps1, no mount)
#   bin\db-backup.ps1 -DumpCommand 'pg_dump mydb > "{out}"'   (Postgres/MySQL style)
#   bin\db-backup.ps1 -File D:\data\app.db -InstallTask -DailyAt 02:30
#   bin\db-backup.ps1 -RemoveTask
[CmdletBinding()]
param(
  # A SQLite database file (the common case). Snapshot is consistent via lib\db_snapshot.py.
  [string]$File,

  # Or a shell command that writes the dump to {out}, e.g. 'pg_dump mydb > "{out}"'.
  [string]$DumpCommand,

  # Destination folder on the mounted drive. Default: <letter>:\DB-Backups
  [string]$Dest,

  # Channel folder used with -Upload. Default: /DB-Backups
  [string]$Remote = '/DB-Backups',

  # Snapshot file name base. Default: the database's file name (without extension).
  [string]$Name,

  # Keep only the newest N snapshots in -Dest (0 = keep all). Ignored with -Upload.
  [int]$Retain = 0,

  # Deliver by sending straight to Telegram (bin\upload.ps1) instead of copying through the mount.
  [switch]$Upload,
  [switch]$Register,          # with -Upload: also add the snapshot to the toolkit index

  # Schedule it: register/remove a daily Windows Scheduled Task that runs this snapshot.
  [switch]$InstallTask,
  [switch]$RemoveTask,
  [string]$TaskName = 'telegram_drive DB backup',
  [string]$DailyAt = '02:30',

  [switch]$DryRun
)

$ErrorActionPreference = 'Stop'
. (Join-Path (Split-Path -Parent (Split-Path -Parent $MyInvocation.MyCommand.Path)) 'lib\common.ps1')

$scriptPath = $MyInvocation.MyCommand.Path
$letter = Get-DriveLetter

Show-ToolHeader 'Database snapshot to drive'

# ---------------------------------------------------------------------------
#  schedule management
# ---------------------------------------------------------------------------
if ($RemoveTask) {
  try {
    Unregister-ScheduledTask -TaskName $TaskName -Confirm:$false
    Write-Host ("  removed scheduled task '{0}'" -f $TaskName) -ForegroundColor Green
  } catch {
    Write-Host ("  no scheduled task '{0}' to remove ({1})" -f $TaskName, $_.Exception.Message) -ForegroundColor Yellow
  }
  Write-Host ''
  exit 0
}

if ($InstallTask) {
  if (-not $File -and -not $DumpCommand) { throw 'give -File (a SQLite database) or -DumpCommand so the task knows what to snapshot' }
  if ($DumpCommand -and $DumpCommand.Contains('"')) { throw 'a -DumpCommand with quotes cannot be stored in a scheduled task; use a wrapper script instead' }
  $ps = (Get-Command powershell.exe -ErrorAction SilentlyContinue).Source
  if (-not $ps) { $ps = 'powershell.exe' }
  $argStr = '-NoProfile -ExecutionPolicy Bypass -File "{0}"' -f $scriptPath
  if ($File)        { $argStr += ' -File "{0}"' -f $File }
  if ($DumpCommand) { $argStr += ' -DumpCommand "{0}"' -f $DumpCommand }
  if ($Dest)        { $argStr += ' -Dest "{0}"' -f $Dest }
  if ($Upload)      { $argStr += ' -Upload' }
  if ($Register)    { $argStr += ' -Register' }
  if ($Retain -gt 0) { $argStr += ' -Retain {0}' -f $Retain }

  if ($DryRun) {
    Write-Host '  would register a daily task:' -ForegroundColor Yellow
    Write-Host ("    name    : {0}" -f $TaskName)
    Write-Host ("    at      : {0} every day" -f $DailyAt)
    Write-Host ("    run     : {0} {1}" -f $ps, $argStr)
    Write-Host ''
    exit 0
  }
  try {
    $action = New-ScheduledTaskAction -Execute $ps -Argument $argStr
    $trigger = New-ScheduledTaskTrigger -Daily -At $DailyAt
    $settings = New-ScheduledTaskSettingsSet -StartWhenAvailable -MultipleInstances IgnoreNew
    Register-ScheduledTask -TaskName $TaskName -Action $action -Trigger $trigger -Settings $settings `
      -Description 'telegram_drive: snapshot a local database to the Telegram drive' -Force | Out-Null
    Write-Host ("  registered daily task '{0}' at {1}" -f $TaskName, $DailyAt) -ForegroundColor Green
    Write-Host '  (run this again with -RemoveTask to delete it)' -ForegroundColor DarkGray
  } catch {
    Write-Host ("  could not register the task: {0}" -f $_.Exception.Message) -ForegroundColor Red
    Write-Host '  Registering a task may need an elevated PowerShell window.' -ForegroundColor Yellow
    exit 1
  }
  Write-Host ''
  exit 0
}

# ---------------------------------------------------------------------------
#  one snapshot
# ---------------------------------------------------------------------------
if (-not $File -and -not $DumpCommand) {
  throw 'give -File <database> (SQLite) or -DumpCommand "<cmd> > ""{out}""", or use -InstallTask / -RemoveTask'
}

$baseName = if ($Name) { $Name } elseif ($File) { [IO.Path]::GetFileNameWithoutExtension($File) } else { 'dump' }
$ext = if ($File) { [IO.Path]::GetExtension($File) } else { '.dump' }
if (-not $ext) { $ext = '.db' }
$stamp = Get-Date -Format 'yyyyMMdd_HHmmss'
$snapName = '{0}-{1}{2}' -f $baseName, $stamp, $ext

New-Item -ItemType Directory -Force -Path $script:TmpDir | Out-Null
$tmpOut = Join-Path $script:TmpDir $snapName

# destination
$destDir = if ($Dest) { $Dest } else { '{0}:\DB-Backups' -f $letter }
$onDrive = $destDir.ToUpper().StartsWith(([string]$letter).ToUpper() + ':') -or $Upload
$remotePath = ((($Remote.TrimEnd('/')) + '/' + $snapName))

Write-Host ("  source : {0}" -f $(if ($DumpCommand) { "command: $DumpCommand" } else { $File }))
Write-Host ("  deliver: {0}" -f $(if ($Upload) { "Telegram channel '$remotePath' (via bin\upload.ps1)" } else { $destDir }))
Write-Host ("  name   : {0}" -f $snapName)
if ($Retain -gt 0 -and -not $Upload) { Write-Host ("  retain : newest {0} snapshot(s)" -f $Retain) }
Write-Host ''

if ($DryRun) {
  Write-Host 'dry run - nothing was read, written or sent' -ForegroundColor Yellow
  Write-Host ''
  exit 0
}

# 1) make the snapshot locally (consistent)
if (-not $Upload -and $onDrive) {
  if (-not (Test-DriveMounted -Letter $letter)) {
    Write-Host ("{0}: is not mounted." -f $letter) -ForegroundColor Red
    Write-Host 'Mount it first:  powershell -NoProfile -ExecutionPolicy Bypass -File bin\mount.ps1' -ForegroundColor Yellow
    Write-Host 'Or deliver straight to the channel with -Upload (no mount needed).' -ForegroundColor Yellow
    Write-Host ''
    exit 1
  }
}

$sw = [Diagnostics.Stopwatch]::StartNew()
if ($DumpCommand) {
  if (-not $DumpCommand.Contains('{out}')) { throw 'DumpCommand must contain {out} for the output file' }
  $cmd = $DumpCommand.Replace('{out}', $tmpOut)
  Write-Host '  running dump command...' -ForegroundColor DarkGray
  $ErrorActionPreference = 'Continue'
  try { Invoke-Expression $cmd; $code = $LASTEXITCODE } finally { $ErrorActionPreference = 'Stop' }
  if (-not (Test-Path -LiteralPath $tmpOut) -or (Get-Item -LiteralPath $tmpOut).Length -eq 0) {
    throw ("the dump command produced no file (exit {0})" -f $code)
  }
} else {
  if (-not (Test-Path -LiteralPath $File)) { throw "database file not found: $File" }
  $py = Get-Python
  $helper = Join-Path $script:LibDir 'db_snapshot.py'
  $raw = & $py $helper --src $File --out $tmpOut
  $j = ($raw | Out-String).Trim() | ConvertFrom-Json
  if (-not $j.ok) { throw "snapshot failed: $($j.error)" }
  Write-Host ("  snapshot ok (integrity: {0}, {1:N1} MB)" -f $j.integrity, ($j.bytes / 1MB)) -ForegroundColor DarkGray
}
$sw.Stop()
$size = (Get-Item -LiteralPath $tmpOut).Length

# 2) deliver
if ($Upload) {
  $up = Join-Path (Join-Path $script:ToolRoot 'bin') 'upload.ps1'
  $upArgs = @('-File', $tmpOut, '-Remote', $remotePath)
  if ($Register) { $upArgs += '-Register' }
  & powershell.exe -NoProfile -ExecutionPolicy Bypass -File $up $upArgs
  if ($LASTEXITCODE -ne 0) { throw "upload failed (exit $LASTEXITCODE)" }
} else {
  if (-not (Test-Path -LiteralPath $destDir)) { New-Item -ItemType Directory -Force -Path $destDir | Out-Null }
  Copy-Item -LiteralPath $tmpOut -Destination (Join-Path $destDir $snapName) -Force
  Write-Host ("  copied to the drive: {0}" -f (Join-Path $destDir $snapName)) -ForegroundColor Green
  Write-Host '  (upload mode buffers locally: the bytes keep going to Telegram in the background)' -ForegroundColor DarkGray

  # 3) retention (mounted drive only)
  if ($Retain -gt 0) {
    $pattern = '^{0}-\d{{8}}_\d{{6}}{1}$' -f [regex]::Escape($baseName), [regex]::Escape($ext)
    $files = Get-ChildItem -LiteralPath $destDir -File -ErrorAction SilentlyContinue |
      Where-Object { $_.Name -match $pattern } | Sort-Object LastWriteTime -Descending
    $remove = $files | Select-Object -Skip $Retain
    foreach ($f in $remove) {
      try { Remove-Item -LiteralPath $f.FullName -Force; Write-Host ("  pruned old snapshot: {0}" -f $f.Name) -ForegroundColor DarkGray } catch { }
    }
  }
}

# log
$log = New-LogFile -Name 'db-backup'
([ordered]@{
    ok = $true; when = (Get-Date).ToString('o'); source = $(if ($DumpCommand) { "cmd:$DumpCommand" } else { (Resolve-Path -LiteralPath $File).Path })
    snapshot = $snapName; bytes = $size; deliver = $(if ($Upload) { "channel:$remotePath" } else { (Join-Path $destDir $snapName) })
    elapsedSec = [Math]::Round($sw.Elapsed.TotalSeconds, 1)
  } | ConvertTo-Json -Depth 4) | Set-Content -Path $log -Encoding UTF8

Write-Host ''
Write-Host 'done' -ForegroundColor Green
Write-Host ("  snapshot : {0}  ({1:N1} MB)" -f $snapName, ($size / 1MB))
Write-Host ("  where    : {0}" -f $(if ($Upload) { "channel $remotePath" } else { $destDir }))
Write-Host ("  details  : {0}" -f $log)
Write-Host ''
Write-Host 'Restore later by copying the snapshot back from the drive (or down from Telegram), then use it locally.' -ForegroundColor DarkGray
Write-Host ''
