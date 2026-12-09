// Dart - lib/ui/widgets.dart - shared visual pieces
import 'dart:convert';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_markdown/flutter_markdown.dart';

import '../core/models.dart';
import 'theme.dart';

class MarkdownView extends StatelessWidget {
  const MarkdownView(this.text, {super.key, this.color = kText});

  final String text;
  final Color color;

  @override
  Widget build(BuildContext context) {
    return MarkdownBody(
      data: text,
      selectable: true,
      styleSheet: MarkdownStyleSheet.fromTheme(Theme.of(context)).copyWith(
        p: TextStyle(color: color, fontSize: 15.5, height: 1.45),
        strong: TextStyle(color: color, fontWeight: FontWeight.w700),
        em: TextStyle(color: color, fontStyle: FontStyle.italic),
        h1: TextStyle(
            color: color,
            fontSize: 20,
            fontWeight: FontWeight.w700,
            height: 1.3),
        h2: TextStyle(
            color: color,
            fontSize: 17.5,
            fontWeight: FontWeight.w700,
            height: 1.3),
        h3: TextStyle(
            color: color,
            fontSize: 16,
            fontWeight: FontWeight.w600,
            height: 1.3),
        listBullet: TextStyle(color: color, fontSize: 15.5, height: 1.45),
        listIndent: 18,
        blockSpacing: 8,
        code: TextStyle(
          fontFamily: 'monospace',
          fontSize: 13,
          color: kAccent,
          backgroundColor: kPanelHi,
        ),
        codeblockPadding: EdgeInsets.all(12),
        codeblockDecoration: BoxDecoration(
          color: kPanelHi,
          borderRadius: BorderRadius.circular(10),
          border: Border.all(color: kLine),
        ),
        blockquoteDecoration: BoxDecoration(
          border: Border(left: BorderSide(color: kAccent, width: 2)),
        ),
        blockquotePadding: EdgeInsets.only(left: 10),
        a: TextStyle(color: kAccent, decoration: TextDecoration.underline),
        horizontalRuleDecoration: BoxDecoration(
          border: Border(top: BorderSide(color: kLine)),
        ),
      ),
    );
  }
}

/// Expanded/collapsed choice the user made by tapping a turn header, keyed
/// by group id so it survives rebuilds, list reshuffles and remounts. A
/// missing entry means "auto": open while the turn is live and no answer
/// text has arrived, collapsed afterwards until tapped.
final Map<String, bool> _turnPanelForced = {};

/// What one row of the turn-summary panel represents.
enum TurnActivityKind { tool, command, thought }

/// One row of the turn-summary panel: a tool call, a shell command or a
/// reasoning block. Failed calls keep their row and say so.
class TurnActivity {
  const TurnActivity({
    required this.kind,
    required this.message,
    this.command,
  });

  final TurnActivityKind kind;

  /// The tool message for a call; the assistant message that owns the
  /// reasoning for a thought.
  final ChatMessage message;

  /// Parsed command line for shell executions, when the arguments carry it.
  final String? command;

  bool get failed => message.isError;

  bool get running => switch (kind) {
        TurnActivityKind.thought => message.streaming,
        _ => message.text == 'running…',
      };

  String get kindLabel => switch (kind) {
        TurnActivityKind.tool => 'Tool',
        TurnActivityKind.command => 'Command',
        TurnActivityKind.thought => 'Thought',
      };

  IconData get icon => switch (kind) {
        // No brain glyph exists in Material; psychology is the closest.
        TurnActivityKind.tool => Icons.build_outlined,
        TurnActivityKind.command => Icons.terminal,
        TurnActivityKind.thought => Icons.psychology_outlined,
      };

  /// One-line preview of the call, pre-truncated at a fixed character
  /// budget so the ellipsis column lines up across rows; the text clips
  /// in pixels as well on narrow screens.
  String get preview => _budget(_previewText);

  String get _previewText {
    switch (kind) {
      case TurnActivityKind.command:
        if (command != null && command!.isNotEmpty) return command!;
        return _oneLine(message.toolArgs ?? '');
      case TurnActivityKind.tool:
        final args = _oneLine(message.toolArgs ?? '');
        final clean = args.isEmpty || args == '{}' ? '' : ' $args';
        return '${message.toolName ?? 'tool'}$clean';
      case TurnActivityKind.thought:
        return _oneLine(message.reasoning.split('\n').first);
    }
  }
}

String _budget(String text, [int limit = 64]) {
  final line = text.trim();
  if (line.length <= limit) return line;
  return '${line.substring(0, limit)}…';
}

String _oneLine(String text) => text.replaceAll(RegExp(r'\s+'), ' ').trim();

String? _commandFromArgs(String? args) {
  if (args == null || args.trim().isEmpty) return null;
  try {
    final decoded = jsonDecode(args);
    if (decoded is Map) {
      final command = decoded['command'];
      if (command is String && command.trim().isNotEmpty) {
        return command.trim();
      }
    }
  } catch (_) {}
  return null;
}

/// One assistant turn: every assistant and tool message between two user
/// messages, in transcript order.
class TurnGroup {
  const TurnGroup({required this.id, required this.messages});

  /// Id of the turn's first message; stable while the turn grows.
  final String id;
  final List<ChatMessage> messages;
}

/// A chat-list entry: one user bubble, or one whole agent turn.
class TranscriptEntry {
  const TranscriptEntry._(this.userMessage, this.turn);
  factory TranscriptEntry.user(ChatMessage message) =>
      TranscriptEntry._(message, null);
  factory TranscriptEntry.turn(TurnGroup group) => TranscriptEntry._(null, group);

  final ChatMessage? userMessage;
  final TurnGroup? turn;
}

/// Splits a transcript into user bubbles and per-turn groups. System
/// messages render nowhere and are dropped.
List<TranscriptEntry> splitTranscript(List<ChatMessage> messages) {
  final entries = <TranscriptEntry>[];
  var group = <ChatMessage>[];
  void closeGroup() {
    if (group.isEmpty) return;
    entries.add(TranscriptEntry.turn(
      TurnGroup(id: group.first.id, messages: List.of(group)),
    ));
    group = <ChatMessage>[];
  }

  for (final message in messages) {
    switch (message.role) {
      case Role.user:
        closeGroup();
        entries.add(TranscriptEntry.user(message));
      case Role.system:
        break;
      case Role.assistant:
      case Role.tool:
        group.add(message);
    }
  }
  closeGroup();
  return entries;
}

/// Panel rows for one turn, in transcript order: one per tool call, one
/// per assistant message that carried reasoning.
List<TurnActivity> turnActivities(TurnGroup group) {
  final activities = <TurnActivity>[];
  for (final message in group.messages) {
    if (message.role == Role.tool) {
      final isCommand = message.toolName == 'run_command';
      activities.add(TurnActivity(
        kind: isCommand ? TurnActivityKind.command : TurnActivityKind.tool,
        message: message,
        command: isCommand ? _commandFromArgs(message.toolArgs) : null,
      ));
    } else if (message.reasoning.trim().isNotEmpty) {
      activities.add(
          TurnActivity(kind: TurnActivityKind.thought, message: message));
    }
  }
  return activities;
}

List<String> _countParts(int tools, int commands, int thoughts) => <String>[
      if (tools > 0) _count(tools, 'tool', 'tools'),
      if (commands > 0) _count(commands, 'command', 'commands'),
      if (thoughts > 0) _count(thoughts, 'thought', 'thoughts'),
    ];

String _count(int n, String one, String many) =>
    n == 1 ? '1 $one' : '$n $many';

/// Compact token count: `999`, `4.2k`, `1.3M`.
String formatTokens(int count) {
  if (count < 1000) return count < 0 ? '0' : '$count';
  if (count < 1000000) return '${_compactNumber(count / 1000)}k';
  return '${_compactNumber(count / 1000000)}M';
}

/// One decimal at most, and never a trailing `.0`: `4.2`, `12`, `1.3`.
String _compactNumber(double value) {
  final rounded = (value * 10).round() / 10;
  return rounded == rounded.roundToDouble()
      ? rounded.round().toString()
      : rounded.toStringAsFixed(1);
}

/// The summary header for a turn: `Used 12 tools, 8 commands, 2 thoughts`.
/// Zero categories are dropped, singulars are correct, and a failed call
/// appends `· 1 failed` so collapsing never hides a failure. While the
/// turn is live the prefix reads `Running · …` instead. Token counts are
/// deliberately not shown here (they live at the bottom of the reply) —
/// the parameters remain for callers/tests that format them elsewhere.
String turnHeaderLine({
  int tools = 0,
  int commands = 0,
  int thoughts = 0,
  int failed = 0,
  bool running = false,
  int? tokensIn,
  int? tokensOut,
  int? tokensCached,
}) {
  final parts = _countParts(tools, commands, thoughts);
  if (parts.isEmpty) return '';
  final counts = parts.join(', ');
  final failedPart = failed > 0 ? ' · $failed failed' : '';
  final tokenPart = tokensIn == null || tokensOut == null
      ? ''
      : ' · ${formatTokens(tokensIn)} in'
          '${tokensCached != null && tokensCached > 0 ? ' (${formatTokens(tokensCached)} cached)' : ''}'
          ' / ${formatTokens(tokensOut)} out';
  return running
      ? 'Running · $counts$failedPart$tokenPart'
      : 'Used $counts$failedPart$tokenPart';
}

/// The expanded output of one tool call: the single renderer every detail
/// view reuses. A running call shows its arguments only; a finished one
/// shows arguments plus the full output, capped at [maxHeight] (about 40%
/// of the screen by default) with the overflow scrolling inside.
class ToolOutputBlock extends StatelessWidget {
  const ToolOutputBlock({
    super.key,
    required this.message,
    this.text,
    this.args,
    this.maxHeight,
  });

  final ChatMessage message;

  /// Overrides [ChatMessage.text] (thoughts show their reasoning).
  final String? text;

  /// Overrides [ChatMessage.toolArgs]; empty hides the args line.
  final String? args;

  final double? maxHeight;

  @override
  Widget build(BuildContext context) {
    final output = text ?? message.text;
    final argLine = args ?? message.toolArgs;
    final running = output == 'running…';
    final showArgs = argLine != null && argLine.isNotEmpty && argLine != '{}';
    final cap = maxHeight ?? MediaQuery.sizeOf(context).height * 0.4;
    return Container(
      margin: const EdgeInsets.only(top: 2, bottom: 6),
      padding: const EdgeInsets.all(10),
      width: double.infinity,
      decoration: BoxDecoration(
        color: kInk,
        borderRadius: BorderRadius.circular(10),
        border: Border.all(color: kLine),
      ),
      child: ConstrainedBox(
        constraints: BoxConstraints(maxHeight: cap),
        child: SingleChildScrollView(
          child: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              if (showArgs)
                Text(
                  'args  $argLine',
                  style: kMono.copyWith(color: kDim, fontSize: 11),
                ),
              if (showArgs) SizedBox(height: 8),
              if (!running)
                Text(
                  output,
                  style: kMono.copyWith(
                    color: message.isError ? kDanger : kText,
                    fontSize: 11.5,
                  ),
                ),
            ],
          ),
        ),
      ),
    );
  }
}

/// One collapsible summary per assistant turn: every tool call, shell
/// command and reasoning block between two user messages behind a single
/// header line, with the answer rendered underneath as before.
class TurnSummary extends StatefulWidget {
  const TurnSummary({super.key, required this.group, this.showUsage = false});

  final TurnGroup group;

  /// Token usage line under the answer, as in [MessageView].
  final bool showUsage;

  @override
  State<TurnSummary> createState() => _TurnSummaryState();
}

class _TurnSummaryState extends State<TurnSummary> {
  /// Panel rows whose detail block is open, by activity index.
  final Set<int> _openRows = {};

  bool get _live => widget.group.messages.any((message) =>
      message.streaming ||
      (message.role == Role.tool && message.text == 'running…'));

  /// The first answer token collapses the panel for the rest of the turn.
  bool get _answerStarted => widget.group.messages.any((message) =>
      message.role == Role.assistant && message.text.trim().isNotEmpty);

  bool get _expanded =>
      _turnPanelForced[widget.group.id] ?? (_live && !_answerStarted);

  void _togglePanel() =>
      setState(() => _turnPanelForced[widget.group.id] = !_expanded);

  void _toggleRow(int index) => setState(() {
        if (!_openRows.remove(index)) _openRows.add(index);
      });

  @override
  Widget build(BuildContext context) {
    final activities = turnActivities(widget.group);
    var tools = 0, commands = 0, thoughts = 0, failed = 0;
    for (final activity in activities) {
      switch (activity.kind) {
        case TurnActivityKind.tool:
          tools++;
        case TurnActivityKind.command:
          commands++;
        case TurnActivityKind.thought:
          thoughts++;
      }
      if (activity.failed) failed++;
    }

    // Inline flow: bodies and activity panels render in transcript order,
    // so tools run after streamed text appear after it — not hoisted above
    // the answer. Usage + copy live only on the LAST body segment: earlier
    // segments of the same turn stay clean.
    var lastBodyIndex = -1;
    for (var i = 0; i < widget.group.messages.length; i++) {
      final m = widget.group.messages[i];
      if (m.role != Role.assistant) continue;
      if (m.text.isNotEmpty ||
          m.streaming ||
          m.images.isNotEmpty ||
          (widget.showUsage && (m.usage?.total ?? 0) > 0)) {
        lastBodyIndex = i;
      }
    }
    final activityById = <String, TurnActivity>{
      for (final a in activities) a.message.id: a,
    };
    final flow = <Widget>[];
    var flowStarted = false;
    void gap() {
      if (flowStarted) flow.add(const SizedBox(height: 10));
    }

    final pending = <TurnActivity>[];
    var pendingStart = 0;
    void flush() {
      if (pending.isEmpty) return;
      if (_expanded) {
        gap();
        flow.add(_panel(pending, pendingStart));
        flowStarted = true;
      }
      pending.clear();
    }

    for (var i = 0; i < widget.group.messages.length; i++) {
      final message = widget.group.messages[i];
      final activity = activityById[message.id];
      if (message.role == Role.tool) {
        if (activity != null) {
          if (pending.isEmpty) pendingStart = activities.indexOf(activity);
          pending.add(activity);
        }
        continue;
      }
      if (message.role != Role.assistant) continue;
      if (activity != null && activity.kind == TurnActivityKind.thought) {
        if (pending.isEmpty) pendingStart = activities.indexOf(activity);
        pending.add(activity);
      }
      flush();
      final isLastBody = i == lastBodyIndex;
      final hasContent = message.text.isNotEmpty ||
          message.streaming ||
          message.images.isNotEmpty ||
          (isLastBody && widget.showUsage && (message.usage?.total ?? 0) > 0);
      if (!hasContent) continue;
      gap();
      flow.add(_AssistantBody(
        message: message,
        showUsage: widget.showUsage && isLastBody,
        showCopy: isLastBody,
      ));
      flowStarted = true;
    }
    flush();

    return Padding(
      padding: const EdgeInsets.only(bottom: 14, right: 8),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          if (activities.isNotEmpty)
            _header(tools, commands, thoughts, failed),
          ...flow,
        ],
      ),
    );
  }

  Widget _header(
    int tools,
    int commands,
    int thoughts,
    int failed,
  ) {
    final expanded = _expanded;
    final line = turnHeaderLine(
      tools: tools,
      commands: commands,
      thoughts: thoughts,
      failed: failed,
      running: _live,
    );
    final parts = _countParts(tools, commands, thoughts);
    final spans = <TextSpan>[
      TextSpan(text: _live ? 'Running · ' : 'Used '),
      for (var i = 0; i < parts.length; i++) ...[
        TextSpan(
          text: parts[i].split(' ').first,
          style: const TextStyle(color: kText),
        ),
        TextSpan(
            text:
                ' ${parts[i].split(' ').last}${i < parts.length - 1 ? ', ' : ''}'),
      ],
      if (failed > 0) ...[
        const TextSpan(text: ' · '),
        TextSpan(text: '$failed', style: const TextStyle(color: kText)),
        const TextSpan(text: ' failed'),
      ],
    ];
    return Semantics(
      button: true,
      label: '$line, ${expanded ? 'expanded' : 'collapsed'}',
      onTap: _togglePanel,
      excludeSemantics: true,
      child: InkWell(
        borderRadius: BorderRadius.circular(6),
        onTap: _togglePanel,
        child: ConstrainedBox(
          constraints: const BoxConstraints(minHeight: 28),
          child: Row(
            children: [
              if (_live) ...[
                SizedBox(
                  width: 12,
                  height: 12,
                  child: CircularProgressIndicator(
                      strokeWidth: 1.3, color: kAccent),
                ),
                const SizedBox(width: 8),
              ],
              Expanded(
                child: Text.rich(
                  TextSpan(
                    style: const TextStyle(fontSize: 13, color: kDim),
                    children: spans,
                  ),
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                ),
              ),
              const SizedBox(width: 4),
              Icon(
                expanded ? Icons.expand_less : Icons.expand_more,
                size: 16,
                color: kDim,
              ),
            ],
          ),
        ),
      ),
    );
  }

  Widget _panel(List<TurnActivity> activities, [int startIndex = 0]) {
    return Container(
      width: double.infinity,
      padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 8),
      decoration: BoxDecoration(
        color: kPanel,
        borderRadius: BorderRadius.circular(14),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          for (var i = 0; i < activities.length; i++)
            _TurnActivityRow(
              activity: activities[i],
              open: _openRows.contains(startIndex + i),
              onToggle: () => _toggleRow(startIndex + i),
            ),
        ],
      ),
    );
  }
}

class _TurnActivityRow extends StatelessWidget {
  const _TurnActivityRow({
    required this.activity,
    required this.open,
    required this.onToggle,
  });

  final TurnActivity activity;
  final bool open;
  final VoidCallback onToggle;

  @override
  Widget build(BuildContext context) {
    final failed = activity.failed;
    final running = activity.running;
    final label = failed ? '${activity.kindLabel} failed' : activity.kindLabel;
    final isThought = activity.kind == TurnActivityKind.thought;
    return Semantics(
      button: true,
      label: '$label: ${activity.preview}',
      onTap: onToggle,
      excludeSemantics: true,
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          InkWell(
            borderRadius: BorderRadius.circular(8),
            onTap: onToggle,
            child: ConstrainedBox(
              constraints: const BoxConstraints(minHeight: 32),
              child: Row(
                children: [
                  SizedBox(
                    width: 16,
                    height: 16,
                    child: running
                        ? CircularProgressIndicator(
                            strokeWidth: 1.3, color: kAccent)
                        : Icon(activity.icon, size: 16, color: failed ? kDanger : kDim),
                  ),
                  const SizedBox(width: 10),
                  Text(
                    label,
                    style: TextStyle(
                      fontSize: 12.5,
                      fontWeight: FontWeight.w600,
                      color: failed ? kDanger : kText,
                    ),
                  ),
                  const SizedBox(width: 8),
                  Expanded(
                    child: Text(
                      activity.preview,
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                      softWrap: false,
                      style: kMono.copyWith(fontSize: 12, color: kDim),
                    ),
                  ),
                ],
              ),
            ),
          ),
          if (open)
            ToolOutputBlock(
              message: activity.message,
              text: isThought ? activity.message.reasoning : null,
              args: isThought ? '' : null,
            ),
        ],
      ),
    );
  }
}

class AttachmentThumb extends StatefulWidget {
  const AttachmentThumb({super.key, required this.attachment, this.size = 84});

  final Attachment attachment;
  final double size;

  @override
  State<AttachmentThumb> createState() => _AttachmentThumbState();
}

class _AttachmentThumbState extends State<AttachmentThumb> {
  Uint8List? _bytes;
  String? _decodedFrom;

  Uint8List? _decode() {
    if (_decodedFrom == widget.attachment.base64) return _bytes;
    _decodedFrom = widget.attachment.base64;
    try {
      final bytes = base64Decode(widget.attachment.base64);
      _bytes = bytes.isEmpty ? null : bytes;
    } catch (_) {
      _bytes = null;
    }
    return _bytes;
  }

  void _open(Uint8List bytes) {
    showDialog<void>(
      context: context,
      barrierColor: Colors.black.withValues(alpha: 0.92),
      builder: (dialogContext) => GestureDetector(
        onTap: () => Navigator.of(dialogContext).pop(),
        child: InteractiveViewer(
          child: Center(child: Image.memory(bytes, fit: BoxFit.contain)),
        ),
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    final size = widget.size;
    final bytes = _decode();
    if (bytes == null) {
      return Container(
        width: size,
        height: size,
        decoration: BoxDecoration(
          color: kPanelHi,
          borderRadius: BorderRadius.circular(10),
          border: Border.all(color: kLine),
        ),
        child: Icon(Icons.broken_image_outlined, color: kDim, size: 18),
      );
    }
    return GestureDetector(
      onTap: () => _open(bytes),
      child: ClipRRect(
        borderRadius: BorderRadius.circular(10),
        child: Image.memory(
          bytes,
          width: size,
          height: size,
          fit: BoxFit.cover,
          gaplessPlayback: true,
          errorBuilder: (_, __, ___) => Container(
            width: size,
            height: size,
            color: kPanelHi,
            child: Icon(Icons.broken_image_outlined, color: kDim, size: 18),
          ),
        ),
      ),
    );
  }
}

class MessageView extends StatelessWidget {
  const MessageView({
    super.key,
    required this.message,
    this.showUsage = false,
    this.onEdit,
  });

  final ChatMessage message;
  final bool showUsage;

  /// Pencil action for a user message: the host fills the composer.
  final ValueChanged<ChatMessage>? onEdit;

  @override
  Widget build(BuildContext context) {
    switch (message.role) {
      case Role.user:
        return _user(context);
      case Role.assistant:
        return Padding(
          padding: EdgeInsets.only(bottom: 14, right: 8),
          child: _AssistantBody(message: message, showUsage: showUsage),
        );
      case Role.system:
      case Role.tool:
        // The transcript renders tool calls inside TurnSummary groups; a
        // stray message has nothing to show on its own.
        return SizedBox.shrink();
    }
  }

  Widget _user(BuildContext context) {
    final hasText = message.text.trim().isNotEmpty;
    return Padding(
      padding: EdgeInsets.only(bottom: 12, left: 36),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.end,
        mainAxisSize: MainAxisSize.min,
        children: [
          Align(
            alignment: AlignmentDirectional.centerEnd,
            child: Container(
              padding: EdgeInsets.symmetric(horizontal: 13, vertical: 10),
              decoration: BoxDecoration(
                color: kAccentSoft,
                borderRadius: BorderRadius.circular(16),
                border: Border.all(color: kAccent.withValues(alpha: 0.35)),
              ),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.end,
                mainAxisSize: MainAxisSize.min,
                children: [
                  if (message.images.isNotEmpty)
                    Padding(
                      padding: EdgeInsets.only(bottom: hasText ? 8 : 0),
                      child: Wrap(
                        spacing: 6,
                        runSpacing: 6,
                        children: [
                          for (final image in message.images)
                            AttachmentThumb(attachment: image),
                        ],
                      ),
                    ),
                  if (hasText)
                    SelectableText(
                      message.text,
                      style:
                          TextStyle(color: kText, fontSize: 15.5, height: 1.4),
                    ),
                ],
              ),
            ),
          ),
          // Action row at the end of the message: just under the bubble,
          // aligned to its trailing edge, pencil then copy. Omitted entirely
          // when there is nothing to show (image-only, nothing edited or
          // copyable).
          if (hasText || message.edited)
            Padding(
              padding: const EdgeInsetsDirectional.only(top: 2, end: 4),
              child: Row(
                mainAxisSize: MainAxisSize.min,
                children: [
                  if (message.edited)
                    Padding(
                      padding: const EdgeInsetsDirectional.only(end: 6),
                      child: Text(
                        'edited',
                        style: kMono.copyWith(fontSize: 9.5, color: kDim),
                      ),
                    ),
                  if (hasText && onEdit != null)
                    _iconButton(
                      icon: Icons.edit_outlined,
                      tooltip: 'Edit and resend',
                      onTap: () => onEdit!.call(message),
                    ),
                  if (hasText)
                    _iconButton(
                      icon: Icons.copy_rounded,
                      tooltip: 'Copy',
                      onTap: () => copyText(context, message.text),
                    ),
                ],
              ),
            ),
        ],
      ),
    );
  }
}

void copyText(BuildContext context, String text) {
  Clipboard.setData(ClipboardData(text: text));
  ScaffoldMessenger.maybeOf(context)?.showSnackBar(
    SnackBar(content: Text('Copied'), duration: Duration(milliseconds: 900)),
  );
}

Widget _iconButton({
  required IconData icon,
  required String tooltip,
  required VoidCallback onTap,
}) {
  return Tooltip(
    message: tooltip,
    child: InkWell(
      borderRadius: BorderRadius.circular(6),
      onTap: onTap,
      child: Padding(
        padding: const EdgeInsets.all(10),
        child: Icon(icon, size: 14, color: kDim),
      ),
    ),
  );
}

/// The visible body of one assistant message: markdown answer, streaming
/// cursor, images, usage line and the copy action. Reasoning is not here —
/// it belongs to the turn-summary panel. Shared by [MessageView] and
/// [TurnSummary] so both render replies identically.
class _AssistantBody extends StatelessWidget {
  const _AssistantBody({
    required this.message,
    this.showUsage = false,
    this.showCopy = true,
  });

  final ChatMessage message;
  final bool showUsage;

  /// Copy action row; only the last body segment of a turn shows one.
  final bool showCopy;

  @override
  Widget build(BuildContext context) {
    final text = message.text;
    final streaming = message.streaming;
    final showActions = showCopy && text.isNotEmpty && !streaming;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        if (text.isNotEmpty)
          DefaultTextStyle(
            style: TextStyle(color: message.isError ? kDanger : kText),
            child: MarkdownView(text),
          ),
        if (streaming)
          Padding(
            padding: const EdgeInsets.only(top: 4),
            child: _BlinkingCursor(),
          ),
        if (message.images.isNotEmpty)
          Padding(
            padding: const EdgeInsets.only(top: 8),
            child: Wrap(
              spacing: 6,
              runSpacing: 6,
              children: [
                for (final image in message.images)
                  AttachmentThumb(attachment: image, size: 120),
              ],
            ),
          ),
        if (showUsage && message.usage != null && message.usage!.total > 0)
          Padding(
            padding: const EdgeInsets.only(top: 6),
            child: Text(
              '${formatTokens(message.usage!.prompt)} in'
              '${message.usage!.cached > 0 ? ' (${formatTokens(message.usage!.cached)} cached)' : ''}'
              ' / ${formatTokens(message.usage!.completion)} out',
              style: kMono.copyWith(fontSize: 10, color: kDim),
            ),
          ),
        // Copy-only action row at the end of the reply. A reply is not
        // editable history, so it never gets the pencil.
        if (showActions)
          Align(
            alignment: AlignmentDirectional.centerEnd,
            child: Row(
              mainAxisSize: MainAxisSize.min,
              children: [
                _iconButton(
                  icon: Icons.copy_rounded,
                  tooltip: 'Copy',
                  onTap: () => copyText(context, message.text),
                ),
              ],
            ),
          ),
      ],
    );
  }
}

class _BlinkingCursor extends StatefulWidget {
  const _BlinkingCursor();

  @override
  State<_BlinkingCursor> createState() => _BlinkingCursorState();
}

class _BlinkingCursorState extends State<_BlinkingCursor>
    with SingleTickerProviderStateMixin {
  late final AnimationController _controller = AnimationController(
    vsync: this,
    duration: Duration(milliseconds: 700),
  )..repeat(reverse: true);

  @override
  void dispose() {
    _controller.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    return FadeTransition(
      opacity: _controller,
      child: Container(width: 8, height: 15, color: kAccent),
    );
  }
}

class EmptyHero extends StatelessWidget {
  const EmptyHero({super.key, required this.onSuggestion});

  final ValueChanged<String> onSuggestion;

  static const suggestions = <String>[
    'What is in my Downloads folder?',
    'Find my latest screenshot and tell me what it shows',
    'Clean up duplicates in DCIM',
    'Open WhatsApp and message the first chat',
  ];

  @override
  Widget build(BuildContext context) {
    return Center(
      child: SingleChildScrollView(
        padding: EdgeInsets.symmetric(horizontal: 24, vertical: 32),
        child: Column(
          mainAxisAlignment: MainAxisAlignment.center,
          children: [
            Container(
              width: 56,
              height: 56,
              decoration: BoxDecoration(
                border: Border.all(color: kLine),
                borderRadius: BorderRadius.circular(16),
                color: kPanel,
              ),
              child: Icon(Icons.auto_awesome, color: kAccent, size: 26),
            ),
            SizedBox(height: 18),
            Text(
              'What should I do on your phone?',
              textAlign: TextAlign.center,
              style: TextStyle(
                  fontSize: 19, fontWeight: FontWeight.w600, color: kText),
            ),
            SizedBox(height: 8),
            Text(
              'Files, photos, apps, the screen itself.\nI can look, and I can act.',
              textAlign: TextAlign.center,
              style: TextStyle(fontSize: 13.5, color: kDim, height: 1.5),
            ),
            SizedBox(height: 26),
            Wrap(
              spacing: 8,
              runSpacing: 8,
              alignment: WrapAlignment.center,
              children: [
                for (final suggestion in suggestions)
                  InkWell(
                    borderRadius: BorderRadius.circular(20),
                    onTap: () => onSuggestion(suggestion),
                    child: Container(
                      padding:
                          EdgeInsets.symmetric(horizontal: 13, vertical: 9),
                      decoration: BoxDecoration(
                        color: kPanel,
                        borderRadius: BorderRadius.circular(20),
                        border: Border.all(color: kLine),
                      ),
                      child: Text(
                        suggestion,
                        style: TextStyle(fontSize: 12.5, color: kText),
                      ),
                    ),
                  ),
              ],
            ),
          ],
        ),
      ),
    );
  }
}

class SectionCard extends StatelessWidget {
  const SectionCard(
      {super.key, required this.title, required this.children, this.trailing});

  final String title;
  final List<Widget> children;
  final Widget? trailing;

  @override
  Widget build(BuildContext context) {
    return Container(
      width: double.infinity,
      margin: EdgeInsets.only(bottom: 14),
      padding: EdgeInsets.all(16),
      decoration: BoxDecoration(
        color: kPanel,
        borderRadius: BorderRadius.circular(18),
        border: Border.all(color: kLine),
        boxShadow: const [
          BoxShadow(color: Color(0x33000000), blurRadius: 14, offset: Offset(0, 5)),
        ],
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Expanded(
                child: Text(
                  title.toUpperCase(),
                  style: kMono.copyWith(
                      fontSize: 10.5, color: kDim, letterSpacing: 1.1),
                ),
              ),
              if (trailing != null) trailing!,
            ],
          ),
          SizedBox(height: 12),
          ...children,
        ],
      ),
    );
  }
}

class PermRow extends StatelessWidget {
  const PermRow({
    super.key,
    required this.label,
    required this.ok,
    required this.actionLabel,
    required this.onAction,
    this.detail,
  });

  final String label;
  final bool ok;
  final String actionLabel;
  final VoidCallback onAction;
  final String? detail;

  @override
  Widget build(BuildContext context) {
    return Semantics(
      container: true,
      label: '$label: ${ok ? 'granted' : 'not granted'}',
      child: Padding(
        padding: EdgeInsets.only(bottom: 10),
        child: Row(
          children: [
            Icon(
              ok ? Icons.check_circle : Icons.radio_button_unchecked,
              size: 16,
              color: ok ? kOk : kWarn,
            ),
            SizedBox(width: 10),
            Expanded(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text(label, style: TextStyle(fontSize: 14, color: kText)),
                  if (detail != null)
                    Text(detail!, style: TextStyle(fontSize: 11.5, color: kDim)),
                ],
              ),
            ),
            TextButton(
              onPressed: onAction,
              style: TextButton.styleFrom(
                foregroundColor: ok ? kDim : kAccent,
                padding: EdgeInsets.symmetric(horizontal: 8),
                minimumSize: Size(0, 32),
              ),
              child: Text(actionLabel, style: TextStyle(fontSize: 12.5)),
            ),
          ],
        ),
      ),
    );
  }
}
