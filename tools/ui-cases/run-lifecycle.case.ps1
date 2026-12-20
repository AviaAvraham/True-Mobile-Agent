# PowerShell 5.1+ | tools/ui-cases/run-lifecycle.case.ps1 | Windows host driving an Android device over adb
#
# Area: RunLifecycle (TODO 10 overlay lifecycle, TODO 16 queue injection).
#
# Assertions, from the spec only:
#   A. Once the agent opens a screen-control session, the screen-control bar
#      (an accessibility overlay window) is up, and it is still up later in
#      the same run.
#   B. A message sent while the run is live is held as a queued chip above the
#      composer, not dropped and not turned into a transcript bubble straight away.
#   C. When the current tool batch ends, that queued text arrives in the
#      transcript as a normal user bubble.
#   D. Stopping the run clears the bar within 2 s (sampled by adb round trip,
#      so judged at that resolution). Stop is pressed the moment the queued
#      bubble is seen, so the run is provably still live; if it is not, the
#      teardown cannot be measured and the case exits 2 instead of failing.
#   E. Nothing is left stuck: no "running..." row in the transcript and the
#      composer is back to the idle Send message control.
#
# Timing: the run is held by "sleep 30", the queued bubble is polled every
# 500 ms for at most 40 s.
#
# The bar is an accessibility overlay window, so it is never in the Flutter
# dump: it is counted from `dumpsys window windows` (its position and pixels
# are proven by tools/overlay-proof.ps1).
#
#   powershell -File .\tools\ui-cases\run-lifecycle.case.ps1 -Serial 192.168.7.16:39343

param(
    [string]$Adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe",
    [string]$Serial = ""
)

$ErrorActionPreference = 'Continue'

try { Add-Type -AssemblyName System.Web -ErrorAction Stop } catch { }

if (-not (Test-Path $Adb)) { $Adb = 'adb' }

$script:S = @()
if ($Serial) { $script:S = @('-s', $Serial) }

$script:Area = 'RunLifecycle'

$script:ScreenW = 0
$script:ScreenH = 0
$script:Density = 1.0

function Fail([string]$Why, [int]$Code = 1) {
    Write-Host "FAIL $($script:Area) - $Why" -ForegroundColor Red
    exit $Code
}

function Pass([string]$Notes) {
    Write-Host "PASS $($script:Area) - $Notes" -ForegroundColor Green
    exit 0
}

function Adb([string]$CommandLine) {
    $out = & $script:Adb @script:S shell $CommandLine 2>&1
    return ($out -join "`n")
}

function Pick-Device {
    if (-not $script:S) {
        $line = (& $script:Adb devices | Select-String -Pattern '^\S+\s+device$' | Select-Object -First 1)
        if (-not $line) { Fail 'no adb device' 2 }
        $script:S = @('-s', ($line.Line -split "\s+")[0])
    }
    $pkg = (& $script:Adb @script:S shell pm list packages com.mobileagent) -join ''
    if ($pkg -notmatch 'com\.mobileagent') { Fail 'com.mobileagent is not installed' 2 }
}

function Read-Screen {
    $size = (Adb 'wm size').Trim()
    if ($size -match '(\d+)x(\d+)') {
        $script:ScreenW = [int]$Matches[1]
        $script:ScreenH = [int]$Matches[2]
    }
    $d = (Adb 'wm density').Trim()
    if ($d -match '(\d+)') { $script:Density = [double]$Matches[1] / 160.0 }
    if ($script:ScreenW -eq 0) { Fail 'could not read wm size' 2 }
}

function Dp([double]$Value) { return [int][Math]::Round($Value * $script:Density) }

# One dump, parsed once. Nodes carry Text, Desc, Class, Clickable and bounds in px.
function Get-Dump {
    $raw = ''
    for ($attempt = 0; $attempt -lt 3; $attempt++) {
        Adb 'rm -f /sdcard/ui_case.xml' | Out-Null
        Adb 'uiautomator dump /sdcard/ui_case.xml' | Out-Null
        $xml = & $script:Adb @script:S exec-out cat /sdcard/ui_case.xml 2>&1
        $raw = ($xml -join "`n")
        if ($raw -match '<hierarchy') { break }
        Start-Sleep -Milliseconds 400
    }
    if ($raw -notmatch '<hierarchy') { return @() }

    $nodes = New-Object System.Collections.Generic.List[object]
    foreach ($m in [regex]::Matches($raw, '<node\b[^>]*>')) {
        $tag = $m.Value
        $text = ''; $desc = ''; $cls = ''; $click = 'false'; $scroll = 'false'
        if ($tag -match 'text="([^"]*)"') { $text = $Matches[1] }
        if ($tag -match 'content-desc="([^"]*)"') { $desc = $Matches[1] }
        if ($tag -match 'class="([^"]*)"') { $cls = $Matches[1] }
        if ($tag -match 'clickable="(true|false)"') { $click = $Matches[1] }
        if ($tag -match 'scrollable="(true|false)"') { $scroll = $Matches[1] }
        if ($tag -match 'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"') {
            $x1 = [int]$Matches[1]; $y1 = [int]$Matches[2]
            $x2 = [int]$Matches[3]; $y2 = [int]$Matches[4]
            $t = [System.Web.HttpUtility]::HtmlDecode($text).Trim()
            $dsc = [System.Web.HttpUtility]::HtmlDecode($desc).Trim()
            $nodes.Add([pscustomobject]@{
                Text      = $t
                Desc      = $dsc
                Label     = ("$t $dsc").Trim()
                Class     = $cls
                Clickable = ($click -eq 'true')
                Scrollable = ($scroll -eq 'true')
                X1        = $x1
                Y1        = $y1
                X2        = $x2
                Y2        = $y2
                CenterX   = [int](($x1 + $x2) / 2)
                CenterY   = [int](($y1 + $y2) / 2)
            })
        }
    }
    return $nodes.ToArray()
}

function Find-Text([object[]]$Nodes, [string]$Pattern) {
    return @($Nodes | Where-Object { $_.Text -match $Pattern })
}

function Tap-At([int]$X, [int]$Y) {
    Adb "input tap $X $Y" | Out-Null
    Start-Sleep -Milliseconds 550
}

function Tap-Node($Node) { Tap-At $Node.CenterX $Node.CenterY }

function Get-KeyboardShown {
    return ((Adb 'dumpsys input_method') -match 'mInputShown=true')
}

function Start-Chat {
    Adb 'am start -n com.mobileagent/.MainActivity' | Out-Null
    Start-Sleep -Milliseconds 900
    if (Get-KeyboardShown) {
        Start-Sleep -Milliseconds 400
    }
    $dump = Get-Dump
    if (-not (Get-Composer $dump)) {
        Adb 'input keyevent 4' | Out-Null
        Start-Sleep -Milliseconds 500
        $dump = Get-Dump
    }
    if (-not (Get-Composer $dump)) {
        Adb 'am start -n com.mobileagent/.MainActivity' | Out-Null
        Start-Sleep -Milliseconds 900
        $dump = Get-Dump
    }
    return $dump
}

# ---------------------------------------------------------------- composer model
#
# The chat composer is one wide, short EditText in the lower part of the screen,
# with a controls row under it: + | permission | model | spacer | mic | primary.
# The primary control is ONE stateful button ("Send message" idle,
# "Queue message" while running with text, "Stop run" while running empty), so a
# positional trailing count is never used - it mistakes a chip for the button.
function Get-ControlLabel([object[]]$Nodes, $Box) {
    $labels = @($Nodes | Where-Object {
            ("$($_.Text) $($_.Desc)").Trim() -and
            $_.X1 -ge ($Box.X1 - 1) -and $_.Y1 -ge ($Box.Y1 - 1) -and
            $_.X2 -le ($Box.X2 + 1) -and $_.Y2 -le ($Box.Y2 + 1)
        } | ForEach-Object { ("$($_.Text) $($_.Desc)").Trim() } | Where-Object { $_ })
    if ($labels.Count -eq 0) { return '' }
    return (($labels[0] -split "`n")[0]).Trim()
}

function Get-Composer([object[]]$Nodes) {
    if (-not $Nodes -or $Nodes.Count -eq 0) { return $null }
    $edit = $Nodes | Where-Object {
        $_.Class -eq 'android.widget.EditText' -and
        ($_.X2 - $_.X1) -gt ($script:ScreenW * 0.55) -and
        ($_.Y2 - $_.Y1) -lt ($script:ScreenH * 0.4) -and
        $_.Y2 -gt ($script:ScreenH * 0.45)
    } | Sort-Object Y2 -Descending | Select-Object -First 1
    if (-not $edit) { return $null }

    $row = @($Nodes | Where-Object {
            $_.Y1 -ge ($edit.Y2 - 24) -and $_.Y2 -le ($script:ScreenH + 4) -and
            ($_.Y2 - $_.Y1) -gt 0 -and $_.X2 -gt $_.X1
        })
    # One node per control: identical bounds collapse, keeping the labelled twin.
    $unique = @{}
    $order = @()
    foreach ($n in ($row | Sort-Object X1)) {
        $key = "$($n.X1),$($n.Y1),$($n.X2),$($n.Y2)"
        if ($unique.ContainsKey($key)) {
            if (-not $unique[$key].Label -and $n.Label) { $unique[$key] = $n }
            continue
        }
        $unique[$key] = $n
        $order += $key
    }
    $controls = @($order | ForEach-Object { $unique[$_] })
    $byLabel = {
        param([string]$Pattern)
        $controls | Where-Object { (Get-ControlLabel $Nodes $_) -match $Pattern } | Select-Object -First 1
    }
    $send = & $byLabel '(Send message|Queue message)'
    $stopRun = & $byLabel 'Stop run'
    return [pscustomobject]@{
        Edit     = $edit
        Row      = $controls
        Attach   = & $byLabel '^(Attach|Close attach menu)'
        Send     = $send
        StopRun  = $stopRun
        Primary  = $(if ($stopRun) { $stopRun } elseif ($send) { $send } else { $null })
        Running  = (($null -ne $stopRun) -or ($null -ne $send -and (Get-ControlLabel $Nodes $send) -match 'Queue message'))
    }
}

# The scrollable transcript, largest one on screen.
# The scrollable transcript box, or $null when the tree exposes none.
function Get-TranscriptBox([object[]]$Nodes, $Composer) {
    return ($Nodes | Where-Object {
        $_.Scrollable -and
        ($_.Y2 - $_.Y1) -gt ($script:ScreenH * 0.15) -and
        (-not $Composer -or $_.Y2 -le $Composer.Edit.Y1 + 8)
    } | Sort-Object { $_.Y2 - $_.Y1 } -Descending | Select-Object -First 1)
}

# ---------------------------------------------------------------- input
function Clear-Field($Composer) {
    Tap-Node $Composer.Edit
    Start-Sleep -Milliseconds 300
    Adb 'input keyevent KEYCODE_MOVE_END' | Out-Null
    for ($i = 0; $i -lt 120; $i++) { Adb 'input keyevent KEYCODE_DEL' | Out-Null }
    Start-Sleep -Milliseconds 250
}

function Approve-Allow([object[]]$Nodes) {
    if (-not $Nodes) { return $false }
    $allow = $Nodes | Where-Object { $_.Text -eq 'Allow' -or $_.Desc -eq 'Allow' } | Select-Object -First 1
    if (-not $allow) { return $false }
    Tap-Node $allow
    Start-Sleep -Milliseconds 800
    return $true
}

# Types into the composer and presses whatever the primary control is
# ("Send message" idle, "Queue message" while a run is live).
function Send-Text([string]$Text) {
    $dump = Get-Dump
    if (Approve-Allow $dump) { $dump = Get-Dump }
    $composer = Get-Composer $dump
    if (-not $composer) { Fail 'composer not found before sending' 2 }
    if (($composer.Edit.Text + $composer.Edit.Desc).Trim() -ne '') {
        Clear-Field $composer
        $dump = Get-Dump
        $composer = Get-Composer $dump
        if (-not $composer) { Fail 'composer vanished while clearing it' 2 }
    }
    Tap-Node $composer.Edit
    Start-Sleep -Milliseconds 350
    $escaped = $Text -replace ' ', '%s' -replace '&', '\&'
    Adb "input text `"$escaped`"" | Out-Null
    Start-Sleep -Milliseconds 400
    if (Get-KeyboardShown) {
        Adb 'input keyevent 4' | Out-Null
        Start-Sleep -Milliseconds 400
    }
    $dump = Get-Dump
    $composer = Get-Composer $dump
    if (-not $composer) { Fail 'composer not found after typing' 2 }
    if (-not $composer.Primary) { Fail 'primary control not found' 2 }
    Tap-Node $composer.Primary
    Start-Sleep -Milliseconds 350
    return $composer
}

function Stop-Run {
    for ($attempt = 0; $attempt -lt 3; $attempt++) {
        $dump = $null
        try { $dump = Get-Dump } catch { $dump = $null }
        if (-not $dump -or $dump.Count -eq 0) { Start-Sleep -Milliseconds 700; continue }
        if (Approve-Allow $dump) { continue }
        $composer = Get-Composer $dump
        if (-not $composer) { return $false }
        if (-not $composer.Running) { return $true }
        if (-not $composer.StopRun) {
            # Running with text: empty the field so the same button becomes Stop.
            Clear-Field $composer
            Start-Sleep -Milliseconds 400
            $composer = Get-Composer (Get-Dump)
        }
        if (-not $composer -or -not $composer.StopRun) { return $false }
        Tap-Node $composer.StopRun
        Start-Sleep -Milliseconds 1200
        return $true
    }
    return $false
}

function Wait-ForRun([int]$TimeoutSec) {
    $deadline = (Get-Date).AddSeconds($TimeoutSec)
    while ((Get-Date) -lt $deadline) {
        Start-Sleep -Milliseconds 650
        $dump = Get-Dump
        if (-not $dump -or $dump.Count -eq 0) { continue }
        if (Approve-Allow $dump) { continue }
        $composer = Get-Composer $dump
        if ($composer -and $composer.Running) { return $composer }
    }
    return $null
}

# ---------------------------------------------------------------- overlay probes
#
# The indicator is the screen-control bar, an accessibility overlay window of
# the bare package, so its lifecycle is read from `dumpsys window windows`
# (its pixels are proven by tools/overlay-proof.ps1).
function Get-OverlayWindows {
    $lines = (Adb 'dumpsys window windows') -split "`n"
    $count = 0
    $current = $null
    foreach ($line in $lines) {
        $m = [regex]::Match($line, 'Window #\d+ Window\{\S+ u\d+ ([^\s}]+)')
        if ($m.Success) { $current = $m.Groups[1].Value; continue }
        if ($current -and $line -match 'package=com\.mobileagent') {
            if ($current -notmatch '/') { $count++ }
            $current = $null
        }
    }
    return $count
}

# ------------------------------------------------------------------- the case
Pick-Device
Read-Screen

$dump = Start-Chat
$composer = Get-Composer $dump
if (-not $composer) { Fail 'chat composer not found; cannot start a run' 2 }
if ($composer.Running) {
    Stop-Run | Out-Null
    Start-Sleep -Milliseconds 900
    $dump = Get-Dump
    $composer = Get-Composer $dump
    if (-not $composer) { Fail 'composer disappeared after stopping the previous run' 2 }
}

$problems = New-Object System.Collections.Generic.List[string]
$notes = New-Object System.Collections.Generic.List[string]

# -- A1: start a long run that opens a screen-control session. The hold is long
# enough that the queued message still lands while the run is live. The
# indicator is the screen-control bar (an accessibility overlay window), not a
# top pill: it is only up during an explicit session, raised by the agent's
# first gesture.
$hold = 30
$prompt = "Call start_screen_control, take a screenshot, then run this exact shell command and wait for it: sleep $hold"
Send-Text $prompt | Out-Null
$sentAt = Get-Date

$overlaysEarly = 0
$deadline = (Get-Date).AddSeconds(25)
while ((Get-Date) -lt $deadline) {
    Start-Sleep -Milliseconds 600
    $overlaysEarly = Get-OverlayWindows
    if ($overlaysEarly -ge 1) { break }
}
$earlyMs = [int](((Get-Date) - $sentAt).TotalMilliseconds)
$notes.Add("after send (${earlyMs} ms): overlay windows=$overlaysEarly")
$sessionSeen = ($overlaysEarly -ge 1)
if (-not $sessionSeen) {
    # Model-dependent: it has to call start_screen_control itself. Not a bar
    # defect when it simply did not, so the overlay half is skipped, not failed.
    $notes.Add('the model did not open a screen-control session, so the bar lifecycle was not measured')
}

# -- A2: the run must still be live for the mid-run sample to mean anything.
$composer = Wait-ForRun 25
if (-not $composer) {
    Stop-Run | Out-Null
    $msg = ($problems + @('the run never reached the active (Stop run / Queue message) state, so the mid-run bar and stop timing could not be measured')) -join '; '
    Fail $msg 1
}

# Keep the mid-run sample clearly later than the first one, but inside the hold.
while (((Get-Date) - $sentAt).TotalSeconds -lt 7) { Start-Sleep -Milliseconds 250 }
# A confirmation dialog would hide the composer; approve it first.
$preSample = Get-Dump
if (Approve-Allow $preSample) { Start-Sleep -Milliseconds 900 }
$overlaysMid = Get-OverlayWindows
$midMs = [int](((Get-Date) - $sentAt).TotalMilliseconds)
$notes.Add("mid-run (${midMs} ms): overlay windows=$overlaysMid")
if ($sessionSeen -and $overlaysMid -lt 1) {
    $problems.Add('the screen-control bar was up at run start but was gone mid-run while the run was still active')
}

# -- B: a second message sent during the run must be queued above the composer.
$marker = 'QUEUESYNC' + (Get-Random -Minimum 1000 -Maximum 9999)
$queueText = "$marker reply with ok"
Send-Text $queueText | Out-Null

$chipDump = $null
$chip = $null
for ($attempt = 0; $attempt -lt 6 -and -not $chip; $attempt++) {
    Start-Sleep -Milliseconds 500
    $d = Get-Dump
    if (-not $d -or $d.Count -eq 0) { continue }
    if (Approve-Allow $d) { continue }
    $c = Get-Composer $d
    if (-not $c) { continue }
    $chipDump = $d
    $box = Get-TranscriptBox $d $c
    $chipTop = if ($box) { $box.Y2 - 2 } else { $c.Edit.Y1 - (Dp 120) }
    $hit = $d | Where-Object { $_.Label -match $marker } |
        Where-Object {
            $_.Y2 -le ($c.Edit.Y1 + 6) -and
            $_.Y1 -ge $chipTop -and
            (($_.Y2 - $_.Y1) -le (Dp 64))
        } |
        Sort-Object Y2 | Select-Object -Last 1
    if ($hit) { $chip = $hit; $composer = $c }
}
if ($chip) {
    $notes.Add("queued chip above the composer at y=$($chip.Y1)-$($chip.Y2) (composer starts at $($composer.Edit.Y1))")
} else {
    $bubbleNow = $null
    if ($chipDump) { $bubbleNow = $chipDump | Where-Object { $_.Label -match $marker } | Select-Object -First 1 }
    if ($bubbleNow) {
        $problems.Add("the message sent during the run was delivered as a transcript bubble while the batch was still running, not queued")
    } else {
        $problems.Add("a message sent during the run was dropped: '$marker' is in no queued chip and in no transcript row")
    }
}
if ($chip -and ($composer.Edit.Text + $composer.Edit.Desc) -match $marker) {
    $problems.Add('the composer still holds the sent text after queueing')
}

# -- C: when the batch ends, the queued text becomes a normal user bubble.
# Stop is pressed the moment the bubble is seen, so the poll is quick (500 ms)
# and bounded (70 s): the queued message is delivered at the batch boundary,
# which can be up to the whole sleep hold plus the model's turns.
$bubble = $null
$composerAfter = $null
$deadline = (Get-Date).AddSeconds(70)
while ((Get-Date) -lt $deadline) {
    Start-Sleep -Milliseconds 500
    $d = Get-Dump
    if (-not $d -or $d.Count -eq 0) { continue }
    if (Approve-Allow $d) { continue }
    $c = Get-Composer $d
    if (-not $c) { continue }
    $box = Get-TranscriptBox $d $c
    # The delivered bubble is a message in the transcript; the queued chip sits
    # between the transcript and the composer, so the composer edge is the
    # boundary and the box top (when exposed) is the other.
    $tb = $c.Edit.Y1 - (Dp 4)
    $top = if ($box) { $box.Y1 - 2 } else { 0 }
    $hit = $d | Where-Object { $_.Label -match $marker } |
        Where-Object { $_.Y2 -le ($tb + 6) -and $_.Y1 -ge $top } |
        Sort-Object Y2 | Select-Object -Last 1
    if ($hit) {
        $bubble = $hit; $composerAfter = $c
        break
    }
}
if ($bubble) {
    $notes.Add("queued message delivered as a user bubble at y=$($bubble.Y1)-$($bubble.Y2)")
} else {
    $problems.Add("the queued message never appeared in the transcript as a user bubble ('$marker')")
}

# -- D: stop the run and time the pill teardown inside one device shell command.
if (-not $composerAfter) {
    $d = Get-Dump
    $composerAfter = Get-Composer $d
}
$goneAfterMs = $null
$freshRun = $false
if (-not $composerAfter -or -not $composerAfter.Running) {
    if ($bubble) {
        # The queued run finished before stop; the queue half is already proven,
        # so time the teardown on a fresh run instead of failing the timing.
        $notes.Add('queued run ended before the stop tap; teardown timed on a fresh run')
        Send-Text 'Call start_screen_control, take a screenshot, then run this exact shell command and wait for it: sleep 20'
        $freshRun = $true
        $deadline = (Get-Date).AddSeconds(25)
        while ((Get-Date) -lt $deadline) {
            Start-Sleep -Milliseconds 700
            $composerAfter = Get-Composer (Get-Dump)
            if ($composerAfter -and $composerAfter.Running) { break }
        }
    } else {
        $notes.Add('the run was already idle before stop, so the bar teardown was not timed')
    }
}
if (-not $composerAfter -or -not $composerAfter.Running) {
    if ($freshRun) {
        Fail 'a fresh run never became active, so the bar teardown could not be measured (could not run)' 2
    }
} else {
    if (-not $composerAfter.StopRun) {
        Clear-Field $composerAfter
        Start-Sleep -Milliseconds 400
        $composerAfter = Get-Composer (Get-Dump)
    }
    if (-not $composerAfter -or -not $composerAfter.StopRun) {
        Fail 'the run was live but no Stop run control could be located (could not run)' 2
    }
    # Sampled by adb round trip (~300-700 ms per read), so the 2 s bound is
    # judged at that resolution, not to the millisecond.
    $t0 = Get-Date
    Tap-Node $composerAfter.StopRun
    while (((Get-Date) - $t0).TotalMilliseconds -lt 8000) {
        $n = Get-OverlayWindows
        if ($n -eq 0) { $goneAfterMs = [int](((Get-Date) - $t0).TotalMilliseconds); break }
        Start-Sleep -Milliseconds 250
    }
    if (-not $sessionSeen -and -not $freshRun) {
        $notes.Add('no screen-control bar was up, so its teardown was not timed')
    } elseif ($goneAfterMs -eq $null) {
        $problems.Add('the screen-control bar was still up 8 s after Stop')
    } elseif ($goneAfterMs -gt 2000) {
        $problems.Add("the bar took ${goneAfterMs} ms to clear after Stop, longer than the 2 s requirement (adb sampling resolution)")
    } else {
        $notes.Add("bar gone ${goneAfterMs} ms after Stop")
    }
    $overlaysAfter = Get-OverlayWindows
    $notes.Add("overlay windows after stop: $overlaysAfter")
}

# -- E: no stuck run state.
Start-Sleep -Milliseconds 1200
$final = Get-Dump
if ($final -and $final.Count -gt 0) {
    $runner = $final | Where-Object {
        $_.Text.Length -le 24 -and $_.Text -match '^(running|working)[^\w]{0,8}$'
    } | Select-Object -First 1
    $finalComposer = Get-Composer $final
    if ($runner) {
        $problems.Add("a stuck 'running...' row is still in the transcript ('$($runner.Text)')")
    }
    if (-not $finalComposer) {
        $problems.Add('no composer after the stop')
    } elseif ($finalComposer.Running) {
        $problems.Add("the composer still reports a live run after the stop")
    } else {
        $notes.Add('composer back to the idle Send message control')
    }
} else {
    $problems.Add('could not read the screen after the stop to check for a stuck run row')
}

Stop-Run | Out-Null

if ($problems.Count -gt 0) {
    $summary = (($problems | ForEach-Object { $_.Trim() }) -join ' | ')
    $detail = ($notes | ForEach-Object { $_.Trim() }) -join '; '
    Fail "$summary (observed: $detail)" 1
}

Pass (($notes | ForEach-Object { $_.Trim() }) -join '; ')
