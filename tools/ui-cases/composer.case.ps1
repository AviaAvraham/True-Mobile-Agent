# PowerShell 5.1+ | tools/ui-cases/composer.case.ps1 | Android device over adb
#
# Area: Composer. Spec (TODO items 13 + 14):
#   * exactly two trailing controls while a run is active (Stop + send/queue),
#     exactly one when idle
#   * "+" sits at the leading edge of the composer row, the model chip follows it
#
# Rules that make the suite trustworthy:
#   * assertions come from the spec, not from the app source; do not read lib/ or android/
#   * never hardcode screen coordinates: take bounds from `uiautomator dump`, tap the centre
#   * dp offsets are scaled with `wm density`, not with a guessed factor
#   * one file = one area = 3-6 assertions; print one PASS/FAIL line
#   * exit 0 on pass, 1 on fail, 2 on "could not run" (no device, app missing)
#
#   powershell -File .\tools\ui-cases\composer.case.ps1 -Serial 192.168.7.16:39343

param(
    [string]$Adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe",
    [string]$Serial = ""
)

$ErrorActionPreference = 'Continue'

try { Add-Type -AssemblyName System.Web -ErrorAction Stop } catch { }

if (-not (Test-Path $Adb)) { $Adb = 'adb' }

$script:S = @()
if ($Serial) { $script:S = @('-s', $Serial) }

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

# One dump, parsed once. Nodes carry Text and bounds as ints.
function Get-Dump {
    Adb 'uiautomator dump /sdcard/ui_spec.xml' | Out-Null
    $xml = & $script:Adb @script:S exec-out cat /sdcard/ui_spec.xml 2>&1
    $raw = ($xml -join "`n")
    if ($raw -notmatch '<hierarchy') { return @() }

    $nodes = New-Object System.Collections.Generic.List[object]
    foreach ($m in [regex]::Matches($raw, '<node\b[^>]*>')) {
        $node = $m.Value
        $text = ''
        if ($node -match 'text="([^"]*)"') { $text = $Matches[1] }
        $desc = ''
        if ($node -match 'content-desc="([^"]*)"') { $desc = $Matches[1] }
        if ($node -match 'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"') {
            $nodes.Add([pscustomobject]@{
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
    $input = (Get-Dump) | Where-Object {
        $_.Text -eq 'Ask anything about this phone' -or
        ($_.Y1 -gt ($script:ScreenH * 0.72) -and $_.X2 - $_.X1 -gt ($script:ScreenW * 0.4))
    } | Select-Object -First 1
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

# Sends a prompt through the composer and returns once the run is observable.
function Send-Prompt([string]$Prompt) {
    Clear-Composer
    $input = (Get-Dump) | Where-Object {
        $_.Text -eq 'Ask anything about this phone' -or
        ($_.Y1 -gt ($script:ScreenH * 0.72) -and $_.X2 - $_.X1 -gt ($script:ScreenW * 0.4))
    } | Select-Object -First 1
    if (-not $input) { Fail 'composer not found' 2 }
    Tap-Node $input
    Start-Sleep -Milliseconds 300
    $escaped = $Prompt -replace ' ', '%s'
    Adb "input text `"$escaped`"" | Out-Null
    Start-Sleep -Milliseconds 400
    Adb 'input keyevent 4' | Out-Null
    Start-Sleep -Milliseconds 400
    $send = (Get-Dump) | Where-Object {
        $_.Y1 -gt ($script:ScreenH * 0.72) -and ($_.X2 - $_.X1) -lt (Dp 70) -and ($_.X2 - $_.X1) -gt (Dp 28)
    } | Sort-Object X2 -Descending | Select-Object -First 1
    if (-not $send) { Fail 'send control not found' 2 }
    Tap-Node $send
}

Pick-Device
Read-Screen
Start-Chat

# ---------------------------------------------------------------- helpers -----
# Everything is derived from the accessibility tree and from dp maths; no case
# below names a pixel. The composer "row" is the band of controls that shares the
# text field's line or sits directly under it, narrowed to button-sized nodes so
# that containers, message bubbles and the field itself never count as controls.

function Get-ComposerField([object[]]$Nodes) {
    $hit = @($Nodes | Where-Object { $_.Text -eq 'Ask anything about this phone' } | Select-Object -First 1)
    if ($hit.Count -eq 0) {
        $hit = @($Nodes | Where-Object {
                $_.Y1 -gt ($script:ScreenH * 0.70) -and
                ($_.X2 - $_.X1) -gt ($script:ScreenW * 0.40) -and
                ($_.Y2 - $_.Y1) -lt ($script:ScreenH * 0.25)
            } | Sort-Object { ($_.X2 - $_.X1) } -Descending | Select-Object -First 1)
    }
    if ($hit.Count -eq 0) { return $null }
    return $hit[0]
}

function Get-ComposerRow([object[]]$Nodes, $Field) {
    if (-not $Field) { return @() }
    $top = $Field.Y1 - (Dp 8)
    $limit = $Field.Y2 + (Dp 96)
    $band = @()
    foreach ($n in $Nodes) {
        $w = $n.X2 - $n.X1
        $h = $n.Y2 - $n.Y1
        if ($w -le 0 -or $h -le 0) { continue }
        if ($n.Y1 -lt $top) { continue }
        if ($n.Y2 -gt $limit) { continue }
        # Wider than any control: that is the field, a bubble or a row container.
        # A long model name sits in a wide chip, so the cut sits well above one.
        if ($w -gt ($script:ScreenW * 0.60)) { continue }
        if ($h -gt (Dp 84)) { continue }
        $band += $n
    }

    # One node per control: identical bounds collapse, and a child fully inside
    # its clickable parent is dropped in favour of the parent.
    $uniq = @()
    $seen = @{}
    foreach ($n in ($band | Sort-Object X1, X2)) {
        $key = "$($n.X1),$($n.Y1),$($n.X2),$($n.Y2)"
        if ($seen.ContainsKey($key)) { continue }
        $seen[$key] = $true
        $uniq += $n
    }
    $maximal = @()
    foreach ($n in $uniq) {
        $self = $n
        $inner = @($uniq | Where-Object {
                -not [object]::ReferenceEquals($_, $self) -and
                $_.X1 -le ($self.X1 + 1) -and $_.Y1 -le ($self.Y1 + 1) -and
                $_.X2 -ge ($self.X2 - 1) -and $_.Y2 -ge ($self.Y2 - 1) -and
                ((($_.X2 - $_.X1) -gt ($self.X2 - $self.X1)) -or (($_.Y2 - $_.Y1) -gt ($self.Y2 - $self.Y1)))
            })
        if ($inner.Count -eq 0) { $maximal += $self }
    }
    return @($maximal | Sort-Object X1)
}

function Get-AttachControl([object[]]$Row) {
    # Spec: the "+" is the leftmost control of the composer row.
    $ordered = @($Row | Sort-Object X1)
    if ($ordered.Count -eq 0) { return $null }
    return $ordered[0]
}

function Label-In([object[]]$Nodes, $Box) {
    # A control can carry its label on a child node, so read whatever text lives
    # inside the control's bounds instead of only the control's own text.
    $hit = @($Nodes | Where-Object {
            $_.Text -and
            $_.X1 -ge ($Box.X1 - 1) -and $_.Y1 -ge ($Box.Y1 - 1) -and
            $_.X2 -le ($Box.X2 + 1) -and $_.Y2 -le ($Box.Y2 + 1)
        })
    if ($hit.Count -eq 0) { return '' }
    return (($hit[0].Text -split "`n")[0]).Trim()
}

function Get-TrailingControls([object[]]$Row) {
    # The trailing controls are a right-flush cluster of button-sized controls.
    # Walk in from the right edge and keep controls separated by a normal button
    # gap; the model/effort chips sit on the far side of a flexible spacer, and a
    # chip is wider than a button, so the walk ends there.
    $ordered = @($Row | Sort-Object X1)
    $chain = @()
    $cursor = $null
    for ($i = $ordered.Count - 1; $i -ge 0; $i--) {
        $n = $ordered[$i]
        $w = $n.X2 - $n.X1
        # The attach control and the chips live on the left; trailing controls
        # never start left of the middle of the row.
        if ($n.X1 -lt ($script:ScreenW * 0.55)) { break }
        # A labelled Stop button is wider than a bare icon; 96dp still excludes
        # every full-width row element.
        if ($w -gt (Dp 96) -or $w -lt (Dp 20)) { break }
        if (-not $cursor) {
            if ($n.X2 -lt ($script:ScreenW * 0.90)) { break }   # not flush right
            $chain = @($n)
            $cursor = $n
            continue
        }
        $gap = $cursor.X1 - $n.X2
        if ($gap -lt 0) { continue }
        # 20dp is the button spacing this row actually uses; widening it lets the
        # effort chip join the cluster, because on a 480dpi phone the chip can end
        # close to the send control.
        if ($gap -gt (Dp 20)) { break }
        $chain = @($n) + $chain
        $cursor = $n
    }
    return $chain
}

function Read-Composer {
    # One dump, parsed once: field, row, trailing cluster.
    $nodes = @(Get-Dump)
    $field = Get-ComposerField $nodes
    $row = @(Get-ComposerRow $nodes $field)
    return [pscustomobject]@{
        Nodes    = $nodes
        Field    = $field
        Row      = $row
        Trailing = @(Get-TrailingControls $row)
    }
}

function Approve-Dialog($Nodes) {
    $allow = @($Nodes | Where-Object { $_.Text -match '^Allow(\s.*)?$' } | Select-Object -First 1)
    if ($allow.Count -eq 0) { return $false }
    Tap-Node $allow[0]
    Start-Sleep -Milliseconds 700
    return $true
}

# ---------------------------------------------------------------- Composer ----
$script:Area = 'Composer'
$script:Notes = @()
$script:Bad = @()
$script:Ok = $true

# Passing and failing assertions are kept apart so a FAIL line names only what
# actually broke; the passing ones are appended as context.
function Note([string]$Message) { $script:Notes += $Message }
function Assert-That([bool]$Condition, [string]$WhenTrue, [string]$WhenFalse) {
    if ($Condition) { Note $WhenTrue } else { $script:Ok = $false; $script:Bad += $WhenFalse }
}

# A case may run after one that left a run (or a confirmation dialog) in place.
$idle = $null
for ($attempt = 0; $attempt -lt 6; $attempt++) {
    $state = Read-Composer
    if (-not $state.Field) {
        Start-Sleep -Milliseconds 700
        continue
    }
    if (Approve-Dialog $state.Nodes) { continue }
    if ($state.Trailing.Count -ge 2) {
        # Leftmost trailing control is Stop; clear it and measure idle again.
        Tap-Node $state.Trailing[0]
        Start-Sleep -Milliseconds 1400
        continue
    }
    if ($state.Field.Y2 -lt ($script:ScreenH * 0.72)) {
        # A raised keyboard lifts the composer; a fresh chat has it at the bottom.
        Adb 'input keyevent 4' | Out-Null
        Start-Sleep -Milliseconds 600
        continue
    }
    $idle = $state
    break
}
if (-not $idle) { Fail 'could not reach an idle composer (no field, raised keyboard or a run that would not stop)' 2 }

$fromBottomDp = [int](($script:ScreenH - $idle.Field.Y2) / $script:Density)
Assert-That ($idle.Field.Y2 -gt ($script:ScreenH * 0.72)) `
    "composer field sits in the bottom band (${fromBottomDp}dp above the screen bottom)" `
    "composer field is not at the bottom (${fromBottomDp}dp above the screen bottom)"

Assert-That ($idle.Trailing.Count -eq 1) `
    'idle composer has exactly 1 trailing control' `
    "idle composer has $($idle.Trailing.Count) trailing controls, expected exactly 1"

$attach = Get-AttachControl $idle.Row
if (-not $attach) { Fail 'no control at all in the composer row, so "+" cannot be located' 2 }
$attachX1Dp = [int]($attach.X1 / $script:Density)
# 12dp composer padding plus the IconButton's own inset lands at ~25dp on a
# 480dpi phone, so the tolerance is 32dp (same as attach.case.ps1); the control
# still has to be the leftmost one in the row.
Assert-That ($attach.X1 -le (Dp 32)) `
    "+ is the leftmost composer control and hugs the leading edge (x1=${attachX1Dp}dp)" `
    "+ is not at the leading edge: leftmost control starts at ${attachX1Dp}dp from the screen edge"

# The model chip is the next control to the right of "+", inside the left half.
$after = @($idle.Row | Where-Object { $_.X1 -ge ($attach.X2 - 1) } | Sort-Object X1)
$chip = $null
if ($after.Count -gt 0) { $chip = $after[0] }
if (-not $chip) {
    $script:Ok = $false
    $script:Bad += 'nothing follows the + control: the model chip is missing'
} else {
    $gapDp = [int](($chip.X1 - $attach.X2) / $script:Density)
    $chipLabel = Label-In $idle.Nodes $chip
    $adjacent = ($chip.X1 -le ($attach.X2 + (Dp 32))) -and ($chip.X1 -lt ($script:ScreenW * 0.5))
    Assert-That $adjacent `
        "model chip follows + (gap ${gapDp}dp, label '$chipLabel')" `
        "the control after + is not the model chip (x1=${chip.X1}px, gap ${gapDp}dp, label '$chipLabel')"
}

# Spec: two trailing controls *while a run is active*. The run is a real one:
# the agent is asked to run a long command, so the composer stays live.
if ($script:Ok) {
    Send-Prompt 'Run this exact shell command and wait for it: sleep 20'

    $active = $null
    $deadline = (Get-Date).AddSeconds(30)
    while ((Get-Date) -lt $deadline -and -not $active) {
        Start-Sleep -Milliseconds 700
        $state = Read-Composer
        if (Approve-Dialog $state.Nodes) { continue }
        if ($state.Trailing.Count -ge 2) { $active = $state }
    }
    if (-not $active) {
        Fail 'the composer never showed two trailing controls while a run was active' 1
    }

    Assert-That ($active.Trailing.Count -eq 2) `
        'active composer has exactly 2 trailing controls (Stop + send/queue)' `
        "active composer has $($active.Trailing.Count) trailing controls, expected exactly 2"

    # Leftmost trailing control is Stop; pressing it must collapse the cluster.
    Tap-Node $active.Trailing[0]
    $backToOne = $null
    $deadline = (Get-Date).AddSeconds(18)
    while ((Get-Date) -lt $deadline) {
        Start-Sleep -Milliseconds 700
        $state = Read-Composer
        if (Approve-Dialog $state.Nodes) { continue }
        if ($state.Trailing.Count -eq 1) { $backToOne = $state; break }
    }
    Assert-That ($null -ne $backToOne) `
        'after Stop the composer is back to 1 trailing control' `
        'the composer did not return to 1 trailing control after Stop was pressed'
}

if ($script:Ok) { Pass ($script:Notes -join '; ') }
$detail = $script:Bad -join '; '
if ($script:Notes.Count -gt 0) { $detail = "$detail | passed: " + ($script:Notes -join '; ') }
Fail $detail 1
