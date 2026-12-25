#!/usr/bin/env bash
# Bash - tools/ci/prepare-emulator.sh - prepare an Android emulator/device for
# connectedDebugAndroidTest. Port of tools/grant-permissions.ps1 (which stays
# untouched for the physical MIUI phone).
#
# Usage:
#   tools/ci/prepare-emulator.sh [package]
#   PACKAGE=com.mobileagent.debug ANDROID_SERIAL=emulator-5554 tools/ci/prepare-emulator.sh
#
# Environment:
#   PACKAGE         applicationId to prepare (default: com.mobileagent; "$1" wins)
#   ANDROID_SERIAL  adb serial (also honoured natively by adb)
#   ADB             adb binary (default: adb on PATH)
#   BOOT_TIMEOUT    seconds to wait for sys.boot_completed (default: 180)

set -u

PACKAGE="${1:-${PACKAGE:-com.mobileagent}}"
ADB="${ADB:-adb}"
BOOT_TIMEOUT="${BOOT_TIMEOUT:-180}"
SERVICE="${PACKAGE}/${PACKAGE}.A11yService"

ADB_CMD=("$ADB")
if [ -n "${ANDROID_SERIAL:-}" ]; then
  ADB_CMD+=(-s "$ANDROID_SERIAL")
fi

say() { printf '%s\n' "$*"; }
sh() { "${ADB_CMD[@]}" shell "$@"; }

if ! "${ADB_CMD[@]}" version >/dev/null 2>&1; then
  say "adb not usable: $ADB (set ADB=/path/to/adb)"
  exit 2
fi

say "Waiting for device${ANDROID_SERIAL:+ ($ANDROID_SERIAL)}..."
if ! "${ADB_CMD[@]}" wait-for-device >/dev/null 2>&1; then
  say "No adb device connected"
  exit 2
fi

# Wait for the system boot to finish, bounded by BOOT_TIMEOUT.
deadline=$((SECONDS + BOOT_TIMEOUT))
booted=""
while [ "$SECONDS" -lt "$deadline" ]; do
  booted="$(sh getprop sys.boot_completed 2>/dev/null | tr -d '\r ' || true)"
  if [ "$booted" = "1" ]; then
    break
  fi
  sleep 1
done
if [ "$booted" != "1" ]; then
  say "Timed out after ${BOOT_TIMEOUT}s waiting for sys.boot_completed"
  exit 2
fi
say "Boot completed"

# Wake and unlock the keyguard.
sh input keyevent 224 >/dev/null 2>&1 || true
sh wm dismiss-keyguard >/dev/null 2>&1 || true
sh input keyevent 82 >/dev/null 2>&1 || true
sleep 1

# Kill system animations so Compose settles predictably in tests.
for scale in window_animation_scale transition_animation_scale animator_duration_scale; do
  sh settings put global "$scale" 0 >/dev/null 2>&1 || true
done
# With the emulator's hardware keyboard present, keep the soft IME closed:
# the IME insets animation stalls headless swiftshader for tens of seconds.
sh settings put secure show_ime_with_hard_keyboard 0 >/dev/null 2>&1 || true
say "Animations disabled"

# Runtime + special permissions (same list as tools/grant-permissions.ps1).
# Permissions that do not exist on an older API fail harmlessly (|| true);
# WRITE_SECURE_SETTINGS only grants on a debuggable build.
PERMISSIONS=(
  android.permission.POST_NOTIFICATIONS
  android.permission.READ_MEDIA_IMAGES
  android.permission.READ_MEDIA_VIDEO
  android.permission.READ_MEDIA_AUDIO
  android.permission.READ_EXTERNAL_STORAGE
  android.permission.READ_CALENDAR
  android.permission.WRITE_CALENDAR
  android.permission.ACCESS_COARSE_LOCATION
  android.permission.ACCESS_FINE_LOCATION
  android.permission.RECORD_AUDIO
  com.termux.permission.RUN_COMMAND
  android.permission.WRITE_SECURE_SETTINGS
)
for perm in "${PERMISSIONS[@]}"; do
  sh pm grant "$PACKAGE" "$perm" >/dev/null 2>&1 || true
done
sh appops set "$PACKAGE" MANAGE_EXTERNAL_STORAGE allow >/dev/null 2>&1 || true

# Reinstalls leave a stale accessibility binding: the setting says enabled while
# the process has no service instance. Toggle it so the system rebinds.
sh "settings put secure enabled_accessibility_services ''" >/dev/null 2>&1 || true
sh settings put secure accessibility_enabled 0 >/dev/null 2>&1 || true
sleep 0.5
sh settings put secure enabled_accessibility_services "$SERVICE" >/dev/null 2>&1 || true
sh settings put secure accessibility_enabled 1 >/dev/null 2>&1 || true
sleep 0.8
sh dumpsys deviceidle whitelist "+$PACKAGE" >/dev/null 2>&1 || true
sleep 0.5

all_files="$(sh appops get "$PACKAGE" MANAGE_EXTERNAL_STORAGE 2>/dev/null | tr -d '\r' || true)"
a11y="$(sh dumpsys accessibility 2>/dev/null | tr -d '\r' || true)"

if printf '%s' "$all_files" | grep -q 'allow'; then
  say "all files : granted"
else
  say "all files : MISSING"
fi
if printf '%s' "$a11y" | grep -qF "${PACKAGE}.A11yService"; then
  say "a11y      : enabled"
else
  say "a11y      : MISSING"
fi
if printf '%s' "$a11y" | grep -q 'Bound services:{Service'; then
  say "a11y bound: yes"
else
  say "a11y bound: no (open the app once)"
fi
say "Prepared $PACKAGE${ANDROID_SERIAL:+ on $ANDROID_SERIAL}"
