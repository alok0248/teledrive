# scripts/verify-toolkit.ps1 - syntax-check every script in the toolkit, then report.
# Read-only. Works from wherever the toolkit is installed (no hard-coded paths).
[CmdletBinding()]
param(
  # toolkit root; defaults to the folder above this script
  [string]$Root
)

# $MyInvocation is not available in a parameter default, so resolve it here instead
if (-not $Root) {
  $Root = if ($PSScriptRoot) { Split-Path -Parent $PSScriptRoot } else { (Get-Location).Path }
}
if (-not (Test-Path $Root)) { throw "toolkit root not found: $Root" }

$fail = 0
$checked = 0
$exclude = 'node_modules|\\repo\\|\\tmp\\'

Write-Host ''
Write-Host 'PowerShell parse check'
Get-ChildItem $Root -Recurse -Filter *.ps1 |
  Where-Object { $_.FullName -notmatch $exclude } |
  Sort-Object FullName | ForEach-Object {
    $checked++
    $errors = $null
    [void][System.Management.Automation.Language.Parser]::ParseFile($_.FullName, [ref]$null, [ref]$errors)
    if ($errors -and $errors.Count) {
      $fail++
      Write-Host ("  FAIL {0}" -f $_.FullName.Substring($Root.Length).TrimStart('\')) -ForegroundColor Red
      $errors | Select-Object -First 3 | ForEach-Object { Write-Host ("        {0}" -f $_.Message) }
    } else {
      Write-Host ("  ok   {0}" -f $_.FullName.Substring($Root.Length).TrimStart('\')) -ForegroundColor Green
    }
  }

Write-Host 'Node syntax check'
Get-ChildItem (Join-Path $Root 'engine') -Recurse -Filter *.js |
  Where-Object { $_.FullName -notmatch $exclude } |
  Sort-Object FullName | ForEach-Object {
    $checked++
    $rel = $_.FullName.Substring($Root.Length).TrimStart('\')
    & node --check $_.FullName
    if ($LASTEXITCODE -eq 0) { Write-Host ("  ok   {0}" -f $rel) -ForegroundColor Green }
    else { $fail++; Write-Host ("  FAIL {0}" -f $rel) -ForegroundColor Red }
  }

Write-Host 'Python syntax check'
foreach ($dir in @('lib', 'scripts')) {
  Get-ChildItem (Join-Path $Root $dir) -Filter *.py | Sort-Object Name | ForEach-Object {
    $checked++
    & python -m py_compile $_.FullName
    if ($LASTEXITCODE -eq 0) { Write-Host ("  ok   {0}\{1}" -f $dir, $_.Name) -ForegroundColor Green }
    else { $fail++; Write-Host ("  FAIL {0}\{1}" -f $dir, $_.Name) -ForegroundColor Red }
  }
}

# Batch files must be CRLF with no BOM: cmd.exe mis-parses labels/goto on bare LF,
# and a BOM turns the first line into "'<FF><FE>@echo' is not recognized".
Write-Host 'Batch file check (.bat: CRLF, no BOM)'
Get-ChildItem (Join-Path $Root 'bin') -Filter *.bat -ErrorAction SilentlyContinue | Sort-Object Name | ForEach-Object {
  $checked++
  $bytes = [System.IO.File]::ReadAllBytes($_.FullName)
  $bom   = ($bytes.Length -ge 3 -and $bytes[0] -eq 0xEF -and $bytes[1] -eq 0xBB -and $bytes[2] -eq 0xBF)
  $lf    = 0; $crlf = 0
  for ($i = 0; $i -lt $bytes.Length; $i++) {
    if ($bytes[$i] -eq 10) { $lf++; if ($i -gt 0 -and $bytes[$i-1] -eq 13) { $crlf++ } }
  }
  $bareLf = $lf - $crlf
  if ($bom -or $bareLf -gt 0) {
    $fail++
    $why = @()
    if ($bom) { $why += 'has a BOM' }
    if ($bareLf -gt 0) { $why += ("{0} bare LF line ending(s)" -f $bareLf) }
    Write-Host ("  FAIL bin\{0} - {1}" -f $_.Name, ($why -join ', ')) -ForegroundColor Red
    Write-Host ("        fix with: python scripts\normalize-bat.py")
  } else {
    Write-Host ("  ok   bin\{0}" -f $_.Name) -ForegroundColor Green
  }
}

Write-Host ''
Write-Host ("{0} file(s) checked" -f $checked)
if ($fail -eq 0) { Write-Host 'all syntax checks passed' -ForegroundColor Green; exit 0 }
Write-Host ("{0} check(s) failed" -f $fail) -ForegroundColor Red
exit 1
