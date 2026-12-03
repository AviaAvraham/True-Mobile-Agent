// Dart - test/support/fake_llm.dart - in-process OpenAI-compatible fake server
import 'dart:convert';
import 'dart:io';

/// One scripted model turn.
///
/// [status]/[body] short-circuit with an HTTP error (429/5xx fallback tests).
/// [sseChunks] overrides the generated SSE framing; otherwise a [stream] turn
/// is framed from [text]/[toolCalls]/[finishReason].
class ScriptedTurn {
  ScriptedTurn({
    this.text,
    this.toolCalls = const [],
    this.finishReason,
    this.status = 200,
    this.body,
    this.stream = false,
    this.sseChunks,
  });

  final String? text;
  final List<Map<String, dynamic>> toolCalls;
  final String? finishReason;
  final int status;
  final String? body;
  final bool stream;
  final List<Map<String, dynamic>>? sseChunks;
}

class RecordedRequest {
  RecordedRequest(this.body);

  final Map<String, dynamic> body;

  String? get model => body['model'] as String?;
  List<dynamic> get messages => (body['messages'] as List?) ?? const [];
  bool get streamed => body['stream'] == true;
}

/// Binds 127.0.0.1 on an ephemeral port and serves the scripted queue on
/// POST /v1/chat/completions. When the queue runs dry it answers with a plain
/// text turn (no tool calls), so an over-running loop ends instead of hanging;
/// the tests' request-count assertions catch that.
class FakeLlmServer {
  final List<ScriptedTurn> queue = [];
  final List<RecordedRequest> requests = [];
  HttpServer? _server;
  int _callSeq = 0;

  Future<String> start() async {
    final server = await HttpServer.bind(InternetAddress.loopbackIPv4, 0);
    _server = server;
    server.listen((request) async {
      try {
        await _handle(request);
      } catch (e) {
        try {
          request.response.statusCode = 500;
          request.response.write('$e');
          await request.response.close();
        } catch (_) {}
      }
    });
    return baseUrl;
  }

  String get baseUrl => 'http://127.0.0.1:${_server!.port}/v1';

  Future<void> close() async {
    await _server?.close(force: true);
    _server = null;
  }

  Future<void> _handle(HttpRequest request) async {
    final raw = await utf8.decoder.bind(request).join();
    if (request.method != 'POST' ||
        !request.uri.path.endsWith('/chat/completions')) {
      request.response.statusCode = 404;
      request.response.write('not found');
      await request.response.close();
      return;
    }
    Map<String, dynamic> decoded;
    try {
      decoded = Map<String, dynamic>.from(jsonDecode(raw) as Map);
    } catch (_) {
      decoded = <String, dynamic>{};
    }
    requests.add(RecordedRequest(decoded));

    final turn = queue.isNotEmpty
        ? queue.removeAt(0)
        : ScriptedTurn(text: '<fake: scripted queue is empty>');

    if (turn.status != 200) {
      request.response.statusCode = turn.status;
      request.response.headers.contentType = ContentType.json;
      request.response.write(turn.body ?? '{"error":{"message":"fake error"}}');
      await request.response.close();
      return;
    }

    if (turn.stream || turn.sseChunks != null) {
      final chunks = turn.sseChunks ?? _defaultChunks(turn);
      request.response.headers.contentType = ContentType('text', 'event-stream');
      final buffer = StringBuffer();
      for (final chunk in chunks) {
        buffer.write('data: ${jsonEncode(chunk)}\n\n');
      }
      buffer.write('data: [DONE]\n\n');
      request.response.write(buffer.toString());
      await request.response.flush();
      await request.response.close();
      return;
    }

    request.response.headers.contentType = ContentType.json;
    request.response.write(jsonEncode(_wholeBody(turn)));
    await request.response.close();
  }

  List<Map<String, dynamic>> _defaultChunks(ScriptedTurn turn) {
    final chunks = <Map<String, dynamic>>[];
    final text = turn.text ?? '';
    if (text.isNotEmpty) {
      chunks.add({
        'choices': [
          {
            'index': 0,
            'delta': {'content': text},
          },
        ],
      });
    }
    for (var i = 0; i < turn.toolCalls.length; i++) {
      final call = turn.toolCalls[i];
      chunks.add({
        'choices': [
          {
            'index': 0,
            'delta': {
              'tool_calls': [
                {
                  'index': i,
                  'id': call['id'] ?? 'call_${_callSeq++}',
                  'type': 'function',
                  'function': {
                    'name': call['name'],
                    'arguments': call['arguments'] ?? '{}',
                  },
                },
              ],
            },
          },
        ],
      });
    }
    chunks.add({
      'choices': [
        {
          'index': 0,
          'delta': <String, dynamic>{},
          'finish_reason': turn.finishReason ??
              (turn.toolCalls.isEmpty ? 'stop' : 'tool_calls'),
        },
      ],
    });
    return chunks;
  }

  Map<String, dynamic> _wholeBody(ScriptedTurn turn) {
    final calls = [
      for (var i = 0; i < turn.toolCalls.length; i++)
        {
          'id': turn.toolCalls[i]['id'] ?? 'call_${_callSeq++}',
          'type': 'function',
          'function': {
            'name': turn.toolCalls[i]['name'],
            'arguments': turn.toolCalls[i]['arguments'] ?? '{}',
          },
        },
    ];
    return {
      'id': 'chatcmpl-fake',
      'object': 'chat.completion',
      'choices': [
        {
          'index': 0,
          'message': {
            'role': 'assistant',
            'content':
                (turn.text == null || turn.text!.isEmpty) ? null : turn.text,
            if (calls.isNotEmpty) 'tool_calls': calls,
          },
          'finish_reason':
              turn.finishReason ?? (calls.isEmpty ? 'stop' : 'tool_calls'),
        },
      ],
    };
  }
}
