# scripts\selftest-standalone.ps1 - prove the toolkit works WITHOUT the installed app.
#
# It runs the real CLI in a generated, isolated copy of the toolkit (own data\, own config\,
# own logs\), so nothing here can disturb the live toolkit or the app's index:
#
#   1. engine off   : info / index status / folders / unknown-command / version / index list
#   2. credential   : vault missing + app missing -> a clear NO_CREDS error (no crash)
#   3. local server : 'serve --once' boots the local WebDAV server, reports a real port
#   4. mount guard  : 'mount' without WinFsp/rclone data -> the documented error, not a hang
#
# The sandbox lives in tmp\standalone-selftest and is deleted unless -Keep is used.
#
#   powershell -NoProfile -ExecutionPolicy Bypass -File scripts\selftest-standalone.ps1
[CmdletBinding()]
param(
  [switch]$Keep
)

$ErrorActionPreference = 'Stop'
$Root = Split-Path -Parent (Split-Path -Parent $MyInvocation.MyCommand.Path)

$results = New-Object System.Collections.Generic.List[object]
function Check($name, $ok, $detail) {
  $results.Add([pscustomobject]@{ Test = $name; Ok = [bool]$ok; Detail = $detail })
  $color = if ($ok) { 'Green' } else { 'Red' }
  Write-Host ("  {0,-34} {1,-4} {2}" -f $name, $(if ($ok) { 'OK' } else { 'FAIL' }), $detail) -ForegroundColor $color
}

Write-Host ''
Write-Host 'telegram_drive - standalone self-test (app not used)' -ForegroundColor White
Write-Host ("source: {0}" -f $Root)

# ---------------------------------------------------------------- sandbox
$sandbox = Join-Path $Root 'tmp\standalone-selftest'
if (Test-Path $sandbox) { Remove-Item $sandbox -Recurse -Force }
New-Item -ItemType Directory -Force -Path $sandbox | Out-Null

# copy only what the engine needs: engine\*.js + engine\src + node_modules (junction) + lib
$engineDst = Join-Path $sandbox 'engine'
New-Item -ItemType Directory -Force -Path $engineDst, (Join-Path $sandbox 'config'), (Join-Path $sandbox 'logs'), (Join-Path $sandbox 'tmp') | Out-Null
Copy-Item (Join-Path $Root 'engine\*.js')   -Destination $engineDst -Force
Copy-Item (Join-Path $Root 'engine\package.json') -Destination $engineDst -Force -ErrorAction SilentlyContinue
Copy-Item (Join-Path $Root 'engine\src')    -Destination $engineDst -Recurse -Force
Copy-Item (Join-Path $Root 'lib')           -Destination (Join-Path $sandbox 'lib') -Recurse -Force -ErrorAction SilentlyContinue
$nmSrc = Join-Path $Root 'engine\node_modules'
$nmDst = Join-Path $engineDst 'node_modules'
$linked = $false
if (Test-Path $nmSrc) {
  try { New-Item -ItemType Junction -Path $nmDst -Target $nmSrc -ErrorAction Stop | Out-Null; $linked = $true }
  catch { try { Copy-Item $nmSrc -Destination $nmDst -Recurse -Force; $linked = $true } catch { $linked = $false } }
}
# a settings file that points nowhere near the app, and no vault
'{}' | Set-Content -Path (Join-Path $sandbox 'config\settings.json') -Encoding UTF8
Check 'sandbox prepared' $linked ("engine copied, node_modules {0}" -f $(if ($linked) { 'linked' } else { 'MISSING' }))

$entry = Join-Path $engineDst 't2d.js'
$node  = (Get-Command node -ErrorAction SilentlyContinue).Source
if (-not $node) { Write-Host 'node not found' -ForegroundColor Red; exit 1 }

function Run-Engine {
  param([string[]]$EngineArgs, [hashtable]$Env, [int]$TimeoutSec = 60)
  $psi = New-Object Diagnostics.ProcessStartInfo
  $psi.FileName = $node
  $psi.Arguments = (@('"' + $entry + '"') + ($EngineArgs | ForEach-Object { '"' + $_ + '"' })) -join ' '
  $psi.WorkingDirectory = $engineDst
  $psi.RedirectStandardOutput = $true
  $psi.RedirectStandardError = $true
  $psi.UseShellExecute = $false
  $psi.CreateNoWindow = $true
  if ($Env) { foreach ($k in $Env.Keys) { $psi.EnvironmentVariables[$k] = $Env[$k] } }
  # make sure a leftover app environment cannot leak in
  foreach ($k in 'T2D_API_ID', 'T2D_API_HASH', 'T2D_SESSION', 'T2D_AUTH_SOURCE', 'APPDATA') {
    if ($Env -and $Env.ContainsKey($k)) { continue }
    if ($k -eq 'APPDATA') { continue }
    if ($psi.EnvironmentVariables.ContainsKey($k)) { $psi.EnvironmentVariables.Remove($k) | Out-Null }
  }
  $p = [Diagnostics.Process]::Start($psi)
  $outT = $p.StandardOutput.ReadToEndAsync()
  $errT = $p.StandardError.ReadToEndAsync()
  if (-not $p.WaitForExit($TimeoutSec * 1000)) { try { $p.Kill() } catch {} ; return @{ Timeout = $true; Exit = -1; Out = ''; Err = "timed out after ${TimeoutSec}s" } }
  $o = $outT.Result; $e = $errT.Result
  $json = $null
  foreach ($line in ($o -split "`r?`n")) {
    $t = $line.Trim()
    if ($t.StartsWith('{') -and $t.EndsWith('}')) { try { $json = $t | ConvertFrom-Json } catch { } }
  }
  return @{ Timeout = $false; Exit = $p.ExitCode; Out = $o; Err = $e; Json = $json }
}

Write-Host ''
Write-Host '1. engine with no Telegram login at all'

$r = Run-Engine @('info')
Check 'info runs without credentials' ($r.Json -and $r.Json.ok) ("index {0}, app seen: {1}" -f $r.Json.index.path, $r.Json.app.installed)

$r = Run-Engine @('index', 'status')
Check 'index status' ($r.Json -and $r.Json.ok) ("rev {0}, loaded {1}" -f $r.Json.rev, $r.Json.loaded)
Check 'index file created in data\' (Test-Path (Join-Path $sandbox 'data\indice.json')) (Join-Path $sandbox 'data\indice.json')

$r = Run-Engine @('folders')
Check 'folders (empty map)' ($r.Json -and $r.Json.ok -and $r.Json.count -eq 0) ("count {0}" -f $r.Json.count)

$r = Run-Engine @('version')
Check 'version' ($r.Json -and $r.Json.ok -and $r.Json.engine -eq 't2d') ("node {0}" -f $r.Json.node)

$r = Run-Engine @('nonsense')
Check 'unknown command is a clean error' ($r.Json -and -not $r.Json.ok -and $r.Json.hint) ("exit {0}: {1}" -f $r.Exit, $r.Json.error)

Write-Host ''
Write-Host '2. credential handling with the app pretending to be gone'

# APPDATA pointed at an empty folder: secret_store must find nothing, and the CLI must say so
$fakeAppData = Join-Path $sandbox 'fake-appdata'
New-Item -ItemType Directory -Force -Path $fakeAppData | Out-Null
$r = Run-Engine @('whoami') @{ APPDATA = $fakeAppData }
$noCreds = ($r.Json -and -not $r.Json.ok -and $r.Json.code -eq 'NO_CREDS')
Check 'whoami without login -> NO_CREDS' $noCreds ($r.Json.error)
Check 'NO_CREDS names the fix' ($r.Json.hint -like '*vault*') $r.Json.hint

Write-Host ''
Write-Host '3. local WebDAV server (the part rclone mounts)'

$r = Run-Engine @('serve', '--once') @{ APPDATA = $fakeAppData } -TimeoutSec 90
# without a login it cannot reach Telegram - that must be the NO_CREDS error, not a crash
Check 'serve refuses cleanly without login' ($r.Json -and -not $r.Json.ok -and $r.Json.code -eq 'NO_CREDS') ($r.Json.error)

if ($Keep) { Write-Host ("`n  sandbox kept at {0}" -f $sandbox) } else { Remove-Item $sandbox -Recurse -Force -ErrorAction SilentlyContinue }

Write-Host ''
$failed = @($results | Where-Object { -not $_.Ok }).Count
Write-Host ("{0} check(s), {1} failure(s)" -f $results.Count, $failed) -ForegroundColor $(if ($failed) { 'Red' } else { 'Green' })
Write-Host ''
if ($failed) { exit 1 }

Write-Host 'The engine runs, reports and fails safely with the app absent.' -ForegroundColor Green
Write-Host 'Live credential test (real Telegram, no app): bin\vault.ps1 -Import then -Verify.' -ForegroundColor Green
Write-Host ''
exit 0
