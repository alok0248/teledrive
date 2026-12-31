# bin/vault.ps1 - manage the toolkit's own copy of the Telegram login.
#
# The installed app keeps the login encrypted with Windows DPAPI (your account only).
# This copies it once into config\vault.dat, encrypted the same way, so the toolkit keeps
# working after the app is uninstalled. Nothing is ever printed in clear text.
#
#   bin\vault.ps1 -Import      copy the login from the installed app  (do this FIRST)
#   bin\vault.ps1              show what the vault holds
#   bin\vault.ps1 -Verify      decrypt and sign in to Telegram (real check)
#   bin\vault.ps1 -Remove      delete the vault
[CmdletBinding()]
param(
  [switch]$Import,
  [switch]$Verify,
  [switch]$Remove
)

$ErrorActionPreference = 'Stop'
. (Join-Path (Split-Path -Parent (Split-Path -Parent $MyInvocation.MyCommand.Path)) 'lib\common.ps1')

$cfg    = Get-ToolConfig
$python = Get-Python
$vault  = Join-Path $script:LibDir 'vault.py'

Show-ToolHeader 'Credential vault'

if ($Remove) {
  & $python $vault --remove
  exit $LASTEXITCODE
}

if ($Import) {
  if (-not (Test-Path (Join-Path (Get-AppDataDir -Profile $cfg.profile) 'config.json'))) {
    Write-Host 'No installed app login found.' -ForegroundColor Yellow
    Write-Host 'Import must happen while Tele2Drive is installed and logged in.' -ForegroundColor Yellow
    exit 1
  }
  & $python $vault --import-app --profile $cfg.profile
  exit $LASTEXITCODE
}

& $python $vault --check
$found = ($LASTEXITCODE -eq 0)

Write-Host ''
Write-Host 'other sources'
Write-Host ("  installed app : {0}" -f $(if (Test-Path (Join-Path (Get-AppDataDir -Profile $cfg.profile) 'config.json')) { 'login available' } else { 'not available' }))
Write-Host ("  authSource    : {0}" -f $cfg.authSource)

if ($Verify) {
  Write-Host ''
  if (-not $found) { Write-Host 'Nothing to verify - run: bin\vault.ps1 -Import' -ForegroundColor Yellow; exit 1 }
  try {
    $j = Invoke-T2d -Arguments @('whoami')
    Write-Host ('vault login works - signed in as {0} ({1})' -f $j.account.name, $(if ($j.account.username) { '@' + $j.account.username } else { 'no username' })) -ForegroundColor Green
    Write-Host ("  credentials came from: {0}" -f $j.source)
    Write-Host ''
    exit 0
  } catch {
    Write-Host ("FAILED  {0}" -f $_.Exception.Message) -ForegroundColor Red
    Write-Host ''
    exit 1
  }
}

Write-Host ''
if (-not $found) {
  Write-Host 'Next: run this while Tele2Drive is installed:' -ForegroundColor Yellow
  Write-Host '  powershell -NoProfile -ExecutionPolicy Bypass -File bin\vault.ps1 -Import'
  Write-Host ''
  exit 1
}
Write-Host 'Vault is ready - the app is optional from here on.' -ForegroundColor Green
Write-Host 'Verify for real with: bin\vault.ps1 -Verify'
Write-Host ''
