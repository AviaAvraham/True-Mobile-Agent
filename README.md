# Mobile Agent

An AI agent that runs **on your Android phone** and does things with it: browses your files,
looks at your images, and drives the screen of other apps through the accessibility service.

Bring your own model. Any OpenAI-compatible endpoint works: OpenCode Go, OpenRouter, OpenAI,
Groq, Gemini, or a local server on your LAN.

Kotlin + Jetpack Compose Android app (single `:app` module); Kotlin coroutines/Flow,
kotlinx.serialization, OkHttp, DataStore, AndroidX WebView.

---

## What it can do

| Area | Tools |
| --- | --- |
| Files | `list_dir`, `read_file`, `write_file`, `make_dir`, `delete_path`, `move_path`, `stat_path`, `search_files`, `grep_files` |
| Media | `list_media`, `view_image` (sends the pixels to a vision model), `screenshot` |
| Web | `fetch_url` (text), `web_open` / `web_snapshot` / `web_click_text` / `web_click` / `web_type` / `web_eval` / `web_close` (agent-owned hidden WebView, own cookies), `open_url` (the user's browser as a Custom Tab) |
| Screen | `screen_ui` (accessibility tree with exact bounds), `ui_snapshot` / `ui_find` / `ui_tap_text` / `ui_scroll_to` / `ui_wait_for` / `ui_hash` / `ui_do` / `tap_sequence` / `ui_dump`, `start_screen_control` / `stop_screen_control` / `drive_screen_control`, `tap`, `long_press`, `swipe`, `type_text`, `press`, `open_app`, `list_apps` |
| System | `clipboard`, `device_info`, `wait`, `run_command` (Termux, headless), `remember` / `forget` (durable memory), `add_routine` / `list_routines` / `remove_routine`, `save_macro` / `run_macro` / `list_macros` / `delete_macro`, `calendar`, `self_test`, `build_apk` + `install_apk`, `use_mcp` + dynamic `mcp_*` tools for configured MCP servers |

Destructive tools (delete, overwrite, move) ask you first unless you turn that off in Settings.

---

## Build

Requires JDK 17 and the Android SDK (compile/target 34, minSdk 26).

```powershell
cd android
.\gradlew.bat assembleDebug
adb install -r -t app\build\outputs\apk\debug\app-debug.apk
```

Release build (R8 shrinking + resource shrinking; signed with the debug key out of the box, so it
builds but is not distributable):

```powershell
.\gradlew.bat assembleRelease
adb install -r -t app\build\outputs\apk\release\app-release.apk
```

There is no hot reload: UI/tool code changes need a rebuild and install. Runtime settings and
`agent-config.json` apply without reinstalling.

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

Or run `.\tools\grant-permissions.ps1 -Serial <serial>` — it grants the full permission set
(media/audio/storage, calendar, location, microphone, notifications, Termux `RUN_COMMAND`,
`WRITE_SECURE_SETTINGS`), toggles the accessibility service so it rebinds, and prints the state.
**Re-run it after every install/update**: MIUI drops accessibility when the package is replaced,
and that is the one prompt you cannot answer remotely. Never force-stop the app while
`dumpsys accessibility` shows a non-empty `Binding services`: MIUI leaves the binding stuck until
the phone reboots.

## Configure the model

Default is **OpenCode Go** — a subscription key from opencode.ai works like any OpenAI-compatible
provider, and the app sends `x-opencode-session` so a conversation stays on one route. Switch
providers with the chips in Settings: OpenCode Go, OpenRouter, OpenAI, Groq, Gemini, or any custom
base URL. Keys are kept per provider and stored encrypted at rest with an Android Keystore key
(AES-GCM, `mobileagent_prefs_v1`) in the app's DataStore preferences, so switching back does not
mean retyping.

Optional build-time preset (gitignored `android/secrets.properties` or environment variables with
the same names):

```properties
MOBILEAGENT_API_KEY=oc_sk_...
MOBILEAGENT_BASE_URL=https://opencode.ai/inference/go/openai/v1
MOBILEAGENT_MODEL=qwen3.8-flash
MOBILEAGENT_MODEL_SEES_IMAGES=true
MOBILEAGENT_MAX_TOKENS=0
MOBILEAGENT_FALLBACK_MODELS=glm-5.3-flash,mimo-v2.6-flash
```

Fallbacks are tried on 429/5xx and only before any token streamed. With
`MOBILEAGENT_MODEL_SEES_IMAGES=false` (or the vision flag off) the prompt tells the model the
model is text-only and `screenshot` / `view_image` are refused with a clear message.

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

## Runtime overrides (`agent-config.json`)

The app reads `agent-config.json` from its files directory
(`/data/data/com.mobileagent/files/agent-config.json`) before each message and merges the
whitelisted keys over saved settings: `systemPrompt`, `model`, `baseUrl`, `maxSteps`,
`temperature`, `maxTokens`, `stream`, `vision`. It can be written by hand or via adb on a debug
build:

```powershell
adb shell "run-as com.mobileagent sh -c 'cat > files/agent-config.json'"  # debug build: paste the JSON, Ctrl-Z
adb shell run-as com.mobileagent cat files/agent-config.json               # read it back
```

```json
{ "systemPrompt": "Always answer in Hebrew.", "maxSteps": 12, "accent": "#6EE7A0" }
```

`accent` overrides the accent colour (`#RRGGBB`). Security-critical flags (`allowWrites`,
`confirmDestructive`, `permissionMode`, ...) are never read from that file. Compiled Kotlin/DEX
changes still need a rebuild and install.

## Memory

On device it lives in the app's files directory as `memory.md`. The agent writes to it with
`remember`, removes lines with `forget`, and the whole file is injected into the system prompt of
every session. Settings has a Memory card to read, edit or wipe it. Capped at 12 000 characters;
new notes push out the oldest lines rather than being truncated.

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
desktop. `install_apk` always hands the APK to the system installer, which needs a user tap.

## How it is put together

```
android/app/src/main/kotlin/com/mobileagent/
  model/      JSON models, Settings, ProviderPreset, RuntimeConfig, Secrets, usage
  storage/    DataStore settings (Keystore-encrypted), thread/memory/macro/routine files, agent-config.json
  llm/        OkHttp LLM client: chat completions, SSE, Responses API, models catalog
  agent/      Agent loop, RunController, AppState, snapshot parsing/ref resolution, permissions
  tools/      the 59 built-ins (file/media/shell/memory/macros/routines/calendar/web/screen) + MCP tools
  mcp/        MCP presets, Streamable HTTP client, OAuth (PKCE), encrypted server store
  platform/   PlatformFacade, accessibility/overlay/screen backends, WebView + cookies, speech,
              calendar, Termux, notifications, clipboard, image ops
  app/        MobileAgentApp, AppContainer, AppEvents, foreground/accessibility services
  ui/         Compose screens (chat, composer, model sheet, permissions, settings, setup, browser,
              usage), theme, markdown, widgets
android/app/src/test/         JVM/Robolectric unit + widget tests (753)
android/app/src/sharedTest/   FakeLlmServer shared by JVM and instrumented tests
android/app/src/androidTest/  instrumentation E2E suite (41 tests)
tools/ci/                     emulator prepare + lane runner scripts
tools/grant-permissions.ps1   adb permission + accessibility setup
```

Platform features sit behind `PlatformFacade` (capabilities + typed suspend calls) and
`AppEvents`; `buildTools` filters tools by capability, so unimplemented platform features hide
their tools rather than failing at call time. See `PORTING-IOS.md` for what a non-Android port
would mean.

## Verified on device

Tested on a Poco X3 Pro, Android 13 (API 33), MIUI 13 (1080×2400) and across the emulator CI
matrix (API 33/34 full suite, API 28 smoke):

- The full instrumentation suite (41 tests across 18 classes) reports `OK (41 tests)` on the
  phone with the real accessibility service: app flows, overlay bar lifecycle, real screen
  refs/`ui_do` batches, calendar, Termux background commands, and scripted LLM turns via the
  in-process fake server. The calendar not-granted copy path is unit-tested; the E2E
  assumption gates skip when a precondition is absent (e.g. Termux is absent on emulators).
- Emulator CI (API 33/34): 41 tests run, 0 failures; the 2 Termux tests assumption-skip because
  Termux is absent there. API 28 lane runs the 3 core smoke tests.

## Tests

```powershell
cd android
.\gradlew.bat testDebugUnitTest lintDebug
```

Covers the SSE delta accumulator, tool-call assembly, wire format, path resolution, wire repair,
settings round-trip, runtime-override parsing, the capability-based tool filter, Compose screens
and the agent loop. `lintDebug` reports two pre-existing `MissingPermission` errors in
`PlatformFacade.kt` under `abortOnError = false`; the build does not fail on them.

Instrumentation E2E (device/emulator), emulator CI lanes and the mandatory physical-phone run are
documented in `docs/testing.md`. CI is `.github/workflows/ci.yml` (unit/lint, APKs, emulator
matrix on `master`).

## Security

- Keys entered in Settings are stored encrypted at rest with an Android Keystore key; an optional
  build-time preset lives in gitignored `android/secrets.properties` (or environment variables) and
  is compiled into the APK automatically. Never commit it.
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
