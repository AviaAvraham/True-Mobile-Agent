// Dart - integration_test/screen_refs_test.dart - on-device verification of the
// snapshot/ref screen-control loop (ui_snapshot + ui_do) with zero model calls.
//
// Run against a connected device:
//   flutter test integration_test -d <serial>
//
// WARNING: the flutter harness REPLACES com.mobileagent on the device and
// UNINSTALLS it when the run finishes — the app's threads and settings go with
// it. Before running, copy the app data out (run-as works on debug builds):
//   adb -s <serial> shell "run-as com.mobileagent tar cf - files" > data.tar
// After the run, reinstall the app, restore, and re-bind accessibility:
//   adb install -r -t <apk>;  adb -s <serial> shell "run-as com.mobileagent tar xf - " < data.tar
//   .\tools\grant-permissions.ps1 -Serial <serial>
// The suite itself skips (never fails) when accessibility is not bound.
//
// No driver.dart: plain `flutter test` on a device works since the binding
// below is all the runner needs.
// ignore_for_file: avoid_print
import 'dart:convert';
import 'dart:math';

import 'package:flutter_test/flutter_test.dart';
import 'package:integration_test/integration_test.dart';
import 'package:mobile_agent/core/bridge.dart';
import 'package:mobile_agent/core/settings.dart';
import 'package:mobile_agent/core/snapshot.dart';
import 'package:mobile_agent/core/tools.dart';

/// Roles that navigate without flipping a device state when tapped.
const _tappableRoles = {'Button', 'Item', 'Tab', 'MenuItem'};

final _headerId = RegExp(r'^screen (n\d+) ');
final _numberedLine = RegExp(r'^n\d+\s+[A-Za-z]');
final _stepHeader = RegExp(r'(\d+) step\(s\) · (\d+)ms');
final _okStep = RegExp(r'^ok\s+\d+\.', multiLine: true);
final _failStep = RegExp(r'^FAIL\s+\d+\.', multiLine: true);

final _tools = <String, ToolDef>{};
late ToolContext _ctx;
bool _screenReady = false;
ToolResult? _settingsSnapshot; // ui_snapshot output of the Settings screen
String? _settingsSnapId;

void main() {
  IntegrationTestWidgetsFlutterBinding.ensureInitialized();

  setUpAll(() async {
    final tools = buildTools();
    for (final tool in tools) {
      _tools[tool.name] = tool;
    }
    // ui tools never touch storage; the root is only needed by file tools.
    _ctx = ToolContext(
      settings: Settings(),
      confirm: (title, body) async => true,
      storageRoot: '/data/data/com.mobileagent/files',
    );
    final status = await Device.accessibilityStatus();
    print('accessibility status: $status');
    _screenReady = status['connected'] == true;
    if (!_screenReady) {
      print('SKIPPED: the accessibility service is not bound to '
          'com.mobileagent. Run .\\tools\\grant-permissions.ps1 -Serial '
          '<serial>, then re-run this suite.');
    }
  });

  tearDownAll(() async {
    // Leave the phone on the launcher, never inside a modal or an app.
    try {
      await Device.press('home');
      print('state restored: back on the launcher');
    } catch (e) {
      print('could not press home during teardown: $e');
    }
  });

  /// Bounded wait: bounded sleeps and a timeout-bounded uiWaitFor, no polling.
  Future<bool> openSettings() async {
    try {
      final result = await Device.openApp('Settings');
      if (result['ok'] != true) {
        print('SKIPPED: the Settings app is not available '
            '(${result['reason'] ?? result['error'] ?? 'openApp refused'}).');
        return false;
      }
    } on DeviceException catch (e) {
      print('SKIPPED: the Settings app is not available ($e).');
      return false;
    }
    // Settles early when the list is there; hard timeout otherwise.
    try {
      await Device.waitFor('Wi-Fi', timeoutMs: 5000);
    } on DeviceException {
      // Non-English ROM or an unusual Settings build; the snapshot below
      // still tells the truth.
    }
    await Future<void>.delayed(const Duration(milliseconds: 700));
    return true;
  }

  Future<ScreenSnapshot?> probeCapture() async {
    try {
      final cap = await Device.captureUi();
      if (cap['ok'] != true) return null;
      return snapshotFromCapture(cap, displayId: 'probe');
    } on DeviceException {
      return null;
    }
  }

  /// First visible, enabled, clickable, labelled row that is not an input,
  /// a switch, a checkbox or a slider — a tap target that only navigates.
  ScreenElement? pickRow(ScreenSnapshot snap,
      {Set<String> avoidLabels = const {}}) {
    bool ok(ScreenElement e) =>
        e.visible &&
        e.enabled &&
        e.interactive &&
        e.role != 'Edit' &&
        e.role != 'Switch' &&
        e.role != 'Checkbox' &&
        e.role != 'Slider' &&
        e.label.trim().isNotEmpty &&
        !e.label.contains('"') &&
        !avoidLabels.contains(e.label.toLowerCase());
    for (final e in snap.elements) {
      if (ok(e) && _tappableRoles.contains(e.role)) return e;
    }
    for (final e in snap.elements) {
      if (ok(e)) return e;
    }
    return null;
  }

  Future<ToolResult> runTool(String name, Map<String, dynamic> args) {
    final tool = _tools[name];
    if (tool == null) fail('tool $name is missing from buildTools()');
    return tool.run(args, _ctx);
  }

  test('ui_snapshot reads the live Settings screen as pure text', () async {
    if (!_screenReady) return;
    if (!await openSettings()) return;

    _settingsSnapshot = await runTool('ui_snapshot', const {});
    final content = _settingsSnapshot!.content;
    expect(_settingsSnapshot!.isError, isFalse, reason: content);

    final id = _headerId.firstMatch(content)?.group(1);
    expect(id, isNotNull, reason: 'header must carry a snapshot id:\n$content');
    _settingsSnapId = id;

    final lines = _numberedLine.allMatches(content).length;
    expect(lines, greaterThanOrEqualTo(5),
        reason: 'a Settings page has more than 5 labelled rows:\n$content');

    final bytes = utf8.encode(content).length;
    print('snapshot $id: $bytes bytes (budget 8192), $lines numbered lines');
    expect(bytes, lessThanOrEqualTo(8192),
        reason: 'ui_snapshot must stay under the 8 KB budget');

    print('--- first 15 lines ---');
    for (final line in content.split('\n').take(15)) {
      print(line);
    }
  });

  test('ui_do runs a 3-step ref batch in one call', () async {
    if (!_screenReady) return;
    final cached = SnapshotCache.last();
    if (cached == null || _settingsSnapId == null) {
      print('SKIPPED: no cached Settings snapshot from the previous case.');
      return;
    }
    expect(SnapshotCache.sameId(cached, _settingsSnapId!), isTrue,
        reason: 'cache holds ${cached.id}, wanted $_settingsSnapId');
    final row = pickRow(cached);
    if (row == null) {
      print('SKIPPED: no tappable labelled row in the Settings snapshot.');
      return;
    }

    final steps = jsonEncode([
      {'tap': 'n${row.ref}'},
      {'press': 'back'},
      {'openApp': 'com.mobileagent'},
    ]);
    final result =
        await runTool('ui_do', {'steps': steps, 'snapshotId': _settingsSnapId});
    expect(result.isError, isFalse, reason: result.content);

    final okSteps = _okStep.allMatches(result.content).length;
    print('batch row=${row.label} → $okSteps/3 steps ok');
    print(result.content.split('\n').take(4).join('\n'));
    expect(okSteps, 3, reason: result.content);
  });

  test('acting on a stale ref reports STALE_TARGET and taps nothing', () async {
    if (!_screenReady) return;
    if (!await openSettings()) return;

    // Snapshot the screen we are on (Settings), then move to another app.
    final result = await runTool('ui_snapshot', const {});
    expect(result.isError, isFalse, reason: result.content);
    final snapId = _headerId.firstMatch(result.content)?.group(1);
    final cached = SnapshotCache.last();
    expect(cached, isNotNull);

    final stale = await openAppOther();
    if (!stale) {
      print('SKIPPED: no second app available to change the screen.');
      return;
    }

    // The victim ref must name a label that is gone from the new screen.
    final fresh = await probeCapture();
    final freshLabels = <String>{
      if (fresh != null)
        for (final e in fresh.elements) e.label.toLowerCase(),
    };
    ScreenElement? victim;
    for (final e in cached!.elements) {
      if (e.visible &&
          e.enabled &&
          e.label.trim().isNotEmpty &&
          !e.label.contains('"') &&
          !freshLabels.contains(e.label.toLowerCase())) {
        victim = e;
        break;
      }
    }
    if (victim == null) {
      print('SKIPPED: every label of the snapshot also exists on the new '
          'screen, so no clean stale target exists.');
      return;
    }

    final acted = await runTool('ui_do', {
      'steps': jsonEncode([
        {'tap': 'n${victim.ref}'}
      ]),
      'snapshotId': snapId
    });
    final content = acted.content;
    print('stale target n${victim.ref} ("${victim.label}") →');
    print(content.split('\n').take(8).join('\n'));

    expect(acted.isError, isTrue, reason: 'a stale ref must fail, not tap');
    expect(content, matches(RegExp(r'STALE_TARGET|AMBIGUOUS_TARGET')));
    expect(content, contains('stopped at step 1'),
        reason: 'the run must stop before doing anything else');
    expect(_okStep.allMatches(content), isEmpty,
        reason: 'nothing may be reported as tapped');
    expect(_failStep.hasMatch(content), isTrue);
  });

  test('4-step ref batch round trip: 5 runs, median and p95', () async {
    if (!_screenReady) return;
    final times = <int>[];
    for (var run = 1; run <= 5; run++) {
      if (!await openSettings()) return;
      final snap = await runTool('ui_snapshot', const {});
      expect(snap.isError, isFalse, reason: snap.content);
      final snapId = _headerId.firstMatch(snap.content)?.group(1);
      final cached = SnapshotCache.last();
      expect(cached, isNotNull);
      final a = pickRow(cached!);
      if (a == null) {
        print('SKIPPED: no tappable labelled row for the timing batch.');
        return;
      }
      final b = pickRow(cached, avoidLabels: {a.label.toLowerCase()}) ?? a;
      final steps = jsonEncode([
        {'tap': 'n${a.ref}'},
        {'press': 'back'},
        {'tap': 'n${b.ref}'},
        {'press': 'back'},
      ]);
      final watch = Stopwatch()..start();
      final result =
          await runTool('ui_do', {'steps': steps, 'snapshotId': snapId});
      watch.stop();
      expect(result.isError, isFalse,
          reason: 'timing batch must pass: ${result.content}');
      final header = _stepHeader.firstMatch(result.content);
      final ms = int.parse(header!.group(2)!);
      times.add(ms);
      print('run $run: ${ms}ms on-device (wall clock '
          '${watch.elapsedMilliseconds}ms), refs n${a.ref}/n${b.ref}');
    }
    times.sort();
    final median = times[times.length ~/ 2];
    final p95 = times[min(times.length - 1, (times.length * 0.95).ceil() - 1)];
    print('4-step ref batch over 5 runs: median ${median}ms, '
        'p95 ${p95}ms (all: $times). Old executor baseline: 518ms.');
  });

  test('ui_snapshot output is text-only: no image payload rides along',
      () async {
    final result = _settingsSnapshot;
    if (result == null) {
      print('SKIPPED: the Settings snapshot case did not run.');
      return;
    }
    expect(result.images, isEmpty,
        reason: 'a text-only model must be able to consume ui_snapshot');
    expect(result.content, isNot(contains('base64')));
    expect(result.content, isNot(matches(RegExp(r'data:image'))));
    for (final line in result.content.split('\n')) {
      expect(line.length, lessThan(400),
          reason: 'snapshot lines stay short and readable: "$line"');
    }
    print('text-only path: ${utf8.encode(result.content).length} bytes, '
        'no image attachments, longest line '
        '${result.content.split('\n').map((l) => l.length).reduce(max)} chars');
  });
}

/// Opens a second app to change the screen; false when none is available.
/// com.mobileagent is guaranteed (it is the app under test), but the call can
/// still be refused, in which case the caller skips.
Future<bool> openAppOther() async {
  try {
    final result = await Device.openApp('com.mobileagent');
    if (result['ok'] != true) {
      print('openApp com.mobileagent refused: '
          '${result['reason'] ?? result['error'] ?? '?'}');
      return false;
    }
  } on DeviceException catch (e) {
    print('openApp com.mobileagent failed: $e');
    return false;
  }
  await Future<void>.delayed(const Duration(milliseconds: 900));
  return true;
}
