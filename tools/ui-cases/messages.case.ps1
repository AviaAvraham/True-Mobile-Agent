# PowerShell 5.1+ | tools/ui-cases/messages.case.ps1 | Android device over adb
#
# Area: MessageActions
# Spec under test (black box, no app source consulted):
#   * every completed message carries a header row: copy at the right end, pencil
#     exactly one icon to its left, at the TOP of the message block
#   * copy puts the message text on the clipboard and shows a short "Copied" snack bar
#   * the pencil on a USER message opens the composer prefilled with that text plus an
#     "editing an earlier message" hint
#   * the pencil on an ASSISTANT reply prefills the composer with the reply text and
#     marks nothing as edited
#
# Locator (device-verified shape, no labels assumed): a header is a cluster of
# icon-sized (14-22dp) clickable nodes sharing a Y centre (within 6dp); the right-most
# member is copy, the member one step left is pencil with a gap of at most 48dp. Each
# cluster belongs to the nearest message row below it. Headers may sit outside the
# bubble; nothing here depends on text or content-desc. "Copy is the right-hand icon"
# is proven by behaviour: the right icon copies, the left icon prefills.
#
#   powershell -File .\tools\ui-cases\messages.case.ps1 -Serial 192.168.7.16:39343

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

# One dump, parsed once. Nodes carry Text, Clickable and bounds as ints.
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
            $x1 = [int]$Matches[1]
            $y1 = [int]$Matches[2]
            $x2 = [int]$Matches[3]
            $y2 = [int]$Matches[4]
            $clk = ($node -match 'clickable="true"')
            $nodes.Add([pscustomobject]@{
                Text      = ([System.Web.HttpUtility]::HtmlDecode($text + $desc)).Trim()
                Clickable = $clk
                X1        = $x1
                Y1        = $y1
                X2        = $x2
                Y2        = $y2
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
    Adb 'am start -n com.mobileagent/.MainActivity' | Out-Null
    Start-Sleep -Milliseconds 900
    Adb 'input keyevent 4' | Out-Null
    Start-Sleep -Milliseconds 400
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

# The composer is the bottom-most control that spans most of the width.
function Get-Composer([object[]]$Nodes) {
    $c = @($Nodes | Where-Object {
        $_.Text -eq 'Ask anything about this phone' -or
        ($_.Y1 -gt ($script:ScreenH * 0.70) -and ($_.X2 - $_.X1) -gt ($script:ScreenW * 0.4))
    })
    return ($c | Sort-Object Y1 -Descending | Select-Object -First 1)
}

function Norm([string]$Value) {
    if (-not $Value) { return '' }
    return (($Value -replace '\s+', ' ').Trim())
}

# Polls until the pattern shows up; returns the matching dump.
function Wait-Text([string]$Pattern, [int]$Seconds = 50) {
    $deadline = (Get-Date).AddSeconds($Seconds)
    $nodes = @()
    while ((Get-Date) -lt $deadline) {
        $nodes = Get-Dump
        if (Find-Text $nodes $Pattern) { return $nodes }
        Start-Sleep -Milliseconds 700
    }
    return $nodes
}

# --------------------------------------------------------- header locator ----

$script:Area = 'MessageActions'
$script:SnackPat = '(?i)\bcopied\b'
$script:HintPat = '(?i)editing\s+(an\s+)?earlier'

function Test-IconSize($Node) {
    $min = Dp 14
    $max = Dp 22
    $w = $Node.X2 - $Node.X1
    $h = $Node.Y2 - $Node.Y1
    return ($w -ge $min -and $w -le $max -and $h -ge $min -and $h -le $max)
}

function Get-IconNodes([object[]]$Nodes) {
    return @($Nodes | Where-Object { $_.Clickable -and (Test-IconSize $_) })
}

# Clusters of icon-sized clickable nodes sharing a Y centre, at least two per cluster;
# right-most is copy, the next one left is the pencil one icon away.
function Get-HeaderGroups([object[]]$Nodes, $Composer) {
    $limit = $script:ScreenH
    if ($Composer) { $limit = $Composer.Y1 - (Dp 4) }
    $icons = @(Get-IconNodes $Nodes |
        Where-Object { $_.Y2 -le $limit } |
        Sort-Object { ($_.Y1 + $_.Y2) / 2 })

    $clusters = @()
    foreach ($i in $icons) {
        $cy = ($i.Y1 + $i.Y2) / 2
        $placed = $false
        foreach ($c in $clusters) {
            if ([Math]::Abs($c.Centre - $cy) -le (Dp 6)) {
                $c.Members += $i
                $mean = ($c.Members | ForEach-Object { ($_.Y1 + $_.Y2) / 2 } | Measure-Object -Average).Average
                $c.Centre = $mean
                $placed = $true
                break
            }
        }
        if (-not $placed) { $clusters += [pscustomobject]@{ Centre = $cy; Members = @($i) } }
    }

    $groups = @()
    foreach ($c in $clusters) {
        if ($c.Members.Count -lt 2) { continue }
        $ordered = @($c.Members | Sort-Object X2 -Descending)
        $copy = $ordered[0]
        $pencil = $null
        for ($k = 1; $k -lt $ordered.Count; $k++) {
            $m = $ordered[$k]
            if ($m.X2 -gt ($copy.X1 + (Dp 4))) { continue }
            $gap = $copy.X1 - $m.X2
            if ($gap -ge 0 -and $gap -le (Dp 48)) { $pencil = $m; break }
        }
        if (-not $pencil) { continue }
        $groups += [pscustomobject]@{
            Copy   = $copy
            Edit   = $pencil
            Mid    = $c.Centre
            Centre = $c.Centre
        }
    }
    return @($groups | Sort-Object Mid)
}

# Message rows: text blocks above the composer, adjacent lines merged into one block so
# a wrapped bubble counts once. Headers themselves carry no text, so they are not rows.
function Get-Rows([object[]]$Nodes, $Composer) {
    $limit = $script:ScreenH
    if ($Composer) { $limit = $Composer.Y1 - (Dp 4) }
    $raw = @($Nodes | Where-Object {
        $_.Text -and
        $_.Text -ne 'Ask anything about this phone' -and
        $_.Y2 -le $limit -and
        ($_.X2 - $_.X1) -ge (Dp 24) -and
        -not (Test-IconSize $_)
    } | Sort-Object Y1)

    $rows = @()
    foreach ($r in $raw) {
        if ($rows.Count -gt 0 -and $r.Y1 -le ($rows[$rows.Count - 1].Y2 + (Dp 16))) {
            $last = $rows[$rows.Count - 1]
            $last.Y2 = [Math]::Max($last.Y2, $r.Y2)
            $last.X1 = [Math]::Min($last.X1, $r.X1)
            $last.X2 = [Math]::Max($last.X2, $r.X2)
            $last.Text = (($last.Text + ' ' + $r.Text).Trim())
        } else {
            $rows += [pscustomobject]@{
                Text = $r.Text
                X1   = $r.X1
                Y1   = $r.Y1
                X2   = $r.X2
                Y2   = $r.Y2
            }
        }
    }
    return @($rows)
}

function Find-Row([object[]]$Rows, [string]$Pattern) {
    return (@($Rows | Where-Object { $_.Text -match $Pattern }) | Sort-Object Y1 -Descending | Select-Object -First 1)
}

# Each header group belongs to the nearest row below it (smallest positive distance).
function Get-RowMap([object[]]$Rows, [object[]]$Groups) {
    $map = @{}
    foreach ($g in $Groups) {
        $best = -1
        $bestD = [double]::MaxValue
        for ($i = 0; $i -lt $Rows.Count; $i++) {
            if ($Rows[$i].Y1 -le $g.Mid) { continue }
            $d = $Rows[$i].Y1 - $g.Mid
            if ($d -lt $bestD) { $bestD = $d; $best = $i }
        }
        if ($best -ge 0) { $map[$best] = $g }
    }
    return $map
}

function Read-Scene {
    $nodes = Get-Dump
    $composer = Get-Composer $nodes
    if (-not $composer) { Fail 'composer not found' 2 }
    $rows = @(Get-Rows $nodes $composer)
    $groups = @(Get-HeaderGroups $nodes $composer)
    $map = Get-RowMap $rows $groups
    $user = Find-Row $rows 'Add 19 and'
    $bot = Find-Row $rows '\b42\b'
    $userGroup = $null
    $botGroup = $null
    if ($user) { $userGroup = $map[$rows.IndexOf($user)] }
    if ($bot) { $botGroup = $map[$rows.IndexOf($bot)] }
    return [pscustomobject]@{
        Nodes     = $nodes
        Composer  = $composer
        Rows      = $rows
        Groups    = $groups
        Map       = $map
        UserRow   = $user
        BotRow    = $bot
        UserGroup = $userGroup
        BotGroup  = $botGroup
    }
}

function Scroll-Older {
    $x = [int]($script:ScreenW / 2)
    Adb ("input swipe {0} {1} {0} {2} 300" -f $x, [int]($script:ScreenH * 0.34), [int]($script:ScreenH * 0.66)) | Out-Null
    Start-Sleep -Milliseconds 700
}

function Scroll-Newer {
    $x = [int]($script:ScreenW / 2)
    Adb ("input swipe {0} {1} {0} {2} 300" -f $x, [int]($script:ScreenH * 0.66), [int]($script:ScreenH * 0.34)) | Out-Null
    Start-Sleep -Milliseconds 700
}

# Clipboard is read from the host when the shell supports it; otherwise the app is
# asked to paste it back into its own composer, which is the same proof by other means.
function Get-ClipboardText {
    foreach ($cmd in @('cmd clipboard get-text', 'cmd clipboard get')) {
        $out = ((Adb $cmd) -replace "`r", '').Trim()
        if ($out -and $out -notmatch '(?i)unknown command|not found|usage:|error|exception|cannot') {
            return $out
        }
    }
    return $null
}

function Paste-Clipboard {
    Clear-Composer
    $nodes = Get-Dump
    $box = Get-Composer $nodes
    if (-not $box) { return $null }
    $x = [int](($box.X1 + $box.X2) / 2)
    $y = [int](($box.Y1 + $box.Y2) / 2)
    Adb "input swipe $x $y $x $y 800" | Out-Null
    Start-Sleep -Milliseconds 800
    $menu = Get-Dump
    $paste = @($menu | Where-Object { $_.Text -match '(?i)^paste' }) | Select-Object -First 1
    if (-not $paste) { return $null }
    Tap-Node $paste
    Start-Sleep -Milliseconds 600
    $box = Get-Composer (Get-Dump)
    if (-not $box) { return $null }
    return $box.Text
}

function Assert-Copy([string]$Label, $Group, [string]$Expected) {
    $snack = $null
    for ($attempt = 1; $attempt -le 2 -and -not $snack; $attempt++) {
        Tap-Node $Group.Copy
        $after = Get-Dump
        $snack = @($after | Where-Object { $_.Text -match $script:SnackPat }) | Select-Object -First 1
    }
    if (-not $snack) { Fail "$Label - no 'Copied' snack bar appeared after tapping copy" }

    $clip = Get-ClipboardText
    if (-not $clip) { $clip = Paste-Clipboard }
    if (-not $clip) { Fail "$Label - could not read the clipboard from the host or through paste" }
    if ((Norm $clip) -ne (Norm $Expected)) {
        Fail "$Label - clipboard holds '$((Norm $clip))' instead of '$((Norm $Expected))'"
    }
}

function Assert-Pencil([string]$Label, $Group, [string]$Needle, [bool]$ExpectHint) {
    Clear-Composer
    Tap-Node $Group.Edit
    Start-Sleep -Milliseconds 500
    $d = Get-Dump
    $box = Get-Composer $d
    if (-not $box) { Fail "$Label - composer not found after tapping the pencil" 2 }
    if ((Norm $box.Text) -notmatch [regex]::Escape($Needle)) {
        Fail "$Label - pencil prefilled '$($box.Text)' instead of the message text"
    }
    $hint = @(Find-Text $d $script:HintPat)
    if ($ExpectHint -and $hint.Count -eq 0) {
        Fail "$Label - the composer did not show the 'editing an earlier message' hint"
    }
    if (-not $ExpectHint -and $hint.Count -gt 0) {
        Fail "$Label - the reply pencil raised the 'editing an earlier message' hint"
    }
    if (-not $ExpectHint -and @(Find-Text $d '(?i)\bedited\b').Count -gt 0) {
        Fail "$Label - the reply pencil marked a message as edited"
    }
}

# --------------------------------------------------------------- assertions ----

Pick-Device
Read-Screen
Start-Chat

$prompt = 'Add 19 and 23. Reply with only the number and nothing else.'
Send-Prompt $prompt

$nodes = Wait-Text '\b42\b' 50
if (-not (Find-Text $nodes '\b42\b')) { Fail 'no assistant reply containing "42" within 50 s' 2 }

# The transcript may hold older messages: walk back in history until both the prompt
# and its reply show a header row, then assert on that visible window.
$scene = Read-Scene
for ($i = 1; $i -le 3 -and -not ($scene.UserGroup -and $scene.BotGroup); $i++) {
    Scroll-Older
    $scene = Read-Scene
}
if (-not $scene.BotGroup) {
    Scroll-Newer
    $scene = Read-Scene
}

if ($scene.Groups.Count -eq 0) {
    Fail 'no copy+pencil header row is visible in the transcript'
}
if (-not $scene.BotRow) { Fail 'the assistant reply "42" never came into view' 2 }
if (-not $scene.BotGroup) { Fail 'the assistant reply has no copy+pencil header row' }
if (-not $scene.UserRow) { Fail 'the user message never came into view' 2 }
if (-not $scene.UserGroup) { Fail 'the user message has no copy+pencil header row' }

# Every visible message row that has a header row above it must own one.
$missing = @()
for ($i = 0; $i -lt $scene.Rows.Count; $i++) {
    $above = @($scene.Groups | Where-Object { $_.Mid -lt $scene.Rows[$i].Y1 })
    if ($above.Count -eq 0) { continue }
    if (-not $scene.Map.ContainsKey($i)) { $missing += $scene.Rows[$i] }
}
if ($missing.Count -gt 0) {
    $names = ($missing | ForEach-Object { "'" + $_.Text.Substring(0, [Math]::Min(28, $_.Text.Length)) + "'" }) -join ', '
    Fail "message rows without a copy+pencil header: $names"
}

# Copy is the right-hand icon of the pair; the tap semantics prove the order below.

# --- the reply: copy loads "42", the pencil prefills it and edits nothing
Assert-Copy 'reply copy' $scene.BotGroup '42'
Assert-Pencil 'reply pencil' $scene.BotGroup '42' $false

# --- the user message: copy loads the prompt, the pencil opens an edit with a hint
Assert-Copy 'user message copy' $scene.UserGroup $prompt
Assert-Pencil 'user message pencil' $scene.UserGroup 'Add 19 and 23' $true

Adb 'input keyevent 4' | Out-Null
Start-Sleep -Milliseconds 300
Clear-Composer

$elapsed = [int]((Get-Date) - $script:Started).TotalSeconds
Pass "every visible message has a copy+pencil header, clipboard holds the text, reply pencil prefills only, user pencil edits (${elapsed}s)"
