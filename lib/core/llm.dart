// Dart - lib/core/llm.dart - OpenAI-compatible chat client with tool calling
import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'models.dart';
import 'secrets.dart';
import 'settings.dart';

class LlmException implements Exception {
  LlmException(this.message, {this.status, this.retryAfter});

  final String message;
  final int? status;
  final int? retryAfter;

  @override
  String toString() => message;
}

/// Reasoning text from one delta/message payload, across the shapes
/// providers actually send: `reasoning_content` (DeepSeek/Qwen/OpenAI-compat
/// gateways), `reasoning` (OpenRouter/Groq), `thinking` (some gateways),
/// and `reasoning_details` text parts (OpenRouter). String keys win; the
/// details list is only read when no string key carried anything, so a
/// provider sending both does not double-count.
String _reasoningTextOf(Map delta) {
  final buf = StringBuffer();
  void take(Object? v) {
    if (v is String && v.isNotEmpty) buf.write(v);
  }

  take(delta['reasoning_content']);
  take(delta['reasoning']);
  take(delta['thinking']);
  if (buf.isNotEmpty) return buf.toString();
  final details = delta['reasoning_details'];
  if (details is List) {
    for (final d in details) {
      if (d is Map) {
        take(d['text']);
        take(d['summary']);
      }
    }
  }
  return buf.toString();
}

/// Accumulates an SSE stream (content deltas + partial tool calls) into one turn.
class StreamAccumulator {
  final StringBuffer _text = StringBuffer();
  final StringBuffer _reasoning = StringBuffer();
  final Map<int, _CallBuilder> _calls = {};
  String? finishReason;
  Usage? usage;

  /// Reasoning text from the chunk just fed, if any (DeepSeek/Qwen style).
  String? lastReasoningDelta;

  String? feed(Map<String, dynamic> chunk) {
    lastReasoningDelta = null;
    final rawUsage = chunk['usage'];
    if (rawUsage is Map) {
      usage = Usage.fromJson(Map<String, dynamic>.from(rawUsage));
    }
    final choices = chunk['choices'];
    if (choices is! List || choices.isEmpty) return null;
    final choice = choices.first;
    if (choice is! Map) return null;
    final reason = choice['finish_reason'];
    if (reason is String) finishReason = reason;
    final delta = (choice['delta'] ?? choice['message']);
    if (delta is! Map) return null;

    final reasoning = _reasoningTextOf(delta);
    if (reasoning.isNotEmpty) {
      _reasoning.write(reasoning);
      lastReasoningDelta = reasoning;
    }

    var appended = '';
    final content = delta['content'];
    if (content is String) {
      appended = content;
    } else if (content is List) {
      for (final part in content) {
        if (part is Map && part['text'] is String) {
          appended += part['text'] as String;
        }
      }
    }
    if (appended.isNotEmpty) _text.write(appended);

    final calls = delta['tool_calls'];
    if (calls is List) {
      for (var i = 0; i < calls.length; i++) {
        final raw = calls[i];
        if (raw is! Map) continue;
        final index = (raw['index'] as num?)?.toInt() ?? i;
        final builder = _calls.putIfAbsent(index, _CallBuilder.new);
        if (raw['id'] is String && (raw['id'] as String).isNotEmpty) {
          builder.id = raw['id'] as String;
        }
        final extra = copyJsonMap(raw['extra_content']);
        if (extra != null) {
          builder.extraContent =
              _mergeExtraContent(builder.extraContent, extra);
        }
        final fn = raw['function'];
        if (fn is Map) {
          if (fn['name'] is String && (fn['name'] as String).isNotEmpty) {
            final nameChunk = fn['name'] as String;
            // Full restatement per chunk would yield "taptap"; replace instead.
            if (builder.name.isEmpty) {
              builder.name.write(nameChunk);
            } else if (nameChunk != builder.name.toString()) {
              builder.name
                ..clear()
                ..write(nameChunk);
            }
          }
          final args = fn['arguments'];
          final chunkArgs = args is String
              ? args
              : args is Map
                  ? jsonEncode(args)
                  : '';
          if (chunkArgs.isNotEmpty) {
            // Some servers restate the whole call on every chunk; keep the
            // newest complete object instead of concatenating duplicates.
            final complete = _isCompleteJson(builder.arguments.toString());
            if (complete && chunkArgs.trimLeft().startsWith('{')) {
              builder.arguments.clear();
            }
            builder.arguments.write(chunkArgs);
          }
        }
      }
    }
    return appended.isEmpty ? null : appended;
  }

  AssistantTurn build() {
    final indexes = _calls.keys.toList()..sort();
    return AssistantTurn(
      text: _text.toString(),
      reasoning: _reasoning.toString(),
      toolCalls: [
        for (final i in indexes)
          ToolCall(
            id: _calls[i]!.id.isEmpty ? 'call_$i' : _calls[i]!.id,
            name: _calls[i]!.name.toString(),
            arguments: _calls[i]!.arguments.isEmpty
                ? '{}'
                : _calls[i]!.arguments.toString(),
            extraContent: _calls[i]!.extraContent,
          ),
      ],
      finishReason: finishReason,
      usage: usage,
    );
  }
}

/// Accumulates an OpenAI Responses stream into one turn. Reasoning arrives
/// as summary-text deltas (the readable form; on the chat endpoint these
/// same models send only encrypted reasoning blobs), text as output-text
/// deltas, and function calls stream arguments by item id.
class ResponsesAccumulator {
  final StringBuffer _text = StringBuffer();
  final StringBuffer _reasoning = StringBuffer();
  final Map<String, _CallBuilder> _calls = {};
  String? finishReason;
  Usage? usage;

  /// Reasoning text from the event just fed, if any.
  String? lastReasoningDelta;

  String? feed(Map<String, dynamic> chunk) {
    lastReasoningDelta = null;
    final type = chunk['type'] as String? ?? '';
    switch (type) {
      case 'response.reasoning_summary_text.delta':
      case 'response.reasoning_text.delta':
        final delta = chunk['delta'] as String? ?? '';
        if (delta.isNotEmpty) {
          _reasoning.write(delta);
          lastReasoningDelta = delta;
        }
        return null;
      case 'response.output_text.delta':
        final delta = chunk['delta'] as String? ?? '';
        if (delta.isEmpty) return null;
        _text.write(delta);
        return delta;
      case 'response.output_item.added':
        _seedFromItem(chunk['item'], replaceArgs: false);
        return null;
      case 'response.output_item.done':
        final doneItem = chunk['item'];
        if (doneItem is Map &&
            doneItem['type'] == 'reasoning' &&
            _reasoning.isEmpty) {
          // Fallback: some gateways only attach the summary to the
          // completed reasoning item instead of streaming deltas.
          final summary = doneItem['summary'];
          if (summary is List) {
            for (final part in summary) {
              if (part is Map &&
                  part['text'] is String &&
                  (part['text'] as String).isNotEmpty) {
                _reasoning.write(part['text']);
                lastReasoningDelta = part['text'] as String;
              }
            }
          }
          return null;
        }
        _seedFromItem(chunk['item'], replaceArgs: true);
        return null;
      case 'response.function_call_arguments.delta':
        final builder = _calls[chunk['item_id']?.toString() ?? ''];
        final delta = chunk['delta'] as String? ?? '';
        if (builder != null && delta.isNotEmpty) {
          builder.arguments.write(delta);
        }
        return null;
      case 'response.completed':
      case 'response.incomplete':
        final response = chunk['response'];
        if (response is Map) {
          usage = _responsesUsage(response['usage']);
          if (response['status'] == 'incomplete') finishReason = 'length';
        }
        return null;
      case 'response.failed':
        final response = chunk['response'];
        throw LlmException(
            _errorText(response is Map ? response['error'] : chunk['error']));
      case 'error':
        throw LlmException(_errorText(chunk['error'] ?? chunk));
    }
    return null;
  }

  void _seedFromItem(Object? raw, {required bool replaceArgs}) {
    if (raw is! Map || raw['type'] != 'function_call') return;
    final builder =
        _calls.putIfAbsent(raw['id']?.toString() ?? '', _CallBuilder.new);
    final callId = raw['call_id'] as String?;
    if (callId != null && callId.isNotEmpty) builder.id = callId;
    final name = raw['name'] as String?;
    if (name != null && name.isNotEmpty) {
      builder.name
        ..clear()
        ..write(name);
    }
    final args = raw['arguments'] as String?;
    if (args != null &&
        args.isNotEmpty &&
        (replaceArgs || builder.arguments.isEmpty)) {
      builder.arguments
        ..clear()
        ..write(args);
    }
  }

  AssistantTurn build() {
    final calls = <ToolCall>[
      for (final (index, b) in _calls.values.indexed)
        ToolCall(
          id: b.id.isEmpty ? 'call_$index' : b.id,
          name: b.name.toString(),
          arguments:
              b.arguments.isEmpty ? '{}' : b.arguments.toString(),
        ),
    ];
    return AssistantTurn(
      text: _text.toString(),
      reasoning: _reasoning.toString(),
      toolCalls: calls,
      finishReason:
          finishReason ?? (calls.isNotEmpty ? 'tool_calls' : 'stop'),
      usage: usage,
    );
  }
}

/// Usage from a Responses payload (`input_tokens`/`output_tokens`),
/// reshaped into the chat-completions keys [Usage.fromJson] reads.
Usage? _responsesUsage(Object? raw) {
  if (raw is! Map) return null;
  final inDetails = raw['input_tokens_details'];
  final outDetails = raw['output_tokens_details'];
  return Usage.fromJson({
    'prompt_tokens': raw['input_tokens'],
    'completion_tokens': raw['output_tokens'],
    if (inDetails is Map && inDetails['cached_tokens'] is num)
      'prompt_tokens_details': {'cached_tokens': inDetails['cached_tokens']},
    if (outDetails is Map && outDetails['reasoning_tokens'] is num)
      'completion_tokens_details': {
        'reasoning_tokens': outDetails['reasoning_tokens'],
      },
  });
}

String _errorText(Object? error) {
  if (error is Map) {
    final message = error['message'];
    if (message is String) return message;
    return jsonEncode(error);
  }
  return error.toString();
}

String _snip(String text) =>
    text.length <= 400 ? text : '${text.substring(0, 400)}...';

class _CallBuilder {
  String id = '';
  final StringBuffer name = StringBuffer();
  final StringBuffer arguments = StringBuffer();
  Map<String, dynamic>? extraContent;
}

Map<String, dynamic> _mergeExtraContent(
  Map<String, dynamic>? base,
  Map<String, dynamic> incoming,
) {
  if (base == null) return incoming;
  final merged = Map<String, dynamic>.of(base);
  incoming.forEach((key, value) {
    final prev = merged[key];
    if (prev is Map<String, dynamic> && value is Map<String, dynamic>) {
      merged[key] = _mergeExtraContent(prev, value);
    } else {
      merged[key] = value;
    }
  });
  return merged;
}

bool _isCompleteJson(String text) {
  final trimmed = text.trim();
  if (trimmed.isEmpty) return false;
  try {
    jsonDecode(trimmed);
    return true;
  } catch (_) {
    return false;
  }
}

class LlmClient {
  LlmClient(this.settings, {this.sessionId});

  final Settings settings;
  final String? sessionId;

  /// Responses-routed model ids from the most recent /models fetch this
  /// process (the persisted copy lives in Settings.responsesModels).
  static final Set<String> _catalogResponsesIds = {};

  /// Clears process-wide Responses API routing ids learned from a previous
  /// provider's `/models` catalog.
  static void clearResponsesCache() => _catalogResponsesIds.clear();

  /// Replaces process-wide Responses API routing ids from a validated catalog
  /// generation so stale in-flight `/models` fetches cannot clobber it.
  static void setResponsesCache(Iterable<String> ids) {
    _catalogResponsesIds
      ..clear()
      ..addAll(ids);
  }

  /// OpenCode Go routes some models (muse-ember, grok, gpt-luna…) over the
  /// Responses API: on chat completions their reasoning arrives only as
  /// encrypted blobs, while `/responses` with a summary request returns
  /// readable reasoning text. Routing follows the catalog's
  /// `recommended_api` per model id, whatever preset carries it — a route
  /// reject falls back to chat completions in [_chatOnce].
  bool get _useResponses =>
      settings.responsesModels.contains(settings.model) ||
      _catalogResponsesIds.contains(settings.model);

  Uri _uri(String path) {
    var base = settings.baseUrl.trim();
    if (base.isEmpty) {
      throw LlmException('No provider base URL set. Open Settings.');
    }
    const suffix = '/chat/completions';
    if (base.endsWith(suffix)) {
      base = base.substring(0, base.length - suffix.length);
    }
    while (base.endsWith('/')) {
      base = base.substring(0, base.length - 1);
    }
    return Uri.parse('$base$path');
  }

  Map<String, String> _headers() {
    final key = settings.effectiveApiKey;
    return {
      'content-type': 'application/json',
      'user-agent': 'MobileAgent/1.0',
      if (key.isNotEmpty) 'authorization': 'Bearer $key',
      // OpenCode Go uses this to keep one conversation on one route.
      if (sessionId != null) 'x-opencode-session': sessionId!,
      'x-title': 'Mobile Agent',
      'http-referer': 'https://github.com/mobileagent',
    };
  }

  Future<AssistantTurn> chat({
    required List<Map<String, dynamic>> messages,
    required List<Map<String, dynamic>> tools,
    void Function(String delta)? onDelta,
    void Function(String delta)? onReasoning,
  }) async {
    var emitted = false;
    try {
      return await _chatOnce(messages, tools, (delta) {
        emitted = true;
        onDelta?.call(delta);
      }, onReasoning);
    } on LlmException catch (e) {
      // Free tiers answer 429 with a short retry-after. One quiet retry beats
      // making the user paste the same message again.
      final wait = e.retryAfter;
      if (e.status == 429 &&
          !emitted &&
          wait != null &&
          wait > 0 &&
          wait <= 45) {
        await Future<void>.delayed(Duration(seconds: wait));
        return _chatOnce(messages, tools, onDelta, onReasoning);
      }
      rethrow;
    }
  }

  Future<AssistantTurn> _chatOnce(
    List<Map<String, dynamic>> messages,
    List<Map<String, dynamic>> tools,
    void Function(String delta)? onDelta,
    void Function(String delta)? onReasoning, {
    bool withEffort = true,
    bool retryWithoutEffort = true,
  }) async {
    if (messages.isEmpty) throw LlmException('Nothing to send.');
    final maxTokens =
        settings.maxTokens ?? (kMaxTokens > 0 ? kMaxTokens : null);
    final effort = settings.effortFor(settings.model);
    if (_useResponses) {
      var emittedAny = false;
      try {
        return await _chatViaResponses(
          messages,
          tools,
          (delta) {
            emittedAny = true;
            onDelta?.call(delta);
          },
          (reasoning) {
            emittedAny = true;
            onReasoning?.call(reasoning);
          },
          withEffort: withEffort,
          effort: effort,
          maxTokens: maxTokens,
        );
      } on LlmException catch (e) {
        // A route-level reject (unknown endpoint/parameter shape) before
        // anything streamed falls through to chat completions below; a
        // mid-stream failure stays an error, never a duplicate answer.
        final routeRejected =
            e.status == 400 || e.status == 404 || e.status == 422;
        if (!routeRejected || emittedAny) rethrow;
      }
    }
    final body = <String, dynamic>{
      'model': settings.model,
      'messages': messages,
      if (tools.isNotEmpty) 'tools': tools,
      if (tools.isNotEmpty) 'tool_choice': 'auto',
      'stream': settings.stream,
      if (settings.stream) 'stream_options': {'include_usage': true},
      if (settings.temperature != null) 'temperature': settings.temperature,
      if (maxTokens != null) 'max_tokens': maxTokens,
      if (withEffort && effort != null && effort.isNotEmpty)
        'reasoning_effort': effort,
    };

    final http = HttpClient()..connectionTimeout = const Duration(seconds: 30);
    try {
      final request = await http.postUrl(_uri('/chat/completions'));
      _headers().forEach(request.headers.set);
      request.add(utf8.encode(jsonEncode(body)));
      final response =
          await request.close().timeout(const Duration(seconds: 90));

      if (response.statusCode < 200 || response.statusCode >= 300) {
        final text = await response.transform(utf8.decoder).join();
        if (response.statusCode == 400 &&
            retryWithoutEffort &&
            withEffort &&
            effort != null &&
            effort.isNotEmpty &&
            text.toLowerCase().contains('effort')) {
          // Not every provider knows reasoning_effort. One retry without it
          // beats failing the whole message.
          return _chatOnce(messages, tools, onDelta, onReasoning,
              withEffort: false, retryWithoutEffort: false);
        }
        final retryAfter =
            int.tryParse(response.headers.value('retry-after') ?? '');
        final wait = retryAfter == null || retryAfter <= 0
            ? ''
            : (retryAfter <= 45
                ? ' Retrying in ${retryAfter}s…'
                : ' Try again in ${retryAfter}s.');
        throw LlmException(
          _friendlyError(response.statusCode, text) + wait,
          status: response.statusCode,
          retryAfter: retryAfter,
        );
      }

      final mime = response.headers.contentType?.mimeType ?? '';
      if (settings.stream && mime.contains('event-stream')) {
        return await _readStream(response, onDelta, onReasoning);
      }
      final raw = await response
          .transform(utf8.decoder)
          .join()
          .timeout(const Duration(seconds: 120));
      return _parseWhole(raw);
    } on TimeoutException {
      throw LlmException(
          'The provider stopped responding. Try again, or turn streaming off in Settings.');
    } on SocketException catch (e) {
      throw LlmException(
          'Network error: ${e.message}. Check the base URL and your connection.');
    } on HandshakeException catch (e) {
      throw LlmException('TLS error: ${e.message}');
    } finally {
      http.close(force: false);
    }
  }

  Future<AssistantTurn> _readStream(
    HttpClientResponse response,
    void Function(String)? onDelta,
    void Function(String)? onReasoning,
  ) async {
    final acc = StreamAccumulator();
    final lines = response
        .transform(utf8.decoder)
        .transform(const LineSplitter())
        .timeout(
          const Duration(seconds: 120),
        );
    await for (final line in lines) {
      if (!line.startsWith('data:')) continue;
      final payload = line.substring(5).trim();
      if (payload.isEmpty) continue;
      if (payload == '[DONE]') break;
      Map<String, dynamic> chunk;
      try {
        chunk = Map<String, dynamic>.from(jsonDecode(payload) as Map);
      } catch (_) {
        continue;
      }
      final error = chunk['error'];
      if (error != null) throw LlmException(_errorText(error));
      final delta = acc.feed(chunk);
      final reasoning = acc.lastReasoningDelta;
      if (reasoning != null && reasoning.isNotEmpty) onReasoning?.call(reasoning);
      if (delta != null) onDelta?.call(delta);
    }
    final turn = acc.build();
    if (turn.text.isEmpty && turn.toolCalls.isEmpty) {
      throw LlmException(
          'The provider streamed an empty response. Try turning streaming off in Settings.');
    }
    return turn;
  }

  /// One turn over the OpenAI Responses API (`/responses`): the transport
  /// the Go gateway routes its Responses models over, and the only one that
  /// returns readable reasoning (summary text) for them.
  Future<AssistantTurn> _chatViaResponses(
    List<Map<String, dynamic>> messages,
    List<Map<String, dynamic>> tools,
    void Function(String)? onDelta,
    void Function(String)? onReasoning, {
    required bool withEffort,
    required String? effort,
    required int? maxTokens,
  }) async {
    var emitted = false;
    void emitDelta(String d) {
      emitted = true;
      onDelta?.call(d);
    }

    void emitReasoning(String r) {
      emitted = true;
      onReasoning?.call(r);
    }

    Future<AssistantTurn> attempt(bool includeReasoning) async {
      final body = _responsesRequestBody(
        messages,
        tools,
        effort: withEffort ? effort : null,
        maxTokens: maxTokens,
        includeReasoning: includeReasoning,
      );
      final http = HttpClient()..connectionTimeout = const Duration(seconds: 30);
      try {
        final request = await http.postUrl(_uri('/responses'));
        _headers().forEach(request.headers.set);
        request.add(utf8.encode(jsonEncode(body)));
        final response =
            await request.close().timeout(const Duration(seconds: 90));
        if (response.statusCode < 200 || response.statusCode >= 300) {
          final text = await response.transform(utf8.decoder).join();
          final retryAfter =
              int.tryParse(response.headers.value('retry-after') ?? '');
          throw LlmException(
            _friendlyError(response.statusCode, text),
            status: response.statusCode,
            retryAfter: retryAfter,
          );
        }
        final mime = response.headers.contentType?.mimeType ?? '';
        if (mime.contains('event-stream')) {
          return await _readResponsesStream(response, emitDelta, emitReasoning);
        }
        final raw = await response
            .transform(utf8.decoder)
            .join()
            .timeout(const Duration(seconds: 120));
        return _parseResponsesWhole(raw);
      } on TimeoutException {
        throw LlmException(
            'The provider stopped responding. Try again, or turn streaming off in Settings.');
      } on SocketException catch (e) {
        throw LlmException(
            'Network error: ${e.message}. Check the base URL and your connection.');
      } on HandshakeException catch (e) {
        throw LlmException('TLS error: ${e.message}');
      } finally {
        http.close(force: false);
      }
    }

    try {
      return await attempt(true);
    } on LlmException catch (e) {
      // A model/gateway that rejects the reasoning object gets one retry
      // without it: the summary text is lost, the turn is not.
      final mentionsReasoning = e.message.toLowerCase().contains('reasoning') ||
          e.message.toLowerCase().contains('effort');
      if (!emitted && e.status == 400 && mentionsReasoning) {
        return attempt(false);
      }
      rethrow;
    }
  }

  Future<AssistantTurn> _readResponsesStream(
    HttpClientResponse response,
    void Function(String)? onDelta,
    void Function(String)? onReasoning,
  ) async {
    final acc = ResponsesAccumulator();
    final lines = response
        .transform(utf8.decoder)
        .transform(const LineSplitter())
        .timeout(const Duration(seconds: 120));
    await for (final line in lines) {
      if (!line.startsWith('data:')) continue;
      final payload = line.substring(5).trim();
      if (payload.isEmpty || payload == '[DONE]') continue;
      Map<String, dynamic> chunk;
      try {
        chunk = Map<String, dynamic>.from(jsonDecode(payload) as Map);
      } catch (_) {
        continue;
      }
      final delta = acc.feed(chunk);
      final reasoning = acc.lastReasoningDelta;
      if (reasoning != null && reasoning.isNotEmpty) {
        onReasoning?.call(reasoning);
      }
      if (delta != null) onDelta?.call(delta);
    }
    final turn = acc.build();
    if (turn.text.isEmpty && turn.toolCalls.isEmpty) {
      throw LlmException(
          'The provider streamed an empty response. Try turning streaming off in Settings.');
    }
    return turn;
  }

  AssistantTurn _parseResponsesWhole(String raw) {
    Map<String, dynamic> json;
    try {
      json = Map<String, dynamic>.from(jsonDecode(raw) as Map);
    } catch (_) {
      throw LlmException(
          'Provider returned something that is not JSON: ${_snip(raw)}');
    }
    if (json['status'] == 'failed') {
      throw LlmException(_errorText(json['error']));
    }
    final error = json['error'];
    if (error != null) throw LlmException(_errorText(error));
    final reasoning = StringBuffer();
    final text = StringBuffer();
    final calls = <ToolCall>[];
    final output = json['output'];
    if (output is List) {
      for (final item in output) {
        if (item is! Map) continue;
        switch (item['type']) {
          case 'reasoning':
            // Summary parts carry the readable text; some gateways put
            // reasoning_text parts under `content` instead. Encrypted
            // reasoning (`encrypted_content`) is opaque by design — skip.
            for (final key in ['summary', 'content']) {
              final parts = item[key];
              if (parts is List) {
                for (final part in parts) {
                  if (part is Map && part['text'] is String) {
                    reasoning.write(part['text']);
                  }
                }
              }
            }
          case 'message':
            final content = item['content'];
            if (content is List) {
              for (final part in content) {
                if (part is Map && part['text'] is String) {
                  text.write(part['text']);
                }
              }
            }
          case 'function_call':
            calls.add(ToolCall(
              id: (item['call_id'] as String?) ?? 'call_${calls.length}',
              name: item['name'] as String? ?? '',
              arguments: item['arguments'] is String
                  ? item['arguments'] as String
                  : '{}',
            ));
        }
      }
    }
    return AssistantTurn(
      text: text.toString(),
      reasoning: reasoning.toString(),
      toolCalls: calls,
      finishReason: json['status'] == 'incomplete'
          ? 'length'
          : (calls.isNotEmpty ? 'tool_calls' : 'stop'),
      usage: _responsesUsage(json['usage']),
    );
  }

  /// Chat-wire messages/tools reshaped for `/responses`: system text folds
  /// into `instructions`, tool calls/results become typed input items,
  /// image parts become `input_image`.
  Map<String, dynamic> _responsesRequestBody(
    List<Map<String, dynamic>> messages,
    List<Map<String, dynamic>> tools, {
    required String? effort,
    required int? maxTokens,
    required bool includeReasoning,
  }) {
    String textOf(Object? content) {
      if (content is String) return content;
      if (content is List) {
        final buf = StringBuffer();
        for (final part in content) {
          if (part is Map && part['text'] is String) buf.write(part['text']);
        }
        return buf.toString();
      }
      return '';
    }

    final instructions = StringBuffer();
    final input = <Map<String, dynamic>>[];
    for (final m in messages) {
      final role = m['role'] as String? ?? 'user';
      if (role == 'system') {
        final text = textOf(m['content']).trim();
        if (text.isNotEmpty) {
          if (instructions.isNotEmpty) instructions.write('\n\n');
          instructions.write(text);
        }
      } else if (role == 'tool') {
        input.add({
          'type': 'function_call_output',
          'call_id': m['tool_call_id'] ?? '',
          'output': textOf(m['content']),
        });
      } else if (role == 'assistant') {
        final text = textOf(m['content']);
        if (text.isNotEmpty) {
          input.add({'role': 'assistant', 'content': text});
        }
        final calls = m['tool_calls'];
        if (calls is List) {
          for (final call in calls) {
            if (call is! Map) continue;
            final fn = call['function'] is Map ? call['function'] as Map : const {};
            input.add({
              'type': 'function_call',
              'call_id': call['id'] ?? '',
              'name': fn['name'] ?? '',
              'arguments': fn['arguments'] ?? '{}',
            });
          }
        }
      } else {
        final content = m['content'];
        if (content is List) {
          input.add({
            'role': 'user',
            'content': [
              for (final part in content)
                if (part is Map && part['type'] == 'image_url')
                  {
                    'type': 'input_image',
                    'image_url':
                        (part['image_url'] as Map?)?['url'] ?? '',
                  }
                else if (part is Map)
                  {'type': 'input_text', 'text': part['text'] ?? ''},
            ],
          });
        } else {
          input.add({'role': 'user', 'content': textOf(content)});
        }
      }
    }
    return {
      'model': settings.model,
      if (instructions.isNotEmpty) 'instructions': instructions.toString(),
      'input': input,
      if (tools.isNotEmpty)
        'tools': [
          for (final t in tools)
            {
              'type': 'function',
              'name': (t['function'] as Map?)?['name'] ?? '',
              'description': (t['function'] as Map?)?['description'] ?? '',
              'parameters': (t['function'] as Map?)?['parameters'] ??
                  {'type': 'object'},
            },
        ],
      if (tools.isNotEmpty) 'tool_choice': 'auto',
      // Always stream on this transport: the Go gateway only materializes
      // reasoning summary text in streamed responses (non-stream completes
      // with an empty summary + encrypted blob), whatever Settings say.
      'stream': true,
      if (settings.temperature != null) 'temperature': settings.temperature,
      if (maxTokens != null) 'max_output_tokens': maxTokens,
      // Stateless Responses, mirroring OpenCode's statelessResponses: this
      // exact pair is what makes the gateway stream readable reasoning
      // summaries when tools are attached (either alone suppresses them).
      'store': false,
      'include': ['reasoning.encrypted_content'],
      if (includeReasoning)
        'reasoning': {
          'effort': (effort != null && effort.isNotEmpty) ? effort : 'medium',
          'summary': 'auto',
        },
    };
  }

  AssistantTurn _parseWhole(String raw) {    Map<String, dynamic> json;
    try {
      json = Map<String, dynamic>.from(jsonDecode(raw) as Map);
    } catch (_) {
      throw LlmException(
          'Provider returned something that is not JSON: ${_snip(raw)}');
    }
    final error = json['error'];
    if (error != null) throw LlmException(_errorText(error));
    final choices = json['choices'];
    if (choices is! List || choices.isEmpty) {
      throw LlmException('Provider returned no choices: ${_snip(raw)}');
    }
    final choice = Map<String, dynamic>.from(choices.first as Map);
    final message =
        Map<String, dynamic>.from((choice['message'] as Map?) ?? const {});
    final content = message['content'];
    var text = '';
    if (content is String) {
      text = content;
    } else if (content is List) {
      for (final part in content) {
        if (part is Map && part['text'] is String) {
          text += part['text'] as String;
        }
      }
    }
    final calls = <ToolCall>[];
    final rawCalls = message['tool_calls'];
    if (rawCalls is List) {
      for (var i = 0; i < rawCalls.length; i++) {
        final call = Map<String, dynamic>.from(rawCalls[i] as Map);
        final fn =
            Map<String, dynamic>.from((call['function'] as Map?) ?? const {});
        calls.add(ToolCall(
          id: call['id'] as String? ?? 'call_$i',
          name: fn['name'] as String? ?? '',
          arguments: fn['arguments'] is String
              ? fn['arguments'] as String
              : jsonEncode(fn['arguments'] ?? {}),
          extraContent: copyJsonMap(call['extra_content']),
        ));
      }
    }
    return AssistantTurn(
      text: text,
      reasoning: _reasoningTextOf(message),
      toolCalls: calls,
      finishReason: choice['finish_reason'] as String?,
      usage: json['usage'] is Map
          ? Usage.fromJson(Map<String, dynamic>.from(json['usage'] as Map))
          : null,
    );
  }

  Future<List<String>> models() async {
    final detailed = await modelsDetailed();
    return [for (final model in detailed) model.id];
  }

  /// Same call, but keeps the price signal so the picker can mark free models.
  Future<List<ModelInfo>> modelsDetailed({bool cacheResponses = true}) async {
    final http = HttpClient()..connectionTimeout = const Duration(seconds: 20);
    try {
      final request = await http.getUrl(_uri('/models'));
      _headers().forEach(request.headers.set);
      final response = await request.close();
      final body = await response.transform(utf8.decoder).join();
      if (response.statusCode < 200 || response.statusCode >= 300) {
        throw LlmException(_friendlyError(response.statusCode, body),
            status: response.statusCode);
      }
      final json = Map<String, dynamic>.from(jsonDecode(body) as Map);
      final data = json['data'];
      if (data is! List) {
        throw LlmException('Unexpected /models response: ${_snip(body)}');
      }
      final models = <ModelInfo>[];
      final isGeminiEndpoint = settings.provider == 'gemini' ||
          settings.baseUrl.contains('generativelanguage.googleapis.com');
      for (final item in data) {
        if (item is! Map) continue;
        final rawId = item['id'];
        if (rawId is! String || rawId.trim().isEmpty) continue;
        final id = isGeminiEndpoint && rawId.startsWith('models/')
            ? rawId.substring('models/'.length)
            : rawId;
        final name = item['name'];
        final capabilities =
            item['capabilities'] is Map ? item['capabilities'] as Map : const {};
        final reasoning = capabilities['reasoning'] is Map
            ? capabilities['reasoning'] as Map
            : const {};
        final efforts = <String>[
          if (reasoning['effort'] is List)
            for (final value in reasoning['effort'] as List)
              if (value is String && value.trim().isNotEmpty) value.trim(),
        ];
        final modalities =
            item['modalities'] is Map ? item['modalities'] as Map : const {};
        final inputs =
            modalities['input'] is List ? modalities['input'] as List : const [];
        final rawKind = item['type'] is String
            ? (item['type'] as String).toLowerCase()
            : null;
        final kind = rawKind ??
            (isGeminiEndpoint ? _inferGoogleModelKind(id) : 'chat');
        final vision = inputs.isNotEmpty
            ? inputs.any((value) => value.toString().startsWith('image/'))
            : (isGeminiEndpoint &&
                kind == 'chat' &&
                id.toLowerCase().contains('gemini'));
        models.add(ModelInfo(
          id: id,
          name: name is String && name.trim().isNotEmpty ? name.trim() : null,
          free: _isFreeModel(item, id),
          efforts: efforts,
          tools: !(capabilities['tools'] is Map &&
              (capabilities['tools'] as Map)['supported'] == false),
          vision: vision,
          kind: kind,
          training: item['go'] is Map && (item['go'] as Map)['training'] == true,
          responses: item['recommended_api'] == 'responses',
        ));
      }
      models.sort((a, b) => a.id.compareTo(b.id));
      if (cacheResponses) {
        setResponsesCache([for (final m in models) if (m.responses) m.id]);
      }
      return models;
    } finally {
      http.close(force: false);
    }
  }

  /// Google's OpenAI-compat `/models` omits `type` and lists everything from
  /// Gemma (no tool calling) to embeddings, image/video/audio generators and
  /// numbered snapshots. Keep only tool-capable Gemini chat models in the
  /// picker.
  String _inferGoogleModelKind(String id) {
    final lower = id.toLowerCase();
    if (lower.contains('embedding') || lower.contains('gecko')) {
      return 'embedding';
    }
    if (!lower.startsWith('gemini-')) return 'other';
    const nonAgent = <String>[
      'tts',
      'audio',
      'image',
      'live',
      'robotics',
      'computer-use',
      'transcribe',
      'decision',
    ];
    for (final token in nonAgent) {
      if (lower.contains(token)) return 'other';
    }
    if (RegExp(r'-\d{3}$').hasMatch(lower)) return 'other';
    return 'chat';
  }

  /// Providers disagree on how to say "zero cost": OpenRouter sends pricing
  /// strings, OpenCode sends nested cost objects, some just put "free" in the id.
  bool _isFreeModel(Map item, String id) {
    final lower = id.toLowerCase();
    if (lower.contains('free') || lower.endsWith(':free')) return true;

    final pricing = item['pricing'];
    if (pricing is Map) {
      final prompt = pricing['prompt'];
      final completion = pricing['completion'];
      if (_isZero(prompt) && _isZero(completion)) return true;
    }

    final cost = item['cost'];
    if (cost is Map) {
      final text = cost['text'];
      if (text is Map) {
        final input = text['input'];
        final output = text['output'];
        final inPrice = input is Map ? input['price'] : input;
        final outPrice = output is Map ? output['price'] : output;
        if (_isZero(inPrice) && _isZero(outPrice)) return true;
      }
    }

    final tags = item['tags'];
    if (tags is List &&
        tags.any((tag) => tag.toString().toLowerCase() == 'free')) {
      return true;
    }
    return false;
  }

  bool _isZero(Object? value) {
    if (value == null) return false;
    if (value is num) return value == 0;
    final parsed = double.tryParse(value.toString());
    return parsed != null && parsed == 0;
  }

  String _friendlyError(int status, String body) {
    final detail = _snip(body);
    switch (status) {
      case 401:
        return '401 — the API key was rejected. Check the key in Settings or secrets.dart. $detail';
      case 402:
        return '402 — the provider wants payment for this model. Go covers Go models; Console '
            'paid models need Console credits. $detail';
      case 403:
        return '403 — this key is not allowed to use this model. $detail';
      case 404:
        return '404 — wrong base URL or model name. $detail';
      case 429:
        return '429 — rate limited or out of credits. $detail';
      default:
        return 'HTTP $status — $detail';
    }
  }

}
