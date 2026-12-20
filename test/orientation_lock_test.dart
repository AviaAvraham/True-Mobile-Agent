// Dart - test/orientation_lock_test.dart - portrait lock and browser exemption
//
// Covers the OrientationLock policy controller, BrowserScreen's RouteAware
// transitions (push, pop, covering route, replace, MediaQuery rebuilds), and
// RootView's startup + AppLifecycleState.resumed re-assertion.
import 'dart:async';
import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';

import 'package:mobile_agent/core/models.dart';
import 'package:mobile_agent/core/settings.dart';
import 'package:mobile_agent/core/store.dart';
import 'package:mobile_agent/main.dart';
import 'package:mobile_agent/state/app_state.dart';
import 'package:mobile_agent/ui/browser_screen.dart';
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
    test('defaults to portrait and applies idempotently per token', () async {
      final calls = <List<DeviceOrientation>>[];
      final lock = OrientationLock(setter: (list) async => calls.add(list));

      expect(lock.isRotationAllowed, isFalse);
      expect(lock.activeOrientations, kPortraitOrientations);

      await lock.apply();
      expect(calls, [kPortraitOrientations]);

      final token = Object();
      await lock.unlock(token);
      await lock.unlock(token); // idempotent
      expect(lock.isRotationAllowed, isTrue);
      expect(calls, [kPortraitOrientations, kBrowserOrientations]);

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

    test('apply re-asserts current policy and swallows platform errors',
        () async {
      var shouldThrow = false;
      final calls = <List<DeviceOrientation>>[];
      final lock = OrientationLock(setter: (list) async {
        calls.add(list);
        if (shouldThrow) throw PlatformException(code: 'test');
      });

      final token = Object();
      await lock.unlock(token);
      await lock.apply();
      await lock.lock(token);
      shouldThrow = true;
      await lock.apply();

      expect(calls, [
        kBrowserOrientations,
        kBrowserOrientations,
        kPortraitOrientations,
        kPortraitOrientations,
      ]);
    });

    test('serializes overlapping orientation updates in call order', () async {
      final gate = Completer<void>();
      final started = <List<DeviceOrientation>>[];
      final completed = <List<DeviceOrientation>>[];
      var failFirst = true;

      final lock = OrientationLock(setter: (list) async {
        started.add(list);
        if (started.length == 1) {
          await gate.future;
          if (failFirst) {
            failFirst = false;
            throw PlatformException(code: 'busy');
          }
        }
        completed.add(list);
      });

      final token = Object();
      final first = lock.unlock(token);
      final second = lock.lock(token);

      await Future<void>.delayed(Duration.zero);
      expect(started, [kBrowserOrientations]);
      expect(completed, isEmpty);

      gate.complete();
      await Future.wait([first, second]);
      expect(started, [kBrowserOrientations, kPortraitOrientations]);
      expect(completed, [kPortraitOrientations]);
    });
  });

  group('BrowserScreen and RootView orientation wiring', () {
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

    Widget browserHarness({
      required Widget Function(BuildContext) homeBuilder,
      bool attachObserver = true,
    }) {
      return MaterialApp(
        navigatorObservers: [if (attachObserver) routeObserver],
        home: Builder(builder: homeBuilder),
      );
    }

    testWidgets(
        'pushing BrowserScreen unlocks and popping restores portrait immediately',
        (tester) async {
      await tester.pumpWidget(browserHarness(
        homeBuilder: (context) => Scaffold(
          body: ElevatedButton(
            onPressed: () => Navigator.of(context).push(
              MaterialPageRoute<String>(
                builder: (_) => const BrowserScreen(
                  webViewOverride: ColoredBox(color: Colors.black),
                ),
              ),
            ),
            child: const Text('Open'),
          ),
        ),
      ));

      await tester.tap(find.text('Open'));
      await tester.pumpAndSettle();
      expect(recorded, [_browserWire]);
      expect(appOrientation.isRotationAllowed, isTrue);

      // Tap "Hand to agent" to pop; portrait must be restored on didPop
      // immediately (single pump), before the 300ms route transition ends.
      await tester.tap(find.text('Hand to agent'));
      await tester.pump();
      expect(recorded, [_browserWire, _portraitWire]);
      expect(appOrientation.isRotationAllowed, isFalse);

      await tester.pumpAndSettle();
      // dispose() after transition finishes must not emit a duplicate call.
      expect(recorded, [_browserWire, _portraitWire]);
    });

    testWidgets('AppBar Back button pops BrowserScreen and restores portrait',
        (tester) async {
      await tester.pumpWidget(browserHarness(
        homeBuilder: (context) => Scaffold(
          body: ElevatedButton(
            onPressed: () => Navigator.of(context).push(
              MaterialPageRoute<String>(
                builder: (_) => const BrowserScreen(
                  webViewOverride: ColoredBox(color: Colors.black),
                ),
              ),
            ),
            child: const Text('Open'),
          ),
        ),
      ));

      await tester.tap(find.text('Open'));
      await tester.pumpAndSettle();
      expect(recorded, [_browserWire]);

      await tester.tap(find.byTooltip('Back'));
      await tester.pump();
      expect(recorded, [_browserWire, _portraitWire]);
      expect(appOrientation.isRotationAllowed, isFalse);

      await tester.pumpAndSettle();
      expect(recorded, [_browserWire, _portraitWire]);
    });

    testWidgets(
        'covering BrowserScreen with another route re-locks portrait and '
        'MediaQuery changes while covered do not re-unlock', (tester) async {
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

      nav.push(MaterialPageRoute<void>(
        builder: (_) => const BrowserScreen(
          webViewOverride: ColoredBox(color: Colors.black),
        ),
      ));
      await tester.pumpAndSettle();
      expect(recorded, [_browserWire]);

      // Push a normal page on top of BrowserScreen: didPushNext re-locks.
      nav.push(MaterialPageRoute<void>(
        builder: (_) => const Scaffold(body: Text('Top')),
      ));
      await tester.pumpAndSettle();
      expect(recorded, [_browserWire, _portraitWire]);
      expect(appOrientation.isRotationAllowed, isFalse);

      // Simulate orientation/MediaQuery change while BrowserScreen is covered:
      // didChangeDependencies runs again, must NOT re-unlock.
      sizeNotifier.value = const Size(400, 800);
      await tester.pump();
      expect(recorded, [_browserWire, _portraitWire]);
      expect(appOrientation.isRotationAllowed, isFalse);

      // Pop covering page: didPopNext re-unlocks BrowserScreen.
      nav.pop();
      await tester.pumpAndSettle();
      expect(recorded, [_browserWire, _portraitWire, _browserWire]);
      expect(appOrientation.isRotationAllowed, isTrue);

      // Pop BrowserScreen: restores portrait.
      nav.pop();
      await tester.pumpAndSettle();
      expect(
        recorded,
        [_browserWire, _portraitWire, _browserWire, _portraitWire],
      );
      expect(appOrientation.isRotationAllowed, isFalse);

      sizeNotifier.dispose();
    });

    testWidgets('replacing BrowserScreen restores portrait via dispose',
        (tester) async {
      late NavigatorState nav;
      await tester.pumpWidget(browserHarness(
        homeBuilder: (context) {
          nav = Navigator.of(context);
          return const Scaffold(body: Text('Home'));
        },
      ));

      nav.push(MaterialPageRoute<void>(
        builder: (_) => const BrowserScreen(
          webViewOverride: ColoredBox(color: Colors.black),
        ),
      ));
      await tester.pumpAndSettle();
      expect(recorded, [_browserWire]);

      nav.pushReplacement(MaterialPageRoute<void>(
        builder: (_) => const Scaffold(body: Text('Replaced')),
      ));
      await tester.pumpAndSettle();
      expect(recorded, [_browserWire, _portraitWire]);
      expect(appOrientation.isRotationAllowed, isFalse);
    });

    testWidgets('BrowserScreen without RouteObserver still unlocks and restores',
        (tester) async {
      late NavigatorState nav;
      await tester.pumpWidget(browserHarness(
        attachObserver: false,
        homeBuilder: (context) {
          nav = Navigator.of(context);
          return const Scaffold(body: Text('Home'));
        },
      ));

      nav.push(MaterialPageRoute<void>(
        builder: (_) => const BrowserScreen(
          webViewOverride: ColoredBox(color: Colors.black),
        ),
      ));
      await tester.pumpAndSettle();
      expect(recorded, [_browserWire]);

      nav.pop();
      await tester.pumpAndSettle();
      expect(recorded, [_browserWire, _portraitWire]);
    });

    testWidgets('BrowserScreen renders cleanly in a landscape phone viewport',
        (tester) async {
      tester.view.physicalSize = const Size(915, 412);
      tester.view.devicePixelRatio = 1.0;
      addTearDown(() {
        tester.view.resetPhysicalSize();
        tester.view.resetDevicePixelRatio();
      });

      await tester.pumpWidget(const MaterialApp(
        home: BrowserScreen(
          initialUrl: 'https://example.com',
          webViewOverride: ColoredBox(color: Colors.black),
        ),
      ));
      await tester.pumpAndSettle();

      expect(find.text('Hand to agent'), findsOneWidget);
      expect(tester.takeException(), isNull);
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

      // Open BrowserScreen and resume: re-asserts browser rotation.
      final nav = tester.state<NavigatorState>(find.byType(Navigator));
      nav.push(MaterialPageRoute<void>(
        builder: (_) => const BrowserScreen(
          webViewOverride: ColoredBox(color: Colors.black),
        ),
      ));
      await tester.pumpAndSettle();
      expect(recorded.last, _browserWire);

      final countBeforeResume = recorded.length;
      tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
      await tester.pump();
      expect(recorded.length, countBeforeResume + 1);
      expect(recorded.last, _browserWire);

      // Pop BrowserScreen and resume: re-asserts portrait.
      nav.pop();
      await tester.pumpAndSettle();
      expect(recorded.last, _portraitWire);

      final countAfterPop = recorded.length;
      tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
      await tester.pump();
      expect(recorded.length, countAfterPop + 1);
      expect(recorded.last, _portraitWire);
    });

    testWidgets('SetupScreen (before onboarding) enforces portrait on mount '
        'and resume', (tester) async {
      final dir = Directory.systemTemp.createTempSync('ma-orientation-setup-');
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
        _MemorySettingsStore(Settings(onboarded: false)),
        _SyncThreadStore(dir),
      );

      await tester.pumpWidget(MobileAgentApp(state: app));
      await tester.pump();
      expect(find.text('Your phone, with an agent in it.'), findsOneWidget);
      expect(recorded, [_portraitWire]);

      tester.binding.handleAppLifecycleStateChanged(AppLifecycleState.resumed);
      await tester.pump();
      expect(recorded, [_portraitWire, _portraitWire]);
    });
  });
}
