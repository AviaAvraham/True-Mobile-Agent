# Porting to iOS

Nothing in `lib/` is Android-specific except `lib/core/bridge.dart`, which is a thin,
typed wrapper over one MethodChannel. Everything else — agent loop, tools, prompts,
storage, UI — is plain Dart and compiles unchanged.

Adding iOS means writing **one Swift class** that answers the same method names, plus
`flutter create --platforms ios .` to generate the Xcode project. No Dart edits except
relaxing the capability flags.

## What iOS can actually do

| Capability | Android | iOS | Why |
| --- | --- | --- | --- |
| Read/write files | whole shared storage | app sandbox + user-picked folders via `UIDocumentPicker` | iOS has no global filesystem |
| Photos | MediaStore | `PHPhotoLibrary` / `PHPicker` | fine |
| Apps list | launcher activities | not possible | no API |
| Open an app | package or label | `UIApplication.open(url:)` with a known scheme only | no lookup |
| Clipboard | yes | `UIPasteboard` | fine |
| Screenshots | accessibility API | `ReplayKit` broadcast, user must start it; or `UIScreen` capture of your own app only | no silent capture |
| Read UI of other apps | AccessibilityService | **impossible** | platform sandbox |
| Tap/swipe/type in other apps | AccessibilityService | **impossible** | platform sandbox |

So the honest iOS product is a **file, photo and clipboard agent** that can act inside
its own documents. Screen control is not a porting problem; it does not exist.

## Bridge contract

One channel: `mobileagent/device`. Every method returns a value or throws a
`FlutterError` with a human-readable message. Dart already branches on `capabilities`,
so an unimplemented method only has to throw.

```
capabilities        -> {platform, files, media, apps, clipboard, screenControl, screenshots}
allFiles            -> bool
requestAllFiles     -> void            (open Settings for the app)
accessibilityEnabled-> bool
openAccessibilitySettings -> void
requestNotifications-> void
requestMedia        -> void
deviceInfo          -> {manufacturer, model, android, sdk, screenWidth, screenHeight,
                        density, storageRoot, storageTotal, storageFree, battery,
                        charging, network, allFiles, accessibility}
screenshot          -> {base64, width, height}
encodeImage         -> {base64, width, height, scaledWidth, scaledHeight, bytes}
                       input: {path, maxPx, quality}; path may be content://
ui                  -> string             (empty string if unsupported)
tap / longPress     -> {ok}               inputs: {x, y}
swipe               -> {ok}               inputs: {x1, y1, x2, y2, durationMs}
typeText            -> {ok, submitted?}   inputs: {text, submit}
press               -> {ok}               input: {key}
openApp             -> {ok, package}      input: {query}
listApps            -> [{package, label}] input: {query}
clipboard           -> string | true      inputs: {action: get|set, text}
media               -> [{uri, name, size, date, album}] inputs: {kind, limit}
startRun / stopRun  -> void               input: {title}
toast               -> void               input: {text}
```

Swift sketch:

```swift
class DeviceBridge: NSObject {
  static func register(_ messenger: FlutterBinaryMessenger) {
    let channel = FlutterMethodChannel(name: "mobileagent/device", binaryMessenger: messenger)
    channel.setMethodCallHandler { call, result in
      switch call.method {
      case "capabilities":
        result(["platform": "ios", "files": true, "media": true,
                "apps": false, "clipboard": true,
                "screenControl": false, "screenshots": false])
      case "allFiles": result(true)
      case "requestAllFiles": result(nil)
      case "accessibilityEnabled": result(false)
      case "openAccessibilitySettings": result(false)
      default:
        result(FlutterError(code: "unsupported",
                            message: "\(call.method) is not available on iOS",
                            details: nil))
      }
    }
  }
}
```

Register it from `AppDelegate.application(_:didFinishLaunchingWithOptions:)` before
`GeneratedPluginRegistrant.register(with: self)`.

## Definition of done for an iOS port

1. `flutter build ios --no-codesign` succeeds.
2. Setup screen shows file/photo steps only; screen-control step is hidden
   (it already keys off `capabilities['screenControl']`).
3. `list_dir`, `read_file`, `write_file`, `view_image`, `clipboard`, `device_info`,
   `configure_agent` verified through the UI.
4. The tool list in Settings shows no screen tools, and the system prompt says so.
