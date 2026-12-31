# bin/test-connection.ps1 - prove the toolkit can sign in to Telegram.
# Read-only: signs in with the saved session and reports the account + channel.
[CmdletBinding()]
param()

$ErrorActionPreference = 'Stop'
. (Join-Path (Split-Path -Parent (Split-Path -Parent $MyInvocation.MyCommand.Path)) 'lib\common.ps1')

Show-ToolHeader 'Telegram connection test'

try {
  $j = Invoke-T2d -Arguments @('whoami')
} catch {
  Write-Host ("FAILED  {0}" -f $_.Exception.Message) -ForegroundColor Red
  exit 1
}

Write-Host 'connected' -ForegroundColor Green
Write-Host ("  account : {0}  ({1})" -f $j.account.name, $(if ($j.account.username) { '@' + $j.account.username } else { 'no username' }))
Write-Host ("  channel : {0}" -f $j.channel.title)
Write-Host ("  login   : {0}" -f $(if ($j.source -eq 'vault') { 'toolkit vault (works without the app)' } else { 'installed app profile' }))
Write-Host ("  data dir: {0}" -f $j.dataDir)
Write-Host ''
Write-Host 'Next: bin\upload.ps1 -File <local> -Remote </drive/path>'
Write-Host ''