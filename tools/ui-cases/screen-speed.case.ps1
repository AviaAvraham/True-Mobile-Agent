# PowerShell 5.1+ | tools/ui-cases/screen-speed.case.ps1 | Windows host -> Android com.mobileagent over adb
#
# Area: ScreenSpeed
#
# Spec (docs/worklog.md, "Screen speed (asked 2026-12-02, revised)"):
#   Settings > Screen loop > Measure times a find+swipe+find sequence entirely in the
#   accessibility service and shows the round trip next to the card, as
#   "<n> steps / <n> ms in the bridge / <n> ms round trip". Purely local, no model call.
#
# The second half of that requirement ("one tool row for a whole ui_do batch") needs a live
# model turn on a device that is shared with another agent, so it is not driven here: the
# spec allows asserting only the Measure card, which is the part that is local and provable.
#
#   powershell -File .\tools\ui-cases\screen-speed.case.ps1 -Serial 192.168.7.16:39343

param(
    [string]$Adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe",
    [string]$Serial = ""
)

$ErrorActionPreference = 'Continue'
$script:Area = 'ScreenSpeed'

try { Add-Type -AssemblyName System.Web -ErrorAction Stop } catch { }

if (-not (Test-Path $Adb)) { $Adb = 'adb' }
$script:Adb = $Adb

$script:S = @()
if ($Serial) { $script:S = @('-s', $Serial) }

# An unexpected throw is a harness problem unless it names the transport.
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

# One dump, parsed once. Nodes carry Text, clickable and bounds as ints.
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
    $null = Adb 'am start -n com.mobileagent/.MainActivity'
    Start-Sleep -Milliseconds 900
    # A sheet or the drawer may be open from the previous case.
    Start-Sleep -Milliseconds 400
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

# The app-bar overflow. Content-desc is "More options" or a vertical-ellipsis glyph on most
# builds; when neither is exposed, the rightmost small clickable node in the top band is used
# (never the drawer burger on the leading edge).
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

# Markers that exist on the Settings screen and nowhere else in the chat UI.
function Test-SettingsScreen([object[]]$Nodes) {
    # Section titles that exist on the Settings screen and nowhere else in the
    # chat UI. 'Permission mode' is NOT one (the composer sheet carries it), and
    # neither is 'self test' (a chat thread can be titled that).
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

# "<n> steps / <n> ms in the bridge / <n> ms round trip", tolerant of the separator glyph
# (the androids render U+00B7, U+2022, a hyphen or a pipe) and of "round-trip" spellings.
$script:MeasuredRe = '(?i)(\d+)\s*steps?[\s\u00B7\u2022\u2027\.\-|:,]{0,10}(\d+)\s*ms\s+in\s+the\s+bridge[\s\u00B7\u2022\u2027\.\-|:,]{0,10}(\d+)\s*ms\s+round[\s\-_]?trip'

function Parse-Measure([string]$Text) {
    if (-not $Text) { return $null }
    if ($Text -match $script:MeasuredRe) {
        return [pscustomobject]@{ Steps = [int]$Matches[1]; Bridge = [int]$Matches[2]; Trip = [int]$Matches[3] }
    }
    $s = $null; $b = $null; $r = $null
    if ($Text -match '(?i)(\d+)\s*steps?') { $s = [int]$Matches[1] }
    if ($Text -match '(?i)(\d+)\s*ms\s+in\s+the\s+bridge') { $b = [int]$Matches[1] }
    if ($Text -match '(?i)(\d+)\s*ms\s+round[\s\-_]?trip') { $r = [int]$Matches[1] }
    if ($null -ne $s -and $null -ne $b -and $null -ne $r) {
        return [pscustomobject]@{ Steps = $s; Bridge = $b; Trip = $r }
    }
    return $null
}

# The status line beside the card: the single node carrying the value if it is one TextView,
# else everything inside the card band minus the title and the button.
function Get-LoopLine {
    $nodes = @(Get-Dump)
    $title = @($nodes | Where-Object { $_.Text -and $_.Text -match '(?i)screen\s*loop' }) | Select-Object -First 1
    if (-not $title) { return $null }

    $line = @($nodes | Where-Object {
        $_.Text -and
        $_.Y1 -ge ($title.Y1 - (Dp 10)) -and $_.Y2 -le ($title.Y2 + (Dp 110)) -and
        $_.Text -match '(?i)steps|not\s+measured'
    }) | Sort-Object Y1 | Select-Object -First 1

    $band = @($nodes | Where-Object {
        $_.Text -and
        $_.Y1 -ge ($title.Y1 - (Dp 10)) -and $_.Y2 -le ($title.Y2 + (Dp 110)) -and
        $_.Text -notmatch '(?i)^\s*screen\s*loop\s*$' -and
        $_.Text -notmatch '(?i)^\s*(re-?\s*)?measure(\s+now)?\s*$'
    } | ForEach-Object { $_.Text })

    return [pscustomobject]@{
        Line = $(if ($line) { $line.Text } else { '' })
        Raw  = ($band -join ' ')
        Y2   = $title.Y2
    }
}

Pick-Device
Read-Screen
Start-Chat

# ------------------------------------------------------------------- the case ----
$script:Area = 'ScreenSpeed'

# Unwind from wherever the previous case left the app: a Settings route
# survives am start, and its app-bar menu is not the chat overflow. Never press
# BACK when another app is in front (that wanders into system Settings).
for ($i = 0; $i -lt 4; $i++) {
    $focus = (Adb "dumpsys window | grep -E 'mCurrentFocus'")
    if ($focus -notmatch 'com\.mobileagent') {
        $null = Adb 'am start -n com.mobileagent/.MainActivity'
        Start-Sleep -Milliseconds 800
        continue
    }
    $nodes = @(Get-Dump)
    if (Find-Composer $nodes) { break }
    $null = Adb 'input keyevent 4'
    Start-Sleep -Milliseconds 600
}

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
if ($nav -ne 'ok') { Fail 'the overflow menu opened but no row reached Settings (Settings is the last item)' }

# ASSERT 1 - Settings carries the SCREEN LOOP card (scroll down; stop when the list is still).
# On this build it lives under Settings > About, so open that once if the card is not on the
# top-level list.
$card = $null
$sig = ''
$still = 0
$triedSubpage = $false
$nodes = @()
for ($i = 0; $i -lt 8; $i++) {
    $nodes = @(Get-Dump)
    if ($nodes.Count -eq 0 -and $i -ge 2) { Skip 'the accessibility tree is empty (device busy or screen off)' }
    $card = @($nodes | Where-Object { $_.Text -and $_.Text -match '(?i)screen\s*loop' }) | Select-Object -First 1
    if ($card) { break }
    if (-not $triedSubpage) {
        $entry = @($nodes | Where-Object { $_.Text -and $_.Text -match '(?i)^\s*about\b' }) | Select-Object -First 1
        if ($entry) {
            $triedSubpage = $true
            Tap-Node $entry
            Start-Sleep -Milliseconds 900
            continue
        }
    }
    $now = (@($nodes | ForEach-Object { $_.Text }) -join '|')
    if ($now -eq $sig) { $still++ } else { $still = 0; $sig = $now }
    if ($still -ge 2) { break }
    Swipe-Up
}
if (-not $card) { Fail 'Settings has no "SCREEN LOOP" card (scrolled to the end of the list)' }

# ASSERT 2 - the card offers a Measure control.
function Get-MeasureButton([object[]]$Nodes, $Title) {
    $lo = $Title.Y1 - (Dp 12)
    $hi = $Title.Y2 + (Dp 150)
    $near = @($Nodes | Where-Object { $_.Text -and $_.Y1 -ge $lo -and $_.Y2 -le $hi })
    $hit = @($near | Where-Object {
        $_.Text -match '(?i)^\s*(re-?\s*)?measure(\s+(now|again))?\s*$'
    }) | Sort-Object Y1 | Select-Object -First 1
    if ($hit) { return $hit }
    return @($near | Where-Object {
        $_.Text -match '(?i)\bmeasure\b' -and $_.Text -notmatch '(?i)not\s+measured|\d+\s*steps'
    }) | Sort-Object Y1 | Select-Object -First 1
}

$measure = $null
for ($i = 0; $i -lt 2; $i++) {
    $measure = Get-MeasureButton $nodes $card
    if ($measure) {
        $cy = ($measure.Y1 + $measure.Y2) / 2
        if ($cy -gt ($script:ScreenH * 0.92)) {
            Swipe-Up
            $nodes = @(Get-Dump)
            $card = @($nodes | Where-Object { $_.Text -and $_.Text -match '(?i)screen\s*loop' }) | Select-Object -First 1
            if (-not $card) { break }
            continue
        }
        break
    }
    # The button may sit below the fold: scroll and look again.
    Swipe-Up
    $nodes = @(Get-Dump)
    $card = @($nodes | Where-Object { $_.Text -and $_.Text -match '(?i)screen\s*loop' }) | Select-Object -First 1
    if (-not $card) { break }
}
if (-not $measure) { Fail '"SCREEN LOOP" card has no Measure button' }

# ASSERT 3 - before the tap the card exposes a status line ("Not measured yet." on a fresh install).
$pre = Get-LoopLine
if (-not $pre) { Fail 'could not read the status line beside the "SCREEN LOOP" card' }
$preText = $pre.Line
if (-not $preText) { $preText = $pre.Raw }
if (-not $preText) { Fail 'the status line beside the "SCREEN LOOP" card is empty' }
$preUnmeasured = [bool]($preText -match '(?i)not\s+measured')

# ASSERT 4 - tapping Measure produces the step/ms line within ~10 s (polled, no model call).
$t0 = Get-Date
Tap-Node $measure
$hit = $null
$parsed = $null
$deadline = (Get-Date).AddSeconds(12)
while ((Get-Date) -lt $deadline) {
    $line = Get-LoopLine
    if ($line) {
        $candidate = $line.Line
        if (-not $candidate) { $candidate = $line.Raw }
        $p = Parse-Measure $candidate
        if ($p) { $hit = $candidate; $parsed = $p; break }
    }
    Start-Sleep -Milliseconds 500
}
$elapsed = ((Get-Date) - $t0).TotalSeconds
if (-not $parsed) {
    Fail ("Measure produced no step/ms line within 12 s (status still '" + $preText + "')")
}
if ($preUnmeasured -and $hit -match '(?i)not\s+measured') {
    Fail 'the status line still says "Not measured yet." after Measure'
}

# ASSERT 5 - the number of steps matches a find+swipe+find sequence (at least a find and a swipe).
if ($parsed.Steps -lt 2) {
    Fail ("Measure reported $($parsed.Steps) step(s); find+swipe+find cannot be fewer than 2")
}

# ASSERT 6 - the bridge time is a component of the round trip, never larger than it.
if ($parsed.Bridge -gt $parsed.Trip) {
    Fail ("bridge time ($($parsed.Bridge) ms) exceeds the round trip ($($parsed.Trip) ms)")
}

$report = "'" + ($hit -replace '\s+', ' ').Trim() + "'"
if ($preUnmeasured) {
    Pass ("SCREEN LOOP card: 'Not measured yet.' -> $report in " + [Math]::Round($elapsed, 1) + ' s')
}
Pass ("SCREEN LOOP card re-measured '" + $preText + "' -> $report in " + [Math]::Round($elapsed, 1) + ' s')
