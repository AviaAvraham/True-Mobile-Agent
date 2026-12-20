// Dart - test/agent_loop_test.dart - engine behaviours driven through a fake OpenAI server
import 'dart:convert';
import 'dart:io';

import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:shared_preferences/shared_preferences.dart';
import 'package:mobile_agent/core/agent.dart';
import 'package:mobile_agent/core/models.dart';
import 'package:mobile_agent/core/settings.dart';
import 'package:mobile_agent/core/tools.dart';

import 'support/fake_llm.dart';

var _idSeq = 0;
ChatMessage userMsg(String text) =>
    ChatMessage(id: 'id-${_idSeq++}', role: Role.user, text: text);

ChatMessage imageMsg(String id, String base64) => ChatMessage(
      id: id,
      role: Role.user,
      text: '[image from view_image]',
      images: [Attachment(base64: base64)],
    );

Map<String, dynamic> call(String id, String name, String arguments) =>
    {'id': id, 'name': name, 'arguments': arguments};

List<String> systemContents(RecordedRequest request) => [
      for (final message in request.messages)
        if (message is Map && message['role'] == 'system')
          message['content'] as String,
    ];

List<String> userContents(RecordedRequest request) => [
      for (final message in request.messages)
        if (message is Map && message['role'] == 'user')
          message['content'] as String? ?? '',
    ];

ChatMessage assistantError(List<ChatMessage> appended) => appended.lastWhere(
      (message) => message.role == Role.assistant && message.isError,
    );

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  late FakeLlmServer server;
  late Directory tempRoot;
  var hashCounter = 0;
  var commandCounter = 0;
  final channelCalls = <String>[];
  const deviceChannel = MethodChannel('mobileagent/device');

  setUp(() async {
    // The automated test binding installs _MockHttpOverrides (every HttpClient
    // answers 400). The fake server is a real loopback listener, so restore
    // plain sockets for the suite.
    HttpOverrides.global = null;
    server = FakeLlmServer();
    await server.start();
    tempRoot = await Directory.systemTemp.createTemp('agent_loop_test');
    hashCounter = 0;
    commandCounter = 0;
    channelCalls.clear();
    // Device.* speaks MethodChannel 'mobileagent/device'; nothing native is
    // listening in tests, so the bridge is stubbed here. uiHash answers a
    // fresh value per call so the loop detector's "identical output" counter
    // never fires for it; runCommand answers a constant after the first call.
    TestWidgetsFlutterBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(deviceChannel, (call) async {
      channelCalls.add(call.method);
      if (call.method == 'deviceInfo') {
        return <String, dynamic>{'storageRoot': tempRoot.path};
      }
      if (call.method == 'uiHash') return 'hash-${hashCounter++}';
      if (call.method == 'uiSteps') {
        final steps = (call.arguments as Map?)?['steps']?.toString() ?? '';
        final boom = steps.contains('BOOM');
        return jsonEncode({
          'ok': !boom,
          'steps': boom ? 2 : 1,
          'totalMs': 5,
          'trace': [
            {
              'step': 1,
              'op': 'sleep',
              'ok': true,
              'ms': 1,
              'detail': 'slept',
            },
            if (boom)
              {
                'step': 2,
                'op': 'tapText',
                'ok': false,
                'ms': 1,
                'detail': 'nothing says "BOOM"',
              },
          ],
        });
      }
      if (call.method == 'openApp') {
        return <String, dynamic>{'ok': true, 'package': 'com.whatsapp'};
      }
      if (call.method == 'startControl') return true;
      if (call.method == 'uiCapture') {
        return <String, dynamic>{'ok': false, 'reason': 'no window'};
      }
      if (call.method == 'runCommand') {
        final first = commandCounter++ == 0;
        return <String, dynamic>{
          'ok': true,
          'exit_code': 0,
          'stdout': first ? 'first output' : 'same output',
        };
      }
      return null;
    });
  });

  tearDown(() async {
    TestWidgetsFlutterBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(deviceChannel, null);
    await server.close();
    tempRoot.deleteSync(recursive: true);
  });

  Settings settings({
    String model = 'primary-model',
    List<String> fallbacks = const [],
    bool stream = false,
  }) =>
      Settings(
        baseUrl: server.baseUrl,
        model: model,
        fallbackModels: fallbacks,
        stream: stream,
        maxSteps: 25,
      );

  AgentHooks hooks({
    required Settings settingsValue,
    Future<bool> Function(String title, String body)? confirm,
    ChatMessage? Function()? takeQueued,
    List<ChatMessage>? sink,
  }) {
    final appended = sink ?? <ChatMessage>[];
    return AgentHooks(
      settings: () async => settingsValue,
      append: appended.add,
      update: (id, change) {
        final index = appended.indexWhere((message) => message.id == id);
        if (index >= 0) appended[index] = change(appended[index]);
      },
      setStatus: (_) {},
      confirm: confirm ?? (title, body) async => true,
      isCancelled: () => false,
      onChanged: () {},
      takeQueued: takeQueued,
    );
  }

  group('loop detection', () {
    test('identical call with fresh output: nudge at 3, stop at 6', () async {
      server.queue.addAll([
        // ui_hash is session-gated now: start explicitly first.
        ScriptedTurn(
            toolCalls: [call('call_0', 'start_screen_control', '{}')]),
        for (var i = 1; i <= 6; i++)
          ScriptedTurn(toolCalls: [call('call_$i', 'ui_hash', '{}')]),
      ]);
      final appended = <ChatMessage>[];
      await Agent(hooks(settingsValue: settings(), sink: appended))
          .run([userMsg('check the screen hash')]);

      // Start + six calls, six post-start model requests; the stop after the
      // 6th execution means no further request was ever made.
      expect(server.requests, hasLength(7));

      // The 3rd ui_hash request still carries only the standing system
      // prompt; the 4th carries the nudge added after the third identical
      // call.
      expect(systemContents(server.requests[3]), hasLength(1));
      final nudges = userContents(server.requests[4]);
      expect(
        nudges.any((c) => c.contains('three times') && c.contains('ui_hash')),
        isTrue,
      );

      expect(
        assistantError(appended).text,
        contains('the identical call ui_hash ran 6 times'),
      );
    });

    test('identical call with identical output: stops at 4 in a row', () async {
      // `wait` answers the same 'Waited 0.2s' every time, so the stalled-output
      // counter (not just the call counter) drives the stop.
      server.queue.addAll([
        for (var i = 1; i <= 5; i++)
          ScriptedTurn(toolCalls: [call('call_$i', 'wait', '{"seconds":0.2}')]),
      ]);
      final appended = <ChatMessage>[];
      await Agent(hooks(settingsValue: settings(), sink: appended))
          .run([userMsg('wait a moment')]);

      expect(server.requests, hasLength(5));
      final nudges = userContents(server.requests[3]);
      expect(nudges.any((c) => c.contains('three times')), isTrue);
      expect(
        assistantError(appended).text,
        contains('wait returned the same output 4 times in a row'),
      );
    });

    test('stalled-output nudge fires on a repeat after a changed result',
        () async {
      // run_command returns a different first output, then the same one — the
      // stalled counter reaches 2 on the fourth call while the call counter
      // passes 3, so the "twice in a row" wording is the one delivered.
      server.queue.addAll([
        for (var i = 1; i <= 6; i++)
          ScriptedTurn(toolCalls: [
            call('call_$i', 'run_command',
                '{"command":"echo probe","title":"Probe shell"}'),
          ]),
      ]);
      final appended = <ChatMessage>[];
      await Agent(hooks(settingsValue: settings(), sink: appended))
          .run([userMsg('probe')]);

      expect(server.requests, hasLength(6));
      // Request 5 carries both nudges so far (as user messages): the
      // call-3 "three times" one and the call-4 stalled-output one.
      final nudges = userContents(server.requests[4]);
      expect(nudges.any((c) => c.contains('three times')), isTrue);
      expect(
        nudges.any(
            (c) => c.contains('returned the same thing twice in a row')),
        isTrue,
      );
      expect(
        assistantError(appended).text,
        contains('the identical call run_command ran 6 times'),
      );
    });
  });

  group('model fallback', () {
    test('a 429 from the primary sends the next model', () async {
      server.queue.addAll([
        ScriptedTurn(status: 429, body: '{"error":{"message":"rate limited"}}'),
        ScriptedTurn(text: 'recovered'),
      ]);
      final appended = <ChatMessage>[];
      await Agent(hooks(
        settingsValue: settings(fallbacks: ['backup-model']),
        sink: appended,
      )).run([userMsg('hello')]);

      expect(server.requests, hasLength(2));
      expect(server.requests[0].model, 'primary-model');
      expect(server.requests[1].model, 'backup-model');
      expect(
        appended.where((m) => m.role == Role.assistant).last.text,
        'recovered',
      );
    });

    test('no fallback once tokens were streamed', () async {
      server.queue.add(ScriptedTurn(sseChunks: [
        {
          'choices': [
            {'index': 0, 'delta': {'content': 'partial '}},
          ],
        },
        {'error': {'message': 'stream blew up'}},
      ]));
      final appended = <ChatMessage>[];
      await Agent(hooks(
        settingsValue: settings(stream: true, fallbacks: ['backup-model']),
        sink: appended,
      )).run([userMsg('hello')]);

      // One request only: the partial answer was already on screen, so
      // switching models would splice two replies.
      expect(server.requests, hasLength(1));
      expect(server.requests.single.model, 'primary-model');
      final errorTurn = assistantError(appended);
      expect(errorTurn.text, startsWith('partial'));
      expect(errorTurn.text, contains('[stopped: stream blew up]'));
    });
  });

  group('context trimming', () {
    /// Every message past the system prompt must be byte-identical to
    /// one built from history (nothing rewritten, nothing inserted),
    /// the matches must run strictly forward (order preserved), and any
    /// history skipped between two sent messages may only be image
    /// messages — the image prune — never ordinary turns.
    void expectOrderedSliceOf(List<dynamic> sent, List<ChatMessage> history) {
      final encodings = [
        for (final message in history) jsonEncode(message.toWire()),
      ];
      final sentEncodings = [
        for (final message in sent) jsonEncode(message as Map),
      ];
      var previous = -1;
      var first = true;
      for (final encoding in sentEncodings) {
        final index = encodings.indexOf(encoding, previous + 1);
        expect(index, greaterThan(previous),
            reason: 'a sent message was rewritten, invented or reordered');
        // The gap before the first sent message is the dropped oldest
        // prefix; any gap between two sent messages may only hold old
        // image messages — never ordinary turns.
        if (!first) {
          for (var i = previous + 1; i < index; i++) {
            expect(history[i].images.isNotEmpty, isTrue,
                reason: 'a non-image message was silently dropped mid-history');
          }
        }
        first = false;
        previous = index;
      }
    }

    test('drops whole oldest messages, survivors byte-identical, budget kept',
        () async {
      server.queue.add(ScriptedTurn(text: 'ok'));
      final huge = 'A' * 720000; // > the 700k char budget on its own
      final kept1 = 'B' * 400;
      final kept2 = 'C' * 400;
      final history = <ChatMessage>[
        userMsg('first request'),
        for (var i = 0; i < 100; i++) ...[
          userMsg('filler question $i'),
          ChatMessage(id: 'fa-$i', role: Role.assistant, text: 'filler answer $i'),
        ],
        imageMsg('img-huge', huge),
        imageMsg('img-kept-1', kept1),
        imageMsg('img-kept-2', kept2),
      ];
      final appended = <ChatMessage>[];
      await Agent(hooks(settingsValue: settings(), sink: appended))
          .run(history);

      expect(server.requests, hasLength(1));
      final request = server.requests.single;
      final messages = request.messages;
      final body = jsonEncode(request.body);

      expect(messages.first['role'], 'system');
      // The tail cap: system + the 60 newest messages.
      expect(messages.length, lessThan(80));
      // The budget holds after the trim.
      expect(body.length, lessThan(700000));
      // Nothing is prepended: the placeholder note is gone for good.
      expect(body, isNot(contains('[Earlier messages were trimmed')));
      // The oldest messages went whole — the original request included.
      expect(
        messages.any(
          (m) => m['role'] == 'user' && m['content'] == 'first request',
        ),
        isFalse,
      );
      // The huge old image is dropped; the newest two survive untouched.
      expect(body.contains(huge), isFalse);
      expect(body.contains(kept1), isTrue);
      expect(body.contains(kept2), isTrue);
      // The latest user turn is the last message sent.
      expect(messages.last['role'], 'user');
      expect(jsonEncode(messages.last as Map),
          jsonEncode(history.last.toWire()));
      expectOrderedSliceOf(messages.skip(1).toList(), history);
    });

    test('image pruning drops the oldest image messages whole', () async {
      server.queue.add(ScriptedTurn(text: 'ok'));
      ChatMessage image(String id, String label, String base64) => ChatMessage(
            id: id,
            role: Role.user,
            text: label,
            images: [Attachment(base64: base64)],
          );

      final history = <ChatMessage>[
        userMsg('first request'),
        image('img-old-1', 'old image 1', 'A' * 720000),
        image('img-old-2', 'old image 2', 'D' * 200),
        image('img-new-1', 'new image 1', 'E' * 200),
        image('img-new-2', 'new image 2', 'F' * 200),
      ];
      final appended = <ChatMessage>[];
      await Agent(hooks(settingsValue: settings(), sink: appended))
          .run(history);

      expect(server.requests, hasLength(1));
      final request = server.requests.single;
      final messages = request.messages;
      final body = jsonEncode(request.body);

      // Few messages, so the image drop alone satisfies the budget.
      expect(messages, hasLength(4));
      expect(body.length, lessThan(400000));
      // The two oldest image messages are gone entirely — pixels and
      // text, not rewritten into a text-only or placeholder form.
      expect(body.contains('old image 1'), isFalse);
      expect(body.contains('old image 2'), isFalse);
      expect(body.contains('A' * 720000), isFalse);
      expect(body, isNot(contains('older image dropped')));
      // Non-image messages never ride along with the image drop.
      expect(
        messages.any(
          (m) => m['role'] == 'user' && m['content'] == 'first request',
        ),
        isTrue,
      );
      // The newest two images survive byte-identical.
      expect(body.contains('new image 1'), isTrue);
      expect(body.contains('new image 2'), isTrue);
      expectOrderedSliceOf(messages.skip(1).toList(), history);
    });

    test('the hard budget still keeps the latest user turn', () async {
      server.queue.add(ScriptedTurn(text: 'ok'));
      // Two huge images as the newest messages: even after every other
      // message is dropped they bust the 400k hard budget together, so
      // the newest one must win alone — the request stays answerable.
      final hugeA = 'X' * 380000;
      final hugeB = 'Y' * 380000;
      final history = <ChatMessage>[
        userMsg('first request'),
        for (var i = 0; i < 100; i++) ...[
          userMsg('filler question $i'),
          ChatMessage(id: 'fa-$i', role: Role.assistant, text: 'filler answer $i'),
        ],
        imageMsg('img-a', hugeA),
        imageMsg('img-b', hugeB),
      ];
      final appended = <ChatMessage>[];
      await Agent(hooks(settingsValue: settings(), sink: appended))
          .run(history);

      expect(server.requests, hasLength(1));
      final request = server.requests.single;
      final messages = request.messages;
      final body = jsonEncode(request.body);

      // The system prompt plus the latest user turn, nothing else fits.
      expect(messages, hasLength(2));
      expect(jsonEncode(messages).length, lessThan(400000));
      expect(messages.first['role'], 'system');
      expect(messages.last['role'], 'user');
      expect(body.contains(hugeA), isFalse);
      expect(body.contains(hugeB), isTrue);
      expect(body, isNot(contains('first request')));
      // Still byte-identical, still nothing prepended.
      expect(jsonEncode(messages.last as Map),
          jsonEncode(history.last.toWire()));
      expectOrderedSliceOf(messages.skip(1).toList(), history);
    });
  });

  group('queue injection', () {
    test('the queued message rides after the tool results', () async {
      server.queue.addAll([
        ScriptedTurn(toolCalls: [call('c1', 'wait', '{"seconds":0.2}')]),
        ScriptedTurn(text: 'noted'),
      ]);
      var taken = false;
      final appended = <ChatMessage>[];
      await Agent(hooks(
        settingsValue: settings(),
        sink: appended,
        takeQueued: () {
          if (taken) return null;
          taken = true;
          return userMsg('queued note');
        },
      )).run([userMsg('do the thing')]);

      expect(server.requests, hasLength(2));
      final messages = server.requests[1].messages;
      final toolIndex = messages.indexWhere(
        (m) => m is Map && m['role'] == 'tool' && m['tool_call_id'] == 'c1',
      );
      expect(toolIndex, greaterThan(0));
      // Directly after the tool result, and it is the last thing in the wire
      // for this request — nothing sits between it and the next assistant turn.
      expect(messages[toolIndex + 1]['role'], 'user');
      expect(messages[toolIndex + 1]['content'], 'queued note');
      expect(toolIndex + 1, messages.length - 1);
    });
  });

  group('confirm gate', () {
    test('a declined run_command never reaches the bridge', () async {
      server.queue.addAll([
        ScriptedTurn(toolCalls: [
          call('c1', 'run_command',
              '{"command":"rm -rf /data","title":"Wipe data"}'),
        ]),
        ScriptedTurn(text: 'understood'),
      ]);
      final asked = <String>[];
      final appended = <ChatMessage>[];
      await Agent(hooks(
        settingsValue: settings(),
        sink: appended,
        confirm: (title, body) async {
          asked.add('$title | $body');
          return false;
        },
      )).run([userMsg('clean up')]);

      expect(server.requests, hasLength(2));
      final row = appended
          .firstWhere((m) => m.role == Role.tool && m.toolCallId == 'c1');
      expect(row.text, 'Cancelled by the user.');
      expect(asked, isNotEmpty);
      expect(channelCalls.contains('runCommand'), isFalse);
      expect(
        appended.where((m) => m.role == Role.assistant).last.text,
        'understood',
      );
    });
  });

  group('screen-control session', () {
    test('ui tools refuse before start_screen_control', () async {
      server.queue.addAll([
        ScriptedTurn(toolCalls: [call('c1', 'ui_hash', '{}')]),
        ScriptedTurn(text: 'blocked'),
      ]);
      final appended = <ChatMessage>[];
      await Agent(hooks(settingsValue: settings(), sink: appended))
          .run([userMsg('check the screen')]);
      final row = appended
          .firstWhere((m) => m.role == Role.tool && m.toolCallId == 'c1');
      expect(row.text, contains('start_screen_control'));
      expect(channelCalls.contains('uiHash'), isFalse);
    });

    test('open_app runs without start_screen_control', () async {
      server.queue.addAll([
        ScriptedTurn(
            toolCalls: [call('c1', 'open_app', '{"query": "WhatsApp"}')]),
        ScriptedTurn(text: 'opened'),
      ]);
      final appended = <ChatMessage>[];
      await Agent(hooks(settingsValue: settings(), sink: appended))
          .run([userMsg('open WhatsApp')]);
      final row = appended
          .firstWhere((m) => m.role == Role.tool && m.toolCallId == 'c1');
      expect(row.isError, isFalse);
      expect(row.text, contains('com.whatsapp'));
      expect(channelCalls.contains('openApp'), isTrue);
      expect(channelCalls.contains('startControl'), isFalse);
    });

    test('after start_screen_control the same tool runs', () async {
      server.queue.addAll([
        ScriptedTurn(
            toolCalls: [call('c0', 'start_screen_control', '{}')]),
        ScriptedTurn(toolCalls: [call('c1', 'ui_hash', '{}')]),
        ScriptedTurn(text: 'done'),
      ]);
      final appended = <ChatMessage>[];
      await Agent(hooks(settingsValue: settings(), sink: appended))
          .run([userMsg('check the screen')]);
      expect(channelCalls.where((c) => c == 'uiHash'), hasLength(1));
      expect(channelCalls.contains('startControl'), isTrue);
    });

    test('stop_screen_control ends the session for later calls', () async {
      server.queue.addAll([
        ScriptedTurn(
            toolCalls: [call('c0', 'start_screen_control', '{}')]),
        ScriptedTurn(
            toolCalls: [call('c1', 'stop_screen_control', '{}')]),
        ScriptedTurn(toolCalls: [call('c2', 'ui_hash', '{}')]),
        ScriptedTurn(text: 'done'),
      ]);
      final appended = <ChatMessage>[];
      await Agent(hooks(settingsValue: settings(), sink: appended))
          .run([userMsg('check the screen')]);
      final row = appended
          .firstWhere((m) => m.role == Role.tool && m.toolCallId == 'c2');
      expect(row.text, contains('start_screen_control'));
      expect(channelCalls.contains('uiHash'), isFalse);
      expect(channelCalls.contains('stopControl'), isTrue);
    });
  });

  group('narration nudge', () {
    test('intent narration without a call nudges back into action', () async {
      server.queue.addAll([
        ScriptedTurn(text: "I'll tap the save button now."),
        ScriptedTurn(toolCalls: [call('c1', 'wait', '{"seconds":0}')]),
        ScriptedTurn(text: 'Done.'),
      ]);
      final appended = <ChatMessage>[];
      await Agent(hooks(settingsValue: settings(), sink: appended))
          .run([userMsg('tap save')]);
      expect(server.requests, hasLength(3));
      final second = server.requests[1].messages;
      expect(
        second.any((m) =>
            m is Map &&
            m['role'] == 'user' &&
            (m['content'] as String? ?? '').contains('no tool call')),
        isTrue,
      );
      expect(
        appended.where((m) => m.role == Role.assistant).last.text,
        'Done.',
      );
    });

    test('progress resets the nudge budget across a long drive', () async {
      server.queue.addAll([
        for (var i = 0; i < 3; i++) ...[
          ScriptedTurn(text: "I'll check the next screen."),
          ScriptedTurn(
              toolCalls: [call('w$i', 'wait', '{"seconds":0}')]),
        ],
        ScriptedTurn(text: 'Done.'),
      ]);
      final appended = <ChatMessage>[];
      await Agent(hooks(settingsValue: settings(), sink: appended))
          .run([userMsg('drive a while')]);
      // 6 scripted turns + final = 7 requests: every narration was rescued
      // because a tool call in between reset the consecutive cap.
      expect(server.requests, hasLength(7));
    });

    test('consecutive narration-only turns still terminate the run', () async {
      server.queue.addAll([
        ScriptedTurn(text: "I'll tap it."),
        ScriptedTurn(text: "I'll tap it now."),
        ScriptedTurn(text: "Tapping it."),
        ScriptedTurn(text: "Tapping it for real."),
      ]);
      final appended = <ChatMessage>[];
      await Agent(hooks(settingsValue: settings(), sink: appended))
          .run([userMsg('tap it')]);
      // Two nudges, third narration ends the run: no fourth request.
      expect(server.requests, hasLength(3));
    });

    test('three snapshot turns trigger the batching hint', () async {
      server.queue.addAll([
        for (var i = 0; i < 3; i++)
          ScriptedTurn(toolCalls: [call('s$i', 'ui_snapshot', '{}')]),
        ScriptedTurn(text: 'Done.'),
      ]);
      final appended = <ChatMessage>[];
      await Agent(hooks(settingsValue: settings(), sink: appended))
          .run([userMsg('look around')]);
      expect(server.requests, hasLength(4));
      final fourth = server.requests[3].messages;
      expect(
        fourth.any((m) =>
            m is Map &&
            m['role'] == 'user' &&
            (m['content'] as String? ?? '').contains('drive_screen_control')),
        isTrue,
      );
    });
  });

  group('macro recording', () {
    test('a refused step is never recorded into a macro', () async {
      server.queue.addAll([
        ScriptedTurn(toolCalls: [
          call('c1', 'run_command', '{"command":"echo hi","title":"Echo test"}'),
        ]),
        ScriptedTurn(toolCalls: [
          call('c2', 'save_macro', '{"name":"nope"}'),
        ]),
        ScriptedTurn(text: 'done'),
      ]);
      final appended = <ChatMessage>[];
      await Agent(hooks(
        settingsValue: settings(),
        sink: appended,
        confirm: (title, body) async => false,
      )).run([userMsg('echo then save it as a macro')]);
      final row = appended
          .firstWhere((m) => m.role == Role.tool && m.toolCallId == 'c2');
      expect(row.text, contains('Nothing recorded'));
    });
  });

  group('drive_screen_control', () {
    ToolDef driveTool() =>
        buildTools().firstWhere((t) => t.name == 'drive_screen_control');

    ToolContext driveCtx({bool session = true}) => ToolContext(
          settings: settings(),
          confirm: (title, body) async => true,
          storageRoot: tempRoot.path,
          recordedSteps: () => const [],
        )..screenSession = session;

    test('refuses before a session is started', () async {
      server.queue.addAll([
        ScriptedTurn(toolCalls: [
          call('c1', 'drive_screen_control',
              '{"steps":"[{\\"op\\":\\"sleep\\",\\"ms\\":1}]"}'),
        ]),
        ScriptedTurn(text: 'blocked'),
      ]);
      final appended = <ChatMessage>[];
      await Agent(hooks(settingsValue: settings(), sink: appended))
          .run([userMsg('drive somewhere')]);
      final row = appended
          .firstWhere((m) => m.role == Role.tool && m.toolCallId == 'c1');
      expect(row.text, contains('start_screen_control'));
      expect(channelCalls.contains('uiSteps'), isFalse);
    });

    test('runs a multi-step batch in one call, splitting at openApp',
        () async {
      final result = await driveTool().run({
        'steps':
            '[{"op":"sleep","ms":1},{"op":"openApp","app":"Brave"},{"op":"sleep","ms":1}]',
      }, driveCtx());
      expect(result.isError, isFalse);
      expect(result.content, contains('drive completed 3 step(s)'));
      expect(result.content, contains('openApp Brave'));
      expect(channelCalls.where((c) => c == 'uiSteps'), hasLength(2));
      expect(channelCalls.contains('openApp'), isTrue);
    });

    test('stops at the first failed step and says where', () async {
      final result = await driveTool().run({
        'steps':
            '[{"op":"sleep","ms":1},{"op":"tapText","text":"BOOM"},{"op":"sleep","ms":1}]',
      }, driveCtx());
      expect(result.isError, isTrue);
      expect(result.content, contains('drive stopped at step'));
      expect(result.content, contains('nothing says "BOOM"'));
    });

    test('rejects empty and oversized step lists without touching native',
        () async {
      final empty = await driveTool().run({'steps': '[]'}, driveCtx());
      expect(empty.isError, isTrue);
      final huge = await driveTool().run({
        'steps': '[${List.filled(31, '{"op":"sleep","ms":1}').join(',')}]',
      }, driveCtx());
      expect(huge.isError, isTrue);
      expect(huge.content, contains('max 30'));
      expect(channelCalls.contains('uiSteps'), isFalse);
    });
  });

  group('self_test', () {
    ToolContext selfCtx({bool started = false}) {
      final tools = {for (final t in buildTools()) t.name: t};
      late final ToolContext ctx;
      ctx = ToolContext(
        settings: settings(),
        confirm: (title, body) async => true,
        storageRoot: tempRoot.path,
        recordedSteps: () => const [],
        runner: (name, args) async {
          final tool = tools[name];
          if (tool == null) return ToolResult.error('Unknown tool: $name');
          if (screenToolNames.contains(name) &&
              name != 'start_screen_control' &&
              !ctx.screenSession) {
            return ToolResult.error(
                'Screen control is not started. Call start_screen_control first.');
          }
          return tool.run(args, ctx);
        },
      );
      ctx.screenSession = started;
      return ctx;
    }

    ToolDef selfTool() =>
        buildTools().firstWhere((t) => t.name == 'self_test');

    test('starts a session for its screen checks and restores state',
        () async {
      SharedPreferences.setMockInitialValues(const {});
      final ctx = selfCtx();
      final result = await selfTool().run({}, ctx);
      expect(result.content, contains('ok    session: gate refuses before start'));
      expect(result.content, contains('paths: confinement'));
      expect(result.content, contains('mcp: configured servers'));
      expect(ctx.screenSession, isFalse);
    });

    test('drive batch check passes inside the self-test session', () async {
      SharedPreferences.setMockInitialValues(const {});
      final ctx = selfCtx();
      final result = await selfTool().run({}, ctx);
      expect(result.content, contains('ok    drive: batch steps'));
      expect(channelCalls.contains('uiSteps'), isTrue);
    });

    test('already-started session skips the gate probe', () async {
      SharedPreferences.setMockInitialValues(const {});
      final ctx = selfCtx(started: true);
      final result = await selfTool().run({}, ctx);
      expect(result.content, isNot(contains('gate refuses')));
      expect(ctx.screenSession, isTrue);
    });
  });
}
