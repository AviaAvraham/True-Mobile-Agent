// Dart - test/run_scope_test.dart - cross-session run status scoping
//
// A live run belongs to one chat thread. Switching to another saved chat
// while it keeps running must not paint its trailing status row or turn the
// idle chat's composer into a Stop button.
import 'dart:async';
import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:shared_preferences/shared_preferences.dart';

import 'package:mobile_agent/core/models.dart';
import 'package:mobile_agent/core/settings.dart';
import 'package:mobile_agent/core/store.dart';
import 'package:mobile_agent/state/app_state.dart';
import 'package:mobile_agent/ui/chat_screen.dart';
import 'package:mobile_agent/ui/theme.dart';

/// In-memory thread store: a real one would hit dart:io's event loop, which
/// never runs inside testWidgets' fake-async zone.
class _MemThreadStore extends ThreadStore {
  _MemThreadStore() : super(Directory('unused'));

  final Map<String, ChatThread> saved = {};

  @override
  Future<List<ThreadMeta>> list() async => [
        for (final t in saved.values)
          ThreadMeta(
            id: t.id,
            title: t.title,
            updatedAt: t.updatedAt,
            count: t.messages.length,
          ),
      ];

  @override
  Future<ChatThread?> load(String id) async => saved[id];

  @override
  Future<void> save(ChatThread thread) async {
    saved[thread.id] = thread;
  }

  @override
  Future<void> delete(String id) async {
    saved.remove(id);
  }
}

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  const deviceChannel = MethodChannel('mobileagent/device');
  const pathProviderChannel = MethodChannel('plugins.flutter.io/path_provider');

  late _MemThreadStore store;
  late Completer<Object?> refreshHold;

  setUp(() async {
    SharedPreferences.setMockInitialValues(const {});
    store = _MemThreadStore();
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(pathProviderChannel, (call) async => null);
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(deviceChannel, (call) async {
      switch (call.method) {
        case 'capabilities':
          // Hold the send claim right after it claims the run, before _run.
          return refreshHold.future;
        case 'allFiles':
          return false;
        case 'accessibilityStatus':
          return {'enabled': false, 'connected': false};
        case 'deviceInfo':
          return {'storageRoot': '/storage/emulated/0'};
        case 'calendarAccess':
          return false;
        case 'takePrompt':
          return null;
        default:
          return null;
      }
    });
  });

  tearDown(() {
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
      ..setMockMethodCallHandler(deviceChannel, null)
      ..setMockMethodCallHandler(pathProviderChannel, null);
  });

  testWidgets('a run in another thread paints no status or stop button',
      (tester) async {
    store.saved['idle-thread'] = ChatThread(
      id: 'idle-thread',
      title: 'Idle chat',
      messages: [
        ChatMessage(id: 'idle-m1', role: Role.user, text: 'idle history'),
      ],
    );
    // Create the hold inside the test's fake-async zone: a Completer made in
    // setUp lives in the root zone, so completing it never wakes the fake
    // microtask queue.
    refreshHold = Completer<Object?>();
    final app = await AppState.forTest(SettingsStore(), store);
    addTearDown(app.dispose);

    final sendDone = app.send('hello from thread A');
    await tester.pump();
    expect(app.running, isTrue);
    expect(app.viewingRun, isTrue);
    app.status = 'thinking';

    await tester.pumpWidget(AppScope(
      state: app,
      child: MaterialApp(
        theme: buildAppTheme(),
        home: const ChatScreen(),
      ),
    ));
    await tester.pump();

    // Viewing the owning thread: the live status row and Stop button show.
    expect(find.text('thinking'), findsOneWidget);
    expect(find.byIcon(Icons.stop_rounded), findsOneWidget);

    // Switch to the idle chat while the run keeps going in thread A.
    await app.openThread('idle-thread');
    await tester.pump();

    expect(find.text('idle history'), findsOneWidget);
    expect(find.text('thinking'), findsNothing);
    expect(find.byIcon(Icons.stop_rounded), findsNothing);
    expect(find.byIcon(Icons.arrow_upward_rounded), findsOneWidget);
    expect(app.running, isTrue);
    expect(app.viewingRun, isFalse);

    // Release the send claim cleanly so no async work outlives the test.
    await app.stop();
    var sendCompleted = false;
    sendDone.whenComplete(() => sendCompleted = true);
    refreshHold.complete(<String, bool>{});
    for (var i = 0; i < 100 && !sendCompleted; i++) {
      await tester.pump();
    }
    expect(sendCompleted, isTrue);
    await tester.pump();
  });
}
