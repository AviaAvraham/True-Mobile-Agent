// Dart - test/return_to_chat_test.dart - return-to-chat mode, toast, and UI
import 'dart:convert';
import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:mobile_agent/core/agent.dart';
import 'package:mobile_agent/core/models.dart';
import 'package:mobile_agent/core/settings.dart';
import 'package:mobile_agent/core/store.dart';
import 'package:mobile_agent/core/tools.dart';
import 'package:mobile_agent/state/app_state.dart';
import 'package:mobile_agent/ui/route_observer.dart';
import 'package:mobile_agent/ui/settings_screen.dart';
import 'package:mobile_agent/ui/theme.dart';
import 'package:shared_preferences/shared_preferences.dart';

import 'support/fake_llm.dart';

Map<String, dynamic> _call(String id, String name, String arguments) =>
    {'id': id, 'name': name, 'arguments': arguments};

class _SyncThreadStore extends ThreadStore {
  _SyncThreadStore(super.dir);

  final Map<String, ChatThread> saved = {};

  @override
  Future<void> save(ChatThread thread) async {
    saved[thread.id] = thread;
  }

  @override
  Future<void> prune({int keep = 40}) async {}

  @override
  Future<List<ThreadMeta>> list() async => const [];
}

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  const deviceChannel = MethodChannel('mobileagent/device');
  const pathChannel = MethodChannel('plugins.flutter.io/path_provider');

  late FakeLlmServer server;
  late Directory tempDir;
  late List<({String method, Map<String, dynamic> args})> deviceCalls;

  setUp(() async {
    HttpOverrides.global = null;
    SharedPreferences.setMockInitialValues(<String, Object>{});
    server = FakeLlmServer();
    await server.start();
    tempDir = await Directory.systemTemp.createTemp('return_to_chat_test_');
    deviceCalls = [];

    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(pathChannel, (call) async {
      if (call.method == 'getApplicationSupportDirectory') return tempDir.path;
      return null;
    });

    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(deviceChannel, (call) async {
      final args = call.arguments == null
          ? const <String, dynamic>{}
          : Map<String, dynamic>.from(call.arguments as Map);
      deviceCalls.add((method: call.method, args: args));
      switch (call.method) {
        case 'deviceInfo':
          return <String, dynamic>{'storageRoot': tempDir.path};
        case 'allFiles':
          return true;
        case 'accessibilityStatus':
          return <String, dynamic>{'enabled': true, 'connected': true};
        case 'startControl':
          return true;
        case 'startRun':
          return <String, dynamic>{'ok': true};
        case 'uiHash':
          return 'hash-${deviceCalls.length}';
        default:
          return null;
      }
    });
  });

  tearDown(() async {
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(deviceChannel, null);
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(pathChannel, null);
    await server.close();
    if (tempDir.existsSync()) tempDir.deleteSync(recursive: true);
  });

  group('ReturnToChatMode', () {
    test('shouldBringToFront truth table across all modes, hints, and failure',
        () {
      // Failure always returns to chat, regardless of mode or hint.
      for (final mode in ReturnToChatMode.values) {
        for (final hint in const <bool?>[null, true, false]) {
          expect(
            mode.shouldBringToFront(agentHint: hint, failed: true),
            isTrue,
            reason: 'mode=$mode hint=$hint failed=true must return to chat',
          );
        }
      }

      // Auto follows the agent hint and defaults to true when omitted.
      expect(ReturnToChatMode.auto.shouldBringToFront(agentHint: null), isTrue);
      expect(ReturnToChatMode.auto.shouldBringToFront(agentHint: true), isTrue);
      expect(
          ReturnToChatMode.auto.shouldBringToFront(agentHint: false), isFalse);

      // Always ignores a false hint.
      expect(
          ReturnToChatMode.always.shouldBringToFront(agentHint: null), isTrue);
      expect(
          ReturnToChatMode.always.shouldBringToFront(agentHint: true), isTrue);
      expect(
          ReturnToChatMode.always.shouldBringToFront(agentHint: false), isTrue);

      // Never stays in app on normal completion even without a false hint.
      expect(
          ReturnToChatMode.never.shouldBringToFront(agentHint: null), isFalse);
      expect(
          ReturnToChatMode.never.shouldBringToFront(agentHint: true), isFalse);
      expect(
          ReturnToChatMode.never.shouldBringToFront(agentHint: false), isFalse);
    });

    test('fromWire defaults unknown or missing values to auto', () {
      expect(ReturnToChatMode.fromWire('auto'), ReturnToChatMode.auto);
      expect(ReturnToChatMode.fromWire('always'), ReturnToChatMode.always);
      expect(ReturnToChatMode.fromWire('never'), ReturnToChatMode.never);
      expect(ReturnToChatMode.fromWire('bogus'), ReturnToChatMode.auto);
      expect(ReturnToChatMode.fromWire(null), ReturnToChatMode.auto);
    });
  });

  group('formatBackgroundToast', () {
    test('strips markdown while keeping snake_case and collapses whitespace',
        () {
      const raw = '''
# Started playback
- Playing **Lo-fi Beats** on *YouTube* (`my_video_id`).
> Watch it at [YouTube](https://youtube.com/watch?v=1)
```dart
print("ignored");
```
Done_now.''';
      expect(
        formatBackgroundToast(raw),
        'Started playback Playing Lo-fi Beats on YouTube (my_video_id). Watch it at YouTube Done_now.',
      );
    });

    test('returns empty string for blank or whitespace-only input', () {
      expect(formatBackgroundToast(''), '');
      expect(formatBackgroundToast('   \n\t  '), '');
      expect(formatBackgroundToast('```code```'), '');
    });

    test('truncates at word boundary with ellipsis when over maxChars', () {
      const text =
          'Started playing your favorite relaxing piano playlist on YouTube and left it full screen for you right now';
      final formatted = formatBackgroundToast(text, maxChars: 60);
      expect(formatted.length, lessThanOrEqualTo(60));
      expect(formatted, endsWith('…'));
      expect(formatted, isNot(contains('  ')));
    });

    test('hard-cuts a single unbroken token longer than maxChars', () {
      final token = 'a' * 150;
      final formatted = formatBackgroundToast(token, maxChars: 40);
      expect(formatted.length, 40);
      expect(formatted, '${'a' * 39}…');
    });
  });

  group('stop_screen_control tool', () {
    ToolDef stopTool() =>
        buildTools().firstWhere((t) => t.name == 'stop_screen_control');

    ToolDef startTool() =>
        buildTools().firstWhere((t) => t.name == 'start_screen_control');

    ToolContext makeCtx(ReturnToChatMode mode) => ToolContext(
          settings: Settings(returnToChatMode: mode),
          confirm: (t, b) async => true,
          storageRoot: tempDir.path,
        )..screenSession = true;

    test('schema exposes optional return_to_chat boolean', () {
      final params = stopTool().parameters;
      final props = params['properties'] as Map<String, dynamic>;
      final required = params['required'] as List;
      expect(props.containsKey('return_to_chat'), isTrue);
      expect((props['return_to_chat'] as Map)['type'], 'boolean');
      expect(required, isEmpty);
    });

    test('auto honors false hint, updates stayedInApp, and sends toast hint',
        () async {
      final ctx = makeCtx(ReturnToChatMode.auto);
      final result = await stopTool().run({'return_to_chat': false}, ctx);
      expect(result.isError, isFalse);
      expect(ctx.screenSession, isFalse);
      expect(ctx.stayedInApp, isTrue);
      expect(result.content, contains('staying in current app'));
      expect(result.content, contains('toast'));
      final stopCall = deviceCalls.singleWhere((c) => c.method == 'stopControl');
      expect(stopCall.args['bringToFront'], isFalse);

      // Starting a new session clears stayedInApp.
      await startTool().run({}, ctx);
      expect(ctx.screenSession, isTrue);
      expect(ctx.stayedInApp, isFalse);
    });

    test('auto defaults omitted hint to returning to chat', () async {
      final ctx = makeCtx(ReturnToChatMode.auto);
      final result = await stopTool().run({}, ctx);
      expect(ctx.stayedInApp, isFalse);
      expect(result.content, 'Screen control stopped.');
      final stopCall = deviceCalls.singleWhere((c) => c.method == 'stopControl');
      expect(stopCall.args['bringToFront'], isTrue);
    });

    test('always overrides false hint and returns to chat', () async {
      final ctx = makeCtx(ReturnToChatMode.always);
      final result = await stopTool().run({'return_to_chat': false}, ctx);
      expect(ctx.stayedInApp, isFalse);
      expect(result.content, 'Screen control stopped.');
      final stopCall = deviceCalls.singleWhere((c) => c.method == 'stopControl');
      expect(stopCall.args['bringToFront'], isTrue);
    });

    test('never overrides true hint and stays in app', () async {
      final ctx = makeCtx(ReturnToChatMode.never);
      final result = await stopTool().run({'return_to_chat': true}, ctx);
      expect(ctx.stayedInApp, isTrue);
      expect(result.content, contains('staying in current app'));
      final stopCall = deviceCalls.singleWhere((c) => c.method == 'stopControl');
      expect(stopCall.args['bringToFront'], isFalse);
    });

    test('inactive session does not mark stayedInApp when stopped directly',
        () async {
      final ctx = makeCtx(ReturnToChatMode.never)..screenSession = false;
      final result = await stopTool().run({'return_to_chat': false}, ctx);
      expect(ctx.stayedInApp, isFalse);
      expect(result.content, 'Screen control stopped.');
    });
  });

  group('Agent.run outcomes', () {
    AgentHooks hooks(Settings s, List<ChatMessage> sink) => AgentHooks(
          settings: () async => s,
          append: sink.add,
          update: (id, change) {
            final i = sink.indexWhere((m) => m.id == id);
            if (i >= 0) sink[i] = change(sink[i]);
          },
          setStatus: (_) {},
          confirm: (t, b) async => true,
          isCancelled: () => false,
          onChanged: () {},
        );

    Settings llmSettings({
      ReturnToChatMode mode = ReturnToChatMode.auto,
      int maxSteps = 10,
    }) =>
        Settings(
          baseUrl: server.baseUrl,
          model: 'test-model',
          stream: false,
          maxSteps: maxSteps,
          returnToChatMode: mode,
        );

    test('auto + return_to_chat=false reports stayedInApp and finalReply',
        () async {
      server.queue.addAll([
        ScriptedTurn(toolCalls: [_call('c0', 'start_screen_control', '{}')]),
        ScriptedTurn(toolCalls: [
          _call('c1', 'stop_screen_control', '{"return_to_chat":false}'),
        ]),
        ScriptedTurn(text: 'Playing your video on YouTube.'),
      ]);
      final out = await Agent(hooks(llmSettings(), []))
          .run([ChatMessage(id: 'u1', role: Role.user, text: 'play video')]);
      expect(out.failed, isFalse);
      expect(out.cancelled, isFalse);
      expect(out.screenSessionOpen, isFalse);
      expect(out.stayedInApp, isTrue);
      expect(out.finalReply, 'Playing your video on YouTube.');
    });

    test('auto + omitted return_to_chat returns to chat', () async {
      server.queue.addAll([
        ScriptedTurn(toolCalls: [_call('c0', 'start_screen_control', '{}')]),
        ScriptedTurn(toolCalls: [_call('c1', 'stop_screen_control', '{}')]),
        ScriptedTurn(text: 'Battery is at 80%.'),
      ]);
      final out = await Agent(hooks(llmSettings(), []))
          .run([ChatMessage(id: 'u1', role: Role.user, text: 'check battery')]);
      expect(out.failed, isFalse);
      expect(out.stayedInApp, isFalse);
      expect(out.screenSessionOpen, isFalse);
      expect(out.finalReply, 'Battery is at 80%.');
    });

    test('forgotten stop_screen_control reports screenSessionOpen=true',
        () async {
      server.queue.addAll([
        ScriptedTurn(toolCalls: [_call('c0', 'start_screen_control', '{}')]),
        ScriptedTurn(text: 'Opened YouTube for you.'),
      ]);
      final out = await Agent(hooks(llmSettings(), []))
          .run([ChatMessage(id: 'u1', role: Role.user, text: 'open youtube')]);
      expect(out.failed, isFalse);
      expect(out.screenSessionOpen, isTrue);
      expect(out.stayedInApp, isFalse);
    });

    test('LLM error reports failed=true and screenSessionOpen=true', () async {
      server.queue.addAll([
        ScriptedTurn(toolCalls: [_call('c0', 'start_screen_control', '{}')]),
        ScriptedTurn(status: 500, body: '{"error":{"message":"boom"}}'),
      ]);
      final out = await Agent(hooks(llmSettings(), []))
          .run([ChatMessage(id: 'u1', role: Role.user, text: 'do something')]);
      expect(out.failed, isTrue);
      expect(out.screenSessionOpen, isTrue);
    });

    test('output length cutoff reports failed=true and screenSessionOpen=true',
        () async {
      server.queue.addAll([
        ScriptedTurn(toolCalls: [_call('c0', 'start_screen_control', '{}')]),
        ScriptedTurn(text: 'truncated mid-reply', finishReason: 'length'),
      ]);
      final out = await Agent(hooks(llmSettings(), []))
          .run([ChatMessage(id: 'u1', role: Role.user, text: 'truncate')]);
      expect(out.failed, isTrue);
      expect(out.screenSessionOpen, isTrue);
    });

    test('step limit reports failed=true', () async {
      server.queue.addAll([
        ScriptedTurn(toolCalls: [_call('c0', 'start_screen_control', '{}')]),
        ScriptedTurn(toolCalls: [_call('c1', 'ui_hash', '{}')]),
      ]);
      final out = await Agent(hooks(llmSettings(maxSteps: 1), []))
          .run([ChatMessage(id: 'u1', role: Role.user, text: 'steps')]);
      expect(out.failed, isTrue);
      expect(out.screenSessionOpen, isTrue);
    });
  });

  group('AppState end-to-end', () {
    Future<AppState> makeApp(ReturnToChatMode mode) async {
      final store = _SyncThreadStore(tempDir);
      final app = await AppState.forTest(SettingsStore(), store);
      await app.updateSettings(Settings(
        baseUrl: server.baseUrl,
        model: 'test-model',
        stream: false,
        maxSteps: 10,
        returnToChatMode: mode,
      ));
      app.allFiles = true;
      app.screenControl = true;
      app.capabilities = const {'screenControl': true};
      deviceCalls.clear();
      return app;
    }

    test(
        'Auto + return_to_chat=false keeps target app, persists reply, shows background toast',
        () async {
      server.queue.addAll([
        ScriptedTurn(toolCalls: [_call('c0', 'start_screen_control', '{}')]),
        ScriptedTurn(toolCalls: [
          _call('c1', 'stop_screen_control', '{"return_to_chat":false}'),
        ]),
        ScriptedTurn(text: '**Playing** your song on YouTube.'),
      ]);
      final app = await makeApp(ReturnToChatMode.auto);
      await app.send('play my song');

      final stops = deviceCalls.where((c) => c.method == 'stopControl').toList();
      expect(stops, isNotEmpty);
      expect(stops.every((c) => c.args['bringToFront'] == false), isTrue);

      final toasts = deviceCalls.where((c) => c.method == 'toast').toList();
      expect(toasts, hasLength(1));
      expect(toasts.single.args['text'], 'Playing your song on YouTube.');
      expect(toasts.single.args['long'], isTrue);
      expect(toasts.single.args['onlyIfBackground'], isTrue);

      expect(
        app.messages.where((m) => m.role == Role.assistant).last.text,
        '**Playing** your song on YouTube.',
      );
    });

    test('Always + return_to_chat=false returns to chat without toast',
        () async {
      server.queue.addAll([
        ScriptedTurn(toolCalls: [_call('c0', 'start_screen_control', '{}')]),
        ScriptedTurn(toolCalls: [
          _call('c1', 'stop_screen_control', '{"return_to_chat":false}'),
        ]),
        ScriptedTurn(text: 'Done.'),
      ]);
      final app = await makeApp(ReturnToChatMode.always);
      await app.send('play my song');

      final stops = deviceCalls.where((c) => c.method == 'stopControl').toList();
      expect(stops, isNotEmpty);
      expect(stops.every((c) => c.args['bringToFront'] == true), isTrue);
      expect(deviceCalls.where((c) => c.method == 'toast'), isEmpty);
    });

    test('Never + omitted stop_screen_control stays in app and shows toast',
        () async {
      server.queue.addAll([
        ScriptedTurn(toolCalls: [_call('c0', 'start_screen_control', '{}')]),
        ScriptedTurn(text: 'Opened Maps navigation.'),
      ]);
      final app = await makeApp(ReturnToChatMode.never);
      await app.send('navigate home');

      final stops = deviceCalls.where((c) => c.method == 'stopControl').toList();
      expect(stops, hasLength(1));
      expect(stops.single.args['bringToFront'], isFalse);

      final toasts = deviceCalls.where((c) => c.method == 'toast').toList();
      expect(toasts, hasLength(1));
      expect(toasts.single.args['text'], 'Opened Maps navigation.');
      expect(toasts.single.args['long'], isTrue);
      expect(toasts.single.args['onlyIfBackground'], isTrue);
    });

    test('Never + LLM error while screen active returns to chat without toast',
        () async {
      server.queue.addAll([
        ScriptedTurn(toolCalls: [_call('c0', 'start_screen_control', '{}')]),
        ScriptedTurn(status: 500, body: '{"error":{"message":"server down"}}'),
      ]);
      final app = await makeApp(ReturnToChatMode.never);
      await app.send('open youtube');

      final stops = deviceCalls.where((c) => c.method == 'stopControl').toList();
      expect(stops, hasLength(1));
      expect(stops.single.args['bringToFront'], isTrue);
      expect(deviceCalls.where((c) => c.method == 'toast'), isEmpty);
    });

    test('plain chat turn without screen control shows no toast', () async {
      server.queue.add(ScriptedTurn(text: '42'));
      final app = await makeApp(ReturnToChatMode.never);
      await app.send('what is 6 times 7?');

      expect(deviceCalls.where((c) => c.method == 'toast'), isEmpty);
    });

    test(
        'stop() mid-run (e.g. notification shade Stop) closes screen control '
        'with bringToFront=true and no toast even in Never mode', () async {
      server.queue.addAll([
        ScriptedTurn(toolCalls: [_call('c0', 'start_screen_control', '{}')]),
        // run_command triggers requestConfirm in Manual mode, holding the run
        // mid-session while app.stop() is invoked.
        ScriptedTurn(toolCalls: [
          _call('c1', 'run_command', '{"title":"Pause","command":"echo hi"}'),
        ]),
      ]);
      final app = await makeApp(ReturnToChatMode.never);
      final sendFuture = app.send('start and pause');

      // Wait until start_screen_control ran and confirm dialog is pending.
      for (var i = 0; i < 50 && app.pending == null; i++) {
        await Future<void>.delayed(const Duration(milliseconds: 10));
      }
      expect(app.pending, isNotNull);

      await app.stop();
      await sendFuture;

      final stops = deviceCalls.where((c) => c.method == 'stopControl').toList();
      expect(stops, isNotEmpty);
      expect(stops.every((c) => c.args['bringToFront'] == true), isTrue);
      expect(deviceCalls.where((c) => c.method == 'toast'), isEmpty);
    });
  });

  group('SettingsScreen Return to chat UI', () {
    testWidgets(
        'renders at 360dp without overflow, persists selection, and resets to Auto',
        (tester) async {
      final errors = <FlutterErrorDetails>[];
      final oldOnError = FlutterError.onError;
      FlutterError.onError = errors.add;
      addTearDown(() => FlutterError.onError = oldOnError);

      await tester.binding.setSurfaceSize(const Size(360, 1200));
      addTearDown(() => tester.binding.setSurfaceSize(null));

      final store = _SyncThreadStore(tempDir);
      final app = await AppState.forTest(SettingsStore(), store);

      await tester.pumpWidget(
        AppScope(
          state: app,
          child: MaterialApp(
            theme: buildAppTheme(),
            navigatorObservers: [routeObserver],
            home: const SettingsScreen(),
          ),
        ),
      );
      await tester.pump();

      // Open Behaviour category.
      await tester.tap(find.text('Behaviour'));
      await tester.pump();

      expect(find.text('Return to chat'), findsOneWidget);
      expect(find.text('Always'), findsOneWidget);
      expect(find.text('Never'), findsOneWidget);
      expect(find.text(ReturnToChatMode.auto.detail), findsOneWidget);

      // Select Never -> persists and updates detail.
      await tester.tap(find.text('Never'));
      await tester.pump();
      expect(app.settings.returnToChatMode, ReturnToChatMode.never);
      expect(find.text(ReturnToChatMode.never.detail), findsOneWidget);

      // Re-tapping the selected chip keeps it selected.
      await tester.tap(find.text('Never'));
      await tester.pump();
      expect(app.settings.returnToChatMode, ReturnToChatMode.never);

      // Go back to root, open About, and run Restore default settings.
      await tester.tap(find.byIcon(Icons.arrow_back));
      await tester.pump();
      await tester.tap(find.text('About'));
      await tester.pump();
      await tester.scrollUntilVisible(
        find.text('Restore default settings'),
        200,
        scrollable: find.byType(Scrollable).first,
      );
      await tester.tap(find.text('Restore default settings'));
      await tester.pumpAndSettle();
      await tester.tap(find.text('Restore defaults'));
      await tester.pumpAndSettle();

      expect(app.settings.returnToChatMode, ReturnToChatMode.auto);

      // Re-verify persisted value in SharedPreferences matches.
      final prefs = await SharedPreferences.getInstance();
      final raw = prefs.getString('mobile_agent.settings.v2')!;
      final decoded = jsonDecode(raw) as Map<String, dynamic>;
      expect(decoded['returnToChatMode'], 'auto');

      // No overflow or framework errors.
      expect(errors, isEmpty);
    });
  });
}
