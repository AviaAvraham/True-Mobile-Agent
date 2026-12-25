# PowerShell - tools/grant-permissions.ps1
# Re-applies every runtime permission the agent needs.
# Run this after each install/update: MIUI (and Android's own security checks)
# can drop accessibility when a package is replaced.
#
#   .\tools\grant-permissions.ps1
#   .\tools\grant-permissions.ps1 -Package com.mobileagent.debug

param(
    [string]$Package = "com.mobileagent",
    [string]$Adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe",
    [string]$Serial = ""
)

if (-not (Test-Path $Adb)) {
    $Adb = "adb"
}

$S = @()
if ($Serial) { $S = @("-s", $Serial) }

Write-Host "Granting permissions to $Package$(if ($Serial) { " on $Serial" })" -ForegroundColor Cyan

& $Adb @S shell pm grant $Package android.permission.POST_NOTIFICATIONS 2>&1 | Out-Null
& $Adb @S shell pm grant $Package android.permission.READ_MEDIA_IMAGES 2>&1 | Out-Null
& $Adb @S shell pm grant $Package android.permission.READ_MEDIA_VIDEO 2>&1 | Out-Null
& $Adb @S shell pm grant $Package android.permission.READ_MEDIA_AUDIO 2>&1 | Out-Null
& $Adb @S shell pm grant $Package android.permission.READ_EXTERNAL_STORAGE 2>&1 | Out-Null
& $Adb @S shell pm grant $Package android.permission.READ_CALENDAR 2>&1 | Out-Null
& $Adb @S shell pm grant $Package android.permission.WRITE_CALENDAR 2>&1 | Out-Null
& $Adb @S shell pm grant $Package android.permission.ACCESS_COARSE_LOCATION 2>&1 | Out-Null
& $Adb @S shell pm grant $Package android.permission.ACCESS_FINE_LOCATION 2>&1 | Out-Null
& $Adb @S shell pm grant $Package android.permission.RECORD_AUDIO 2>&1 | Out-Null
& $Adb @S shell pm grant $Package com.termux.permission.RUN_COMMAND 2>&1 | Out-Null
& $Adb @S shell pm grant $Package android.permission.WRITE_SECURE_SETTINGS 2>&1 | Out-Null
& $Adb @S shell appops set $Package MANAGE_EXTERNAL_STORAGE allow
$component = "$Package/$Package.A11yService"
$a11y = (& $Adb @S shell dumpsys accessibility) -join "`n"
$bindingRe = "Binding services:\{[^}]*$([regex]::Escape($component))"
# Bound services entries carry the service label, not the component id.
$boundRe = "Bound services:\{[^}]*Mobile Agent screen control"
# Never toggle while the service is binding: MIUI wedges the binding until
# reboot. Wait for any in-flight bind to settle first.
$deadline = (Get-Date).AddSeconds(15)
while (($a11y -match $bindingRe) -and ((Get-Date) -lt $deadline)) {
    Start-Sleep -Milliseconds 500
    $a11y = (& $Adb @S shell dumpsys accessibility) -join "`n"
}
if ($a11y -match $bindingRe) {
    Write-Host "a11y      : binding in flight - not toggling (toggling while binding wedges MIUI)"
    Write-Host "a11y bound: no - binding in flight; wait for it to settle, do not force-stop"
    exit 0
}
$alreadyBound = ($a11y -match $boundRe) -and
    ($a11y -match [regex]::Escape($component))
if (-not $alreadyBound) {
    # Reinstalls leave a stale binding: the setting says enabled while the
    # process has no service instance. Toggle it so the system rebinds, keeping
    # any other enabled accessibility services intact.
    $current = ((& $Adb @S shell settings get secure enabled_accessibility_services) -join '').Trim()
    $others = @($current -split ':' | Where-Object { $_ -and ($_ -ne 'null') -and ($_ -ne $component) })
    $offList = $others -join ':'
    $onList = if ($offList) { "$offList`:$component" } else { $component }
    if ($offList) {
        & $Adb @S shell settings put secure enabled_accessibility_services "$offList"
    } else {
        & $Adb @S shell "settings put secure enabled_accessibility_services ''"
    }
    & $Adb @S shell settings put secure accessibility_enabled 0
    Start-Sleep -Milliseconds 500
    & $Adb @S shell settings put secure enabled_accessibility_services "$onList"
    & $Adb @S shell settings put secure accessibility_enabled 1
    Start-Sleep -Milliseconds 800
}
& $Adb @S shell dumpsys deviceidle whitelist "+$Package" | Out-Null

Start-Sleep -Milliseconds 500

# MIUI can take several seconds to bind the enabled service; poll briefly.
# Never force-stop the app while Binding services is in flight: MIUI leaves
# the binding stuck.
$bound = $false
$deadline = (Get-Date).AddSeconds(12)
do {
    $a11y = (& $Adb @S shell dumpsys accessibility) -join "`n"
    if (($a11y -match $boundRe) -and ($a11y -match [regex]::Escape($component))) {
        $bound = $true
        break
    }
    Start-Sleep -Milliseconds 500
} while ((Get-Date) -lt $deadline)

$allFiles = (& $Adb @S shell appops get $Package MANAGE_EXTERNAL_STORAGE) -join " "

Write-Host ("all files : {0}" -f $(if ($allFiles -match "allow") { "granted" } else { "MISSING" }))
Write-Host ("a11y      : {0}" -f $(if ($a11y -match [regex]::Escape($component)) { "enabled" } else { "MISSING" }))
$stuck = (-not $bound) -and ($a11y -match $bindingRe)
Write-Host ("a11y bound: {0}" -f $(if ($bound) { "yes" } elseif ($stuck) { "no - STUCK binding; wait and re-run (never force-stop while binding)" } else { "no (open the app once)" }))
