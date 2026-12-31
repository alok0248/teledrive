# lib/relay.ps1 - decide WHERE the Telegram login comes from, then run the engine.
#
# Two possible sources, tried in a deliberate order:
#
#   1. the toolkit vault  (config\vault.dat)   -> works with the app uninstalled
#   2. the installed app  (%APPDATA%\tele2drive-public\dados\config.json)
#
# Whichever is used, the secrets are handed to Node through the CHILD PROCESS ENVIRONMENT
# only: never as command-line arguments (visible in the process list) and never printed.
#
# Dot-source this file (lib\common.ps1 does it for you).

function Get-Python {
  $p = (Get-Command python -ErrorAction SilentlyContinue).Source
  if (-not $p) { throw 'python not found (needed to read the Telegram login)' }
  return $p
}

function Get-Node {
  param([string]$Command = 'node')
  $n = (Get-Command $Command -ErrorAction SilentlyContinue).Source
  if (-not $n) { throw ("'{0}' not found - install Node.js LTS" -f $Command) }
  return $n
}

function Test-VaultPresent {
  return (Test-Path (Join-Path $script:ConfigDir 'vault.dat'))
}

function Get-VaultLogin {
  $raw = & (Get-Python) (Join-Path $script:LibDir 'vault.py') --read 2>&1
  if ($LASTEXITCODE -ne 0) { throw ("vault unreadable: {0}" -f (($raw | Out-String).Trim())) }
  $j = ($raw | Out-String).Trim() | ConvertFrom-Json
  return @{ ApiId = [string]$j.apiId; ApiHash = [string]$j.apiHash; Session = [string]$j.session; Source = 'vault' }
}

function Get-AppLogin {
  param([string]$Profile = 'tele2drive-public')

  $raw = & (Get-Python) (Join-Path $script:LibDir 'secret_store.py') --json --profile $Profile 2>&1
  if ($LASTEXITCODE -ne 0) { throw ("could not read the app login: {0}" -f (($raw | Out-String).Trim())) }
  $j = ($raw | Out-String).Trim() | ConvertFrom-Json
  if (-not $j.session) { throw 'no saved session - open Tele2Drive and log in first' }
  return @{ ApiId = [string]$j.apiId; ApiHash = [string]$j.apiHash; Session = [string]$j.session; Source = 'app' }
}

<#
.SYNOPSIS
  The login to use, from the vault when possible and from the installed app otherwise.
.DESCRIPTION
  Order: settings.authSource = 'vault' forces the vault; 'app' forces the app; 'auto'
  (default) prefers the vault when it exists, and silently falls back to the other source
  if one of them fails. The caller gets @{ApiId;ApiHash;Session;Source}.
#>
function Get-ToolLogin {
  param([string]$Profile = 'tele2drive-public', [string]$Prefer = 'auto')

  $vault = Test-VaultPresent
  $appDir = Join-Path $env:APPDATA (Join-Path $Profile 'dados')
  $app = Test-Path (Join-Path $appDir 'config.json')

  $order = @()
  switch ($Prefer) {
    'vault' { $order = @('vault', 'app') }
    'app'   { $order = @('app', 'vault') }
    default { $order = if ($vault) { @('vault', 'app') } else { @('app', 'vault') } }
  }

  $errors = @()
  foreach ($src in $order) {
    if ($src -eq 'vault' -and -not $vault) { continue }
    if ($src -eq 'app' -and -not $app) { continue }
    try {
      if ($src -eq 'vault') { return Get-VaultLogin }
      return Get-AppLogin -Profile $Profile
    } catch {
      $errors += ("{0}: {1}" -f $src, $_.Exception.Message)
    }
  }

  $where = if ($errors.Count) { $errors -join ' | ' } else { 'no vault and no app login found' }
  throw ("no usable Telegram login - {0}`nImport it once with: bin\vault.ps1 -Import" -f $where)
}

<#
.SYNOPSIS
  Run engine\t2d.js with the login attached and return its JSON reply.
.DESCRIPTION
  Secrets go to the child through the environment only. Engine progress lines are ignored,
  so a stray log line can never break the caller. Throws with the engine's own message.
#>
function Invoke-T2d {
  param([Parameter(Mandatory)][string[]]$Arguments, [switch]$AllowFailure)

  $cfg   = Get-ToolConfig
  $node  = Get-Node -Command $cfg.engineCommand
  $entry = Join-Path $script:EngineDir 't2d.js'
  if (-not (Test-Path $entry)) { throw "missing $entry" }

  # Read-only/local commands do not need credentials.
  $needsAuth = -not (($Arguments[0]) -in @('info', 'folders', 'version', 'help', 'unmount'))

  $login = $null
  if ($needsAuth) { $login = Get-ToolLogin -Profile $cfg.profile -Prefer $cfg.authSource }

  $keys = 'T2D_API_ID', 'T2D_API_HASH', 'T2D_SESSION', 'T2D_AUTH_SOURCE', 'NODE_PATH'
  $prev = @{}
  foreach ($k in $keys) { $prev[$k] = [Environment]::GetEnvironmentVariable($k) }

  $raw = @()
  try {
    if ($login) {
      $env:T2D_API_ID      = $login.ApiId
      $env:T2D_API_HASH    = $login.ApiHash
      $env:T2D_SESSION     = $login.Session
      $env:T2D_AUTH_SOURCE = $login.Source
    }
    if ($cfg.nodeModulesPath) { $env:NODE_PATH = $cfg.nodeModulesPath }

    Push-Location $script:EngineDir
    try {
      $eap = $ErrorActionPreference
      $ErrorActionPreference = 'Continue'   # PS 5.1 turns native stderr into a terminating error
      try { $raw = & $node $entry @Arguments 2>&1 | ForEach-Object { "$_" } }
      finally { $ErrorActionPreference = $eap }
      $code = $LASTEXITCODE
    } finally { Pop-Location }
  } finally {
    foreach ($k in $keys) { [Environment]::SetEnvironmentVariable($k, $prev[$k]) }
  }

  $reply = $null
  foreach ($line in $raw) {
    $t = ([string]$line).Trim()
    if ($t.StartsWith('{') -and $t.EndsWith('}')) {
      try { $o = $t | ConvertFrom-Json; if ($o.PSObject.Properties.Name -contains 'ok') { $reply = $o } } catch { }
    }
  }

  if (-not $reply) {
    $tail = ($raw | Where-Object { ([string]$_).Trim() } | Select-Object -Last 1)
    throw ("the engine returned no usable reply (exit {0}): {1}" -f $code, $tail)
  }
  if (-not $reply.ok -and -not $AllowFailure) {
    $hint = if ($reply.hint) { "`n  hint: {0}" -f $reply.hint } else { '' }
    throw ("engine failed: {0}{1}" -f $reply.error, $hint)
  }
  return $reply
}

<#
.SYNOPSIS
  Bridge for the legacy engine (engine\bridge.js). Kept so old scripts keep working.
#>
function Invoke-Bridge {
  param([Parameter(Mandatory)][string[]]$Arguments)
  $cfg = Get-ToolConfig
  $legacy = [string[]]@($Arguments)
  $reply = Invoke-T2d -Arguments $legacy
  return $reply
}
