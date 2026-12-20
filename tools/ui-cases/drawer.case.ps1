# PowerShell 5.1+ | tools/ui-cases/drawer.case.ps1 | Android device over adb
#
# Area: SessionsDrawer. Spec: TODO 12 (a rightward drag starting within 64dp of
# the left edge opens the drawer; mid-screen drags are left alone) plus the
# drawer's own contract: saved chats with a message count, a "New chat" action
# in the header, and picking either one replacing the transcript.
#
# Black box: targets come from `uiautomator dump`, the 64dp edge is scaled with
# `wm density`. No app source is read.
#
#   powershell -File .\tools\ui-cases\drawer.case.ps1 -Serial 192.168.7.16:39343
#
# Exit: 0 pass, 1 fail, 2 could not run (no device / app missing / no transcript).

param(
    [string]$Adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe",
    [string]$Serial = ""
)

$ErrorActionPreference = 'Continue'

try { Add-Type -AssemblyName System.Web -ErrorAction Stop } catch { }

if (-not (Test-Path $Adb)) { $Adb = 'adb' }

$script:Adb = $Adb
$script:S = @()
if ($Serial) { $script:S = @('-s', $Serial) }

$script:Area = 'SessionsDrawer'
$script:Notes = @()
$script:Ok = $true
$script:Started = Get-Date
$script:Deadline = $script:Started.AddSeconds(105)

function Fail([string]$Why, [int]$Code = 1) {
    Write-Host "FAIL $($script:Area) - $Why" -ForegroundColor Red
    exit $Code
}

function Pass([string]$Notes) {
    Write-Host "PASS $($script:Area) - $Notes" -ForegroundColor Green
    exit 0
}

function Note([string]$Message) { $script:Notes += $Message }

function Assert([bool]$Condition, [string]$WhenTrue, [string]$WhenFalse) {
    if ($Condition) { Note $WhenTrue }
    else { $script:Ok = $false; Note "FAILED: $WhenFalse" }
}

function Time-Left { return ((Get-Date) -lt $script:Deadline) }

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
        if ($node -match ' class="([^"]*)"') { $cls = $Matches[1] }
        if ($node -match 'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"') {
            $x1 = [int]$Matches[1]; $y1 = [int]$Matches[2]
            $x2 = [int]$Matches[3]; $y2 = [int]$Matches[4]
            $nodes.Add([pscustomobject]@{
                    Text       = ([System.Web.HttpUtility]::HtmlDecode($text + $desc)).Trim()
                    Class      = $cls
                    Clickable  = ($node -match 'clickable="true"')
                    Scrollable = ($node -match 'scrollable="true"')
                    X1         = $x1
                    Y1         = $y1
                    X2         = $x2
                    Y2         = $y2
                    W          = ($x2 - $x1)
                    H          = ($y2 - $y1)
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
    Start-Sleep -Milliseconds 600
}

function Tap-Node($Node) {
    Tap-At ([int](($Node.X1 + $Node.X2) / 2)) ([int](($Node.Y1 + $Node.Y2) / 2))
}

function Swipe-At([int]$X1, [int]$Y1, [int]$X2, [int]$Y2, [int]$Ms = 400) {
    Adb "input swipe $X1 $Y1 $X2 $Y2 $Ms" | Out-Null
    Start-Sleep -Milliseconds 650
}

function Start-Chat {
    Adb 'am start -n com.mobileagent/.MainActivity' | Out-Null
    Start-Sleep -Milliseconds 900
    Start-Sleep -Milliseconds 500
    # Close a drawer or sheet left behind by another case.
    for ($i = 0; $i -lt 3; $i++) {
        $nodes = Get-Dump
        if (-not (Get-DrawerTiles $nodes) -and -not (Find-Text $nodes '^Free( \(\d+\))?$')) { break }
        Adb 'input keyevent 4' | Out-Null
        Start-Sleep -Milliseconds 500
    }
}

function Get-Composer($Nodes) {
    return ($Nodes | Where-Object {
            $_.Class -eq 'android.widget.EditText' -and $_.W -gt ($script:ScreenW * 0.6) -and
            $_.H -lt ($script:ScreenH * 0.4) -and $_.Y2 -gt ($script:ScreenH * 0.45)
        } | Sort-Object Y2 -Descending | Select-Object -First 1)
}

function Get-DrawerTiles([object[]]$Nodes) {
    return @($Nodes | Where-Object { $_.Text -match '\d+\s+(messages|msgs)' })
}

function Test-DrawerOpen([object[]]$Nodes) {
    if ((Get-DrawerTiles $Nodes).Count -gt 0) { return $true }
    return [bool]($Nodes | Where-Object {
            $_.Text -match '^Chats\b' -and $_.X1 -lt ($script:ScreenW * 0.5)
        } | Select-Object -First 1)
}

function Get-Hero($Nodes) {
    return ($Nodes | Where-Object {
            $_.Text -match 'What should I do|What can I help|How can I help|Start a new chat|No messages yet'
        } | Select-Object -First 1)
}

# Visible transcript text, top to bottom, excluding the composer placeholder.
function Get-TranscriptSignature($Nodes) {
    $composer = Get-Composer $Nodes
    $limit = if ($composer) { $composer.Y1 } else { $script:ScreenH - (Dp 120) }
    $texts = @($Nodes | Where-Object {
            $_.Text -ne '' -and $_.Y2 -le $limit -and $_.Y1 -ge (Dp 40) -and
            $_.H -gt (Dp 8) -and $_.Text -notmatch '^Ask anything about this phone$'
        } | Sort-Object Y1)
    return (($texts | ForEach-Object { $_.Text }) -join ([string][char]1))
}

function Get-TranscriptSnippet($Nodes) {
    $composer = Get-Composer $Nodes
    $limit = if ($composer) { $composer.Y1 } else { $script:ScreenH - (Dp 120) }
    $candidates = @($Nodes | Where-Object {
            $_.Text -ne '' -and $_.Text.Length -ge 12 -and $_.Y2 -le $limit -and
            $_.Y1 -ge (Dp 40) -and $_.Text -notmatch '^Ask anything about this phone$' -and
            $_.Text -notmatch '^\d{1,2}:\d{2}'
        } | Sort-Object { $_.Text.Length } -Descending)
    if ($candidates.Count -eq 0) { return '' }
    return [string]$candidates[0].Text
}

# The gesture row: a place inside the chat body where a drag can start, taken
# from the transcript rather than from a guessed screen position.
function Get-GestureRow($Nodes) {
    $scroll = $Nodes | Where-Object { $_.Scrollable } | Sort-Object H -Descending | Select-Object -First 1
    if ($scroll) { return [int](($scroll.Y1 + $scroll.Y2) / 2) }
    $composer = Get-Composer $Nodes
    $top = Dp 96
    if ($composer) { return [int](($top + $composer.Y1) / 2) }
    return [int]($script:ScreenH * 0.45)
}

# ------------------------------------------------------------------ run

Pick-Device
Read-Screen
Start-Chat

$chat = Get-Dump
if ($chat.Count -eq 0) { Fail 'could not dump the chat screen' 2 }
if (-not (Get-Composer $chat)) { Fail 'composer not found on the chat screen' 2 }
if (Test-DrawerOpen $chat) {
    Adb 'input keyevent 4' | Out-Null
    Start-Sleep -Milliseconds 600
    $chat = Get-Dump
}
$baseline = Get-TranscriptSignature $chat
$gestureY = Get-GestureRow $chat

# --- 1. a rightward drag starting inside 64dp of the left edge opens it
$edgeX = Dp 10
$edgeMax = Dp 64
$edgeTarget = [int]($script:ScreenW * 0.75)

Swipe-At $edgeX $gestureY $edgeTarget $gestureY 420
$afterEdge = Get-Dump
$opened = Test-DrawerOpen $afterEdge

if (-not $opened) {
    # One retry with a slower drag: a warm-up miss is not a spec failure yet.
    Swipe-At $edgeX $gestureY ([int]($edgeTarget * 0.95)) $gestureY 600
    $afterEdge = Get-Dump
    $opened = Test-DrawerOpen $afterEdge
}

Assert ($opened -and $edgeX -lt $edgeMax) `
    ("edge drag from x=$edgeX (under the 64dp / ${edgeMax}px edge) opened the drawer") `
    ("rightward drag from x=$edgeX inside the 64dp edge did not open the drawer")

if (-not $opened) {
    Fail ($script:Notes -join '; ') 1
}

# --- 2. the drawer lists saved chats with a message count
$tiles = @(Get-DrawerTiles $afterEdge | Sort-Object Y1)
Assert ($tiles.Count -ge 1) `
    ("drawer lists $($tiles.Count) saved chat(s) with a message count, e.g. '$($tiles[0].Text)'") `
    'drawer shows no saved chat with a message count'

$counted = @()
foreach ($tile in $tiles) {
    $m = [regex]::Match($tile.Text, '(\d+)\s+(?:messages|msgs)')
    if ($m.Success) { $counted += [int]$m.Groups[1].Value }
}
$positive = @($counted | Where-Object { $_ -gt 0 })
Assert ($tiles.Count -gt 0 -and $counted.Count -eq $tiles.Count -and $positive.Count -eq $tiles.Count) `
    ("every chat row carries a positive message count (" + (($counted | Sort-Object -Descending | Select-Object -First 5) -join ', ') + ')') `
    ("$($tiles.Count - $positive.Count) chat row(s) have no positive message count")

# --- 3. "New chat" action in the drawer header
$firstTile = $tiles | Select-Object -First 1
$newChat = $afterEdge | Where-Object {
    $_.Clickable -and $_.Text -match '(?i)^(new chat|new|\+)$'
} | Select-Object -First 1

if ($newChat) {
    Note "drawer header exposes a 'New chat' action at $([int](($newChat.X1 + $newChat.X2) / 2)),$([int](($newChat.Y1 + $newChat.Y2) / 2))"
} else {
    # The header icon is not always its own labelled node; the header slot above
    # the first chat row is the only other place it can be. Tapping it and
    # requiring the empty-state hero is what proves it is that action.
    $headerSlot = $afterEdge | Where-Object {
        $_.Clickable -and $_.Y2 -le ($firstTile.Y1 + 2) -and
        $_.W -lt ($script:ScreenW * 0.3) -and $_.X1 -gt ($script:ScreenW * 0.4)
    } | Sort-Object X2 -Descending | Select-Object -First 1
    if ($headerSlot) {
        $newChat = $headerSlot
        Note 'drawer header action has no label; using the header slot above the first chat row'
    }
}

# --- 4. choosing a saved chat replaces the transcript
$best = $null; $bestCount = -1
foreach ($tile in $tiles) {
    $m = [regex]::Match($tile.Text, '(\d+)\s+(?:messages|msgs)')
    $n = if ($m.Success) { [int]$m.Groups[1].Value } else { 0 }
    if ($n -gt $bestCount) { $bestCount = $n; $best = $tile }
}

$openedChat = $false
$chatSignature = ''
if ($best) {
    Tap-Node $best
    Start-Sleep -Milliseconds 1200
    $opened = Get-Dump
    $openedChat = -not (Test-DrawerOpen $opened) -and -not (Get-Hero $opened)
    $chatSignature = Get-TranscriptSignature $opened
    $snippet = Get-TranscriptSnippet $opened
} else {
    $snippet = ''
}

Assert ($openedChat -and $chatSignature.Length -gt 0) `
    ("choosing the $bestCount-message chat closed the drawer and loaded its transcript") `
    'choosing a saved chat did not replace the screen with that chat (drawer still open, or the transcript stayed empty)'

# --- 5. a mid-screen rightward drag is left alone
$midX = [Math]::Max((Dp 64) + (Dp 30), [int]($script:ScreenW * 0.5))
$midTarget = [Math]::Min($script:ScreenW - (Dp 8), $midX + [int]($script:ScreenW * 0.4))

Swipe-At $midX $gestureY $midTarget $gestureY 420
$afterMid = Get-Dump
$midOpened = Test-DrawerOpen $afterMid
$midSignature = Get-TranscriptSignature $afterMid

Assert (-not $midOpened) `
    ("mid-screen drag from x=$midX (beyond the 64dp edge) did not open the drawer") `
    ("mid-screen drag from x=$midX opened the drawer; only the 64dp edge may")

Assert ($midSignature -eq $chatSignature) `
    'the chat is unchanged after the mid-screen drag (same visible transcript)' `
    'the mid-screen drag changed the chat (transcript text differs afterwards)'

# --- 6. New chat from the drawer header gives the empty-state hero
$hero = $false
if ($newChat) {
    Swipe-At $edgeX $gestureY $edgeTarget $gestureY 420
    $reopened = Get-Dump
    if (-not (Test-DrawerOpen $reopened)) {
        Swipe-At $edgeX $gestureY $edgeTarget $gestureY 600
        $reopened = Get-Dump
    }
    $fresh = $reopened | Where-Object {
        $_.Clickable -and $_.Text -match '(?i)^(new chat|new|\+)$'
    } | Select-Object -First 1
    $target = if ($fresh) { $fresh } else { $newChat }
    Tap-Node $target
    Start-Sleep -Milliseconds 1200
    $heroDump = Get-Dump
    $hero = [bool](Get-Hero $heroDump)
    $drawerGone = -not (Test-DrawerOpen $heroDump)
    $oldGone = $true
    if ($snippet -and $snippet.Length -ge 12) {
        $oldGone = -not ($heroDump | Where-Object { $_.Text -eq $snippet } | Select-Object -First 1)
    }
    Assert ($hero -and $drawerGone -and $oldGone) `
        'New chat closed the drawer and replaced the transcript with the empty-state hero' `
        ("New chat did not produce the empty state (hero: $hero, drawer closed: $drawerGone, previous transcript gone: $oldGone)")
} else {
    $script:Ok = $false
    Note 'FAILED: the drawer header has no New chat action to test'
}

Adb 'input keyevent 4' | Out-Null
Start-Sleep -Milliseconds 400

$elapsed = [int]((Get-Date) - $script:Started).TotalSeconds
Note "${elapsed}s"
if (-not (Time-Left)) {
    $script:Ok = $false
    Note 'FAILED: ran out of the 120 s budget before every assertion completed'
}

if ($script:Ok) { Pass ($script:Notes -join '; ') }
Fail ($script:Notes -join '; ')
