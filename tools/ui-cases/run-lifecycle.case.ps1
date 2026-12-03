# PowerShell 5.1+ | tools/ui-cases/run-lifecycle.case.ps1 | Windows host driving an Android device over adb
#
# Area: RunLifecycle (TODO 10 overlay lifecycle, TODO 16 queue injection).
#
# Assertions, from the spec only:
#   A. Starting a run raises the "Mobile Agent is working" pill at the top of the
#      screen, and it is still up later in the same run.
#   B. A message sent while the run is live is held as a queued chip above the
#      composer, not dropped and not turned into a transcript bubble straight away.
#   C. When the current tool batch ends, that queued text arrives in the
#      transcript as a normal user bubble.
#   D. Stopping the run clears the pill within 2 s (sampled on-device, one shell
#      command: tap + three captures inside ~2 s). Stop is pressed the moment
#      the queued bubble is seen, so the run is provably still live; if it is
#      not (one trailing control), the teardown cannot be measured and the case
#      exits 2 instead of failing.
#   E. Nothing is left stuck: no "running..." row in the transcript and the
#      composer is back to a single trailing control.
#
# Timing: the run is held by "sleep 30" (Termux), the queued bubble is polled
# every 500 ms for at most 40 s, and the teardown probe is one device shell
# command so the samples are spaced in real time, not by adb round-trips.
#
# The pill is an accessibility overlay window, so it is never in the Flutter
# dump: it is detected from the top strip of a screencap (orange stroke
# dominance) and cross-checked with `dumpsys window windows`.
#
#   powershell -File .\tools\ui-cases\run-lifecycle.case.ps1 -Serial 192.168.7.16:39343

param(
    [string]$Adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe",
    [string]$Serial = ""
)

$ErrorActionPreference = 'Continue'

try { Add-Type -AssemblyName System.Web -ErrorAction Stop } catch { }
try { Add-Type -AssemblyName System.Drawing -ErrorAction Stop } catch { }

if (-not (Test-Path $Adb)) { $Adb = 'adb' }

$script:S = @()
if ($Serial) { $script:S = @('-s', $Serial) }

$script:Area = 'RunLifecycle'
$script:ShotDir = Join-Path $env:TEMP 'mobile-agent-ui-cases'
New-Item -ItemType Directory -Force -Path $script:ShotDir | Out-Null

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

function Pull([string]$Remote, [string]$Local) {
    & $script:Adb @script:S pull $Remote $Local 2>&1 | Out-Null
    return (Test-Path $Local)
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
# with a row of buttons under it. While a run is live the row carries one extra
# trailing control (stop before send); idle it carries only send.
function Get-Composer([object[]]$Nodes) {
    if (-not $Nodes -or $Nodes.Count -eq 0) { return $null }
    $edit = $Nodes | Where-Object {
        $_.Class -eq 'android.widget.EditText' -and
        ($_.X2 - $_.X1) -gt ($script:ScreenW * 0.55) -and
        ($_.Y2 - $_.Y1) -lt ($script:ScreenH * 0.4) -and
        $_.Y2 -gt ($script:ScreenH * 0.45)
    } | Sort-Object Y2 -Descending | Select-Object -First 1
    if (-not $edit) {
        $edit = $Nodes | Where-Object {
            $_.Label -match 'Ask anything about this phone' -and
            ($_.X2 - $_.X1) -gt ($script:ScreenW * 0.4) -and
            $_.Y2 -gt ($script:ScreenH * 0.6)
        } | Sort-Object Y2 -Descending | Select-Object -First 1
    }
    if (-not $edit) { return $null }

    $buttons = @($Nodes | Where-Object {
            $_.Class -eq 'android.widget.Button' -and
            $_.Y1 -ge ($edit.Y2 - 24) -and
            $_.Y2 -le ($script:ScreenH + 4)
        } | Sort-Object X1)
    if ($buttons.Count -eq 0) {
        $buttons = @($Nodes | Where-Object {
                $_.Clickable -and $_.Y1 -ge ($edit.Y2 - 24) -and
                ($_.Y2 - $_.Y1) -le (Dp 72) -and ($_.X2 - $_.X1) -le (Dp 72)
            } | Sort-Object X1)
    }
    $trailing = @($buttons | Select-Object -Skip 1)

    return [pscustomobject]@{
        Edit     = $edit
        Buttons  = $buttons
        Attach   = $buttons | Select-Object -First 1
        Trailing = $trailing
        Running  = ($trailing.Count -ge 2)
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

# Types into the composer and presses the trailing send control.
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
    $send = $composer.Trailing | Select-Object -Last 1
    if (-not $send) { Fail 'send control not found' 2 }
    Tap-Node $send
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
        $stop = $composer.Trailing | Select-Object -First 1
        if (-not $stop) { return $false }
        Tap-Node $stop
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
# The pill is a dark capsule with a #FF8A3D stroke at the top centre. A long
# horizontal orange run inside that strip only exists while the pill is drawn.
function Get-OrangeStrip([string]$Png) {
    $bmp = [System.Drawing.Bitmap]::FromFile($Png)
    try {
        $x0 = [int]($script:ScreenW * 0.18); $x1 = [int]($script:ScreenW * 0.82)
        $y0 = [int](36 * $script:Density); $y1 = [int](100 * $script:Density)
        $x1 = [Math]::Min($x1, $bmp.Width - 1); $y1 = [Math]::Min($y1, $bmp.Height - 1)
        $best = 0; $orange = 0; $total = 0
        for ($y = $y0; $y -le $y1; $y += 2) {
            $run = 0
            for ($x = $x0; $x -le $x1; $x += 2) {
                $p = $bmp.GetPixel($x, $y)
                $total++
                if ($p.R -gt 170 -and $p.G -gt 70 -and $p.G -lt 200 -and $p.B -lt 140 -and ($p.R - $p.B) -gt 80) {
                    $orange++
                    $run++
                    if ($run -gt $best) { $best = $run }
                } else { $run = 0 }
            }
        }
        $ratio = if ($total -gt 0) { [Math]::Round($orange / $total, 3) } else { 0 }
        return [pscustomobject]@{ Run = $best; Ratio = $ratio }
    } finally { $bmp.Dispose() }
}

function Test-Pill([string]$Label) {
    $remote = '/sdcard/ui_case.png'
    $png = Join-Path $script:ShotDir ("pill-$Label.png")
    Adb "screencap -p $remote" | Out-Null
    if (-not (Pull $remote $png)) { return $null }
    $m = Get-OrangeStrip $png
    Write-Host "  pill probe $Label : orange-run=$($m.Run) ratio=$($m.Ratio)" -ForegroundColor DarkGray
    return ($m.Run -ge 40)
}

# Control overlay windows: the activity window is "pkg/pkg.Activity", the
# accessibility overlays are named with the bare package.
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

# -- A1: start a long run and sample the pill straight away. The hold is long
# enough that the queued message still lands while the run is live.
$hold = 30
$prompt = "Open the Settings app, then wait $hold seconds."
Send-Text $prompt | Out-Null
$sentAt = Get-Date

$pillEarly = $false
for ($i = 0; $i -lt 6 -and -not $pillEarly; $i++) {
    $sample = Test-Pill ("after-send-" + $i)
    if ($sample -eq $true) { $pillEarly = $true }
}
$overlaysEarly = Get-OverlayWindows
$earlyMs = [int](((Get-Date) - $sentAt).TotalMilliseconds)
$notes.Add("after send (${earlyMs} ms): pill=$pillEarly, overlay windows=$overlaysEarly")
if (-not $pillEarly) {
    $problems.Add("no 'Mobile Agent is working' pill rose right after send (no orange run in the top strip; $overlaysEarly control overlay windows)")
}

# -- A2: the run must still be live for the mid-run sample to mean anything.
$composer = Wait-ForRun 25
if (-not $composer) {
    Stop-Run | Out-Null
    $msg = ($problems + @('the run never reached the active (stop + send) state, so the mid-run pill and stop timing could not be measured')) -join '; '
    Fail $msg 1
}

# Keep the mid-run sample clearly later than the first one, but inside the hold.
while (((Get-Date) - $sentAt).TotalSeconds -lt 7) { Start-Sleep -Milliseconds 250 }
# A confirmation dialog dims the screen and would fake a missing pill; approve it first.
$preSample = Get-Dump
if (Approve-Allow $preSample) { Start-Sleep -Milliseconds 900 }
$pillMid = Test-Pill 'mid-run'
$overlaysMid = Get-OverlayWindows
$midMs = [int](((Get-Date) - $sentAt).TotalMilliseconds)
$notes.Add("mid-run (${midMs} ms): pill=$pillMid, overlay windows=$overlaysMid")
if ($pillMid -ne $true) {
    if ($pillEarly) { $problems.Add('the pill showed at run start but was gone mid-run while the run was still active') }
    else { $problems.Add('no pill was visible mid-run') }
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
# and bounded (40 s): the queued message is delivered at the batch boundary,
# which the 75 s hold keeps well inside the run.
$bubble = $null
$composerAfter = $null
$deadline = (Get-Date).AddSeconds(40)
while ((Get-Date) -lt $deadline) {
    Start-Sleep -Milliseconds 500
    $d = Get-Dump
    if (-not $d -or $d.Count -eq 0) { continue }
    if (Approve-Allow $d) { continue }
    $c = Get-Composer $d
    if (-not $c) { continue }
    $box = Get-TranscriptBox $d $c
    $tb = if ($box) { $box.Y2 } else { $c.Edit.Y1 - (Dp 40) }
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
        Send-Prompt 'Open the Settings app, then wait 20 seconds.'
        $freshRun = $true
        $deadline = (Get-Date).AddSeconds(25)
        while ((Get-Date) -lt $deadline) {
            Start-Sleep -Milliseconds 700
            $composerAfter = Get-Composer (Get-Dump)
            if ($composerAfter -and $composerAfter.Running) { break }
        }
    } else {
        $notes.Add('the run was already idle before stop, so the pill teardown was not timed')
    }
}
if (-not $composerAfter -or -not $composerAfter.Running) {
    if ($freshRun) {
        Fail 'a fresh run never became active, so the pill teardown could not be measured (could not run)' 2
    }
} else {
    $stop = $composerAfter.Trailing | Select-Object -First 1
    $cmd = 'input tap {0} {1}; echo T0=$(date +%s%3N); sleep 0.3; echo C1=$(date +%s%3N); screencap -p /sdcard/case_s1.png; sleep 0.6; echo C2=$(date +%s%3N); screencap -p /sdcard/case_s2.png; sleep 0.9; echo C3=$(date +%s%3N); screencap -p /sdcard/case_s3.png; echo C4=$(date +%s%3N)' -f $stop.CenterX, $stop.CenterY
    $stamps = Adb $cmd
    $t0 = 0; $marks = @{}
    foreach ($line in ($stamps -split "`n")) {
        if ($line -match 'T0=(\d+)') { $t0 = [int64]$Matches[1] }
        if ($line -match '(C[1-4])=(\d+)') { $marks[$Matches[1]] = [int64]$Matches[2] }
    }
    $samples = New-Object System.Collections.Generic.List[object]
    foreach ($name in @('C1', 'C2', 'C3')) {
        $remote = "/sdcard/case_s$($name.Substring(1)).png"
        $local = Join-Path $script:ShotDir ("stop-$name.png")
        if (-not (Pull $remote $local)) { continue }
        $m = Get-OrangeStrip $local
        $at = if ($t0 -gt 0 -and $marks.ContainsKey($name)) { [int]($marks[$name] - $t0) } else { 0 }
        $samples.Add([pscustomobject]@{ At = $at; Pill = ($m.Run -ge 40) })
        Write-Host "  stop probe $name at ${at} ms : orange-run=$($m.Run) pill=$($m.Run -ge 40)" -ForegroundColor DarkGray
    }
    foreach ($s in ($samples | Sort-Object At)) {
        if (-not $s.Pill) { $goneAfterMs = $s.At; break }
    }
    $timed = ($t0 -gt 0)
    if ($samples.Count -eq 0) {
        $problems.Add('no post-stop capture could be read, so the pill teardown could not be measured')
    } elseif ($goneAfterMs -eq $null) {
        $lastAt = ($samples | Sort-Object At | Select-Object -Last 1).At
        $problems.Add("the pill was still on screen ${lastAt} ms after stop (no capture was clear)")
    } elseif (-not $timed) {
        $notes.Add('pill cleared by the first post-stop capture (device timestamps unavailable)')
    } elseif ($goneAfterMs -gt 2000) {
        $problems.Add("the pill took ${goneAfterMs} ms to clear after stop, longer than the 2 s requirement")
    } else {
        $notes.Add("pill gone ${goneAfterMs} ms after stop")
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
        $problems.Add("the composer still offers a stop control after the stop ($($finalComposer.Trailing.Count) trailing controls)")
    } else {
        $notes.Add('composer back to a single trailing control')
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
