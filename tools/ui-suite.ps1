# PowerShell 5.1+ | tools/ui-suite.ps1 | Windows host driving an Android device over adb
#
# Runs every tools/ui-cases/*.case.ps1 (each file is one requirement area) and
# aggregates the result. Cases are independent: they may run in any order, and
# one failing case does not stop the rest.
#
#   .\tools\ui-suite.ps1                                  all cases
#   .\tools\ui-suite.ps1 -Filter 'composer,model*'        wildcards, comma separated
#   .\tools\ui-suite.ps1 -Serial 192.168.7.16:39343
#
# Exit code: 0 all selected cases passed, 1 any failure, 2 no device / no cases.

param(
    [string]$Adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe",
    [string]$Serial = "",
    [string]$Filter = "",
    [switch]$Live
)

$ErrorActionPreference = 'Continue'
$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$caseDir = Join-Path $here 'ui-cases'

if (-not (Test-Path $Adb)) { $Adb = 'adb' }

$devices = @(& $Adb devices | Select-String -Pattern '^\S+\s+device$' | ForEach-Object { ($_.Line -split "\s+")[0] })
if ($devices.Count -eq 0) {
    Write-Host 'No adb device connected.' -ForegroundColor Red
    exit 2
}
if (-not $Serial) { $Serial = $devices[0] }
if ($devices -notcontains $Serial) {
    Write-Host "Device $Serial is not connected (have: $($devices -join ', '))." -ForegroundColor Red
    exit 2
}

$cases = @(Get-ChildItem -Path $caseDir -Filter '*.case.ps1' | Sort-Object Name)
if ($Filter) {
    $patterns = $Filter -split ',' | ForEach-Object { $_.Trim() } | Where-Object { $_ }
    $cases = @($cases | Where-Object {
        $name = ($_.Name -replace '\.case\.ps1$', '')
        $hit = $false
        foreach ($p in $patterns) { if ($name -like $p) { $hit = $true } }
        $hit
    })
}
if (-not $Filter -and -not $Live) {
    $liveNames = @('calendar', 'messages', 'run-lifecycle', 'screen-speed')
    $cases = @($cases | Where-Object { $liveNames -notcontains ($_.Name -replace '\.case\.ps1$', '') })
    Write-Host 'Skipped live-model cases (use -Live or -Filter): calendar, messages, run-lifecycle, screen-speed' -ForegroundColor DarkGray
}

if ($cases.Count -eq 0) {
    Write-Host 'No cases matched. Put *.case.ps1 files in tools/ui-cases.' -ForegroundColor Yellow
    exit 2
}

Write-Host "Device: $Serial" -ForegroundColor Cyan
Write-Host ("Cases : " + (($cases | ForEach-Object { $_.Name -replace '\.case\.ps1$', '' }) -join ', ')) -ForegroundColor DarkGray

# Screen geometry for the pre-case composer check.
$screenW = 1080
$screenH = 2400
$density = 3.0
$sizeText = ((& $Adb -s $Serial shell wm size 2>&1) -join '')
if ($sizeText -match '(\d+)x(\d+)') { $screenW = [int]$Matches[1]; $screenH = [int]$Matches[2] }
$densityText = ((& $Adb -s $Serial shell wm density 2>&1) -join '')
if ($densityText -match '(\d+)') { $density = [double]$Matches[1] / 160.0 }
function Dp([double]$Value) { return [int][Math]::Round($Value * $density) }

$failed = @()
$passed = 0
$skipped = 0
$startedAll = Get-Date

foreach ($case in $cases) {
    $started = Get-Date
    Write-Host ''
    Write-Host "--- $($case.Name -replace '\.case\.ps1$', '')" -ForegroundColor DarkCyan

    # Normalise the device: a system dialog (pairing, permission, update) on
    # top of the app makes every locator meaningless. HOME dismisses it, then
    # bring the app forward and confirm it really owns the screen.
    & $Adb -s $Serial shell input keyevent 3 2>&1 | Out-Null
    Start-Sleep -Milliseconds 400
    & $Adb -s $Serial shell am start -n com.mobileagent/.MainActivity 2>&1 | Out-Null
    Start-Sleep -Milliseconds 900
    $focus = (& $Adb -s $Serial shell "dumpsys window | grep -E 'mCurrentFocus'" 2>&1) -join ' '
    if ($focus -notmatch 'com\.mobileagent') {
        & $Adb -s $Serial shell input keyevent 4 2>&1 | Out-Null
        Start-Sleep -Milliseconds 300
        & $Adb -s $Serial shell am start -n com.mobileagent/.MainActivity 2>&1 | Out-Null
        Start-Sleep -Milliseconds 900
        $focus = (& $Adb -s $Serial shell "dumpsys window | grep -E 'mCurrentFocus'" 2>&1) -join ' '
    }
    if ($focus -notmatch 'com\.mobileagent') {
        Write-Host "SKIP $($case.Name -replace '\.case\.ps1$', '') (app is not in front: $focus)" -ForegroundColor Yellow
        $skipped++
        continue
    }

    # A popup menu or sheet can survive HOME/resume. Its rows are the only
    # "Dismiss menu"/"Permissions: " text on this build; close it with BACK.
    # A deeper route (Settings) also survives, which leaves the composer off
    # screen and makes every composer locator fail.
    & $Adb -s $Serial shell uiautomator dump /sdcard/ui_pre.xml 2>&1 | Out-Null
    $pre = ((& $Adb -s $Serial exec-out cat /sdcard/ui_pre.xml 2>&1) -join '')
    $stale = $pre -match 'Dismiss menu|Permissions: (Manual|Auto|Unrestricted)|Select model|SCREEN LOOP'
    # The composer hint is not exposed in the dump on every build, so "on the
    # composer" is measured: a wide text field in the bottom band.
    $onComposer = $false
    foreach ($m in [regex]::Matches($pre, 'class="android.widget.EditText"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"')) {
        $x1 = [int]$m.Groups[1].Value; $y1 = [int]$m.Groups[2].Value
        $x2 = [int]$m.Groups[3].Value; $y2 = [int]$m.Groups[4].Value
        if (($x2 - $x1) -gt ($screenW * 0.4) -and $y2 -gt ($screenH * 0.45)) { $onComposer = $true; break }
    }
    if ($stale -or (-not $onComposer -and $pre -match 'SCREEN LOOP|Memory|Provider|Behaviour')) {
        & $Adb -s $Serial shell input keyevent 4 2>&1 | Out-Null
        Start-Sleep -Milliseconds 500
    }

    # The composer is the only thing every case needs. If a back stack, a sheet
    # or a keyboard left it off screen, unwind until the bottom band is back.
    $composerBand = $false
    for ($attempt = 0; $attempt -lt 3 -and -not $composerBand; $attempt++) {
        & $Adb -s $Serial shell uiautomator dump /sdcard/ui_ready.xml 2>&1 | Out-Null
        $xml = ((& $Adb -s $Serial exec-out cat /sdcard/ui_ready.xml 2>&1) -join '')
        foreach ($m in [regex]::Matches($xml, 'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"')) {
            $x1 = [int]$m.Groups[1].Value; $y1 = [int]$m.Groups[2].Value
            $x2 = [int]$m.Groups[3].Value; $y2 = [int]$m.Groups[4].Value
            if (($x2 - $x1) -gt ($screenW * 0.4) -and $y1 -gt ($screenH * 0.7) -and
                ($y2 - $y1) -gt (Dp 30)) {
                $composerBand = $true
                break
            }
        }
        if (-not $composerBand) {
            & $Adb -s $Serial shell input keyevent 4 2>&1 | Out-Null
            Start-Sleep -Milliseconds 400
            & $Adb -s $Serial shell am start -n com.mobileagent/.MainActivity 2>&1 | Out-Null
            Start-Sleep -Milliseconds 600
        }
    }

    & powershell -NoProfile -ExecutionPolicy Bypass -File $case.FullName -Adb $Adb -Serial $Serial
    $code = $LASTEXITCODE
    $seconds = [int]((Get-Date) - $started).TotalSeconds
    if ($code -eq 0) {
        $passed++
    } elseif ($code -eq 2) {
        $skipped++
        Write-Host "SKIP $($case.Name -replace '\.case\.ps1$', '') (${seconds}s, could not run)" -ForegroundColor Yellow
    } else {
        $failed += ($case.Name -replace '\.case\.ps1$', '')
        Write-Host "FAIL $($case.Name -replace '\.case\.ps1$', '') (${seconds}s)" -ForegroundColor Red
    }
}

$total = [int]((Get-Date) - $startedAll).TotalSeconds
Write-Host ''
Write-Host ("{0} passed, {1} failed, {2} skipped in {3}s" -f $passed, $failed.Count, $skipped, $total) -ForegroundColor Cyan
if ($failed.Count -gt 0) {
    Write-Host ("Failed: " + ($failed -join ', ')) -ForegroundColor Red
    exit 1
}
exit 0
