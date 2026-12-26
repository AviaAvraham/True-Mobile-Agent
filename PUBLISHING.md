# Before this goes public

Read this before `git push` to a public repo, and again before publishing to a store.
The app ships a working agent that can read every file and drive the screen. Wrong defaults
here are expensive.

## 1. Secrets

- [ ] `android/secrets.properties` (and any `MOBILEAGENT_*` environment values) is **gitignored**
      and never committed. `git status --short` shows nothing for it. If it ever got committed,
      rotate the key - deleting the commit is not enough.
- [ ] Keys typed into Settings are stored encrypted at rest: DataStore
      `mobile_agent_kotlin_settings` holds the `enc1:<base64>` blob encrypted with an Android
      Keystore AES-GCM key (alias `mobileagent_prefs_v1`); MCP server configs live in
      `mobile_agent_kotlin_mcp`, same cipher. On a rooted/debug device they can still be read at
      runtime, so treat a device with a key as a device with the key.
- [ ] `git log -p | Select-String "sk-|gsk_|AIza|api_key"` returns nothing.
- [ ] `assembleRelease` does **not** bake your key in: build with no `android/secrets.properties`
      (and no `MOBILEAGENT_*` env vars), or have Settings point at a proxy instead. BuildConfig
      fields are compiled into DEX and R8 may inline/obfuscate them, so a string grep of the APK
      is not proof - check the build inputs and use `apkanalyzer`/decompile when in doubt.
- [ ] `android/key.properties` and `*.keystore` / `*.jks` are gitignored.

## 2. Store policy reality check

- [ ] **`MANAGE_EXTERNAL_STORAGE`** (All files access) is a restricted permission on Google Play.
      An app whose core purpose is file management can declare it; a general-purpose AI agent
      usually cannot. Expect rejection unless you have a strong declaration or distribute the APK
      directly / via F-Droid.
- [ ] **AccessibilityService** use must be declared and justified. Automation of other apps for
      the user's own device is allowed, but the policy text is strict about "not for covert
      control" and requires an in-app disclosure of what is captured.
- [ ] **`QUERY_ALL_PACKAGES`** is also restricted. If you only need launchable apps, the
      `<queries>` block is enough - drop the permission before publishing.
- [ ] Privacy policy must say: prompts, file contents, images and UI dumps go to the model
      provider the user configures; nothing goes anywhere else.

## 3. Release build

- [ ] Real signing config in `android/app/build.gradle.kts` (release currently uses the debug
      key, so `assembleRelease` works out of the box but is not distributable).
- [ ] `versionCode` / `versionName` bumped in `android/app/build.gradle.kts`.
- [ ] Build the release APK with `cd android; ./gradlew assembleRelease` (output:
      `android/app/build/outputs/apk/release/app-release.apk`) or an AAB with `bundleRelease`.
- [ ] Test the release APK on a clean device: R8 keeps the app classes, manifest components
      (accessibility service, receivers) and kotlinx.serialization generated serializers per
      `android/app/proguard-rules.pro`; verify the accessibility service still binds and the agent
      runs a tool call.
- [ ] `./gradlew testDebugUnitTest lintDebug` green (lint reports the two pre-existing
      `MissingPermission` errors in `PlatformFacade.kt` under `abortOnError = false`), and the
      instrumentation suite from `docs/testing.md` passes on a phone/emulator.

## 4. Product defaults

- [ ] `confirmDestructive` defaults to **true**. Do not flip it for a public build.
- [ ] `allowWrites` defaults to true; consider false for a public build so a first-run user does
      not hand a model write access before reading anything.
- [ ] The system prompt tells the model it may ask for confirmation; keep that sentence.
- [ ] Remove the "Skip setup" button if you want permissions to be non-negotiable.

## 5. Licensing

- [ ] Pick a licence and add `LICENSE`. Kotlin, Jetpack Compose/Material, OkHttp and the Material
      icons are permissive; the app itself has no copyleft dependency.
- [ ] The accessibility service description string is user-facing - keep it honest about what is
      captured.
