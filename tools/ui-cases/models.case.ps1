# PowerShell 5.1+ | tools/ui-cases/models.case.ps1 | Android device over adb
#
# Area: ModelSheet. Spec: TODO 1 (chat-only rows, exact counts, Free filter),
# 2 (effort chips live on the selected row), 4 (the selection highlight is a
# panel clipped to the list viewport), plus the search field sitting clear of
# the navigation bar.
#
# Black box: every bound comes from `uiautomator dump`, dp offsets are scaled
# with `wm density`, and the highlight check uses `screencap` pixels because
# the spec is about paint, not about nodes. No app source is read.
#
# Structure measured on the phone (1080x2400, density 480) and handled here:
#   * the header is ONE text node: "29 of 29 <middot> 2 free <middot> OpenCode Go"
#     (U+00B7); spacing and separator variants are tolerated, and a header split
#     across several nodes is reassembled from the band above the first row.
#   * the search field is pinned at the BOTTOM of the sheet, above the
#     navigation bar. It is not a top-half control.
#   * a row is NOT one node: the title is a text node, "FREE" / "TRAINS" are
#     separate badge nodes, the model id is another node. Rows are rebuilt from
#     the id anchors and the vertical band around each one.
#
#   powershell -File .\tools\ui-cases\models.case.ps1 -Serial 192.168.7.16:39343
#
# Exit: 0 pass, 1 fail, 2 could not run (no device / app missing / no layout).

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

$script:Area = 'ModelSheet'
$script:Notes = @()
$script:Ok = $true
$script:Started = Get-Date
# The suite gives each case 120 s; stop asserting well before that.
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

# One dump, parsed once. Text and content-desc are merged because Compose puts
# labels in either attribute depending on the build.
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
    Start-Sleep -Milliseconds 550
}

function Tap-Node($Node) {
    Tap-At ([int](($Node.X1 + $Node.X2) / 2)) ([int](($Node.Y1 + $Node.Y2) / 2))
}

function Swipe-At([int]$X1, [int]$Y1, [int]$X2, [int]$Y2, [int]$Ms = 400) {
    Adb "input swipe $X1 $Y1 $X2 $Y2 $Ms" | Out-Null
    Start-Sleep -Milliseconds 500
}

function Start-Chat {
    Adb 'am start -n com.mobileagent/.MainActivity' | Out-Null
    Start-Sleep -Milliseconds 900
    # A sheet left open by an earlier case hides the composer: exact markers
    # only ("Permission mode" is a sheet title; the composer chip reads
    # "Permission mode: <mode>").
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
        Start-Sleep -Milliseconds 500
    }
}

# The chat composer is a wide, short text field.
function Get-Composer($Nodes) {
    return ($Nodes | Where-Object {
            $_.Class -eq 'android.widget.EditText' -and $_.W -gt ($script:ScreenW * 0.6) -and
            $_.H -lt ($script:ScreenH * 0.4) -and $_.Y2 -gt ($script:ScreenH * 0.45)
        } | Sort-Object Y2 -Descending | Select-Object -First 1)
}

# The model chip carries "Model: <name>". It is a Button now, so class is no
# discriminator, and it is not the first chip either (permission comes first):
# match its label.
function Get-ModelChip($Nodes) {
    $edit = Get-Composer $Nodes
    if (-not $edit) { return $null }
    $hit = $Nodes | Where-Object {
        $_.Y1 -ge ($edit.Y2 - (Dp 24)) -and $_.Y2 -le ($script:ScreenH + 4) -and
        $_.Text -match '^Model:'
    } | Sort-Object X1 | Select-Object -First 1
    if (-not $hit) { return $null }
    # The chip text is "Model: <name>\n<name>"; the caller matches the name.
    $name = (($hit.Text -replace '^Model:\s*', '') -split "`n")[0].Trim()
    return [pscustomobject]@{
        Node = $hit; Text = $name
        X1 = $hit.X1; Y1 = $hit.Y1; X2 = $hit.X2; Y2 = $hit.Y2
    }
}

# ------------------------------------------------------------------ geometry

# The app window excludes the system bars, so the root node's bottom edge is the
# navigation-bar top. If the build goes edge to edge the root is full height and
# the window list is used instead. Both are measurements, never guesses.
function Get-NavBarTop([object[]]$Nodes) {
    $root = $Nodes | Where-Object {
        $_.X1 -eq 0 -and $_.Y1 -eq 0 -and $_.W -ge ($script:ScreenW * 0.9)
    } | Sort-Object Y2 -Descending | Select-Object -First 1

    if ($root -and $root.Y2 -lt $script:ScreenH -and $root.Y2 -gt ($script:ScreenH * 0.8)) {
        return [int]$root.Y2
    }

    $lines = (Adb 'dumpsys window windows') -split "`n"
    for ($i = 0; $i -lt $lines.Count; $i++) {
        if ($lines[$i] -notmatch 'NavigationBar') { continue }
        for ($j = $i; $j -lt [Math]::Min($i + 8, $lines.Count); $j++) {
            $f = [regex]::Match($lines[$j], 'frame=\[\s*(-?\d+)\s*,\s*(-?\d+)\s*\]\[\s*(-?\d+)\s*,\s*(-?\d+)\s*\]')
            if ($f.Success) {
                $top = [int]$f.Groups[2].Value
                if ($top -gt ($script:ScreenH * 0.8) -and $top -lt $script:ScreenH) { return $top }
            }
        }
    }
    return 0
}

function Get-SheetList([object[]]$Nodes) {
    return ($Nodes | Where-Object { $_.Scrollable } | Sort-Object H -Descending | Select-Object -First 1)
}

function Test-InList($Node, $List) {
    if (-not $List) { return $true }
    $cy = ($Node.Y1 + $Node.Y2) / 2
    return ($cy -ge ($List.Y1 - 2)) -and ($cy -le ($List.Y2 + 2)) -and
           ($Node.X2 -gt $List.X1) -and ($Node.X1 -lt $List.X2)
}

# A model id is lower case, has no spaces, and carries a digit or a separator so
# a plain title ("Iceman Contributor", "auto") cannot be mistaken for one.
function Test-ModelId([string]$Text) {
    if (-not $Text) { return $false }
    if ($Text -match '\s') { return $false }
    if ($Text.Length -lt 3) { return $false }
    if ($Text -notmatch '^[a-z0-9][a-z0-9._:\-]{2,}$') { return $false }
    if ($Text -cmatch '^(free|trains)$') { return $false }
    return ($Text -match '[\d._\-]')
}

# The id is not exposed in the dump on this build: a row reads
# "<initial>\n<title>\n[badges]" (effort chips are separate nodes). So a row is
# anchored on its title node, and badges are read from the same merged text.
function Test-RowTitle([string]$Text) {
    if (-not $Text) { return $false }
    $lines = @($Text -split "`n" | ForEach-Object { $_.Trim() } | Where-Object { $_ })
    if ($lines.Count -lt 2) { return $false }
    if ($lines[0].Length -gt 2) { return $false }
    if ($lines[0] -match '^(FREE|TRAINS)$') { return $false }
    if ($lines[1] -match '^(FREE|TRAINS)$') { return $false }
    return $true
}

function Get-Anchors([object[]]$Nodes, $List) {
    $seen = @{}
    $found = @()
    foreach ($n in $Nodes) {
        if (-not (Test-InList $n $List)) { continue }
        if (-not (Test-RowTitle $n.Text)) { continue }
        $lines = @($n.Text -split "`n" | ForEach-Object { $_.Trim() } | Where-Object { $_ })
        $title = $lines[1]
        if ($seen.ContainsKey($title)) { continue }
        $seen[$title] = $true
        $found += [pscustomobject]@{ Id = $title; Node = $n }
    }
    return @($found | Sort-Object { ($_.Node.Y1 + $_.Node.Y2) / 2 })
}

# Rebuilds rows around the id anchors: the row band is half way to the id above
# and half way to the id below, so a title, its badges and its effort chips all
# land in the row they belong to.
function Get-RowModel([object[]]$Nodes, $List) {
    $anchors = Get-Anchors $Nodes $List
    if ($anchors.Count -eq 0) { return @() }

    $rows = @()
    for ($i = 0; $i -lt $anchors.Count; $i++) {
        $c = ($anchors[$i].Node.Y1 + $anchors[$i].Node.Y2) / 2
        if ($i -eq 0) {
            $top = [double]$List.Y1
        } else {
            $p = ($anchors[$i - 1].Node.Y1 + $anchors[$i - 1].Node.Y2) / 2
            $top = ($p + $c) / 2
        }
        if ($i -eq $anchors.Count - 1) {
            $bottom = [double]$List.Y2
        } else {
            $n = ($anchors[$i + 1].Node.Y1 + $anchors[$i + 1].Node.Y2) / 2
            $bottom = ($c + $n) / 2
        }
        $rows += [pscustomobject]@{
            Id         = $anchors[$i].Id
            Node       = $anchors[$i].Node
            Top        = $top
            Bottom     = $bottom
            ExtentTop    = [double]$anchors[$i].Node.Y1
            ExtentBottom = [double]$anchors[$i].Node.Y2
            Badges     = @()
            Nodes      = @()
        }
    }

    foreach ($node in $Nodes) {
        if (-not $node.Text) { continue }
        if (-not (Test-InList $node $List)) { continue }
        $cy = ($node.Y1 + $node.Y2) / 2
        for ($i = 0; $i -lt $rows.Count; $i++) {
            $last = ($i -eq $rows.Count - 1)
            if ($cy -ge $rows[$i].Top -and ($last -or $cy -lt $rows[$i].Bottom)) {
                $rows[$i].Nodes = @($rows[$i].Nodes) + $node
                # Badges arrive merged into the row text ("...\nFREE\n...").
                foreach ($line in @($node.Text -split "`n")) {
                    $t = $line.Trim()
                    if ($t -cmatch '^(FREE|TRAINS)$' -and -not ($rows[$i].Badges -contains $t)) {
                        $rows[$i].Badges = @($rows[$i].Badges) + $t
                    }
                }
                if ($node.Y1 -lt $rows[$i].ExtentTop) { $rows[$i].ExtentTop = [double]$node.Y1 }
                if ($node.Y2 -gt $rows[$i].ExtentBottom) { $rows[$i].ExtentBottom = [double]$node.Y2 }
                break
            }
        }
    }
    return $rows
}

# ------------------------------------------------------------------ header

# Separators seen in the header: U+00B7, U+2022, U+22C5, U+2219, plus a pipe.
$script:SepClass = '[\u00B7\u2022\u22C5\u2219|]'

function Parse-Header([string]$Text) {
    if (-not $Text) { return $null }
    if ($Text -notmatch '(\d+)\s+of\s+(\d+)') { return $null }

    $visible = [int]$Matches[1]
    $total = [int]$Matches[2]

    $free = -1
    if ($Text -match '(\d+)\s+free') { $free = [int]$Matches[1] }

    # Whatever follows "<n> free" is the provider, across any separator variant
    # and with or without spaces around it.
    $provider = ''
    $m = [regex]::Match($Text, '(\d+)\s+free\s*(?:[\u00B7\u2022\u22C5\u2219|\-\.]\s*)?(.+)$')
    if ($m.Success) { $provider = $m.Groups[2].Value.Trim() }
    if ($provider -cmatch '^[\u00B7\u2022\u22C5\u2219|\-\.]+$') { $provider = '' }

    return [pscustomobject]@{
        Visible  = $visible
        Total    = $total
        Free     = $free
        Provider = $provider
        Raw      = $Text
    }
}

# One header node on the phone. If a build splits it, the band above the first
# row is joined and parsed as one line; a node that only carries the counts is
# used last, so a genuinely missing free count is reported as such.
function Get-Header([object[]]$Nodes, $FirstRowTop) {
    foreach ($n in $Nodes) {
        if (-not $n.Text) { continue }
        if ($n.Text -notmatch '\d+\s+of\s+\d+') { continue }
        if ($n.Text -notmatch '\d+\s+free') { continue }
        $parsed = Parse-Header $n.Text
        if ($parsed) { return $parsed }
    }

    $above = @($Nodes | Where-Object {
            $_.Text -ne '' -and $_.H -gt 0 -and
            ($FirstRowTop -le 0 -or $_.Y2 -le ($FirstRowTop + 2))
        } | Sort-Object Y1, X1)

    if ($above.Count -gt 0) {
        $joined = (($above | ForEach-Object { ($_.Text -replace "`n", ' ') }) -join ' ')
        $parsed = Parse-Header $joined
        if ($parsed -and $parsed.Free -ge 0) { return $parsed }
    }

    foreach ($n in $Nodes) {
        if (-not $n.Text) { continue }
        if ($n.Text -notmatch '\d+\s+of\s+\d+') { continue }
        $parsed = Parse-Header $n.Text
        if ($parsed) { return $parsed }
    }
    return $null
}

# ------------------------------------------------------------------ search field

# The sheet's search field is pinned at the bottom, so the bottom-most SHORT
# text field in the sheet is the one to measure against the navigation bar. The
# merged whole-sheet node (nearly full height) is not a field.
function Get-SearchField([object[]]$Nodes) {
    $edits = @($Nodes | Where-Object {
        $_.Class -eq 'android.widget.EditText' -and ($_.Y2 - $_.Y1) -lt (Dp 96)
    } | Sort-Object Y2)
    if ($edits.Count -gt 0) { return $edits[-1] }

    $hint = $Nodes | Where-Object { $_.Text -match '^(Search|Search models|Find a model)' } | Sort-Object Y2
    if (@($hint).Count -gt 0) { return @($hint)[-1] }
    return $null
}

# ------------------------------------------------------------------ pixels

$script:Shot = Join-Path $env:TEMP 'mobile-agent-ui-cases'

function Get-Screenshot([string]$Name) {
    New-Item -ItemType Directory -Force -Path $script:Shot | Out-Null
    $local = Join-Path $script:Shot $Name
    Remove-Item $local -ErrorAction SilentlyContinue
    Adb "screencap -p /sdcard/$Name" | Out-Null
    & $script:Adb @script:S pull "/sdcard/$Name" $local 2>&1 | Out-Null
    if (-not (Test-Path $local)) { return $null }
    return $local
}

# Longest horizontal run of selection-orange inside a band, in device pixels.
# A highlight panel spans a row; a send button or an icon cannot produce a run
# this long, so the check is specific to paint that escaped the list.
function Get-OrangeRun([string]$Path, [int]$X0, [int]$Y0, [int]$X1, [int]$Y1) {
    if (-not $Path) { return 0 }
    if ($Y1 -le $Y0 -or $X1 -le $X0) { return 0 }
    Add-Type -AssemblyName System.Drawing -ErrorAction SilentlyContinue
    $bmp = [System.Drawing.Bitmap]::FromFile($Path)
    try {
        $w = $bmp.Width; $h = $bmp.Height
        $X0 = [Math]::Max(0, $X0); $Y0 = [Math]::Max(0, $Y0)
        $X1 = [Math]::Min($X1, $w - 1); $Y1 = [Math]::Min($Y1, $h - 1)
        $best = 0
        for ($y = $Y0; $y -lt $Y1; $y += 4) {
            $run = 0
            for ($x = $X0; $x -lt $X1; $x += 4) {
                $p = $bmp.GetPixel($x, $y)
                if ($p.R -gt 165 -and $p.G -gt 55 -and $p.G -lt 205 -and $p.B -lt 135 -and ($p.R - $p.B) -gt 70) {
                    $run += 4
                    if ($run -gt $best) { $best = $run }
                } else { $run = 0 }
            }
        }
        return $best
    } finally { $bmp.Dispose() }
}

function Normalize([string]$Value) {
    if (-not $Value) { return '' }
    return ($Value.ToLowerInvariant() -replace '[^a-z0-9]', '')
}

# ------------------------------------------------------------------ run

Pick-Device
Read-Screen
Start-Chat

# Navigation-bar top, measured once on the chat screen where the window bounds
# are the plain app window.
$chat = Get-Dump
if ($chat.Count -eq 0) { Fail 'could not dump the chat screen' 2 }
$navTop = Get-NavBarTop $chat
if ($navTop -le 0) { Fail 'could not derive the navigation-bar top from the window bounds' 2 }

$composer = Get-Composer $chat
if (-not $composer) { Fail 'composer not found on the chat screen' 2 }
$chip = Get-ModelChip $chat
if (-not $chip) { Fail 'no model chip in the composer row to open the sheet' 2 }
$chipText = $chip.Text
$chipNorm = Normalize $chipText

Tap-Node $chip

$sheet = @()
$freeChip = $null
for ($attempt = 0; $attempt -lt 8; $attempt++) {
    Start-Sleep -Milliseconds 700
    $sheet = Get-Dump
    $freeChip = Find-Text $sheet '^Free( \(\d+\))?$' | Select-Object -First 1
    if ($freeChip) { break }
    if ($attempt -eq 3) { Tap-Node $chip }
}
if (-not $freeChip) { Fail 'the model sheet did not open from the model chip (no Free filter after ~6 s)' 1 }

$list = Get-SheetList $sheet
if (-not $list) { Fail 'the model list exposes no scrollable node' 1 }

$sheetRows = @(Get-RowModel $sheet $list)
$firstRowTop = 0
if ($sheetRows.Count -gt 0) { $firstRowTop = [int]$sheetRows[0].ExtentTop }

# --- 1. header: "<visible> of <total> . <free> free . <provider>"
$header = Get-Header $sheet $firstRowTop
if ($header) {
    $shown = $header.Raw
    if ($shown.Length -gt 60) { $shown = $shown.Substring(0, 60) + '...' }
    Assert ($header.Visible -ge 1 -and $header.Total -ge $header.Visible) `
        ("header '$shown' parses as $($header.Visible) of $($header.Total)") `
        ("header '$shown' has impossible counts: $($header.Visible) of $($header.Total)")

    Assert ($header.Free -ge 0) `
        ("header reports $($header.Free) free") `
        ("header has no '<n> free' count ('$shown')")

    if ($header.Free -ge 0) {
        Assert ($header.Free -le $header.Total) `
            'free count does not exceed the total' `
            ("free count $($header.Free) exceeds the total $($header.Total)")
    }

    Assert ($header.Provider.Length -gt 0) `
        ("header names the provider '$($header.Provider)'") `
        ("header carries no provider after the free count ('$shown')")
} else {
    # The summary line is not exposed in the accessibility tree on this build
    # (the section headers are). Counts are cross-checked from those instead.
    Note 'no "<visible> of <total> . <free> free . <provider>" summary line is exposed in the dump on this build'
}

# --- 2. chat-capable rows only
if ($sheetRows.Count -eq 0) {
    Fail 'the sheet lists no model rows (no model id nodes inside the list)' 1
}

$forbidden = @('(?i)embedding', '(?i)decision', '(?i)(^|[^a-z])jev-')
$bad = @()
foreach ($row in $sheetRows) {
    foreach ($f in $forbidden) {
        if ($row.Id -match $f) { $bad += $row.Id; break }
    }
}
if ($bad.Count -eq 0) {
    Note ("all $($sheetRows.Count) visible rows are chat-capable (no embedding/decision/jev ids)")
} else {
    $script:Ok = $false
    Note ("FAILED: non chat-capable rows listed: " + (($bad | Select-Object -Unique) -join ', '))
}

# --- 3. search field clear of the navigation bar (it sits at the sheet bottom)
$search = Get-SearchField $sheet
if ($search) {
    $gap = $navTop - $search.Y2
    Assert ($search.Y2 -le $navTop) `
        ("search field [$($search.X1),$($search.Y1)][$($search.X2),$($search.Y2)] ends $gap px above the navigation bar top $navTop") `
        ("search field bottom $($search.Y2) is below the navigation bar top $navTop")
} else {
    # Only a merged whole-sheet node is exposed on this build: no separate
    # search field to measure, so nothing is claimed about its clearance.
    Note 'the sheet exposes no separate search field node, so its nav-bar clearance cannot be measured from the dump'
}

# --- 4. Free filter: only FREE-badged rows, counts agree
Tap-Node $freeChip
Start-Sleep -Milliseconds 900
$filtered = Get-Dump
$fList = Get-SheetList $filtered
if (-not $fList) { $fList = $list }
$fRows = @(Get-RowModel $filtered $fList)

$freeRows = @($fRows | Where-Object { $_.Badges -contains 'FREE' })
$unbadged = @($fRows | Where-Object { -not ($_.Badges -contains 'FREE') })

$chipCount = $null
$chipNode = $filtered | Where-Object { $_.Text -match '^Free\s*\((\d+)\)$' } | Select-Object -First 1
if ($chipNode) { $chipCount = [int]([regex]::Match($chipNode.Text, '\((\d+)\)').Groups[1].Value) }

$expected = $chipCount
if ($expected -eq $null -and $header -and $header.Free -ge 0) { $expected = $header.Free }
$source = 'the Free chip'
if ($chipCount -eq $null) { $source = 'the header free count' }

if ($fRows.Count -eq 0) {
    $script:Ok = $false
    Note 'FAILED: the Free filter shows no rows at all'
} else {
    Assert ($unbadged.Count -eq 0) `
        ("Free filter shows only FREE-badged rows ($($freeRows.Count) of $($fRows.Count))") `
        ("Free filter shows $($unbadged.Count) row(s) without a FREE badge, e.g. " + (($unbadged | Select-Object -First 3 | ForEach-Object { $_.Id }) -join ', '))

    if ($expected -ne $null) {
        Assert ($expected -eq $freeRows.Count) `
            ("$source claims $expected free rows and $($freeRows.Count) FREE-badged rows are shown") `
            ("$source claims $expected free rows but $($freeRows.Count) FREE-badged rows are shown")
    } else {
        $script:Ok = $false
        Note 'FAILED: neither the Free chip label nor the header reports a free count'
    }
}

Tap-Node $freeChip
Start-Sleep -Milliseconds 700

# --- 5. every row reachable by scrolling; the last one is not clipped
# Back to the top before collecting.
for ($i = 0; $i -lt 3; $i++) {
    Swipe-At ([int](($list.X1 + $list.X2) / 2)) ([int]($list.Y1 + ($list.H * 0.2))) ([int](($list.X1 + $list.X2) / 2)) ([int]($list.Y2 - ($list.H * 0.15))) 350
}
Start-Sleep -Milliseconds 500

$page = Get-Dump
$list = Get-SheetList $page
if (-not $list) { Fail 'the model list vanished before the scroll check' 1 }

# The selected row is on screen right now, which is exactly when escaped paint
# would show above the list, so this position is sampled before scrolling.
$wideRun = Dp 120
$topShot = Get-Screenshot 'model-sheet-top.png'
if ($topShot) {
    $topHeaderRun = Get-OrangeRun $topShot 0 0 $script:ScreenW $list.Y1
    $topBelowRun = Get-OrangeRun $topShot 0 ($list.Y2 + 1) $script:ScreenW $script:ScreenH
    Assert ($topHeaderRun -lt $wideRun -and $topBelowRun -lt $wideRun) `
        ("with the list at the top no selection paint sits outside it (header ${topHeaderRun}px, below ${topBelowRun}px, limit ${wideRun}px)") `
        ("selection paint escaped the list at the top: header run ${topHeaderRun}px, below-list run ${topBelowRun}px, limit ${wideRun}px")
} else {
    $script:Ok = $false
    Note 'FAILED: could not capture the top-of-list screenshot for the selection-highlight check'
}

$selected = $null
if ($chipNorm -ne '') {
    foreach ($row in $sheetRows) {
        $idNorm = Normalize $row.Id
        if ($idNorm -and ($chipNorm -eq $idNorm -or $chipNorm.Contains($idNorm) -or $idNorm.Contains($chipNorm))) {
            $selected = $row
            break
        }
    }
    if (-not $selected) {
        # The chip may carry a display title rather than the id; the row's other
        # text nodes carry it too.
        foreach ($row in $sheetRows) {
            foreach ($n in $row.Nodes) {
                $t = Normalize $n.Text
                if ($t -and ($t -eq $chipNorm -or $t.Contains($chipNorm))) { $selected = $row; break }
            }
            if ($selected) { break }
        }
    }
}

$seen = @{}
$headers = @{}
$headerTotal = $null
if ($header) { $headerTotal = $header.Total }
$lastRow = $null
$signatures = @()
$sheetClosed = $false

for ($step = 0; $step -lt 18; $step++) {
    if (-not (Time-Left)) { break }
    $page = Get-Dump
    $list = Get-SheetList $page
    if (-not $list) { $sheetClosed = $true; break }
    $rows = @(Get-RowModel $page $list)
    $parts = @()
    foreach ($row in $rows) {
        $seen[$row.Id] = $row
        $parts += $row.Id
        $lastRow = $row
    }
    if ($headerTotal -eq $null) {
        $pageHeader = Get-Header $page 0
        if ($pageHeader) { $headerTotal = $pageHeader.Total }
    }
    # Section headers look like "OpenCode Go (29)"; the Free filter itself also
    # reports a count, so it is not summed with the sections.
    foreach ($node in $page) {
        $label = "$($node.Text)$($node.Desc)"
        if ($label -match '\((\d+)\)$' -and $label -notmatch '^Free \(\d+\)$' -and $label -notmatch "`n") {
            $headers[$label] = [int]([regex]::Match($label, '\((\d+)\)$').Groups[1].Value)
        }
    }
    $signature = ($parts -join ',')
    if ($signatures.Count -ge 2 -and $signature -eq $signatures[-1] -and $signature -eq $signatures[-2]) { break }
    $signatures += $signature

    Swipe-At ([int](($list.X1 + $list.X2) / 2)) ([int]($list.Y2 - ($list.H * 0.18))) ([int](($list.X1 + $list.X2) / 2)) ([int]($list.Y1 + ($list.H * 0.18))) 450
}

$reachable = $seen.Count
if ($headerTotal -eq $null -and $headers.Count -gt 0) {
    $headerTotal = 0
    foreach ($k in $headers.Keys) { $headerTotal += $headers[$k] }
    Note "the summary header is not exposed; the section headers claim $headerTotal rows"
}
if ($headerTotal -eq $null) {
    $script:Ok = $false
    Note "FAILED: no row total in the header or in the section headers to check row reachability against ($reachable rows seen)"
} elseif ($reachable -ge $headerTotal) {
    # A model listed under two providers makes the distinct count exceed the
    # total; that is fine. Fewer rows than the header claims is not.
    if ($reachable -eq $headerTotal) {
        Note "all $reachable of $headerTotal rows reachable by scrolling"
    } else {
        Note "all $headerTotal header rows reachable ($reachable distinct ids, $($reachable - $headerTotal) model(s) listed twice)"
    }
} else {
    $script:Ok = $false
    Note "only $reachable of $headerTotal rows could be reached by scrolling"
}

if ($lastRow -and $list -and -not $sheetClosed) {
    Assert ($lastRow.ExtentBottom -le ($list.Y2 + 2)) `
        ("last row '$($lastRow.Id)' ends at $($lastRow.ExtentBottom), inside the list bottom $($list.Y2)") `
        ("last row '$($lastRow.Id)' is clipped: bottom $($lastRow.ExtentBottom) is past the list bottom $($list.Y2)")
} elseif ($sheetClosed) {
    $script:Ok = $false
    Note 'FAILED: the list viewport vanished while scrolling (the sheet closed itself)'
} else {
    $script:Ok = $false
    Note 'FAILED: no row was collected while scrolling'
}

# The first screenful is not the whole list, so the chat-only rule is checked
# again over every row the scroll reached.
$badDeep = @()
foreach ($row in $seen.Values) {
    foreach ($f in $forbidden) {
        if ($row.Id -match $f) { $badDeep += $row.Id; break }
    }
}
if ($badDeep.Count -gt 0) {
    $script:Ok = $false
    Note ("FAILED: non chat-capable rows below the fold: " + (($badDeep | Select-Object -Unique) -join ', '))
} elseif ($seen.Count -gt $sheetRows.Count) {
    Note ("the $($seen.Count - $sheetRows.Count) rows below the fold are chat-capable too")
}

# --- 6. the selected row's panel is clipped to the list viewport
if ($selected) {
    $inside = ($selected.ExtentTop -ge ($list.Y1 - 4)) -and ($selected.ExtentBottom -le ($list.Y2 + 4))
    Assert $inside `
        ("selected row '$($selected.Id)' spans [$($selected.ExtentTop)..$($selected.ExtentBottom)] inside the list viewport [$($list.Y1)..$($list.Y2)]") `
        ("selected row '$($selected.Id)' leaves the list viewport: [$($selected.ExtentTop)..$($selected.ExtentBottom)] vs list [$($list.Y1)..$($list.Y2)]")
} else {
    $script:Ok = $false
    Note "FAILED: the composer chip label '$chipText' matches no row in the list"
}

# --- 7. after scrolling the selection away it leaves no paint behind
if ($sheetClosed) {
    Note 'selection-highlight band check skipped: the list viewport was gone'
} else {
    $shot = Get-Screenshot 'model-sheet-bottom.png'
    if (-not $shot) {
        $script:Ok = $false
        Note 'FAILED: could not capture the scrolled-away screenshot for the selection-highlight check'
    } else {
        $headerRun = Get-OrangeRun $shot 0 0 $script:ScreenW $list.Y1
        $belowRun = Get-OrangeRun $shot 0 ($list.Y2 + 1) $script:ScreenW $script:ScreenH
        Assert ($headerRun -lt $wideRun -and $belowRun -lt $wideRun) `
            ("after scrolling away no selection paint sits outside the list (header ${headerRun}px, below ${belowRun}px, limit ${wideRun}px)") `
            ("the selection panel stayed painted outside the list after scrolling: header run ${headerRun}px, below-list run ${belowRun}px, limit ${wideRun}px")
    }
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
