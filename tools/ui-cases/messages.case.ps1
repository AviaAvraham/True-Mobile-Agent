# PowerShell 5.1+ | tools/ui-cases/messages.case.ps1 | Android device over adb
#
# Area: MessageActions
# Spec under test (black box, no app source consulted):
#   * a USER message carries an action row under its bubble, aligned to the
#     trailing edge: pencil on the left, copy on the right
#   * copy puts the message text on the clipboard and shows a short "Copied" snack bar
#   * the pencil on a USER message opens the composer prefilled with that text plus an
#     "editing an earlier message" hint
#   * an ASSISTANT reply carries no pencil (only the copy action it shows, if any)
#
# Locator (device-verified shape, no labels assumed): an action is a small
# clickable node (~24-44dp) in a cluster sharing a Y centre (within 6dp), sitting
# under the message it belongs to; the right-most member is copy, the member one
# step left is pencil with a gap of at most 48dp. Nothing here depends on text
# or content-desc of the icons. "Copy is the right-hand icon" is proven by
# behaviour: the right icon copies, the left icon prefills.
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
        if ($node -match 'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"') {
            $x1 = [int]$Matches[1]
            $y1 = [int]$Matches[2]
            $x2 = [int]$Matches[3]
            $y2 = [int]$Matches[4]
            $clk = ($node -match 'clickable="true"')
            $cls = ''
            if ($node -match 'class="([^"]*)"') { $cls = $Matches[1] }
            $nodes.Add([pscustomobject]@{
                Class     = $cls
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
    # Exact sheet markers only - never a bare "Permission mode" substring, and
    # never an unconditional BACK (on the chat screen that leaves the app).
    for ($i = 0; $i -lt 3; $i++) {
        $nodes = Get-Dump
        $sheet = @($nodes | Where-Object {
                $t = $_.Text.Trim()
                ($t -eq 'Permission mode') -or ($t -match '^Free( \(\d+\))?$') -or
                ($t -match '^Search models') -or ($t -eq 'Camera') -or
                ($t -eq 'Photos') -or ($t -eq 'Location')
            })
        if ($sheet.Count -eq 0) { break }
        Adb 'input keyevent 4' | Out-Null
        Start-Sleep -Milliseconds 400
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
    # The send tap is only meaningful if the text really reached the field; a
    # silent miss would otherwise show up much later as a missing reply.
    $typed = (Get-Dump) | Where-Object {
        $_.Class -eq 'android.widget.EditText' -and
        ($_.X2 - $_.X1) -gt ($script:ScreenW * 0.4) -and $_.Y2 -gt ($script:ScreenH * 0.45)
    } | Sort-Object Y2 -Descending | Select-Object -First 1
    $needle = ($Prompt -split ' ')[0]
    if (-not $typed -or $typed.Text -notmatch [regex]::Escape($needle)) {
        Fail "typed text did not reach the composer (field: '$(if ($typed) { $typed.Text } else { 'not found' })')" 2
    }
    # Tap the primary control until the field actually empties. The composer row
    # is the band under the field; the transcript's own icon buttons sit above
    # it, so the band is what keeps the tap off them.
    for ($try = 0; $try -lt 3; $try++) {
        $nodes = Get-Dump
        $field = $nodes | Where-Object {
            $_.Class -eq 'android.widget.EditText' -and
            ($_.X2 - $_.X1) -gt ($script:ScreenW * 0.4) -and $_.Y2 -gt ($script:ScreenH * 0.45)
        } | Sort-Object Y2 -Descending | Select-Object -First 1
        if (-not $field) { Fail 'composer field vanished before sending' 2 }
        $send = $nodes | Where-Object {
            $_.Y1 -ge ($field.Y2 - 24) -and
            ($_.X2 - $_.X1) -lt (Dp 70) -and ($_.X2 - $_.X1) -gt (Dp 28)
        } | Sort-Object X2 -Descending | Select-Object -First 1
        if (-not $send) { Fail 'send control not found' 2 }
        Tap-Node $send
        Start-Sleep -Milliseconds 500
        $after = (Get-Dump) | Where-Object {
            $_.Class -eq 'android.widget.EditText' -and
            ($_.X2 - $_.X1) -gt ($script:ScreenW * 0.4) -and $_.Y2 -gt ($script:ScreenH * 0.45)
        } | Sort-Object Y2 -Descending | Select-Object -First 1
        if (-not $after -or $after.Text.Trim() -eq '') { return }
    }
    Fail 'the send control was tapped three times but the composer kept the text' 1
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
    # Action icons are small clickable views at the trailing edge of a message
    # (measured 34dp on the Poco), not 14dp glyph nodes.
    $min = Dp 24
    $max = Dp 44
    $w = $Node.X2 - $Node.X1
    $h = $Node.Y2 - $Node.Y1
    return ($w -ge $min -and $w -le $max -and $h -ge $min -and $h -le $max)
}

function Get-IconNodes([object[]]$Nodes) {
    return @($Nodes | Where-Object { $_.Clickable -and (Test-IconSize $_) })
}

# Clusters of small clickable nodes sharing a Y centre. The right-most member is
# copy; a member one icon to its left (gap under 48dp) is the pencil, which only
# user messages carry.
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
        $ordered = @($c.Members | Sort-Object X2 -Descending)
        $copy = $ordered[0]
        $pencil = $null
        for ($k = 1; $k -lt $ordered.Count; $k++) {
            $m = $ordered[$k]
            if ($m.X2 -gt ($copy.X1 + (Dp 4))) { continue }
            $gap = $copy.X1 - $m.X2
            if ($gap -ge 0 -and $gap -le (Dp 48)) { $pencil = $m; break }
        }
        $groups += [pscustomobject]@{
            Copy   = $copy
            Edit   = $pencil
            Mid    = $c.Centre
            Centre = $c.Centre
        }
    }
    return @($groups | Sort-Object Mid)
}

# Message rows: text blocks above the composer, one per message. Flutter already
# merges a bubble's wrapped lines into one semantics node, so no merging is done
# here - merging adjacent blocks would glue two consecutive messages together
# and mis-assign the action row between them.
function Get-Rows([object[]]$Nodes, $Composer) {
    $limit = $script:ScreenH
    if ($Composer) { $limit = $Composer.Y1 - (Dp 4) }
    return @($Nodes | Where-Object {
        $_.Text -and
        $_.Text -ne 'Ask anything about this phone' -and
        $_.Y2 -le $limit -and
        ($_.X2 - $_.X1) -ge (Dp 24) -and
        -not (Test-IconSize $_)
    } | Sort-Object Y1 | ForEach-Object {
        [pscustomobject]@{ Text = $_.Text; X1 = $_.X1; Y1 = $_.Y1; X2 = $_.X2; Y2 = $_.Y2 }
    })
}

function Find-Row([object[]]$Rows, [string]$Pattern) {
    return (@($Rows | Where-Object { $_.Text -match $Pattern }) | Sort-Object Y1 -Descending | Select-Object -First 1)
}

# Each action row sits UNDER its message (sometimes inside the merged row's Y
# extent), so a group belongs to the row whose vertical interval is nearest its
# centre - distance 0 when the group lies within the row.
function Get-RowMap([object[]]$Rows, [object[]]$Groups) {
    $map = @{}
    foreach ($g in $Groups) {
        $best = -1
        $bestD = [double]::MaxValue
        for ($i = 0; $i -lt $Rows.Count; $i++) {
            $r = $Rows[$i]
            $d = if ($g.Mid -lt $r.Y1) { $r.Y1 - $g.Mid }
                 elseif ($g.Mid -gt $r.Y2) { $g.Mid - $r.Y2 }
                 else { 0 }
            if ($d -lt $bestD) { $bestD = $d; $best = $i }
        }
        if ($best -ge 0 -and $bestD -le (Dp 160)) { $map[$best] = $g }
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
        if ($out -and $out -notmatch '(?i)unknown command|not found|usage:|error|exception|cannot|no shell command implementation') {
            return $out
        }
    }
    return $null
}

function Paste-Clipboard {
    # Reading the clipboard back through the app: paste it into the composer
    # (ctrl+v), then read the field. No transient context menu involved.
    Clear-Composer
    $box = Get-Composer (Get-Dump)
    if (-not $box) { return $null }
    Tap-Node $box
    Start-Sleep -Milliseconds 300
    Adb 'input keycombination 113 50' | Out-Null
    Start-Sleep -Milliseconds 600
    $box = Get-Composer (Get-Dump)
    if (-not $box) { return $null }
    return $box.Text
}

function Assert-Copy([string]$Label, $Group, [string]$Expected) {
    Tap-Node $Group.Copy
    Start-Sleep -Milliseconds 300
    # The "Copied" snack bar lives 900 ms, shorter than one dump round trip, so
    # it is recorded when caught but the clipboard is the assertion.
    $clip = $null
    for ($attempt = 0; $attempt -lt 3 -and -not $clip; $attempt++) {
        $clip = Get-ClipboardText
        if (-not $clip) { Start-Sleep -Milliseconds 300 }
    }
    if (-not $clip) { $clip = Paste-Clipboard }
    if (-not $clip) { Fail "$Label - could not read the clipboard from the host or through paste" }
    if ((Norm $clip) -ne (Norm $Expected)) {
        Fail "$Label - clipboard holds '$((Norm $clip))' instead of '$((Norm $Expected))'"
    }
    $snack = @((Get-Dump) | Where-Object { $_.Text -match $script:SnackPat }) | Select-Object -First 1
    if ($snack) { Write-Host "  $Label : 'Copied' snack bar seen" -ForegroundColor DarkGray }
}

function Assert-Pencil([string]$Label, $Group, [string]$Needle, [bool]$ExpectHint) {
    Clear-Composer
    $box = $null
    $d = $null
    for ($try = 0; $try -lt 3 -and -not $box; $try++) {
        Tap-Node $Group.Edit
        for ($i = 0; $i -lt 4; $i++) {
            Start-Sleep -Milliseconds 500
            $d = Get-Dump
            $candidate = Get-Composer $d
            if ($candidate -and (Norm $candidate.Text).Length -gt 0) { $box = $candidate; break }
        }
        if (-not $box) {
            # The pair may have shifted (snack bar, scroll): refresh it.
            $g = @(Get-HeaderGroups $d (Get-Composer $d) | Sort-Object Mid | Select-Object -Last 1)
            if ($g.Count -gt 0 -and $g[0].Edit) { $Group = $g[0] }
        }
    }
    if (-not $box) { Fail "$Label - the composer stayed empty after tapping the pencil" 2 }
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

# Settle at the bottom first: the newest exchange is what we assert on, and
# auto-follow never jumps when the view was already scrolled up. Tap the app's
# own 'latest' control until it is gone.
for ($i = 0; $i -lt 6; $i++) {
    $nodes = Get-Dump
    $pill = $nodes | Where-Object { $_.Text -match '(?i)\blatest\b' } | Select-Object -First 1
    if (-not $pill) { break }
    Tap-Node $pill
    Start-Sleep -Milliseconds 700
}

$nodes = Wait-Text '\b42\b' 45
if (-not (Find-Text $nodes '\b42\b')) { Fail 'no assistant reply containing "42" within 45 s' 2 }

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
    Fail 'no action row is visible in the transcript'
}
if (-not $scene.BotRow) { Fail 'the assistant reply "42" never came into view' 2 }
if (-not $scene.UserRow) { Fail 'the user message never came into view' 2 }

# Spec: the USER message carries pencil + copy under its bubble; the assistant
# reply carries no pencil (only the copy it shows when the build exposes it).
if (-not $scene.UserGroup) { Fail 'the user message has no pencil+copy action row' }
if ($scene.UserGroup.Edit -eq $null) { Fail 'the user action row has no pencil left of copy' }
if ($scene.BotGroup -and $scene.BotGroup.Edit) {
    Fail 'the assistant reply carries a pencil, which only user messages may'
}

# Copy is the right-hand icon of the pair; the tap semantics prove the order below.

# --- the user message: copy loads the prompt, the pencil opens an edit with a hint
Assert-Copy 'user message copy' $scene.UserGroup $prompt
Assert-Pencil 'user message pencil' $scene.UserGroup 'Add 19 and 23' $true

Adb 'input keyevent 4' | Out-Null
Start-Sleep -Milliseconds 300
Clear-Composer

$elapsed = [int]((Get-Date) - $script:Started).TotalSeconds
Pass "user message carries pencil+copy, copy loads the clipboard, pencil opens the edit with a hint, assistant reply has no pencil (${elapsed}s)"
