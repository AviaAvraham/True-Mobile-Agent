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
import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:shared_preferences/shared_preferences.dart';

import 'package:mobile_agent/core/llm.dart';
import 'package:mobile_agent/core/models.dart';
import 'package:mobile_agent/core/settings.dart';
import 'package:mobile_agent/core/store.dart';
import 'package:mobile_agent/state/app_state.dart';
import 'package:mobile_agent/ui/model_sheet.dart';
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

  Future<AppState> bootState({
    Future<List<ModelInfo>> Function(Settings)? catalogFetcher,
  }) async {
    // A real ThreadStore would hit dart:io's event loop, which never runs
    // inside the fake-async zone; the grant loop only ever calls list().
    final store = _SyncListStore(tempDir);
    return AppState.forTest(
      SettingsStore(),
      store,
      catalogFetcher: catalogFetcher,
    );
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

  testWidgets(
      'classifier model on Model tab persists, clears to regular model, '
      'and resets on provider switch', (tester) async {
    final app = await bootState();
    await app.updateSettings(
      app.settings.copyWith(
        temperature: 0.7,
        maxTokens: 2048,
        fallbackModels: const ['legacy-fallback'],
      ),
    );
    await pumpSettings(tester, app);
    await tester.tap(find.text('Model'));
    await tester.pump();

    // Removed provider controls are gone from Settings > Model.
    expect(find.widgetWithText(TextField, 'Model'), findsNothing);
    expect(find.widgetWithText(TextField, 'Fallback models'), findsNothing);
    expect(find.widgetWithText(TextField, 'Temperature'), findsNothing);
    expect(find.widgetWithText(TextField, 'Max tokens'), findsNothing);
    expect(find.textContaining('OpenCode Console free models'), findsOneWidget);

    final classifierField = find.widgetWithText(TextField, 'Classifier model');
    expect(classifierField, findsOneWidget);
    expect(
      tester.widget<TextField>(classifierField).controller!.text,
      isEmpty,
    );
    expect(
      tester.widget<TextField>(classifierField).decoration?.helperText,
      'Auto mode · uses chat model when empty',
    );
    expect(find.byTooltip('Use chat model'), findsNothing);

    // Changing the active chat model (as from the composer sheet) updates the
    // effective classifier model without cluttering Settings helper text.
    await app.updateSettings(app.settings.copyWith(model: 'my-main-model'));
    await tester.pump();
    expect(app.settings.effectiveClassifierModel, 'my-main-model');
    expect(
      tester.widget<TextField>(classifierField).decoration?.helperText,
      'Auto mode · uses chat model when empty',
    );

    // Whitespace-only input keeps classifierModel empty and hides clear icon.
    await tester.enterText(classifierField, '   ');
    await tester.pump(const Duration(milliseconds: 700));
    expect(app.settings.classifierModel, '');
    expect(find.byTooltip('Use chat model'), findsNothing);
    // Saving Settings clears legacy temperature/maxTokens/fallbackModels.
    expect(app.settings.temperature, isNull);
    expect(app.settings.maxTokens, isNull);
    expect(app.settings.fallbackModels, isEmpty);

    // Typing a custom classifier model autosaves and updates effective model.
    await tester.enterText(classifierField, 'fast-classifier');
    await tester.pump(const Duration(milliseconds: 700));
    expect(app.settings.classifierModel, 'fast-classifier');
    expect(app.settings.effectiveClassifierModel, 'fast-classifier');
    expect(
      tester.widget<TextField>(classifierField).decoration?.helperText,
      'Used by Auto mode',
    );

    // Tapping clear within 600ms of typing cancels the pending debounce timer
    // so it cannot overwrite the cleared value.
    await tester.enterText(classifierField, 'pending-before-clear');
    await tester.pump(const Duration(milliseconds: 100));
    await tester.tap(find.byTooltip('Use chat model'));
    await tester.pump(const Duration(milliseconds: 700));
    expect(app.settings.classifierModel, '');
    expect(app.settings.effectiveClassifierModel, app.settings.model);

    // Switching provider chips within 600ms of typing cancels the debounce
    // timer, switches to the preset's starter model, hides the OpenCode note,
    // and clears the previous classifier override.
    await tester.enterText(classifierField, 'opencode-only-classifier');
    await tester.pump(const Duration(milliseconds: 100));
    await tester.tap(find.text('Google Gemini'));
    await tester.pump(const Duration(milliseconds: 700));
    expect(app.settings.provider, 'gemini');
    expect(app.settings.model, ProviderPreset.gemini.model);
    expect(app.settings.classifierModel, '');
    expect(find.textContaining('OpenCode Console free models'), findsNothing);
    expect(
      tester.widget<TextField>(classifierField).controller!.text,
      isEmpty,
    );
    expect(app.settings.effectiveClassifierModel, app.settings.model);
  });

  testWidgets('classifier value shows and persists the same on any provider',
      (tester) async {
    final app = await bootState();
    await app.updateSettings(
      app.settings.copyWith(
        provider: 'gemini',
        model: 'gemini-3.5-flash-lite',
        classifierModel: 'glm-5.3-flash',
      ),
    );
    await pumpSettings(tester, app);
    await tester.tap(find.text('Model'));
    await tester.pump();
    final field = find.widgetWithText(TextField, 'Classifier model');
    expect(
      tester.widget<TextField>(field).controller!.text,
      'glm-5.3-flash',
    );
    expect(find.byTooltip('Use chat model'), findsOneWidget);
    expect(
      tester.widget<TextField>(field).decoration?.helperText,
      'Used by Auto mode',
    );
    expect(app.settings.effectiveClassifierModel, 'glm-5.3-flash');
  });

  testWidgets(
      'leaving Model subpage flushes pending classifier autosave and '
      'Restore defaults clears it', (tester) async {
    final app = await bootState();
    await pumpSettings(tester, app);
    await tester.tap(find.text('Model'));
    await tester.pump();

    final classifierField = find.widgetWithText(TextField, 'Classifier model');
    await tester.enterText(classifierField, 'flushed-on-back');
    // Back out to the category list before the 600ms debounce expires.
    await tester.pump(const Duration(milliseconds: 100));
    await tester.tap(find.byIcon(Icons.arrow_back));
    await tester.pump();
    expect(app.settings.classifierModel, 'flushed-on-back');

    // Restore defaults clears the custom classifier model.
    await tester.tap(find.text('About'));
    await tester.pump();
    final restoreBtn = find.text('Restore default settings');
    await tester.scrollUntilVisible(restoreBtn, 200);
    await tester.tap(restoreBtn);
    await tester.pumpAndSettle();
    await tester.tap(find.widgetWithText(FilledButton, 'Restore defaults'));
    await tester.pumpAndSettle();
    expect(app.settings.classifierModel, '');
    expect(app.settings.effectiveClassifierModel, app.settings.model);

    await tester.tap(find.byIcon(Icons.arrow_back));
    await tester.pump();
    await tester.tap(find.text('Model'));
    await tester.pump();
    expect(
      tester.widget<TextField>(classifierField).controller!.text,
      isEmpty,
    );
  });

  testWidgets('Model tab renders cleanly on narrow 360dp mobile viewport',
      (tester) async {
    await tester.binding.setSurfaceSize(const Size(360, 800));
    addTearDown(() => tester.binding.setSurfaceSize(null));

    final app = await bootState();
    await app.updateSettings(
      app.settings.copyWith(
        provider: 'openrouter',
        model: 'anthropic/claude-sonnet-4.5',
        classifierModel: 'google/gemini-3.5-flash-lite',
      ),
    );
    await tester.pumpWidget(harness(app));
    await tester.pump();
    await tester.tap(find.text('Model'));
    await tester.pumpAndSettle();

    final classifierField = find.widgetWithText(TextField, 'Classifier model');
    await tester.dragUntilVisible(
      classifierField,
      find.byType(ListView),
      const Offset(0, -200),
    );
    expect(classifierField, findsOneWidget);
    expect(find.byTooltip('Use chat model'), findsOneWidget);
    expect(find.byTooltip('Pick classifier model from provider'), findsOneWidget);
    expect(tester.takeException(), isNull);
  });

  testWidgets(
      'classifier picker reuses showModelSheet without effort menu or recents write',
      (tester) async {
    final app = await bootState();
    await app.updateSettings(
      app.settings.copyWith(
        provider: 'gemini',
        model: 'gemini-3.8-flash',
        classifierModel: '',
        recentModels: const ['gemini-3.8-flash'],
      ),
    );
    app.catalog = const [
      ModelInfo(
        id: 'gemini-3.5-flash-lite',
        name: 'Gemini 3.5 Flash Lite',
        vision: true,
        efforts: ['low', 'high'],
      ),
      ModelInfo(
        id: 'gemini-3.8-flash',
        name: 'Gemini 3.8 Flash',
        vision: true,
        efforts: ['medium'],
      ),
      ModelInfo(
        id: 'text-embedding-004',
        name: 'Text Embedding',
        kind: 'embedding',
      ),
    ];
    await pumpSettings(tester, app);
    await tester.tap(find.text('Model'));
    await tester.pump();

    await tester.tap(find.byTooltip('Pick classifier model from provider'));
    await tester.pumpAndSettle();

    // Custom sheet title (not the composer's "Select model").
    expect(find.text('Select model'), findsNothing);
    expect(find.text('Classifier model'), findsNWidgets(2));
    // Non-chat models are filtered out.
    expect(find.text('Text Embedding'), findsNothing);
    // Effort menus are suppressed even for effort-capable models.
    expect(find.text('Default'), findsNothing);
    expect(find.byIcon(Icons.arrow_drop_down), findsNothing);
    // Effective classifier (active regular model when override is empty) is
    // highlighted as selected, including ListTile.selected for TalkBack.
    final rows = tester.widgetList<ModelRow>(find.byType(ModelRow)).toList();
    expect(
      rows.firstWhere((r) => r.model.id == 'gemini-3.8-flash').selected,
      isTrue,
    );
    expect(
      rows.firstWhere((r) => r.model.id == 'gemini-3.5-flash-lite').selected,
      isFalse,
    );
    final selectedTile = tester.widget<ListTile>(
      find.ancestor(
        of: find.text('Gemini 3.8 Flash'),
        matching: find.byType(ListTile),
      ),
    );
    final unselectedTile = tester.widget<ListTile>(
      find.ancestor(
        of: find.text('Gemini 3.5 Flash Lite'),
        matching: find.byType(ListTile),
      ),
    );
    expect(selectedTile.selected, isTrue);
    expect(unselectedTile.selected, isFalse);

    await tester.tap(find.text('Gemini 3.5 Flash Lite'));
    await tester.pumpAndSettle();

    final classifierField = find.widgetWithText(TextField, 'Classifier model');
    expect(
      tester.widget<TextField>(classifierField).controller!.text,
      'gemini-3.5-flash-lite',
    );
    expect(app.settings.classifierModel, 'gemini-3.5-flash-lite');
    expect(app.settings.effectiveClassifierModel, 'gemini-3.5-flash-lite');
    // Active chat model and recentModels are untouched.
    expect(app.settings.model, 'gemini-3.8-flash');
    expect(app.settings.recentModels, ['gemini-3.8-flash']);

    // Reopening the picker highlights the explicit classifier override instead
    // of the chat model.
    await tester.tap(find.byTooltip('Pick classifier model from provider'));
    await tester.pumpAndSettle();
    final rowsAfter =
        tester.widgetList<ModelRow>(find.byType(ModelRow)).toList();
    expect(
      rowsAfter
          .firstWhere((r) => r.model.id == 'gemini-3.5-flash-lite')
          .selected,
      isTrue,
    );
    expect(
      rowsAfter.firstWhere((r) => r.model.id == 'gemini-3.8-flash').selected,
      isFalse,
    );
  });

  testWidgets(
      'showModelSheet hides spinner on fetch error or zero-chat catalog',
      (tester) async {
    var shouldFail = true;
    final app = await bootState(
      catalogFetcher: (_) async {
        if (shouldFail) throw Exception('401 bad key');
        return const [
          ModelInfo(
            id: 'text-embedding-004',
            name: 'Text Embedding',
            kind: 'embedding',
          ),
        ];
      },
    );
    await pumpSettings(tester, app);
    await tester.tap(find.text('Model'));
    await tester.pump();

    // Error state: shows error message and Reload without an infinite spinner.
    await tester.tap(find.byTooltip('Pick classifier model from provider'));
    await tester.pumpAndSettle();
    expect(find.textContaining('401 bad key'), findsOneWidget);
    expect(find.byType(CircularProgressIndicator), findsNothing);
    expect(find.text('Reload'), findsOneWidget);

    // Zero chat-capable models: shows empty-chat message without a spinner.
    shouldFail = false;
    await tester.tap(find.text('Reload'));
    await tester.pumpAndSettle();
    expect(find.text('No chat models available.'), findsOneWidget);
    expect(find.byType(CircularProgressIndicator), findsNothing);
  });

  testWidgets(
      'classifier picker flushes pending key edit and reloads invalidated catalog',
      (tester) async {
    final fetchedKeys = <String>[];
    final app = await bootState(
      catalogFetcher: (settings) async {
        fetchedKeys.add(settings.effectiveApiKey);
        return const [
          ModelInfo(id: 'fresh-model', name: 'Fresh Model'),
        ];
      },
    );
    await app.updateSettings(
      app.settings.copyWith(provider: 'gemini', apiKey: 'old-key'),
    );
    app.catalog = const [
      ModelInfo(id: 'stale-model', name: 'Stale Model'),
    ];
    await pumpSettings(tester, app);
    await tester.tap(find.text('Model'));
    await tester.pump();

    // Edit API key and immediately open the picker before the 600ms debounce.
    final keyField = find.widgetWithText(TextField, 'API key');
    await tester.enterText(keyField, 'new-key');
    await tester.pump(const Duration(milliseconds: 100));
    await tester.tap(find.byTooltip('Pick classifier model from provider'));
    await tester.pumpAndSettle();

    expect(fetchedKeys, ['new-key']);
    expect(find.text('Fresh Model'), findsOneWidget);
    expect(find.text('Stale Model'), findsNothing);
  });

  test(
      'AppState.updateSettings invalidates catalog and responsesModels on '
      'provider/baseUrl/key changes and drops stale in-flight loads and errors',
      () async {
    final providerACompleter = Completer<List<ModelInfo>>();
    final staleErrorCompleter = Completer<List<ModelInfo>>();
    final providerBCompleter = Completer<List<ModelInfo>>();
    var callCount = 0;
    final app = await bootState(
      catalogFetcher: (settings) {
        callCount++;
        if (settings.provider == 'opencode') return providerACompleter.future;
        if (settings.provider == 'groq') return staleErrorCompleter.future;
        if (settings.provider == 'openrouter') return providerBCompleter.future;
        return Future.value([
          ModelInfo(
            id: '${settings.provider}-model',
            name: 'New Model',
            responses: settings.provider == 'gemini',
          ),
        ]);
      },
    );

    // Seed an existing catalog and error.
    app.catalog = const [ModelInfo(id: 'cached-1')];
    app.catalogError = 'old error';

    // Unrelated edits keep the cached catalog intact.
    await app.updateSettings(
      app.settings.copyWith(
        classifierModel: 'fast-classifier',
        maxSteps: 12,
        model: 'other-chat-model',
      ),
    );
    expect(app.catalog.map((m) => m.id), ['cached-1']);
    expect(app.catalogError, 'old error');

    // Changing provider clears catalog and error.
    await app.updateSettings(app.settings.copyWith(provider: 'gemini'));
    expect(app.catalog, isEmpty);
    expect(app.catalogError, isEmpty);

    // Reload for gemini (learns responsesModels), then change baseUrl -> clears
    // both catalog and responsesModels.
    await app.loadCatalog();
    expect(app.catalog.map((m) => m.id), ['gemini-model']);
    expect(app.settings.responsesModels, {'gemini-model'});
    await app.updateSettings(
      app.settings.copyWith(baseUrl: 'https://custom.example/v1'),
    );
    expect(app.catalog, isEmpty);
    expect(app.settings.responsesModels, isEmpty);

    // Reload, then change API key -> clears catalog.
    await app.loadCatalog();
    expect(app.catalog.map((m) => m.id), ['gemini-model']);
    await app.updateSettings(app.settings.copyWith(apiKey: 'sk-fresh'));
    expect(app.catalog, isEmpty);

    // Switch back to opencode and start an in-flight load.
    await app.updateSettings(app.settings.copyWith(provider: 'opencode'));
    final staleLoad = app.loadCatalog();
    expect(callCount, 3);

    // Switch to openai before opencode's fetch resolves; openai loads cleanly.
    await app.updateSettings(app.settings.copyWith(provider: 'openai'));
    await app.loadCatalog();
    expect(app.catalog.map((m) => m.id), ['openai-model']);

    // Completing the stale opencode fetch must not clobber openai's catalog.
    providerACompleter.complete(const [ModelInfo(id: 'stale-opencode-model')]);
    await staleLoad;
    expect(app.catalog.map((m) => m.id), ['openai-model']);

    // A stale fetch that throws must not overwrite catalogError or clear
    // catalogLoading for the new provider's active fetch.
    await app.updateSettings(app.settings.copyWith(provider: 'groq'));
    final staleErrorLoad = app.loadCatalog();
    await app.updateSettings(app.settings.copyWith(provider: 'openrouter'));
    final activeLoad = app.loadCatalog();
    expect(app.catalogLoading, isTrue);

    staleErrorCompleter.completeError(Exception('stale groq failure'));
    await staleErrorLoad;
    expect(app.catalogError, isEmpty);
    expect(app.catalogLoading, isTrue);

    providerBCompleter.complete(const [ModelInfo(id: 'openrouter-model')]);
    await activeLoad;
    expect(app.catalogLoading, isFalse);
    expect(app.catalogError, isEmpty);
    expect(app.catalog.map((m) => m.id), ['openrouter-model']);
  });

  test(
      'AppState.loadCatalog ignores provider switch while responsesModels save '
      'is pending and normalizeLoadedSettings strips removed tuning fields',
      () async {
    final saveGate = Completer<void>();
    final delayedStore = _DelayedSettingsStore(saveGate);
    final app = await AppState.forTest(
      delayedStore,
      _SyncListStore(tempDir),
      catalogFetcher: (settings) async => [
        ModelInfo(id: '${settings.provider}-resp', responses: true),
      ],
    );

    // Start loadCatalog: fetch resolves immediately, then suspends on save.
    final firstLoad = app.loadCatalog();
    await Future<void>.delayed(Duration.zero);

    // Switch provider while responsesModels persistence is still pending.
    final switchFuture =
        app.updateSettings(app.settings.copyWith(provider: 'gemini'));
    expect(app.catalog, isEmpty);
    expect(app.catalogError, isEmpty);

    // Unblock the delayed save: the stale load must not poison catalogError.
    saveGate.complete();
    await firstLoad;
    await switchFuture;
    expect(app.catalogError, isEmpty);
    expect(app.settings.provider, 'gemini');
    expect(app.settings.responsesModels, isEmpty);

    // Upgraded installs with saved temperature/maxTokens/fallbackModels are
    // normalized on boot, and fresh Settings() defaults fallbackModels to [].
    expect(Settings().fallbackModels, isEmpty);
    final upgraded = AppState.normalizeLoadedSettings(
      Settings(
        temperature: 0.6,
        maxTokens: 1024,
        fallbackModels: const ['old-fallback'],
      ),
    );
    expect(upgraded.temperature, isNull);
    expect(upgraded.maxTokens, isNull);
    expect(upgraded.fallbackModels, isEmpty);
  });

  test(
      'stale in-flight HTTP /models fetch does not repopulate LlmClient '
      'Responses API routing cache after endpoint switch', () async {
    final prevOverrides = HttpOverrides.current;
    HttpOverrides.global = null;
    addTearDown(() {
      HttpOverrides.global = prevOverrides;
      LlmClient.clearResponsesCache();
    });

    final releaseStaleModels = Completer<void>();
    final requestedPaths = <String>[];

    final staleServer = await HttpServer.bind(InternetAddress.loopbackIPv4, 0);
    addTearDown(() => staleServer.close(force: true));
    staleServer.listen((req) async {
      await releaseStaleModels.future;
      req.response.headers.contentType = ContentType.json;
      req.response.write(jsonEncode({
        'data': [
          {'id': 'shared-model', 'recommended_api': 'responses'},
        ],
      }));
      await req.response.close();
    });

    final freshServer = await HttpServer.bind(InternetAddress.loopbackIPv4, 0);
    addTearDown(() => freshServer.close(force: true));
    freshServer.listen((req) async {
      requestedPaths.add(req.uri.path);
      req.response.headers.contentType = ContentType.json;
      if (req.uri.path.endsWith('/models')) {
        req.response.write(jsonEncode({
          'data': [
            {'id': 'shared-model'},
          ],
        }));
      } else {
        req.response.write(jsonEncode({
          'choices': [
            {
              'message': {'role': 'assistant', 'content': 'ok'},
              'finish_reason': 'stop',
            },
          ],
        }));
      }
      await req.response.close();
    });

    final app = await bootState();
    await app.updateSettings(
      app.settings.copyWith(
        provider: 'opencode',
        baseUrl: 'http://127.0.0.1:${staleServer.port}/v1',
        model: 'shared-model',
      ),
    );

    // Start /models against the old endpoint (hangs until releaseStaleModels).
    final staleLoad = app.loadCatalog();
    await Future<void>.delayed(const Duration(milliseconds: 20));

    // Switch to the new endpoint and load its catalog (chat-completions model).
    await app.updateSettings(
      app.settings.copyWith(
        provider: 'custom',
        baseUrl: 'http://127.0.0.1:${freshServer.port}/v1',
        model: 'shared-model',
      ),
    );
    await app.loadCatalog();
    expect(app.settings.responsesModels, isEmpty);

    // Let the stale /models HTTP response finish; it must not pollute LlmClient
    // into routing 'shared-model' over /responses on the new endpoint.
    releaseStaleModels.complete();
    await staleLoad;

    requestedPaths.clear();
    final turn = await LlmClient(app.settings.copyWith(stream: false)).chat(
      messages: const [
        {'role': 'user', 'content': 'hi'},
      ],
      tools: const [],
    );
    expect(turn.text, 'ok');
    expect(requestedPaths, ['/v1/chat/completions']);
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

class _DelayedSettingsStore extends SettingsStore {
  _DelayedSettingsStore(this._firstSaveGate);

  final Completer<void> _firstSaveGate;
  bool _gatedOnce = false;

  @override
  Future<void> save(Settings settings) async {
    if (!_gatedOnce) {
      _gatedOnce = true;
      await _firstSaveGate.future;
    }
    await super.save(settings);
  }
}
