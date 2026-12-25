# Testing

How the Android app is tested, locally and in CI. The app is Kotlin + Jetpack Compose on a single
`:app` module; `docs/migration-inventory.md` archives the Dart → Kotlin port.

Toolchain: JDK 17 (`temurin`), Android SDK with platform 34 (`compileSdk`), AGP 8.x, Gradle
wrapper. Android SDK env comes from `ANDROID_HOME` / `ANDROID_SDK_ROOT` or
`android/local.properties`; CI uses the runner's SDK. Re-derive paths/versions from
`android/app/build.gradle.kts`, `android/gradle/libs.versions.toml` and
`android/gradle/wrapper/gradle-wrapper.properties`.

## 1. JVM tests, lint and builds

```sh
cd android
./gradlew testDebugUnitTest lintDebug
./gradlew assembleDebug assembleRelease assembleDebugAndroidTest
```

- `testDebugUnitTest` runs the JVM/Robolectric suite under
  `android/app/src/test/kotlin/com/mobileagent/` (Compose UI via Robolectric, pure Kotlin for
  models/storage/LLM/tools/agent): 755 tests, 0 failures. `FakeLlmServer` is shared from
  `src/sharedTest/kotlin`. No network/device; `LiveProviderSmokeTest` is skipped unless
  `LIVE_LLM_API_KEY` is set.
- `lintDebug` runs with `abortOnError = false`: two pre-existing `MissingPermission` errors in
  `PlatformFacade.kt` are expected and do not block.
- On Windows use `.\gradlew.bat ... --console=plain`.

## 2. Instrumentation E2E (`connectedDebugAndroidTest`)

Pure Kotlin tests under `android/app/src/androidTest/kotlin/com/mobileagent/` using Compose test
rules, `UiAutomator`, and `UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES`. The app talks
to an in-process `FakeLlmServer` on `127.0.0.1` via the test-only endpoint seam, so no host
bridge, `adb reverse` or live key is needed.

- `support/ScreenshotOnFailureRule`: on failure saves a PNG to
  `<externalFilesDir>/screenshots/<class>_<test>_<ts>.png` (UiAutomator screenshot fallback) and
  logs the path. `tools/ci/run-emulator-tests.sh` pulls that directory into
  `artifacts/screenshots/` and dumps `artifacts/logcat.txt`.
- **Core smoke** (blocking everywhere): `AppSmokeTest`, `AccessibilitySmokeTest`,
  `ScriptedChatE2eTest`.
- **Full suite** (41 tests, 18 classes): the 3 core smoke classes plus in-app flows + a11y/overlay
  + calendar + screen speed + Termux: `AttachE2eTest`, `ComposerE2eTest`, `DrawerE2eTest`,
  `JumpE2eTest`, `MessagesE2eTest`, `ModelsE2eTest`, `PermissionsE2eTest`,
  `RunLifecycleE2eTest`, `SetupOnboardingE2eTest`, `UsageSettingsSmokeE2eTest`,
  `A11yOverlayE2eTest`, `ScreenRefsTest`, `ScreenSpeedE2eTest`, `CalendarE2eTest`,
  `TermuxBackgroundE2eTest`.
- Assumption-gated (skip cleanly when the precondition is absent):
  - accessibility bound (`enabled` + `connected`): `A11yOverlayE2eTest`, `ScreenRefsTest`,
    `ScreenSpeedE2eTest`;
  - `READ_CALENDAR` / calendar provider / visible calendar present: `CalendarE2eTest`
    (the not-granted copy path is unit-tested in `CalendarToolsTest` and `PlatformFacadeTest`);
  - Termux installed, `com.termux.permission.RUN_COMMAND` granted and `allow-external-apps` on:
    `TermuxBackgroundE2eTest`.
- Slow-emulator tolerance lives in the harness and platform code: Compose test clicks wait for
  node bounds to hold still (touch clicks hit live coordinates; the IME moves the composer), the
  `ui_do` executor re-samples a screen-changing step's tree before declaring a ref stale,
  `A11yService.captureUi` requires two stable samples ~180 ms apart, and harness waits are 30 s
  (scripted-tool tests gate fake-server turns with latches instead of wall-clock holds).

## 3. Emulator CI lanes

Workflow: `.github/workflows/ci.yml` (runs on `master` PR/push, plus `workflow_dispatch` with the
optional `live` input).

| Job | What it runs |
|---|---|
| `unit` | `./gradlew testDebugUnitTest lintDebug`; uploads test XML/HTML + lint report |
| `build` | `assembleDebug assembleRelease assembleDebugAndroidTest`; uploads `apks` |
| `ui-emulator` | API 28 (`lane: smoke`), API 33 and 34 (`lane: primary`), `reactivecircus/android-emulator-runner@v2` |
| `live-provider` | manual only (`workflow_dispatch`, `live=true`) |

Emulator lanes (`tools/ci/run-emulator-tests.sh <lane>`):

- KVM is enabled in a step before the emulator action; the emulator runs headless with swiftshader
  (`-no-window -gpu swiftshader_indirect -noaudio -no-boot-anim -camera-back none -no-snapshot`,
  boot timeout 600 s) with a hardware keyboard (`enable-hw-keyboard: true`).
- `tools/ci/prepare-emulator.sh` runs first on the emulator: waits for boot, dismisses the
  keyguard, disables animations, keeps the soft IME closed (`show_ime_with_hard_keyboard 0`; the
  headless swiftshader IME insets animation stalled frames for 10–40 s), grants the
  runtime/special permissions (including `MANAGE_EXTERNAL_STORAGE` appop), toggles the
  accessibility service so it rebinds, and whitelists device idle.
- **API 28 (`smoke`)**: core smoke classes only. Screenshots, IME behaviour,
  `MANAGE_EXTERNAL_STORAGE`, per-op watcher and notifications/media flows need API 29/30/33+, so
  API 28 only proves the app launches and core scripted chat works.
- **API 33/34 (`primary`)**: blocking core smoke, then the full suite. Core-smoke results are
  archived to `artifacts/smoke-results/` before the full run overwrites Gradle's output dirs.
- **Strict by default**: the job env sets `E2E_STRICT` to `vars.E2E_STRICT || 'true'`, so a
  full-suite failure fails the job. Set the repo variable `E2E_STRICT=false` only to downgrade
  temporarily.
- Artifacts: `ui-emulator-<api>` contains `artifacts/**` (`logcat.txt`, `screenshots/`, archived
  smoke results), plus `android/app/build/outputs/androidTest-results/**` and
  `android/app/build/reports/androidTests/**`.

Verified on GitHub Actions (2026-12-25, commit `ab6704d`, run `51776398604`, strict mode): `unit`
and `build` green; API 28 smoke 3/3; API 33 and API 34 each ran 42 tests with 0 failures (3
assumption skips: the not-granted calendar copy test skips because calendar permissions are
granted, and both Termux tests skip because Termux is not installed on the emulator). That run
predates the cutover follow-up that dropped the redundant calendar not-granted E2E test
(unit-covered instead), so the suite is now 41 tests (2 Termux skips on the emulator).

## 4. Physical Android 13 / MIUI phone suite (mandatory)

Emulators cannot reproduce MIUI's accessibility rebind churn (~7–8 s), the overlay Stop pill
behaviour, or missing `cmd clipboard`, so run the instrumentation suite on the real phone before
cutover/release:

```powershell
cd android
.\gradlew.bat assembleDebug assembleDebugAndroidTest
adb -s <serial> install -r -t app\build\outputs\apk\debug\app-debug.apk
adb -s <serial> install -r -t app\build\outputs\apk\androidTest\debug\app-debug-androidTest.apk
cd ..
.\tools\grant-permissions.ps1 -Serial <serial>
adb -s <serial> shell am instrument -w com.mobileagent.test/androidx.test.runner.AndroidJUnitRunner
```

- Expected: `OK (41 tests)` (about 3–4 minutes). Assumption-gated tests skip cleanly when their
  precondition is absent: on the provisioned Poco the 2 Termux tests run (Termux installed +
  `RUN_COMMAND` granted) and both remaining `CalendarE2eTest` tests run with calendar permissions
  granted (the not-granted copy path is unit-tested in `CalendarToolsTest` /
  `PlatformFacadeTest`).
- PowerShell does not surface `am instrument` failure through `$LASTEXITCODE` reliably; parse the
  output for `FAILURES!!!` / `Tests run:` / `OK (42 tests)`. Add
  `2>&1 | Tee-Object <file>` to keep the log.
- `tools/grant-permissions.ps1` waits for any in-flight accessibility bind to
  settle, skips the toggle when the service is already bound, and never toggles
  while `Binding services` is non-empty (toggling while binding wedges MIUI
  until reboot); it polls up to 12 s for the service to bind after toggling.
  Never run `am instrument` / `force-stop` / install while `Binding services`
  lists `A11yService` — wait for `Bound services` first.
- Wireless debugging port moves on every reboot; rediscover with `adb mdns services`.
- Unlike the old MIUI black-box harness, no `uiautomator` dump teardown appears in this suite:
  overlay checks use `dumpsys window` from the test's `UiAutomation` shell.

## 5. Live provider smoke test (manual)

`LiveProviderSmokeTest` hits the real OpenCode Go preset with a tiny chat prompt
(`Reply with the single word: pong`, `max_tokens=32`, temperature 0, non-streaming). It is skipped
in normal runs unless `LIVE_LLM_API_KEY` is set; it never runs on PR/push.

Manual trigger:

- GitHub: Actions → CI → Run workflow → tick `live`.
- Required repo secret: `LIVE_LLM_API_KEY`.
- Optional repo variables: `LIVE_LLM_BASE_URL`, `LIVE_LLM_MODEL` (defaults: OpenCode Go preset
  base URL `https://opencode.ai/inference/go/openai/v1` and model `qwen3.8-flash` from
  `model/Settings.kt`).
- Failure output includes the provider error message and status, so 402/429 quota problems are
  visible in the job log.

Local run:

```sh
cd android
LIVE_LLM_API_KEY=... ./gradlew testDebugUnitTest --tests "com.mobileagent.llm.LiveProviderSmokeTest" --info
```
