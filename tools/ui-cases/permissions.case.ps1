# PowerShell 5.1+ | tools/ui-cases/permissions.case.ps1 | Windows host driving an Android device over adb
#
# Area: Permissions (TODO 8 permission modes).
#
# Assertions, from the spec only:
#   A. The composer overflow menu offers "Permissions: <mode>".
#   B. Choosing it opens a picker with Manual / Auto / Unrestricted, and each
#      option carries a one-line explanation.
#   C. Selecting Auto persists: reopening the menu reads "Permissions: Auto".
#   D. Switching back to Manual persists as well, and the app is left in Manual.
#
# The overflow control is discovered from the dump (icon buttons carry no stable
# id here), never from hardcoded coordinates: small clickable nodes in the app
# bar and in the composer band are tapped one at a time until the menu with a
# "Permissions:" row appears. Bounds are re-derived on every tap.
#
#   powershell -File .\tools\ui-cases\permissions.case.ps1 -Serial 192.168.7.16:39343

param(
    [string]$Adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe",
    [string]$Serial = ""
)

$ErrorActionPreference = 'Continue'

try { Add-Type -AssemblyName System.Web -ErrorAction Stop } catch { }

if (-not (Test-Path $Adb)) { $Adb = 'adb' }

$script:S = @()
if ($Serial) { $script:S = @('-s', $Serial) }

$script:Area = 'Permissions'
$script:Trigger = $null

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

# One dump, parsed once. Nodes carry Text, Desc, Class, Clickable, Scrollable.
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
                Text       = $t
                Desc       = $dsc
                Label      = ("$t $dsc").Trim()
                Class      = $cls
                Clickable  = ($click -eq 'true')
                Scrollable = ($scroll -eq 'true')
                X1         = $x1
                Y1         = $y1
                X2         = $x2
                Y2         = $y2
                CenterX    = [int](($x1 + $x2) / 2)
                CenterY    = [int](($y1 + $y2) / 2)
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

# The chat composer: one wide, short EditText low on the screen, with a
# controls row underneath: + | permission | model | spacer | mic | primary.
# The primary control is ONE stateful button ("Send message" idle,
# "Queue message"/"Stop run" during a run), so controls are found by label.
function Get-ControlLabel([object[]]$Nodes, $Box) {
    $labels = @($Nodes | Where-Object {
            $_.Text -and
            $_.X1 -ge ($Box.X1 - 1) -and $_.Y1 -ge ($Box.Y1 - 1) -and
            $_.X2 -le ($Box.X2 + 1) -and $_.Y2 -le ($Box.Y2 + 1)
        } | ForEach-Object { $_.Text } | Where-Object { $_ })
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

    # One node per control: identical bounds collapse, keeping the labelled twin.
    $unique = @{}
    $order = @()
    foreach ($n in @($Nodes | Where-Object {
                $_.Y1 -ge ($edit.Y2 - 24) -and $_.Y2 -le ($script:ScreenH + 4) -and
                ($_.Y2 - $_.Y1) -gt 0 -and $_.X2 -gt $_.X1
            } | Sort-Object X1)) {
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
    # A permission sheet left open by an earlier case would swallow every tap:
    # back out of it. Exact title only - the composer chip reads
    # "Permission mode: <mode>".
    for ($i = 0; $i -lt 3; $i++) {
        $sheetTitle = $dump | Where-Object { $_.Text.Trim() -eq 'Permission mode' } | Select-Object -First 1
        if (-not $sheetTitle) { break }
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

# ---------------------------------------------------------------- overflow discovery
#
# Candidates, best first: an icon whose label says so, then a small clickable
# control in the app bar (trailing edge first), then a small clickable control
# inside the composer band that is neither the attach "+" nor the send/stop.
function Get-OverflowCandidates([object[]]$Nodes, $Composer) {
    $out = New-Object System.Collections.Generic.List[object]
    $seen = @{}
    $skip = '(?i)open navigation menu|drawer|send|stop|attach|add|plus|copy|edit|pencil|camera|gallery|files|search'
    $named = '(?i)^\s*(more\s*options|more|overflow|menu|options|actions|show\s+menu|vertical\s+ellipsis)\s*$'
    foreach ($n in $Nodes) {
        if (($n.X2 - $n.X1) -gt (Dp 64) -or ($n.Y2 - $n.Y1) -gt (Dp 64)) { continue }
        if ($n.Label -match $skip) { continue }
        $isNamed = $n.Label -match $named
        if (-not $n.Clickable -and -not $isNamed) { continue }
        $key = "$($n.CenterX):$($n.CenterY)"
        if ($seen.ContainsKey($key)) { continue }

        $score = -1
        if ($isNamed) {
            $score = 0
        } elseif ($n.Y2 -le ($script:ScreenH * 0.18)) {
            $score = 1
        } elseif ($Composer -and $n.Y1 -ge ($Composer.Edit.Y2 - (Dp 8))) {
            $nearAttach = $Composer.Attach -and ([Math]::Abs($n.CenterX - $Composer.Attach.CenterX) -le 40)
            $nearSend = $Composer.Primary -and ([Math]::Abs($n.CenterX - $Composer.Primary.CenterX) -le 40)
            if ($nearAttach -or $nearSend) { continue }
            $score = 2
        }
        if ($score -lt 0) { continue }
        $seen[$key] = $true
        $out.Add([pscustomobject]@{ Node = $n; Score = $score })
    }
    return @($out | Sort-Object Score, @{ Expression = { $_.Node.CenterX }; Descending = $true })
}

function Get-PermissionItem([object[]]$Nodes) {
    if (-not $Nodes) { return $null }
    return ($Nodes | Where-Object {
            $_.Text -match '^Permissions:\s*\w+' -or $_.Desc -match '^Permissions:\s*\w+'
        } | Select-Object -First 1)
}

function Get-PermissionMode($Item) {
    if (-not $Item) { return $null }
    $m = [regex]::Match($Item.Text, '^Permissions:\s*(\w+)')
    if ($m.Success) { return $m.Groups[1].Value }
    $m = [regex]::Match($Item.Desc, '^Permissions:\s*(\w+)')
    if ($m.Success) { return $m.Groups[1].Value }
    return $null
}

# Opens the composer overflow menu and returns the dump that contains the
# "Permissions: <mode>" row, or $null after every candidate was tried.
function Open-PermissionMenu {
    $dump = Get-Dump
    if (Get-KeyboardShown) {
        Adb 'input keyevent 4' | Out-Null
        Start-Sleep -Milliseconds 400
        $dump = Get-Dump
    }
    $item = Get-PermissionItem $dump
    if ($item) { return $dump }

    $composer = Get-Composer $dump
    $cands = @(Get-OverflowCandidates $dump $composer)
    if ($script:Trigger) {
        $cands = @([pscustomobject]@{ Node = $script:Trigger; Score = -2 }) + $cands
    }
    if ($cands.Count -eq 0) { return $null }

    $tried = @{}
    $attempts = 0
    foreach ($cand in $cands) {
        if ($attempts -ge 8) { break }
        $n = $cand.Node
        $key = "$($n.CenterX):$($n.CenterY)"
        if ($tried.ContainsKey($key)) { continue }
        $tried[$key] = $true
        $attempts++

        Tap-Node $n
        Start-Sleep -Milliseconds 850
        $d = Get-Dump
        $item = Get-PermissionItem $d
        if ($item) {
            $script:Trigger = ($d | Where-Object {
                    $_.Clickable -and
                    [Math]::Abs($_.CenterX - $n.CenterX) -le 40 -and
                    [Math]::Abs($_.CenterY - $n.CenterY) -le 40
                } | Select-Object -First 1)
            if (-not $script:Trigger) { $script:Trigger = $n }
            return $d
        }

        # Something else opened (attach chooser, model sheet): close it and go on.
        Adb 'input keyevent 4' | Out-Null
        Start-Sleep -Milliseconds 500
        $dump = Get-Dump
        if (-not (Get-Composer $dump)) {
            Adb 'am start -n com.mobileagent/.MainActivity' | Out-Null
            Start-Sleep -Milliseconds 800
        }
    }
    return $null
}

# Rows of the picker: each mode label plus the one-line explanation next to it
# (inline in the same node, or a sibling text node inside the same tile).
function Get-ModeRows([object[]]$Nodes) {
    $rows = @{}
    foreach ($mode in @('Manual', 'Auto', 'Unrestricted')) {
        $row = $Nodes | Where-Object {
            $_.Text -match "^$mode\b" -or $_.Desc -match "^$mode\b"
        } | Sort-Object Y1 | Select-Object -First 1
        if (-not $row) { continue }

        $inline = ''
        if ($row.Text -match "^$mode\b") {
            $inline = (($row.Text -split "`n") | Select-Object -Skip 1) -join ' '
        }
        if ($inline.Trim().Length -lt 10 -and $row.Desc) {
            $inline = (($row.Desc -split "`n") | Select-Object -Skip 1) -join ' '
        }
        $explain = $inline.Trim()

        if ($explain.Length -lt 10) {
            $sibling = $Nodes | Where-Object {
                $_ -ne $row -and
                $_.Y1 -ge ($row.Y1 - (Dp 6)) -and
                $_.Y2 -le ($row.Y2 + (Dp 48)) -and
                $_.Text.Trim().Length -ge 10 -and
                $_.Text -notmatch '^(Manual|Auto|Unrestricted)\b' -and
                $_.Text -notmatch '^Permissions'
            } | Sort-Object Y1 | Select-Object -First 1
            if ($sibling) { $explain = $sibling.Text.Trim() }
        }

        $rows[$mode] = [pscustomobject]@{ Node = $row; Explain = $explain }
    }
    return $rows
}

function Read-Picker {
    # Retries: the sheet animates in, and the first dump can land mid-animation.
    for ($i = 0; $i -lt 4; $i++) {
        $d = Get-Dump
        $rows = Get-ModeRows $d
        if ($rows.Count -ge 3) { return [pscustomobject]@{ Dump = $d; Rows = $rows } }
        Start-Sleep -Milliseconds 700
    }
    return $null
}

function Close-Overlays {
    for ($i = 0; $i -lt 2; $i++) {
        $d = Get-Dump
        if (-not $d -or $d.Count -eq 0) { return }
        $rows = Get-ModeRows $d
        $item = Get-PermissionItem $d
        if ($rows.Count -lt 3 -and -not $item) { return }
        Adb 'input keyevent 4' | Out-Null
        Start-Sleep -Milliseconds 500
    }
}

# ------------------------------------------------------------------- the case
Pick-Device
Read-Screen

$dump = Start-Chat
$composer = Get-Composer $dump
if (-not $composer) {
    Fail 'chat composer not found; the composer overflow menu cannot be reached' 2
}

$problems = New-Object System.Collections.Generic.List[string]
$notes = New-Object System.Collections.Generic.List[string]

# -- A: the overflow menu carries the permission mode.
$menuDump = Open-PermissionMenu
if (-not $menuDump) {
    $labels = @()
    $seen = Get-Dump
    if ($seen) {
        $labels = @($seen | Where-Object { $_.Clickable -and $_.Label -ne '' } |
            ForEach-Object { $_.Label } | Select-Object -Unique -First 12)
    }
    Fail ("the composer overflow menu did not open: no 'Permissions:' row appeared after tapping every small clickable control in the app bar and composer row (clickable labels seen: " +
        $(if ($labels.Count) { $labels -join ' | ' } else { 'none' }) + ')') 1
}
$item = Get-PermissionItem $menuDump
if (-not $item) { Fail 'the overflow menu opened but the Permissions row vanished from the tree' 1 }
$mode0 = Get-PermissionMode $item
$notes.Add("overflow menu reads '$($item.Text.Trim())'")
if (-not $mode0 -or $mode0 -notmatch '^(Manual|Auto|Unrestricted)$') {
    $problems.Add("the overflow menu does not name a permission mode ('$($item.Text.Trim())')")
}

# -- B: the picker offers the three modes, each with an explanation.
Tap-Node $item
$picker = Read-Picker
if (-not $picker) {
    $d = Get-Dump
    $seen = @($d | Where-Object { $_.Text.Trim() -ne '' } | ForEach-Object { $_.Text.Trim() } | Select-Object -Unique -First 12)
    $problems.Add("tapping 'Permissions:' did not open a picker with Manual / Auto / Unrestricted (text seen: " +
        $(if ($seen.Count) { $seen -join ' | ' } else { 'none' }) + ')')
} else {
    $rows = $picker.Rows
    $missing = @()
    $noExplain = @()
    foreach ($mode in @('Manual', 'Auto', 'Unrestricted')) {
        if (-not $rows.ContainsKey($mode)) { $missing += $mode; continue }
        if ($rows[$mode].Explain.Length -lt 10) { $noExplain += $mode }
    }
    if ($missing.Count -gt 0) {
        $problems.Add("the permission picker does not offer: $($missing -join ', ')")
    }
    if ($noExplain.Count -gt 0) {
        $problems.Add("these permission options have no one-line explanation: $($noExplain -join ', ')")
    }
    if ($missing.Count -eq 0 -and $noExplain.Count -eq 0) {
        $notes.Add('picker offers Manual / Auto / Unrestricted, each with an explanation')
    }
}

# -- C: Auto persists across a reopen of the menu.
if ($picker -and $picker.Rows.ContainsKey('Auto')) {
    Tap-Node $picker.Rows['Auto'].Node
    Start-Sleep -Milliseconds 1000
    Close-Overlays
    $menuDump = Open-PermissionMenu
    if (-not $menuDump) {
        $problems.Add('the overflow menu could not be reopened after choosing Auto')
    } else {
        $item = Get-PermissionItem $menuDump
        $mode = Get-PermissionMode $item
        $shown = if ($item) { $item.Text.Trim() } else { 'no Permissions row' }
        if ($mode -eq 'Auto') {
            $notes.Add("Auto persisted (menu reads '$shown')")
        } else {
            $problems.Add("Auto did not persist: the menu reads '$shown' instead of 'Permissions: Auto'")
        }
    }
}

# -- D: Manual persists too, and the app is left in Manual.
$menuDump = Open-PermissionMenu
$item = Get-PermissionItem $menuDump
if (-not $item) {
    $problems.Add('the overflow menu could not be opened to switch back to Manual')
} else {
    Tap-Node $item
    $picker2 = Read-Picker
    if (-not $picker2 -or -not $picker2.Rows.ContainsKey('Manual')) {
        $problems.Add('the permission picker did not reopen to switch back to Manual')
    } else {
        Tap-Node $picker2.Rows['Manual'].Node
        Start-Sleep -Milliseconds 1000
        Close-Overlays
        $menuDump = Open-PermissionMenu
        $item = Get-PermissionItem $menuDump
        if (-not $item) {
            $problems.Add('the overflow menu could not be reopened after choosing Manual')
        } else {
            $mode = Get-PermissionMode $item
            if ($mode -eq 'Manual') {
                $notes.Add("Manual persisted (menu reads '$($item.Text.Trim())'), left in Manual")
            } else {
                $problems.Add("Manual did not persist: the menu reads '$($item.Text.Trim())' instead of 'Permissions: Manual'")
            }
        }
    }
}

# Leave the app on the chat screen with no menu open.
Close-Overlays
if (-not (Get-Composer (Get-Dump))) {
    Adb 'input keyevent 4' | Out-Null
    Start-Sleep -Milliseconds 400
    Adb 'am start -n com.mobileagent/.MainActivity' | Out-Null
    Start-Sleep -Milliseconds 800
}

if ($problems.Count -gt 0) {
    $summary = (($problems | ForEach-Object { $_.Trim() }) -join ' | ')
    $detail = ($notes | ForEach-Object { $_.Trim() }) -join '; '
    Fail "$summary (observed: $detail)" 1
}

Pass (($notes | ForEach-Object { $_.Trim() }) -join '; ')
