// Dart - test/command_jobs_test.dart - streamed run_command jobs
//
// Covers the toolJobId persistence field, the live-row text helpers, the
// run_command detach race (stream flag, backgrounded ack, bridge-wins
// completion), and the AppState job lifecycle: started -> output ->
// background -> done, plus the stop shield against late Termux events.
import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:mobile_agent/core/models.dart';
import 'package:mobile_agent/core/settings.dart';
import 'package:mobile_agent/core/store.dart';
import 'package:mobile_agent/core/tools.dart';
import 'package:mobile_agent/state/app_state.dart';
import 'package:shared_preferences/shared_preferences.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  const deviceChannel = MethodChannel('mobileagent/device');
  final deviceCalls = <({String method, Map<String, dynamic> args})>[];

  /// When set, the mocked runCommand never answers: only the detach slot (or
  /// an explicit complete) can settle the race.
  Completer<Map<String, dynamic>>? heldBridge;

  setUp(() {
    deviceCalls.clear();
    heldBridge = null;
    SharedPreferences.setMockInitialValues(<String, Object>{});
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(deviceChannel, (call) async {
      final args = call.arguments == null
          ? const <String, dynamic>{}
          : Map<String, dynamic>.from(call.arguments as Map);
      deviceCalls.add((method: call.method, args: args));
      if (call.method == 'runCommand') {
        return heldBridge?.future ??
            <String, dynamic>{'ok': true, 'exit_code': 0, 'stdout': 'out'};
      }
      return null;
    });
  });

  tearDown(() {
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(deviceChannel, null);
  });

  Map<String, dynamic> runCommandArgs() =>
      deviceCalls.singleWhere((c) => c.method == 'runCommand').args;

  ToolContext makeCtx({Completer<int?>? detach}) => ToolContext(
        settings: Settings(),
        confirm: (title, body) async => true,
        storageRoot: Directory.systemTemp.path,
      )..commandDetach = detach;

  Future<ToolResult> runCommand(Map<String, dynamic> args,
          {Completer<int?>? detach}) =>
      {for (final tool in buildTools()) tool.name: tool}['run_command']!
          .run(args, makeCtx(detach: detach));

  group('toolJobId persistence', () {
    test('round trips through json and back', () {
      final message = ChatMessage(
        id: 'r1',
        role: Role.tool,
        text: 'exit: 0',
        toolJobId: 1042,
      );
      final restored = ChatMessage.fromJson(
        Map<String, dynamic>.from(jsonDecode(jsonEncode(message.toJson()))),
      );
      expect(restored.toolJobId, 1042);
    });

    test('stays null when the blob predates the field', () {
      final restored = ChatMessage.fromJson({
        'id': 'r1',
        'role': 'tool',
        'text': 'exit: 0',
      });
      expect(restored.toolJobId, isNull);
    });

    test('copyWith keeps it unless replaced', () {
      final message = ChatMessage(id: 'r1', role: Role.tool, toolJobId: 7);
      expect(message.copyWith(text: 'done').toolJobId, 7);
      expect(message.copyWith(toolJobId: 9).toolJobId, 9);
    });
  });

  group('live row helpers', () {
    test('isRunningText matches both markers, with or without a tail', () {
      expect(isRunningText('running…'), isTrue);
      expect(isRunningText('running…\nsome output\n'), isTrue);
      expect(isRunningText('running in background…'), isTrue);
      expect(isRunningText('running in background…\ntail'), isTrue);
      // Ordinary tool output never counts, even when it mentions running.
      expect(isRunningText('exit: 0\nstdout:\nok'), isFalse);
      expect(isRunningText('running the app now'), isFalse);
      expect(isRunningText(''), isFalse);
    });

    test('isBackgroundedText only matches the background flavour', () {
      expect(isBackgroundedText('running in background…\ntail'), isTrue);
      expect(isBackgroundedText('running…\ntail'), isFalse);
      expect(isBackgroundedText('exit: 0'), isFalse);
    });

    test('formatElapsed renders seconds, minutes and hours', () {
      final from = DateTime(2026, 12, 14, 10);
      expect(formatElapsed(from, from.add(const Duration(seconds: 12))), '12s');
      expect(
          formatElapsed(from, from.add(const Duration(seconds: 65))), '1m05s');
      expect(
          formatElapsed(from, from.add(const Duration(seconds: 599))), '9m59s');
      expect(
          formatElapsed(from, from.add(const Duration(hours: 2, minutes: 7))),
          '2h07m');
      // Never negative, even if clocks skew.
      expect(
          formatElapsed(from, from.subtract(const Duration(seconds: 5))), '0s');
    });

    test('canMoveToBackground appears at 10s on a live streamed row', () {
      final base = DateTime(2026, 12, 14, 10);
      ChatMessage row(String text, {int? jobId, Duration age = Duration.zero}) =>
          ChatMessage(
            id: 'r',
            role: Role.tool,
            text: text,
            toolJobId: jobId,
            createdAt: base.subtract(age),
          );

      // No native job bound yet: no offer, no matter the age.
      expect(
        canMoveToBackground(
            row('running…', age: const Duration(seconds: 30)), base),
        isFalse,
      );
      // Under 10s: not yet.
      expect(
        canMoveToBackground(row('running…\ntail', jobId: 1001), base),
        isFalse,
      );
      // At 10s, live and streamed: offered.
      expect(
        canMoveToBackground(
            row('running…\ntail',
                jobId: 1001, age: const Duration(seconds: 10)),
            base),
        isTrue,
      );
      // Already moved: never again.
      expect(
        canMoveToBackground(
            row('running in background…\ntail',
                jobId: 1001, age: const Duration(minutes: 5)),
            base),
        isFalse,
      );
      // A settled row: never.
      expect(
        canMoveToBackground(
            row('exit: 0', jobId: 1001, age: const Duration(minutes: 5)), base),
        isFalse,
      );
    });
  });

  group('formatCommandResult', () {
    test('renders exit, error, stdout, stderr and truncation', () {
      final text = formatCommandResult({
        'ok': false,
        'exit_code': 2,
        'error': 'boom',
        'stdout': 'half the story',
        'stderr': 'other half',
        'truncated': true,
      });
      expect(text, contains('exit: 2'));
      expect(text, contains('error:\nboom'));
      expect(text, contains('stdout:\nhalf the story'));
      expect(text, contains('stderr:\nother half'));
      expect(text, contains('[output truncated by Termux]'));
    });

    test('commandToolResult mirrors the ok flag into isError', () {
      expect(
        commandToolResult({'ok': true, 'exit_code': 0, 'stdout': 'fine'})
            .isError,
        isFalse,
      );
      expect(
        commandToolResult({'ok': false, 'exit_code': 1, 'stdout': ''}).isError,
        isTrue,
      );
    });
  });

  group('run_command detach race', () {
    test('completing the slot returns the backgrounded ack at once', () async {
      heldBridge = Completer<Map<String, dynamic>>();
      final detach = Completer<int?>();
      final pending = runCommand({'command': 'sleep 60'}, detach: detach);
      // Let the tool arm both listeners before detaching.
      await Future<void>.delayed(Duration.zero);
      detach.complete(1001);
      final result = await pending;
      expect(result.isError, isFalse);
      expect(
          result.content, startsWith('Command moved to background (job 1001)'));
      expect(result.content, contains('do not re-run this command'));
      // The streamed protocol was requested.
      expect(runCommandArgs()['stream'], isTrue);
      // The bridge is still pending; settling it later changes nothing.
      heldBridge!.complete({'ok': true, 'exit_code': 0, 'stdout': 'late'});
      await Future<void>.delayed(Duration.zero);
    });

    test('bridge settling first completes the slot with null', () async {
      final detach = Completer<int?>();
      final result = await runCommand({'command': 'echo hi'}, detach: detach);
      expect(result.isError, isFalse);
      expect(result.content, contains('exit: 0'));
      expect(result.content, contains('stdout:\nout'));
      expect(detach.isCompleted, isTrue);
      expect(await detach.future, isNull);
      expect(runCommandArgs()['stream'], isTrue);
    });

    test('without a slot the plain pre-streaming call is kept', () async {
      final result = await runCommand({'command': 'echo hi'});
      expect(result.isError, isFalse);
      expect(result.content, contains('exit: 0'));
      // No stream flag on the wire at all.
      expect(runCommandArgs().containsKey('stream'), isFalse);
    });
  });

  group('AppState job lifecycle', () {
    late Directory supportDir;
    late AppState app;

    setUp(() async {
      supportDir = await Directory.systemTemp.createTemp('command_jobs_state_');
      final threadsDir = Directory('${supportDir.path}/threads');
      threadsDir.createSync(recursive: true);
      app = await AppState.forTest(SettingsStore(), ThreadStore(threadsDir));
    });

    tearDown(() async {
      try {
        supportDir.deleteSync(recursive: true);
      } catch (_) {}
    });

    Future<void> flushTimers() =>
        Future<void>.delayed(const Duration(milliseconds: 40));

    ChatMessage addRunningRow(String id) {
      final row = ChatMessage(
        id: id,
        role: Role.tool,
        toolName: 'run_command',
        toolArgs: '{"command": "sleep 30"}',
        text: 'running…',
      );
      app.thread.messages.add(row);
      return row;
    }

    test(
        'started binds the row, output streams, background detaches, '
        'done finishes', () async {
      app.running = true;
      addRunningRow('row1');
      final slot = app.beginCommand('row1');

      app.onTermuxStarted(1001);
      await flushTimers();
      expect(app.thread.messages.single.toolJobId, 1001);

      app.onTermuxOutput(1001, 'line one\n');
      await flushTimers();
      expect(app.thread.messages.single.text, 'running…\nline one\n');

      await app.backgroundCommand(1001);
      expect(await slot.future, 1001);
      expect(app.thread.messages.single.text,
          startsWith('running in background…'));
      final detachCall =
          deviceCalls.singleWhere((c) => c.method == 'detachCommand');
      expect(detachCall.args['jobId'], 1001);

      await app
          .onTermuxDone(1001, {'ok': true, 'exit_code': 0, 'stdout': 'done'});
      await flushTimers();
      // Row shows the final formatted result, not a marker.
      expect(app.thread.messages.first.text, contains('exit: 0'));
      expect(isRunningText(app.thread.messages.first.text), isFalse);
      // The backgrounded finish note is visible in the thread.
      expect(app.thread.messages, hasLength(2));
      expect(app.thread.messages.last.role, Role.assistant);
      expect(app.thread.messages.last.text,
          startsWith('[background command] finished, exit 0'));
      expect(app.thread.messages.last.text, contains('line one'));
    });

    test('a non-detached done rewrites the row without a note', () async {
      app.running = true;
      addRunningRow('row2');
      app.beginCommand('row2');
      app.onTermuxStarted(1002);
      await flushTimers();
      await app.onTermuxDone(1002, {'ok': false, 'exit_code': 3, 'stdout': ''});
      await flushTimers();
      expect(app.thread.messages, hasLength(1));
      expect(app.thread.messages.single.text, contains('exit: 3'));
      expect(app.thread.messages.single.isError, isTrue);
    });

    test('stop closes the row and late events cannot resurrect it', () async {
      app.running = true;
      addRunningRow('row3');
      app.beginCommand('row3');
      app.onTermuxStarted(1003);
      await flushTimers();

      await app.stop();
      expect(app.thread.messages.single.text,
          '[stopped before this tool finished]');
      expect(app.running, isFalse);

      // Late Termux events for the stopped job are dropped.
      app.onTermuxOutput(1003, 'late output\n');
      await app.onTermuxDone(1003, {'ok': true, 'exit_code': 0, 'stdout': 'x'});
      await flushTimers();
      expect(app.thread.messages.single.text,
          '[stopped before this tool finished]');
      expect(app.thread.messages, hasLength(1));
    });

    test('backgrounding twice is a no-op the second time', () async {
      app.running = true;
      addRunningRow('row4');
      final slot = app.beginCommand('row4');
      app.onTermuxStarted(1004);
      await app.backgroundCommand(1004);
      // The second tap on the already-backgrounded row changes nothing.
      await app.backgroundCommand(1004);
      await app.onTermuxDone(1004, {'ok': true, 'exit_code': 0, 'stdout': ''});
      await flushTimers();
      expect(await slot.future, 1004);
      expect(app.thread.messages.first.text, contains('exit: 0'));
      expect(app.thread.messages, hasLength(2));
      // Exactly one detach reached the bridge.
      expect(
          deviceCalls.where((c) => c.method == 'detachCommand'), hasLength(1));
    });
  });
}
