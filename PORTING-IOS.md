# Porting to iOS

The app is an Android-only Kotlin + Jetpack Compose app (single `:app` module, API 26–34). There
is no iOS target and no Flutter/Dart bridge any more. Platform behaviour sits behind
`com.mobileagent.platform.PlatformFacade` (typed suspend calls + `capabilities`) and
`AppEvents`; the agent loop, tools, LLM client and MCP client call that facade. An iOS port
means a new Swift (or Compose Multiplatform) UI plus a platform layer that implements the facade
on iOS — the Android `platform/` backends, services and Compose UI do not run there.

## What iOS can actually do

| Capability | Android | iOS | Why |
| --- | --- | --- | --- |
| Read/write files | whole shared storage | app sandbox + user-picked folders via `UIDocumentPicker` | iOS has no global filesystem |
| Photos | `MediaStore` | `PHPhotoLibrary` / `PHPicker` | fine |
| Apps list | launcher activities | not possible | no API |
| Open an app | package or label | `UIApplication.open(url:)` with a known scheme only | no lookup |
| Clipboard | yes | `UIPasteboard` | fine |
| Screenshots | accessibility API | `ReplayKit` broadcast, user must start it; or `UIScreen` capture of your own app only | no silent capture |
| Read UI of other apps | `AccessibilityService` | **impossible** | platform sandbox |
| Tap/swipe/type in other apps | `AccessibilityService` | **impossible** | platform sandbox |

So the honest iOS product is a **file, photo and clipboard agent** that can act inside its own
documents. Screen control is not a porting problem; it does not exist on iOS.

## What a port would need

1. A new platform layer implementing the calls the agent needs behind `PlatformFacade`
   (`capabilities`, files, media, clipboard, device info, notifications, speech, calendar,
   browser/WebView, Termux-equivalent shell is absent). Report `screenControl=false`,
   `apps=false`, `screenshots=false` so `buildTools` hides the tools that cannot be honoured.
2. A new UI (SwiftUI or Compose Multiplatform) for chat, composer, settings, setup, usage and
   the in-app browser.
3. Ports of the platform-touching helpers: Keystore-backed at-rest encryption (Keychain on iOS),
   DataStore replacement, WebView cookie bridge, image decoding/EXIF rotation.

## Definition of done for an iOS port

1. It builds and launches on a simulator/device with no Android code linked.
2. Setup shows only the file/photo permission steps; the screen-control step is hidden because
   `capabilities['screenControl']` is false.
3. `list_dir`, `read_file`, `write_file`, `view_image`, `clipboard`, `device_info` work through
   the UI, and the tool list in Settings contains no screen-control or app-control tools.
