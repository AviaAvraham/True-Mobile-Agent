#!/usr/bin/env bash
# Bash - tools/ci/run-emulator-tests.sh - connectedDebugAndroidTest lanes on an emulator
#
# Usage (from repo root, after the emulator has booted):
#   tools/ci/run-emulator-tests.sh smoke
#   tools/ci/run-emulator-tests.sh primary
#
# Lanes:
#   smoke    Core smoke classes only: AppSmokeTest, AccessibilitySmokeTest,
#            ScriptedChatE2eTest (API 28 compatibility lane). Blocking.
#   primary  Core smoke first (blocking). Then the full instrumentation suite
#            (all classes; assumption-gated ones skip cleanly). Failures fail
#            the job when E2E_STRICT=true (the workflow default).
#
# Environment:
#   E2E_STRICT      "true" makes a full-suite failure fail this script
#   PACKAGE         applicationId (default: com.mobileagent)
#   ADB             adb binary (default: adb on PATH)
#   ANDROID_SERIAL  honoured by adb and Gradle's connectedAndroidTest
#
# Artifacts (relative to repo root):
#   artifacts/logcat.txt                  adb logcat dump (always, best effort)
#   artifacts/screenshots/                pulled failure PNGs from the app's
#                                         external files dir (always, best effort)
#   artifacts/smoke-results/              primary lane's archived core-smoke XML
#                                         and HTML report (before the full run
#                                         overwrites Gradle's output dirs)

set -u

LANE="${1:-}"
if [ "$LANE" != "smoke" ] && [ "$LANE" != "primary" ]; then
  echo "usage: $0 smoke|primary" >&2
  exit 2
fi

cd "$(dirname "$0")/../.." || exit 2

PACKAGE="${PACKAGE:-com.mobileagent}"
ADB="${ADB:-adb}"
ARTIFACTS="artifacts"
SMOKE="com.mobileagent.AppSmokeTest,com.mobileagent.AccessibilitySmokeTest,com.mobileagent.ScriptedChatE2eTest"
STRICT="${E2E_STRICT:-false}"

RESULTS_DIR="android/app/build/outputs/androidTest-results"
REPORTS_DIR="android/app/build/reports/androidTests"

mkdir -p "$ARTIFACTS"

collect_artifacts() {
  # Best effort: never change the exit status chosen below.
  "$ADB" logcat -d -v time > "$ARTIFACTS/logcat.txt" 2>/dev/null || true
  rm -rf "$ARTIFACTS/screenshots"
  # /sdcard is a symlink to /storage/emulated/0; try both, ignore absence.
  if ! "$ADB" pull "/sdcard/Android/data/$PACKAGE/files/screenshots" "$ARTIFACTS/screenshots" >/dev/null 2>&1; then
    "$ADB" pull "/storage/emulated/0/Android/data/$PACKAGE/files/screenshots" "$ARTIFACTS/screenshots" >/dev/null 2>&1 || true
  fi
  if [ -d "$ARTIFACTS/screenshots" ]; then
    count="$(find "$ARTIFACTS/screenshots" -type f 2>/dev/null | wc -l | tr -d ' ')"
    echo "screenshots: $count file(s) in $ARTIFACTS/screenshots"
  else
    echo "screenshots: none (no failure screenshot directory on device)"
  fi
}
trap collect_artifacts EXIT

echo "Lane: $LANE (E2E_STRICT=$STRICT)"

# Build and install both APKs first: permission grants, appops and the a11y
# setting only apply once the package exists on the device (a fresh emulator
# has none, so preparing before install leaves all-files MISSING and a11y
# unbound).
(
  cd android && ./gradlew assembleDebug assembleDebugAndroidTest --console=plain
) || {
  echo "APK build failed"
  exit 2
}
install_apks() {
  "$ADB" install -r -t android/app/build/outputs/apk/debug/app-debug.apk || {
    echo "app-debug.apk install failed"
    return 2
  }
  "$ADB" install -r -t android/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk || {
    echo "app-debug-androidTest.apk install failed"
    return 2
  }
}

prepare_device() {
  # Prepare permissions, animations, all-files appop and the accessibility binding.
  bash tools/ci/prepare-emulator.sh || {
    echo "prepare-emulator.sh failed"
    return 2
  }
  "$ADB" wait-for-device || {
    echo "adb wait-for-device failed"
    return 2
  }
}

install_apks || exit 2
prepare_device || exit 2

run_gradle() {
  (cd android && ./gradlew connectedDebugAndroidTest "$@" --console=plain)
}

# Core smoke: the three launch/scripted-chat classes that must pass on every
# lane. Blocking everywhere.
run_smoke() {
  echo "== core smoke: $SMOKE"
  run_gradle -Pandroid.testInstrumentationRunnerArguments.class="$SMOKE"
  status=$?
  if [ "$status" -ne 0 ]; then
    echo "CORE SMOKE FAILED (exit $status)"
  fi
  return "$status"
}

archive_smoke_results() {
  # Gradle overwrites these dirs on the second run; keep the smoke report.
  mkdir -p "$ARTIFACTS/smoke-results/androidTest-results" "$ARTIFACTS/smoke-results/reports"
  if [ -d "$RESULTS_DIR" ]; then
    cp -R "$RESULTS_DIR/." "$ARTIFACTS/smoke-results/androidTest-results/" 2>/dev/null || true
  fi
  if [ -d "$REPORTS_DIR" ]; then
    cp -R "$REPORTS_DIR/." "$ARTIFACTS/smoke-results/reports/" 2>/dev/null || true
  fi
}

if [ "$LANE" = "smoke" ]; then
  run_smoke
  exit $?
fi

# primary lane: blocking core smoke, then the full suite.
run_smoke
smoke_status=$?
archive_smoke_results
if [ "$smoke_status" -ne 0 ]; then
  echo "Skipping full suite because core smoke failed."
  exit "$smoke_status"
fi

# UTP uninstalls both APKs after the smoke run, which drops every runtime
# grant and the accessibility binding; reinstall and re-prepare before the
# full suite (Gradle's own install then reuses the granted package).
echo "== reinstall and re-prepare after smoke"
install_apks || exit 2
prepare_device || exit 2

echo "== full instrumentation suite"
run_gradle
full_status=$?
if [ "$full_status" -ne 0 ]; then
  if [ "$STRICT" = "true" ]; then
    echo "FULL INSTRUMENTATION SUITE FAILED (exit $full_status); E2E_STRICT=true so this job fails"
    exit "$full_status"
  fi
  echo "****************************************************************"
  echo "FULL INSTRUMENTATION SUITE FAILED during bring-up (exit $full_status)"
  echo "Full-suite failures are non-blocking because E2E_STRICT is not true."
  echo "****************************************************************"
fi
exit 0
