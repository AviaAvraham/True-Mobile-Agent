// Dart - lib/core/models.dart - chat, tools, threads
import 'dart:convert';

enum Role {
  system,
  user,
  assistant,
  tool;

  static Role fromWire(String value) =>
      Role.values.firstWhere((r) => r.name == value, orElse: () => Role.user);
}

/// An image handed to the model, already base64 and already small enough.
class Attachment {
  const Attachment(
      {required this.base64, this.mime = 'image/jpeg', this.label});

  final String base64;
  final String mime;
  final String? label;

  String get dataUrl => 'data:$mime;base64,$base64';

  Map<String, dynamic> toJson() => {
        'base64': base64,
        'mime': mime,
        if (label != null) 'label': label,
      };

  factory Attachment.fromJson(Map<String, dynamic> json) => Attachment(
        base64: json['base64'] as String? ?? '',
        mime: json['mime'] as String? ?? 'image/jpeg',
        label: json['label'] as String?,
      );
}

class Usage {
  const Usage({
    this.prompt = 0,
    this.completion = 0,
    this.cached = 0,
    this.reasoning = 0,
    this.listCost = 0,
    this.allowance = 0,
  });

  final int prompt;
  final int completion;

  /// Prompt tokens the provider served from its prompt cache
  /// (`prompt_tokens_details.cached_tokens`). Cache reads are billed at
  /// a fraction of list price, so this is what makes repeats cheap.
  final int cached;

  /// Reasoning tokens inside `completion_tokens_details.reasoning_tokens`.
  final int reasoning;

  /// What the request cost at list price (`opencode.list_cost`).
  final double listCost;

  /// Credit the request still had left (`opencode.allowance`).
  final double allowance;

  int get total => prompt + completion;

  /// Whole-percent share of the prompt the cache served.
  int get cachePercent => cachePercentOf(cached, prompt);

  factory Usage.fromJson(Map<String, dynamic> json) {
    final promptDetails = json['prompt_tokens_details'];
    final completionDetails = json['completion_tokens_details'];
    final opencode = json['opencode'];
    return Usage(
      prompt:
          ((json['prompt_tokens'] ?? json['prompt']) as num?)?.toInt() ?? 0,
      completion: ((json['completion_tokens'] ?? json['completion']) as num?)
              ?.toInt() ??
          0,
      cached: promptDetails is Map && promptDetails['cached_tokens'] is num
          ? (promptDetails['cached_tokens'] as num).toInt()
          : (json['cached'] as num?)?.toInt() ?? 0,
      reasoning: completionDetails is Map &&
              completionDetails['reasoning_tokens'] is num
          ? (completionDetails['reasoning_tokens'] as num).toInt()
          : (json['reasoning'] as num?)?.toInt() ?? 0,
      listCost: opencode is Map && opencode['list_cost'] is num
          ? (opencode['list_cost'] as num).toDouble()
          : (json['listCost'] as num?)?.toDouble() ?? 0,
      allowance: opencode is Map && opencode['allowance'] is num
          ? (opencode['allowance'] as num).toDouble()
          : (json['allowance'] as num?)?.toDouble() ?? 0,
    );
  }

  Map<String, dynamic> toJson() => {
        'prompt': prompt,
        'completion': completion,
        if (cached > 0) 'cached': cached,
        if (reasoning > 0) 'reasoning': reasoning,
        if (listCost > 0) 'listCost': listCost,
        if (allowance > 0) 'allowance': allowance,
      };
}

/// Whole-percent cache hit share of a [prompt]-token request: 0 when
/// nothing was cached or the prompt is empty, capped at 100 for
/// providers that report more cached tokens than prompt tokens.
int cachePercentOf(int cached, int prompt) {
  if (prompt <= 0 || cached <= 0) return 0;
  final percent = (cached * 100 / prompt).round();
  return percent > 100 ? 100 : percent;
}

/// Deep-copies a JSON-like [Map] into a typed `Map<String, dynamic>`, returning
/// null when [raw] is null, not a map, or empty.
Map<String, dynamic>? copyJsonMap(Object? raw) {
  if (raw is! Map || raw.isEmpty) return null;
  final out = <String, dynamic>{};
  raw.forEach((key, value) {
    out[key.toString()] = _copyJsonValue(value);
  });
  return out;
}

Object? _copyJsonValue(Object? value) {
  if (value is Map) {
    final out = <String, dynamic>{};
    value.forEach((k, v) => out[k.toString()] = _copyJsonValue(v));
    return out;
  }
  if (value is List) {
    return [for (final item in value) _copyJsonValue(item)];
  }
  return value;
}

class ToolCall {
  const ToolCall({
    required this.id,
    required this.name,
    required this.arguments,
    this.extraContent,
  });

  final String id;
  final String name;
  final String arguments;

  /// Provider-specific opaque metadata attached to a tool call (for example
  /// Gemini's `extra_content.google.thought_signature`), preserved and echoed
  /// back verbatim on subsequent turns.
  final Map<String, dynamic>? extraContent;

  factory ToolCall.fromJson(Map<String, dynamic> json) => ToolCall(
        id: json['id'] as String? ?? '',
        name: json['name'] as String? ?? '',
        arguments: json['arguments'] as String? ?? '{}',
        extraContent:
            copyJsonMap(json['extraContent'] ?? json['extra_content']),
      );

  Map<String, dynamic> toJson() => {
        'id': id,
        'name': name,
        'arguments': arguments,
        if (extraContent != null && extraContent!.isNotEmpty)
          'extraContent': extraContent,
      };
}

class ChatMessage {
  ChatMessage({
    required this.id,
    required this.role,
    this.text = '',
    this.reasoning = '',
    this.images = const [],
    this.toolCalls = const [],
    this.toolCallId,
    this.toolName,
    this.toolArgs,
    this.toolJobId,
    this.isError = false,
    this.usage,
    this.streaming = false,
    this.edited = false,
    DateTime? createdAt,
  }) : createdAt = createdAt ?? DateTime.now();

  final String id;
  final Role role;
  final String text;
  final String reasoning;
  final List<Attachment> images;
  final List<ToolCall> toolCalls;
  final String? toolCallId;
  final String? toolName;
  final String? toolArgs;

  /// Native job id for a streamed run_command row, set when Termux accepts
  /// the command. It is what the row's "Move to background" action targets;
  /// null for every other tool.
  final int? toolJobId;

  final bool isError;
  final Usage? usage;
  final bool streaming;
  final bool edited;
  final DateTime createdAt;

  ChatMessage copyWith({
    String? text,
    String? reasoning,
    List<Attachment>? images,
    List<ToolCall>? toolCalls,
    bool? isError,
    Usage? usage,
    bool? streaming,
    bool? edited,
    String? toolName,
    String? toolArgs,
    int? toolJobId,
  }) =>
      ChatMessage(
        id: id,
        role: role,
        text: text ?? this.text,
        reasoning: reasoning ?? this.reasoning,
        images: images ?? this.images,
        toolCalls: toolCalls ?? this.toolCalls,
        toolCallId: toolCallId,
        toolName: toolName ?? this.toolName,
        toolArgs: toolArgs ?? this.toolArgs,
        toolJobId: toolJobId ?? this.toolJobId,
        isError: isError ?? this.isError,
        usage: usage ?? this.usage,
        streaming: streaming ?? this.streaming,
        edited: edited ?? this.edited,
        createdAt: createdAt,
      );

  /// OpenAI-compatible wire shape.
  Map<String, dynamic> toWire() {
    switch (role) {
      case Role.tool:
        return {
          'role': 'tool',
          'tool_call_id': toolCallId ?? '',
          'content': text.isEmpty ? '(empty)' : text,
        };
      case Role.assistant:
        return {
          'role': 'assistant',
          'content': text.isEmpty ? null : text,
          if (toolCalls.isNotEmpty)
            'tool_calls': [
              for (final call in toolCalls)
                {
                  'id': call.id,
                  'type': 'function',
                  'function': {
                    'name': call.name,
                    'arguments':
                        call.arguments.trim().isEmpty ? '{}' : call.arguments,
                  },
                  if (call.extraContent != null &&
                      call.extraContent!.isNotEmpty)
                    'extra_content': call.extraContent,
                },
            ],
        };
      case Role.system:
      case Role.user:
        if (images.isEmpty) return {'role': role.name, 'content': text};
        return {
          'role': role.name,
          'content': [
            if (text.trim().isNotEmpty) {'type': 'text', 'text': text},
            for (final image in images)
              {
                'type': 'image_url',
                'image_url': {'url': image.dataUrl},
              },
          ],
        };
    }
  }

  Map<String, dynamic> toJson() => {
        'id': id,
        'role': role.name,
        'text': text,
        if (reasoning.isNotEmpty) 'reasoning': reasoning,
        'createdAt': createdAt.millisecondsSinceEpoch,
        if (images.isNotEmpty) 'images': [for (final i in images) i.toJson()],
        if (toolCalls.isNotEmpty)
          'toolCalls': [for (final c in toolCalls) c.toJson()],
        if (toolCallId != null) 'toolCallId': toolCallId,
        if (toolName != null) 'toolName': toolName,
        if (toolArgs != null) 'toolArgs': toolArgs,
        if (toolJobId != null) 'toolJobId': toolJobId,
        if (isError) 'isError': true,
        if (edited) 'edited': true,
        if (usage != null) 'usage': usage!.toJson(),
      };

  factory ChatMessage.fromJson(Map<String, dynamic> json) => ChatMessage(
        id: json['id'] as String? ??
            DateTime.now().microsecondsSinceEpoch.toString(),
        role: Role.fromWire(json['role'] as String? ?? 'user'),
        text: json['text'] as String? ?? '',
        reasoning: json['reasoning'] as String? ?? '',
        images: [
          for (final i in (json['images'] as List? ?? const []))
            Attachment.fromJson(Map<String, dynamic>.from(i as Map)),
        ],
        toolCalls: [
          for (final c in (json['toolCalls'] as List? ?? const []))
            ToolCall.fromJson(Map<String, dynamic>.from(c as Map)),
        ],
        toolCallId: json['toolCallId'] as String?,
        toolName: json['toolName'] as String?,
        toolArgs: json['toolArgs'] as String?,
        toolJobId: (json['toolJobId'] as num?)?.toInt(),
        isError: json['isError'] as bool? ?? false,
        edited: json['edited'] as bool? ?? false,
        usage: json['usage'] == null
            ? null
            : Usage.fromJson(Map<String, dynamic>.from(json['usage'] as Map)),
        createdAt: DateTime.fromMillisecondsSinceEpoch(
          json['createdAt'] as int? ?? DateTime.now().millisecondsSinceEpoch,
        ),
      );
}

/// Marker a tool row shows while its command is in flight. A streamed
/// command's output tail follows on the next lines.
const runningRowText = 'running…';

/// Same, after the user moved the command to the background.
const backgroundedRowText = 'running in background…';

/// True while [text] is a live row marker (either flavour, with or without a
/// streamed tail). First-line comparison, so ordinary tool output that merely
/// mentions running is never mistaken for the marker.
bool isRunningText(String text) {
  final first = text.split('\n').first.trim();
  return first == runningRowText || first == backgroundedRowText;
}

/// True only for the moved-to-background flavour of a live row.
bool isBackgroundedText(String text) =>
    text.split('\n').first.trim() == backgroundedRowText;

/// Visible preview of a live streamed command: the tail with its marker line
/// stripped, trailing blank lines dropped, the newest [maxLines] kept.
/// Empty when nothing has been output yet. Display-side only — the sentinel
/// text itself is never rewritten (running detection, history filtering and
/// stop logic all depend on it), and only a first-line marker is stripped:
/// ordinary output that merely mentions running is kept verbatim.
List<String> commandPreviewLines(String text, [int maxLines = 3]) {
  var lines = text.split('\n');
  final first = lines.first.trim();
  if (first == runningRowText || first == backgroundedRowText) {
    lines = lines.sublist(1);
  }
  while (lines.isNotEmpty && lines.last.trim().isEmpty) {
    lines.removeLast();
  }
  if (lines.length > maxLines) {
    lines = lines.sublist(lines.length - maxLines);
  }
  return lines;
}

/// The short label a run_command call carried in its arguments, or null when
/// the row predates titles (or the args are not parseable). Pure: the UI uses
/// it for the live preview header and the row heading.
String? commandTitleFromArgs(String? args) {
  if (args == null || args.trim().isEmpty) return null;
  try {
    final decoded = jsonDecode(args);
    if (decoded is Map) {
      final title = decoded['title'];
      if (title is String && title.trim().isNotEmpty) {
        return title.trim();
      }
    }
  } catch (_) {}
  return null;
}

/// Elapsed label for a live row: `12s`, `1m05s`, `2h07m`.
String formatElapsed(DateTime from, [DateTime? now]) {
  var seconds = (now ?? DateTime.now()).difference(from).inSeconds;
  if (seconds < 0) seconds = 0;
  if (seconds < 60) return '${seconds}s';
  final minutes = seconds ~/ 60;
  if (minutes < 60) {
    return '${minutes}m${(seconds % 60).toString().padLeft(2, '0')}s';
  }
  return '${minutes ~/ 60}h${(minutes % 60).toString().padLeft(2, '0')}m';
}

/// A running streamed command can be moved to the background after this long.
const backgroundOfferAfter = Duration(seconds: 10);

/// Whether [message]'s row should show its "Move to background" action at
/// [now]: a live streamed command (native job bound), at least
/// [backgroundOfferAfter] old, and not already moved.
bool canMoveToBackground(ChatMessage message, DateTime now) {
  if (message.toolJobId == null) return false;
  if (!isRunningText(message.text) || isBackgroundedText(message.text)) {
    return false;
  }
  return now.difference(message.createdAt) >= backgroundOfferAfter;
}

/// One entry from a provider's /models list, with the only fact that matters
/// for a free trial: does it cost anything.
class ModelInfo {
  const ModelInfo({
    required this.id,
    this.name,
    this.free = false,
    this.note,
    this.efforts = const [],
    this.tools = true,
    this.vision = false,
    this.kind = 'chat',
    this.training = false,
    this.responses = false,
  });

  final String id;
  final String? name;
  final bool free;
  final String? note;

  /// Reasoning efforts the model itself accepts, in its own order. Empty means
  /// the model does not expose an effort control.
  final List<String> efforts;
  final bool tools;
  final bool vision;

  /// Provider "type": chat, decision or embedding. Only chat can answer a
  /// completion, so only chat belongs in the picker.
  final String kind;

  /// The provider trains on requests to this model. Workspaces that have not
  /// opted in get a 400, so the picker warns instead of hiding the row.
  final bool training;

  /// The provider's recommended API for this model is the OpenAI Responses
  /// API (`recommended_api == 'responses'`, e.g. muse-ember on OpenCode Go).
  /// Responses models encrypt their reasoning on the chat endpoint; over
  /// `/responses` the reasoning summary arrives as readable text.
  final bool responses;

  bool get reasoning => efforts.isNotEmpty;
  bool get chat => kind == 'chat' && tools;

  String get label => (name == null || name!.isEmpty) ? id : name!;

  @override
  String toString() => id;
}

/// Pretty display name for a saved model id: the provider's own name for the
/// model, or the id itself when the catalog has no entry (custom ids). Every
/// user-facing label goes through this; lookups keep using the raw id.
String modelDisplayName(List<ModelInfo> catalog, String id) {
  for (final model in catalog) {
    if (model.id == id) return model.label;
  }
  return id;
}

class AssistantTurn {
  const AssistantTurn({
    required this.text,
    required this.toolCalls,
    this.reasoning = '',
    this.finishReason,
    this.usage,
  });

  final String text;
  final String reasoning;
  final List<ToolCall> toolCalls;
  final String? finishReason;
  final Usage? usage;
}

class ThreadMeta {
  const ThreadMeta(
      {required this.id,
      required this.title,
      required this.updatedAt,
      required this.count});

  final String id;
  final String title;
  final DateTime updatedAt;
  final int count;
}

class ChatThread {
  ChatThread(
      {required this.id,
      this.title = 'New chat',
      List<ChatMessage>? messages,
      DateTime? updatedAt})
      : messages = messages ?? [],
        updatedAt = updatedAt ?? DateTime.now();

  final String id;
  String title;
  final List<ChatMessage> messages;
  DateTime updatedAt;

  Map<String, dynamic> toJson() => {
        'id': id,
        'title': title,
        'updatedAt': updatedAt.millisecondsSinceEpoch,
        'messages': [for (final m in messages) m.toJson()],
      };

  factory ChatThread.fromJson(Map<String, dynamic> json) => ChatThread(
        id: json['id'] as String,
        title: json['title'] as String? ?? 'New chat',
        updatedAt:
            DateTime.fromMillisecondsSinceEpoch(json['updatedAt'] as int? ?? 0),
        messages: [
          for (final m in (json['messages'] as List? ?? const []))
            ChatMessage.fromJson(Map<String, dynamic>.from(m as Map)),
        ],
      );

  String toJsonString() => jsonEncode(toJson());
}
