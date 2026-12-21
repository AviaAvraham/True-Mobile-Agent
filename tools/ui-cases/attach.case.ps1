# PowerShell 5.1+ | tools/ui-cases/attach.case.ps1 | Android device over adb
#
# Area: AttachPicker. Spec (TODO items 7 + 14):
#   * "+" is the leading control of the composer row
#   * tapping it opens a chooser offering exactly four sources: Camera, Photos, Files, Location
#   * nothing is picked; the chooser is dismissed with BACK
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
        if ($w -gt ($script:ScreenW * 0.45)) { continue }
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

function Get-ControlLabel([object[]]$Nodes, $Box) {
    # A control can carry its label on a child node, and the dump can repeat it
    # (a labelled node plus a blank twin with identical bounds): take the first
    # NON-EMPTY label, never the first node.
    $labels = @($Nodes | Where-Object {
            $_.Text -and
            $_.X1 -ge ($Box.X1 - 1) -and $_.Y1 -ge ($Box.Y1 - 1) -and
            $_.X2 -le ($Box.X2 + 1) -and $_.Y2 -le ($Box.Y2 + 1)
        } | ForEach-Object { $_.Text } | Where-Object { $_ })
    if ($labels.Count -eq 0) { return '' }
    return (($labels[0] -split "`n")[0]).Trim()
}

function Read-Composer {
    # One dump, parsed once: field, row, and the controls by semantics label.
    # The primary control is ONE stateful button ("Send message" idle,
    # "Queue message"/"Stop run" during a run); positional trailing counts
    # would mistake the permission chip or the mic for it.
    $nodes = @(Get-Dump)
    $field = Get-ComposerField $nodes
    $row = @(Get-ComposerRow $nodes $field)
    $byLabel = {
        param([string]$Pattern)
        $row | Where-Object { (Get-ControlLabel $nodes $_) -match $Pattern } | Select-Object -First 1
    }
    $attach = & $byLabel '^(Attach|Close attach menu)'
    if (-not $attach -and $row.Count -gt 0) { $attach = @($row | Sort-Object X1)[0] }
    $send = & $byLabel '(Send message|Queue message)'
    $stopRun = & $byLabel 'Stop run'
    return [pscustomobject]@{
        Nodes   = $nodes
        Field   = $field
        Row     = $row
        Attach  = $attach
        Send    = $send
        StopRun = $stopRun
        Primary = $(if ($stopRun) { $stopRun } elseif ($send) { $send } else { $null })
        Running = (($null -ne $stopRun) -or ($null -ne $send -and (Get-ControlLabel $nodes $send) -match 'Queue message'))
    }
}

function Approve-Dialog($Nodes) {
    $allow = @($Nodes | Where-Object { $_.Text -match '^Allow(\s.*)?$' } | Select-Object -First 1)
    if ($allow.Count -eq 0) { return $false }
    Tap-Node $allow[0]
    Start-Sleep -Milliseconds 700
    return $true
}

function Get-RowLabel($Node) {
    # A chooser entry is one row; its first line is the source name, any second
    # line is a subtitle. `text` and `content-desc` arrive already merged.
    if (-not $Node.Text) { return '' }
    return (($Node.Text -split "`n")[0]).Trim()
}

function Test-Overlaps([object[]]$Boxes, $Node) {
    # Adjacent rows share an edge (row A ends exactly where row B starts), so a
    # plain interval test merges the whole chooser into one row. Require real
    # overlap: more than a fifth of the shorter box.
    $nodeH = $Node.Y2 - $Node.Y1
    foreach ($b in $Boxes) {
        $boxH = $b.Y2 - $b.Y1
        $overlap = [Math]::Min($b.Y2, $Node.Y2) - [Math]::Max($b.Y1, $Node.Y1)
        $smaller = [Math]::Min($boxH, $nodeH)
        if ($smaller -gt 0 -and $overlap -gt ($smaller * 0.2)) { return $true }
    }
    return $false
}

function Measure-ChooserRows([object[]]$Nodes, [object[]]$SourceRows) {
    # "Exactly three" also means no fourth source row. Chooser rows are uniform:
    # the smallest gap between two matched rows is the row pitch, so the only
    # place another source can sit is one pitch below the last row (or one pitch
    # above the first). A subtitle under the last row is closer than that, and a
    # Cancel button is further away.
    # A merged semantics node can span the whole sheet; only real rows are counted.
    $rows = @($SourceRows | Where-Object { ($_.Y2 - $_.Y1) -lt ($script:ScreenH * 0.2) } | Sort-Object Y1)
    $rowHeight = (@($rows | ForEach-Object { $_.Y2 - $_.Y1 }) | Measure-Object -Maximum).Maximum
    $colX1 = (@($rows | ForEach-Object { $_.X1 }) | Measure-Object -Minimum).Minimum

    $pitch = 0
    for ($i = 1; $i -lt $rows.Count; $i++) {
        $g = $rows[$i].Y1 - $rows[$i - 1].Y1
        if ($g -gt 0 -and ($pitch -eq 0 -or $g -lt $pitch)) { $pitch = $g }
    }
    if ($pitch -le 0) { $pitch = [int]($rowHeight * 2) }
    if ($pitch -lt (Dp 40)) { $pitch = (Dp 40) }

    $lastY = $rows[$rows.Count - 1].Y1
    $firstY = $rows[0].Y1
    $belowLo = $lastY + [int]($pitch * 0.8)
    $belowHi = $lastY + [int]($pitch * 1.6)
    $aboveLo = $firstY - [int]($pitch * 1.6)
    $aboveHi = $firstY - [int]($pitch * 0.8)

    $extras = @()
    foreach ($n in $Nodes) {
        if (-not $n.Text) { continue }
        if ([Math]::Abs($n.X1 - $colX1) -gt (Dp 24)) { continue }
        $cy = ($n.Y1 + $n.Y2) / 2
        $inExtraBand = (($cy -ge $belowLo -and $cy -le $belowHi) -or ($cy -ge $aboveLo -and $cy -le $aboveHi))
        if (-not $inExtraBand) { continue }
        $label = Get-RowLabel $n
        if ($label) { $extras += $label }
    }

    # The matched labels must also sit on separate rows, not on one row that
    # happens to carry all three names.
    $rowCount = 0
    $current = @()
    foreach ($n in $rows) {
        if ($current.Count -gt 0 -and (Test-Overlaps $current $n)) {
            $current += $n
        } else {
            $rowCount++
            $current = @($n)
        }
    }
    return [pscustomobject]@{ RowCount = $rowCount; Extras = @($extras | Select-Object -Unique) }
}

# ------------------------------------------------------------- AttachPicker ---
$script:Area = 'AttachPicker'
$script:Notes = @()
$script:Ok = $true

function Note([string]$Message) { $script:Notes += $Message }
function Assert-That([bool]$Condition, [string]$WhenTrue, [string]$WhenFalse) {
    if ($Condition) { Note $WhenTrue } else { $script:Ok = $false; Note $WhenFalse }
}

$sourcePattern = '^(Camera|Photos|Files|Location)$'

# Reach an idle composer: a run left live by an earlier case owns the trailing
# controls and can eat the tap on "+".
$state = $null
for ($attempt = 0; $attempt -lt 6; $attempt++) {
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
        # A raised keyboard can cover the chooser once it opens.
        Adb 'input keyevent 4' | Out-Null
        Start-Sleep -Milliseconds 600
        continue
    }
    break
}
if (-not $state -or -not $state.Field) { Fail 'no composer text field in the dump' 2 }

$attach = $state.Attach
if (-not $attach) { Fail 'no control at all in the composer row, so "+" cannot be located' 2 }

$attachX1Dp = [int]($attach.X1 / $script:Density)
$attachWdDp = [int](($attach.X2 - $attach.X1) / $script:Density)
Assert-That ($attach.X1 -le (Dp 32)) `
    "+ is the leftmost composer control and hugs the leading edge (x1=${attachX1Dp}dp, w=${attachWdDp}dp)" `
    "+ is not at the leading edge: leftmost control starts at ${attachX1Dp}dp from the screen edge"

# Tap "+" and wait for the chooser. The row can settle a beat after the reset, so
# re-read fresh bounds and re-tap while no part of the chooser is on screen; a
# half-rendered chooser is never re-tapped, so nothing can be picked by accident.
$chooser = $null
$sourceRows = @()
for ($tap = 0; $tap -lt 3 -and -not $chooser; $tap++) {
    $state = Read-Composer
    if (-not $state.Field) { Start-Sleep -Milliseconds 700; continue }
    $partlyOpen = @($state.Nodes | Where-Object { (Get-RowLabel $_) -match $sourcePattern })
    if ($partlyOpen.Count -eq 0) {
        $attachNow = $state.Attach
        if (-not $attachNow) { break }
        Tap-Node $attachNow
    }
    $deadline = (Get-Date).AddSeconds(7)
    while ((Get-Date) -lt $deadline) {
        Start-Sleep -Milliseconds 700
        $nodes = @(Get-Dump)
        $rows = @($nodes | Where-Object { (Get-RowLabel $_) -match $sourcePattern })
        if ($rows.Count -ge 3) {
            $chooser = $nodes
            $sourceRows = $rows
            break
        }
    }
}

if (-not $chooser) {
    $visible = @($state.Nodes | Where-Object { $_.Text } | Sort-Object Y1 | ForEach-Object { Get-RowLabel $_ } |
        Where-Object { $_ } | Select-Object -Unique -First 8)
    $offered = if ($visible.Count -gt 0) { $visible -join ' | ' } else { 'nothing readable' }
    # Leave whatever opened behind, then report.
    Adb 'input keyevent 4' | Out-Null
    Start-Sleep -Milliseconds 600
    Fail ("tapping + never opened a chooser offering Camera/Photos/Files/Location (screen offered: $offered)") 1
}

$labels = @($sourceRows | ForEach-Object { Get-RowLabel $_ } | Select-Object -Unique)
$asSet = ($labels | Sort-Object) -join ','
Assert-That ($labels.Count -eq 4 -and $asSet -eq 'Camera,Files,Location,Photos') `
    ("the chooser offers exactly four sources: " + (($labels | Sort-Object) -join ', ')) `
    ("the chooser offered " + $labels.Count + " of the required sources: " + (($labels | Sort-Object) -join ', '))

# "Exactly three" also means no fourth source row; see Measure-ChooserRows.
$measured = Measure-ChooserRows $chooser $sourceRows
Assert-That ($measured.RowCount -eq 4 -and $measured.Extras.Count -eq 0) `
    'the chooser lists exactly four rows and no fifth source' `
    ("the chooser shows " + $measured.RowCount + " source row(s)" +
     $(if ($measured.Extras.Count -gt 0) { ', including ' + ($measured.Extras -join ', ') } else { '' }))

# Nothing is picked: BACK closes the chooser and the chat comes back.
Adb 'input keyevent 4' | Out-Null
Start-Sleep -Milliseconds 900
$after = Read-Composer
Assert-That ($null -ne $after.Field) `
    'BACK dismissed the chooser and the chat composer is visible again' `
    'BACK did not return to the chat: no composer field in the dump afterwards'

if ($script:Ok) { Pass ($script:Notes -join '; ') }
Fail ($script:Notes -join '; ') 1
