// Dart - lib/ui/widgets.dart - shared visual pieces
import 'dart:async';
import 'dart:convert';
import 'dart:math' as math;

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_markdown/flutter_markdown.dart';

import '../core/bridge.dart';
import '../core/models.dart';
import 'theme.dart';

class MarkdownView extends StatelessWidget {
  const MarkdownView(this.text, {super.key, this.color = kText});

  final String text;
  final Color color;

  /// Tapping a link leaves the app for the user's default browser.
  Future<void> _openLink(BuildContext context, String? href) async {
    final url = href?.trim() ?? '';
    final uri = Uri.tryParse(url);
    if (uri == null || !['http', 'https'].contains(uri.scheme)) return;
    try {
      await Device.openExternalUrl(url);
    } catch (_) {
      if (!context.mounted) return;
      showAppNotice(
        context,
        'Could not open that link',
        tone: AppNoticeTone.error,
      );
    }
  }

  @override
  Widget build(BuildContext context) {
    final theme = Theme.of(context);
    return MarkdownBody(
      data: text,
      selectable: true,
      styleSheet: MarkdownStyleSheet.fromTheme(theme).copyWith(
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
      onTapLink: (text, href, title) => _openLink(context, href),
    );
  }
}
/// Expanded/collapsed choice the user made by tapping an inline activity
/// or thinking line, keyed by entry id so it survives rebuilds, list
/// reshuffles and remounts. A missing entry means "auto": open while the
/// entry is live (streaming/running), collapsed afterwards until tapped.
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
        // StartsWith, not equality: a streamed command row carries its
        // output tail after the marker.
        _ => isRunningText(message.text),
      };

  String get kindLabel => switch (kind) {
        TurnActivityKind.tool => 'Tool',
        TurnActivityKind.command => 'Command',
        TurnActivityKind.thought => 'Thought',
      };

  /// Row heading: the command's short title when its arguments carried one,
  /// else the generic kind label. Old rows keep their "Command" word.
  String get heading => switch (kind) {
        TurnActivityKind.command =>
          commandTitleFromArgs(message.toolArgs) ?? kindLabel,
        _ => kindLabel,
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

/// One entry in the flat transcript: a user bubble, one assistant body,
/// one thinking block, or one run of consecutive tool calls. Entries render
/// in transcript order — answer text and activity interleave the way they
/// happened, each activity run collapsing to a single muted line.
enum TranscriptEntryKind { user, body, thinking, tools }

class TranscriptEntry {
  const TranscriptEntry._(
    this.kind,
    this.message,
    this.tools,
    this.isLastBodyOfTurn,
  );

  factory TranscriptEntry.user(ChatMessage message) =>
      TranscriptEntry._(TranscriptEntryKind.user, message, const [], false);
  factory TranscriptEntry.body(ChatMessage message,
          {required bool isLastBodyOfTurn}) =>
      TranscriptEntry._(
          TranscriptEntryKind.body, message, const [], isLastBodyOfTurn);
  factory TranscriptEntry.thinking(ChatMessage message) => TranscriptEntry._(
      TranscriptEntryKind.thinking, message, const [], false);
  factory TranscriptEntry.toolsGroup(List<ChatMessage> calls) =>
      TranscriptEntry._(TranscriptEntryKind.tools, null, calls, false);

  final TranscriptEntryKind kind;

  /// The user, assistant-body or thinking-owner message; null for tools.
  final ChatMessage? message;

  /// Consecutive tool-result messages for a tools entry; empty otherwise.
  final List<ChatMessage> tools;

  /// Last body segment of its turn: usage line and copy action live there.
  final bool isLastBodyOfTurn;

  /// Stable list key: first message of the entry.
  String get id =>
      kind == TranscriptEntryKind.tools ? tools.first.id : message!.id;
}

bool _entryHasBody(ChatMessage m) =>
    m.text.isNotEmpty || m.streaming || m.images.isNotEmpty;

/// Flattens a transcript into chronological entries. Consecutive tool
/// results collapse into one tools entry; an assistant message's reasoning
/// becomes its own thinking entry just before its body. System messages
/// render nowhere and are dropped.
List<TranscriptEntry> splitTranscript(List<ChatMessage> messages) {
  // Pre-pass: the last body segment of each turn owns usage + copy.
  final lastBodyIds = <String>{};
  String? candidate;
  void closeTurn() {
    if (candidate != null) lastBodyIds.add(candidate!);
    candidate = null;
  }

  for (final m in messages) {
    if (m.role == Role.user) {
      closeTurn();
    } else if (m.role == Role.assistant && _entryHasBody(m)) {
      candidate = m.id;
    }
  }
  closeTurn();

  final entries = <TranscriptEntry>[];
  var pending = <ChatMessage>[];
  void flushTools() {
    if (pending.isEmpty) return;
    entries.add(TranscriptEntry.toolsGroup(List.of(pending)));
    pending = <ChatMessage>[];
  }

  for (final m in messages) {
    switch (m.role) {
      case Role.system:
        break;
      case Role.user:
        flushTools();
        entries.add(TranscriptEntry.user(m));
      case Role.assistant:
        if (m.reasoning.trim().isNotEmpty) {
          flushTools();
          entries.add(TranscriptEntry.thinking(m));
        }
        if (_entryHasBody(m)) {
          flushTools();
          entries.add(TranscriptEntry.body(m,
              isLastBodyOfTurn: lastBodyIds.contains(m.id)));
        }
      case Role.tool:
        pending.add(m);
    }
  }
  flushTools();
  return entries;
}

/// Panel rows for one run of consecutive tool calls.
List<TurnActivity> toolActivities(List<ChatMessage> calls) => [
      for (final message in calls)
        TurnActivity(
          kind: message.toolName == 'run_command'
              ? TurnActivityKind.command
              : TurnActivityKind.tool,
          message: message,
          command: message.toolName == 'run_command'
              ? _commandFromArgs(message.toolArgs)
              : null,
        ),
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

/// The collapsed line for one run of tool calls: `5 commands`,
/// `1 command, 1 tool`, with a failed suffix so collapsing never hides
/// a failure (`· 1 failed`).
String toolGroupLine({int tools = 0, int commands = 0, int failed = 0}) {
  final parts = <String>[
    if (commands > 0) _count(commands, 'command', 'commands'),
    if (tools > 0) _count(tools, 'tool', 'tools'),
  ];
  if (parts.isEmpty) return '';
  return '${parts.join(', ')}${failed > 0 ? ' · $failed failed' : ''}';
}

/// Removes the live marker line from a streamed row's text: the display
/// never shows the word "running". The sentinel itself stays in
/// [ChatMessage.text] — only what is rendered is stripped.
String _stripLiveMarker(String text) {
  if (!isRunningText(text)) return text;
  final lines = text.split('\n');
  return lines.length <= 1 ? '' : lines.sublist(1).join('\n');
}

/// Newest output line of a live command row, marker stripped and trailing
/// blanks dropped — the collapsed header's live snippet tracks progress,
/// not the first line the command ever printed. Null before any output.
String? _lastOutputLine(String text) {
  final lines = commandPreviewLines(text, 1);
  return lines.isEmpty ? null : lines.single;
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
    // StartsWith, not equality: a streamed row carries its output tail.
    final running = isRunningText(output);
    // A live row displays its streamed tail only, marker stripped (nothing
    // until the first line arrives); finished rows show the full text.
    final display = running ? _stripLiveMarker(output) : output;
    final showOutput = display.trim().isNotEmpty;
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
              if (showOutput)
                Text(
                  display,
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

/// One reasoning block as a Thought row — the same visuals as a tool row
/// (icon, label, one-line mono preview; tap expands the full reasoning in
/// the shared output block), inline where it happened. Collapsed by
/// default (streaming included); the choice persists by message id.
class ThinkingInline extends StatefulWidget {
  const ThinkingInline({super.key, required this.message});

  final ChatMessage message;

  @override
  State<ThinkingInline> createState() => _ThinkingInlineState();
}

class _ThinkingInlineState extends State<ThinkingInline> {
  String get _key => 'think:${widget.message.id}';
  bool get _expanded => _turnPanelForced[_key] ?? false;

  void _toggle() => setState(() => _turnPanelForced[_key] = !_expanded);

  @override
  Widget build(BuildContext context) {
    final message = widget.message;
    final streaming = message.streaming;
    final expanded = _expanded;
    final preview = _budget(_oneLine(message.reasoning.split('\n').first));
    return Padding(
      padding: const EdgeInsets.only(bottom: 10, right: 8),
      child: Semantics(
        button: true,
        label: 'Thought: $preview, ${expanded ? 'expanded' : 'collapsed'}',
        onTap: _toggle,
        excludeSemantics: true,
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            InkWell(
              borderRadius: BorderRadius.circular(8),
              onTap: _toggle,
              child: ConstrainedBox(
                constraints: const BoxConstraints(minHeight: 32),
                child: Row(
                  children: [
                    SizedBox(
                      width: 16,
                      height: 16,
                      child: streaming
                          ? CircularProgressIndicator(
                              strokeWidth: 1.3, color: kAccent)
                          : Icon(Icons.psychology_outlined,
                              size: 16, color: kDim),
                    ),
                    const SizedBox(width: 10),
                    const Text(
                      'Thought',
                      style: TextStyle(
                        fontSize: 12.5,
                        fontWeight: FontWeight.w600,
                        color: kText,
                      ),
                    ),
                    const SizedBox(width: 8),
                    Expanded(
                      child: Text(
                        preview,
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
            if (expanded)
              ToolOutputBlock(
                message: message,
                text: message.reasoning,
                args: '',
              ),
          ],
        ),
      ),
    );
  }
}

/// One run of consecutive tool calls, inline in the flow: a single muted
/// line (`5 commands`) that expands to the per-call rows. Collapsed by
/// default (live included); the choice persists by the run's first
/// message id.
class ToolActivityGroup extends StatefulWidget {
  const ToolActivityGroup({
    super.key,
    required this.calls,
    this.onBackgroundCommand,
  });

  final List<ChatMessage> calls;

  /// "Move to background" handler for streamed command rows; the chat host
  /// wires it to AppState.backgroundCommand.
  final void Function(int jobId)? onBackgroundCommand;

  @override
  State<ToolActivityGroup> createState() => _ToolActivityGroupState();
}

class _ToolActivityGroupState extends State<ToolActivityGroup> {
  final Set<int> _openRows = {};

  String get _key => 'tools:${widget.calls.first.id}';

  // StartsWith, not equality: a streamed command row carries its output tail.
  bool get _live => widget.calls.any((m) => isRunningText(m.text));

  // Collapsed by default, live included (same reasoning as ThinkingInline:
  // the muted line + spinner already signal the running state).
  bool get _expanded => _turnPanelForced[_key] ?? false;

  void _toggle() => setState(() => _turnPanelForced[_key] = !_expanded);

  void _toggleRow(int index) => setState(() {
        if (!_openRows.remove(index)) _openRows.add(index);
      });

  @override
  Widget build(BuildContext context) {
    final activities = toolActivities(widget.calls);
    var tools = 0, commands = 0, failed = 0;
    for (final a in activities) {
      if (a.kind == TurnActivityKind.command) {
        commands++;
      } else {
        tools++;
      }
      if (a.failed) failed++;
    }
    // The live streamed command in this run, if any. (Non-command tools
    // never stream, so their rows stay marker-only.)
    TurnActivity? liveCommand;
    for (final a in activities) {
      if (a.kind == TurnActivityKind.command && isRunningText(a.message.text)) {
        liveCommand = a;
        break;
      }
    }
    final liveTitle =
        liveCommand == null ? null : commandTitleFromArgs(liveCommand.message.toolArgs);
    final liveLatestLine =
        liveCommand == null ? null : _lastOutputLine(liveCommand.message.text);
    final line =
        toolGroupLine(tools: tools, commands: commands, failed: failed);
    final expanded = _expanded;
    // Collapsed live header: the command's title plus its NEWEST output
    // line (progress tracking, not the first line it ever printed), one
    // row, instead of the counts — the expanded rows carry the command
    // itself. Legacy rows (no title) keep the counts line.
    final useLiveHeader =
        liveCommand != null && !expanded && liveTitle != null;
    final headerLabel = useLiveHeader
        ? (liveLatestLine == null ? liveTitle : '$liveTitle · $liveLatestLine')
        : line;
    final failedSpan = failed > 0
        ? <InlineSpan>[
            const TextSpan(text: ' · '),
            TextSpan(
                text: '$failed', style: const TextStyle(color: kDanger)),
            const TextSpan(text: ' failed'),
          ]
        : const <InlineSpan>[];
    return Padding(
      padding: const EdgeInsets.only(bottom: 10, right: 8),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          ConstrainedBox(
            constraints: const BoxConstraints(minHeight: 28),
            child: Row(
              children: [
                // The tappable line keeps its own semantics node; the
                // trailing badge must stay reachable outside the exclusion.
                Expanded(
                  child: Semantics(
                    button: true,
                    label: '$headerLabel, ${expanded ? 'expanded' : 'collapsed'}',
                    onTap: _toggle,
                    excludeSemantics: true,
                    child: InkWell(
                      borderRadius: BorderRadius.circular(6),
                      onTap: _toggle,
                      child: Row(
                        children: [
                          // Reserved slot: arming/disarming the live spinner
                          // must not shift the header text sideways on every
                          // new tool call.
                          SizedBox(
                            width: 12,
                            height: 12,
                            child: _live
                                ? CircularProgressIndicator(
                                    strokeWidth: 1.3, color: kAccent)
                                : null,
                          ),
                          const SizedBox(width: 8),
                          Expanded(
                            child: Text.rich(
                              TextSpan(
                                style:
                                    const TextStyle(fontSize: 13, color: kDim),
                                children: [
                                  if (useLiveHeader) ...[
                                    TextSpan(
                                      text: liveTitle,
                                      style: const TextStyle(
                                        fontSize: 13,
                                        color: kText,
                                        fontWeight: FontWeight.w600,
                                      ),
                                    ),
                                    if (liveLatestLine != null) ...[
                                      const TextSpan(text: ' · '),
                                      TextSpan(text: liveLatestLine),
                                    ],
                                  ] else
                                    TextSpan(
                                        text: toolGroupLine(
                                            tools: tools, commands: commands)),
                                  ...failedSpan,
                                ],
                              ),
                              maxLines: 1,
                              overflow: TextOverflow.ellipsis,
                            ),
                          ),
                          const SizedBox(width: 4),
                          Icon(
                              expanded
                                  ? Icons.expand_more
                                  : Icons.chevron_right,
                              size: 16,
                              color: kDim),
                        ],
                      ),
                    ),
                  ),
                ),
                // Elapsed + Move-to-background ride the header's trailing
                // edge while collapsed and live; a fixed-width badge in a
                // Row never wraps, the Expanded text above ellipsizes
                // instead. Expanded state drops it: each row carries one.
                if (liveCommand != null && !expanded)
                  Padding(
                    padding: const EdgeInsets.only(left: 2),
                    child: _LiveCommandBadge(
                      message: liveCommand.message,
                      onBackgroundCommand: widget.onBackgroundCommand,
                    ),
                  ),
              ],
            ),
          ),
          if (expanded)
            Container(
              width: double.infinity,
              margin: const EdgeInsets.only(top: 6),
              padding:
                  const EdgeInsets.symmetric(horizontal: 14, vertical: 8),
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
                      open: _openRows.contains(i),
                      onToggle: () => _toggleRow(i),
                      onBackgroundCommand: widget.onBackgroundCommand,
                    ),
                ],
              ),
            ),
        ],
      ),
    );
  }
}

/// Live elapsed label plus, once the offer threshold passes, the
/// Move-to-background action. Owns the single 1s ticker that repaints it
/// while the wrapped command row is live; the collapsed group header and
/// the expanded activity row embed the same widget so the two never
/// drift out of sync.
class _LiveCommandBadge extends StatefulWidget {
  const _LiveCommandBadge({
    required this.message,
    this.onBackgroundCommand,
  });

  final ChatMessage message;
  final void Function(int jobId)? onBackgroundCommand;

  @override
  State<_LiveCommandBadge> createState() => _LiveCommandBadgeState();
}

class _LiveCommandBadgeState extends State<_LiveCommandBadge> {
  Timer? _ticker;

  @override
  void initState() {
    super.initState();
    _syncTicker();
  }

  @override
  void didUpdateWidget(_LiveCommandBadge oldWidget) {
    super.didUpdateWidget(oldWidget);
    // Message objects are rebuilt per frame; sync arming on every update
    // rather than comparing old vs new.
    _syncTicker();
  }

  @override
  void dispose() {
    _ticker?.cancel();
    _ticker = null;
    super.dispose();
  }

  /// One live command at a time exists in a run, so one ticker is all it
  /// takes: it repaints the elapsed label until the row settles (then
  /// disarms) and reveals the Move-to-background offer at 10s.
  void _syncTicker() {
    final need = isRunningText(widget.message.text);
    if (need && _ticker == null) {
      _ticker = Timer.periodic(const Duration(seconds: 1), (_) {
        if (mounted) setState(() {});
      });
    } else if (!need && _ticker != null) {
      _ticker?.cancel();
      _ticker = null;
    }
  }

  @override
  Widget build(BuildContext context) {
    final message = widget.message;
    if (!isRunningText(message.text)) return const SizedBox.shrink();
    final now = DateTime.now();
    return Row(
      mainAxisSize: MainAxisSize.min,
      children: [
        Text(
          formatElapsed(message.createdAt, now),
          style: kMono.copyWith(fontSize: 11, color: kDim),
        ),
        if (canMoveToBackground(message, now))
          Padding(
            padding: const EdgeInsets.only(left: 2),
            child: SizedBox(
              width: 30,
              height: 30,
              child: IconButton(
                padding: EdgeInsets.zero,
                iconSize: 15,
                visualDensity: VisualDensity.compact,
                tooltip: 'Move to background',
                onPressed: () {
                  final jobId = message.toolJobId;
                  if (jobId != null) {
                    widget.onBackgroundCommand?.call(jobId);
                  }
                },
                icon: const Icon(Icons.archive_outlined, color: kDim),
              ),
            ),
          ),
      ],
    );
  }
}

class _TurnActivityRow extends StatelessWidget {
  const _TurnActivityRow({
    required this.activity,
    required this.open,
    required this.onToggle,
    this.onBackgroundCommand,
  });

  final TurnActivity activity;
  final bool open;
  final VoidCallback onToggle;

  /// Passed through from the group; rows without a streamed job never show
  /// the action.
  final void Function(int jobId)? onBackgroundCommand;

  @override
  Widget build(BuildContext context) {
    final activity = this.activity;
    final message = activity.message;
    final failed = activity.failed;
    final running = activity.running;
    final label = failed ? '${activity.heading} failed' : activity.heading;
    final isThought = activity.kind == TurnActivityKind.thought;
    final isCommand = activity.kind == TurnActivityKind.command;
    // Commands give their short title its own line and the actual shell
    // command the next, clipped to one ellipsized line (full text stays in
    // semantics). Other kinds keep heading + preview inline.
    final command = isCommand ? activity.command : null;
    final preview = command != null ? _oneLine(command) : activity.preview;
    final semanticsPreview = command ?? preview;
    final icon = SizedBox(
      width: 16,
      height: 16,
      child: running
          ? CircularProgressIndicator(strokeWidth: 1.3, color: kAccent)
          : Icon(activity.icon, size: 16, color: failed ? kDanger : kDim),
    );
    final title = Text(
      label,
      style: TextStyle(
        fontSize: 12.5,
        fontWeight: FontWeight.w600,
        color: failed ? kDanger : kText,
      ),
    );
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Row(
          children: [
            // The tappable row keeps its own semantics node; the trailing
            // badge must stay reachable outside the exclusion.
            Expanded(
              child: Semantics(
                button: true,
                label: '$label: $semanticsPreview',
                onTap: onToggle,
                excludeSemantics: true,
                child: InkWell(
                  borderRadius: BorderRadius.circular(8),
                  onTap: onToggle,
                  child: ConstrainedBox(
                    constraints: const BoxConstraints(minHeight: 32),
                    child: command != null
                        ? Column(
                            crossAxisAlignment: CrossAxisAlignment.start,
                            mainAxisSize: MainAxisSize.min,
                            children: [
                              Row(
                                children: [
                                  icon,
                                  const SizedBox(width: 10),
                                  // Full title, never ellipsized: a long
                                  // title wraps rather than losing words.
                                  Expanded(child: title),
                                ],
                              ),
                              Padding(
                                padding: const EdgeInsets.only(
                                    left: 26, top: 2, bottom: 4),
                                child: Text(
                                  preview,
                                  maxLines: 1,
                                  overflow: TextOverflow.ellipsis,
                                  softWrap: false,
                                  style: kMono.copyWith(
                                      fontSize: 12, color: kDim),
                                ),
                              ),
                            ],
                          )
                        : Row(
                            children: [
                              icon,
                              const SizedBox(width: 10),
                              // Flexible: a longer title shrinks here
                              // instead of pushing the preview out.
                              Flexible(child: title),
                              const SizedBox(width: 8),
                              Expanded(
                                child: Text(
                                  preview,
                                  maxLines: 1,
                                  overflow: TextOverflow.ellipsis,
                                  softWrap: false,
                                  style: kMono.copyWith(
                                      fontSize: 12, color: kDim),
                                ),
                              ),
                            ],
                          ),
                  ),
                ),
              ),
            ),
            _LiveCommandBadge(
              message: message,
              onBackgroundCommand: onBackgroundCommand,
            ),
          ],
        ),
        if (open)
          ToolOutputBlock(
            message: message,
            text: isThought ? message.reasoning : null,
            // Commands never show an args line: the title heads the row
            // and the opened block is the output alone.
            args: isThought || isCommand ? '' : null,
          ),
      ],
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
    this.showCopy = true,
    this.onEdit,
  });

  final ChatMessage message;
  final bool showUsage;

  /// Copy action on an assistant body; the host shows it only on the last
  /// body segment of a turn.
  final bool showCopy;

  /// Pencil action for a user message: the host fills the composer.
  final ValueChanged<ChatMessage>? onEdit;

  @override
  Widget build(BuildContext context) {
    switch (message.role) {
      case Role.user:
        return _user(context);
      case Role.assistant:
        // App-generated events (background command finished) render as a
        // compact system-style note, never dressed as model prose — the
        // message itself stays untouched and model-visible in history.
        if (message.text.startsWith('[background command]')) {
          return _AppNote(message.text);
        }
        return Padding(
          padding: EdgeInsets.only(bottom: 14, right: 8),
          child: _AssistantBody(
              message: message, showUsage: showUsage, showCopy: showCopy),
        );
      case Role.system:
      case Role.tool:
        // The transcript renders these as their own entries (dropped
        // system lines, grouped tool runs); a stray message has nothing
        // to show on its own.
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

class _AppNote extends StatelessWidget {
  const _AppNote(this.text);

  final String text;

  @override
  Widget build(BuildContext context) {
    return Padding(
      padding: const EdgeInsets.only(bottom: 10, right: 8),
      child: Row(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Padding(
            padding: const EdgeInsets.only(top: 1),
            child: Icon(Icons.notifications_outlined, size: 13, color: kDim),
          ),
          const SizedBox(width: 7),
          Expanded(
            child: Text(
              text,
              style: kMono.copyWith(fontSize: 11.5, color: kDim, height: 1.4),
            ),
          ),
        ],
      ),
    );
  }
}

enum AppNoticeTone {
  info,
  success,
  error;

  Color get dotColor => switch (this) {
        AppNoticeTone.info => kAccent,
        AppNoticeTone.success => kOk,
        AppNoticeTone.error => kDanger,
      };

  Color get borderColor => switch (this) {
        AppNoticeTone.info => kLine,
        AppNoticeTone.success => kOk.withValues(alpha: 0.45),
        AppNoticeTone.error => kDanger.withValues(alpha: 0.55),
      };

  Duration get defaultDuration => switch (this) {
        AppNoticeTone.error => const Duration(seconds: 6),
        AppNoticeTone.info || AppNoticeTone.success => const Duration(seconds: 4),
      };
}

OverlayEntry? _activeNoticeEntry;

/// Shows a floating bottom notification that dismisses when tapped anywhere
/// on its surface (or swiped down), replacing any currently visible notice.
///
/// Uses the root [Overlay] rather than [ScaffoldMessenger.showSnackBar] so
/// notices animate with a pure fade (Material 3 floating SnackBars hardcode a
/// bottom-to-top height reveal) and render above open dialogs during validation.
void showAppNotice(
  BuildContext context,
  String message, {
  AppNoticeTone tone = AppNoticeTone.info,
  Duration? duration,
}) {
  final overlay = Overlay.maybeOf(context, rootOverlay: true);
  if (overlay == null) return;

  final prev = _activeNoticeEntry;
  _activeNoticeEntry = null;
  if (prev != null && prev.mounted) {
    prev.remove();
  }

  late final OverlayEntry entry;
  void removeEntry() {
    if (_activeNoticeEntry == entry) _activeNoticeEntry = null;
    if (entry.mounted) entry.remove();
  }

  entry = OverlayEntry(
    builder: (overlayContext) {
      final bottom = math.max(
            MediaQuery.viewInsetsOf(overlayContext).bottom,
            MediaQuery.viewPaddingOf(overlayContext).bottom,
          ) +
          14;
      return Positioned(
        left: 16,
        right: 16,
        bottom: bottom,
        child: _AppNoticeOverlay(
          key: ValueKey(entry),
          message: message,
          tone: tone,
          duration: duration ?? tone.defaultDuration,
          onRemoved: removeEntry,
        ),
      );
    },
  );
  _activeNoticeEntry = entry;
  overlay.insert(entry);
}

class _AppNoticeOverlay extends StatefulWidget {
  const _AppNoticeOverlay({
    super.key,
    required this.message,
    required this.tone,
    required this.duration,
    required this.onRemoved,
  });

  final String message;
  final AppNoticeTone tone;
  final Duration duration;
  final VoidCallback onRemoved;

  @override
  State<_AppNoticeOverlay> createState() => _AppNoticeOverlayState();
}

class _AppNoticeOverlayState extends State<_AppNoticeOverlay>
    with SingleTickerProviderStateMixin {
  final Key _dismissKey = UniqueKey();
  late final AnimationController _controller = AnimationController(
    vsync: this,
    duration: const Duration(milliseconds: 160),
    reverseDuration: const Duration(milliseconds: 140),
  );
  late final Animation<double> _opacity = CurvedAnimation(
    parent: _controller,
    curve: Curves.easeOut,
    reverseCurve: Curves.easeIn,
  );
  Timer? _timer;
  bool _dismissing = false;

  @override
  void initState() {
    super.initState();
    _controller.forward();
    _timer = Timer(widget.duration, _dismiss);
  }

  void _dismiss() {
    if (_dismissing || !mounted) return;
    _dismissing = true;
    _timer?.cancel();
    _controller.reverse().whenComplete(() {
      if (mounted) widget.onRemoved();
    });
  }

  @override
  void dispose() {
    _timer?.cancel();
    _controller.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    return FadeTransition(
      opacity: _opacity,
      child: Dismissible(
        key: _dismissKey,
        direction: DismissDirection.down,
        onDismissed: (_) {
          _timer?.cancel();
          widget.onRemoved();
        },
        child: Semantics(
          button: true,
          liveRegion: true,
          hint: 'Tap to dismiss',
          child: Material(
            color: kPanelHi,
            elevation: 6,
            clipBehavior: Clip.antiAlias,
            shape: RoundedRectangleBorder(
              borderRadius: BorderRadius.circular(14),
              side: BorderSide(color: widget.tone.borderColor),
            ),
            child: InkWell(
              splashFactory: NoSplash.splashFactory,
              highlightColor: Colors.white.withValues(alpha: 0.05),
              onTap: _dismiss,
              child: Padding(
                padding:
                    const EdgeInsets.symmetric(horizontal: 14, vertical: 12),
                child: Row(
                  children: [
                    Container(
                      width: 8,
                      height: 8,
                      decoration: BoxDecoration(
                        color: widget.tone.dotColor,
                        shape: BoxShape.circle,
                      ),
                    ),
                    const SizedBox(width: 10),
                    Expanded(
                      child: Text(
                        widget.message,
                        maxLines: 4,
                        overflow: TextOverflow.ellipsis,
                        style: const TextStyle(
                          color: kText,
                          fontSize: 13,
                          height: 1.35,
                        ),
                      ),
                    ),
                    const SizedBox(width: 10),
                    const Icon(Icons.close, size: 16, color: kDim),
                  ],
                ),
              ),
            ),
          ),
        ),
      ),
    );
  }
}

void copyText(BuildContext context, String text) {
  Clipboard.setData(ClipboardData(text: text));
  showAppNotice(
    context,
    'Copied',
    duration: const Duration(milliseconds: 900),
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
/// it renders as its own inline Thinking entry.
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
