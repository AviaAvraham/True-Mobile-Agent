// Dart - test/settings_save_queue_test.dart - AppState settings save serialization
//
// Pins the queue: a slow first save must not let a later save overtake it and
// then get overwritten by the older blob when it finally lands.
import 'dart:async';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:shared_preferences/shared_preferences.dart';

import 'package:mobile_agent/core/permissions.dart';
import 'package:mobile_agent/core/settings.dart';
import 'package:mobile_agent/core/store.dart';
import 'package:mobile_agent/state/app_state.dart';

class _GatedStore extends SettingsStore {
  final gate = Completer<void>();
  final started = <String>[];
  final completed = <String>[];
  bool failFirst = false;

  @override
  Future<void> save(Settings settings) async {
    started.add(settings.model);
    if (started.length == 1) await gate.future;
    if (failFirst) {
      failFirst = false;
      throw StateError('disk full');
    }
    completed.add(settings.model);
  }
}

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  late Directory dir;

  setUp(() {
    SharedPreferences.setMockInitialValues(const {});
    PermissionGate.clearCache();
    dir = Directory.systemTemp.createTempSync('ma-save-queue-');
  });

  tearDown(() {
    PermissionGate.clearCache();
    dir.deleteSync(recursive: true);
  });

  test('a slow first save blocks later saves instead of being overtaken',
      () async {
    final store = _GatedStore();
    final app = await AppState.forTest(store, ThreadStore(dir));

    final first = app.updateSettings(app.settings.copyWith(model: 'first'));
    final second = app.updateSettings(app.settings.copyWith(model: 'second'));

    await Future<void>.delayed(Duration.zero);
    expect(store.started, ['first']);
    expect(store.completed, isEmpty);

    store.gate.complete();
    await Future.wait([first, second]);

    expect(store.started, ['first', 'second']);
    expect(store.completed, ['first', 'second']);
    expect(app.settings.model, 'second');
  });

  test('a failed save does not block the saves behind it', () async {
    final store = _GatedStore()..gate.complete();
    store.failFirst = true;
    final app = await AppState.forTest(store, ThreadStore(dir));

    await expectLater(
      app.updateSettings(app.settings.copyWith(model: 'first')),
      throwsStateError,
    );
    await app.updateSettings(app.settings.copyWith(model: 'second'));

    expect(store.completed, ['second']);
    expect(app.settings.model, 'second');
  });
}
