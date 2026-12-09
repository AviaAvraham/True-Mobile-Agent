# Mobile Agent

An AI agent that runs **on your Android phone** and does things with it: browses your files,
looks at your images, and drives the screen of other apps through the accessibility service.

Bring your own model. Any OpenAI-compatible endpoint works: OpenRouter, OpenAI, Groq,
Together, DeepSeek, a local server on your LAN.

Flutter/Dart UI and agent core, Kotlin for the platform bridge.

---

## What it can do

| Area | Tools |
| --- | --- |
| Files | `list_dir`, `read_file`, `write_file`, `make_dir`, `delete_path`, `move_path`, `stat_path`, `search_files`, `grep_files` |
| Media | `list_media`, `view_image` (sends the pixels to a vision model), `screenshot` |
| Web | `fetch_url` (text), `web_open` / `web_snapshot` / `web_click` / `web_type` / `web_eval` / `web_close` (agent-owned hidden WebView, own cookies), `open_url` (the user's browser as a Custom Tab) |
| Screen | `screen_ui` (accessibility tree with exact bounds), `tap`, `long_press`, `swipe`, `type_text`, `press`, `open_app`, `list_apps` |
| System | `clipboard`, `device_info`, `wait`, `run_command` (Termux, headless), `remember` / `forget` (durable memory), `add_routine` / `list_routines` / `remove_routine`, `save_macro` / `run_macro` / `list_macros` / `delete_macro`, `configure_agent` (prompt, model, accent), `build_apk` + `install_apk`, `check_updates` / `install_update`, `refresh_pack` / `pack_status` |

Destructive tools (delete, overwrite, move) ask you first unless you turn that off in Settings.

---

## Build

Requires Flutter 3.27+ and the Android SDK.

```powershell
flutter pub get
flutter build apk --release --target-platform android-arm64
adb install -r build\app\outputs\flutter-apk\app-release.apk
```

Debug build for development:

```powershell
flutter run -d <device-id>            # hot reload with r, hot restart with R
```

## Install and permissions without touching the phone UI

These are the same things the setup screen asks for, done from adb:

```powershell
adb shell pm grant com.mobileagent android.permission.POST_NOTIFICATIONS
adb shell pm grant com.mobileagent android.permission.READ_MEDIA_IMAGES
adb shell appops set com.mobileagent MANAGE_EXTERNAL_STORAGE allow
adb shell settings put secure enabled_accessibility_services com.mobileagent/com.mobileagent.A11yService
adb shell settings put secure accessibility_enabled 1
```

Check it took:

```powershell
adb shell appops get com.mobileagent MANAGE_EXTERNAL_STORAGE
adb shell dumpsys accessibility | Select-String "Bound services"
```

Or run `.\tools\grant-permissions.ps1` — it does all of the above and prints the state.
**Re-run it after every install/update**: MIUI drops accessibility when the package is
replaced, and that is the one prompt you cannot answer remotely.

## Configure the model

Default is **OpenCode Go** — a subscription key from opencode.ai works like any OpenAI-compatible
provider, and the app sends `x-opencode-session` so a conversation stays on one route. Switch
providers with the chips at the top of Settings: OpenCode Go, OpenRouter, OpenAI, Groq, Gemini,
or any custom base URL. Keys are kept per provider, so switching back does not mean retyping.

Build-time preset in `lib/core/secrets.dart` (gitignored):

```dart
const String kApiKey = 'oc_sk_...';
const String kBaseUrl = 'https://opencode.ai/inference/go/openai/v1';
const String kModel = 'qwen3.8-flash';        // vision + tools
const bool kModelSeesImages = true;
const int kMaxTokens = 0;                      // 0 = provider default
const List<String> kFallbackModels = ['glm-5.3-flash', 'mimo-v2.6-flash'];
```

Fallbacks are tried only on 429/5xx and only before any token streamed. `kModelSeesImages: false`
switches `view_image` and `screenshot` off with a clear message instead of sending pixels to a
text-only model.

### Notes from testing

- **OpenCode Go** works through `https://opencode.ai/inference/go/openai/v1`. Free-tier models are
  refused for non-OpenCode clients ("Free models work in OpenCode"); the Go subscription models
  are not. `qwen3.8-flash` was verified end-to-end with tool calls and screen reads.
- **OpenCode Console (pay-as-you-go)** is a different key space: without credits it answers 402
  and says Go covers only the Go provider.
- **Groq free tier** caps input at 7000 tokens/minute; tool-heavy turns 429 constantly. The app
  waits out a short `retry-after`, then falls back down the model list.
- **`openai/gpt-oss-*` on Groq** sometimes emits a call to a pseudo-tool named `commentary` and
  the request is rejected server-side. qwen and the OpenCode models behaved correctly.
- Vision needs a multimodal model. With a text-only model the file and UI-tree tools still work,
  which covers most phone tasks.

## Fast iteration

Two separate things:

**Your dev loop.** `flutter run` gives Flutter hot reload: edit Dart, press `r`, see it on the
phone in about a second. Nothing is recompiled for Android; only the Dart kernel is swapped.

**The agent patching itself.** `configure_agent` writes `agent-config.json` into the app's
support directory (`/data/data/com.mobileagent/files/agent-config.json` on a debug build, visible
with `adb shell run-as com.mobileagent cat files/agent-config.json`). The next message merges it
over the saved settings: system prompt, model, step limit, vision flag.
Same file can be written by hand or by adb:

```json
{ "systemPrompt": "Always answer in Hebrew.", "maxSteps": 12 }
```

Settings survive. **Compiled code does not.** The APK holds AOT-compiled Dart, so the agent cannot
edit its own UI or tools and see the change live; that needs a rebuild and an install. One thing does
update without one:

- `configure_agent` writes prompt, model, step limit and accent, applied from the next message.

What it *can* change about its appearance through `configure_agent` is the accent colour:

```json
{ "accent": "#6EE7A0" }
```

## Memory

`~/.local/share/...` no — on device it lives in the app's files directory as `memory.md`. The agent
writes to it with `remember`, removes lines with `forget`, and the whole file is injected into the
system prompt of every session. Settings has a Memory card to read, edit or wipe it. Capped at
12 000 characters; new notes push out the oldest lines rather than being truncated.

## Building APKs on the phone

`build_apk` runs a small shell pipeline through Termux:

```
javac → d8 → aapt (manifest + res, generating R.java) → zip classes.dex → apksigner
```

`android.jar` is downloaded once into `~/android-sdk-lite` (platform 34, ~60 MB).
`install_apk` then hands the result to the system installer; Android requires the user to confirm.

The limit is real: this is a **framework-only** build. No AndroidX, no Compose, no Gradle projects,
because `aapt2` is not in Termux and AAR resources cannot be linked without it. Plain `.jar`
libraries (OkHttp, Gson) work. Small tools and thin WebView wrappers are the sweet spot.

## Termux (optional, for real scripts)

`run_command` sends a command to Termux through its documented `RUN_COMMAND` service and returns
stdout, stderr and the exit code — headless, no screen involved. Requires:

1. Termux installed (F-Droid, not Play).
2. `allow-external-apps=true` in `~/.termux/termux.properties`.
3. `com.termux.permission.RUN_COMMAND` granted to Mobile Agent (App info → Permissions →
   Additional permissions). `adb shell pm grant com.mobileagent com.termux.permission.RUN_COMMAND`.

With it the agent gets `python3`, `pip`, `git`, `clang`, `ffmpeg`, `sqlite3`, `aapt`, `d8` and
`apksigner`. Without it, the tool answers with instructions and the agent falls back to JavaScript
(`web_eval`) when the job allows. Building APKs on the phone is deliberately limited to
framework-only projects; `aapt2`/`zipalign` are absent, so AndroidX and Gradle builds stay on a
desktop. `install_apk` always needs a user tap; `install_update` is the signature-checked path, and
only a rooted phone installs without the system dialog.

## How it is put together

```
lib/
  core/       agent loop, LLM client (SSE + tool calls), tools, prompts, storage, settings
  state/      AppState: one ChangeNotifier, no dependencies
  ui/         chat, settings, setup, theme
android/app/src/main/kotlin/com/mobileagent/
  MainActivity.kt     method channel "mobileagent/device"
  DeviceBridge.kt     every native call, capability flags
  A11yService.kt      UI tree, gestures, text input, screenshots
  ImageOps.kt         decode, downscale, base64
  AgentRunService.kt  foreground service so long runs survive the screen turning off
```

The Dart side never checks `Platform.isAndroid`. It asks the bridge for `capabilities` and hides
tools the platform cannot honour, so a second bridge (iOS) is additive. See `PORTING-IOS.md`.

## Verified on device

Tested on a Poco X3 Pro, Android 13 (API 33), 1080×2400, with `qwen/qwen3.8-27b` on Groq:

- `open_app` resolved the system Settings (an exact label match wins over a third-party
  app also called "Settings") and launched it.
- `screen_ui` returned the accessibility tree with bounds; the model described the screen accurately.
- `type_text` put a Hebrew query into the Settings search field.
- `tap` / `long_press` dispatch gestures and wait for the completion callback before returning.
- `write_file` created `/storage/emulated/0/agent-test.txt` behind the in-app confirmation dialog.
- Threads persist across app restarts and reinstalls, and a stop mid-run leaves a repairable history.

## Tests

```powershell
flutter analyze
flutter test
```

Covers the SSE delta accumulator, tool-call assembly, wire format, path resolution, wire repair,
settings round-trip, runtime-override parsing, and the capability-based tool filter.

## Security

- Keys live in `lib/core/secrets.dart` (gitignored) or in app-private preferences.
- Nothing is proxied: the app talks straight to the provider you configure.
- Anything compiled into an APK can be extracted. Read `PUBLISHING.md` before sharing a build.
- The agent can read every file you can and act on screen. That is the point, but it is also the
  risk: keep `confirmDestructive` on.

## Credits and prior art

- [opencode-mobile-next](https://github.com/Eslamasabry/opencode-mobile-next) runs a real coding
  agent on Android inside a bundled Linux — excellent for code, but no screen control.
- [droidrun](https://github.com/droidrun) and its portal app pioneered on-device accessibility
  automation with a separate client. This app is the single-app version of that idea.
- This project is not affiliated with either.
