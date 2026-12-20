// Dart - test/command_jobs_test.dart - streamed run_command jobs
//
// Covers the toolJobId persistence field, the live-row text helpers, the
// run_command detach race (stream flag, backgrounded ack, bridge-wins
// completion), and the AppState job lifecycle: started -> output ->
// background -> done, plus the stop shield against late Termux events.
import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:mobile_agent/core/models.dart';
import 'package:mobile_agent/core/permissions.dart';
import 'package:mobile_agent/core/settings.dart';
import 'package:mobile_agent/core/store.dart';
import 'package:mobile_agent/core/tools.dart';
import 'package:mobile_agent/state/app_state.dart';
import 'package:mobile_agent/ui/theme.dart';
import 'package:mobile_agent/ui/widgets.dart';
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

  ToolContext makeCtx({Completer<int?>? detach, Settings? settings}) =>
      ToolContext(
        settings: settings ?? Settings(),
        confirm: (title, body) async => true,
        storageRoot: Directory.systemTemp.path,
      )..commandDetach = detach;

  Future<ToolResult> runCommand(Map<String, dynamic> args,
          {Completer<int?>? detach, Settings? settings}) =>
      {for (final tool in buildTools()) tool.name: tool}['run_command']!
          .run(args, makeCtx(detach: detach, settings: settings));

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
      ChatMessage row(String text,
              {int? jobId, Duration age = Duration.zero}) =>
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
      final pending = runCommand(
          {'command': 'sleep 60', 'title': 'Long sleep probe'},
          detach: detach);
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
      final result = await runCommand(
          {'command': 'echo hi', 'title': 'Echo test'},
          detach: detach);
      expect(result.isError, isFalse);
      expect(result.content, contains('exit: 0'));
      expect(result.content, contains('stdout:\nout'));
      expect(detach.isCompleted, isTrue);
      expect(await detach.future, isNull);
      expect(runCommandArgs()['stream'], isTrue);
    });

    test('without a slot the plain pre-streaming call is kept', () async {
      final result =
          await runCommand({'command': 'echo hi', 'title': 'Echo test'});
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
      // The backgrounded finish note is visible in the thread — a pure
      // wake-up marker: no output body (the row holds the full result).
      expect(app.thread.messages, hasLength(2));
      expect(app.thread.messages.last.role, Role.assistant);
      expect(app.thread.messages.last.text,
          '[background command] finished, exit 0');
      expect(app.thread.messages.last.text.contains('line one'), isFalse);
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

    test('the backgrounded done-note names the command', () async {
      app.running = true;
      addRunningRow('row5');
      app.beginCommand('row5');
      app.onTermuxStarted(1005);
      await app.backgroundCommand(1005);
      await app.onTermuxDone(1005, {
        'ok': true,
        'exit_code': 0,
        'stdout': 'done',
        'title': 'Install packaging',
      });
      await flushTimers();
      expect(
        app.thread.messages.last.text,
        '[background command] Install packaging finished, exit 0',
      );
      // And a title-less payload keeps today's wording.
      app.running = true;
      addRunningRow('row6');
      app.beginCommand('row6');
      app.onTermuxStarted(1006);
      await app.backgroundCommand(1006);
      await app.onTermuxDone(1006, {'ok': true, 'exit_code': 1, 'stdout': ''});
      await flushTimers();
      expect(app.thread.messages.last.text,
          '[background command] finished, exit 1');
    });

    test('the done-note stays a marker: no output body, row keeps the rest',
        () async {
      app.running = true;
      addRunningRow('row7');
      app.beginCommand('row7');
      app.onTermuxStarted(1007);
      for (var i = 1; i <= 60; i++) {
        app.onTermuxOutput(1007, 'tick $i\n');
      }
      await app.backgroundCommand(1007);
      await app.onTermuxDone(1007, {
        'ok': true,
        'exit_code': 0,
        'stdout': 'loop ended after sixty ticks',
        'title': 'Tick loop',
      });
      await flushTimers();
      // The note is exactly the wake-up line, even after sixty output
      // events: no tail for the model to echo back in its final reply.
      expect(app.thread.messages.last.text,
          '[background command] Tick loop finished, exit 0');
      expect(app.thread.messages.last.text.contains('tick'), isFalse);
      // The row keeps the full formatted result.
      final row = app.thread.messages.first;
      expect(row.text, contains('loop ended after sixty ticks'));
      expect(isRunningText(row.text), isFalse);
    });

    test('a timeout-detached job lands the backgrounded row and note',
        () async {
      app.running = true;
      addRunningRow('row8');
      final slot = app.beginCommand('row8');
      app.onTermuxStarted(1008);
      await flushTimers();

      // tools.dart reports the streamed timeout by completing the slot
      // with the native job id; the app routes that to backgroundCommand.
      slot.complete(1008);
      await flushTimers();

      expect(app.thread.messages.single.text,
          startsWith('running in background…'));
      expect(
        deviceCalls
            .any((c) => c.method == 'detachCommand' && c.args['jobId'] == 1008),
        isTrue,
      );

      await app.onTermuxDone(1008, {
        'ok': true,
        'exit_code': 0,
        'stdout': 'done',
        'title': 'Tick loop',
      });
      await flushTimers();
      expect(app.thread.messages, hasLength(2));
      expect(app.thread.messages.last.text,
          '[background command] Tick loop finished, exit 0');
    });

    test('stop is Ctrl-C: the queue survives and the oldest entry drains',
        () async {
      app.running = true;
      app.queue('drain me first');
      app.queue('keep me queued');
      await app.stop();

      // Exactly the oldest entry for this thread drained: its user bubble
      // was appended and the send claimed the run synchronously. The rest
      // of the queue stays put — stop aborted the run, not the backlog.
      expect(app.queued.map((q) => q.text), ['keep me queued']);
      expect(
        app.thread.messages
            .where((m) => m.role == Role.user)
            .map((m) => m.text),
        contains('drain me first'),
      );
      expect(app.running, isTrue);

      // Let the drained run's bookkeeping settle before the test ends.
      await flushTimers();
    });

    test('stop does not drain queue entries bound to another thread', () async {
      app.running = true;
      app.queued = [
        const QueuedMessage('belongs elsewhere', [], threadId: 'other-thread'),
      ];
      await app.stop();
      expect(app.queued.map((q) => q.text), ['belongs elsewhere']);
      expect(app.thread.messages.where((m) => m.role == Role.user), isEmpty);
      expect(app.running, isFalse);
    });

    test('deleting a thread drops only its own queued entries', () async {
      app.queued = [
        const QueuedMessage('for the dying thread', [], threadId: 'dying'),
        QueuedMessage('for this thread', const [], threadId: app.thread.id),
      ];
      await app.deleteThread('dying');
      expect(app.queued.map((q) => q.text), ['for this thread']);
    });
  });

  group('commandPreviewLines', () {
    test('strips either marker and keeps the newest lines', () {
      expect(
        commandPreviewLines('running…\nline1\nline2\nline3\nline4\n'),
        ['line2', 'line3', 'line4'],
      );
      expect(
        commandPreviewLines('running in background…\nstep 1\nstep 2'),
        ['step 1', 'step 2'],
      );
      expect(
        commandPreviewLines('running…\na\nb\nc\nd\n', 2),
        ['c', 'd'],
      );
    });

    test('fewer than three lines keeps them all', () {
      expect(commandPreviewLines('running…\nonly\n'), ['only']);
      expect(commandPreviewLines('running…\ntwo\nlines'), ['two', 'lines']);
    });

    test('a bare marker or empty text has no preview', () {
      expect(commandPreviewLines('running…'), []);
      expect(commandPreviewLines('running in background…'), []);
      expect(commandPreviewLines('running…\n\n\n'), []);
      expect(commandPreviewLines(''), []);
      expect(commandPreviewLines('   \n  \n'), []);
    });

    test('ordinary output is never stripped, only a first-line marker is', () {
      // No marker: every line is output, capped to the newest three.
      expect(
        commandPreviewLines('exit: 0\nstdout:\nok\n'),
        ['exit: 0', 'stdout:', 'ok'],
      );
      // The word "running" mid-text is just output.
      expect(
        commandPreviewLines('running the app\nstill running\n'),
        ['running the app', 'still running'],
      );
      // With a marker, only the marker line goes.
      expect(
        commandPreviewLines('running…\nrunning the app\n'),
        ['running the app'],
      );
    });
  });

  testWidgets('a collapsed live command is one header line with no block',
      (tester) async {
    var backgrounded = 0;
    await tester.pumpWidget(MaterialApp(
      home: Scaffold(
        body: ToolActivityGroup(
          calls: [
            ChatMessage(
              id: 'live-1',
              role: Role.tool,
              toolName: 'run_command',
              toolArgs: '{"command": "sleep 30", "title": "Install packaging"}',
              toolJobId: 1001,
              text: 'running…\nbuilding step 2\nbuilding step 3\nalmost done\n',
              createdAt: DateTime.now().subtract(const Duration(seconds: 30)),
            ),
          ],
          onBackgroundCommand: (_) => backgrounded++,
        ),
      ),
    ));
    await tester.pump();
    await tester.pump(const Duration(seconds: 1));

    // One collapsed header line: title + NEWEST output line, not the
    // counts — the header tracks progress, so it shows the last line the
    // command printed, never the first.
    expect(
        find.textContaining('Install packaging · almost done'), findsOneWidget);
    expect(find.text('+ 1 command'), findsNothing);
    // No preview block under it: no earlier output line shows anywhere.
    expect(find.text('building step 2'), findsNothing);
    expect(find.text('building step 3'), findsNothing);
    expect(find.textContaining('running'), findsNothing);
    expect(find.textContaining('args'), findsNothing);
    // Elapsed rides the header's trailing edge.
    expect(find.text('30s'), findsOneWidget);

    // Backgrounding works straight from the collapsed header.
    final button = find.byTooltip('Move to background');
    expect(button, findsOneWidget);
    await tester.tap(button);
    expect(backgrounded, 1);

    // Unmount so the badge's ticker is cancelled before the test ends.
    await tester.pumpWidget(const SizedBox.shrink());
  });

  testWidgets('a backgrounded command keeps the single header line, no button',
      (tester) async {
    await tester.pumpWidget(MaterialApp(
      home: Scaffold(
        body: ToolActivityGroup(
          calls: [
            ChatMessage(
              id: 'bg-1',
              role: Role.tool,
              toolName: 'run_command',
              toolArgs: '{"command": "sleep 30", "title": "Long loop"}',
              toolJobId: 1001,
              text: 'running in background…\nstill working\n',
              createdAt: DateTime.now().subtract(const Duration(seconds: 60)),
            ),
          ],
          onBackgroundCommand: (_) => fail('already backgrounded'),
        ),
      ),
    ));
    await tester.pump();

    expect(find.textContaining('Long loop · still working'), findsOneWidget);
    expect(find.textContaining('running'), findsNothing);
    expect(find.byTooltip('Move to background'), findsNothing);
    expect(find.text('1m00s'), findsOneWidget);

    await tester.pumpWidget(const SizedBox.shrink());
  });

  testWidgets('a finished command shows no preview block', (tester) async {
    await tester.pumpWidget(MaterialApp(
      home: Scaffold(
        body: ToolActivityGroup(
          calls: [
            ChatMessage(
              id: 'fin-1',
              role: Role.tool,
              toolName: 'run_command',
              toolArgs: '{"command": "echo hi"}',
              text: 'exit: 0\nstdout:\nhi',
            ),
          ],
          onBackgroundCommand: (_) {},
        ),
      ),
    ));
    await tester.pump();

    // Collapsed group line only: no preview, no elapsed, no badge.
    expect(find.text('+ 1 command'), findsOneWidget);
    expect(find.textContaining('hi'), findsNothing);
    expect(find.byTooltip('Move to background'), findsNothing);
  });

  group('run_command title', () {
    test('missing or blank title errors before the bridge', () async {
      final missing = await runCommand({'command': 'echo hi'});
      expect(missing.isError, isTrue);
      expect(missing.content, contains('title is required'));
      final blank = await runCommand({'command': 'echo hi', 'title': '   '});
      expect(blank.isError, isTrue);
      expect(blank.content, contains('title is required'));
      expect(deviceCalls.where((c) => c.method == 'runCommand'), isEmpty);
    });

    test('the title reaches the classifier action and the bridge', () async {
      // Auto mode routes the action through the classifier seam; capture
      // exactly what the gate sent it.
      String? classified;
      PermissionGate.classifierOverride = (settings, action) async {
        classified = action;
        return CommandVerdict.safe;
      };
      try {
        final result = await runCommand(
          {'command': 'ls -la', 'title': 'List build files'},
          settings: Settings(permissionMode: PermissionMode.auto),
        );
        expect(result.isError, isFalse);
        expect(classified, 'Termux shell command: List build files: ls -la');
        expect(runCommandArgs()['title'], 'List build files');
      } finally {
        PermissionGate.classifierOverride = null;
      }
    });

    test('commandTitleFromArgs round-trips with a missing-key fallback', () {
      expect(
        commandTitleFromArgs('{"command":"x","title":"Install packaging"}'),
        'Install packaging',
      );
      expect(commandTitleFromArgs('{"command":"x"}'), isNull);
      expect(commandTitleFromArgs('{"command":"x","title":"   "}'), isNull);
      expect(commandTitleFromArgs(null), isNull);
      expect(commandTitleFromArgs('not json'), isNull);
    });
  });

  group('streamed timeout backgrounding', () {
    const timeoutMap = {
      'ok': false,
      'error':
          'Timed out after 90s. The command may still be running in Termux.',
    };

    test('a streamed timeout returns the backgrounded ack, not an error',
        () async {
      heldBridge = Completer<Map<String, dynamic>>();
      final detach = Completer<int?>();
      final pending = runCommand(
        {'command': 'sleep 900', 'timeout_s': 90, 'title': 'Tick loop'},
        detach: detach,
      );
      await Future<void>.delayed(Duration.zero);
      heldBridge!.complete({...timeoutMap, 'jobId': 1001});
      final result = await pending;

      expect(result.isError, isFalse);
      expect(
        result.content,
        "Command 'Tick loop' is still running in the background "
        '(job 1001) after 90s. It was not killed. You will be shown a '
        '[background command] finished note (title and exit code) when '
        'it finishes; the full output appears in the command\'s transcript '
        'row. Do not poll its log file, do not check ps for it, and do not '
        're-run it; end your turn or continue other work.',
      );
      expect(runCommandArgs()['stream'], isTrue);
      // The slot completed with the job id: the app flips the row to the
      // backgrounded marker and the completion note lands.
      expect(await detach.future, 1001);
    });

    test('a streamed timeout without a job id stays the generic error',
        () async {
      heldBridge = Completer<Map<String, dynamic>>();
      final detach = Completer<int?>();
      final pending = runCommand(
        {'command': 'sleep 900', 'title': 'Tick loop'},
        detach: detach,
      );
      await Future<void>.delayed(Duration.zero);
      heldBridge!.complete(timeoutMap);
      final result = await pending;

      expect(result.isError, isTrue);
      expect(result.content, contains('Timed out after 90s'));
      expect(await detach.future, isNull);
    });

    test('a non-streamed timeout is still an error result', () async {
      heldBridge = Completer<Map<String, dynamic>>();
      final pending =
          runCommand({'command': 'sleep 900', 'title': 'Tick loop'});
      await Future<void>.delayed(Duration.zero);
      heldBridge!.complete(timeoutMap);
      final result = await pending;

      expect(result.isError, isTrue);
      expect(result.content, contains('Timed out after 90s'));
      expect(runCommandArgs().containsKey('stream'), isFalse);
    });
  });

  testWidgets('the title heads the collapsed header and the expanded row',
      (tester) async {
    await tester.pumpWidget(MaterialApp(
      home: Scaffold(
        body: ToolActivityGroup(
          calls: [
            ChatMessage(
              id: 'title-1',
              role: Role.tool,
              toolName: 'run_command',
              toolArgs: '{"command": "sleep 30", "title": "Install packaging"}',
              toolJobId: 1001,
              text: 'running…\ndownloading\n',
              createdAt: DateTime.now().subtract(const Duration(seconds: 30)),
            ),
          ],
          onBackgroundCommand: (_) {},
        ),
      ),
    ));
    await tester.pump();

    // Collapsed: one header line, title joined with the first output.
    expect(
        find.textContaining('Install packaging · downloading'), findsOneWidget);
    expect(find.text('Install packaging'), findsNothing);

    // Expanded: the title becomes the row heading, not the generic word.
    await tester.tap(find.textContaining('Install packaging'));
    await tester.pump(const Duration(milliseconds: 50));
    expect(find.text('Install packaging'), findsOneWidget);
    expect(find.text('Command'), findsNothing);
    // The command itself shows here, and only here.
    expect(find.textContaining('sleep 30'), findsOneWidget);

    await tester.pumpWidget(const SizedBox.shrink());
  });

  testWidgets(
      'the expanded command row keeps the full title above a one-line command',
      (tester) async {
    const longTitle = 'Run the long packaging pipeline end to end';
    await tester.pumpWidget(MaterialApp(
      home: Scaffold(
        body: Center(
          child: SizedBox(
            width: 220,
            child: ToolActivityGroup(
              calls: [
                ChatMessage(
                  id: 'caps-1',
                  role: Role.tool,
                  toolName: 'run_command',
                  toolArgs:
                      '{"command": "echo one\\necho two\\necho three", "title": "$longTitle"}',
                  text: 'exit: 0',
                ),
              ],
              onBackgroundCommand: (_) {},
            ),
          ),
        ),
      ),
    ));
    await tester.pump();
    await tester.tap(find.text('+ 1 command'));
    await tester.pump(const Duration(milliseconds: 50));

    // The title is read in full: no maxLines/ellipsis, it wraps as needed.
    final title = tester.widget<Text>(find.text(longTitle));
    expect(title.maxLines, isNull);
    expect(title.overflow, isNull);
    expect(tester.takeException(), isNull);

    // The actual command sits on the line below, whitespace-collapsed and
    // clipped to one ellipsized line.
    final command = tester.widget<Text>(find.textContaining('echo one'));
    expect(command.data, 'echo one echo two echo three');
    expect(command.maxLines, 1);
    expect(command.overflow, TextOverflow.ellipsis);
    expect(command.softWrap, isFalse);

    await tester.pumpWidget(const SizedBox.shrink());
  });

  testWidgets('an opened command row shows output without an args line',
      (tester) async {
    await tester.pumpWidget(MaterialApp(
      home: Scaffold(
        body: ToolActivityGroup(
          calls: [
            ChatMessage(
              id: 'open-1',
              role: Role.tool,
              toolName: 'run_command',
              toolArgs: '{"command": "echo hi", "title": "Echo test"}',
              text: 'exit: 0\nstdout:\nhi',
            ),
          ],
          onBackgroundCommand: (_) {},
        ),
      ),
    ));
    await tester.pump();
    await tester.tap(find.text('+ 1 command'));
    await tester.pump(const Duration(milliseconds: 50));
    await tester.tap(find.text('Echo test'));
    await tester.pump(const Duration(milliseconds: 50));

    expect(find.byType(ToolOutputBlock), findsOneWidget);
    expect(find.textContaining('stdout:'), findsOneWidget);
    // No args JSON line for commands — the output is the block.
    expect(find.textContaining('args'), findsNothing);
    // (The non-command side keeps its args line: covered by
    // inline_transcript_test's read_file row assertion.)

    await tester.pumpWidget(const SizedBox.shrink());
  });

  testWidgets('a background-command note renders as an app-side row',
      (tester) async {
    await tester.pumpWidget(MaterialApp(
      home: Scaffold(
        body: ListView(
          children: [
            MessageView(
              message: ChatMessage(
                id: 'note-1',
                role: Role.assistant,
                text: '[background command] Tick loop finished, exit 0',
              ),
            ),
            MessageView(
              message: ChatMessage(
                id: 'reply-1',
                role: Role.assistant,
                text: 'The loop finished cleanly.',
              ),
            ),
          ],
        ),
      ),
    ));
    await tester.pump();

    // The app note: bell icon, dim mono text, no bubble dressing. Exactly
    // one icon in the tree — the model reply renders with none.
    expect(find.byIcon(Icons.notifications_outlined), findsOneWidget);
    final noteText =
        tester.widget<Text>(find.textContaining('[background command]'));
    expect(noteText.style?.color, kDim);
    expect(find.text('The loop finished cleanly.'), findsOneWidget);

    await tester.pumpWidget(const SizedBox.shrink());
  });
}
