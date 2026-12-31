<#
.SYNOPSIS
  Keep a real git checkout of the upstream Tele2Drive repo and refresh engine\src from it.

.DESCRIPTION
  The toolkit uploads with the app's own protocol layer (engine\src\*.js). This script
  keeps those files traceable to one upstream commit:

    * repo\                     a git checkout of the upstream repo (created on demand)
    * engine\REPO-SOURCE.json   the pinned commit + the list of files the engine needs
    * engine\src\               refreshed copies, verified by SHA-256

  Behaviour with no switches: clone repo\ when it is missing, otherwise fetch and move to
  the pinned commit; then copy the pinned files into engine\src and verify the hashes.

  Nothing here touches node_modules, the app, or any credential.

.EXAMPLE
  powershell -NoProfile -ExecutionPolicy Bypass -File scripts\sync-engine.ps1 -Check
  powershell -NoProfile -ExecutionPolicy Bypass -File scripts\sync-engine.ps1
#>
[CmdletBinding()]
param(
  # Compare only: no network, no copying. Exit 1 when engine\src has drifted.
  [switch]$Check,

  # Fetch and check out the pin even when repo\ already exists.
  [switch]$Refresh,

  # Override the pin (e.g. to look at a newer commit).
  [string]$Commit,

  [string]$RepoUrl,

  # Copy the files but do not fail when hashes differ.
  [switch]$KeepGoing
)

$ErrorActionPreference = 'Stop'
# $PSScriptRoot is undefined inside a param() default, so resolve the root here
$Root    = if ($PSScriptRoot) { Split-Path -Parent $PSScriptRoot } else { (Get-Location).Path }
$PinFile = Join-Path $Root 'engine\REPO-SOURCE.json'
$SrcDir  = Join-Path $Root 'engine\src'
$RepoDir = Join-Path $Root 'repo'

function Info($m) { Write-Host ("  {0}" -f $m) }
function Good($m) { Write-Host ("  OK   {0}" -f $m) -ForegroundColor Green }
function Warn($m) { Write-Host ("  WARN {0}" -f $m) -ForegroundColor Yellow }
function Bad($m)  { Write-Host ("  FAIL {0}" -f $m) -ForegroundColor Red }

if (-not (Test-Path $PinFile)) { throw "missing $PinFile" }
$pin = Get-Content $PinFile -Raw | ConvertFrom-Json
if (-not $RepoUrl) { $RepoUrl = $pin.repo }
if (-not $Commit)  { $Commit  = $pin.commit }
if (-not $pin.files) { throw 'REPO-SOURCE.json has no "files" list' }
$srcSub = if ($pin.srcDir) { $pin.srcDir } else { 'src' }
$files  = @($pin.files)

$git = (Get-Command git -ErrorAction SilentlyContinue).Source
if (-not $git) { throw 'git not found in PATH - install Git for Windows' }

<#
  Run git without letting its stderr noise become a terminating error.
  PowerShell 5.1 turns native-command stderr into an error record, and with
  $ErrorActionPreference='Stop' a normal "HEAD is now at ..." would abort the script.
  Progress goes to the host; the exit code is returned for the caller to judge.
#>
function Invoke-Git {
  param([string[]]$GitArgs, [switch]$Quiet)
  $eap = $ErrorActionPreference
  $ErrorActionPreference = 'Continue'
  try {
    $out = @(& $git @GitArgs 2>&1 | ForEach-Object { "$_" })
    $code = $LASTEXITCODE
  } finally { $ErrorActionPreference = $eap }
  if (-not $Quiet) {
    foreach ($l in $out) {
      $t = ("{0}" -f $l).Trim()
      if ($t -and $t -notmatch '^(Cloning into|remote:|Receiving objects|Resolving deltas|Updating files)') {
        Write-Host ("  git: {0}" -f $t)
      }
    }
  }
  return $code
}

Write-Host ''
Write-Host 'telegram_drive - engine sync' -ForegroundColor White
Info ("repo      : {0}" -f $RepoUrl)
Info ("commit    : {0}" -f $Commit)
Info ("checkout  : {0}" -f $RepoDir)
Write-Host ''

# ---------------------------------------------------------------- 1. checkout
$inRepo = Test-Path (Join-Path $RepoDir '.git')

if ($Check) {
  if (-not $inRepo) { Warn 'no repo\ checkout yet (run without -Check to create it)' }
} else {
  if (-not $inRepo) {
    if (Test-Path $RepoDir) { throw "$RepoDir exists but is not a git checkout - move it aside first" }
    Write-Host 'cloning (metadata only; the pinned commit is fetched next)...'
    if ((Invoke-Git @('clone', '--no-checkout', '--filter=blob:none', $RepoUrl, $RepoDir)) -ne 0) {
      throw 'git clone failed - check the network and the repo URL'
    }
  } else {
    # A clone made with --no-checkout leaves every file staged as deleted; that is not
    # "local changes", so only refuse when the working tree really has content and edits.
    $dirty = (& $git -C $RepoDir status --porcelain) -join "`n"
    $content = @(Get-ChildItem $RepoDir -Force -ErrorAction SilentlyContinue | Where-Object { $_.Name -ne '.git' })
    if ($dirty.Trim() -and $content.Count) {
      throw "repo\ has local changes - commit or discard them first:`n$($dirty.Trim())"
    }
    if ($Refresh) {
      Write-Host 'fetching...'
      if ((Invoke-Git @('-C', $RepoDir, 'fetch', '--all', '--tags', '--prune', '--quiet')) -ne 0) {
        throw 'git fetch failed - check the network'
      }
    }
  }

  # make the pinned commit available locally (works for any commit, not just the branch tip)
  # NB: build this with concatenation - "{0}^{commit}" -f ... breaks PowerShell's format operator
  $has = $true
  & $git -C $RepoDir cat-file -e ($Commit + '^{commit}') 2>$null
  if ($LASTEXITCODE -ne 0) { $has = $false }
  if (-not $has) {
    Write-Host 'fetching the pinned commit...'
    if ((Invoke-Git @('-C', $RepoDir, 'fetch', '--quiet')) -ne 0) {
      # a shallow clone may refuse the object; --filter needs an explicit fetch of the sha
      if ((Invoke-Git @('-C', $RepoDir, 'fetch', '--quiet', 'origin', $Commit)) -ne 0) {
        throw "could not fetch $Commit - is it pushed to the remote?"
      }
    }
  }

  if ((Invoke-Git @('-C', $RepoDir, 'checkout', '--force', '--detach', $Commit)) -ne 0) {
    throw "could not check out $Commit"
  }

  $head = (& $git -C $RepoDir rev-parse HEAD).Trim()
  if ($head -ne $Commit) { throw "checkout is at $head, expected $Commit" }
  Good ("checkout at {0} ({1})" -f $head.Substring(0, 7), $Commit)
}

# ---------------------------------------------------------------- 2. compare
Write-Host ''
Write-Host 'engine\src vs pinned commit'

$drift = 0
$missing = 0
foreach ($f in $files) {
  $src = Join-Path $RepoDir (Join-Path $srcSub $f)
  $dst = Join-Path $SrcDir $f
  if (-not (Test-Path $dst)) {
    Bad ("{0,-16} missing in engine\src" -f $f); $missing++; continue
  }
  $dstHash = (Get-FileHash $dst -Algorithm SHA256).Hash
  if (-not (Test-Path $src)) {
    Warn ("{0,-16} not in the checkout (engine copy kept)" -f $f); continue
  }
  $srcHash = (Get-FileHash $src -Algorithm SHA256).Hash
  if ($srcHash -eq $dstHash) {
    Good ("{0,-16} identical  {1}" -f $f, $dstHash.Substring(0, 12))
  } else {
    $drift++
    if ($Check) { Warn ("{0,-16} DIFFERS from the pin" -f $f) }
  }
}

# files sitting in engine\src that the pin does not list
$listed = @($files)
$extra = @(Get-ChildItem $SrcDir -File -ErrorAction SilentlyContinue |
           Where-Object { $listed -notcontains $_.Name } |
           ForEach-Object { $_.Name })
if ($extra.Count) { Warn ('unlisted files in engine\src: ' + ($extra -join ', ')) }

# ---------------------------------------------------------------- 3. copy
if (-not $Check -and ($drift -gt 0 -or $missing -gt 0)) {
  Write-Host ''
  Write-Host ("copying {0} file(s) from the checkout" -f ($drift + $missing))
  New-Item -ItemType Directory -Force -Path $SrcDir | Out-Null
  foreach ($f in $files) {
    $src = Join-Path $RepoDir (Join-Path $srcSub $f)
    $dst = Join-Path $SrcDir $f
    if (-not (Test-Path $src)) { Warn ("cannot copy {0}: not in the checkout" -f $f); continue }
    if ((Test-Path $dst) -and (Get-FileHash $src).Hash -eq (Get-FileHash $dst).Hash) { continue }
    Copy-Item -LiteralPath $src -Destination $dst -Force
    Good ("updated {0}" -f $f)
  }
  Write-Host ''
  Write-Host 're-checking...'
  & $PSCommandPath -Check
  exit $LASTEXITCODE
}

Write-Host ''
if ($missing) { Write-Host ("{0} file(s) missing - run bin\install.ps1 or the sync again" -f $missing) -ForegroundColor Red; exit 1 }
if ($drift -and $Check -and -not $KeepGoing) {
  Write-Host ("{0} file(s) differ from {1} - run this script without -Check to refresh them" -f $drift, $Commit.Substring(0, 7)) -ForegroundColor Yellow
  exit 1
}
Write-Host ("engine sources match {0}" -f $Commit.Substring(0, 7)) -ForegroundColor Green
exit 0
