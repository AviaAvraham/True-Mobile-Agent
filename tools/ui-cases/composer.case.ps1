# PowerShell 5.1+ | tools/ui-cases/composer.case.ps1 | Android device over adb
#
# Area: Composer. Spec:
#   * the control row is  + | permission chip | model chip | spacer | mic | primary
#   * the primary control is ONE stateful button: "Send message" idle,
#     "Queue message" while a run is live with text, "Stop run" while a run
#     is live with an empty field - never a second trailing button
#   * "+" sits at the leading edge of the composer row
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
        # A sheet left open by an earlier case: exact markers only. The
        # composer chip reads "Permission mode: <mode>", so the bare sheet
        # title is the discriminator - never a substring match.
        $nodes = Get-Dump
        $sheet = @($nodes | Where-Object {
                $t = $_.Text.Trim()
                ($t -eq 'Permission mode') -or ($t -match '^Free( \(\d+\))?$') -or
                ($t -match '^Search models') -or ($t -eq 'Camera') -or
                ($t -eq 'Photos') -or ($t -eq 'Location')
            })
        if ($sheet.Count -gt 0) {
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

# Sends a prompt through the composer, using whatever the primary control is
# at that moment ("Send message" idle, "Queue message" during a run).
function Send-Prompt([string]$Prompt) {
    Clear-Composer
    $state = Read-Composer
    if (-not $state.Field) { Fail 'composer not found' 2 }
    Tap-Node $state.Field
    Start-Sleep -Milliseconds 300
    $escaped = $Prompt -replace ' ', '%s'
    Adb "input text `"$escaped`"" | Out-Null
    Start-Sleep -Milliseconds 400
    Adb 'input keyevent 4' | Out-Null
    Start-Sleep -Milliseconds 400
    $state = Read-Composer
    if (-not $state.Primary) { Fail 'primary control not found' 2 }
    Tap-Node $state.Primary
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
    $hit = @($Nodes | Where-Object { $_.Text -eq 'Message' } | Select-Object -First 1)
    if ($hit.Count -eq 0) {
        # The field is an EditText that spans most of the width, low on the
        # screen. A raised keyboard lifts it, so the test is on its bottom edge
        # (Y2), not on where it starts.
        $hit = @($Nodes | Where-Object {
                $_.Class -eq 'android.widget.EditText' -and
                ($_.X2 - $_.X1) -gt ($script:ScreenW * 0.40) -and
                ($_.Y2 - $_.Y1) -lt ($script:ScreenH * 0.25) -and
                $_.Y2 -gt ($script:ScreenH * 0.45)
            } | Sort-Object Y2 -Descending | Select-Object -First 1)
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
    # inside the control's bounds instead of only the control's own text. The
    # dump can repeat a control (a labelled node plus a blank twin with the same
    # bounds), so take the first NON-EMPTY label, never the first node.
    $labels = @($Nodes | Where-Object {
            $_.Text -and
            $_.X1 -ge ($Box.X1 - 1) -and $_.Y1 -ge ($Box.Y1 - 1) -and
            $_.X2 -le ($Box.X2 + 1) -and $_.Y2 -le ($Box.Y2 + 1)
        } | ForEach-Object { $_.Text } | Where-Object { $_ })
    if ($labels.Count -eq 0) { return '' }
    return (($labels[0] -split "`n")[0]).Trim()
}

function Read-Composer {
    # One dump, parsed once: field, row, and every control by its semantics
    # label. The row order is + | permission | model | spacer | mic | primary,
    # and the primary control is one stateful button - positional trailing
    # counts would mistake a chip or the mic for it.
    $nodes = @(Get-Dump)
    $field = Get-ComposerField $nodes
    $row = @(Get-ComposerRow $nodes $field)
    $byLabel = {
        param([string]$Pattern)
        $row | Where-Object { (Label-In $nodes $_) -match $Pattern } | Select-Object -First 1
    }
    $attach = & $byLabel '^(Attach|Close attach menu)'
    if (-not $attach -and $row.Count -gt 0) { $attach = @($row | Sort-Object X1)[0] }
    $permission = & $byLabel '^Permission mode:'
    $model = & $byLabel '^Model:'
    $mic = & $byLabel '^(Dictate|Listening)'
    $send = & $byLabel '(Send message|Queue message)'
    $stopRun = & $byLabel 'Stop run'
    return [pscustomobject]@{
        Nodes      = $nodes
        Field      = $field
        Row        = $row
        Attach     = $attach
        Permission = $permission
        Model      = $model
        Mic        = $mic
        Send       = $send
        StopRun    = $stopRun
        Primary    = $(if ($stopRun) { $stopRun } elseif ($send) { $send } else { $null })
        Running    = (($null -ne $stopRun) -or ($null -ne $send -and (Label-In $nodes $send) -match 'Queue message'))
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
for ($attempt = 0; $attempt -lt 8; $attempt++) {
    $state = Read-Composer
    if (-not $state.Field) { Start-Sleep -Milliseconds 700; continue }
    if (Approve-Dialog $state.Nodes) { continue }
    if ($state.Running) {
        # Stop is the same primary control once the field is empty.
        if (-not $state.StopRun) { Clear-Composer; continue }
        Tap-Node $state.StopRun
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

$idleLabel = if ($idle.Primary) { Label-In $idle.Nodes $idle.Primary } else { '' }
Assert-That ($idleLabel -match '^Send message') `
    "idle primary control reads '$idleLabel' (send, not stop/queue)" `
    "idle primary control reads '$idleLabel' instead of 'Send message'"

$permLabel = if ($idle.Permission) { Label-In $idle.Nodes $idle.Permission } else { 'missing' }
Assert-That ($permLabel -match '^Permission mode:\s*(Manual|Auto|Unrestricted)') `
    "permission chip names the mode ('$permLabel')" `
    "the composer row has no permission chip naming a mode ('$permLabel')"

$modelLabel = if ($idle.Model) { Label-In $idle.Nodes $idle.Model } else { 'missing' }
Assert-That ($modelLabel -match '^Model:') `
    "model chip is labelled ('$modelLabel')" `
    "the composer row has no model chip labelled Model: ('$modelLabel')"

if (-not $idle.Attach) { Fail 'no control at all in the composer row, so "+" cannot be located' 2 }
$attachX1Dp = [int]($idle.Attach.X1 / $script:Density)
$attachLabel = Label-In $idle.Nodes $idle.Attach
Assert-That ($idle.Attach.X1 -le (Dp 32) -and $attachLabel -match '^(Attach|Close attach menu)') `
    "+ is the leading composer control and hugs the leading edge (x1=${attachX1Dp}dp, label '$attachLabel')" `
    "+ is not the leading Attach control (x1=${attachX1Dp}dp, label '$attachLabel')"

# Order: + < permission < model < mic < primary, left to right.
$ordered = @($idle.Attach, $idle.Permission, $idle.Model, $idle.Mic, $idle.Primary) | Where-Object { $_ }
if ($ordered.Count -eq 5) {
    $xs = @($ordered | ForEach-Object { $_.X1 })
    Assert-That (($xs -join ',') -eq (($xs | Sort-Object) -join ',')) `
        'row order is + | permission | model | mic | primary' `
        "row controls are out of order (x1: $($xs -join ', '))"
} else {
    $script:Ok = $false
    $script:Bad += "only $($ordered.Count) of the 5 composer controls were located"
}

# Spec: one stateful primary control. During a run with an empty field it is
# Stop run; typing text turns the same control into Queue message.
if ($script:Ok) {
    Send-Prompt 'Run this exact shell command and wait for it: sleep 40'

    $active = $null
    $deadline = (Get-Date).AddSeconds(40)
    while ((Get-Date) -lt $deadline -and -not $active) {
        Start-Sleep -Milliseconds 700
        $state = Read-Composer
        if (Approve-Dialog $state.Nodes) { continue }
        if ($state.Running) { $active = $state }
    }
    if (-not $active) {
        Fail 'the composer never reported a live run after sending a prompt' 1
    }
    $activeLabel = Label-In $active.Nodes $active.Primary
    Assert-That ($activeLabel -match '^(Stop run|Queue message)') `
        "running primary control reads '$activeLabel'" `
        "running primary control reads '$activeLabel' instead of Stop run / Queue message"

    # Typing during the run must flip the same control to Queue message.
    Tap-Node $active.Field
    Start-Sleep -Milliseconds 350
    $escaped = 'queued probe' -replace ' ', '%s'
    Adb "input text `"$escaped`"" | Out-Null
    Start-Sleep -Milliseconds 400
    Adb 'input keyevent 4' | Out-Null
    Start-Sleep -Milliseconds 400
    $typed = Read-Composer
    $typedLabel = if ($typed.Primary) { Label-In $typed.Nodes $typed.Primary } else { '' }
    Assert-That ($typedLabel -match '^Queue message') `
        "with text during a run the same control reads '$typedLabel'" `
        "with text during a run the primary control reads '$typedLabel' instead of Queue message"

    # Empty it again: the control returns to Stop run, and pressing it ends the run.
    Clear-Composer
    Start-Sleep -Milliseconds 400
    $state = Read-Composer
    if ($state.StopRun) {
        Tap-Node $state.StopRun
        $backToSend = $null
        $deadline = (Get-Date).AddSeconds(18)
        while ((Get-Date) -lt $deadline) {
            Start-Sleep -Milliseconds 700
            $state = Read-Composer
            if (Approve-Dialog $state.Nodes) { continue }
            if ($state.Send -and -not $state.Running) { $backToSend = $state; break }
        }
        Assert-That ($null -ne $backToSend) `
            'after Stop the primary control is back to Send message' `
            'the primary control did not return to Send message after Stop was pressed'
    } else {
        $script:Ok = $false
        $script:Bad += 'no Stop run control after clearing the field during a run'
    }
}

if ($script:Ok) { Pass ($script:Notes -join '; ') }
$detail = $script:Bad -join '; '
if ($script:Notes.Count -gt 0) { $detail = "$detail | passed: " + ($script:Notes -join '; ') }
Fail $detail 1
