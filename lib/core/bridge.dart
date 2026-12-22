// Dart - lib/core/bridge.dart - typed access to the Kotlin device bridge
import 'package:flutter/services.dart';

class DeviceException implements Exception {
  DeviceException(this.message);
  final String message;
  @override
  String toString() => message;
}

class Device {
  static const MethodChannel _channel = MethodChannel('mobileagent/device');

  static Future<dynamic> _call(String method,
      [Map<String, dynamic>? args]) async {
    try {
      return await _channel.invokeMethod(method, args ?? const {});
    } on PlatformException catch (e) {
      throw DeviceException(e.message ?? 'Device call failed: $method');
    } on MissingPluginException {
      throw DeviceException(
          'Native bridge missing. This build only supports Android.');
    }
  }

  /// What the current platform bridge supports. Dart code must branch on this,
  /// never on Platform.isAndroid directly.
  static Future<Map<String, bool>> capabilities() async {
    final raw = await _call('capabilities') as Map?;
    return {
      for (final entry in (raw ?? const {}).entries)
        entry.key.toString(): entry.value == true,
    };
  }

  static Future<bool> allFiles() async => (await _call('allFiles')) == true;

  static Future<void> requestAllFiles() => _call('requestAllFiles');

  static Future<bool> accessibilityEnabled() async =>
      (await _call('accessibilityEnabled')) == true;

  /// Enabled in Settings vs actually connected to this process (stale after reinstall).
  static Future<Map<String, bool>> accessibilityStatus() async {
    final raw = await _call('accessibilityStatus') as Map?;
    return {
      'enabled': raw?['enabled'] == true,
      'connected': raw?['connected'] == true,
    };
  }

  /// Toggles the service to force a rebind. Needs WRITE_SECURE_SETTINGS.
  static Future<bool> fixAccessibility() async =>
      (await _call('fixAccessibility')) == true;

  static Future<void> openAccessibilitySettings() =>
      _call('openAccessibilitySettings');

  static Future<void> requestNotifications() => _call('requestNotifications');

  static Future<void> requestMedia() => _call('requestMedia');

  static Future<bool> calendarAccess() async =>
      (await _call('calendarAccess')) == true;

  static Future<void> requestCalendar() => _call('requestCalendar');

  /// The device's current position from LocationManager. Asks for the runtime
  /// permission itself and waits briefly for a fix, so the first tap works.
  /// Throws [DeviceException] when permission is refused or no fix arrives.
  static Future<Map<String, dynamic>> currentLocation() async =>
      Map<String, dynamic>.from(await _call('currentLocation') as Map);

  /// One utterance through the system SpeechRecognizer. Asks for RECORD_AUDIO
  /// itself and returns the transcript (possibly empty). Throws
  /// [DeviceException] when permission is refused or no recogniser exists.
  static Future<String> listen({int timeoutMs = 15000}) async {
    final raw = await _call('speech', {'timeoutMs': timeoutMs}) as Map?;
    return (raw?['text'] as String? ?? '').trim();
  }

  /// Read-only calendar instances in [days] from [fromMillis] (default now).
  /// [calendarName] filters to one calendar by display name (see
  /// [calendars]); empty means all visible calendars.
  static Future<List<Map<String, dynamic>>> calendar({
    String query = '',
    int days = 7,
    int max = 20,
    int? fromMillis,
    String calendarName = '',
  }) async {
    final raw = await _call('calendar', {
      'query': query,
      'days': days,
      'max': max,
      if (fromMillis != null) 'fromMillis': fromMillis,
      'calendarName': calendarName,
    }) as List?;
    return [
      for (final item in raw ?? const [])
        Map<String, dynamic>.from(item as Map),
    ];
  }

  /// Creates one event in the device calendar provider. Throws
  /// [DeviceException] when write access is missing or no writable
  /// calendar exists. [calendarName] picks a specific calendar by display
  /// name (see [calendars]); empty means the primary writable calendar.
  static Future<Map<String, dynamic>> calendarInsert({
    required String title,
    String description = '',
    String location = '',
    required int startMs,
    required int endMs,
    bool allDay = false,
    String timeZoneId = '',
    String calendarName = '',
  }) async =>
      Map<String, dynamic>.from(await _call('calendarInsert', {
        'title': title,
        'description': description,
        'location': location,
        'startMillis': startMs,
        'endMillis': endMs,
        'allDay': allDay,
        'timeZoneId': timeZoneId,
        'calendarName': calendarName,
      }) as Map);

  /// Visible calendars with writability, for choosing where to write.
  static Future<List<Map<String, dynamic>>> calendars() async {
    final raw = await _call('calendars') as List?;
    return [
      for (final item in raw ?? const [])
        Map<String, dynamic>.from(item as Map),
    ];
  }

  /// Deletes one event by id (ids come from [calendar] results), verifying
  /// bridge-side that the event lives on [calendarName] before deleting.
  static Future<Map<String, dynamic>> calendarDelete(String eventId,
          {String calendarName = ''}) async =>
      Map<String, dynamic>.from(await _call('calendarDelete', {
        'eventId': eventId,
        'calendarName': calendarName,
      }) as Map);

  static Future<Map<String, dynamic>> deviceInfo() async =>
      Map<String, dynamic>.from(await _call('deviceInfo') as Map);

  static Future<Map<String, dynamic>> screenshot(
          {int maxPx = 1400, int quality = 82}) async =>
      Map<String, dynamic>.from(
        await _call('screenshot', {'maxPx': maxPx, 'quality': quality}) as Map,
      );

  static Future<Map<String, dynamic>> encodeImage(String path,
          {int maxPx = 1400, int quality = 82}) async =>
      Map<String, dynamic>.from(
        await _call('encodeImage',
            {'path': path, 'maxPx': maxPx, 'quality': quality}) as Map,
      );

  /// System document picker. Null when the user backs out. The native side
  /// copies the file into the app cache, so `path` is always readable.
  static Future<Map<String, dynamic>?> pickFile() async {
    final raw = await _call('pickFile') as Map?;
    return raw == null ? null : Map<String, dynamic>.from(raw);
  }

  static Future<String> ui({int maxNodes = 260}) async =>
      (await _call('ui', {'maxNodes': maxNodes}) as String?) ?? '';

  /// Matches for a label, with bounds. Cheaper than dumping the whole tree.
  static Future<String> findUi(String query, {int max = 10}) async =>
      (await _call('uiFind', {'query': query, 'max': max}) as String?) ?? '[]';

  /// Scrolls the current list until the label appears. Runs entirely on-device.
  static Future<String> scrollTo(
    String text, {
    int maxSwipes = 6,
    bool forward = true,
  }) async =>
      (await _call('uiScrollTo', {
        'text': text,
        'maxSwipes': maxSwipes,
        'forward': forward,
      }) as String?) ??
      '{"found":false}';

  /// Polls the tree for a label; no screenshots, no model turns.
  static Future<String> waitFor(String text, {int timeoutMs = 4000}) async =>
      (await _call('uiWaitFor', {'text': text, 'timeoutMs': timeoutMs})
          as String?) ??
      '{"found":false}';

  /// Cheap revision of the visible tree, for "did anything change".
  static Future<String> screenHash() async =>
      (await _call('uiHash') as String?) ?? 'none';

  /// Executes a whole step list natively. [steps] is a JSON array.
  static Future<String> runSteps(String steps) async =>
      (await _call('uiSteps', {'steps': steps}) as String?) ??
      '{"ok":false,"error":"no bridge"}';

  /// One raw walk of the tree: element records plus the capture id that
  /// [uiAct] uses to reach the held node references.
  static Future<Map<String, dynamic>> captureUi(
          {int maxNodes = 600, String? changedFrom}) async =>
      Map<String, dynamic>.from(await _call('uiCapture', {
        'maxNodes': maxNodes,
        if (changedFrom != null && changedFrom.isNotEmpty)
          'changedFrom': changedFrom,
      }) as Map);

  /// Acts on the element the resolver matched in capture [captureId]. The
  /// native side refreshes the held node, verifies [expected] and performs
  /// [action] (tap/toggle/longPress/type/scroll).
  static Future<Map<String, dynamic>> uiAct(
    String action, {
    required int captureId,
    required int ref,
    required String path,
    required String expected,
    String text = '',
    bool clear = false,
    bool forward = true,
  }) async =>
      Map<String, dynamic>.from(await _call('uiAct', {
        'action': action,
        'captureId': captureId,
        'ref': ref,
        'path': path,
        'expected': expected,
        'text': text,
        'clear': clear,
        'direction': forward ? 'forward' : 'backward',
      }) as Map);

  /// Finds a label and taps it semantically (click action, not a pixel).
  static Future<Map<String, dynamic>> tapUiText(String text,
          {int index = 0}) async =>
      Map<String, dynamic>.from(
          await _call('uiTapText', {'text': text, 'index': index}) as Map);

  static Future<bool> tap(double x, double y) async =>
      ((await _call('tap', {'x': x, 'y': y}) as Map)['ok']) == true;

  static Future<bool> longPress(double x, double y) async =>
      ((await _call('longPress', {'x': x, 'y': y}) as Map)['ok']) == true;

  static Future<bool> swipe(double x1, double y1, double x2, double y2,
          {int durationMs = 300}) async =>
      ((await _call('swipe', {
        'x1': x1,
        'y1': y1,
        'x2': x2,
        'y2': y2,
        'durationMs': durationMs,
      }) as Map)['ok']) ==
      true;

  static Future<Map<String, dynamic>> typeText(String text,
          {bool submit = false}) async =>
      Map<String, dynamic>.from(
          await _call('typeText', {'text': text, 'submit': submit}) as Map);

  static Future<bool> press(String key) async =>
      ((await _call('press', {'key': key}) as Map)['ok']) == true;

  static Future<Map<String, dynamic>> openApp(String query) async =>
      Map<String, dynamic>.from(
          await _call('openApp', {'query': query}) as Map);

  static Future<List<Map<String, dynamic>>> listApps(
      {String query = ''}) async {
    final raw = await _call('listApps', {'query': query}) as List?;
    return [
      for (final item in raw ?? const []) Map<String, dynamic>.from(item as Map)
    ];
  }

  static Future<Map<String, dynamic>> clipboard(
          {String action = 'get', String text = ''}) async =>
      Map<String, dynamic>.from(
        await _call('clipboard', {'action': action, 'text': text}) as Map,
      );

  /// Real browser surface (Custom Tab), optionally as a bottom sheet.
  static Future<void> openUrl(String url, {bool partial = true}) =>
      _call('openUrl', {'url': url, 'partial': partial});

  /// Opens [url] in the user's default browser (plain ACTION_VIEW), unlike
  /// [openUrl]'s in-app Custom Tab bottom sheet. Used for links tapped in
  /// chat. Throws [DeviceException] when no browser can handle it.
  static Future<void> openExternalUrl(String url) =>
      _call('openExternalUrl', {'url': url});

  /// A Google OAuth deep link that arrived before Dart was listening
  /// (cold start from the browser redirect); consumed once.
  static Future<String?> takeOAuthRedirect() async =>
      await _call('takeOAuthRedirect') as String?;

  // ---- agent-owned WebView ------------------------------------------------

  static Future<Map<String, dynamic>> webOpen(String url) async =>
      Map<String, dynamic>.from(await _call('webOpen', {'url': url}) as Map);

  static Future<Map<String, dynamic>> webSnapshot() async =>
      Map<String, dynamic>.from(await _call('webSnapshot') as Map);

  static Future<Map<String, dynamic>> webClick(int index) async =>
      Map<String, dynamic>.from(
          await _call('webClick', {'index': index}) as Map);

  static Future<Map<String, dynamic>> webType(int index, String text,
          {bool submit = false}) async =>
      Map<String, dynamic>.from(
        await _call('webType', {'index': index, 'text': text, 'submit': submit})
            as Map,
      );

  static Future<Map<String, dynamic>> webEval(String script) async =>
      Map<String, dynamic>.from(
          await _call('webEval', {'script': script}) as Map);

  static Future<void> webClose() => _call('webClose');

  static Future<void> hideControlIndicator() => _call('hideIndicator');

  static Future<void> showControlIndicator(
          [String text = 'Mobile Agent is working']) =>
      _call('showIndicator', {'text': text});

  /// Clears the "overlay was hidden" latch so the next run can show it.
  static Future<void> armControlIndicator() => _call('armIndicator');

  /// Explicit screen-control session: shows the bottom bar (recent actions,
  /// Stop) and enables native gestures until stopped. Returns false when the
  /// accessibility service is momentarily unbound (a rebind will replay the
  /// request natively, but this call did not start anything).
  static Future<bool> startControlSession() async =>
      (await _call('startControl')) == true;

  static Future<void> stopControlSession({bool bringToFront = true}) =>
      _call('stopControl', {'bringToFront': bringToFront});

  /// At-rest encryption for stored secrets (provider keys, MCP tokens):
  /// AES-GCM under an Android-Keystore key, returned base64. Throws
  /// [DeviceException] where the native side is unavailable (host tests).
  static Future<String> secureEncrypt(String plain) async {
    final value = (await _call('secureEncrypt', {'text': plain})) as String?;
    if (value == null || value.isEmpty) {
      throw DeviceException('secureEncrypt returned nothing');
    }
    return value;
  }

  static Future<String> secureDecrypt(String cipherBase64) async =>
      (await _call('secureDecrypt', {'text': cipherBase64})) as String? ?? '';

  /// Hands an APK to the system installer (the user taps Install).
  static Future<Map<String, dynamic>> installApk(String path) async =>
      Map<String, dynamic>.from(
          await _call('installApk', {'path': path}) as Map);

  /// A prompt sent by Tasker/IFTTT/adb while the app was closed, or null.
  static Future<String?> takePrompt() async {
    final value = await _call('takePrompt') as String?;
    return (value == null || value.trim().isEmpty) ? null : value;
  }

  /// Shows the pending approval in the notification shade, so it is reachable
  /// while the agent is in another app.
  static Future<void> notifyConfirm(String title, String body) =>
      _call('notifyConfirm', {'title': title, 'body': body});

  static Future<void> dismissConfirm() => _call('dismissConfirm');

  static Future<bool> scheduleRoutine(
    String id,
    DateTime at,
    String prompt, {
    bool daily = true,
    int hour = 7,
    int minute = 0,
  }) async =>
      await _call('scheduleRoutine', {
        'id': id,
        'atMillis': at.millisecondsSinceEpoch,
        'prompt': prompt,
        'daily': daily,
        'hour': hour,
        'minute': minute,
      }) ==
      true;

  static Future<void> cancelRoutine(String id) =>
      _call('cancelRoutine', {'id': id});

  static Future<Map<String, dynamic>> runCommand(
    String command, {
    String? workdir,
    int timeoutSec = 120,
    bool stream = false,
    String? title,
  }) async =>
      Map<String, dynamic>.from(
        await _call('runCommand', {
          'command': command,
          if (workdir != null) 'workdir': workdir,
          'timeoutSec': timeoutSec,
          // Absent = plain run, byte-identical to the pre-streaming protocol.
          if (stream) 'stream': true,
          // Short label for the live preview and the completion note.
          if (title != null && title.isNotEmpty) 'title': title,
        }) as Map,
      );

  /// Marks a streamed job detached: it keeps running in Termux and its
  /// completion arrives as a termuxDone push (plus a notification) instead
  /// of through the pending tool call.
  static Future<void> detachCommand(int jobId) =>
      _call('detachCommand', {'jobId': jobId});

  static Future<List<Map<String, dynamic>>> media(
      {String kind = 'image', int limit = 60}) async {
    final raw = await _call('media', {'kind': kind, 'limit': limit}) as List?;
    return [
      for (final item in raw ?? const []) Map<String, dynamic>.from(item as Map)
    ];
  }

  static Future<bool> startRun(String title) async =>
      ((await _call('startRun', {'title': title}) as Map)['ok']) == true;

  static Future<void> stopRun() => _call('stopRun');

  static Future<void> toast(
    String text, {
    bool long = false,
    bool onlyIfBackground = false,
  }) =>
      _call('toast', {
        'text': text,
        if (long) 'long': true,
        if (onlyIfBackground) 'onlyIfBackground': true,
      });
}
