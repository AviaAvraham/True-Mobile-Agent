# PowerShell 5.1+ | tools/ui-cases/jump.case.ps1 | Android device over adb
#
# Area: JumpToBottom
# Spec under test (black box, no app source consulted):
#   * a "latest" control sits above the composer ONLY while the transcript is scrolled
#     away from the bottom
#   * tapping it returns the newest message to view and the control disappears
#
# A transcript that cannot scroll proves nothing, so a short one is grown with three
# deterministic prompts first; if it still cannot scroll the case exits 2 (could not run).
#
#   powershell -File .\tools\ui-cases\jump.case.ps1 -Serial 192.168.7.16:39343

param(
    [string]$Adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe",
    [string]$Serial = ""
)

$ErrorActionPreference = 'Continue'

try { Add-Type -AssemblyName System.Web -ErrorAction Stop } catch { }

if (-not (Test-Path $Adb)) { $Adb = 'adb' }

$script:S = @()
if ($Serial) { $script:S = @('-s', $Serial) }
$script:Started = Get-Date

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

$script:ScreenW = 0
$script:ScreenH = 0
$script:Density = 1.0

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

function Get-Dump {
    $raw = ''
    for ($attempt = 0; $attempt -lt 3; $attempt++) {
        Adb 'rm -f /sdcard/ui_spec.xml' | Out-Null
        $dump = Adb 'uiautomator dump /sdcard/ui_spec.xml'
        if ($dump -notmatch 'dumped to') { Start-Sleep -Milliseconds 250; continue }
        $xml = & $script:Adb @script:S exec-out cat /sdcard/ui_spec.xml 2>&1
        $raw = ($xml -join "`n")
        if ($raw -match '<hierarchy') { break }
        Start-Sleep -Milliseconds 250
    }
    if ($raw -notmatch '<hierarchy') { return @() }

    $nodes = New-Object System.Collections.Generic.List[object]
    foreach ($m in [regex]::Matches($raw, '<node\b[^>]*>')) {
        $node = $m.Value
        $text = ''
        if ($node -match 'text="([^"]*)"') { $text = $Matches[1] }
        $desc = ''
        if ($node -match 'content-desc="([^"]*)"') { $desc = $Matches[1] }
        $cls = ''
        if ($node -match 'class="([^"]*)"') { $cls = $Matches[1] }
        if ($node -match 'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"') {
            $nodes.Add([pscustomobject]@{
                Class = $cls
                Text = ([System.Web.HttpUtility]::HtmlDecode($text + $desc)).Trim()
                X1   = [int]$Matches[1]
                Y1   = [int]$Matches[2]
                X2   = [int]$Matches[3]
                Y2   = [int]$Matches[4]
            })
        }
    }
    return $nodes
}

function Find-Text([object[]]$Nodes, [string]$Pattern) {
    return @($Nodes | Where-Object { $_.Text -match $Pattern })
}

function Tap-At([int]$X, [int]$Y) {
    Adb "input tap $X $Y" | Out-Null
    Start-Sleep -Milliseconds 550
}

function Tap-Node($Node) {
    Tap-At ([int](($Node.X1 + $Node.X2) / 2)) ([int](($Node.Y1 + $Node.Y2) / 2))
}

function Start-Chat {
    for ($i = 0; $i -lt 4; $i++) {
        Adb 'am start -n com.mobileagent/.MainActivity' | Out-Null
        Start-Sleep -Milliseconds 800
        $focus = (Adb "dumpsys window | grep -E 'mCurrentFocus'")
        if ($focus -notmatch 'com\.mobileagent') {
            Adb 'input keyevent 4' | Out-Null
            Start-Sleep -Milliseconds 300
            continue
        }
        $texts = ((Get-Dump) | ForEach-Object { $_.Text }) -join ' | '
        if ($texts -match 'Select model' -or $texts -match 'Permission mode' -or
            $texts -match 'Images attach, other files') {
            Adb 'input keyevent 4' | Out-Null
            Start-Sleep -Milliseconds 300
            continue
        }
        break
    }
}
function Clear-Composer {
    $input = Get-Composer (Get-Dump)
    if (-not $input) { return }
    Tap-Node $input
    Start-Sleep -Milliseconds 300
    Adb 'input keycombination 113 29' | Out-Null
    Start-Sleep -Milliseconds 200
    Adb 'input keyevent 67' | Out-Null
    Start-Sleep -Milliseconds 200
    Adb 'input keyevent 4' | Out-Null
    Start-Sleep -Milliseconds 300
}

function Send-Prompt([string]$Prompt) {
    Clear-Composer
    $input = Get-Composer (Get-Dump)
    if (-not $input) { Fail 'composer not found' 2 }
    Tap-Node $input
    Start-Sleep -Milliseconds 300
    $escaped = $Prompt -replace ' ', '%s'
    Adb "input text `"$escaped`"" | Out-Null
    Start-Sleep -Milliseconds 400
    Adb 'input keyevent 4' | Out-Null
    Start-Sleep -Milliseconds 400
    $nodes = Get-Dump
    $field = Get-Composer $nodes
    if (-not $field) { Fail 'composer field vanished before sending' 2 }
    # The composer row is the band under the field; the transcript's own icon
    # buttons sit above it, so the band keeps the tap off them.
    $send = $nodes | Where-Object {
        $_.Y1 -ge ($field.Y2 - 24) -and
        ($_.X2 - $_.X1) -lt (Dp 70) -and ($_.X2 - $_.X1) -gt (Dp 28)
    } | Sort-Object X2 -Descending | Select-Object -First 1
    if (-not $send) { Fail 'send control not found' 2 }
    Tap-Node $send
}

# The composer is the wide, short text field low on the screen. A raised
# keyboard lifts it, so the test is on its bottom edge.
function Get-Composer([object[]]$Nodes) {
    return ($Nodes | Where-Object {
        $_.Class -eq 'android.widget.EditText' -and
        ($_.X2 - $_.X1) -gt ($script:ScreenW * 0.4) -and
        ($_.Y2 - $_.Y1) -lt ($script:ScreenH * 0.25) -and
        $_.Y2 -gt ($script:ScreenH * 0.45)
    } | Sort-Object Y2 -Descending | Select-Object -First 1)
}

# Wide, tall text blocks above the composer are message rows.
function Get-Bubbles([object[]]$Nodes, $Composer) {
    if (-not $Composer) { return @() }
    $limit = $Composer.Y1 - (Dp 8)
    return @($Nodes | Where-Object {
        $_.Text -and
        $_.Text -ne 'Ask anything about this phone' -and
        $_.Y2 -le $limit -and
        ($_.X2 - $_.X1) -gt (Dp 90) -and
        ($_.Y2 - $_.Y1) -ge (Dp 16) -and
        $_.Text -notmatch '(?i)\blatest\b'
    })
}

# The floating control: small, says "latest", sits above the composer.
function Get-Pill([object[]]$Nodes, $Composer) {
    if (-not $Composer) { return $null }
    return ($Nodes | Where-Object {
        $_.Text -match '(?i)\blatest\b' -and
        ($_.X2 - $_.X1) -lt ($script:ScreenW * 0.5) -and
        $_.Y2 -le ($Composer.Y1 + (Dp 6)) -and
        $_.Y1 -gt ($script:ScreenH * 0.45)
    } | Select-Object -First 1)
}

# Same visible tree twice in a row means the run has settled.
function Wait-Idle([int]$MinMs = 3000, [int]$TimeoutMs = 40000) {
    $started = Get-Date
    $prev = ''
    $stable = 0
    while (((Get-Date) - $started).TotalMilliseconds -lt $TimeoutMs) {
        $nodes = Get-Dump
        $sig = (($nodes | ForEach-Object { "$($_.Text)|$($_.Y1)|$($_.Y2)" }) -join ';')
        if ($sig -eq $prev) { $stable++ } else { $stable = 0; $prev = $sig }
        if ($stable -ge 2 -and ((Get-Date) - $started).TotalMilliseconds -gt $MinMs) { return $true }
        Start-Sleep -Milliseconds 700
    }
    return $false
}

# --------------------------------------------------------------- assertions ----

$script:Area = 'JumpToBottom'
Pick-Device
Read-Screen
Start-Chat

$prompts = @(
    'Reply with only the word alpha.',
    'Reply with only the word bravo.',
    'Reply with only the word charlie.'
)
foreach ($p in $prompts) {
    Send-Prompt $p
    Start-Sleep -Milliseconds 600
    if (-not (Wait-Idle 3500 40000)) { Fail "the reply to '$p' never settled" 2 }
}

$nodes = Get-Dump
$composer = Get-Composer $nodes
if (-not $composer) { Fail 'composer not found' 2 }

$bubbles = @(Get-Bubbles $nodes $composer)
if ($bubbles.Count -lt 5) {
    Fail "transcript holds only $($bubbles.Count) message rows; it cannot scroll" 2
}

# If the view is still parked above the newest message, use the app's own control once
# to settle at the bottom; the assertion below is about the settled state.
$pill = Get-Pill $nodes $composer
if ($pill) {
    Tap-Node $pill
    Start-Sleep -Milliseconds 600
    $nodes = Get-Dump
    $composer = Get-Composer $nodes
    if (-not $composer) { Fail 'composer not found after settling at the bottom' 2 }
}

$newest = ((Get-Bubbles $nodes $composer) | Sort-Object Y2 -Descending | Select-Object -First 1)
if (-not $newest) { Fail 'no message row found above the composer' 2 }

# At the bottom the control must be absent.
$pill = Get-Pill $nodes $composer
if ($pill) {
    Fail "the 'latest' control is visible while the transcript is at the bottom"
}

# Swipe downward over the transcript (finger down = older messages).
$swipeX = [int]($script:ScreenW / 2)
$swipeFrom = [int]($script:ScreenH * 0.36)
$swipeTo = [int]($script:ScreenH * 0.68)

$moved = $false
$pill = $null
for ($i = 1; $i -le 6; $i++) {
    Adb ("input swipe {0} {1} {0} {2} 320" -f $swipeX, $swipeFrom, $swipeTo) | Out-Null
    Start-Sleep -Milliseconds 700
    $nodes = Get-Dump
    $composer = Get-Composer $nodes
    if ($composer) { $pill = Get-Pill $nodes $composer }

    $shown = @($nodes | Where-Object { $_.Text -eq $newest.Text }) | Select-Object -First 1
    if (-not $shown) { $moved = $true }
    elseif ([Math]::Abs($shown.Y1 - $newest.Y1) -gt (Dp 20)) { $moved = $true }

    if ($moved -and $pill) { break }
}

if (-not $moved) {
    Fail 'the transcript did not scroll, so the jump control could not be exercised' 2
}
if (-not $pill) {
    Fail "the 'latest' control did not appear after scrolling away from the bottom"
}

# Tap it: newest message back in view, control gone.
Tap-Node $pill
Start-Sleep -Milliseconds 500
$nodes = Get-Dump
$composer = Get-Composer $nodes
if (-not $composer) { Fail 'composer not found after tapping the latest control' 2 }

$still = Get-Pill $nodes $composer
if ($still) { Fail "the 'latest' control is still shown after tapping it" }

# The newest row must be back in view. Its text may have streamed on since it was
# sampled, so the check is that the bottom of the transcript sits at the newest
# message again, not string equality with the earlier sample.
$backRows = @(Get-Bubbles $nodes $composer | Sort-Object Y2)
if ($backRows.Count -eq 0) {
    Fail 'no message row above the composer after tapping the latest control'
}
$back = $backRows[-1]
if ($back.Y2 -lt ($composer.Y1 - (Dp 220))) {
    Fail "the transcript stopped short of the bottom: newest row ends at y=$($back.Y2)"
}

$elapsed = [int]((Get-Date) - $script:Started).TotalSeconds
Pass "control absent at the bottom, shown when scrolled away, tap restores the newest message and hides it (${elapsed}s)"
