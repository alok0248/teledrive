# bin/index.ps1 - the toolkit's OWN drive index, independent of the app.
#
# The drive's contents (which file is which Telegram message) live in an index. The app
# keeps one at %APPDATA%\tele2drive-public\dados\indice.json. The toolkit keeps its own at
# <root>\data\indice.json so it survives the app being uninstalled.
#
# The same index also travels inside the Telegram channel (the app uploads a backup), which
# is how it is restored by itself - no local file needed.
#
#   bin\index.ps1                  show our index (counts, revisions)
#   bin\index.ps1 -Import          seed it: channel backup first, then the app's file
#   bin\index.ps1 -Sync            pull a newer backup from the channel
#   bin\index.ps1 -Backup          push our index back into the channel
#   bin\index.ps1 -List [-Path /]  list entries
#   bin\index.ps1 -Export <file>   write a readable copy
[CmdletBinding()]
param(
  [switch]$Import,
  [switch]$Sync,
  [switch]$Backup,
  [switch]$List,
  [switch]$Folders,
  [string]$Path = '/',
  [string]$Export
)

$ErrorActionPreference = 'Stop'
. (Join-Path (Split-Path -Parent (Split-Path -Parent $MyInvocation.MyCommand.Path)) 'lib\common.ps1')

Show-ToolHeader 'Drive index'

$cfg  = Get-ToolConfig
$data = if ($cfg.dataDir) { $cfg.dataDir } else { Join-Path (Get-ToolRoot) 'data' }

if ($Import) {
  Write-Host 'importing (channel backup, then the app''s index file if still present) ...'
  $j = Invoke-T2d -Arguments @('index', 'import')
  Write-Host ''
  Write-Host ("  index file : {0}" -f $j.path)
  Write-Host ("  revision   : {0}" -f $j.rev)
  Write-Host ("  entries    : {0} file(s), {1} folder(s), {2:N1} GB" -f $j.files, $j.dirs, ($j.bytes / 1GB))
  if ($j.fromBackup) {
    if ($j.fromBackup.error) { Write-Host ("  channel    : not used - {0}" -f $j.fromBackup.error) -ForegroundColor Yellow }
    elseif ($j.fromBackup.unchanged) { Write-Host ("  channel    : already at revision {0} (msg {1})" -f $j.fromBackup.rev, $j.fromBackup.msgId) }
    else { Write-Host ("  channel    : restored from message {0}" -f $j.fromBackup.msgId) -ForegroundColor Green }
  }
  if ($j.fromApp) {
    if ($j.fromApp.skipped) { Write-Host ("  app file   : skipped ({0})" -f $j.fromApp.skipped) }
    else { Write-Host ("  app file   : {0} nodes imported (revision {1})" -f $j.fromApp.nodes, $j.fromApp.rev) -ForegroundColor Green }
  }
  Write-Host ''
  exit 0
}

if ($Sync) {
  $j = Invoke-T2d -Arguments @('index', 'sync')
  Write-Host ''
  if ($j.changed) { Write-Host ("index updated from the channel (message {0}, revision {1})" -f $j.msgId, $j.rev) -ForegroundColor Green }
  elseif ($j.note) { Write-Host $j.note -ForegroundColor Yellow }
  else { Write-Host ("no newer backup in the channel (still revision {0})" -f $j.rev) }
  Write-Host ''
  exit 0
}

if ($Backup) {
  $j = Invoke-T2d -Arguments @('index', 'backup')
  Write-Host ''
  Write-Host ("index backed up into the channel (message {0}, revision {1})" -f $j.msgId, $j.rev) -ForegroundColor Green
  Write-Host 'Other computers (and the app) pick it up from there.'
  Write-Host ''
  exit 0
}

if ($Folders) {
  $j = Invoke-T2d -Arguments @('folders')
  Write-Host ("  {0} folder(s) mapped to their own channel" -f $j.count)
  foreach ($f in $j.folders) {
    Write-Host ("    {0,-28} channel {1}  {2}" -f $f.path, $f.channelId, $(if ($f.off) { '(detached)' } else { '' }))
  }
  Write-Host ''
  exit 0
}

if ($List) {
  $j = Invoke-T2d -Arguments @('index', 'list', '--path', $Path)
  Write-Host ("  {0} - {1} entr{2}" -f $j.path, $j.count, $(if ($j.count -eq 1) { 'y' } else { 'ies' }))
  foreach ($i in $j.items) {
    $size = if ($i.type -eq 'dir') { '<dir>' } else { '{0:N1} MB' -f ($i.size / 1MB) }
    Write-Host ("    {0,-10} {1,12}  {2}" -f $i.type, $size, $i.path)
  }
  Write-Host ''
  exit 0
}

if ($Export) {
  $j = Invoke-T2d -Arguments @('index', 'export', '--out', $Export)
  Write-Host ("exported {0} nodes (revision {1})" -f $j.nodes, $j.rev) -ForegroundColor Green
  Write-Host ("  {0}" -f $j.out)
  Write-Host ''
  exit 0
}

$j = Invoke-T2d -Arguments @('index', 'status')
Write-Host ("  index file  : {0}" -f $j.path)
Write-Host ("  loaded      : {0}" -f $j.loaded)
Write-Host ("  revision    : {0}" -f $j.rev)
Write-Host ("  contents    : {0} file(s), {1} folder(s), {2:N1} GB" -f $j.files, $j.dirs, ($j.bytes / 1GB))
if ($j.topFolders.Count) {
  Write-Host '  top folders :'
  foreach ($f in $j.topFolders) { Write-Host ("     {0}" -f $f) }
}
Write-Host ''
if (-not $j.loaded) {
  Write-Host 'The index is empty. Seed it with:' -ForegroundColor Yellow
  Write-Host '  powershell -NoProfile -ExecutionPolicy Bypass -File bin\index.ps1 -Import'
  Write-Host ''
}
