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
& $Adb @S shell pm grant $Package android.permission.READ_CALENDAR 2>&1 | Out-Null
& $Adb @S shell pm grant $Package android.permission.WRITE_CALENDAR 2>&1 | Out-Null
& $Adb @S shell pm grant $Package android.permission.ACCESS_COARSE_LOCATION 2>&1 | Out-Null
& $Adb @S shell pm grant $Package android.permission.ACCESS_FINE_LOCATION 2>&1 | Out-Null
& $Adb @S shell pm grant $Package android.permission.RECORD_AUDIO 2>&1 | Out-Null
& $Adb @S shell pm grant $Package com.termux.permission.RUN_COMMAND 2>&1 | Out-Null
& $Adb @S shell pm grant $Package android.permission.WRITE_SECURE_SETTINGS 2>&1 | Out-Null
& $Adb @S shell appops set $Package MANAGE_EXTERNAL_STORAGE allow
# Reinstalls leave a stale binding: the setting says enabled while the process
# has no service instance. Toggle it so the system rebinds.
& $Adb @S shell "settings put secure enabled_accessibility_services ''"
& $Adb @S shell settings put secure accessibility_enabled 0
Start-Sleep -Milliseconds 500
& $Adb @S shell settings put secure enabled_accessibility_services "$Package/$Package.A11yService"
& $Adb @S shell settings put secure accessibility_enabled 1
Start-Sleep -Milliseconds 800
& $Adb @S shell dumpsys deviceidle whitelist "+$Package" | Out-Null

Start-Sleep -Milliseconds 500

$allFiles = (& $Adb @S shell appops get $Package MANAGE_EXTERNAL_STORAGE) -join " "
$a11y = (& $Adb @S shell dumpsys accessibility) -join "`n"

Write-Host ("all files : {0}" -f $(if ($allFiles -match "allow") { "granted" } else { "MISSING" }))
Write-Host ("a11y      : {0}" -f $(if ($a11y -match [regex]::Escape("$Package.A11yService")) { "enabled" } else { "MISSING" }))
Write-Host ("a11y bound: {0}" -f $(if ($a11y -match "Bound services:\{Service") { "yes" } else { "no (open the app once)" }))
