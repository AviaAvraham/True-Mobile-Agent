# PowerShell 5.1+ | tools/perm-rows-proof.ps1 | Windows host driving an Android device over adb
#
# Black-box proof for the Settings permission rows: after the user grants
# Photos and Notifications from the rows' own buttons, both rows must flip
# to the ticked "granted" state while the app keeps running — no restart,
# no manual Refresh, no re-open. Locators come from `uiautomator dump`
# (PermRow exposes "Label: granted/not granted" semantics plus a
# trailing action button), never from hardcoded coordinates.
#
#   .\tools\perm-rows-proof.ps1
#   .\tools\perm-rows-proof.ps1 -Serial 192.168.7.16:37491
#
# Exit code: 0 both rows flipped, 1 anything failed.

[CmdletBinding()]
param(
    [string]$Serial = '192.168.7.16:37491',
    [string]$Adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
)

$ErrorActionPreference = 'Continue'
$AppId = 'com.mobileagent'
$Adb = if (Test-Path $Adb) { $Adb } else { 'adb' }
$TestRoot = Join-Path $env:TEMP 'mobile-agent-perm-proof'
$DumpPath = Join-Path $TestRoot 'window.xml'
New-Item -ItemType Directory -Force -Path $TestRoot | Out-Null

function AdbShell {
    param([string]$Command)
    return ((& $Adb -s $Serial shell $Command 2>$null) | Out-String)
}

function ConvertTo-Node {
    param($Element)
    $m = [regex]::Match($Element.GetAttribute('bounds'), '^\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]$')
    if (-not $m.Success) { return $null }
    [pscustomobject]@{
        Class = $Element.GetAttribute('class')
        Text  = $Element.GetAttribute('text')
        Desc  = $Element.GetAttribute('content-desc')
        ResId = $Element.GetAttribute('resource-id')
        Clickable = ($Element.GetAttribute('clickable') -eq 'true')
        X1 = [int]$m.Groups[1].Value; Y1 = [int]$m.Groups[2].Value
        X2 = [int]$m.Groups[3].Value; Y2 = [int]$m.Groups[4].Value
        CenterX = [int](([int]$m.Groups[1].Value + [int]$m.Groups[3].Value) / 2)
        CenterY = [int](([int]$m.Groups[2].Value + [int]$m.Groups[4].Value) / 2)
    }
}

function Get-Dump {
    for ($attempt = 0; $attempt -lt 8; $attempt++) {
        Remove-Item $DumpPath -ErrorAction SilentlyContinue
        AdbShell 'uiautomator dump /sdcard/window_dump.xml' | Out-Null
        & $Adb -s $Serial pull /sdcard/window_dump.xml $DumpPath 2>$null | Out-Null
        if (Test-Path $DumpPath) {
            try {
                $doc = New-Object System.Xml.XmlDocument
                $doc.Load($DumpPath)
                $nodes = @($doc.SelectNodes('//node') | ForEach-Object { ConvertTo-Node $_ } | Where-Object { $_ })
                if ($nodes.Count -ge 3) { return $nodes }
            } catch { }
        }
        Start-Sleep -Milliseconds 600
    }
    throw 'uiautomator dump kept failing'
}

function Tap-Node {
    param($Node_)
    AdbShell "input tap $($Node_.CenterX) $($Node_.CenterY)" | Out-Null
    Start-Sleep -Milliseconds 500
}

# A PermRow node. Two shapes arrive in the dump: the whole row as one
# merged semantics node ("Label: granted"), or a bare label node plus a
# trailing action button ("grant"/"granted").
function Get-PermRow {
    param($Nodes, [string]$Label)
    $merged = $Nodes | Where-Object { ("$($_.Text)$($_.Desc)" -match "^$([regex]::Escape($Label)): ") } |
        Select-Object -First 1
    if ($merged) { return @{ Label = $merged; Shape = 'merged' } }
    $bare = $Nodes | Where-Object { ("$($_.Text)$($_.Desc)".Trim() -eq $Label) } | Select-Object -First 1
    if ($bare) { return @{ Label = $bare; Shape = 'bare' } }
    return $null
}

# The row's trailing action button: the node whose text is exactly the
# given label inside the row's Y band.
function Get-RowAction {
    param($Nodes, $Row, [string]$Action)
    $band = $Row.Label.Y1 - 40
    $bandBottom = $Row.Label.Y2 + 40
    $hit = $Nodes | Where-Object {
        ($_.Y1 -ge $band) -and ($_.Y2 -le $bandBottom) -and
        (($_.Text.Trim() -eq $Action) -or ($_.Desc.Trim() -eq $Action))
    } | Sort-Object { $_.X2 } -Descending | Select-Object -First 1
    return $hit
}

# True when the row reads granted: merged label flipped, or the trailing
# action button changed from 'grant' to 'granted'.
function Test-RowGranted {
    param($Nodes, $Row)
    if ($Row.Shape -eq 'merged' -and "$($Row.Label.Text)$($Row.Label.Desc)" -match ': granted') {
        return 'merged semantics label reads granted'
    }
    if (Get-RowAction $Nodes $Row 'granted') { return "trailing action flipped to 'granted'" }
    return $null
}

# One bounded wait for the system permission dialog, then tap its Allow
# side. Prefers the explicit "allow all" wording of the media dialog.
function Grant-Dialog {
    $deadline = (Get-Date).AddSeconds(12)
    while ((Get-Date) -lt $deadline) {
        $nodes = Get-Dump
        $blob = { param($n) "$($n.Text)$($n.Desc)".Trim() }
        $candidates = @($nodes | Where-Object {
                ((& $blob $_) -match '(?i)^(允许|始终允许)') -or
                ((& $blob $_) -match '(?i)^allow' -and (& $blob $_) -notmatch '(?i)^don')
            })
        if ($candidates.Count -gt 0) {
            $pick = $candidates | Where-Object { (& $blob $_) -match '(?i)all' } | Select-Object -First 1
            if (-not $pick) { $pick = $candidates | Select-Object -First 1 }
            Write-Host ("dialog: tapping '" + (& $blob $pick) + "'")
            Tap-Node $pick
            return $true
        }
        Start-Sleep -Milliseconds 700
    }
    return $false
}

Write-Host "== permission-row flip proof on $Serial ==" -ForegroundColor Cyan

# ---- revoke both permissions so the rows start honest ---------------------
AdbShell "pm revoke $AppId android.permission.READ_MEDIA_IMAGES" | Out-Null
AdbShell "pm revoke $AppId android.permission.POST_NOTIFICATIONS" | Out-Null
Start-Sleep -Milliseconds 800
$media = (AdbShell "pm check-permission android.permission.READ_MEDIA_IMAGES $AppId").Trim()
$notif = (AdbShell "pm check-permission android.permission.POST_NOTIFICATIONS $AppId").Trim()
Write-Host "revoked: media=$media notifications=$notif"
if ($media -notmatch 'denied' -or $notif -notmatch 'denied') {
    Write-Host 'FAIL: could not revoke before the proof' -ForegroundColor Red
    exit 1
}

# Wake and keep the screen on (reversible, test-only).
$wake = (AdbShell 'dumpsys power') -split "`n" | Select-String 'mWakefulness='
if ($wake -and $wake.Line -notmatch 'Awake') {
    AdbShell 'input keyevent KEYCODE_WAKEUP' | Out-Null
    AdbShell 'wm dismiss-keyguard' | Out-Null
}
AdbShell 'svc power stayon true' | Out-Null

& $Adb -s $Serial logcat -c 2>$null | Out-Null

# ---- bring the app forward (no force-stop: MIUI drops the a11y binding) ----
AdbShell "am start -n $AppId/.MainActivity" | Out-Null
Start-Sleep -Milliseconds 1500

$nodes = Get-Dump
$menu = $nodes | Where-Object { ("$($_.Text)$($_.Desc)" -match 'Open navigation menu') } | Select-Object -First 1
if (-not $menu) { Write-Host 'FAIL: no navigation menu control' -ForegroundColor Red; exit 1 }
Tap-Node $menu
$nodes = Get-Dump
$settings = $nodes | Where-Object { ("$($_.Text)$($_.Desc)".Trim() -eq 'Settings') } |
    Sort-Object { $_.Y2 } -Descending | Select-Object -First 1
if (-not $settings) { Write-Host 'FAIL: Settings entry not found in the drawer' -ForegroundColor Red; exit 1 }
Tap-Node $settings
$nodes = Get-Dump
if (-not ($nodes | Where-Object { "$($_.Text)$($_.Desc)" -match 'All files access' })) {
    Write-Host 'FAIL: Settings screen did not open (no permission rows)' -ForegroundColor Red
    exit 1
}

$script:Failures = @()

function Test-RowFlip {
    param([string]$Label)

    # The row sits below the fold: scroll until its label is visible.
    $row = $null
    for ($attempt = 0; $attempt -lt 10 -and -not $row; $attempt++) {
        $nodes = Get-Dump
        $row = Get-PermRow $nodes $Label
        if ($row) { break }
        $scroll = $nodes | Where-Object { $_.Clickable -and ($_.Y2 - $_.Y1) -gt 800 } |
            Sort-Object { ($_.Y2 - $_.Y1) } -Descending | Select-Object -First 1
        if (-not $scroll) { break }
        $x = [int](($scroll.X1 + $scroll.X2) / 2)
        AdbShell "input swipe $x $([int]($scroll.Y2 - ($scroll.Y2 - $scroll.Y1) * 0.2)) $x $([int]($scroll.Y1 + ($scroll.Y2 - $scroll.Y1) * 0.2)) 400" | Out-Null
        Start-Sleep -Milliseconds 600
    }
    if (-not $row) {
        $script:Failures += "$Label row never became visible"
        return
    }

    # Before: the row must read not-granted, with a 'grant' action.
    $nodes = Get-Dump
    $row = Get-PermRow $nodes $Label
    $beforeMerged = ($row.Shape -eq 'merged' -and "$($row.Label.Text)$($row.Label.Desc)" -match ': not granted')
    $beforeAction = Get-RowAction $nodes $row 'grant'
    Write-Host ("row '$Label' before: merged=$beforeMerged action=" +
        $(if ($beforeAction) { "'grant'" } else { 'none' }))
    if (-not ($beforeMerged -or $beforeAction)) {
        $script:Failures += "$Label row did not start in the not-granted state"
        return
    }

    $target = if ($beforeAction) { $beforeAction } else {
        # No separate action node: the trailing end of the row band.
        [pscustomobject]@{ CenterX = [int]($row.Label.X2 - 45); CenterY = $row.Label.CenterY }
    }
    Tap-Node $target

    if (-not (Grant-Dialog)) {
        $script:Failures += "${Label}: the system permission dialog never offered an Allow button"
        return
    }

    # One bounded wait for the row to flip on screen, driven only by the
    # app's own triggers (dialog answer, appop watch, resume).
    $signal = $null
    $deadline = (Get-Date).AddSeconds(8)
    while ((Get-Date) -lt $deadline -and -not $signal) {
        $nodes = Get-Dump
        $fresh = Get-PermRow $nodes $Label
        if ($fresh) { $signal = Test-RowGranted $nodes $fresh }
        if (-not $signal) { Start-Sleep -Milliseconds 700 }
    }
    if ($signal) {
        Write-Host "row '$Label' flipped while the app kept running ($signal)" -ForegroundColor Green
    } else {
        $script:Failures += "$Label row did not flip after the dialog was allowed"
    }
}

Test-RowFlip 'Photos and video'
Test-RowFlip 'Notifications'

# The push trail: which platform triggers fired (debugPrint from Dart).
$permLog = (& $Adb -s $Serial logcat -d 2>$null | Select-String 'perm push:')
Write-Host ("push trail from logcat: " +
    $(if ($permLog) { ($permLog | ForEach-Object { $_.Line.Trim() }) -join ' | ' } else { 'none captured' }))

# Restore what the proof revoked.
AdbShell "pm grant $AppId android.permission.READ_MEDIA_IMAGES" | Out-Null
AdbShell "pm grant $AppId android.permission.POST_NOTIFICATIONS" | Out-Null
AdbShell 'svc power stayon false' | Out-Null

if ($script:Failures.Count -gt 0) {
    $script:Failures | ForEach-Object { Write-Host "FAIL: $_" -ForegroundColor Red }
    exit 1
}
Write-Host 'PASS: both rows flipped on their own triggers, no restart involved' -ForegroundColor Green
exit 0
