# Before this goes public

Read this before `git push` to a public repo, and again before publishing to a store.
The app ships a working agent that can read every file and drive the screen. Wrong defaults
here are expensive.

## 1. Secrets

- [ ] `lib/core/secrets.dart` is **gitignored** and never committed. `git status --short` shows
      nothing for it. If it ever got committed, rotate the key — deleting the commit is not enough.
- [ ] `git log -p | Select-String "sk-|gsk_|AIza|api_key"` returns nothing.
- [ ] `flutter build apk --release` does **not** include your key. Build with an empty
      `secrets.dart`, or have Settings point at a proxy instead.
- [ ] `android/key.properties` and `*.keystore` are gitignored.
- [ ] Check the compiled artifact, not just the source:
      `Select-String -Path build\app\outputs\flutter-apk\app-release.apk -Pattern "gsk_" -Encoding Byte`
      is not conclusive for binary, so prefer: unpack with `apkanalyzer` / `unzip` and grep
      `lib/arm64-v8a/libapp.so` for the key prefix.

## 2. Store policy reality check

- [ ] **`MANAGE_EXTERNAL_STORAGE`** (All files access) is a restricted permission on Google Play.
      An app whose core purpose is file management can declare it; a general-purpose AI agent
      usually cannot. Expect rejection unless you have a strong declaration or distribute the APK
      directly / via F-Droid.
- [ ] **AccessibilityService** use must be declared and justified. Automation of other apps for
      the user's own device is allowed, but the policy text is strict about "not for covert
      control" and requires an in-app disclosure of what is captured.
- [ ] **`QUERY_ALL_PACKAGES`** is also restricted. If you only need launchable apps, the
      `<queries>` block is enough — drop the permission before publishing.
- [ ] Privacy policy must say: prompts, file contents, images and UI dumps go to the model
      provider the user configures; nothing goes anywhere else.

## 3. Release build

- [ ] Real signing config in `android/app/build.gradle` (currently the debug key, so `--release`
      works out of the box but is not distributable).
- [ ] `versionCode` / `versionName` bumped.
- [ ] `flutter build appbundle --release` and `flutter build apk --release --split-per-abi`.
- [ ] Test the release APK on a clean device: R8 keeps the channel and service classes
      (`android/app/proguard-rules.pro`), verify the bridge still answers and the accessibility
      service still binds.
- [ ] `flutter analyze` clean, `flutter test` green.

## 4. Product defaults

- [ ] `confirmDestructive` defaults to **true**. Do not flip it for a public build.
- [ ] `allowWrites` defaults to true; consider false for a public build so a first-run user does
      not hand a model write access before reading anything.
- [ ] The system prompt tells the model it may ask for confirmation; keep that sentence.
- [ ] Remove the "Skip setup" button if you want permissions to be non-negotiable.

## 5. Licensing

- [ ] Pick a licence and add `LICENSE`. Flutter, OkHttp-free Dart stack and the Material icons are
      permissive; the app itself has no copyleft dependency.
- [ ] The accessibility service description string is user-facing — keep it honest about what is
      captured.
