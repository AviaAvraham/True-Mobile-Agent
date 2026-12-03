// Dart - test/agent_loop_test.dart - engine behaviours driven through a fake OpenAI server
import 'dart:convert';
import 'dart:io';

import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:mobile_agent/core/agent.dart';
import 'package:mobile_agent/core/models.dart';
import 'package:mobile_agent/core/settings.dart';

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
        for (var i = 1; i <= 6; i++)
          ScriptedTurn(toolCalls: [call('call_$i', 'ui_hash', '{}')]),
      ]);
      final appended = <ChatMessage>[];
      await Agent(hooks(settingsValue: settings(), sink: appended))
          .run([userMsg('check the screen hash')]);

      // Six calls, six model requests; the stop after the 6th execution means
      // no seventh request was ever made.
      expect(server.requests, hasLength(6));

      // Request 3 still carries only the standing system prompt; request 4
      // carries the nudge that was added after the third identical call.
      expect(systemContents(server.requests[2]), hasLength(1));
      final nudges = systemContents(server.requests[3]);
      expect(nudges, hasLength(2));
      expect(nudges.last, contains('three times'));
      expect(nudges.last, contains('ui_hash'));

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
      final nudges = systemContents(server.requests[3]);
      expect(nudges, hasLength(2));
      expect(nudges.last, contains('three times'));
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
            call('call_$i', 'run_command', '{"command":"echo probe"}'),
          ]),
      ]);
      final appended = <ChatMessage>[];
      await Agent(hooks(settingsValue: settings(), sink: appended))
          .run([userMsg('probe')]);

      expect(server.requests, hasLength(6));
      // Request 5 carries the standing prompt plus both nudges so far: the
      // call-3 "three times" one and the call-4 stalled-output one.
      final nudges = systemContents(server.requests[4]);
      expect(nudges, hasLength(3));
      expect(nudges[1], contains('three times'));
      expect(nudges[2], contains('returned the same thing twice in a row'));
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
    test('keeps the first user message and drops older images', () async {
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
      expect(messages.first['role'], 'system');
      expect(messages.length, lessThan(80));
      expect(
        messages.any(
          (m) => m['role'] == 'user' && m['content'] == 'first request',
        ),
        isTrue,
      );
      final body = jsonEncode(request.body);
      // The huge image was dropped; the two newest images survived.
      expect(body.contains(huge), isFalse);
      expect(body.contains(kept1), isTrue);
      expect(body.contains(kept2), isTrue);
      expect(body, contains('[Earlier messages were trimmed'));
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
          call('c1', 'run_command', '{"command":"rm -rf /data"}'),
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
}
