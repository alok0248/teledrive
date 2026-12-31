<#
.SYNOPSIS
  One-time setup for the telegram_drive toolkit.

.DESCRIPTION
  Checks the pieces the toolkit needs, installs the Node engine dependencies and
  confirms that a Telegram login can be read - from the toolkit vault
  (config\vault.dat) when it exists, or from the installed Tele2Drive app
  (%APPDATA%\tele2drive-public) otherwise.

  The app is not required: run bin\vault.ps1 -Import once while it is installed
  and the toolkit keeps working standalone afterwards.

  Nothing here writes secrets anywhere: the login is read from the vault or the
  app on every run.

.EXAMPLE
  powershell -NoProfile -ExecutionPolicy Bypass -File bin\install.ps1
#>
[CmdletBinding()]
param(
  [switch]$Force
)

$ErrorActionPreference = 'Stop'
$Root     = Split-Path -Parent (Split-Path -Parent $MyInvocation.MyCommand.Path)
$Engine   = Join-Path $Root 'engine'
$ConfigD  = Join-Path $Root 'config'
$LibDir   = Join-Path $Root 'lib'

function Step($n, $m) { Write-Host ''; Write-Host ("[{0}] {1}" -f $n, $m) -ForegroundColor Cyan }
function Good($m)     { Write-Host ("      OK   {0}" -f $m) -ForegroundColor Green }
function Warn($m)     { Write-Host ("      WARN {0}" -f $m) -ForegroundColor Yellow }
function Bad($m)      { Write-Host ("      FAIL {0}" -f $m) -ForegroundColor Red }

Write-Host ''
Write-Host 'telegram_drive - setup' -ForegroundColor White
Write-Host ("root: {0}" -f $Root)

# ---------------------------------------------------------------- 1. node
Step 1 'Node.js'
$node = (Get-Command node -ErrorAction SilentlyContinue).Source
if (-not $node) {
  Bad 'node.exe not found. Install Node.js LTS from https://nodejs.org and re-run.'
  exit 1
}
Good ("node {0} at {1}" -f (& $node --version), $node)
$npm = (Get-Command npm.cmd -ErrorAction SilentlyContinue).Source
if (-not $npm) { Bad 'npm.cmd not found'; exit 1 }
Good ("npm {0}" -f (& $npm --version))

# ---------------------------------------------------------------- 2. engine deps
Step 2 'Engine dependencies (telegram, big-integer)'
$nm = Join-Path $Engine 'node_modules'
if ((Test-Path (Join-Path $nm 'telegram')) -and -not $Force) {
  Good 'already installed (use -Force to reinstall)'
} else {
  Write-Host '      running npm install ...'
  Push-Location $Engine
  try {
    & $npm install --omit=dev --no-audit --no-fund | ForEach-Object { Write-Host ("      {0}" -f $_) }
    if ($LASTEXITCODE -ne 0) { Bad ("npm install failed (exit {0})" -f $LASTEXITCODE); exit 1 }
  } finally { Pop-Location }
  Good 'installed'
}
if (-not (Test-Path (Join-Path $nm 'telegram'))) { Bad 'the telegram package is still missing'; exit 1 }

# ---------------------------------------------------------------- 3. python + crypto
Step 3 'Python (needed to read the app''s encrypted login)'
$python = (Get-Command python -ErrorAction SilentlyContinue).Source
if (-not $python) {
  Bad 'python not found. Install Python 3 and re-run.'
  exit 1
}
Good ("python {0}" -f (& $python --version))
& $python -c "import cryptography" 2>$null
if ($LASTEXITCODE -ne 0) {
  Warn 'the "cryptography" package is missing - installing it'
  & $python -m pip install --quiet cryptography
  & $python -c "import cryptography" 2>$null
  if ($LASTEXITCODE -ne 0) { Bad 'could not install cryptography (pip install cryptography)'; exit 1 }
}
Good 'cryptography available'

# ---------------------------------------------------------------- 4. login
Step 4 'Reading the Telegram login (vault or the installed app)'
# the vault is enough on its own: prefer it so a re-install works with the app gone
& $python (Join-Path $LibDir 'vault.py') --check
if ($LASTEXITCODE -eq 0) {
  Good 'toolkit vault (config\vault.dat) - the app is not needed'
} else {
  & $python (Join-Path $LibDir 'secret_store.py') --check
  if ($LASTEXITCODE -eq 0) {
    Good 'installed app login'
  } else {
    Bad 'could not read the app login (see the message above)'
    Write-Host '      run bin\vault.ps1 -Import while the app is still installed, then re-run.' -ForegroundColor Yellow
    exit 1
  }
}

# ---------------------------------------------------------------- 5. settings
Step 5 'Toolkit settings'
New-Item -ItemType Directory -Force -Path $ConfigD, (Join-Path $Root 'logs'), (Join-Path $Root 'tmp') | Out-Null
$settings = Join-Path $ConfigD 'settings.json'
if ((-not (Test-Path $settings)) -or $Force) {
  & $python (Join-Path $LibDir 'paths.py') --write-defaults 2>$null
  if ($LASTEXITCODE -ne 0) {
    @'
{
  "profile": "tele2drive-public",
  "engineCommand": "node",
  "nodeModulesPath": null,
  "uploadPartSize": 524288,
  "verifyAfterUpload": true
}
'@ | Set-Content -Path $settings -Encoding UTF8
  }
  Good ("wrote {0}" -f (Split-Path -Leaf $settings))
} else {
  Good 'kept existing settings.json'
}

Write-Host ''
Write-Host 'Setup complete. Try:' -ForegroundColor Green
Write-Host '  powershell -NoProfile -ExecutionPolicy Bypass -File bin\status.ps1'
Write-Host '  powershell -NoProfile -ExecutionPolicy Bypass -File bin\test-connection.ps1'
