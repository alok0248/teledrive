# bin/control-panel.ps1 - our own tray icon + control panel for the drive.
#
# Stands in for the Tele2Drive app's window and tray: a NotifyIcon that shows whether the
# drive is running, and a panel with the same pages wired to the toolkit instead of the app
# (Drive, Index, Status, Options, Log). It never starts the app - it starts OUR drive, using
# bin\mount.ps1 / bin\unmount.ps1 / bin\index.ps1 and the same helpers as the CLI tools.
#
#   control-panel.ps1             open the panel (the tray icon stays until you Quit)
#   control-panel.ps1 -Console    keep a console window for debugging
#   control-panel.ps1 -Check      parse-only self check, then exit (used by scripts)
#
# Closing the window hides it to the tray (like the app). Quit (tray menu) ends the panel;
# it never unmounts - the drive keeps running on its own until you Unmount or run stop-drive.bat.
[CmdletBinding()]
param(
  [switch]$Console,
  [switch]$Check
)

$ErrorActionPreference = 'Stop'
. (Join-Path (Split-Path -Parent (Split-Path -Parent $MyInvocation.MyCommand.Path)) 'lib\common.ps1')

if ($Check) { Write-Output 'control-panel.ps1: parse ok'; exit 0 }

Add-Type -AssemblyName System.Windows.Forms
Add-Type -AssemblyName System.Drawing
[System.Windows.Forms.Application]::EnableVisualStyles()
[System.Windows.Forms.Application]::SetCompatibleTextRenderingDefault($false)

# --- one panel at a time ----------------------------------------------------
$script:Mutex = New-Object System.Threading.Mutex($false, 'Local\Tele2DriveToolkitPanel')
if (-not $script:Mutex.WaitOne(0)) {
  [System.Windows.Forms.MessageBox]::Show('The control panel is already running - look for the tray icon.', 'Tele2Drive') | Out-Null
  exit 0
}

$script:ScriptPath = $MyInvocation.MyCommand.Path
$script:StartupLink = Join-Path ([Environment]::GetFolderPath('Startup')) 'telegram_drive control panel.lnk'

# ============================================================================
#  theme + small UI helpers
# ============================================================================
$script:C = @{
  bg = '#0e1621'; panel = '#17212b'; panel2 = '#1f2d3a'; border = '#26333f'
  text = '#e9f2fa'; muted = '#8ba3b8'; blue = '#2aabee'; blue2 = '#64b5ef'
  green = '#4fdc7c'; red = '#ff5c7a'; yellow = '#ffc94d'
}
function C { param([string]$h) [System.Drawing.ColorTranslator]::FromHtml($h) }
function F { param([double]$Size = 9, [System.Drawing.FontStyle]$Style = [System.Drawing.FontStyle]::Regular) New-Object System.Drawing.Font('Segoe UI', $Size, $Style) }

function New-Btn {
  param([string]$Text, [switch]$Primary, [int]$Width = 150)
  $b = New-Object System.Windows.Forms.Button
  $b.Text = $Text; $b.Width = $Width; $b.Height = 34
  $b.FlatStyle = [System.Windows.Forms.FlatStyle]::Flat
  $b.Font = F 9 ([System.Drawing.FontStyle]::Bold)
  $b.UseVisualStyleBackColor = $false
  if ($Primary) {
    $b.BackColor = C $script:C.blue; $b.ForeColor = C '#06131d'; $b.FlatAppearance.BorderSize = 0
  } else {
    $b.BackColor = C $script:C.panel2; $b.ForeColor = C $script:C.text
    $b.FlatAppearance.BorderSize = 1; $b.FlatAppearance.BorderColor = C $script:C.border
  }
  return $b
}

function New-Lbl {
  param([string]$Text, [double]$Size = 9, [string]$Color = $script:C.text, [switch]$Bold)
  $l = New-Object System.Windows.Forms.Label
  $l.Text = $Text; $l.AutoSize = $true; $l.Margin = New-Object System.Windows.Forms.Padding(0, 0, 0, 6)
  $l.Font = if ($Bold) { F $Size ([System.Drawing.FontStyle]::Bold) } else { F $Size }
  $l.ForeColor = C $Color
  return $l
}

function New-Card {
  param([string]$Title)
  $p = New-Object System.Windows.Forms.Panel
  $p.BackColor = C $script:C.panel; $p.Padding = New-Object System.Windows.Forms.Padding(16)
  $p.AutoSize = $true; $p.AutoSizeMode = [System.Windows.Forms.AutoSizeMode]::GrowAndShrink
  $p.Width = 820
  $inner = New-Object System.Windows.Forms.FlowLayoutPanel
  $inner.FlowDirection = [System.Windows.Forms.FlowDirection]::TopDown
  $inner.WrapContents = $false; $inner.AutoSize = $true; $inner.Dock = 'Fill'
  $inner.BackColor = [System.Drawing.Color]::Transparent
  if ($Title) { $inner.Controls.Add((New-Lbl $Title 11 $script:C.blue -Bold)) | Out-Null }
  $p.Controls.Add($inner)
  return @{ Panel = $p; Body = $inner }
}

function New-Multiline {
  param([int]$Height = 220)
  $t = New-Object System.Windows.Forms.TextBox
  $t.Multiline = $true; $t.ReadOnly = $true; $t.ScrollBars = 'Vertical'
  $t.BackColor = C $script:C.bg; $t.ForeColor = C $script:C.muted
  $t.BorderStyle = 'FixedSingle'; $t.Font = New-Object System.Drawing.Font('Consolas', 9)
  $t.Width = 780; $t.Height = $Height; $t.WordWrap = $false
  return $t
}

# --- status dot icons (green = mounted, grey = stopped) ---------------------
function New-DotIcon {
  param([string]$Hex)
  $bmp = New-Object System.Drawing.Bitmap 32, 32
  $g = [System.Drawing.Graphics]::FromImage($bmp)
  $g.SmoothingMode = [System.Drawing.Drawing2D.SmoothingMode]::AntiAlias
  $g.Clear([System.Drawing.Color]::Transparent)
  $g.FillEllipse((New-Object System.Drawing.SolidBrush (C $Hex)), 3, 3, 26, 26)
  $g.DrawEllipse((New-Object System.Drawing.Pen ([System.Drawing.Color]::FromArgb(210, 255, 255, 255)), 2), 3, 3, 26, 26)
  $g.FillEllipse((New-Object System.Drawing.SolidBrush ([System.Drawing.Color]::FromArgb(235, 255, 255, 255))), 12, 12, 8, 8)
  $g.Dispose()
  $icon = [System.Drawing.Icon]::FromHandle($bmp.GetHicon())
  $bmp.Dispose()
  return $icon
}

# ============================================================================
#  state
# ============================================================================
$script:ui = @{}
$script:pages = @{}
$script:nav = @{}
$script:Letter = Get-DriveLetter
$script:Info = $null
$script:Action = $null          # running background toolkit process
$script:ActionButtons = New-Object System.Collections.ArrayList
$script:IconGreen = New-DotIcon $script:C.green
$script:IconGrey = New-DotIcon $script:C.muted
$script:TrayHintShown = $false
$script:Quitting = $false

# ============================================================================
#  background actions (mount / unmount / index ... run in their own process)
# ============================================================================
function Append-Activity {
  param([string]$Text)
  if (-not $script:ui.ActLog) { return }
  $tb = $script:ui.ActLog
  $tb.AppendText(($Text.TrimEnd()) + "`r`n")
  $tb.SelectionStart = $tb.TextLength; $tb.ScrollToCaret()
}

function Set-Busy {
  param([bool]$Busy, [string]$Label = '')
  foreach ($b in $script:ActionButtons) { $b.Enabled = (-not $Busy) }
  if ($script:ui.Busy) {
    $script:ui.Busy.Visible = $Busy
    if ($Busy) { $script:ui.Busy.Text = "  " + $Label }
  }
}

function Start-Action {
  param([string]$Label, [string]$Script, [string[]]$ScriptArgs, [scriptblock]$OnDone)
  if ($script:Action -and -not $script:Action.Proc.HasExited) {
    Append-Activity "! $($script:Action.Label) is still running - wait for it to finish."
    return
  }
  $file = Join-Path (Join-Path $script:ToolRoot 'bin') $Script
  if (-not (Test-Path $file)) { Append-Activity "! missing script: $file"; return }
  New-Item -ItemType Directory -Force -Path $script:LogsDir | Out-Null
  $out = Join-Path $script:LogsDir ("panel-{0}.log" -f $Label)
  $err = "$out.err"
  $ps = (Get-Command powershell.exe -ErrorAction SilentlyContinue).Source
  if (-not $ps) { $ps = 'powershell.exe' }
  $argList = @('-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', $file) + $ScriptArgs
  Append-Activity ("`r`n== {0}  ({1}) ==" -f $Label, (Get-Date -Format 'HH:mm:ss'))
  try {
    $p = Start-Process -FilePath $ps -ArgumentList $argList -WindowStyle Hidden -PassThru `
      -RedirectStandardOutput $out -RedirectStandardError $err
  } catch { Append-Activity "! could not start $Label : $($_.Exception.Message)"; return }
  $script:Action = @{ Proc = $p; Label = $Label; Out = $out; Err = $err; OnDone = $OnDone }
  Set-Busy $true ("$Label running...")
}

function Complete-Action {
  param([object]$a)
  $text = ''
  foreach ($f in @($a.Out, $a.Err)) {
    if (Test-Path $f) { $text += (Get-Content $f -Raw -ErrorAction SilentlyContinue) }
  }
  if ($text.Trim()) { Append-Activity $text }
  Append-Activity ("-- {0} finished (exit {1}) --" -f $a.Label, $a.Proc.ExitCode)
  Set-Busy $false
  if ($a.OnDone) { & $a.OnDone $a.Proc.ExitCode }
}

# ============================================================================
#  refresh helpers
# ============================================================================
function Get-Info {
  # engine `info`: index stats, letter, mount, vendor, warnings. No credentials needed.
  try {
    $script:Info = Invoke-T2d -Arguments @('info')
  } catch {
    $script:Info = $null
    Append-Activity "! info failed: $($_.Exception.Message)"
  }
  return $script:Info
}

function Refresh-DriveStats {
  $i = Get-Info
  if (-not $i) { return }
  $u = $script:ui
  $u.StatFiles.Text = ('{0:N0}' -f [int]$i.index.files)
  $u.StatDirs.Text = ('{0:N0}' -f [int]$i.index.dirs)
  $u.StatBytes.Text = Format-Bytes ([double]$i.index.bytes)
  $u.StatMode.Text = if ($i.drive.mounted) { if ($i.drive.uploadMode -eq 'cache') { 'Cache' } else { 'Direct' } } else { '-' }
  $warn = @()
  if ($i.vendor.winfsp -eq $false) { $warn += 'WinFsp is not installed - the drive cannot be mounted (winfsp.dev).' }
  if ($i.vendor.rclone -and -not $i.vendor.rcloneOwned) { $warn += 'rclone is the app''s copy - run scripts\vendor-rclone.ps1 to keep your own before uninstalling.' }
  if (-not $i.vendor.rclone) { $warn += 'rclone.exe not found - run scripts\vendor-rclone.ps1.' }
  foreach ($m in @($i.warnings)) { if ($m) { $warn += $m } }
  $u.Warn.Visible = ($warn.Count -gt 0)
  $u.Warn.Text = ($warn -join "`r`n")
}

function Format-Bytes {
  param([double]$b)
  $u = 'B', 'KB', 'MB', 'GB', 'TB'
  $i = 0
  while ($b -ge 1024 -and $i -lt ($u.Count - 1)) { $b /= 1024; $i++ }
  return ('{0:N1} {1}' -f $b, $u[$i])
}

function Get-FreeLetters {
  $used = @{}
  try { Get-PSDrive -PSProvider FileSystem -ErrorAction SilentlyContinue | ForEach-Object { $used[$_.Name.ToUpper()] = $true } } catch { }
  $used[$script:Letter] = $true
  return (65..90 | ForEach-Object { [string][char]$_ } | Where-Object { -not $used[$_] })
}

function Refresh-Mounted {
  $mounted = Test-DriveMounted -Letter $script:Letter
  $u = $script:ui

  if ($u.DriveTitle) { $u.DriveTitle.Text = if ($mounted) { "Tele2Drive ($($script:Letter):)" } else { 'Tele2Drive' } }
  if ($u.DriveSub) {
    $u.DriveSub.Text = if ($mounted) { 'Mounted - open it in File Explorer like a normal drive' } else { 'Not mounted - click Mount drive to connect' }
    $u.DriveSub.ForeColor = C $(if ($mounted) { $script:C.muted } else { $script:C.yellow })
  }
  if ($u.DriveDot) { $u.DriveDot.Image = if ($mounted) { $script:IconGreen.ToBitmap() } else { $script:IconGrey.ToBitmap() } }
  if ($u.BtnMount) { $u.BtnMount.Visible = -not $mounted; $u.BtnMount.Enabled = -not $mounted }
  if ($u.BtnOpen) { $u.BtnOpen.Visible = $mounted }
  if ($u.BtnUnmount) { $u.BtnUnmount.Visible = $mounted }
  if ($u.Letter) { $u.Letter.Enabled = -not $mounted }

  $footer = if ($mounted) { "Running - $($script:Letter): mounted" } else { 'Stopped - drive not mounted' }
  if ($u.StatusBar) { $u.StatusBar.Text = "  $footer"; $u.StatusBar.ForeColor = C $(if ($mounted) { $script:C.green } else { $script:C.muted }) }

  # tray
  if ($script:tray) {
    $script:tray.Icon = if ($mounted) { $script:IconGreen } else { $script:IconGrey }
    $script:tray.Text = if ($mounted) { "Tele2Drive - $($script:Letter): mounted" } else { 'Tele2Drive - not mounted' }
    if ($script:trayMenu) {
      $script:menuOpen.Text = "Open drive $($script:Letter):"
      $script:menuOpen.Visible = $mounted
      $script:menuMount.Visible = -not $mounted
      $script:menuUnmount.Visible = $mounted
    }
  }
  return $mounted
}

function Refresh-StatusPage {
  $u = $script:ui
  if (-not $u.Status) { return }
  $i = Get-Info
  $cfg = Get-ToolConfig
  $py = (Get-Command python -ErrorAction SilentlyContinue).Source
  $nmOk = Test-Path (Join-Path $script:EngineDir 'node_modules\telegram')
  $srcOk = Test-Path (Join-Path $script:EngineDir 'src\webdav.js')
  $vault = Test-Path (Join-Path $script:ConfigDir 'vault.dat')
  $appCfg = Join-Path (Get-AppDataDir -Profile $cfg.profile) 'config.json'
  $rc = Get-RclonePath -Cfg $cfg

  $L = New-Object System.Collections.ArrayList
  $add = { param($k, $v) $L.Add(('{0,-16}: {1}' -f $k, $v)) | Out-Null }

  & $add 'root' $script:ToolRoot
  & $add 'engine deps' $(if ($nmOk) { 'installed' } else { 'MISSING - run bin\install.ps1' })
  & $add 'engine src' $(if ($srcOk) { 'present' } else { 'MISSING - run scripts\sync-engine.ps1' })
  & $add 'index' $(if ($cfg.dataDir) { $cfg.dataDir } else { Join-Path $script:ToolRoot 'data' })
  $L.Add('') | Out-Null
  $L.Add('login') | Out-Null
  & $add 'vault' $(if ($vault) { 'present (config\vault.dat)' } else { 'not present - bin\vault.ps1 -Import' })
  & $add 'app login' $(if (Test-Path $appCfg) { 'available (installed app)' } else { 'not available' })
  & $add 'authSource' $cfg.authSource
  $L.Add('') | Out-Null
  $L.Add('installed app') | Out-Null
  & $add 'installed' (Test-Tele2DriveInstalled)
  & $add 'running' (Test-Tele2DriveRunning)
  & $add 'data dir' (Get-AppDataDir -Profile $cfg.profile)
  $L.Add('') | Out-Null
  $L.Add('drive') | Out-Null
  & $add 'letter' "$($script:Letter):"
  & $add 'mounted' (Test-DriveMounted -Letter $script:Letter)
  & $add 'rclone' ("{0}  [{1}]" -f $rc.From, $(if ($rc.Owned) { 'yours' } else { 'from the app' }))
  & $add 'WinFsp' (Test-WinFsp)
  if ($i) {
    & $add 'index files' ('{0:N0} file(s), {1:N0} folder(s), {2}' -f [int]$i.index.files, [int]$i.index.dirs, (Format-Bytes ([double]$i.index.bytes)))
    & $add 'upload mode' $i.drive.uploadMode
    if ($i.channel) { & $add 'channel' $i.channel.title }
  }
  $u.Status.Text = ($L -join "`r`n")
}

function Refresh-LogPage {
  $u = $script:ui
  if (-not $u.LogText) { return }
  $sel = $u.LogPick.SelectedItem
  if (-not $sel) { $u.LogText.Text = ''; return }
  $p = Join-Path $script:LogsDir $sel
  if (-not (Test-Path $p)) { $u.LogText.Text = "(no file yet: $sel)"; return }
  try {
    $lines = Get-Content $p -Tail 400 -ErrorAction Stop
    $u.LogText.Text = ($lines -join "`r`n")
    $u.LogText.SelectionStart = $u.LogText.TextLength; $u.LogText.ScrollToCaret()
  } catch { $u.LogText.Text = "could not read $sel : $($_.Exception.Message)" }
}

function Refresh-LogList {
  $u = $script:ui
  if (-not $u.LogPick) { return }
  $prev = $u.LogPick.SelectedItem
  $u.LogPick.Items.Clear()
  $u.LogPick.Items.Add("mount-$($script:Letter).log") | Out-Null
  $u.LogPick.Items.Add("mount-$($script:Letter).err.log") | Out-Null
  $u.LogPick.Items.Add('last-cmd.txt') | Out-Null
  foreach ($f in (Get-ChildItem $script:LogsDir -Filter 'upload_*.json' -ErrorAction SilentlyContinue | Sort-Object LastWriteTime -Descending | Select-Object -First 10)) {
    $u.LogPick.Items.Add($f.Name) | Out-Null
  }
  foreach ($f in (Get-ChildItem $script:LogsDir -Filter 'panel-*.log' -ErrorAction SilentlyContinue | Sort-Object LastWriteTime -Descending | Select-Object -First 10)) {
    $u.LogPick.Items.Add($f.Name) | Out-Null
  }
  if ($prev -and $u.LogPick.Items.Contains($prev)) { $u.LogPick.SelectedItem = $prev } else { $u.LogPick.SelectedIndex = 0 }
}

function Test-AutoStart { return (Test-Path -LiteralPath $script:StartupLink) }

function Set-AutoStart {
  param([bool]$On)
  if ($On) {
    $ps = (Get-Command powershell.exe -ErrorAction SilentlyContinue).Source
    if (-not $ps) { $ps = 'powershell.exe' }
    $ws = New-Object -ComObject WScript.Shell
    $s = $ws.CreateShortcut($script:StartupLink)
    $s.TargetPath = $ps
    $s.Arguments = '-NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File "{0}"' -f $script:ScriptPath
    $s.WorkingDirectory = $script:ToolRoot
    $s.WindowStyle = 7   # minimized: no console flash
    $s.Description = 'telegram_drive control panel + tray'
    $s.Save()
  } elseif (Test-Path -LiteralPath $script:StartupLink) {
    Remove-Item -LiteralPath $script:StartupLink -Force
  }
}

function Load-Options {
  $u = $script:ui
  $cfg = Get-ToolConfig
  $u.Letter.Items.Clear()
  foreach ($L in ((Get-FreeLetters) + @($script:Letter) | Select-Object -Unique | Sort-Object)) { $u.Letter.Items.Add("$L`:") | Out-Null }
  $u.Letter.SelectedItem = "$($script:Letter):"
  if (-not $u.Letter.SelectedItem) { $u.Letter.Text = "$($script:Letter):" }
  $u.ModeDirect.Checked = ($cfg.uploadMode -eq 'direct')
  $u.ModeCache.Checked = ($cfg.uploadMode -ne 'direct')
  $u.CacheGB.Value = [Math]::Max(1, [int]$cfg.cacheSizeGB)
  $u.RclonePath.Text = [string]$cfg.rclone
  $u.AutoMount.Checked = ($cfg.autoMount -eq $true)
  $u.AutoStart.Checked = Test-AutoStart
  $u.SettingsFile.Text = (Join-Path $script:ConfigDir 'settings.json')
}

function Save-Options {
  $u = $script:ui
  $file = Join-Path $script:ConfigDir 'settings.json'

  $letter = ([string]$u.Letter.SelectedItem).TrimEnd(':').ToUpper()
  if ($letter) { $script:Letter = $letter }
  $mode = if ($u.ModeDirect.Checked) { 'direct' } else { 'cache' }

  # settings.json (merged, preserving unknown keys)
  $map = @{}
  if (Test-Path $file) {
    try { $j = Get-Content $file -Raw | ConvertFrom-Json; foreach ($p in $j.PSObject.Properties) { $map[$p.Name] = $p.Value } } catch { }
  }
  $map['letter'] = $script:Letter
  $map['cacheSizeGB'] = [int]$u.CacheGB.Value
  $map['uploadMode'] = $mode
  $rcText = ([string]$u.RclonePath.Text).Trim()
  $map['rclone'] = if ($rcText) { $rcText } else { $null }
  $map['autoMount'] = [bool]$u.AutoMount.Checked
  ($map | ConvertTo-Json -Depth 10) | Set-Content -Path $file -Encoding UTF8

  # drive.json holds the effective letter (Get-DriveLetter reads it first)
  $dj = Join-Path $script:ConfigDir 'drive.json'
  $dobj = @{}
  if (Test-Path $dj) { try { $d = Get-Content $dj -Raw | ConvertFrom-Json; foreach ($p in $d.PSObject.Properties) { $dobj[$p.Name] = $p.Value } } catch { } }
  $dobj['letter'] = $script:Letter
  $dobj['uploadMode'] = $mode
  ($dobj | ConvertTo-Json -Depth 10) | Set-Content -Path $dj -Encoding UTF8

  # start-with-Windows: a shortcut in the Startup folder (no admin needed)
  try { Set-AutoStart -On ([bool]$u.AutoStart.Checked) } catch { Append-Activity "! could not update the startup shortcut: $($_.Exception.Message)" }

  Append-Activity "== options saved ==  letter=$($script:Letter): mode=$mode cache=$([int]$u.CacheGB.Value)GB autoMount=$($u.AutoMount.Checked)"
  [System.Windows.Forms.MessageBox]::Show("Options saved.`r`n`r`nLetter: $($script:Letter):`r`nUpload mode: $mode`r`nStart with Windows: $($u.AutoStart.Checked)`r`n`r`nRe-mount the drive for a letter change to apply.", 'Tele2Drive') | Out-Null
  Refresh-Mounted
}

# ============================================================================
#  UI construction
# ============================================================================
$form = New-Object System.Windows.Forms.Form
$form.Text = 'Tele2Drive - telegram_drive'
$form.Size = New-Object System.Drawing.Size(920, 640)
$form.MinimumSize = New-Object System.Drawing.Size(760, 520)
$form.StartPosition = 'CenterScreen'
$form.BackColor = C $script:C.bg
$form.ForeColor = C $script:C.text
$form.Font = F 9
$appIconFile = Join-Path $script:ToolRoot 'repo\assets\icon.ico'
try { if (Test-Path $appIconFile) { $form.Icon = New-Object System.Drawing.Icon($appIconFile) } } catch { }

# --- top bar ---
$top = New-Object System.Windows.Forms.Panel
$top.Dock = 'Top'; $top.Height = 58; $top.BackColor = C $script:C.panel
$form.Controls.Add($top)

$brand = New-Lbl 'Tele2Drive' 13 $script:C.text -Bold
$brand.Location = New-Object System.Drawing.Point(18, 16)
$top.Controls.Add($brand)
$brandSub = New-Lbl 'Telegram as a drive' 8 $script:C.muted
$brandSub.Location = New-Object System.Drawing.Point(122, 21)
$top.Controls.Add($brandSub)

$navFlow = New-Object System.Windows.Forms.FlowLayoutPanel
$navFlow.Location = New-Object System.Drawing.Point(250, 11)
$navFlow.Size = New-Object System.Drawing.Size(500, 40)
$navFlow.BackColor = [System.Drawing.Color]::Transparent
$top.Controls.Add($navFlow)

$userLbl = New-Lbl '' 8 $script:C.muted
$userLbl.Anchor = 'Top,Right'; $userLbl.AutoSize = $false
$userLbl.TextAlign = 'MiddleRight'; $userLbl.Size = New-Object System.Drawing.Size(160, 40)
$userLbl.Location = New-Object System.Drawing.Point(740, 9)
$top.Controls.Add($userLbl)

# --- footer / status bar ---
$footer = New-Object System.Windows.Forms.Panel
$footer.Dock = 'Bottom'; $footer.Height = 28; $footer.BackColor = C $script:C.panel
$form.Controls.Add($footer)
$statusBar = New-Lbl '  Stopped - drive not mounted' 8 $script:C.muted
$statusBar.AutoSize = $false; $statusBar.Size = New-Object System.Drawing.Size(500, 24)
$statusBar.TextAlign = 'MiddleLeft'; $statusBar.Location = New-Object System.Drawing.Point(0, 3)
$footer.Controls.Add($statusBar)
$script:ui.StatusBar = $statusBar
$busy = New-Lbl '' 8 $script:C.yellow
$busy.Anchor = 'Top,Right'; $busy.AutoSize = $false; $busy.TextAlign = 'MiddleRight'
$busy.Size = New-Object System.Drawing.Size(360, 24); $busy.Location = New-Object System.Drawing.Point(540, 3)
$footer.Controls.Add($busy)
$script:ui.Busy = $busy

# --- content host ---
$content = New-Object System.Windows.Forms.Panel
$content.Dock = 'Fill'; $content.AutoScroll = $true; $content.BackColor = C $script:C.bg
$content.Padding = New-Object System.Windows.Forms.Padding(20)
$form.Controls.Add($content)
$content.BringToFront()

function New-Page {
  $p = New-Object System.Windows.Forms.FlowLayoutPanel
  $p.FlowDirection = [System.Windows.Forms.FlowDirection]::TopDown
  $p.WrapContents = $false; $p.AutoSize = $true; $p.AutoSizeMode = [System.Windows.Forms.AutoSizeMode]::GrowAndShrink
  $p.Dock = 'Fill'; $p.BackColor = [System.Drawing.Color]::Transparent
  $p.Visible = $false
  return $p
}

# ---------- page: Drive ----------
$pgDrive = New-Page
$cardDrive = New-Card $null
$disk = New-Object System.Windows.Forms.FlowLayoutPanel
$disk.FlowDirection = [System.Windows.Forms.FlowDirection]::LeftToRight
$disk.AutoSize = $true; $disk.BackColor = [System.Drawing.Color]::Transparent
$diskDot = New-Object System.Windows.Forms.PictureBox
$diskDot.Size = New-Object System.Drawing.Size(36, 36); $diskDot.SizeMode = 'Zoom'
$diskDot.Image = $script:IconGrey.ToBitmap(); $diskDot.Margin = New-Object System.Windows.Forms.Padding(0, 4, 14, 0)
$disk.Controls.Add($diskDot)
$diskText = New-Object System.Windows.Forms.FlowLayoutPanel
$diskText.FlowDirection = [System.Windows.Forms.FlowDirection]::TopDown; $diskText.AutoSize = $true
$diskText.Width = 420; $diskText.BackColor = [System.Drawing.Color]::Transparent
$driveTitle = New-Lbl 'Tele2Drive' 15 $script:C.text -Bold
$driveSub = New-Lbl 'Not mounted' 9 $script:C.yellow
$diskText.Controls.Add($driveTitle); $diskText.Controls.Add($driveSub)
$disk.Controls.Add($diskText)
$cardDrive.Body.Controls.Add($disk) | Out-Null

$diskBtns = New-Object System.Windows.Forms.FlowLayoutPanel
$diskBtns.FlowDirection = [System.Windows.Forms.FlowDirection]::LeftToRight; $diskBtns.AutoSize = $true
$diskBtns.Margin = New-Object System.Windows.Forms.Padding(0, 12, 0, 0)
$btnMount = New-Btn 'Mount drive' -Primary -Width 170
$btnOpen = New-Btn 'Open in Explorer' -Width 170
$btnUnmount = New-Btn 'Unmount' -Width 130
$diskBtns.Controls.Add($btnMount); $diskBtns.Controls.Add($btnOpen); $diskBtns.Controls.Add($btnUnmount)
$cardDrive.Body.Controls.Add($diskBtns) | Out-Null
$pgDrive.Controls.Add($cardDrive.Panel)
$script:ActionButtons.Add($btnMount) | Out-Null
$script:ActionButtons.Add($btnUnmount) | Out-Null
$script:ui.BtnMount = $btnMount; $script:ui.BtnOpen = $btnOpen; $script:ui.BtnUnmount = $btnUnmount

# stats
$cardStats = New-Card 'Drive contents'
$grade = New-Object System.Windows.Forms.FlowLayoutPanel
$grade.FlowDirection = [System.Windows.Forms.FlowDirection]::LeftToRight; $grade.AutoSize = $true
$grade.BackColor = [System.Drawing.Color]::Transparent
function New-Stat {
  param([string]$Caption)
  $box = New-Object System.Windows.Forms.FlowLayoutPanel
  $box.FlowDirection = [System.Windows.Forms.FlowDirection]::TopDown; $box.BackColor = C $script:C.panel2
  $box.Width = 180; $box.Height = 70; $box.Padding = New-Object System.Windows.Forms.Padding(12)
  $box.Margin = New-Object System.Windows.Forms.Padding(0, 0, 12, 0)
  $val = New-Lbl '0' 15 $script:C.blue2 -Bold
  $cap = New-Lbl $Caption 8 $script:C.muted
  $box.Controls.Add($val); $box.Controls.Add($cap)
  return @{ Box = $box; Value = $val }
}
$s1 = New-Stat 'files'; $s2 = New-Stat 'folders'; $s3 = New-Stat 'on Telegram'; $s4 = New-Stat 'mode'
$grade.Controls.Add($s1.Box); $grade.Controls.Add($s2.Box); $grade.Controls.Add($s3.Box); $grade.Controls.Add($s4.Box)
$cardStats.Body.Controls.Add($grade) | Out-Null
$script:ui.StatFiles = $s1.Value; $script:ui.StatDirs = $s2.Value; $script:ui.StatBytes = $s3.Value; $script:ui.StatMode = $s4.Value

$btnRefreshStats = New-Btn 'Refresh' -Width 120
$btnRefreshStats.Margin = New-Object System.Windows.Forms.Padding(0, 12, 0, 0)
$cardStats.Body.Controls.Add($btnRefreshStats) | Out-Null
$pgDrive.Controls.Add($cardStats.Panel)

$warnBox = New-Object System.Windows.Forms.TextBox
$warnBox.Multiline = $true; $warnBox.ReadOnly = $true; $warnBox.BorderStyle = 'FixedSingle'
$warnBox.BackColor = C $script:C.bg; $warnBox.ForeColor = C $script:C.yellow; $warnBox.Font = F 8.5
$warnBox.Width = 820; $warnBox.Height = 56; $warnBox.Visible = $false; $warnBox.ScrollBars = 'Vertical'
$pgDrive.Controls.Add($warnBox)
$script:ui.Warn = $warnBox

$script:pages['drive'] = $pgDrive
$script:ui.DriveTitle = $driveTitle; $script:ui.DriveSub = $driveSub; $script:ui.DriveDot = $diskDot

# ---------- page: Index ----------
$pgIndex = New-Page
$cardIndex = New-Card 'Drive index'
$cardIndex.Body.Controls.Add((New-Lbl 'The drive index (which file is which Telegram message) lives in data\indice.json. The same index also travels inside the Telegram channel, which is how other computers restore it.' 8.5 $script:C.muted)) | Out-Null
$idxBtns = New-Object System.Windows.Forms.FlowLayoutPanel
$idxBtns.FlowDirection = [System.Windows.Forms.FlowDirection]::LeftToRight; $idxBtns.AutoSize = $true
$idxBtns.Margin = New-Object System.Windows.Forms.Padding(0, 8, 0, 0)
$btnIdxImport = New-Btn 'Import' -Width 110
$btnIdxSync = New-Btn 'Sync from channel' -Width 170
$btnIdxBackup = New-Btn 'Backup to channel' -Primary -Width 170
$btnIdxStatus = New-Btn 'Status' -Width 100
$idxBtns.Controls.Add($btnIdxImport); $idxBtns.Controls.Add($btnIdxSync); $idxBtns.Controls.Add($btnIdxBackup); $idxBtns.Controls.Add($btnIdxStatus)
$cardIndex.Body.Controls.Add($idxBtns) | Out-Null
foreach ($b in @($btnIdxImport, $btnIdxSync, $btnIdxBackup, $btnIdxStatus)) { $script:ActionButtons.Add($b) | Out-Null }

$idxListFlow = New-Object System.Windows.Forms.FlowLayoutPanel
$idxListFlow.FlowDirection = [System.Windows.Forms.FlowDirection]::LeftToRight; $idxListFlow.AutoSize = $true
$idxListFlow.Margin = New-Object System.Windows.Forms.Padding(0, 14, 0, 0)
$idxListFlow.Controls.Add((New-Lbl 'List folder:' 9 $script:C.text)) | Out-Null
$idxPath = New-Object System.Windows.Forms.TextBox
$idxPath.Text = '/'; $idxPath.Width = 300; $idxPath.BackColor = C $script:C.bg; $idxPath.ForeColor = C $script:C.text; $idxPath.BorderStyle = 'FixedSingle'
$idxListFlow.Controls.Add($idxPath) | Out-Null
$btnIdxList = New-Btn 'List' -Width 90
$btnIdxExport = New-Btn 'Export...' -Width 110
$idxListFlow.Controls.Add($btnIdxList); $idxListFlow.Controls.Add($btnIdxExport)
$script:ActionButtons.Add($btnIdxList) | Out-Null
$cardIndex.Body.Controls.Add($idxListFlow) | Out-Null
$pgIndex.Controls.Add($cardIndex.Panel)

$cardAct = New-Card 'Activity'
$actLog = New-Multiline 260
$cardAct.Body.Controls.Add($actLog) | Out-Null
$pgIndex.Controls.Add($cardAct.Panel)
$script:ui.ActLog = $actLog

$script:pages['index'] = $pgIndex

# ---------- page: Status ----------
$pgStatus = New-Page
$cardStatus = New-Card 'Status'
$statusBox = New-Multiline 360
$statusBox.Font = New-Object System.Drawing.Font('Consolas', 9.5)
$cardStatus.Body.Controls.Add($statusBox) | Out-Null
$statBtns = New-Object System.Windows.Forms.FlowLayoutPanel
$statBtns.FlowDirection = [System.Windows.Forms.FlowDirection]::LeftToRight; $statBtns.AutoSize = $true
$statBtns.Margin = New-Object System.Windows.Forms.Padding(0, 10, 0, 0)
$btnCheckLogin = New-Btn 'Check login (account)' -Width 180
$btnOpenData = New-Btn 'Open data folder' -Width 150
$btnOpenLogs = New-Btn 'Open logs folder' -Width 150
$statBtns.Controls.Add($btnCheckLogin); $statBtns.Controls.Add($btnOpenData); $statBtns.Controls.Add($btnOpenLogs)
$cardStatus.Body.Controls.Add($statBtns) | Out-Null
$script:ActionButtons.Add($btnCheckLogin) | Out-Null
$pgStatus.Controls.Add($cardStatus.Panel)
$script:ui.Status = $statusBox
$script:pages['status'] = $pgStatus

# ---------- page: Options ----------
$pgOptions = New-Page

# card: Drive
$cardDriveOpt = New-Card 'Drive'
$cardDriveOpt.Body.Controls.Add((New-Lbl 'How the drive appears and how the panel starts.' 8.5 $script:C.muted)) | Out-Null
$rowLetter = New-Object System.Windows.Forms.FlowLayoutPanel
$rowLetter.FlowDirection = [System.Windows.Forms.FlowDirection]::LeftToRight; $rowLetter.AutoSize = $true
$rowLetter.Margin = New-Object System.Windows.Forms.Padding(0, 8, 0, 0)
$rowLetter.Controls.Add((New-Lbl 'Letter' 9 $script:C.text)) | Out-Null
$letterCombo = New-Object System.Windows.Forms.ComboBox
$letterCombo.DropDownStyle = 'DropDownList'; $letterCombo.Width = 90
$letterCombo.BackColor = C $script:C.bg; $letterCombo.ForeColor = C $script:C.text
$rowLetter.Controls.Add($letterCombo) | Out-Null
$cardDriveOpt.Body.Controls.Add($rowLetter) | Out-Null
$script:ui.Letter = $letterCombo
$chkAutoMount = New-Object System.Windows.Forms.CheckBox
$chkAutoMount.Text = 'Mount the drive automatically when the panel opens'
$chkAutoMount.AutoSize = $true; $chkAutoMount.ForeColor = C $script:C.text
$chkAutoMount.Margin = New-Object System.Windows.Forms.Padding(0, 10, 0, 0)
$cardDriveOpt.Body.Controls.Add($chkAutoMount) | Out-Null
$script:ui.AutoMount = $chkAutoMount
$chkAutoStart = New-Object System.Windows.Forms.CheckBox
$chkAutoStart.Text = 'Start the panel with Windows (minimized to the tray)'
$chkAutoStart.AutoSize = $true; $chkAutoStart.ForeColor = C $script:C.text
$chkAutoStart.Margin = New-Object System.Windows.Forms.Padding(0, 6, 0, 0)
$cardDriveOpt.Body.Controls.Add($chkAutoStart) | Out-Null
$script:ui.AutoStart = $chkAutoStart
$pgOptions.Controls.Add($cardDriveOpt.Panel)

# card: How copies go to Telegram
$cardMode = New-Card 'How copies go to Telegram'
$cardMode.Body.Controls.Add((New-Lbl "A file copied onto the drive is sent to Telegram by the toolkit's own engine (rclone + WinFsp)." 8.5 $script:C.muted)) | Out-Null
$modeCache = New-Object System.Windows.Forms.RadioButton
$modeCache.Text = 'With disk cache (recommended)'
$modeCache.AutoSize = $true; $modeCache.ForeColor = C $script:C.text
$modeCache.Font = F 9 ([System.Drawing.FontStyle]::Bold)
$modeCache.Margin = New-Object System.Windows.Forms.Padding(0, 8, 0, 0)
$lblModeCache = New-Lbl 'The copy finishes fast and the upload continues in the background. Lets you edit files right on the drive.' 8 $script:C.muted
$lblModeCache.Margin = New-Object System.Windows.Forms.Padding(20, 0, 0, 0)
$modeDirect = New-Object System.Windows.Forms.RadioButton
$modeDirect.Text = 'Direct upload'
$modeDirect.AutoSize = $true; $modeDirect.ForeColor = C $script:C.text
$modeDirect.Font = F 9 ([System.Drawing.FontStyle]::Bold)
$modeDirect.Margin = New-Object System.Windows.Forms.Padding(0, 8, 0, 0)
$lblModeDirect = New-Lbl 'The copy window moves at the real upload pace. Nothing is stored on the local disk.' 8 $script:C.muted
$lblModeDirect.Margin = New-Object System.Windows.Forms.Padding(20, 0, 0, 0)
$cardMode.Body.Controls.Add($modeCache) | Out-Null
$cardMode.Body.Controls.Add($lblModeCache) | Out-Null
$cardMode.Body.Controls.Add($modeDirect) | Out-Null
$cardMode.Body.Controls.Add($lblModeDirect) | Out-Null
$script:ui.ModeCache = $modeCache; $script:ui.ModeDirect = $modeDirect
$rowCache = New-Object System.Windows.Forms.FlowLayoutPanel
$rowCache.FlowDirection = [System.Windows.Forms.FlowDirection]::LeftToRight; $rowCache.AutoSize = $true
$rowCache.Margin = New-Object System.Windows.Forms.Padding(0, 10, 0, 0)
$rowCache.Controls.Add((New-Lbl 'Maximum upload cache (GB)' 9 $script:C.text)) | Out-Null
$cacheGB = New-Object System.Windows.Forms.NumericUpDown
$cacheGB.Minimum = 1; $cacheGB.Maximum = 500; $cacheGB.Width = 80
$cacheGB.BackColor = C $script:C.bg; $cacheGB.ForeColor = C $script:C.text; $cacheGB.BorderStyle = 'FixedSingle'
$rowCache.Controls.Add($cacheGB) | Out-Null
$cardMode.Body.Controls.Add($rowCache) | Out-Null
$script:ui.CacheGB = $cacheGB
$pgOptions.Controls.Add($cardMode.Panel)

# card: rclone
$cardRc = New-Card 'rclone'
$cardRc.Body.Controls.Add((New-Lbl 'rclone mounts the drive letter. Leave blank to use the toolkit''s own copy (vendor\rclone.exe).' 8.5 $script:C.muted)) | Out-Null
$rowRc = New-Object System.Windows.Forms.FlowLayoutPanel
$rowRc.FlowDirection = [System.Windows.Forms.FlowDirection]::LeftToRight; $rowRc.AutoSize = $true
$rowRc.Margin = New-Object System.Windows.Forms.Padding(0, 8, 0, 0)
$rcPath = New-Object System.Windows.Forms.TextBox
$rcPath.Width = 460; $rcPath.BackColor = C $script:C.bg; $rcPath.ForeColor = C $script:C.text; $rcPath.BorderStyle = 'FixedSingle'
$rowRc.Controls.Add($rcPath) | Out-Null
$btnRcBrowse = New-Btn 'Browse...' -Width 90
$rowRc.Controls.Add($btnRcBrowse) | Out-Null
$cardRc.Body.Controls.Add($rowRc) | Out-Null
$script:ui.RclonePath = $rcPath
$pgOptions.Controls.Add($cardRc.Panel)

# card: Account and data
$cardData = New-Card 'Account and data'
$cardData.Body.Controls.Add((New-Lbl 'The files and the index are stored in the private Telegram channel. The index is also kept in the channel, pinned.' 8.5 $script:C.muted)) | Out-Null
$rowData = New-Object System.Windows.Forms.FlowLayoutPanel
$rowData.FlowDirection = [System.Windows.Forms.FlowDirection]::LeftToRight; $rowData.AutoSize = $true
$rowData.Margin = New-Object System.Windows.Forms.Padding(0, 8, 0, 0)
$btnOptBackup = New-Btn 'Save index to Telegram now' -Width 220
$btnOptData = New-Btn 'Open data folder' -Width 150
$rowData.Controls.Add($btnOptBackup); $rowData.Controls.Add($btnOptData)
$cardData.Body.Controls.Add($rowData) | Out-Null
$script:ActionButtons.Add($btnOptBackup) | Out-Null
$pgOptions.Controls.Add($cardData.Panel)

# save row
$rowSave = New-Object System.Windows.Forms.FlowLayoutPanel
$rowSave.FlowDirection = [System.Windows.Forms.FlowDirection]::LeftToRight; $rowSave.AutoSize = $true
$rowSave.Margin = New-Object System.Windows.Forms.Padding(0, 4, 0, 0)
$btnSave = New-Btn 'Save options' -Primary -Width 150
$rowSave.Controls.Add($btnSave) | Out-Null
$settingsLbl = New-Lbl '' 8.5 $script:C.muted
$settingsLbl.Margin = New-Object System.Windows.Forms.Padding(12, 8, 0, 0)
$rowSave.Controls.Add($settingsLbl) | Out-Null
$pgOptions.Controls.Add($rowSave)
$script:ui.SettingsFile = $settingsLbl

$script:pages['options'] = $pgOptions

# ---------- page: Log ----------
$pgLog = New-Page
$cardLog = New-Card 'Log'
$rowLog = New-Object System.Windows.Forms.FlowLayoutPanel
$rowLog.FlowDirection = [System.Windows.Forms.FlowDirection]::LeftToRight; $rowLog.AutoSize = $true
$logPick = New-Object System.Windows.Forms.ComboBox
$logPick.DropDownStyle = 'DropDownList'; $logPick.Width = 360
$logPick.BackColor = C $script:C.bg; $logPick.ForeColor = C $script:C.text
$rowLog.Controls.Add($logPick) | Out-Null
$btnLogRefresh = New-Btn 'Refresh' -Width 100
$rowLog.Controls.Add($btnLogRefresh) | Out-Null
$cardLog.Body.Controls.Add($rowLog) | Out-Null
$logText = New-Multiline 360
$logText.Margin = New-Object System.Windows.Forms.Padding(0, 10, 0, 0)
$cardLog.Body.Controls.Add($logText) | Out-Null
$pgLog.Controls.Add($cardLog.Panel)
$script:ui.LogPick = $logPick; $script:ui.LogText = $logText
$script:pages['log'] = $pgLog

# add pages to content
foreach ($k in @('drive', 'index', 'status', 'options', 'log')) {
  $content.Controls.Add($script:pages[$k])
}

# ============================================================================
#  navigation
# ============================================================================
function Show-Page {
  param([string]$Name)
  foreach ($k in $script:pages.Keys) { $script:pages[$k].Visible = ($k -eq $Name) }
  foreach ($k in $script:nav.Keys) {
    $b = $script:nav[$k]
    if ($k -eq $Name) { $b.BackColor = C $script:C.panel2; $b.ForeColor = C $script:C.text }
    else { $b.BackColor = [System.Drawing.Color]::Transparent; $b.ForeColor = C $script:C.muted }
  }
  switch ($Name) {
    'drive' { Refresh-Mounted | Out-Null }
    'index' { }
    'status' { Refresh-StatusPage }
    'options' { Load-Options }
    'log' { Refresh-LogList; Refresh-LogPage }
  }
}

$navNames = @{ drive = 'Drive'; index = 'Index'; status = 'Status'; options = 'Options'; log = 'Log' }
foreach ($k in @('drive', 'index', 'status', 'options', 'log')) {
  $b = New-Object System.Windows.Forms.Button
  $b.Text = $navNames[$k]; $b.Width = 88; $b.Height = 34
  $b.FlatStyle = [System.Windows.Forms.FlatStyle]::Flat; $b.FlatAppearance.BorderSize = 0
  $b.Font = F 9 ([System.Drawing.FontStyle]::Bold)
  $b.ForeColor = C $script:C.muted; $b.BackColor = [System.Drawing.Color]::Transparent
  $b.Margin = New-Object System.Windows.Forms.Padding(2)
  $name = $k
  $b.Add_Click({ Show-Page $name }.GetNewClosure())
  $navFlow.Controls.Add($b)
  $script:nav[$k] = $b
}

# ============================================================================
#  actions wiring
# ============================================================================
$btnMount.Add_Click({
    $letter = $script:Letter
    $onDone = { param($code) Refresh-DriveStats; Refresh-Mounted | Out-Null }
    Start-Action 'mount' 'mount.ps1' @('-Letter', $letter) $onDone
  })
$btnUnmount.Add_Click({
    $letter = $script:Letter
    $onDone = { param($code) Refresh-Mounted | Out-Null }
    Start-Action 'unmount' 'unmount.ps1' @('-Letter', $letter) $onDone
  })
$btnOpen.Add_Click({ try { Start-Process explorer.exe "$($script:Letter):\" } catch { } })
$btnRefreshStats.Add_Click({ Refresh-DriveStats })

$btnIdxImport.Add_Click({
    Start-Action 'index-import' 'index.ps1' @('-Import') { param($c) Refresh-DriveStats }
  })
$btnIdxSync.Add_Click({
    Start-Action 'index-sync' 'index.ps1' @('-Sync') { param($c) Refresh-DriveStats }
  })
$btnIdxBackup.Add_Click({
    Start-Action 'index-backup' 'index.ps1' @('-Backup') { param($c) Refresh-DriveStats }
  })
$btnIdxStatus.Add_Click({
    Start-Action 'index-status' 'index.ps1' @() { param($c) Refresh-DriveStats }
  })
$btnIdxList.Add_Click({
    $p = $idxPath.Text; if (-not $p) { $p = '/' }
    Start-Action 'index-list' 'index.ps1' @('-List', '-Path', $p) $null
  })
$btnIdxExport.Add_Click({
    $dlg = New-Object System.Windows.Forms.SaveFileDialog
    $dlg.Filter = 'JSON (*.json)|*.json|All files (*.*)|*.*'
    $dlg.FileName = 'indice-export.json'
    if ($dlg.ShowDialog() -eq [System.Windows.Forms.DialogResult]::OK) {
      Start-Action 'index-export' 'index.ps1' @('-Export', $dlg.FileName) $null
    }
  })

$btnCheckLogin.Add_Click({
    Start-Action 'check-login' 'test-connection.ps1' @() { param($c) Refresh-StatusPage }
  })
$btnOpenData.Add_Click({ try { Start-Process explorer.exe (Join-Path $script:ToolRoot 'data') } catch { } })
$btnOpenLogs.Add_Click({ try { Start-Process explorer.exe $script:LogsDir } catch { } })

$btnRcBrowse.Add_Click({
    $dlg = New-Object System.Windows.Forms.OpenFileDialog
    $dlg.Filter = 'rclone.exe|rclone.exe|Executables (*.exe)|*.exe'
    if ($dlg.ShowDialog() -eq [System.Windows.Forms.DialogResult]::OK) { $rcPath.Text = $dlg.FileName }
  })
$btnSave.Add_Click({ Save-Options })
$btnOptBackup.Add_Click({
    Start-Action 'index-backup' 'index.ps1' @('-Backup') { param($c) Refresh-DriveStats }
  })
$btnOptData.Add_Click({ try { Start-Process explorer.exe (Join-Path $script:ToolRoot 'data') } catch { } })

$btnLogRefresh.Add_Click({ Refresh-LogList; Refresh-LogPage })
$logPick.Add_SelectedIndexChanged({ Refresh-LogPage })

# ============================================================================
#  tray icon
# ============================================================================
$script:tray = New-Object System.Windows.Forms.NotifyIcon
$script:tray.Icon = $script:IconGrey
$script:tray.Text = 'Tele2Drive'
$script:tray.Visible = $true

$menu = New-Object System.Windows.Forms.ContextMenuStrip
$script:trayMenu = $menu
$miOpen = $menu.Items.Add('Open control panel')
$script:menuOpen = $menu.Items.Add("Open drive $($script:Letter):")
$script:menuMount = $menu.Items.Add('Mount drive')
$script:menuUnmount = $menu.Items.Add('Unmount')
$menu.Items.Add('-') | Out-Null
$miStatus = $menu.Items.Add('Status')
$menu.Items.Add('-') | Out-Null
$miQuit = $menu.Items.Add('Quit')
$script:tray.ContextMenuStrip = $menu

function Show-Panel {
  $form.Show()
  if ($form.WindowState -eq 'Minimized') { $form.WindowState = 'Normal' }
  $form.Activate(); $form.BringToFront()
}
$script:tray.Add_MouseDoubleClick({ Show-Panel })
$miOpen.Add_Click({ Show-Panel })
$script:menuOpen.Add_Click({ try { Start-Process explorer.exe "$($script:Letter):\" } catch { } })
$script:menuMount.Add_Click({
    Start-Action 'mount' 'mount.ps1' @('-Letter', $script:Letter) { param($c) Refresh-DriveStats; Refresh-Mounted | Out-Null }
  })
$script:menuUnmount.Add_Click({
    Start-Action 'unmount' 'unmount.ps1' @('-Letter', $script:Letter) { param($c) Refresh-Mounted | Out-Null }
  })
$miStatus.Add_Click({ Show-Panel; Show-Page 'status' })
$miQuit.Add_Click({
    $script:Quitting = $true
    $script:tray.Visible = $false
    $script:tray.Dispose()
    [System.Windows.Forms.Application]::Exit()
  })

$form.Add_Resize({
    if ($form.WindowState -eq 'Minimized') { $form.Hide() }
  })
$form.Add_FormClosing({
    param($s, $e)
    if ($script:Quitting) { return }
    $e.Cancel = $true
    $form.Hide()
    if (-not $script:TrayHintShown) {
      $script:TrayHintShown = $true
      try { $script:tray.ShowBalloonTip(4000, 'Tele2Drive', 'Still running here in the tray. The drive stays mounted.', [System.Windows.Forms.ToolTipIcon]::Info) } catch { }
    }
  })

# ============================================================================
#  periodic refresh (cheap checks only; the UI thread stays responsive)
# ============================================================================
$timer = New-Object System.Windows.Forms.Timer
$timer.Interval = 2500
$timer.Add_Tick({
    try {
      if ($script:Action -and $script:Action.Proc.HasExited) {
        $a = $script:Action; $script:Action = $null
        Complete-Action $a
      }
      Refresh-Mounted | Out-Null
    } catch { }
  })
$timer.Start()

# ============================================================================
#  go
# ============================================================================
Show-Page 'drive'
Refresh-Mounted | Out-Null

# auto-mount on open (Options) and one balloon so the tray icon is easy to find.
try {
  $cfg0 = Get-ToolConfig
  if ($cfg0.autoMount -eq $true -and -not (Test-DriveMounted -Letter $script:Letter)) {
    Start-Action 'mount' 'mount.ps1' @('-Letter', $script:Letter) { param($c) Refresh-DriveStats; Refresh-Mounted | Out-Null }
  }
} catch { }
if (-not $script:TrayHintShown) {
  $script:TrayHintShown = $true
  try { $script:tray.ShowBalloonTip(6000, 'telegram_drive', 'Running in the tray (green = drive mounted). Do not see the icon? Click the "^" next to the clock.', [System.Windows.Forms.ToolTipIcon]::Info) } catch { }
}

if (-not $Console) {
  try { Add-Type -Namespace T2DWin -Name Native -MemberDefinition '[DllImport("kernel32.dll")] public static extern bool FreeConsole();' -ErrorAction SilentlyContinue } catch { }
  try { [T2DWin.Native]::FreeConsole() | Out-Null } catch { }
}
[System.Windows.Forms.Application]::Run($form)
$script:tray.Dispose()
$script:Mutex.ReleaseMutex()
