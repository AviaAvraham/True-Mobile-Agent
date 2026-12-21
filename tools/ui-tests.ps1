# PowerShell 5.1+ | tools/ui-tests.ps1 | Windows host driving an Android device over adb
#
# Black-box UI tests for com.mobileagent. Assertions come from the product spec,
# not from the app source: every case drives the real UI with adb and reads the
# result out of `uiautomator dump` (plus `screencap` where a pixel check is the
# only honest signal). No app source is touched.
#
#   .\tools\ui-tests.ps1                       run everything
#   .\tools\ui-tests.ps1 -Filter Queue         run one case (wildcards allowed)
#   .\tools\ui-tests.ps1 -Filter 'Composer,*Sheet'
#   .\tools\ui-tests.ps1 -Serial 192.168.7.4:35181
#
# Exit code: 0 all cases passed, 1 any case failed.

[CmdletBinding()]
param(
    # Preferred device. Falls back to any connected device that has com.mobileagent.
    [string]$Serial = '10.126.151.105:37061',

    # Wildcard filter on case names; comma separated for several.
    [string]$Filter = '*',

    # Seconds a deliberately long run should stay alive (fuel for the run cases).
    [int]$RunHoldSeconds = 25,

    # Skip waking the device / keeping the screen on.
    [switch]$SkipDeviceSetup
)

$ErrorActionPreference = 'Continue'
$script:AppId = 'com.mobileagent'
$script:TestRoot = Join-Path $env:TEMP 'mobile-agent-ui-tests'
$script:DumpPath = Join-Path $script:TestRoot 'window.xml'
$script:PngPath = Join-Path $script:TestRoot 'screen.png'
$script:Log = New-Object System.Collections.Generic.List[string]

# ---------------------------------------------------------------- device plumbing

function AdbShell {
    param([string]$Command)
    $out = & adb -s $script:Serial shell $Command 2>$null
    return ($out | Out-String)
}

function Write-Log {
    param([string]$Message)
    $script:Log.Add($Message)
}

function Connect-Device {
    New-Item -ItemType Directory -Force -Path $script:TestRoot | Out-Null

    $listed = @(& adb devices 2>$null | Select-String -Pattern '^\S+\s+device$' | ForEach-Object { ($_.Line -split '\s+')[0] })
    if ($listed -contains $Serial) { return }

    Write-Host "connecting $Serial ..." -ForegroundColor DarkGray
    for ($i = 0; $i -lt 2; $i++) {
        & adb connect $Serial 2>$null | Out-Null
        $listed = @(& adb devices 2>$null | Select-String -Pattern '^\S+\s+device$' | ForEach-Object { ($_.Line -split '\s+')[0] })
        if ($listed -contains $Serial) { return }
        Start-Sleep -Milliseconds 800
    }

    # mDNS discovery: pick anything that already answers as a device.
    Write-Host 'preferred serial unavailable, probing mDNS ...' -ForegroundColor DarkYellow
    $mdnsHosts = @(& adb mdns services 2>$null | Select-String -Pattern '_adb-tls-connect\._tcp|_adb\._tcp' | ForEach-Object {
            $parts = $_.Line -split '\s+'
            $name = $parts[-1]
            if ($name -match '^\d+\.\d+\.\d+\.\d+:\d+$') { $name } else { $null }
        } | Where-Object { $_ })
    foreach ($host_ in $mdnsHosts) {
        if ($listed -contains $host_) { continue }
        & adb connect $host_ 2>$null | Out-Null
    }

    $listed = @(& adb devices 2>$null | Select-String -Pattern '^\S+\s+device$' | ForEach-Object { ($_.Line -split '\s+')[0] })
    foreach ($candidate in $listed) {
        $script:Serial = $candidate
        $pkgs = (& adb -s $candidate shell pm list packages 2>$null | Out-String)
        if ($pkgs -match [regex]::Escape($script:AppId)) {
            Write-Host "using $candidate (has $($script:AppId))" -ForegroundColor DarkYellow
            return
        }
    }
    throw "no connected device with $($script:AppId) (tried $Serial and mDNS)"
}

function Get-ScreenMetrics {
    $size = (AdbShell 'wm size') -split "`n" | Select-String -Pattern '(\d+)x(\d+)' | Select-Object -Last 1
    $wh = [regex]::Match($size.Line, '(\d+)x(\d+)')
    $script:ScreenW = [int]$wh.Groups[1].Value
    $script:ScreenH = [int]$wh.Groups[2].Value
    $densityLine = (AdbShell 'wm density') -split "`n" | Select-String -Pattern '(\d+)' | Select-Object -Last 1
    $dpi = [int]([regex]::Match($densityLine.Line, '(\d+)').Groups[1].Value)
    $script:Density = $dpi / 160.0
    if ($script:ScreenW -le 0 -or $script:ScreenH -le 0) { throw 'could not read wm size' }
}

function Initialize-Device {
    if ($SkipDeviceSetup) { return }
    $wake = (AdbShell 'dumpsys power') -split "`n" | Select-String 'mWakefulness='
    if ($wake -and $wake.Line -notmatch 'Awake') {
        AdbShell 'input keyevent KEYCODE_WAKEUP' | Out-Null
        Start-Sleep -Milliseconds 500
        AdbShell 'wm dismiss-keyguard' | Out-Null
    }
    # Reversible, test-only: the runner must not lose the device to the screen timeout.
    AdbShell 'svc power stayon true' | Out-Null
    $a11y = (AdbShell 'settings get secure enabled_accessibility_services').Trim()
    if ($a11y -notmatch [regex]::Escape("$($script:AppId)/$($script:AppId).A11yService")) {
        Write-Host 'warning: screen-control accessibility service is not enabled for the app;' -ForegroundColor DarkYellow
        Write-Host '         run tools\grant-permissions.ps1 (the overlay case needs it).' -ForegroundColor DarkYellow
    }
}

# ---------------------------------------------------------------- ui tree access

function ConvertTo-UiNode {
    param($Element)
    $bounds = $Element.GetAttribute('bounds')
    $m = [regex]::Match($bounds, '^\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]$')
    if (-not $m.Success) { return $null }
    $x1 = [int]$m.Groups[1].Value; $y1 = [int]$m.Groups[2].Value
    $x2 = [int]$m.Groups[3].Value; $y2 = [int]$m.Groups[4].Value
    [pscustomobject]@{
        Class      = $Element.GetAttribute('class')
        Text       = $Element.GetAttribute('text')
        Desc       = $Element.GetAttribute('content-desc')
        ResId      = $Element.GetAttribute('resource-id')
        Package    = $Element.GetAttribute('package')
        Clickable  = ($Element.GetAttribute('clickable') -eq 'true')
        Scrollable = ($Element.GetAttribute('scrollable') -eq 'true')
        Enabled    = ($Element.GetAttribute('enabled') -eq 'true')
        X1         = $x1
        Y1         = $y1
        X2         = $x2
        Y2         = $y2
        W          = ($x2 - $x1)
        H          = ($y2 - $y1)
        CenterX    = [int](($x1 + $x2) / 2)
        CenterY    = [int](($y1 + $y2) / 2)
    }
}

function Read-DumpFile {
    param([string]$Path)
    if (-not (Test-Path $Path)) { return $null }
    try {
        $doc = New-Object System.Xml.XmlDocument
        $doc.Load($Path)
    } catch { return $null }
    if (-not $doc.DocumentElement) { return $null }
    $nodes = @($doc.SelectNodes('//node') | ForEach-Object { ConvertTo-UiNode $_ } | Where-Object { $_ })
    if ($nodes.Count -lt 3) { return $null }
    [pscustomobject]@{ All = $nodes; Raw = $doc; Source = $Path }
}

function Get-UiDump {
    param(
        # Optional tap performed in the same device shell call as the dump, so a
        # 900 ms snack bar is still on screen when the tree is captured.
        [int[]]$AfterTap
    )
    $shell = 'rm -f /sdcard/window_dump.xml; uiautomator dump /sdcard/window_dump.xml'
    if ($AfterTap) { $shell = "input tap $($AfterTap[0]) $($AfterTap[1]); $shell" }
    # A streaming run keeps the window busy and uiautomator refuses to dump
    # until it idles; retry long enough to outlast short streams.
    for ($attempt = 0; $attempt -lt 10; $attempt++) {
        Remove-Item $script:DumpPath -ErrorAction SilentlyContinue
        # Drop the device-side file too: a failed dump would otherwise leave the
        # previous tree in place and we would assert against a stale screen.
        AdbShell $shell | Out-Null
        & adb -s $script:Serial pull /sdcard/window_dump.xml $script:DumpPath 2>$null | Out-Null
        $dump = Read-DumpFile $script:DumpPath
        if ($dump) { return $dump }
        Start-Sleep -Milliseconds 500
    }
    throw 'uiautomator dump kept failing (UI never went idle)'
}

function Test-NodeText {
    param($Node, [string]$Pattern)
    return ($Node.Text -match $Pattern) -or ($Node.Desc -match $Pattern) -or ($Node.ResId -match $Pattern)
}

# ---------------------------------------------------------------- input helpers

function Get-DialogNode {
    param($Dump)
    $Dump.All | Where-Object {
        $_.Class -eq 'android.widget.Button' -and ($_.Desc -eq 'Allow' -or $_.Text -eq 'Allow')
    } | Select-Object -First 1
}

# The agent's approval dialog is modal and swallows composer taps; approve it
# whenever it blocks the screen so the case can keep driving the UI.
function Approve-Dialog {
    param($Dump)
    $allow = Get-DialogNode $Dump
    if (-not $allow) { return $false }
    Tap-Node $allow
    Write-Log 'approved an approval dialog'
    Start-Sleep -Milliseconds 800
    return $true
}

function Test-KeyboardShown {
    $out = AdbShell 'dumpsys input_method'
    return ($out -match 'mInputShown=true')
}

function Tap-Point {
    param([int]$X, [int]$Y)
    AdbShell "input tap $X $Y" | Out-Null
}

function Tap-Node {
    param($Node)
    Tap-Point $Node.CenterX $Node.CenterY
}

function Swipe-Area {
    param([int]$X1, [int]$Y1, [int]$X2, [int]$Y2, [int]$Ms = 500)
    AdbShell "input swipe $X1 $Y1 $X2 $Y2 $Ms" | Out-Null
}

function Type-Text {
    param([string]$Text)
    $escaped = $Text -replace ' ', '%s' -replace '&', '\&' -replace '\(', '\(' -replace '\)', '\)'
    AdbShell "input text `"$escaped`"" | Out-Null
}

# Clears whatever the composer holds (a stale draft or another driver's text)
# so a case starts from an empty field.
function Clear-Composer {
    param($Dump)
    $composer = Get-ComposerLayout $Dump
    if (-not $composer) { return }
    if (($composer.Edit.Text + $composer.Edit.Desc).Trim() -eq '') { return }
    Tap-Node $composer.Edit
    Start-Sleep -Milliseconds 300
    AdbShell 'input keyevent KEYCODE_MOVE_END' | Out-Null
    $deletes = 'input keyevent KEYCODE_DEL; ' * 120
    AdbShell $deletes | Out-Null
    Start-Sleep -Milliseconds 400
    Write-Log 'cleared leftover text from the composer'
}

function Show-Screenshot {
    param([string]$Path)
    AdbShell 'screencap -p /sdcard/ui_test.png' | Out-Null
    & adb -s $script:Serial pull /sdcard/ui_test.png $Path 2>$null | Out-Null
    return (Test-Path $Path)
}

function Tap-ThenCapture {
    param([int]$X, [int]$Y, [string]$Path)
    AdbShell "input tap $X $Y; sleep 0.25; screencap -p /sdcard/ui_tap.png" | Out-Null
    & adb -s $script:Serial pull /sdcard/ui_tap.png $Path 2>$null | Out-Null
    return (Test-Path $Path)
}

# Samples where two captures differ, over a rectangle. Used for transient UI
# (the Copied snack bar) that no dump can catch in time.
function Get-PixelDiff {
    param([string]$PathA, [string]$PathB, [int]$X0, [int]$Y0, [int]$X1, [int]$Y1)
    Add-Type -AssemblyName System.Drawing -ErrorAction SilentlyContinue
    $a = [System.Drawing.Bitmap]::FromFile($PathA)
    $b = [System.Drawing.Bitmap]::FromFile($PathB)
    try {
        $X1 = [Math]::Min($X1, [Math]::Min($a.Width, $b.Width) - 1)
        $Y1 = [Math]::Min($Y1, [Math]::Min($a.Height, $b.Height) - 1)
        $changed = 0
        for ($y = $Y0; $y -lt $Y1; $y += 2) {
            for ($x = $X0; $x -lt $X1; $x += 2) {
                $p = $a.GetPixel($x, $y)
                $q = $b.GetPixel($x, $y)
                if (([Math]::Abs($p.R - $q.R) + [Math]::Abs($p.G - $q.G) + [Math]::Abs($p.B - $q.B)) -gt 30) { $changed++ }
            }
        }
        return $changed
    } finally { $a.Dispose(); $b.Dispose() }
}


# Control overlay windows (pill, frame, stop square) are added by the
# accessibility service. On this ROM dumpsys reports them with appop=NONE, so
# count them by name: the activity window is "pkg/pkg.Activity", the overlays
# are named with the bare package.
function Get-ControlOverlayWindows {
    $lines = (AdbShell 'dumpsys window windows') -split "`n"
    $count = 0
    $current = $null
    foreach ($line in $lines) {
        $match = [regex]::Match($line, 'Window #\d+ Window\{\S+ u\d+ ([^\s}]+)')
        if ($match.Success) { $current = $match.Groups[1].Value; continue }
        if ($current -and $line -match 'package=com\.mobileagent') {
            if ($current -notmatch '/') { $count++ }
            $current = $null
        }
    }
    return $count
}

# ---------------------------------------------------------------- app navigation

function Get-ComposerLayout {
    param($Dump)
    # The chat composer is a wide, short text field. Bottom sheets merge their
    # whole body into one tall EditText node, so height filters them out.
    $edit = $Dump.All |
        Where-Object {
            $_.Class -eq 'android.widget.EditText' -and $_.W -gt ($script:ScreenW * 0.6) -and
            $_.H -lt ($script:ScreenH * 0.4) -and $_.Y2 -gt ($script:ScreenH * 0.45)
        } |
        Sort-Object { $_.Y2 } -Descending | Select-Object -First 1
    if (-not $edit) { return $null }

    # The controls row under the field, one node per control: the dump repeats
    # the send button (a labelled node plus a blank one with identical bounds),
    # so identical bounds collapse - keeping the labelled one, since the tie
    # order of a sort is not guaranteed.
    $unique = @{}
    $order = @()
    foreach ($n in @($Dump.All | Where-Object { $_.Y1 -ge ($edit.Y2 - 24) -and $_.Y2 -le $script:ScreenH } | Sort-Object X1)) {
        $key = "$($n.X1),$($n.Y1),$($n.X2),$($n.Y2)"
        if ($unique.ContainsKey($key)) {
            $old = $unique[$key]
            if (-not ("$($old.Text)$($old.Desc)".Trim()) -and ("$($n.Text)$($n.Desc)".Trim())) {
                $unique[$key] = $n
            }
            continue
        }
        $unique[$key] = $n
        $order += $key
    }
    $band = @($order | ForEach-Object { $unique[$_] })

    # Controls are identified by the semantics labels the app gives them, never
    # by position: the row is + | permission | model | spacer | mic | primary,
    # so a positional count mistakes a chip (or the mic) for the send control.
    # The primary control is one stateful button: "Send message" idle,
    # "Queue message" while a run is live with text, "Stop run" while a run is
    # live with an empty field.
    $byLabel = {
        param([string]$Pattern)
        $band | Where-Object { ("$($_.Text) $($_.Desc)").Trim() -match $Pattern } | Select-Object -First 1
    }
    $attach = & $byLabel '^(Attach|Close attach menu)$'
    if (-not $attach) {
        $attach = @($band | Where-Object { $_.Class -eq 'android.widget.Button' } | Sort-Object X1) | Select-Object -First 1
    }
    $permission = & $byLabel '^Permission mode:'
    $chip = & $byLabel '^Model:'
    $mic = & $byLabel '^(Dictate|Listening)$'
    $send = & $byLabel '(Send message|Queue message)'
    $stopRun = & $byLabel 'Stop run'
    $primary = if ($stopRun) { $stopRun } elseif ($send) { $send } else { $null }

    $layout = [pscustomobject]@{
        Edit       = $edit
        Band       = $band
        Attach     = $attach
        Permission = $permission
        Chip       = $chip
        Mic        = $mic
        Send       = $send
        StopRun    = $stopRun
        Primary    = $primary
        Running    = ($null -ne $stopRun) -or ($null -ne $send -and $send.Text -match 'Queue message')
    }
    # Remembered so a run can still be stopped while the window is too busy to
    # dump (uiautomator refuses to dump mid-stream).
    $script:ComposerCache = $layout
    return $layout
}

# Best-effort stop that also works when the tree cannot be dumped.
function Stop-AnyRun {
    for ($attempt = 0; $attempt -lt 3; $attempt++) {
        $dump = $null
        try { $dump = Get-UiDump } catch { $dump = $null }
        if ($dump) {
            $composer = Get-ComposerLayout $dump
            if (-not $composer) { return }
            if (-not $composer.Running) { return }
            if (-not $composer.StopRun) {
                # A live run with text in the field shows "Queue message"; an
                # empty field turns the same button into "Stop run".
                Clear-Composer $dump
                Start-Sleep -Milliseconds 500
                $composer = Get-ComposerLayout (Get-UiDump)
            }
            if ($composer -and $composer.StopRun) { Tap-Node $composer.StopRun }
            Start-Sleep -Milliseconds 1500
            return
        }
        # No tree: the window is animating, which in practice means a live run.
        if ($script:ComposerCache -and $script:ComposerCache.Running -and $script:ComposerCache.StopRun) {
            Tap-Node $script:ComposerCache.StopRun
            Start-Sleep -Milliseconds 1800
        } else {
            Start-Sleep -Milliseconds 800
        }
    }
}

function Reset-ToChat {
    $script:Log.Clear()
    AdbShell "am start -n $($script:AppId)/.MainActivity" | Out-Null
    Start-Sleep -Milliseconds 700

    for ($round = 0; $round -lt 8; $round++) {
        $focusLine = ((AdbShell 'dumpsys window') -split "`n" | Select-String -Pattern 'mCurrentFocus=') | Select-Object -First 1
        if ($focusLine -and ($focusLine.Line -notmatch [regex]::Escape($script:AppId))) {
            # Another app is in front (picker, camera, launcher): leave it and
            # pull the chat back up.
            AdbShell 'input keyevent KEYCODE_BACK' | Out-Null
            Start-Sleep -Milliseconds 400
            AdbShell "am start -n $($script:AppId)/.MainActivity" | Out-Null
            Start-Sleep -Milliseconds 800
            continue
        }

        $dump = $null
        try { $dump = Get-UiDump } catch { $dump = $null }
        if (-not $dump) {
            # Window too busy to parse: almost always a live run mid-stream.
            Write-Log 'dump failed during reset; trying to stop an active run'
            Stop-AnyRun
            continue
        }

        $allow = $dump.All | Where-Object { $_.Desc -eq 'Cancel' -or $_.Text -eq 'Cancel' } | Select-Object -First 1
        if ($allow) { Tap-Node $allow; Start-Sleep -Milliseconds 500; continue }

        $composer = Get-ComposerLayout $dump

        # A permission sheet or the attach menu can be open over the chat; it is
        # backed out, never tapped through (its rows look like composer buttons).
        $permSheet = $dump.All | Where-Object {
            ("$($_.Text)$($_.Desc)").Trim() -eq 'Permission mode'
        } | Select-Object -First 1
        $attachRow = $dump.All | Where-Object {
            $_.Y1 -gt ($script:ScreenH * 0.35) -and
            ("$($_.Text)$($_.Desc)").Trim() -match '^(Camera|Photos|Files|Location)$'
        } | Select-Object -First 1
        if ($permSheet -or $attachRow) {
            AdbShell 'input keyevent KEYCODE_BACK' | Out-Null
            Start-Sleep -Milliseconds 600
            continue
        }

        # A sheet or drawer covers the chat: back out of it.
        $free = $dump.All | Where-Object { Test-NodeText $_ '^Free$' } | Select-Object -First 1
        $sectionHeader = $dump.All | Where-Object { Test-NodeText $_ '\(\d+\)$' } | Select-Object -First 1
        if (($free -and $sectionHeader) -or (-not $composer)) {
            AdbShell 'input keyevent KEYCODE_BACK' | Out-Null
            Start-Sleep -Milliseconds 600
            continue
        }

        # A queued chip survives a stop and would fire a new run; drop it first.
        $delete = $dump.All | Where-Object {
            ("$($_.Text)$($_.Desc)").Trim() -eq 'Delete' -and $_.Y2 -lt $composer.Edit.Y1
        } | Sort-Object { $_.Y2 } -Descending | Select-Object -First 1
        if (-not $delete) {
            $chip = $dump.All | Where-Object {
                $_.Text -and $_.Y2 -lt $composer.Edit.Y1 -and $_.W -lt ($script:ScreenW * 0.6) -and
                $_.Y1 -gt ($composer.Edit.Y1 - (90 * $script:Density))
            } | Sort-Object { $_.Y2 } -Descending | Select-Object -First 1
            if ($chip) {
                $delete = $dump.All | Where-Object {
                    $_.Clickable -and $_.X1 -ge ($chip.X2 - 80) -and $_.X2 -le ($chip.X2 + 40) -and
                    $_.Y1 -ge ($chip.Y1 - 20) -and $_.Y2 -le ($chip.Y2 + 20) -and ($_.W -lt 120)
                } | Select-Object -First 1
            }
        }
        if ($delete) { Tap-Node $delete; Start-Sleep -Milliseconds 400; continue }

        if ($composer.Running) {
            if (-not $composer.StopRun) {
                # Live run with text in the field: empty it so the same button
                # becomes Stop run, then stop.
                Clear-Composer $dump
                Start-Sleep -Milliseconds 500
                $composer = Get-ComposerLayout (Get-UiDump)
            }
            if ($composer -and $composer.StopRun) { Tap-Node $composer.StopRun }
            Start-Sleep -Milliseconds 1200
            continue
        }
        # Start every case with the keyboard down so the composer sits at the
        # bottom of the screen, the way a fresh chat looks. A raised layout
        # (composer well above the bottom) is the giveaway.
        $raised = $composer.Edit.Y2 -lt ($script:ScreenH * 0.7)
        if ($raised -or (Test-KeyboardShown)) {
            AdbShell 'input keyevent KEYCODE_BACK' | Out-Null
            Start-Sleep -Milliseconds 600
            $dump = Get-UiDump
            $composer = Get-ComposerLayout $dump
            if (-not $composer) { continue }
        }
        return $dump
    }
    throw 'could not return the app to the chat screen'
}

# Long but honestly user-reachable run: the agent asks to run `sleep N` in Termux
# and the run stays live while that command runs. No modal left open afterwards.
function Start-AgentRun {
    param([string]$Prompt, [switch]$NoActiveWait)

    $dump = Get-UiDump
    $composer = Get-ComposerLayout $dump
    for ($attempt = 0; $attempt -lt 3 -and -not $composer; $attempt++) {
        # A late approval dialog can land right after the reset; clear it and
        # try again rather than failing the case outright.
        Start-Sleep -Milliseconds 800
        $dump = Get-UiDump
        if (Approve-Dialog $dump) { $dump = Get-UiDump }
        $composer = Get-ComposerLayout $dump
    }
    if (-not $composer) { throw 'composer not found before starting a run' }

    Clear-Composer $dump
    $composer = $null
    for ($attempt = 0; $attempt -lt 3; $attempt++) {
        $composer = Get-ComposerLayout (Get-UiDump)
        if ($composer) { break }
        Start-Sleep -Milliseconds 600
    }
    if (-not $composer) { throw 'composer disappeared after clearing it' }

    Tap-Node $composer.Edit
    Start-Sleep -Milliseconds 400
    Type-Text $Prompt
    Start-Sleep -Milliseconds 500

    $dump = Get-UiDump
    $composer = Get-ComposerLayout $dump
    if (-not $composer -or -not $composer.Primary) {
        $edits = @($dump.All | Where-Object { $_.Class -eq 'android.widget.EditText' } | ForEach-Object { "[$($_.X1),$($_.Y1)][$($_.X2),$($_.Y2)]" })
        $btns = @($dump.All | Where-Object { $_.Class -eq 'android.widget.Button' } | ForEach-Object { "[$($_.X1),$($_.Y1)] $($_.Desc)" })
        $state = if ($composer) { "edit=$($composer.Edit.Y1) controls=$($composer.Band.Count) permission=$([bool]$composer.Permission) model=$([bool]$composer.Chip) mic=$([bool]$composer.Mic) primary=$([bool]$composer.Primary)" } else { 'composer null' }
        throw "send control not found ($state; edits: $([string]::Join(' | ', $edits)); buttons: $([string]::Join(' | ', $btns)))"
    }
    Tap-Node $composer.Primary
    $banner = $dump.All | Where-Object { Test-NodeText $_ 'Limited access' } | Select-Object -First 1
    Write-Log "sent '$($composer.Edit.Text)' via primary control '$("$($composer.Primary.Text) $($composer.Primary.Desc)".Trim())'; banner: $(if ($banner) { $banner.Desc } else { 'none' })"
    if ($NoActiveWait) {
        Start-Sleep -Milliseconds 700
        return (Get-UiDump)
    }

    $deadline = (Get-Date).AddSeconds(30)
    while ((Get-Date) -lt $deadline) {
        Start-Sleep -Milliseconds 700
        $dump = Get-UiDump
        $allow = $dump.All | Where-Object { $_.Desc -eq 'Allow' -or $_.Text -eq 'Allow' } | Select-Object -First 1
        if ($allow) {
            Tap-Node $allow
            Write-Log 'approved the run_command confirmation'
            Start-Sleep -Milliseconds 900
            continue
        }
        $composer = Get-ComposerLayout $dump
        if ($composer -and $composer.Running) { return $dump }
    }
    throw 'run never reached the active state (Stop run / Queue message)'
}

function Stop-AgentRun {
    for ($attempt = 0; $attempt -lt 3; $attempt++) {
        try { $dump = Get-UiDump } catch { Start-Sleep -Milliseconds 600; continue }
        $composer = Get-ComposerLayout $dump
        if (-not $composer -or -not $composer.Running) { return }
        if (-not $composer.StopRun) {
            Clear-Composer $dump
            Start-Sleep -Milliseconds 500
            $composer = Get-ComposerLayout (Get-UiDump)
        }
        if ($composer -and $composer.StopRun) { Tap-Node $composer.StopRun }
        $deadline = (Get-Date).AddSeconds(8)
        while ((Get-Date) -lt $deadline) {
            Start-Sleep -Milliseconds 500
            $composer = Get-ComposerLayout (Get-UiDump)
            if (-not $composer -or -not $composer.Running) { return }
        }
    }
}

function Get-TranscriptArea {
    param($Dump)
    $scroll = $Dump.All | Where-Object { $_.Scrollable } | Sort-Object { $_.H } -Descending | Select-Object -First 1
    if ($scroll) { return $scroll }
    $composer = Get-ComposerLayout $Dump
    if (-not $composer) { return $null }
    [pscustomobject]@{
        X1 = 0; Y1 = 300; X2 = $script:ScreenW; Y2 = ($composer.Edit.Y1 - 10)
        W = $script:ScreenW; H = ($composer.Edit.Y1 - 310)
        CenterX = [int]($script:ScreenW / 2); CenterY = [int](($composer.Edit.Y1 + 300) / 2)
    }
}

function Get-MessageNodes {
    param($Dump)
    $composer = Get-ComposerLayout $Dump
    $limit = if ($composer) { $composer.Edit.Y1 } else { $script:ScreenH - 300 }
    @($Dump.All | Where-Object { $_.Y2 -le ($limit + 4) -and $_.Y1 -ge 100 -and $_.H -gt 20 })
}

# ---------------------------------------------------------------- assertions

function New-Result {
    param([string]$Name, [bool]$Ok, [string]$Detail)
    [pscustomobject]@{ Name = $Name; Ok = $Ok; Detail = $Detail }
}

function Test-Composer {
    $dump = Reset-ToChat
    $composer = Get-ComposerLayout $dump
    if (-not $composer) { return New-Result 'Composer' $false 'no composer text field in the dump' }

    $notes = @()
    $ok = $true

    if ($composer.Edit.CenterY -lt ($script:ScreenH * 0.65)) {
        $ok = $false
        $notes += "composer not at the bottom (field centre y=$($composer.Edit.CenterY) of $($script:ScreenH))"
    }

    if (-not $composer.Attach) {
        $ok = $false
        $notes += 'no attach control in the composer row'
    } elseif ($composer.Attach.CenterX -ge ($script:ScreenW * 0.2)) {
        $ok = $false
        $notes += "attach is not at the leading edge (x=$($composer.Attach.CenterX))"
    } else {
        $notes += "attach at leading edge x=$($composer.Attach.CenterX)"
    }

    if (-not $composer.Permission) {
        $ok = $false
        $notes += 'no permission chip in the composer row'
    } else {
        $permLabel = "$($composer.Permission.Text) $($composer.Permission.Desc)".Trim()
        if ($permLabel -notmatch '^Permission mode:\s*(Manual|Auto|Unrestricted)') {
            $ok = $false
            $notes += "permission chip does not name a mode ('$permLabel')"
        } else {
            $notes += "permission chip '$permLabel'"
        }
    }

    if (-not $composer.Chip) {
        $ok = $false
        $notes += 'no model chip in the composer row'
    } else {
        $modelLabel = "$($composer.Chip.Text) $($composer.Chip.Desc)".Trim()
        $notes += "model chip '$modelLabel'"
        if ($modelLabel -notmatch '^Model:') {
            $ok = $false
            $notes += "model chip is not labelled Model: ('$modelLabel')"
        }
    }

    if (-not $composer.Mic) { $ok = $false; $notes += 'no dictate control in the composer row' }

    if (-not $composer.Send) {
        $ok = $false
        $notes += 'idle primary control is not labelled Send message'
    } elseif ($composer.Running) {
        $ok = $false
        $notes += 'composer reports a live run right after the reset'
    } else {
        $notes += 'idle primary control reads Send message'
    }

    # Spec order: + | permission | model | spacer | mic | primary.
    $ordered = @($composer.Attach, $composer.Permission, $composer.Chip, $composer.Mic, $composer.Primary) |
        Where-Object { $_ }
    if ($ordered.Count -eq 5) {
        $xs = @($ordered | ForEach-Object { $_.X1 })
        $sorted = @($xs | Sort-Object)
        if (($xs -join ',') -ne ($sorted -join ',')) {
            $ok = $false
            $notes += "composer controls are out of order (x1: $($xs -join ', '))"
        } else {
            $notes += 'controls ordered + permission model mic primary'
        }
    }

    # Spec: while a run is live the SAME primary control becomes Stop run (empty
    # field) or Queue message (text typed); no extra trailing button appears.
    $dump = Start-AgentRun -Prompt "Run this exact shell command and wait for it: sleep $RunHoldSeconds"
    $composer = Get-ComposerLayout $dump
    if (-not $composer -or -not $composer.Running) {
        $ok = $false
        $notes += 'composer did not report a live run after sending'
    } else {
        $label = "$($composer.Primary.Text) $($composer.Primary.Desc)".Trim()
        $notes += "running primary control '$label'"
        if ($label -notmatch 'Stop run|Queue message') {
            $ok = $false
            $notes += "running primary control has the wrong label ('$label')"
        }
        if ($composer.Mic -and $composer.Primary.X1 -lt $composer.Mic.X1) {
            $ok = $false
            $notes += 'primary control is not the trailing-most control while running'
        }
    }
    Stop-AgentRun

    New-Result 'Composer' $ok ($notes -join '; ')
}

function Test-MessageActions {
    $dump = Reset-ToChat
    # The answer (42) is not in the prompt, so the reply block is unambiguous
    # even when user bubbles and assistant blocks share the same width.
    $dump = Start-AgentRun -Prompt 'Add 19 and 23. Reply with only the number and nothing else.' -NoActiveWait
    $deadline = (Get-Date).AddSeconds(35)
    $reply = $null
    while ((Get-Date) -lt $deadline) {
        Start-Sleep -Milliseconds 800
        $dump = Get-UiDump
        if (Approve-Dialog $dump) { continue }
        $composer = Get-ComposerLayout $dump
        if ($composer -and $composer.Running) { continue }
        $reply = Get-MessageNodes $dump | Where-Object {
            $_.H -ge 30 -and $_.Text.Trim() -match '^42$'
        } | Sort-Object { $_.Y2 } | Select-Object -Last 1
        if ($reply) { break }
    }
    if (-not $reply) {
        return New-Result 'MessageActions' $false 'no assistant reply appeared to inspect message actions on'
    }

    $notes = @()
    $ok = $true

    # Actions live at the top-right corner of the message: copy is the rightmost
    # icon (~15dp in), edit one slot left (~37dp in), both ~11dp down.
    $copyX = [int]($reply.X2 - (15 * $script:Density))
    $copyY = [int]($reply.Y1 + (11 * $script:Density))
    $pencilX = [int]($reply.X2 - (37 * $script:Density))

    # Cross-check with the tree when the build exposes the icons as nodes.
    $actions = @($dump.All | Where-Object {
            $_.Clickable -and $_.W -le 130 -and $_.H -le 130 -and
            $_.X1 -ge ($reply.X2 - (140 * $script:Density)) -and
            $_.Y1 -ge ($reply.Y1 - 10) -and $_.Y1 -le ($reply.Y1 + (40 * $script:Density))
        } | Sort-Object { $_.X1 })
    Write-Log "assistant reply block [$($reply.X1),$($reply.Y1)][$($reply.X2),$($reply.Y2)]; action icons in tree: $($actions.Count)"

    # Copy: the only observable effect is a 900 ms "Copied" snack bar, so the
    # check is a before/after pixel diff of the strip just above the composer.
    $snackBefore = Join-Path $script:TestRoot 'snack-before.png'
    $snackAfter = Join-Path $script:TestRoot 'snack-after.png'
    $bandTop = [int]($composer.Edit.Y1 - (60 * $script:Density))
    $bandBottom = [int]($script:ScreenH - (40 * $script:Density))
    $copied = $false
    if ((Show-Screenshot $snackBefore) -and (Tap-ThenCapture $copyX $copyY $snackAfter)) {
        $changed = Get-PixelDiff $snackBefore $snackAfter 0 $bandTop $script:ScreenW $bandBottom
        Write-Log "copy tap at $copyX,$copyY changed $changed samples in the snack-bar strip"
        $copied = ($changed -gt 400)
    }
    if ($copied) {
        $notes += 'copy control found (tap produced the Copied snack bar)'
    } else {
        $ok = $false
        $notes += "no copy control reacted on the assistant message (tapped $copyX,$copyY)"
    }

    # Pencil: opens the composer pre-filled with that message.
    $prefilled = $null
    $afterPencil = Get-UiDump -AfterTap @($pencilX, $copyY)
    $composerAfter = Get-ComposerLayout $afterPencil
    if ($composerAfter) {
        $fieldText = ($composerAfter.Edit.Text + $composerAfter.Edit.Desc).Trim()
        if ($fieldText.Length -gt 0) { $prefilled = $fieldText }
    }
    if ($prefilled) {
        $notes += "pencil control found (composer pre-filled with '$prefilled')"
        # leave the field clean for the next case
        AdbShell 'input keyevent KEYCODE_MOVE_END' | Out-Null
        for ($i = 0; $i -lt 120; $i++) { AdbShell 'input keyevent KEYCODE_DEL' | Out-Null }
        AdbShell 'input keyevent KEYCODE_BACK' | Out-Null
        Start-Sleep -Milliseconds 300
    } else {
        $ok = $false
        # Where the pencil actually lives today is useful signal, not an excuse.
        $promptBubble = Get-MessageNodes $dump | Where-Object { $_.Text -match 'Add 19 and 23' } | Sort-Object { $_.Y2 } | Select-Object -Last 1
        $elsewhere = ''
        if ($promptBubble) {
            $promptActions = @($dump.All | Where-Object {
                    $_.Clickable -and $_.W -le 130 -and $_.H -le 130 -and
                    $_.X1 -ge ($promptBubble.X2 - (140 * $script:Density)) -and
                    $_.Y1 -ge ($promptBubble.Y1 - 10) -and $_.Y1 -le ($promptBubble.Y1 + (40 * $script:Density))
                })
            if ($promptActions.Count -ge 2) { $elsewhere = ' (the pencil is on the user message only)' }
        }
        $notes += "no pencil/edit control on the assistant message${elsewhere} (tapped $pencilX,$copyY; composer stayed empty)"
    }

    Stop-AgentRun
    New-Result 'MessageActions' $ok ($notes -join '; ')
}

function Test-SessionsDrawer {
    $dump = Reset-ToChat
    $menu = $dump.All | Where-Object { $_.Desc -match 'Open navigation menu' -or $_.Text -match 'Open navigation menu' } | Select-Object -First 1
    if (-not $menu) { return New-Result 'SessionsDrawer' $false 'no navigation-menu (drawer) control in the app bar' }
    Tap-Node $menu
    Start-Sleep -Milliseconds 900

    $dump = Get-UiDump
    $tiles = @($dump.All | Where-Object { $_.Desc -match '\d+\s+messages' -or $_.Text -match '\d+\s+messages' })
    if ($tiles.Count -eq 0) {
        # A chat's title and count can be split across separate nodes.
        $titles = @($dump.All | Where-Object { $_.Text -eq 'Chats' -or $_.Desc -match '^Chats\b' })
        if ($titles.Count -eq 0) {
            return New-Result 'SessionsDrawer' $false 'drawer did not open (no chats list)'
        }
        return New-Result 'SessionsDrawer' $false 'drawer shows no saved chats (no "<n> messages" entries)'
    }

    $firstTile = $tiles | Sort-Object { $_.Y1 } | Select-Object -First 1
    $drawerRight = ($dump.All | Where-Object { $_.Desc -match '^Chats' -or $_.Text -eq 'Chats' } | Sort-Object { $_.X2 } | Select-Object -Last 1)
    if (-not $drawerRight) { $drawerRight = $firstTile }

    # "New chat" in the drawer header: a small button above the first chat row.
    $newChat = $dump.All | Where-Object {
        $_.Class -eq 'android.widget.Button' -and $_.Clickable -and $_.Y2 -le ($firstTile.Y1 - 2) -and $_.W -lt ($script:ScreenW * 0.3)
    } | Sort-Object { $_.X1 } -Descending | Select-Object -First 1

    if ($newChat) {
        Write-Log "drawer new-chat button from dump at $($newChat.CenterX),$($newChat.CenterY)"
        Tap-Node $newChat
    } else {
        # The drawer header icon is not exposed as its own node on every dump;
        # fall back to the header's trailing slot (measured, not guessed).
        $x = [int]($drawerRight.X2 - (36 * $script:Density))
        $y = [int]($firstTile.Y1 / 2)
        Write-Log "drawer new-chat button via header slot $x,$y"
        Tap-Point $x $y
    }
    Start-Sleep -Milliseconds 1000

    $dump = Get-UiDump
    $composer = Get-ComposerLayout $dump
    $hero = $dump.All | Where-Object { Test-NodeText $_ 'What should I do on your phone' } | Select-Object -First 1
    $drawerGone = -not ($dump.All | Where-Object { $_.Text -eq 'Settings' -and $_.X1 -lt ($script:ScreenW * 0.5) -and $_.Y2 -gt ($script:ScreenH * 0.8) })

    $notes = @("drawer lists $($tiles.Count) saved chats")
    $ok = $true
    if (-not $composer) {
        $ok = $false; $notes += 'no composer after starting a new chat'
    }
    if (-not $hero) {
        $ok = $false; $notes += 'new chat opened but the empty-transcript hero is missing'
    }
    if (-not $drawerGone) {
        $ok = $false; $notes += 'drawer stayed open after New chat'
    }
    if ($ok) { $notes += 'new chat started from the drawer' }
    New-Result 'SessionsDrawer' $ok ($notes -join '; ')
}

function Test-ModelSheet {
    $dump = Reset-ToChat
    $composer = Get-ComposerLayout $dump
    if (-not $composer -or -not $composer.Chip) { return New-Result 'ModelSheet' $false 'no model chip to open the sheet' }
    Tap-Node $composer.Chip
    $free = $null
    for ($attempt = 0; $attempt -lt 6; $attempt++) {
        Start-Sleep -Milliseconds 900
        $dump = Get-UiDump
        $free = $dump.All | Where-Object { Test-NodeText $_ '^Free( \(\d+\))?$' } | Select-Object -First 1
        if ($free) { break }
        if ($attempt -eq 2) { Tap-Node $composer.Chip }  # the sheet may have missed the first tap
    }
    if (-not $free) {
        return New-Result 'ModelSheet' $false 'sheet did not open from the model chip (no Free filter chip after ~8 s)'
    }

    $notes = @()
    $ok = $true

    # Section headers look like "OpenCode Go (29)"; the Free filter itself also
    # reports a count, so it must not be summed together with the sections.
    $isSectionHeader = {
        param($Node)
        $label = "$($Node.Text)$($Node.Desc)"
        return ($label -match '\((\d+)\)$') -and ($label -notmatch '^Free \(\d+\)$') -and ($label -notmatch "`n")
    }

    # --- Free filter: only free rows, and its counts agree with what is shown.
    Tap-Node $free
    Start-Sleep -Milliseconds 1000
    $filtered = Get-UiDump
    $freeRows = @($filtered.All | Where-Object { $_.Desc -cmatch '(^|\n)FREE(\n|$)' })
    $chipCount = $null
    $chipNode = $filtered.All | Where-Object { "$($_.Text)$($_.Desc)" -match '^Free \((\d+)\)$' } | Select-Object -First 1
    if ($chipNode) { $chipCount = [int]([regex]::Match("$($chipNode.Text)$($chipNode.Desc)", '\((\d+)\)$').Groups[1].Value) }
    $freeExpected = 0
    foreach ($h in @($filtered.All | Where-Object { & $isSectionHeader $_ })) {
        $freeExpected += [int]([regex]::Match("$($h.Text)$($h.Desc)", '\((\d+)\)$').Groups[1].Value)
    }

    if ($freeRows.Count -eq 0) {
        $ok = $false; $notes += 'Free filter reported no rows'
    } elseif ($freeExpected -gt 0 -and $freeRows.Count -ne $freeExpected) {
        $ok = $false
        $notes += "Free filter: sections claim $freeExpected rows, $($freeRows.Count) shown"
    } elseif ($chipCount -ne $null -and $chipCount -ne $freeRows.Count) {
        $ok = $false
        $notes += "Free filter: chip claims $chipCount rows, $($freeRows.Count) shown"
    } else {
        $notes += "Free filter: $($freeRows.Count) free rows, counts agree"
    }

    Tap-Node $free
    Start-Sleep -Milliseconds 800

    # --- Every row the list reports must be reachable by scrolling.
    $seen = @{}
    $headers = @{}
    $lastRow = $null
    $previousSignature = ''
    $previousSignature2 = ''
    $listBottom = 0
    $sheetClosed = $false

    for ($step = 0; $step -lt 30; $step++) {
        $page = Get-UiDump
        $list = $page.All | Where-Object { $_.Scrollable } | Sort-Object { $_.H } -Descending | Select-Object -First 1
        if (-not $list) { $sheetClosed = $true; break }
        $listBottom = $list.Y2

        $signatureParts = @()
        foreach ($node in $page.All) {
            # Rows read "(initial)\n(label)\n[badges…]\n(model id)"; the label is
            # the stable identifier for a row in every build so far.
            if ($node.Desc -match "`n") {
                $lines = $node.Desc -split "`n"
                if ($lines.Count -ge 3 -and $lines[0].Length -le 2) {
                    $label = $lines[1].Trim()
                    if ($label -ne '') {
                        $seen[$label] = $node
                        $lastRow = $node
                        $signatureParts += $label
                    }
                }
            }
            if (& $isSectionHeader $node) {
                $key = "$($node.Text)$($node.Desc)"
                $headers[$key] = [int]([regex]::Match($key, '\((\d+)\)$').Groups[1].Value)
            }
        }
        $signature = ($signatureParts -join ',')

        if ($signature -eq $previousSignature -and $signature -eq $previousSignature2) { break }
        $previousSignature2 = $previousSignature
        $previousSignature = $signature

        $x = [int](($list.X1 + $list.X2) / 2)
        $from = [int]($list.Y2 - ($list.H * 0.15))
        $to = [int]($list.Y1 + ($list.H * 0.15))
        Swipe-Area $x $from $x $to 600
        Start-Sleep -Milliseconds 700
    }

    $expected = 0
    foreach ($k in $headers.Keys) { $expected += $headers[$k] }
    $reachable = $seen.Count

    if ($sheetClosed) {
        $ok = $false
        $notes += "the model sheet closed while scrolling (only $($seen.Count) of $expected rows seen before it disappeared)"
    } elseif ($expected -eq 0) {
        $ok = $false; $notes += 'model list reported no section counts'
    } elseif ($reachable -ne $expected) {
        $ok = $false
        $notes += "model list: sections claim $expected rows ($([string]::Join(', ', @($headers.Keys)))), $reachable distinct rows reachable by scrolling"
    } else {
        $notes += "all $reachable rows reachable, sections agree"
    }
    if ($lastRow -and $listBottom -gt 0 -and $lastRow.Y2 -gt $listBottom) {
        $ok = $false
        $notes += "last row is clipped at the viewport edge (bottom $($lastRow.Y2) > $listBottom)"
    }

    AdbShell 'input keyevent KEYCODE_BACK' | Out-Null
    Start-Sleep -Milliseconds 500
    New-Result 'ModelSheet' $ok ($notes -join '; ')
}

function Test-OverlayLifecycle {
    $dump = Reset-ToChat
    # A run that opens a screen-control session. The indicator is the
    # screen-control bar, an accessibility overlay window: it is only up during
    # an explicit session, and the agent's first gesture raises it.
    $dump = Start-AgentRun -Prompt "Call start_screen_control, take a screenshot, then run this exact shell command and wait for it: sleep $RunHoldSeconds" -NoActiveWait
    $sentAt = Get-Date
    $early = 0
    $deadline = (Get-Date).AddSeconds(30)
    while ((Get-Date) -lt $deadline) {
        Start-Sleep -Milliseconds 700
        $early = Get-ControlOverlayWindows
        if ($early -ge 1) { break }
    }
    Write-Log ("after send " + [int](((Get-Date) - $sentAt).TotalMilliseconds) + " ms: control overlay windows=$early")

    # Then wait for the run to be properly live (approving any dialog on the way).
    $composer = $null
    $deadline = (Get-Date).AddSeconds(25)
    while ((Get-Date) -lt $deadline) {
        Start-Sleep -Milliseconds 700
        $dump = Get-UiDump
        if (Approve-Dialog $dump) { continue }
        $composer = Get-ComposerLayout $dump
        if ($composer -and $composer.Running) { break }
    }
    if (-not $composer -or -not $composer.Running) {
        return New-Result 'OverlayLifecycle' $false 'run was not active long enough to inspect the overlay'
    }

    $late = Get-ControlOverlayWindows
    Write-Log ("mid-run " + [int](((Get-Date) - $sentAt).TotalMilliseconds) + " ms: control overlay windows=$late")

    $notes = @()
    $ok = $true
    if ($early -lt 1 -and $late -lt 1) {
        $ok = $false
        $notes += 'no screen-control overlay window appeared while the run was active'
    } elseif ($late -lt 1) {
        $ok = $false
        $notes += 'the bar was up at run start but was gone mid-run while the run was still active'
    } else {
        $notes += 'screen-control bar up while the run was active'
    }

    # The stop must land on a run that is still live. Sampled by adb round trip
    # (~300-700 ms per read), so the 2 s bound is judged at that resolution.
    $stop = $composer.StopRun
    if (-not $stop) {
        $ok = $false
        $notes += 'no Stop run control while the run was active'
    } else {
        $t0 = Get-Date
        Tap-Node $stop
        $gone = $null
        while (((Get-Date) - $t0).TotalMilliseconds -lt 8000) {
            if ((Get-ControlOverlayWindows) -eq 0) { $gone = [int](((Get-Date) - $t0).TotalMilliseconds); break }
            Start-Sleep -Milliseconds 250
        }
        if ($gone -eq $null) {
            $ok = $false
            $notes += 'the bar was still up 8 s after Stop'
        } elseif ($gone -gt 2000) {
            $ok = $false
            $notes += "the bar took ${gone} ms to clear after Stop, longer than the 2 s requirement (adb sampling resolution)"
        } else {
            $notes += "bar gone ${gone} ms after Stop"
        }
    }

    Stop-AgentRun
    New-Result 'OverlayLifecycle' $ok ($notes -join '; ')
}

function Test-Queue {
    $dump = Reset-ToChat
    # The queue check needs the run to stay live while the second message is
    # typed and sent, so give it a much longer hold than the other cases.
    $hold = [Math]::Max($RunHoldSeconds, 90)
    $dump = Start-AgentRun -Prompt "Run this exact shell command and wait for it: sleep $hold"
    $marker = 'QUEUEMARK' + (Get-Random -Minimum 1000 -Maximum 9999)

    # Type the second message while the run is live, approving any dialog that
    # pops up in the way (the run's tool confirmation can arrive mid-typing).
    $composer = $null
    for ($attempt = 0; $attempt -lt 4; $attempt++) {
        $dump = Get-UiDump
        if (Approve-Dialog $dump) { continue }
        $composer = Get-ComposerLayout $dump
        if (-not $composer -or -not $composer.Running) { break }
        if (($composer.Edit.Text + $composer.Edit.Desc) -match $marker) { break }
        Clear-Composer $dump
        $composer = Get-ComposerLayout (Get-UiDump)
        if (-not $composer -or -not $composer.Running) { break }
        Tap-Node $composer.Edit
        Start-Sleep -Milliseconds 400
        if (Approve-Dialog (Get-UiDump)) { continue }
        Type-Text "queued $marker while the agent is busy"
        Start-Sleep -Milliseconds 500
    }

    $dump = Get-UiDump
    if (Approve-Dialog $dump) { $dump = Get-UiDump }
    $composer = Get-ComposerLayout $dump
    if (-not $composer -or -not $composer.Running) {
        Stop-AgentRun
        return New-Result 'Queue' $false 'run ended before the second message could be sent'
    }
    if (($composer.Edit.Text + $composer.Edit.Desc) -notmatch $marker) {
        Stop-AgentRun
        return New-Result 'Queue' $false "could not type the second message into the composer (field: '$($composer.Edit.Text)')"
    }
    if (-not $composer.Primary -or $composer.Primary.Text -notmatch 'Queue message') {
        $label = if ($composer.Primary) { (($composer.Primary.Text) -split "`n")[0] } else { 'none' }
        Stop-AgentRun
        return New-Result 'Queue' $false "text typed during a run did not turn the primary control into Queue message (saw '$label')"
    }

    Tap-Node $composer.Primary

    $hit = $null
    for ($attempt = 0; $attempt -lt 8; $attempt++) {
        Start-Sleep -Milliseconds 600
        $dump = Get-UiDump
        if (Approve-Dialog $dump) { continue }
        $hit = $dump.All | Where-Object { Test-NodeText $_ $marker } | Select-Object -First 1
        if ($hit) { break }
    }

    $composer = Get-ComposerLayout $dump
    $inputLeft = $composer -and (($composer.Edit.Text + $composer.Edit.Desc) -match $marker)

    $notes = @()
    $ok = $true
    if (-not $hit) {
        $ok = $false
        $notes += "second message was dropped: '$marker' is in neither a queued chip nor a user bubble"
    } else {
        $kind = if ($composer -and $hit.Y2 -lt $composer.Edit.Y1) { 'queued chip above the composer' } else { 'user bubble in the transcript' }
        $notes += "message kept as a $kind"
    }
    if ($inputLeft) {
        $ok = $false
        $notes += 'composer still holds the text after sending'
    }

    Stop-AgentRun
    Start-Sleep -Milliseconds 800
    Stop-AgentRun
    New-Result 'Queue' $ok ($notes -join '; ')
}

function Test-JumpToBottom {
    $dump = Reset-ToChat

    # A transcript long enough to scroll: open the chat with the most messages.
    $dump = Get-UiDump
    $menu = $dump.All | Where-Object { $_.Desc -match 'Open navigation menu' } | Select-Object -First 1
    if (-not $menu) { return New-Result 'JumpToBottom' $false 'no drawer control' }
    Tap-Node $menu
    Start-Sleep -Milliseconds 900

    $dump = Get-UiDump
    $tiles = @()
    for ($attempt = 0; $attempt -lt 3; $attempt++) {
        $tiles = @($dump.All | Where-Object { $_.Desc -match '(\d+)\s+messages' -or $_.Text -match '(\d+)\s+messages' })
        if ($tiles.Count -gt 0) { break }
        Start-Sleep -Milliseconds 900
        $dump = Get-UiDump
    }
    $best = $null; $bestCount = -1
    foreach ($tile in $tiles) {
        $blob = "$($tile.Desc)$($tile.Text)"
        $n = [int]([regex]::Match($blob, '(\d+)\s+messages').Groups[1].Value)
        if ($n -gt $bestCount) { $bestCount = $n; $best = $tile }
    }
    if (-not $best) {
        AdbShell 'input keyevent KEYCODE_BACK' | Out-Null
        return New-Result 'JumpToBottom' $false 'the sessions drawer listed no chat with a message count'
    }
    Tap-Node $best
    Start-Sleep -Milliseconds 1500

    $dump = Get-UiDump
    $transcript = Get-TranscriptArea $dump
    $composer = Get-ComposerLayout $dump
    if (-not $transcript -or -not $composer) {
        return New-Result 'JumpToBottom' $false 'chat screen did not settle'
    }

    $baselineKeys = @{}
    foreach ($b in $dump.All) {
        if ($b.Clickable -and $b.H -lt 200) { $baselineKeys["$($b.X1):$($b.Y1):$($b.X2):$($b.Y2)"] = $true }
    }
    $baselineTexts = @(Get-MessageNodes $dump | Where-Object { $_.Text -ne '' } | Sort-Object { $_.Y2 })
    $bottomText = if ($baselineTexts.Count -gt 0) { $baselineTexts[-1].Text } else { '' }
    $baselineSet = ($baselineTexts | ForEach-Object { $_.Text }) -join "`u{1}"

    for ($i = 0; $i -lt 2; $i++) {
        Swipe-Area $transcript.CenterX ($transcript.Y1 + [int]($transcript.H * 0.25)) $transcript.CenterX ($transcript.Y2 - [int]($transcript.H * 0.1)) 400
        Start-Sleep -Milliseconds 600
    }
    Start-Sleep -Milliseconds 400

    $dump = Get-UiDump
    $transcript = Get-TranscriptArea $dump
    $composer = Get-ComposerLayout $dump
    $scrolledTexts = @(Get-MessageNodes $dump | Where-Object { $_.Text -ne '' } | Sort-Object { $_.Y2 })
    $scrolledTopText = if ($scrolledTexts.Count -gt 0) { $scrolledTexts[0].Text } else { '' }
    $scrolledSet = ($scrolledTexts | ForEach-Object { $_.Text }) -join "`u{1}"
    # A single long message can fill the whole viewport, so compare the visible
    # text set rather than just the top line.
    $scrolled = ($bottomText -ne '') -and ($scrolledSet -ne $baselineSet) -and
                ($scrolledTexts.Count -gt 0) -and (-not ($scrolledSet -like $baselineSet))
    Write-Log "transcript scrolled to top text '$(if ($scrolledTopText.Length -gt 40) { $scrolledTopText.Substring(0, 40) } else { $scrolledTopText })' (changed: $scrolled)"

    # The affordance normally carries a label on the right, just above the
    # composer; otherwise look for a small control there that was not on screen
    # while the transcript sat at the bottom.
    $jump = $dump.All | Where-Object {
        $_.Clickable -and $_.X1 -ge ($script:ScreenW * 0.5) -and
        $_.Y2 -le ($composer.Edit.Y1 + 10) -and $_.Y1 -ge ($transcript.Y2 - (240 * $script:Density)) -and
        (Test-NodeText $_ '(?i)^(latest|jump to (bottom|latest)|scroll to bottom|bottom)$')
    } | Sort-Object { $_.Y2 } | Select-Object -Last 1

    if (-not $jump) {
        $jump = $dump.All | Where-Object {
            $_.Clickable -and $_.H -le 160 -and $_.W -le 420 -and
            $_.X1 -ge ($script:ScreenW * 0.5) -and
            $_.Y1 -ge ($transcript.Y1 - 2) -and $_.Y2 -le ($composer.Edit.Y1 + 4) -and
            -not $baselineKeys.ContainsKey("$($_.X1):$($_.Y1):$($_.X2):$($_.Y2)")
        } | Sort-Object { $_.Y2 } | Select-Object -Last 1
    }

    if (-not $jump) {
        $note = if ($scrolled) { "no jump-to-bottom control appeared while scrolled up in a $bestCount-message chat" }
                else { "could not scroll the $bestCount-message transcript away from the bottom" }
        return New-Result 'JumpToBottom' $false $note
    }

    Tap-Node $jump
    Start-Sleep -Milliseconds 900
    $dump = Get-UiDump
    $backTexts = @(Get-MessageNodes $dump | Where-Object { $_.Text -ne '' } | Sort-Object { $_.Y2 })
    $backBottom = if ($backTexts.Count -gt 0) { $backTexts[-1].Text } else { '' }

    # The newest row may have streamed on since it was sampled, so the check is
    # that the transcript is back at its end, not string equality.
    $backTexts = @(Get-MessageNodes $dump | Where-Object { $_.Text -ne '' } | Sort-Object { $_.Y2 })
    $backLast = $backTexts | Select-Object -Last 1
    $ok = $backLast -and ($backLast.Y2 -ge ($composer.Edit.Y1 - (120 * $script:Density)))
    $detail = if ($ok) { 'a control appeared when scrolled up and returned the transcript to the end' }
              else { "a control appeared but the transcript is not at the end (last row ends at $(if ($backLast) { $backLast.Y2 } else { 'nothing' }), composer starts at $($composer.Edit.Y1))" }
    New-Result 'JumpToBottom' $ok $detail
}

function Test-AttachPicker {
    $dump = Reset-ToChat
    $composer = Get-ComposerLayout $dump
    if (-not $composer -or -not $composer.Attach) { return New-Result 'AttachPicker' $false 'no attach control in the composer' }

    Tap-Node $composer.Attach
    $rowLabel = {
        param($Node)
        $raw = if ($Node.Desc) { $Node.Desc } else { $Node.Text }
        if (-not $raw) { return '' }
        ($raw -split "`n")[0].Trim()
    }

    # The composer can settle a beat after the reset, so re-tap with fresh bounds
    # until the chooser actually shows up.
    $dump = $null
    $found = $false
    for ($tap = 0; $tap -lt 3 -and -not $found; $tap++) {
        $focusLine = ((AdbShell 'dumpsys window') -split "`n" | Select-String -Pattern 'mCurrentFocus=') | Select-Object -First 1
        if ($focusLine -and ($focusLine.Line -notmatch [regex]::Escape($script:AppId))) {
            # The app left the foreground (crash or stray back press): bring it back.
            AdbShell "am start -n $($script:AppId)/.MainActivity" | Out-Null
            Start-Sleep -Milliseconds 1000
        }
        $dump = Get-UiDump
        $composer = Get-ComposerLayout $dump
        if (-not $composer -or -not $composer.Attach) { break }
        Tap-Node $composer.Attach
        for ($attempt = 0; $attempt -lt 3; $attempt++) {
            Start-Sleep -Milliseconds 900
            $dump = Get-UiDump
            if ($dump.All | Where-Object { (& $rowLabel $_) -match '^(Camera|Photos|Files|Location)$' }) { $found = $true; break }
        }
    }
    if (-not $dump) { return New-Result 'AttachPicker' $false 'no readable screen after tapping attach' }

    $focusLine = ((AdbShell 'dumpsys window') -split "`n" | Select-String -Pattern 'mCurrentFocus=') | Select-Object -First 1
    $focusText = if ($focusLine) { $focusLine.Line.Trim() } else { '' }
    $foreground = if ($focusText -match '(\S+/\S+)\}') { $Matches[1] } elseif ($focusText) { $focusText } else { 'unknown' }

    # A chooser entry is a row labelled Camera / Photos / Files / Location.
    # Compare the row's first line so subtitles ("Files - anything on the
    # phone...") still match while transcript prose does not.
    $label = { param($name) $dump.All | Where-Object { $_.H -lt 220 -and (& $rowLabel $_) -eq $name } | Select-Object -First 1 }
    $camera = & $label 'Camera'
    $photos = & $label 'Photos'
    $files = & $label 'Files'
    $location = & $label 'Location'
    $offersAll = $camera -and $photos -and $files -and $location

    # Leave whatever opened (system photo picker, chooser, sheet) and put the
    # app back in front; the next case starts from a reset anyway.
    AdbShell 'input keyevent KEYCODE_BACK' | Out-Null
    Start-Sleep -Milliseconds 600
    AdbShell "am start -n $($script:AppId)/.MainActivity" | Out-Null
    Start-Sleep -Milliseconds 800

    if ($offersAll) {
        return New-Result 'AttachPicker' $true 'attach opened a chooser with Camera, Photos, Files and Location'
    }

    $seen = @()
    if ($camera) { $seen += 'Camera' }
    if ($photos) { $seen += 'Photos' }
    if ($files) { $seen += 'Files' }
    if ($location) { $seen += 'Location' }
    $crash = ((AdbShell 'logcat -d -b crash -t 60') -split "`n" | Select-String -Pattern 'FATAL EXCEPTION|com.mobileagent' | Select-Object -First 1)
    $crashNote = if ($crash) { '; the app logged a crash' } else { '' }
    $detail = "attach opened no chooser offering Camera/Photos/Files/Location (offered: $(if ($seen.Count) { $seen -join ', ' } else { 'nothing' }); foreground: $foreground$crashNote)"
    New-Result 'AttachPicker' $false $detail
}

# ---------------------------------------------------------------- runner

$cases = @(
    @{ Name = 'Composer';         Fn = 'Test-Composer' }
    @{ Name = 'MessageActions';   Fn = 'Test-MessageActions' }
    @{ Name = 'SessionsDrawer';   Fn = 'Test-SessionsDrawer' }
    @{ Name = 'ModelSheet';       Fn = 'Test-ModelSheet' }
    @{ Name = 'OverlayLifecycle'; Fn = 'Test-OverlayLifecycle' }
    @{ Name = 'Queue';            Fn = 'Test-Queue' }
    @{ Name = 'JumpToBottom';     Fn = 'Test-JumpToBottom' }
    @{ Name = 'AttachPicker';     Fn = 'Test-AttachPicker' }
)

$patterns = $Filter -split ',' | ForEach-Object { $_.Trim() } | Where-Object { $_ }
$selected = @($cases | Where-Object {
        $name = $_.Name
        ($patterns | Where-Object { $name -like $_ }).Count -gt 0
    })
if ($selected.Count -eq 0) {
    Write-Host "no case matches -Filter '$Filter' (known: $(($cases | ForEach-Object { $_.Name }) -join ', '))" -ForegroundColor Red
    exit 2
}

Connect-Device
Get-ScreenMetrics
Initialize-Device

Write-Host ''
Write-Host "device   $($script:Serial)  $($script:ScreenW)x$($script:ScreenH) @ $([math]::Round($script:Density,2))x" -ForegroundColor DarkGray
Write-Host "app      $($script:AppId)" -ForegroundColor DarkGray
Write-Host "cases    $(($selected | ForEach-Object { $_.Name }) -join ', ')" -ForegroundColor DarkGray
Write-Host ''

$results = @()
foreach ($case in $selected) {
    Write-Host ("{0} ..." -f $case.Name) -NoNewline -ForegroundColor DarkGray
    $started = Get-Date
    try {
        $result = & $case.Fn
        if (-not $result) { $result = New-Result $case.Name $false 'case returned no result' }
    } catch {
        $result = New-Result $case.Name $false ("error: " + $_.Exception.Message)
    }
    $elapsed = [int](((Get-Date) - $started).TotalSeconds)
    $results += $result

    Write-Host ("`r{0,-16} {1}  {2}s" -f $result.Name, $(if ($result.Ok) { 'PASS' } else { 'FAIL' }), $elapsed) `
        -ForegroundColor $(if ($result.Ok) { 'Green' } else { 'Red' })
    Write-Host ("      " + $result.Detail) -ForegroundColor DarkGray
    if ($script:Log.Count -gt 0) {
        foreach ($line in $script:Log) { Write-Host ("      . " + $line) -ForegroundColor DarkGray }
    }
}

$passed = @($results | Where-Object { $_.Ok })
$failed = @($results | Where-Object { -not $_.Ok })

Write-Host ''
Write-Host ("{0} of {1} cases passed" -f $passed.Count, $results.Count) `
    -ForegroundColor $(if ($failed.Count -eq 0) { 'Green' } else { 'Red' })
if ($failed.Count -gt 0) {
    foreach ($result in $failed) {
        Write-Host ("  FAIL  {0}  {1}" -f $result.Name, $result.Detail) -ForegroundColor Red
    }
    exit 1
}
exit 0








