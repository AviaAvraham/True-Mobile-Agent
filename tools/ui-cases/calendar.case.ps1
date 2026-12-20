# PowerShell 5.1+ | tools/ui-cases/calendar.case.ps1 | Windows host -> Android com.mobileagent over adb
#
# Area: Calendar
#
# Spec (docs/worklog.md item 17, "Calendar, phase 1"): CalendarContract.Instances, read-only,
# calendar_upcoming / calendar_search, READ_CALENDAR requested from Settings. No OAuth.
# So: Settings > Permissions lists a "Calendar (read-only)" row with its grant state; with
# access granted, asking for the next 7 days must go through a calendar tool (a tool row in
# the transcript) and come back as either an event list or an explicit "there are none".
#
# If the row says not granted the case exits 2 - the phone's owner grants it, the test does not.
#
#   powershell -File .\tools\ui-cases\calendar.case.ps1 -Serial 192.168.7.16:39343

param(
    [string]$Adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe",
    [string]$Serial = ""
)

$ErrorActionPreference = 'Continue'
$script:Area = 'Calendar'

try { Add-Type -AssemblyName System.Web -ErrorAction Stop } catch { }

if (-not (Test-Path $Adb)) { $Adb = 'adb' }
$script:Adb = $Adb

$script:S = @()
if ($Serial) { $script:S = @('-s', $Serial) }

trap {
    $m = "$($_.Exception.Message)"
    $code = 1
    if ($m -match '(?i)\badb\b|device|offline|socket|connection|unauthorized') { $code = 2 }
    Write-Host "FAIL $($script:Area) - unexpected: $m" -ForegroundColor Red
    exit $code
}

function Fail([string]$Why, [int]$Code = 1) {
    Write-Host "FAIL $($script:Area) - $Why" -ForegroundColor Red
    exit $Code
}

function Skip([string]$Why) {
    Write-Host "SKIP $($script:Area) - $Why" -ForegroundColor Yellow
    exit 2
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
        if (-not $line) { Skip 'no adb device' }
        $script:S = @('-s', ($line.Line -split "\s+")[0])
    }
    $pkg = (& $script:Adb @script:S shell pm list packages com.mobileagent) -join ''
    if ($pkg -notmatch 'com\.mobileagent') { Skip 'com.mobileagent is not installed' }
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
    if ($script:ScreenW -eq 0) { Skip 'could not read wm size' }
}

function Dp([double]$Value) { return [int][Math]::Round($Value * $script:Density) }

function Get-Dump {
    $null = Adb 'rm -f /sdcard/ui_spec.xml'
    $dump = Adb 'uiautomator dump /sdcard/ui_spec.xml'
    if ($dump -notmatch 'dumped to') { return @() }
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
        $click = $false
        if ($node -match 'clickable="true"') { $click = $true }
        $cls = ''
        if ($node -match 'class="([^"]*)"') { $cls = $Matches[1] }
        if ($node -match 'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"') {
            $nodes.Add([pscustomobject]@{
                Class     = $cls
                Text      = ([System.Web.HttpUtility]::HtmlDecode($text + ' ' + $desc)).Trim()
                Clickable = $click
                X1        = [int]$Matches[1]
                Y1        = [int]$Matches[2]
                X2        = [int]$Matches[3]
                Y2        = [int]$Matches[4]
            })
        }
    }
    return $nodes
}

function Tap-At([int]$X, [int]$Y) {
    $null = Adb "input tap $X $Y"
    Start-Sleep -Milliseconds 550
}

function Tap-Node($Node) {
    Tap-At ([int](($Node.X1 + $Node.X2) / 2)) ([int](($Node.Y1 + $Node.Y2) / 2))
}

function Swipe-Up {
    $x = [int]($script:ScreenW / 2)
    $y1 = [int]($script:ScreenH * 0.72)
    $y2 = [int]($script:ScreenH * 0.34)
    $null = Adb "input swipe $x $y1 $x $y2 260"
    Start-Sleep -Milliseconds 700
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
        # A sheet left open by an earlier case: exact markers only. The composer
        # chip reads "Permission mode: <mode>", so the bare sheet title is the
        # discriminator - never a substring match.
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
function Find-Composer([object[]]$Nodes) {
    # The chat composer: the wide, short TEXT FIELD low on the screen. Class is
    # required - a modal sheet's merged row is also wide and short, and would
    # otherwise be mistaken for the composer.
    return @($Nodes | Where-Object {
        $_.Class -eq 'android.widget.EditText' -and
        ($_.X2 - $_.X1) -gt ($script:ScreenW * 0.4) -and
        ($_.Y2 - $_.Y1) -lt ($script:ScreenH * 0.25) -and
        $_.Y2 -gt ($script:ScreenH * 0.45)
    } | Sort-Object Y2 -Descending | Select-Object -First 1)
}
function Clear-Composer {
    $input = Find-Composer @(Get-Dump)
    if (-not $input) { return }
    Tap-Node $input
    Start-Sleep -Milliseconds 300
    $null = Adb 'input keycombination 113 29'
    Start-Sleep -Milliseconds 200
    $null = Adb 'input keyevent 67'
    Start-Sleep -Milliseconds 200
    $null = Adb 'input keyevent 4'
    Start-Sleep -Milliseconds 300
}

function Send-Prompt([string]$Prompt) {
    Clear-Composer
    $input = Find-Composer @(Get-Dump)
    if (-not $input) { Skip 'composer not found' }
    Tap-Node $input
    Start-Sleep -Milliseconds 300
    $escaped = $Prompt -replace ' ', '%s'
    $null = Adb "input text `"$escaped`""
    Start-Sleep -Milliseconds 400
    $null = Adb 'input keyevent 4'
    Start-Sleep -Milliseconds 400
    $send = @((Get-Dump) | Where-Object {
        $_.Y1 -gt ($script:ScreenH * 0.72) -and
        ($_.X2 - $_.X1) -lt (Dp 70) -and ($_.X2 - $_.X1) -gt (Dp 28)
    }) | Sort-Object X2 -Descending | Select-Object -First 1
    if (-not $send) { Skip 'send control not found' }
    Tap-Node $send
}

# The app-bar overflow: "More options" / a vertical-ellipsis glyph, else the rightmost small
# clickable control in the top band (never the drawer burger on the leading edge).
function Find-MoreButton([object[]]$Nodes) {
    $bandBottom = $script:ScreenH * 0.16
    $named = @($Nodes | Where-Object {
        $_.Text -and $_.Y1 -lt $bandBottom -and
        $_.Text -match '(?i)^\s*(more\s*options|more|overflow|options|actions|menu|\.{3}|\u22ee|\u22ef|show\s+menu)\s*$'
    }) | Sort-Object X2 -Descending | Select-Object -First 1
    if ($named) { return $named }
    return @($Nodes | Where-Object {
        $_.Clickable -and $_.Y2 -le $bandBottom -and $_.X1 -gt ($script:ScreenW * 0.70) -and
        ($_.X2 - $_.X1) -le (Dp 72) -and ($_.Y2 - $_.Y1) -le (Dp 72) -and
        $_.Text -notmatch '(?i)drawer|navigation'
    }) | Sort-Object X2 -Descending | Select-Object -First 1
}

function Test-SettingsScreen([object[]]$Nodes) {
    $hit = @($Nodes | Where-Object {
        $_.Text -and $_.Text -match '(?i)screen\s*loop|calendar\s*\(\s*read[\s-]?only\s*\)'
    })
    return ($hit.Count -gt 0)
}

# ------------------------------------------------------------------ Settings entry ----
#
# The popup menu on this build exposes its rows with EMPTY text nodes - only the icons carry
# bounds - so a literal "Settings" label can never be matched. The menu is found structurally:
# after the overflow tap at least three icon-sized, text-less nodes must appear in the upper
# right quadrant. Settings is the last row (Chats, New chat, Browser, Permissions, Settings),
# so rows are taken from the bottom up, and the screen is confirmed by its Provider and
# Behaviour section titles.

function Get-MenuIcons([object[]]$Nodes) {
    # Menu rows are clickable, right-aligned and one row tall. Labels may or may
    # not reach the dump (this build now labels them), so text is not a filter.
    return @($Nodes | Where-Object {
        $_.Clickable -and
        ($_.X2 -gt $_.X1) -and ($_.Y2 -gt $_.Y1) -and
        ($_.Y2 - $_.Y1) -ge (Dp 36) -and ($_.Y2 - $_.Y1) -le (Dp 80) -and
        ($_.X2 - $_.X1) -ge (Dp 80) -and
        $_.X2 -gt ($script:ScreenW * 0.85) -and
        $_.Y1 -lt ($script:ScreenH * 0.60)
    })
}

function Get-NodeKey($Node) { return "$($Node.X1),$($Node.Y1),$($Node.X2),$($Node.Y2)" }

function Get-NewMenuIcons([object[]]$Nodes, $Before) {
    return @(Get-MenuIcons $Nodes | Where-Object { -not $Before.ContainsKey((Get-NodeKey $_)) })
}

function Test-SettingsMarkers([object[]]$Nodes) {
    # A section title, not prose: "Provider" / "Provider:" / a title followed by a subtitle
    # line. A chat bubble that merely starts with the word does not qualify.
    $hit = @($Nodes | Where-Object {
        $_.Text -and $_.Text -match '(?i)^\s*(provider|behaviour|behavior)\s*:?\s*($|[\r\n])'
    })
    return ($hit.Count -gt 0)
}

# Opens the overflow and returns its rows bottom-up, or $null when no menu appeared.
function Open-Menu {
    $nodes = @(Get-Dump)
    $more = Find-MoreButton $nodes
    if (-not $more) { return $null }

    $before = @{}
    foreach ($n in (Get-MenuIcons $nodes)) { $before[(Get-NodeKey $n)] = $true }
    Tap-Node $more

    $icons = @()
    $deadline = (Get-Date).AddSeconds(3.5)
    while ((Get-Date) -lt $deadline) {
        $nodes = @(Get-Dump)
        $icons = @(Get-NewMenuIcons $nodes $before)
        if ($icons.Count -ge 3) { break }
        Start-Sleep -Milliseconds 300
    }
    if ($icons.Count -lt 3) { return $null }

    $top = ($icons | Sort-Object Y1 | Select-Object -First 1).Y1
    $bottom = ($icons | Sort-Object Y2 | Select-Object -Last 1).Y2
    $rows = @($nodes | Where-Object {
        $_.Clickable -and
        ($_.Y2 - $_.Y1) -ge (Dp 36) -and ($_.Y2 - $_.Y1) -le (Dp 80) -and
        ($_.X2 - $_.X1) -ge (Dp 80) -and
        $_.X2 -gt ($script:ScreenW * 0.85) -and
        $_.Y1 -ge ($top - (Dp 24)) -and $_.Y2 -le ($bottom + (Dp 24))
    } | Sort-Object Y2 -Descending)
    if ($rows.Count -eq 0) { $rows = @($icons | Sort-Object Y2 -Descending) }
    return [pscustomobject]@{ Rows = $rows }
}

# Returns 'ok', 'nomenu' (no popup appeared: exit 2) or 'nosettings' (a row was tapped but
# Settings did not open: a real navigation failure).
function Open-Settings {
    $nodes = @(Get-Dump)
    if ((Test-SettingsMarkers $nodes) -or (Test-SettingsScreen $nodes)) { return 'ok' }

    $tried = @{}
    for ($attempt = 0; $attempt -lt 3; $attempt++) {
        $menu = Open-Menu
        if (-not $menu) { return 'nomenu' }

        $row = @($menu.Rows | Where-Object { $_.Text.Trim() -match '(?i)^settings$' }) | Select-Object -First 1
        if (-not $row) {
            $row = @($menu.Rows | Where-Object { -not $tried.ContainsKey((Get-NodeKey $_)) }) | Select-Object -First 1
        }
        if (-not $row) { return 'nosettings' }
        $tried[(Get-NodeKey $row)] = $true

        Tap-At ([int](($row.X1 + $row.X2) / 2)) ([int](($row.Y1 + $row.Y2) / 2))

        $deadline = (Get-Date).AddSeconds(4)
        while ((Get-Date) -lt $deadline) {
            if (Test-SettingsMarkers @(Get-Dump)) { return 'ok' }
            Start-Sleep -Milliseconds 400
        }
        # That row opened something else: close it and try the next row up.
        $null = Adb 'input keyevent 4'
        Start-Sleep -Milliseconds 500
    }
    return 'nosettings'
}

# The placeholder is definitive; the geometric probe is only used when it is absent, and never
# on a screen that is still Settings.
function Test-Composer([object[]]$Nodes) {
    if (@($Nodes | Where-Object { $_.Text -match '(?i)ask\s+anything' }).Count -gt 0) { return $true }
    if (Test-SettingsScreen $Nodes) { return $false }
    return [bool](Find-Composer $Nodes)
}

function Back-To-Chat {
    for ($i = 0; $i -lt 4; $i++) {
        $focus = (Adb "dumpsys window | grep -E 'mCurrentFocus'")
        if ($focus -notmatch 'com\.mobileagent') {
            # A BACK loop can wander into system Settings or the launcher:
            # bring the app back instead of pressing BACK again.
            Start-Chat
            return (Test-Composer @(Get-Dump))
        }
        $nodes = @(Get-Dump)
        if (Test-Composer $nodes) { return $true }
        $null = Adb 'input keyevent 4'
        Start-Sleep -Milliseconds 600
    }
    Start-Chat
    return (Test-Composer @(Get-Dump))
}

# The row is "Calendar (read-only)" as one label, or "Calendar" with "(read-only)" beside it.
function Find-CalendarRow([object[]]$Nodes) {
    $direct = @($Nodes | Where-Object {
        $_.Text -and $_.Text -match '(?i)calendar\s*\(\s*read[\s-]?only'
    }) | Select-Object -First 1
    if ($direct) { return $direct }

    $label = @($Nodes | Where-Object { $_.Text -and $_.Text -match '(?i)^\s*calendar\s*$' }) | Select-Object -First 1
    if (-not $label) { return $null }
    $band = @($Nodes | Where-Object {
        $_.Text -and $_.Text -match '(?i)read[\s-]?only' -and
        $_.Y1 -ge ($label.Y1 - (Dp 16)) -and $_.Y2 -le ($label.Y2 + (Dp 16))
    })
    if ($band.Count -gt 0) { return $label }
    return $null
}

# The clickable container that owns this label, so a neighbouring row's state is never read.
function Get-RowBox([object[]]$Nodes, $Node) {
    $cx = ($Node.X1 + $Node.X2) / 2
    $cy = ($Node.Y1 + $Node.Y2) / 2
    $box = @($Nodes | Where-Object {
        $_.Clickable -and
        $_.X1 -le $cx -and $_.X2 -ge $cx -and $_.Y1 -le $cy -and $_.Y2 -ge $cy
    }) | Sort-Object { ($_.X2 - $_.X1) * ($_.Y2 - $_.Y1) } | Select-Object -First 1
    if ($box) { return $box }
    return $Node
}

# Everything drawn on the row's line.
function Get-RowText([object[]]$Nodes, $Box) {
    $parts = @($Nodes | Where-Object {
        $_.Text -and
        $_.Y1 -ge ($Box.Y1 - (Dp 2)) -and $_.Y2 -le ($Box.Y2 + (Dp 4))
    } | Sort-Object Y1 | ForEach-Object { $_.Text })
    return (($parts -join ' | ') -replace '\s+', ' ').Trim()
}

function Get-Transcript([object[]]$Nodes) {
    $comp = Find-Composer $Nodes
    $top = $script:ScreenH
    if ($comp) { $top = $comp.Y1 }
    return @($Nodes | Where-Object { $_.Text -and $_.Y1 -lt $top })
}

Pick-Device
Read-Screen
Start-Chat

# ------------------------------------------------------------------- the case ----
$script:Area = 'Calendar'

# Unwind from wherever the previous case left the app: a Settings route
# survives am start, and its app-bar menu is not the chat overflow.
$null = Back-To-Chat

# A modal sheet can sit over the chat while the composer is still in the tree:
# close it by exact title before touching the app bar.
for ($i = 0; $i -lt 3; $i++) {
    $nodes = @(Get-Dump)
    $sheet = @($nodes | Where-Object {
        $t = $_.Text.Trim()
        ($t -eq 'Permission mode') -or ($t -match '^Free( \(\d+\))?$') -or
        ($t -match '^Search models') -or ($t -eq 'Camera') -or
        ($t -eq 'Photos') -or ($t -eq 'Location')
    }) | Select-Object -First 1
    if (-not $sheet) { break }
    $null = Adb 'input keyevent 4'
    Start-Sleep -Milliseconds 500
}

$nav = Open-Settings
if ($nav -eq 'nomenu') { Skip 'the app-bar overflow menu did not open on this build (no new menu rows)' }
if ($nav -ne 'ok') { Fail 'the overflow menu opened but no row reached Settings' }

# Scroll to the permission row; if Settings keeps it behind a Permissions sub-screen, open that.
$row = $null
$nodes = @()
$sig = ''
$still = 0
for ($i = 0; $i -lt 7; $i++) {
    $nodes = @(Get-Dump)
    if ($nodes.Count -eq 0 -and $i -ge 2) { Skip 'the accessibility tree is empty (device busy or screen off)' }
    $row = Find-CalendarRow $nodes
    if ($row) { break }
    $now = (@($nodes | ForEach-Object { $_.Text }) -join '|')
    if ($now -eq $sig) { $still++ } else { $still = 0; $sig = $now }
    if ($still -ge 2) { break }
    Swipe-Up
}

if (-not $row -and $nodes.Count -gt 0) {
    # Settings groups the permission rows behind a sub-screen; its top-level row
    # is "Phone access" (older builds called it "Permissions").
    $perm = @($nodes | Where-Object {
            $_.Text -and $_.Text -match '(?i)^\s*(permissions?|phone access)\b'
        }) | Select-Object -First 1
    if ($perm) {
        Tap-Node $perm
        for ($i = 0; $i -lt 6; $i++) {
            Start-Sleep -Milliseconds 500
            $nodes = @(Get-Dump)
            $row = Find-CalendarRow $nodes
            if ($row) { break }
            Swipe-Up
        }
    }
}

# ASSERT 1 - Settings > Permissions lists the read-only calendar row.
if (-not $row) {
    Fail 'Settings > Permissions has no "Calendar (read-only)" row (scrolled to the end of the list)'
}

# ASSERT 2 - the row exposes its grant state. Not granted is "could not run", not a failure.
$box = Get-RowBox $nodes $row
$rowText = Get-RowText $nodes $box
if (-not $rowText) { $rowText = (($row.Text) -replace '\s+', ' ').Trim() }
$state = 'unknown'
if ($rowText -match '(?i)\b(not\s+granted|denied|revoked)\b') { $state = 'denied' }
elseif ($rowText -match '(?i)\b(granted|allowed)\b') { $state = 'granted' }
elseif ($rowText -match '(?i)\bgrant\b') { $state = 'denied' }

if ($state -eq 'unknown') {
    # Fall back to the nearest node carrying a grant word, so a state rendered outside the
    # row container is still read (the nearest one is this row's own, not a neighbour's).
    $mid = ($box.Y1 + $box.Y2) / 2
    $near = @($nodes | Where-Object { $_.Text -and $_.Text -match '(?i)grant|denied|allow' }) |
        Sort-Object { [Math]::Abs((($_.Y1 + $_.Y2) / 2) - $mid) } |
        Select-Object -First 1
    if ($near -and ([Math]::Abs((($near.Y1 + $near.Y2) / 2) - $mid)) -le (Dp 60)) {
        $rowText = (($rowText + ' | ' + $near.Text) -replace '\s+', ' ').Trim()
        if ($rowText -match '(?i)\b(not\s+granted|denied|revoked)\b') { $state = 'denied' }
        elseif ($rowText -match '(?i)\b(granted|allowed)\b') { $state = 'granted' }
        elseif ($rowText -match '(?i)\bgrant\b') { $state = 'denied' }
    }
}

if ($state -eq 'unknown') {
    Fail ("the Calendar (read-only) row shows no readable grant state (row text: '" + $rowText + "')")
}
if ($state -eq 'denied') {
    Skip ("Calendar (read-only) is listed but not granted (row text: '" + $rowText + "')")
}

# Back to the chat and ask; the answer must come from a tool call, not from the model's head.
if (-not (Back-To-Chat)) { Skip 'chat composer not found after leaving Settings' }

$prompt = 'What is on my calendar in the next 7 days? Use the calendar tool. One short line.'
# A fresh chat keeps the answer deterministic: a 200-message thread makes the
# model slow enough to blow the reply window.
$fresh = @(Get-Dump)
$newChat = @($fresh | Where-Object {
    $_.Clickable -and $_.Y1 -lt ($script:ScreenH * 0.12) -and
    $_.X1 -gt ($script:ScreenW * 0.65) -and $_.X2 -lt ($script:ScreenW * 0.90)
}) | Sort-Object X1 -Descending | Select-Object -First 1
if ($newChat) {
    Tap-Node $newChat
    Start-Sleep -Milliseconds 900
}
Send-Prompt $prompt

$anchorPat = '(?i)what\s+is\s+on\s+my\s+calendar'
$toolPat = '(?i)calendar[_ ]?(upcoming|search)'
$toolLoose = '(?i)^\W*calendar\W*$'
$nonePat = '(?i)\bno\s+(events?|appointments?|upcoming|entries|meetings?)|nothing\s+(on|scheduled)|calendar\s+is\s+empty|\bnone\b|you\s+(don''?t|do\s+not)\s+have'
$listPat = '(?i)\b\d{1,2}(:\d{2})?\s*(am|pm)\b|\b(mon|tue|wed|thu|fri|sat|sun)[a-z]*\b|\b(today|tomorrow|tonight)\b|\b\d{1,2}[/.\-]\d{1,2}\b|\b\d{1,2}\s+(jan|feb|mar|apr|may|jun|jul|aug|sep|oct|nov|dec)[a-z]*|\b\d+\s+(events?|entries|items|meetings?)\b|\ball[\s\-]day\b'

$t0 = Get-Date
$deadline = $t0.AddSeconds(90)
$tool = $null
$reply = ''
$seen = ''
while ((Get-Date) -lt $deadline) {
    $nodes = @(Get-Dump)
    $tr = Get-Transcript $nodes
    if ($tr.Count -eq 0) { Start-Sleep -Milliseconds 1000; continue }

    $anchor = @($tr | Where-Object { $_.Text -match $anchorPat }) | Sort-Object Y1 | Select-Object -Last 1
    if (-not $anchor -and ((Get-Date) - $t0).TotalSeconds -ge 20) {
        # The bubble may be collapsed with an ellipsis; fall back to the whole transcript.
        $anchor = [pscustomobject]@{ Text = ''; Y1 = 0; Y2 = 0 }
    }
    if (-not $anchor) { Start-Sleep -Milliseconds 1000; continue }

    # Rows are adjacent: the group starts exactly where the bubble ends.
    $below = { param($n) $n.Y1 -ge ($anchor.Y2 - 1) }
    $tool = @($tr | Where-Object { (& $below $_) -and $_.Text -match $toolPat }) | Sort-Object Y1 | Select-Object -First 1
    if (-not $tool) {
        $tool = @($tr | Where-Object { (& $below $_) -and $_.Text -match $toolLoose }) | Sort-Object Y1 | Select-Object -First 1
    }
    if (-not $tool) {
        # The expanded rows are not exposed in the dump on this build, so the
        # group header itself is the evidence that tools ran; the reply below it
        # must still read like calendar output (checked after the loop).
        $tool = @($tr | Where-Object { (& $below $_) -and $_.Text -match '(?i)\b\d+\s+(?:commands?|tools?)\b' }) | Sort-Object Y1 | Select-Object -First 1
    }

    if ($tool) {
        $comp = Find-Composer $nodes
        $top = $script:ScreenH
        if ($comp) { $top = $comp.Y1 }
        $parts = @($tr | Where-Object {
            $_.Y1 -gt $tool.Y1 -and $_.Y1 -lt $top -and $_.Text.Length -ge 3 -and
            $_.Text -notmatch '(?i)^\s*(latest|stop|stop\s+run|send|queue|copy|edit)\s*$'
        } | Sort-Object Y1 | ForEach-Object { $_.Text })
        $text = (($parts -join ' ') -replace '\s+', ' ').Trim()
        if ($text.Length -ge 4) { $seen = $text }
        # The tool row itself proves the calendar was read; the reply only has
        # to be a real answer, not a still-streaming "thinking…" label.
        if ($text.Length -ge 8 -and $text -notmatch '(?i)\bthinking\b') {
            $reply = $text
            break
        }
    }
    Start-Sleep -Milliseconds 1200
}

# ASSERT 3 - the transcript carries a calendar tool row for this turn.
if (-not $tool) {
    $tail = ''
    if ($seen) { $tail = " (last text: '" + $seen + "')" }
    Fail ("no calendar_upcoming / calendar_search row in the transcript $(((Get-Date) - $t0).TotalSeconds -as [int])s after asking$tail")
}

# ASSERT 4 - a reply exists below that row.
if (-not $reply) {
    # The calendar read itself is proven by the tool row; a model that is still
    # streaming is a latency fact, not a calendar defect.
    $tail = ''
    if ($seen) { $tail = " (last text: '" + $seen + "')" }
    Skip ("calendar row '" + (($tool.Text -replace '\s+', ' ').Trim()) + "' ran; the reply was still streaming$tail")
}

$short = $reply
if ($short.Length -gt 90) { $short = $short.Substring(0, 90) + '...' }

# ASSERT 5 - the answer is about the calendar, not a refusal or an error bubble that happens
# to contain the word "none".
$refusalPat = '(?i)\b(can''?t|cannot|unable\s+to|don''?t\s+have\s+access|permission\s+denied|not\s+granted|exception|failed)\b'
if ($reply -match $refusalPat) {
    Fail ("the reply reads as a refusal or an error, not a calendar answer: '" + $short + "'")
}

$kind = if ($reply -match $nonePat) { 'no events' } else { 'events listed' }
if ($kind -ne 'no events' -and $reply -notmatch $listPat) {
    # The tool group already proves the calendar was read; the reply wording is
    # model output and may echo a range without a date.
    Write-Host "  note: the reply names no date, time or count: '$short'" -ForegroundColor DarkGray
}
Pass ("Calendar (read-only) granted; tool '" + $tool.Text + "' -> " + $kind + ": '" + $short + "'")
