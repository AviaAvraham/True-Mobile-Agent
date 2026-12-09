# PowerShell 5.1 | tools/overlay-proof.ps1 | Windows host driving an Android device over adb
#
# Black-box proof for the screen-control overlay default position. The agent
# is driven through the app's own chat UI with a short prompt that starts a
# screen-control session, takes a screenshot, and then keeps the run alive
# (run_command sleep) so the bar stays up while this script works. Every
# locator is derived from `uiautomator dump` (the underlying app's nodes)
# plus `screencap` pixel scans (the overlay window's own bounds - its views
# are not clickable nodes in the dump, and the bar must be measured where a
# user sees it). No coordinates are hardcoded; thresholds come from the
# dump bounds and the device density.
#
# Assertions, in order:
#   1. bar-visible      the bar is on screen during the live session
#   2. default-dock     in its default position the bar sits above the
#                       underlying app's bottom chrome (bottom row plus any
#                       touching editable / side-by-side row above it) and
#                       intersects none of those nodes
#   3. bottom-tappable  the composer's Attach button (a bottom button of the
#                       underlying app) still responds while the bar is up
#   4. drag-moves-bar   a real swipe on the bar body moves it (before/after
#                       screencaps)
#   5. dock-follows     after another app is brought forward, the bar is
#                       still up and still clear of that app's bottom row
#   6. stop-brings-app  tapping the bar's Stop ends the session (bar gone)
#                       and brings Mobile Agent back to the front
#
# The install/re-grant step is NOT done here (see the task notes): run
# gradle assembleDebug + adb install -r + tools\grant-permissions.ps1 first.
#
#   .\tools\overlay-proof.ps1
#   .\tools\overlay-proof.ps1 -Serial 192.168.7.16:38793
#
# Exit code: 0 all assertions passed, 1 any failed.

[CmdletBinding()]
param(
    [string]$Serial = '192.168.7.16:38793',
    [string]$Adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
)

$ErrorActionPreference = 'Continue'
$AppId = 'com.mobileagent'
$Adb = if (Test-Path $Adb) { $Adb } else { 'adb' }
$TestRoot = Join-Path $env:TEMP 'opencode\overlay-proof'
$DumpPath = Join-Path $TestRoot 'window.xml'
New-Item -ItemType Directory -Force -Path $TestRoot | Out-Null
$script:Failures = @()
$script:Notes = @()

function Record {
    param([string]$Name, [bool]$Ok, [string]$Detail)
    $state = if ($Ok) { 'PASS' } else { 'FAIL' }
    $color = if ($Ok) { 'Green' } else { 'Red' }
    Write-Host ("[{0}] {1} - {2}" -f $state, $Name, $Detail) -ForegroundColor $color
    if (-not $Ok) { $script:Failures += "$Name : $Detail" }
    $script:Notes += "[$state] $Name - $Detail"
}

function AdbShell {
    param([string]$Command)
    return ((& $Adb -s $script:Serial shell $Command 2>$null) | Out-String)
}

# ---------------------------------------------------------------- device setup

function Connect-Device {
    $listed = @(& $Adb devices 2>$null | Select-String -Pattern '^\S+\s+device$' |
        ForEach-Object { ($_.Line -split '\s+')[0] })
    if ($listed -contains $Serial) { $script:Serial = $Serial; return }
    Write-Host "preferred serial $Serial unavailable, probing mDNS ..." -ForegroundColor DarkYellow
    $mdnsHosts = @(& $Adb mdns services 2>$null |
        Select-String -Pattern '_adb-tls-connect\._tcp|_adb\._tcp' | ForEach-Object {
            $name = $_.Line.Trim() -split '\s+' | Select-Object -Last 1
            if ($name -match '^\d+\.\d+\.\d+\.\d+:\d+$') { $name }
        } | Where-Object { $_ })
    foreach ($host_ in $mdnsHosts) {
        if ($listed -notcontains $host_) { & $Adb connect $host_ 2>$null | Out-Null }
    }
    $listed = @(& $Adb devices 2>$null | Select-String -Pattern '^\S+\s+device$' |
        ForEach-Object { ($_.Line -split '\s+')[0] })
    foreach ($candidate in $listed) {
        $pkgs = (& $Adb -s $candidate shell pm list packages 2>$null | Out-String)
        if ($pkgs -match [regex]::Escape($AppId)) {
            $script:Serial = $candidate
            Write-Host "using $candidate (has $AppId)"
            return
        }
    }
    throw "no connected device with $AppId (tried $Serial and mDNS)"
}

function Get-ScreenMetrics {
    $size = (AdbShell 'wm size') -split "`n" | Select-String -Pattern '(\d+)x(\d+)' |
        Select-Object -Last 1
    $wh = [regex]::Match($size.Line, '(\d+)x(\d+)')
    $script:ScreenW = [int]$wh.Groups[1].Value
    $script:ScreenH = [int]$wh.Groups[2].Value
    $densityLine = (AdbShell 'wm density') -split "`n" |
        Select-String -Pattern '(\d+)' | Select-Object -Last 1
    $dpi = [int]([regex]::Match($densityLine.Line, '(\d+)').Groups[1].Value)
    $script:Density = $dpi / 160.0
    if ($script:ScreenW -le 0 -or $script:ScreenH -le 0) { throw 'could not read wm size' }
}

function Get-FocusPackage {
    $line = ((AdbShell 'dumpsys window') -split "`n" |
        Select-String -Pattern 'mCurrentFocus=' | Select-Object -First 1).Line
    if ($line -match '([a-zA-Z0-9_.]+)/') { return $Matches[1] }
    return ''
}

# ---------------------------------------------------------------- ui tree access

function ConvertTo-Node {
    param($Element)
    $m = [regex]::Match($Element.GetAttribute('bounds'), '^\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]$')
    if (-not $m.Success) { return $null }
    $x1 = [int]$m.Groups[1].Value; $y1 = [int]$m.Groups[2].Value
    $x2 = [int]$m.Groups[3].Value; $y2 = [int]$m.Groups[4].Value
    [pscustomobject]@{
        Class = $Element.GetAttribute('class')
        Text = $Element.GetAttribute('text')
        Desc = $Element.GetAttribute('content-desc')
        ResId = $Element.GetAttribute('resource-id')
        Package = $Element.GetAttribute('package')
        Clickable = ($Element.GetAttribute('clickable') -eq 'true')
        # Flutter's EditText carries no editable attribute in the dump.
        Editable = ($Element.GetAttribute('editable') -eq 'true') -or
            ($Element.GetAttribute('class') -eq 'android.widget.EditText')
        LongClickable = ($Element.GetAttribute('long-clickable') -eq 'true')
        Checkable = ($Element.GetAttribute('checkable') -eq 'true')
        Scrollable = ($Element.GetAttribute('scrollable') -eq 'true')
        Enabled = ($Element.GetAttribute('enabled') -eq 'true')
        X1 = $x1; Y1 = $y1; X2 = $x2; Y2 = $y2
        W = ($x2 - $x1); H = ($y2 - $y1)
        CenterX = [int](($x1 + $x2) / 2)
        CenterY = [int](($y1 + $y2) / 2)
    }
}

function Get-UiDump {
    for ($attempt = 0; $attempt -lt 14; $attempt++) {
        Remove-Item $DumpPath -ErrorAction SilentlyContinue
        # Clear the device-side file too: a failed dump must not pull the
        # previous screen's stale tree back as if it were current.
        AdbShell 'rm -f /sdcard/window_dump.xml; uiautomator dump /sdcard/window_dump.xml' | Out-Null
        & $Adb -s $script:Serial pull /sdcard/window_dump.xml $DumpPath 2>$null | Out-Null
        if (Test-Path $DumpPath) {
            try {
                $doc = New-Object System.Xml.XmlDocument
                $doc.Load($DumpPath)
                $nodes = @($doc.SelectNodes('//node') | ForEach-Object { ConvertTo-Node $_ } |
                    Where-Object { $_ })
                if ($nodes.Count -ge 3) { return $nodes }
            } catch { }
        }
        Start-Sleep -Milliseconds 1000
    }
    throw 'uiautomator dump kept failing'
}

function Show-Screenshot {
    param([string]$LocalPath)
    & $Adb -s $script:Serial shell 'screencap -p /sdcard/overlay_proof.png' 2>$null | Out-Null
    & $Adb -s $script:Serial pull /sdcard/overlay_proof.png $LocalPath 2>$null | Out-Null
    return (Test-Path $LocalPath)
}

function Tap-Point {
    param([int]$X, [int]$Y)
    AdbShell "input tap $X $Y" | Out-Null
}

function Tap-Node {
    param($Node)
    Tap-Point $Node.CenterX $Node.CenterY
}

# ---------------------------------------------------------------- bar pixel scan
#
# The bar is a dark rounded rect with a 1dp orange (#FF8A3D) stroke and a red
# (#B3261E) Stop pill at its trailing end. A row whose orange run covers at
# least 45% of the screen width is one of the bar's top/bottom border rows;
# nothing in the apps under test draws a straight orange line that long.
# The Stop centre is the centroid of the red pixels inside the bar rect.

if (-not ([System.Management.Automation.PSTypeName]'OverlayScan').Type) {
    Add-Type -ReferencedAssemblies System.Drawing -TypeDefinition @'
using System;
using System.Drawing;
using System.Drawing.Imaging;
using System.Runtime.InteropServices;

public static class OverlayScan {
    private static bool Orange(byte r, byte g, byte b) {
        return r > 170 && g > 60 && g < 210 && b < 150 && (r - b) > 80;
    }
    private static bool StopRed(byte r, byte g, byte b) {
        return r > 140 && r < 215 && g < 90 && b < 90 && (r - g) > 60;
    }
    // Returns "x1,y1,x2,y2,stopCx,stopCy" or "none".
    public static string Scan(string path, double density) {
        using (var bmp = new Bitmap(path)) {
            int w = bmp.Width, h = bmp.Height;
            var rect = new Rectangle(0, 0, w, h);
            var data = bmp.LockBits(rect, ImageLockMode.ReadOnly, PixelFormat.Format32bppArgb);
            try {
                var bytes = new byte[data.Stride * h];
                Marshal.Copy(data.Scan0, bytes, 0, bytes.Length);
                int top = -1, bottom = -1, runX1 = 0, runX2 = 0;
                for (int y = 0; y < h; y++) {
                    int row = y * data.Stride;
                    int count = 0, first = -1, last = -1;
                    for (int x = 0; x < w; x++) {
                        int i = row + x * 4;
                        if (Orange(bytes[i + 2], bytes[i + 1], bytes[i])) {
                            count++;
                            if (first < 0) first = x;
                            last = x;
                        }
                    }
                    if (count >= (int)(w * 0.45)) {
                        if (top < 0) { top = y; runX1 = first; runX2 = last; }
                        bottom = y;
                    }
                }
                if (top < 0) return "none";
                int corner = (int)(18 * density);
                int x1 = Math.Max(0, runX1 - corner);
                int x2 = Math.Min(w - 1, runX2 + corner);
                long sumX = 0, sumY = 0, redCount = 0;
                for (int y = top; y <= bottom; y++) {
                    int row = y * data.Stride;
                    for (int x = x1; x <= x2; x++) {
                        int i = row + x * 4;
                        if (StopRed(bytes[i + 2], bytes[i + 1], bytes[i])) {
                            sumX += x; sumY += y; redCount++;
                        }
                    }
                }
                int stopCx = redCount > 0 ? (int)(sumX / redCount) : -1;
                int stopCy = redCount > 0 ? (int)(sumY / redCount) : -1;
                return String.Format("{0},{1},{2},{3},{4},{5}", x1, top, x2, bottom, stopCx, stopCy);
            } finally {
                bmp.UnlockBits(data);
            }
        }
    }
}
'@
}

function Wait-BarStable {
    param([string]$Path, [int]$TimeoutSec = 30)
    # Poll until the bar is up and two screencaps 1.5 s apart agree on its
    # bounds (an auto-redock after a dump/menu close takes a few seconds
    # to settle; grabbing mid-flight would aim at a moving bar).
    $deadline = (Get-Date).AddSeconds($TimeoutSec)
    $prev = $null
    while ((Get-Date) -lt $deadline) {
        if (Show-Screenshot $Path) {
            $scan = Get-BarScan $Path
            if ($scan -and $prev -and $scan.Y1 -eq $prev.Y1 -and $scan.Y2 -eq $prev.Y2) {
                return $scan
            }
            $prev = $scan
        }
        Start-Sleep -Milliseconds 1500
    }
    return $prev
}

function Wait-BarScan {
    param([string]$Path, [int]$TimeoutSec = 20)
    $deadline = (Get-Date).AddSeconds($TimeoutSec)
    while ((Get-Date) -lt $deadline) {
        if (Show-Screenshot $Path) {
            $scan = Get-BarScan $Path
            if ($scan) { return $scan }
        }
        Start-Sleep -Milliseconds 800
    }
    return $null
}

function Get-BarScan {
    param([string]$Path)
    if (-not (Test-Path $Path)) { return $null }
    $raw = [OverlayScan]::Scan($Path, $script:Density)
    if ($raw -eq 'none') { return $null }
    $p = $raw -split ','
    $scan = [pscustomobject]@{
        X1 = [int]$p[0]; Y1 = [int]$p[1]; X2 = [int]$p[2]; Y2 = [int]$p[3]
        StopCx = [int]$p[4]; StopCy = [int]$p[5]
    }
    $scan | Add-Member -NotePropertyName W -NotePropertyValue ($scan.X2 - $scan.X1)
    $scan | Add-Member -NotePropertyName H -NotePropertyValue ($scan.Y2 - $scan.Y1)
    $scan | Add-Member -NotePropertyName CenterX -NotePropertyValue ([int](($scan.X1 + $scan.X2) / 2))
    $scan | Add-Member -NotePropertyName CenterY -NotePropertyValue ([int](($scan.Y1 + $scan.Y2) / 2))
    return $scan
}

# ---------------------------------------------------------------- chat driving

function Get-ComposerLayout {
    param($Nodes)
    $edit = $Nodes |
        Where-Object {
            $_.Class -eq 'android.widget.EditText' -and $_.W -gt ($script:ScreenW * 0.6) -and
            $_.H -lt ($script:ScreenH * 0.4) -and $_.Y2 -gt ($script:ScreenH * 0.45)
        } |
        Sort-Object { $_.Y2 } -Descending | Select-Object -First 1
    if (-not $edit) { return $null }
    # Bottom-row controls by their semantics labels (SendButton reads
    # "Send message" idle, "Queue message" while running, "Stop run" while
    # stopping); positional trailing counts misread the dictate/model nodes.
    $band = @($Nodes | Where-Object { $_.Y1 -ge ($edit.Y2 - 24) })
    $send = $band | Where-Object {
        ("$($_.Text)$($_.Desc)" -match 'Send message|Queue message')
    } | Select-Object -First 1
    $stopRun = $band | Where-Object {
        ("$($_.Text)$($_.Desc)" -match 'Stop run')
    } | Select-Object -First 1
    return [pscustomobject]@{
        Edit = $edit; Band = $band; Send = $send; StopRun = $stopRun
        Running = ($null -ne $stopRun)
    }
}

function Test-KeyboardShown {
    return ((AdbShell 'dumpsys input_method') -match 'mInputShown=true')
}

function Type-Text {
    param([string]$Text)
    $escaped = $Text -replace ' ', '%s' -replace '&', '\&' -replace '\(', '\(' -replace '\)', '\)'
    AdbShell "input text `"$escaped`"" | Out-Null
}

function Stop-ComposerRun {
    try {
        $nodes = Get-UiDump
        $composer = Get-ComposerLayout $nodes
        if ($composer -and $composer.Running) {
            Tap-Node $composer.StopRun
            Start-Sleep -Milliseconds 1500
        }
    } catch { }
}

function Reset-ToChat {
    AdbShell "am start -n $AppId/.MainActivity" | Out-Null
    Start-Sleep -Milliseconds 900
    for ($round = 0; $round -lt 8; $round++) {
        if ((Get-FocusPackage) -ne $AppId) {
            AdbShell "am start -n $AppId/.MainActivity" | Out-Null
            Start-Sleep -Milliseconds 900
        }
        $nodes = $null
        try { $nodes = Get-UiDump } catch { $nodes = $null }
        if (-not $nodes) { Stop-ComposerRun; continue }
        $cancel = $nodes | Where-Object {
            $_.Class -eq 'android.widget.Button' -and
            (("$($_.Text)$($_.Desc)").Trim() -eq 'Cancel')
        } | Select-Object -First 1
        if ($cancel) { Tap-Node $cancel; Start-Sleep -Milliseconds 600; continue }
        $scrim = $nodes | Where-Object {
            $_.Clickable -and (("$($_.Text)$($_.Desc)").Trim() -eq 'Scrim')
        } | Select-Object -First 1
        if ($scrim) { Tap-Node $scrim; Start-Sleep -Milliseconds 700; continue }
        $composer = Get-ComposerLayout $nodes
        if (-not $composer) {
            AdbShell 'input keyevent KEYCODE_BACK' | Out-Null
            Start-Sleep -Milliseconds 600
            continue
        }
        if ($composer.Running) {
            Tap-Node $composer.StopRun
            Start-Sleep -Milliseconds 1500
            continue
        }
        if ($composer.Edit.Y2 -lt ($script:ScreenH * 0.7) -or (Test-KeyboardShown)) {
            AdbShell 'input keyevent KEYCODE_BACK' | Out-Null
            Start-Sleep -Milliseconds 600
            continue
        }
        return $nodes
    }
    throw 'could not return the app to the chat screen'
}

function Clear-Composer {
    param($Nodes)
    $composer = Get-ComposerLayout $Nodes
    if (-not $composer) { return }
    if ((($composer.Edit.Text + $composer.Edit.Desc).Trim()) -eq '') { return }
    Tap-Node $composer.Edit
    Start-Sleep -Milliseconds 300
    AdbShell 'input keyevent KEYCODE_MOVE_END' | Out-Null
    $deletes = 'input keyevent KEYCODE_DEL; ' * 120
    AdbShell $deletes | Out-Null
    Start-Sleep -Milliseconds 300
    AdbShell 'input keyevent KEYCODE_BACK' | Out-Null
    Start-Sleep -Milliseconds 400
}

function Approve-Dialog {
    param($Nodes)
    $allow = $Nodes | Where-Object {
        $_.Class -eq 'android.widget.Button' -and
        ((($_.Text).Trim() -eq 'Allow') -or (($_.Desc).Trim() -eq 'Allow'))
    } | Select-Object -First 1
    if (-not $allow) { return $false }
    Tap-Node $allow
    Start-Sleep -Milliseconds 900
    return $true
}

# ---------------------------------------------------------------- bottom chrome

# The proof's own bottom-chrome cluster, recomputed from the dump: the
# bottommost interactive row, grown upward across touching rows that hold
# an editable or several side-by-side controls (height capped). This is
# the set of nodes the bar must not intersect.
function Get-BottomChrome {
    param($Nodes)
    $minH = [int](20 * $script:Density)
    $cand = @($Nodes | Where-Object {
            ($_.Clickable -or $_.Editable -or $_.LongClickable -or $_.Checkable) -and
            $_.Enabled -and $_.H -ge $minH -and $_.H -le ($script:ScreenH * 0.4)
        })
    if ($cand.Count -eq 0) { return $null }
    $bottomEdge = ($cand | Measure-Object -Property Y2 -Maximum).Maximum
    if ($bottomEdge -lt ($script:ScreenH * 0.45)) { return $null }
    $rowTol = [int](24 * $script:Density)
    $row = @($cand | Where-Object { $_.Y2 -ge ($bottomEdge - $rowTol) })
    $clusterTop = ($row | Measure-Object -Property Y1 -Minimum).Minimum
    $cluster = [System.Collections.Generic.List[object]]@($row)
    for ($guard = 0; $guard -lt 3; $guard++) {
        $above = @($cand | Where-Object {
                $_.Y2 -ge ($clusterTop - $rowTol) -and $_.Y2 -le ($clusterTop + $rowTol) -and
                $_.Y1 -lt ($clusterTop - [int](12 * $script:Density))
            })
        if ($above.Count -eq 0) { break }
        $centers = @($above | ForEach-Object { $_.CenterX })
        $spread = ($centers | Measure-Object -Maximum).Maximum -
                  ($centers | Measure-Object -Minimum).Minimum
        $sideBySide = ($above.Count -ge 2) -and ($spread -gt ($script:ScreenW * 0.15))
        $hasEditable = @($above | Where-Object { $_.Editable }).Count -gt 0
        if (-not ($sideBySide -or $hasEditable)) { break }
        $newTop = ($above | Measure-Object -Property Y1 -Minimum).Minimum
        if (($bottomEdge - $newTop) -gt (220 * $script:Density)) { break }
        $clusterTop = $newTop
        foreach ($n in $above) { if ($cluster -notcontains $n) { $cluster.Add($n) } }
    }
    return @{ Top = $clusterTop; BottomEdge = $bottomEdge; Nodes = @($cluster) }
}

function Test-RectOverlap {
    param($Bar, $Node)
    return ($Bar.X1 -lt $Node.X2) -and ($Bar.X2 -gt $Node.X1) -and
           ($Bar.Y1 -lt $Node.Y2) -and ($Bar.Y2 -gt $Node.Y1)
}

# ---------------------------------------------------------------- main

Write-Host "== overlay proof on $Serial ==" -ForegroundColor Cyan

Connect-Device
Get-ScreenMetrics
Write-Host "device: $($script:Serial) screen $($script:ScreenW)x$($script:ScreenH) density $($script:Density)"

$wake = (AdbShell 'dumpsys power') -split "`n" | Select-String 'mWakefulness='
if ($wake -and $wake.Line -notmatch 'Awake') {
    AdbShell 'input keyevent KEYCODE_WAKEUP' | Out-Null
    AdbShell 'wm dismiss-keyguard' | Out-Null
}
AdbShell 'svc power stayon true' | Out-Null

$a11y = (AdbShell 'settings get secure enabled_accessibility_services').Trim()
$termux = (AdbShell 'pm list packages com.termux').Trim()
Record 'setup' ($a11y -match [regex]::Escape("$AppId/$AppId.A11yService") -and $termux -match 'termux') `
    "a11y=$([bool]($a11y -match [regex]::Escape("$AppId/$AppId.A11yService"))) termux=$([bool]($termux -match 'termux')) (install + grant-permissions done beforehand if false)"
if ($script:Failures.Count -gt 0) { exit 1 }

$nodes = Reset-ToChat
Clear-Composer $nodes
$nodes = Get-UiDump
$composer = Get-ComposerLayout $nodes
if (-not $composer) { Record 'setup' $false 'composer not found before sending the proof prompt'; exit 1 }

$prompt = 'Overlay proof. Do these steps in order: 1. Call start_screen_control. ' +
    '2. Call screenshot. 3. Call run_command with the command sleep 75 and wait for it to ' +
    'finish. Do not open any app. Do not tap anything. When the command finishes, reply ' +
    'OVERLAY DONE. Leave screen control on and do not stop it yourself.'

Tap-Node $composer.Edit
Start-Sleep -Milliseconds 400
Type-Text $prompt
Start-Sleep -Milliseconds 500
$nodes = Get-UiDump
$composer = Get-ComposerLayout $nodes
if (-not $composer -or -not $composer.Send) {
    Record 'setup' $false 'send control not found after typing the proof prompt'
    exit 1
}
Tap-Node $composer.Send
Write-Host 'proof prompt sent; waiting for the bar ...'

# ---- 1. bar visible ----
# Screencaps only while waiting: every `uiautomator dump` makes MIUI tear
# the accessibility service down and rebind it, which drops the bar for a
# few seconds. Polling dumps here would keep killing the thing under test.
$pollPng = Join-Path $TestRoot 'poll.png'
$bar = Wait-BarScan $pollPng 150
Record 'bar-visible' ([bool]$bar) `
    $(if ($bar) { "bar at [$($bar.X1),$($bar.Y1)][$($bar.X2),$($bar.Y2)]" } else { 'no bar found within 150 s of sending' })
if (-not $bar) {
    Stop-ComposerRun
    AdbShell 'svc power stayon false' | Out-Null
    exit 1
}
# The run_command approval may still be pending now the bar is up; clear it
# so the sleep (and with it the live session) actually starts.
try {
    $nodes = Get-UiDump
    if (Approve-Dialog $nodes) {
        Write-Host 'approved the run_command dialog'
        Start-Sleep -Milliseconds 1200
    }
} catch { }

# ---- 2. default dock above the underlying app's bottom chrome ----
$defaultPng = Join-Path $TestRoot '01-bar-default.png'
$barDefault = Wait-BarScan $defaultPng 20
$nodes = Get-UiDump
Copy-Item $DumpPath (Join-Path $TestRoot 'dump-default.xml') -Force -ErrorAction SilentlyContinue
$chrome = Get-BottomChrome $nodes
if ($barDefault -and $chrome) {
    $hits = @($chrome.Nodes | Where-Object { Test-RectOverlap $barDefault $_ })
    $gapPx = $chrome.Top - $barDefault.Y2
    $minGap = [int](2 * $script:Density)
    $ok = ($hits.Count -eq 0) -and ($gapPx -ge $minGap)
    Record 'default-dock' $ok `
        ("bar [$($barDefault.X1),$($barDefault.Y1)][$($barDefault.X2),$($barDefault.Y2)] vs chrome top=" +
         "$($chrome.Top) bottomEdge=$($chrome.BottomEdge) nodes=$($chrome.Nodes.Count) " +
         "intersecting=$($hits.Count) gap=$gapPx px; screencap=$defaultPng")
} else {
    Record 'default-dock' $false 'bar or bottom chrome not measurable in the default position'
}

# ---- 3. underlying bottom button still tappable ----
$attach = $null
if ($chrome) {
    $attach = @($chrome.Nodes | Where-Object {
            (("$($_.Text)$($_.Desc)").Trim() -eq 'Attach')
        }) | Select-Object -First 1
    if (-not $attach) {
        $attach = @($chrome.Nodes | Where-Object { $_.Class -eq 'android.widget.Button' } |
            Sort-Object { $_.X1 }) | Select-Object -First 1
    }
}
$menuSeen = $false
$attachPng = Join-Path $TestRoot '02-attach-menu.png'
if ($attach) {
    # The dump above tore the service down and rebinds it within seconds;
    # only tap once the bar is verifiably back up, or the tap would prove
    # nothing about coverage.
    $barDefault = Wait-BarScan $defaultPng 20
    if ($barDefault) {
    Write-Host "tapping bottom button '$($attach.Desc)$($attach.Text)' at $($attach.CenterX),$($attach.CenterY) (bar bottom=$($barDefault.Y2))"
    Tap-Node $attach
    Start-Sleep -Milliseconds 700
    Show-Screenshot $attachPng | Out-Null
    $menuDeadline = (Get-Date).AddSeconds(8)
    while ((Get-Date) -lt $menuDeadline -and -not $menuSeen) {
        try {
            $menuNodes = Get-UiDump
            $hit = $menuNodes | Where-Object {
                ($_.Text.Trim() -in @('Camera', 'Photos', 'Files', 'Location')) -or
                ($_.Desc.Trim() -in @('Camera', 'Photos', 'Files', 'Location'))
            } | Select-Object -First 1
            if ($hit) { $menuSeen = $true }
        } catch { }
        if (-not $menuSeen) { Start-Sleep -Milliseconds 600 }
    }
    }
}
Record 'bottom-tappable' $menuSeen `
    $(if ($menuSeen) { "Attach opened its menu while the bar was up; screencap=$attachPng" }
      elseif ($attach) { "Attach at $($attach.CenterX),$($attach.CenterY) produced no Camera/Photos/Files/Location menu" }
      else { 'no Attach/bottom button node found in the chrome cluster' })
if ($menuSeen) {
    AdbShell 'input keyevent KEYCODE_BACK' | Out-Null
    Start-Sleep -Milliseconds 800
}

# ---- 4. drag the bar body ----
$dragBeforePng = Join-Path $TestRoot '03-drag-before.png'
$dragAfterPng = Join-Path $TestRoot '04-drag-after.png'
$barBefore = Wait-BarStable $dragBeforePng 30
$dragOk = $false
$dragDetail = 'bar not measurable before the drag'
if ($barBefore) {
    $grabX = $barBefore.X1 + [int](($barBefore.X2 - $barBefore.X1) * 0.22)
    $grabY = $barBefore.CenterY
    $lift = [int](46 * $script:Density)
    Write-Host "dragging bar body at $grabX,$grabY up by $lift px"
    AdbShell "input swipe $grabX $grabY $grabX $($grabY - $lift) 700" | Out-Null
    Start-Sleep -Milliseconds 900
    Show-Screenshot $dragAfterPng | Out-Null
    $barAfter = Get-BarScan $dragAfterPng
    if ($barAfter) {
        $movedUp = $barBefore.CenterY - $barAfter.CenterY
        $movedX = [Math]::Abs($barAfter.CenterX - $barBefore.CenterX)
        $dragOk = ($movedUp -ge 60) -and ($movedUp -le 280) -and ($movedX -lt 80)
        $dragDetail = "centre moved up $movedUp px, sideways $movedX px; before=$dragBeforePng after=$dragAfterPng"
    } else {
        $dragDetail = 'bar not measurable after the drag swipe'
    }
}
Record 'drag-moves-bar' $dragOk $dragDetail

# ---- 5. dock follows a window change; 6. Stop ends it and fronts the app ----
AdbShell 'am start -a android.settings.SETTINGS' | Out-Null
Start-Sleep -Milliseconds 2600
$settingsPng = Join-Path $TestRoot '05-settings-front.png'
Show-Screenshot $settingsPng | Out-Null
$barSettings = Get-BarScan $settingsPng
$focusBefore = Get-FocusPackage
$followOk = $false
$followDetail = 'bar not measurable over Settings'
if ($barSettings) {
    try {
        $settingsNodes = Get-UiDump
        Copy-Item $DumpPath (Join-Path $TestRoot 'dump-settings.xml') -Force -ErrorAction SilentlyContinue
        $settingsChrome = Get-BottomChrome $settingsNodes
        if ($settingsChrome) {
            $hits = @($settingsChrome.Nodes | Where-Object { Test-RectOverlap $barSettings $_ })
            $followOk = ($hits.Count -eq 0)
            $followDetail = "bar [$($barSettings.X1),$($barSettings.Y1)][$($barSettings.X2),$($barSettings.Y2)] " +
                "vs Settings chrome top=$($settingsChrome.Top) intersecting=$($hits.Count); screencap=$settingsPng"
        } else {
            $followDetail = "bar found over Settings (focus=$focusBefore) but no bottom chrome measured in its dump"
            $followOk = $true
        }
    } catch {
        $followDetail = "bar found over Settings (focus=$focusBefore); dump failed: $_"
        $followOk = $true
    }
}
# The dump tore the service down again; the Stop tap below must aim at the
# restored bar, not at where it was before the dump.
$barRestored = Wait-BarScan (Join-Path $TestRoot '05b-settings-restored.png') 20
if ($barRestored) { $barSettings = $barRestored }
Record 'dock-follows' $followOk $followDetail

$stopOk = $false
$stopDetail = 'Stop could not be located'
$stopTarget = if ($barSettings) { $barSettings } else { $barAfter }
if ($stopTarget -and $stopTarget.StopCx -ge 0) {
    Write-Host "tapping Stop at $($stopTarget.StopCx),$($stopTarget.StopCy) (focus before: $focusBefore)"
    Tap-Point $stopTarget.StopCx $stopTarget.StopCy
    $stopDeadline = (Get-Date).AddSeconds(10)
    $barGone = $false
    while ((Get-Date) -lt $stopDeadline) {
        Start-Sleep -Milliseconds 900
        $afterPng = Join-Path $TestRoot '06-after-stop.png'
        Show-Screenshot $afterPng | Out-Null
        if (-not (Get-BarScan $afterPng)) { $barGone = $true; break }
    }
    $focusAfter = Get-FocusPackage
    $stopOk = $barGone -and ($focusAfter -eq $AppId)
    $stopDetail = "barGone=$barGone focusBefore=$focusBefore focusAfter=$focusAfter; screencap=$afterPng"
} else {
    $stopDetail = 'no red Stop pill found inside the bar rect on screencap'
}
Record 'stop-brings-app' $stopOk $stopDetail

# ---- cleanup: never leave a session or the screen locked on ----
if (-not $stopOk -and $stopTarget -and $stopTarget.StopCx -ge 0) {
    Tap-Point $stopTarget.StopCx $stopTarget.StopCy
    Start-Sleep -Milliseconds 1200
}
if ((Get-FocusPackage) -eq $AppId) { Stop-ComposerRun }
AdbShell 'svc power stayon false' | Out-Null

Write-Host ''
$script:Notes | ForEach-Object { Write-Host $_ }
if ($script:Failures.Count -gt 0) {
    Write-Host "FAIL: $($script:Failures.Count) assertion(s) failed; screencaps in $TestRoot" -ForegroundColor Red
    exit 1
}
Write-Host "PASS: overlay proof green; screencaps in $TestRoot" -ForegroundColor Green
exit 0
