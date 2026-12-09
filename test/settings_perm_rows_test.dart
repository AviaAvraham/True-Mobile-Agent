// Dart - test/settings_perm_rows_test.dart - grant rows flip on their own
//
// The bug this file pins down: after granting Photos or Notifications the
// row kept showing "grant" until the app was restarted or Refresh was
// tapped. The fix reads the real state at every moment the platform
// actually offers — the runtime dialog's own answer push, the native
// appop watch that fires when the system commits a permission change, the
// resume from a system page, and the screen being shown or focused again.
// No timer is involved anywhere. Every device call runs through a mocked
// mobileagent/device channel, so each test decides which platform event
// (or none at all) is allowed to close the loop.
import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:shared_preferences/shared_preferences.dart';

import 'package:mobile_agent/core/models.dart';
import 'package:mobile_agent/core/settings.dart';
import 'package:mobile_agent/core/store.dart';
import 'package:mobile_agent/state/app_state.dart';
import 'package:mobile_agent/ui/route_observer.dart';
import 'package:mobile_agent/ui/settings_screen.dart';
import 'package:mobile_agent/ui/theme.dart';
import 'package:mobile_agent/ui/widgets.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  setUp(() async {
    SharedPreferences.setMockInitialValues(const {});
  });

  /// What the fake device reports. Tests flip these directly to decide
  /// when the "system" grants a permission.
  final device = _FakeDevice();

  late Directory tempDir;

  setUp(() async {
    tempDir = Directory.systemTemp.createTempSync('agent-perm-rows');
    device.reset();
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(
      const MethodChannel('mobileagent/device'),
      (call) async => device.handle(call),
    );
    // path_provider's default channel never answers inside fake-async, and
    // a successful answer would drop MemoryStore into real dart:io anyway.
    // Null makes getApplicationSupportDirectory throw synchronously, which
    // MemoryStore.read() already treats as "no memory file".
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(
      const MethodChannel('plugins.flutter.io/path_provider'),
      (call) async => null,
    );
  });

  tearDown(() {
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(
      const MethodChannel('mobileagent/device'),
      null,
    );
    try {
      tempDir.deleteSync(recursive: true);
    } catch (_) {}
  });

  Future<AppState> bootState() async {
    // A real ThreadStore would hit dart:io's event loop, which never runs
    // inside the fake-async zone; the grant loop only ever calls list().
    final store = _SyncListStore(tempDir);
    return AppState.forTest(SettingsStore(), store);
  }

  Widget harness(AppState app) => AppScope(
        state: app,
        child: MaterialApp(
          theme: buildAppTheme(),
          navigatorObservers: [routeObserver],
          home: const SettingsScreen(),
        ),
      );

  /// Scrolls the row into view and taps its grant button. The test surface
  /// is made tall enough to hold the whole Settings list first, so every
  /// tap lands without scroll-position luck.
  Future<void> showWholeList(WidgetTester tester) async {
    await tester.binding.setSurfaceSize(const Size(800, 4200));
    addTearDown(() async {
      await tester.binding.setSurfaceSize(null);
    });
    await tester.pump();
    // Settings opens on the category list; the permission rows live under
    // Phone access.
    await tester.tap(find.text('Phone access'));
    await tester.pump();
  }

  Future<void> tapGrant(String label, WidgetTester tester) async {
    final row = find.ancestor(
      of: find.text(label),
      matching: find.byType(PermRow),
    );
    await tester.dragUntilVisible(
      row,
      find.byType(ListView),
      const Offset(0, -250),
    );
    await tester.tap(find.descendant(of: row, matching: find.text('grant')));
    await tester.pump();
  }

  /// The row is ticked when its PermRow carries the green check icon.
  Finder rowTick(String label) => find.descendant(
        of: find.ancestor(of: find.text(label), matching: find.byType(PermRow)),
        matching: find.byIcon(Icons.check_circle),
      );

  testWidgets(
      'the appop watch flips a granted row with no dialog push and no '
      'resume: the state source alone closes the loop', (tester) async {
    final app = await bootState();
    await tester.pumpWidget(harness(app));
    await showWholeList(tester);

    // requestMedia opens the runtime dialog and nothing else happens: the
    // MIUI gallery-style hand-off commits the grant with the app never
    // paused. The native watcher reports the commit.
    await tapGrant('Photos and video', tester);
    device.mediaGranted = true;
    app.permStateChanged();

    await tester.pump(const Duration(milliseconds: 100));
    await tester.pump(const Duration(milliseconds: 100));

    expect(rowTick('Photos and video'), findsOneWidget);
    expect(find.text('Photos and video granted'), findsOneWidget);
    expect(device.requested, contains('requestMedia'));
    // The other four rows are still waiting on their own grants.
    expect(find.text('grant'), findsNWidgets(4));
  });

  testWidgets(
      'a granted dialog push with the state landed flips the row immediately',
      (tester) async {
    final app = await bootState();
    await tester.pumpWidget(harness(app));
    await showWholeList(tester);

    await tapGrant('Notifications', tester);
    device.notificationsGranted = true;
    app.permDialogAnswered(true);
    await tester.pump(const Duration(milliseconds: 100));
    await tester.pump(const Duration(milliseconds: 100));

    expect(rowTick('Notifications'), findsOneWidget);
    expect(find.text('Notifications granted'), findsOneWidget);
    expect(find.text('Notifications are still off'), findsNothing);
  });

  testWidgets(
      'a granted push whose state has not landed keeps waiting: no premature '
      'explain sheet, the appop watch closes the loop when the state commits',
      (tester) async {
    final app = await bootState();
    await tester.pumpWidget(harness(app));
    await showWholeList(tester);

    // The MIUI media flow: the dialog answers "granted" while the real
    // state lands only after the gallery trip.
    await tapGrant('Photos and video', tester);
    app.permDialogAnswered(true);
    await tester.pump(const Duration(milliseconds: 100));

    // No explain sheet while the grant may still be mid-flight.
    expect(find.text('Photos and video is still off'), findsNothing);
    expect(find.text('grant'), findsNWidgets(5));

    // The commit lands with no further dialog event; the watch reports it.
    device.mediaGranted = true;
    app.permStateChanged();
    await tester.pump(const Duration(milliseconds: 100));
    await tester.pump(const Duration(milliseconds: 100));

    expect(rowTick('Photos and video'), findsOneWidget);
    expect(find.text('Photos and video granted'), findsOneWidget);
  });

  testWidgets(
      'a state push that is still missing is not a dead end: no premature '
      'sheet, the denied dialog push still ends in the explain sheet',
      (tester) async {
    final app = await bootState();
    await tester.pumpWidget(harness(app));
    await showWholeList(tester);

    await tapGrant('Notifications', tester);
    // Something else in the package's permission set changed mid-flow;
    // the pending row keeps waiting.
    app.permStateChanged();
    await tester.pump(const Duration(milliseconds: 100));
    expect(find.text('Notifications are still off'), findsNothing);
    expect(find.text('grant'), findsNWidgets(5));

    // The user refused the dialog: the real dead end, explained.
    app.permDialogAnswered(false);
    await tester.pump(const Duration(milliseconds: 100));
    await tester.pump(const Duration(seconds: 1));
    final navState = tester.state(find.byType(Navigator)) as NavigatorState;
    debugPrint('sheets visible: '
        '${find.text('Notifications are still off').evaluate().length}, '
        'nav canPop: ${navState.canPop()}');
    debugDumpApp();

    expect(find.text('Notifications are still off'), findsOneWidget);
    expect(
        find.textContaining('pm grant com.mobileagent '
            'android.permission.POST_NOTIFICATIONS'),
        findsOneWidget);
    expect(find.text('Notifications granted'), findsNothing);
  });

  testWidgets(
      'returning from the system Settings page flips the row: resume re-reads '
      'the pending permission', (tester) async {
    final app = await bootState();
    await tester.pumpWidget(harness(app));
    await showWholeList(tester);

    // The All-files hand-off walks to MIUI's page; the user grants it
    // while away (the fake device lands the state directly).
    await tapGrant('All files access', tester);
    device.allFilesGranted = true;
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.paused);
    await tester.pump();
    tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
    await tester.pump(const Duration(milliseconds: 100));
    await tester.pump(const Duration(milliseconds: 100));

    expect(rowTick('All files access'), findsOneWidget);
    expect(find.text('All files access granted'), findsOneWidget);
  });

  testWidgets(
      'shown: the screen re-reads the real state, so a grant that landed '
      'outside this screen is on the rows at first paint', (tester) async {
    device.mediaGranted = true;
    final app = await bootState();
    await tester.pumpWidget(harness(app));
    await showWholeList(tester);
    await tester.pump(const Duration(milliseconds: 100));

    expect(rowTick('Photos and video'), findsOneWidget);
    expect(find.text('Photos and video granted'), findsNothing);
    expect(find.text('grant'), findsNWidgets(4));
  });

  testWidgets(
      'focused again: a route above popped and the rows re-read the state '
      'that changed while they were covered', (tester) async {
    final app = await bootState();
    await tester.pumpWidget(harness(app));
    await showWholeList(tester);
    expect(rowTick('Notifications'), findsNothing);

    final navigator = tester.state(find.byType(Navigator)) as NavigatorState;
    // push() returns a future that completes only when the route pops, so
    // it is intentionally not awaited.
    navigator.push(MaterialPageRoute<void>(
      builder: (_) => const Scaffold(body: SizedBox()),
    ));
    await tester.pumpAndSettle();

    // The grant lands while the rows are covered (adb, the system page).
    device.notificationsGranted = true;
    navigator.pop();
    await tester.pumpAndSettle();

    expect(rowTick('Notifications'), findsOneWidget);
  });

  testWidgets(
      'system back on a category page returns to the category list, not '
      'out of Settings', (tester) async {
    final app = await bootState();
    await tester.pumpWidget(harness(app));
    await showWholeList(tester);
    expect(find.text('Model'), findsNothing);

    await tester.binding.handlePopRoute();
    await tester.pump();

    expect(find.text('Model'), findsOneWidget);
    expect(find.text('All files access'), findsNothing);
  });

  Future<void> pumpSettings(WidgetTester tester, AppState app) async {
    await tester.binding.setSurfaceSize(const Size(800, 2400));
    addTearDown(() async {
      await tester.binding.setSurfaceSize(null);
    });
    await tester.pumpWidget(harness(app));
    await tester.pump();
  }

  testWidgets('re-tapping the selected provider chip keeps typed fields',
      (tester) async {
    final app = await bootState();
    await pumpSettings(tester, app);
    await tester.tap(find.text('Model'));
    await tester.pump();
    final apiKey = find.byType(TextField).at(1);
    await tester.enterText(apiKey, 'typed-secret');
    await tester.tap(find.text('OpenCode Go'));
    await tester.pump();
    expect(
      tester.widget<TextField>(apiKey).controller!.text,
      'typed-secret',
    );
  });

  testWidgets('permission mode chip applies instantly, without Save',
      (tester) async {
    final app = await bootState();
    await pumpSettings(tester, app);
    await tester.tap(find.text('Behaviour'));
    await tester.pump();
    await tester.tap(find.text('Unrestricted'));
    await tester.pump();
    expect(app.settings.permissionMode, PermissionMode.unrestricted);
  });

  testWidgets('MCP dialog stays open on an invalid endpoint', (tester) async {
    final app = await bootState();
    await pumpSettings(tester, app);
    await tester.tap(find.text('Connections'));
    await tester.pump();
    await tester.tap(find.text('Add custom'));
    await tester.pumpAndSettle();
    await tester.enterText(
      find.widgetWithText(TextField, 'Endpoint URL'),
      'ftp://example.com/mcp',
    );
    await tester.tap(find.text('Save & connect'));
    await tester.pump();
    expect(find.text('Add MCP server'), findsOneWidget);
    await tester.tap(find.text('Cancel'));
    await tester.pumpAndSettle();
    expect(find.text('Add MCP server'), findsNothing);
  });

  testWidgets('About category renders its cards', (tester) async {
    final app = await bootState();
    await pumpSettings(tester, app);
    await tester.tap(find.text('About'));
    await tester.pump();
    expect(find.text('SCREEN LOOP'), findsOneWidget);
    expect(find.text('ABOUT'), findsOneWidget);
  });

  testWidgets('category list shows all five categories with status',
      (tester) async {
    final app = await bootState();
    await pumpSettings(tester, app);
    for (final title in [
      'Model',
      'Behaviour',
      'Phone access',
      'Connections',
      'About',
    ]) {
      expect(find.text(title), findsOneWidget, reason: title);
    }
    expect(find.text('0/5 granted'), findsOneWidget);
    expect(find.text('none'), findsOneWidget);
  });
}

class _FakeDevice {
  bool allFilesGranted = false;
  bool mediaGranted = false;
  bool notificationsGranted = false;
  bool calendarGranted = false;

  final requested = <String>[];

  void reset() {
    allFilesGranted = false;
    mediaGranted = false;
    notificationsGranted = false;
    calendarGranted = false;
    requested.clear();
  }

  Object? handle(MethodCall call) {
    switch (call.method) {
      case 'capabilities':
        return <String, bool>{};
      case 'allFiles':
        return allFilesGranted;
      case 'accessibilityStatus':
        return {'enabled': false, 'connected': false};
      case 'calendarAccess':
        return calendarGranted;
      case 'takePrompt':
        return null;
      case 'deviceInfo':
        return {
          'media': mediaGranted,
          'notifications': notificationsGranted,
          'allFiles': allFilesGranted,
        };
      case 'requestNotifications':
        requested.add(call.method);
        return null;
      case 'requestMedia':
        requested.add(call.method);
        return null;
      case 'requestCalendar':
        requested.add(call.method);
        return null;
      case 'requestAllFiles':
        requested.add(call.method);
        return null;
      default:
        return null;
    }
  }
}

/// dart:io futures only complete on the real event loop, which fake-async
/// tests never run — a real ThreadStore would hang AppState.refresh()
/// before notifyListeners() and the row could never flip. The grant loop
/// only ever calls list(), so this subclass answers synchronously.
class _SyncListStore extends ThreadStore {
  _SyncListStore(super.dir);

  @override
  Future<List<ThreadMeta>> list() async => const [];
}
