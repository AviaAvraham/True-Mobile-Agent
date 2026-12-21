// Dart - test/orientation_lock_test.dart - portrait lock and AllowRotation
//
// Covers the OrientationLock policy controller, AllowRotation's RouteAware
// transitions (push, pop, covering route, replace, MediaQuery rebuilds), and
// RootView's startup + AppLifecycleState.resumed re-assertion.
import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';

import 'package:mobile_agent/core/models.dart';
import 'package:mobile_agent/core/settings.dart';
import 'package:mobile_agent/core/store.dart';
import 'package:mobile_agent/main.dart';
import 'package:mobile_agent/state/app_state.dart';
import 'package:mobile_agent/ui/orientation_lock.dart';
import 'package:mobile_agent/ui/route_observer.dart';

class _SyncThreadStore extends ThreadStore {
  _SyncThreadStore(super.dir);

  @override
  Future<List<ThreadMeta>> list() async => const [];
}

class _MemorySettingsStore extends SettingsStore {
  _MemorySettingsStore(this._value);
  Settings _value;

  @override
  Future<Settings> load() async => _value;

  @override
  Future<void> save(Settings settings) async => _value = settings;
}

const _portraitWire = ['DeviceOrientation.portraitUp'];
const _browserWire = [
  'DeviceOrientation.portraitUp',
  'DeviceOrientation.landscapeLeft',
  'DeviceOrientation.landscapeRight',
];

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  group('OrientationLock unit', () {
    test('defaults to portrait, applies idempotently, and ignores setter errors',
        () async {
      var shouldThrow = false;
      final calls = <List<DeviceOrientation>>[];
      final lock = OrientationLock(setter: (list) async {
        calls.add(list);
        if (shouldThrow) throw PlatformException(code: 'test');
      });

      expect(lock.isRotationAllowed, isFalse);
      expect(lock.activeOrientations, kPortraitOrientations);

      await lock.apply();
      expect(calls, [kPortraitOrientations]);

      final token = Object();
      await lock.unlock(token);
      await lock.unlock(token); // idempotent
      expect(lock.isRotationAllowed, isTrue);
      expect(calls, [kPortraitOrientations, kBrowserOrientations]);

      shouldThrow = true;
      await lock.lock(token);
      await lock.lock(token); // idempotent
      expect(lock.isRotationAllowed, isFalse);
      expect(
        calls,
        [kPortraitOrientations, kBrowserOrientations, kPortraitOrientations],
      );
    });

    test('overlapping tokens keep rotation unlocked until the last releases',
        () async {
      final calls = <List<DeviceOrientation>>[];
      final lock = OrientationLock(setter: (list) async => calls.add(list));
      final first = Object();
      final second = Object();

      await lock.unlock(first);
      await lock.unlock(second);
      expect(calls, [kBrowserOrientations]);

      await lock.lock(first);
      expect(lock.isRotationAllowed, isTrue);
      expect(calls, [kBrowserOrientations]);

      await lock.lock(second);
      expect(lock.isRotationAllowed, isFalse);
      expect(calls, [kBrowserOrientations, kPortraitOrientations]);
    });
  });

  group('AllowRotation and RootView orientation wiring', () {
    late List<List<String>> recorded;

    setUp(() {
      recorded = <List<String>>[];
      appOrientation.reset();
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
          .setMockMethodCallHandler(SystemChannels.platform, (call) async {
        if (call.method == 'SystemChrome.setPreferredOrientations') {
          recorded.add(List<String>.from(call.arguments as List));
        }
        return null;
      });
    });

    tearDown(() {
      appOrientation.reset();
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
          .setMockMethodCallHandler(SystemChannels.platform, null);
    });

    Widget rotatablePage() => AllowRotation(
          child: Builder(
            builder: (context) => Scaffold(
              body: ElevatedButton(
                onPressed: () => Navigator.of(context).pop(),
                child: const Text('Close'),
              ),
            ),
          ),
        );

    testWidgets(
        'pushing AllowRotation unlocks and popping restores portrait immediately',
        (tester) async {
      await tester.pumpWidget(MaterialApp(
        navigatorObservers: [routeObserver],
        home: Builder(
          builder: (context) => Scaffold(
            body: ElevatedButton(
              onPressed: () => Navigator.of(context).push(
                MaterialPageRoute<void>(builder: (_) => rotatablePage()),
              ),
              child: const Text('Open'),
            ),
          ),
        ),
      ));

      await tester.tap(find.text('Open'));
      await tester.pumpAndSettle();
      expect(recorded, [_browserWire]);
      expect(appOrientation.isRotationAllowed, isTrue);

      // Portrait must be restored on didPop immediately (single pump), before
      // the 300ms route pop animation finishes.
      await tester.tap(find.text('Close'));
      await tester.pump();
      expect(recorded, [_browserWire, _portraitWire]);
      expect(appOrientation.isRotationAllowed, isFalse);

      await tester.pumpAndSettle();
      // dispose() after transition finishes must not emit a duplicate call.
      expect(recorded, [_browserWire, _portraitWire]);
    });

    testWidgets(
        'covering AllowRotation re-locks portrait and MediaQuery changes '
        'while covered do not re-unlock', (tester) async {
      late NavigatorState nav;
      final sizeNotifier = ValueNotifier<Size>(const Size(800, 400));

      await tester.pumpWidget(
        ValueListenableBuilder<Size>(
          valueListenable: sizeNotifier,
          builder: (_, size, __) => MediaQuery(
            data: MediaQueryData(size: size),
            child: MaterialApp(
              navigatorObservers: [routeObserver],
              home: Builder(builder: (context) {
                nav = Navigator.of(context);
                return const Scaffold(body: Text('Home'));
              }),
            ),
          ),
        ),
      );

      nav.push(MaterialPageRoute<void>(builder: (_) => rotatablePage()));
      await tester.pumpAndSettle();
      expect(recorded, [_browserWire]);

      // Push a normal page on top: didPushNext re-locks portrait.
      nav.push(MaterialPageRoute<void>(
        builder: (_) => const Scaffold(body: Text('Top')),
      ));
      await tester.pumpAndSettle();
      expect(recorded, [_browserWire, _portraitWire]);
      expect(appOrientation.isRotationAllowed, isFalse);

      // Simulate MediaQuery/orientation change while covered:
      // didChangeDependencies runs again, must NOT re-unlock.
      sizeNotifier.value = const Size(400, 800);
      await tester.pump();
      expect(recorded, [_browserWire, _portraitWire]);
      expect(appOrientation.isRotationAllowed, isFalse);

      // Pop covering page: didPopNext re-unlocks rotation.
      nav.pop();
      await tester.pumpAndSettle();
      expect(recorded, [_browserWire, _portraitWire, _browserWire]);
      expect(appOrientation.isRotationAllowed, isTrue);

      // Pop AllowRotation route: restores portrait.
      nav.pop();
      await tester.pumpAndSettle();
      expect(
        recorded,
        [_browserWire, _portraitWire, _browserWire, _portraitWire],
      );
      expect(appOrientation.isRotationAllowed, isFalse);

      sizeNotifier.dispose();
    });

    testWidgets('replacing AllowRotation restores portrait via dispose',
        (tester) async {
      late NavigatorState nav;
      await tester.pumpWidget(MaterialApp(
        navigatorObservers: [routeObserver],
        home: Builder(builder: (context) {
          nav = Navigator.of(context);
          return const Scaffold(body: Text('Home'));
        }),
      ));

      nav.push(MaterialPageRoute<void>(builder: (_) => rotatablePage()));
      await tester.pumpAndSettle();
      expect(recorded, [_browserWire]);

      nav.pushReplacement(MaterialPageRoute<void>(
        builder: (_) => const Scaffold(body: Text('Replaced')),
      ));
      await tester.pumpAndSettle();
      expect(recorded, [_browserWire, _portraitWire]);
      expect(appOrientation.isRotationAllowed, isFalse);
    });

    testWidgets(
        'MobileAgentApp enforces portrait on mount and re-applies active '
        'policy on AppLifecycleState.resumed', (tester) async {
      final dir = Directory.systemTemp.createTempSync('ma-orientation-');
      final messenger =
          TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
      messenger.setMockMethodCallHandler(
        const MethodChannel('plugins.flutter.io/path_provider'),
        (_) async => null,
      );
      messenger.setMockMethodCallHandler(
        const MethodChannel('mobileagent/device'),
        (_) async => null,
      );
      addTearDown(() {
        messenger.setMockMethodCallHandler(
          const MethodChannel('plugins.flutter.io/path_provider'),
          null,
        );
        messenger.setMockMethodCallHandler(
          const MethodChannel('mobileagent/device'),
          null,
        );
        dir.deleteSync(recursive: true);
      });

      final app = await AppState.forTest(
        _MemorySettingsStore(Settings(onboarded: true)),
        _SyncThreadStore(dir),
      );

      await tester.pumpWidget(MobileAgentApp(state: app));
      await tester.pump();
      expect(recorded, [_portraitWire]);

      // Resume while on ChatScreen: re-asserts portrait.
      tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
      await tester.pump();
      expect(recorded, [_portraitWire, _portraitWire]);

      // Push an AllowRotation route and resume: re-asserts browser rotation.
      final nav = tester.state<NavigatorState>(find.byType(Navigator));
      nav.push(MaterialPageRoute<void>(builder: (_) => rotatablePage()));
      await tester.pumpAndSettle();
      expect(recorded.last, _browserWire);

      final countBeforeResume = recorded.length;
      tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
      await tester.pump();
      expect(recorded.length, countBeforeResume + 1);
      expect(recorded.last, _browserWire);

      // Pop back to ChatScreen and resume: re-asserts portrait.
      nav.pop();
      await tester.pumpAndSettle();
      expect(recorded.last, _portraitWire);

      final countAfterPop = recorded.length;
      tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
      await tester.pump();
      expect(recorded.length, countAfterPop + 1);
      expect(recorded.last, _portraitWire);
    });
  });
}
