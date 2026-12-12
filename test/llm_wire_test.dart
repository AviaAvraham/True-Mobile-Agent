// Dart - test/llm_wire_test.dart - request shape and /models parsing, host-only
//
// The provider is replaced by a local HTTP server, so nothing here needs a
// network, a phone or an API key.
import 'dart:convert';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:mobile_agent/core/llm.dart';
import 'package:mobile_agent/core/settings.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  // The test binding installs an HttpClient that answers 400 to everything.
  // These tests need real loopback sockets.
  HttpOverrides.global = null;

  late HttpServer server;
  late String baseUrl;
  final requests = <Map<String, dynamic>>[];
  var reply = '{"choices":[{"message":{"role":"assistant","content":"ok"},'
      '"finish_reason":"stop"}]}';
  var firstStatus = 200;
  var errorReply = '';
  String? modelsBody;

  setUp(() async {
    requests.clear();
    firstStatus = 200;
    errorReply = '';
    reply = '{"choices":[{"message":{"role":"assistant","content":"ok"},'
        '"finish_reason":"stop"}]}';
    modelsBody = null;
    server = await HttpServer.bind(InternetAddress.loopbackIPv4, 0);
    baseUrl = 'http://127.0.0.1:${server.port}/v1';
    server.listen((request) async {
      final body = await utf8.decoder.bind(request).join();
      if (request.uri.path.endsWith('/models')) {
        request.response.statusCode = 200;
        request.response.headers.contentType = ContentType.json;
        request.response.write(modelsBody ?? '{"data":[]}');
        await request.response.close();
        return;
      }
      requests.add(Map<String, dynamic>.from(jsonDecode(body) as Map));
      final failing = firstStatus != 200;
      request.response.statusCode = failing ? firstStatus : 200;
      firstStatus = 200;
      request.response.headers.contentType = ContentType.json;
      request.response.write(failing ? errorReply : reply);
      await request.response.close();
    });
  });

  tearDown(() async {
    await server.close(force: true);
  });

  LlmClient client(Settings settings) =>
      LlmClient(settings.copyWith(baseUrl: baseUrl, stream: false));

  Settings base() => Settings(
        baseUrl: baseUrl,
        apiKey: 'test',
        model: 'model/a',
        maxSteps: 0,
      );

  test('reasoning_effort is sent only for a model that has one', () async {
    await client(base().copyWith(effortByModel: const {'model/a': 'high'}))
        .chat(messages: const [
          {'role': 'user', 'content': 'hi'}
        ], tools: const []);
    expect(requests.single['reasoning_effort'], 'high');

    await client(base()).chat(messages: const [
      {'role': 'user', 'content': 'hi'}
    ], tools: const []);
    expect(requests.last.containsKey('reasoning_effort'), isFalse);
  });

  test('a provider that rejects reasoning_effort gets one retry without it',
      () async {
    firstStatus = 400;
    errorReply = '{"error":{"message":"unknown parameter: reasoning_effort"}}';
    final turn = await client(base().copyWith(effortByModel: const {'model/a': 'max'}))
        .chat(messages: const [
          {'role': 'user', 'content': 'hi'}
        ], tools: const []);
    expect(turn.text, 'ok');
    expect(requests.length, 2);
    expect(requests.first['reasoning_effort'], 'max');
    expect(requests.last.containsKey('reasoning_effort'), isFalse);
  });

  test('402 explains credits instead of dumping raw HTTP', () async {
    firstStatus = 402;
    errorReply = '{"error":{"message":"Insufficient balance"}}';
    try {
      await client(base()).chat(messages: const [
        {'role': 'user', 'content': 'hi'}
      ], tools: const []);
      fail('expected LlmException');
    } on LlmException catch (e) {
      expect(e.status, 402);
      expect(e.message, contains('Console credits'));
    }
  });

  test('modelsDetailed parses chat, free, training and effort levels',
      () async {
    modelsBody = jsonEncode({
      'data': [
        {
          'id': 'glm-5.3-flash',
          'name': 'GLM-5.3-Flash',
          'type': 'chat',
          'capabilities': {
            'tools': {'supported': true},
            'reasoning': {
              'supported': true,
              'effort': ['low', 'high', 'max'],
            },
          },
          'modalities': {
            'input': ['text', 'image/png'],
          },
          'cost': {
            'text': {
              'input': {'price': 0.15},
              'output': {'price': 0.5},
            },
          },
          'go': {'training': false},
        },
        {
          'id': 'beam-contributor',
          'type': 'chat',
          'cost': {
            'text': {
              'input': {'price': 0},
              'output': {'price': 0},
            },
          },
          'go': {'training': true},
        },
        {'id': 'text-embedding-3-small', 'type': 'embedding'},
        {'id': 'jev-1.14', 'type': 'decision', 'capabilities': {}},
        {
          'id': 'muse-ember-1.1-free',
          'type': 'chat',
          'recommended_api': 'responses',
        },
      ],
    });

    final models = await client(base()).modelsDetailed();
    expect(models.map((m) => m.id),
        containsAll(['glm-5.3-flash', 'beam-contributor']));

    final glm = models.firstWhere((m) => m.id == 'glm-5.3-flash');
    expect(glm.efforts, ['low', 'high', 'max']);
    expect(glm.vision, isTrue);
    expect(glm.free, isFalse);
    expect(glm.chat, isTrue);

    final beam = models.firstWhere((m) => m.id == 'beam-contributor');
    expect(beam.free, isTrue);
    expect(beam.training, isTrue);

    expect(models.firstWhere((m) => m.id == 'text-embedding-3-small').chat,
        isFalse);
    expect(models.firstWhere((m) => m.id == 'jev-1.14').chat, isFalse);

    final muse = models.firstWhere((m) => m.id == 'muse-ember-1.1-free');
    expect(muse.responses, isTrue);
    expect(glm.responses, isFalse);
  });

  test('a Responses-routed model posts to /responses with summary reasoning',
      () async {
    reply = jsonEncode({
      'status': 'completed',
      'output': [
        {
          'type': 'reasoning',
          'summary': [
            {'type': 'summary_text', 'text': 'seventeen times twenty-four'},
          ],
        },
        {
          'type': 'message',
          'content': [
            {'type': 'output_text', 'text': '408'},
          ],
        },
        {
          'type': 'function_call',
          'call_id': 'call_9',
          'name': 'read_file',
          'arguments': '{"path": "/sd"}',
        },
      ],
      'usage': {
        'input_tokens': 100,
        'output_tokens': 20,
        'input_tokens_details': {'cached_tokens': 40},
        'output_tokens_details': {'reasoning_tokens': 15},
      },
    });
    final routed = base().copyWith(responsesModels: const {'model/a'});
    final turn = await client(routed).chat(
      messages: const [
        {'role': 'system', 'content': 'be brief'},
        {'role': 'user', 'content': 'hi'},
      ],
      tools: const [
        {
          'type': 'function',
          'function': {
            'name': 'read_file',
            'description': 'read',
            'parameters': {'type': 'object'},
          },
        },
      ],
    );
    expect(turn.reasoning, 'seventeen times twenty-four');
    expect(turn.text, '408');
    expect(turn.toolCalls.single.name, 'read_file');
    expect(turn.toolCalls.single.id, 'call_9');
    expect(turn.usage?.prompt, 100);
    expect(turn.usage?.cached, 40);
    expect(turn.usage?.reasoning, 15);

    final sent = requests.single;
    expect(sent.containsKey('messages'), isFalse);
    expect(sent['instructions'], 'be brief');
    expect(sent['input'], [
      {'role': 'user', 'content': 'hi'},
    ]);
    expect(sent['reasoning'], {'effort': 'medium', 'summary': 'auto'});
    expect(sent['store'], isFalse);
    expect(sent['include'], ['reasoning.encrypted_content']);
    expect((sent['tools'] as List).single['name'], 'read_file');

    // Routing follows the catalog id, not the provider preset: a custom
    // provider carrying the same model id still takes /responses.
    await client(routed.copyWith(provider: 'custom')).chat(
      messages: const [
        {'role': 'user', 'content': 'hi'},
      ],
      tools: const [],
    );
    expect(requests.last.containsKey('input'), isTrue);
    expect(requests.last.containsKey('messages'), isFalse);
  });

  test('ResponsesAccumulator folds summary, text and call deltas', () async {
    final acc = ResponsesAccumulator();
    acc.feed({
      'type': 'response.reasoning_summary_text.delta',
      'delta': 'thinking ',
    });
    expect(acc.lastReasoningDelta, 'thinking ');
    acc.feed({
      'type': 'response.output_item.added',
      'item': {
        'id': 'fc_1',
        'type': 'function_call',
        'call_id': 'call_9',
        'name': 'read_file',
        'arguments': '',
      },
    });
    acc.feed({
      'type': 'response.function_call_arguments.delta',
      'item_id': 'fc_1',
      'delta': '{"path":',
    });
    acc.feed({
      'type': 'response.function_call_arguments.delta',
      'item_id': 'fc_1',
      'delta': '"/sd"}',
    });
    final textDelta = acc.feed({
      'type': 'response.output_text.delta',
      'delta': 'done',
    });
    expect(textDelta, 'done');
    acc.feed({
      'type': 'response.completed',
      'response': {
        'status': 'completed',
        'usage': {
          'input_tokens': 100,
          'output_tokens': 20,
          'input_tokens_details': {'cached_tokens': 40},
          'output_tokens_details': {'reasoning_tokens': 15},
        },
      },
    });
    final turn = acc.build();
    expect(turn.reasoning, 'thinking ');
    expect(turn.text, 'done');
    expect(turn.toolCalls.single.id, 'call_9');
    expect(turn.toolCalls.single.arguments, '{"path":"/sd"}');
    expect(turn.usage?.prompt, 100);
    expect(turn.usage?.cached, 40);
    expect(turn.usage?.reasoning, 15);
  });

  test('ResponsesAccumulator reads summary from the done reasoning item',
      () async {
    final acc = ResponsesAccumulator();
    acc.feed({
      'type': 'response.output_item.done',
      'item': {
        'type': 'reasoning',
        'summary': [
          {'type': 'summary_text', 'text': 'only on done'},
        ],
        'encrypted_content': 'opaque',
      },
    });
    acc.feed({
      'type': 'response.output_text.delta',
      'delta': 'answer',
    });
    final turn = acc.build();
    expect(turn.reasoning, 'only on done');
    expect(turn.text, 'answer');
  });

  test('stream keeps reasoning_content on its own channel', () async {
    final acc = StreamAccumulator();
    acc.feed({
      'choices': [
        {
          'delta': {'reasoning_content': 'because '},
        }
      ],
    });
    expect(acc.lastReasoningDelta, 'because ');
    acc.feed({
      'choices': [
        {
          'delta': {'reasoning_content': 'of the rules', 'content': 'answer'},
        }
      ],
    });
    final turn = acc.build();
    expect(turn.reasoning, 'because of the rules');
    expect(turn.text, 'answer');
  });

  test('stream also reads reasoning / thinking / reasoning_details shapes',
      () async {
    final acc = StreamAccumulator();
    acc.feed({
      'choices': [
        {
          'delta': {'reasoning': 'openrouter style '},
        }
      ],
    });
    expect(acc.lastReasoningDelta, 'openrouter style ');
    acc.feed({
      'choices': [
        {
          'delta': {'thinking': 'thinking key '},
        }
      ],
    });
    expect(acc.lastReasoningDelta, 'thinking key ');
    acc.feed({
      'choices': [
        {
          'delta': {
            'reasoning_details': [
              {'type': 'reasoning.text', 'text': 'details text'},
              {'type': 'reasoning.summary', 'summary': ' + summary'},
            ],
          },
        }
      ],
    });
    expect(acc.lastReasoningDelta, 'details text + summary');
    acc.feed({
      'choices': [
        {
          'delta': {'content': 'answer'},
        }
      ],
    });
    final turn = acc.build();
    expect(turn.reasoning,
        'openrouter style thinking key details text + summary');
    expect(turn.text, 'answer');
  });

  test('reasoning_details do not double-count alongside string keys',
      () async {
    final acc = StreamAccumulator();
    acc.feed({
      'choices': [
        {
          'delta': {
            'reasoning_content': 'counted once',
            'reasoning_details': [
              {'text': 'counted once'},
            ],
          },
        }
      ],
    });
    expect(acc.build().reasoning, 'counted once');
  });

  test('wire with no tool calls and empty text is still a valid delta', () {
    final acc = StreamAccumulator();
    final delta = acc.feed({
      'choices': [
        {
          'delta': {'role': 'assistant'},
        }
      ],
    });
    expect(delta, isNull);
    expect(acc.build().toolCalls, isEmpty);
  });
}
