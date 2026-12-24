// Dart - lib/core/agent.dart - the tool loop
import 'dart:async';
import 'dart:convert';
import 'dart:math';

import 'package:flutter/foundation.dart' show debugPrint;

import 'bridge.dart';
import 'llm.dart';
import 'memory.dart';
import 'mcp.dart';
import 'models.dart';
import 'prompts.dart';
import 'settings.dart';
import 'tools.dart';

class AgentHooks {
  AgentHooks({
    required this.settings,
    required this.append,
    required this.update,
    required this.setStatus,
    required this.confirm,
    this.elicit,
    required this.isCancelled,
    required this.onChanged,
    this.sessionId,
    this.capabilities = const {'screenControl': true},
    this.takeQueued,
    this.beginCommand,
  });

  final Future<Settings> Function() settings;
  final void Function(ChatMessage message) append;
  final void Function(String id, ChatMessage Function(ChatMessage) change)
      update;
  final void Function(String? status) setStatus;
  final Future<bool> Function(String title, String body) confirm;

  /// Server-driven approval form; null when the host cannot elicit.
  final Future<String?> Function(
      String title,
      String body,
      List<({String value, String label})> options)? elicit;
  final bool Function() isCancelled;
  final void Function() onChanged;
  final String? sessionId;
  final Map<String, bool> capabilities;

  /// Pulls a message the user typed while this run was live. The app has
  /// already added it to the transcript; the engine only feeds it to the model.
  final ChatMessage? Function()? takeQueued;

  /// Reserves a transcript row for a streamed run_command and returns the
  /// completer the tool call races against. Completing it with a native job
  /// id returns the tool early (command moved to background); the app also
  /// completes it with null when the bridge settles first. Null hosts (pure
  /// engine tests) disable streaming entirely.
  final Completer<int?>? Function(String rowId)? beginCommand;
}

/// Outcome of one [Agent.run] call so callers can decide post-run UX
/// (returning to chat vs. staying in the target app and showing a toast).
class AgentRunOutcome {
  const AgentRunOutcome({
    this.failed = false,
    this.cancelled = false,
    this.screenSessionOpen = false,
    this.stayedInApp = false,
    this.finalReply = '',
  });

  final bool failed;
  final bool cancelled;
  final bool screenSessionOpen;
  final bool stayedInApp;
  final String finalReply;
}

/// Cleans markdown and collapses whitespace for a short background Toast.
String formatBackgroundToast(String raw, {int maxChars = 110}) {
  var text = raw;
  // Code blocks and inline code.
  text = text.replaceAll(RegExp(r'```[\s\S]*?```'), ' ');
  text = text.replaceAll('`', '');
  // Markdown links: [label](url) -> label.
  text = text.replaceAllMapped(
    RegExp(r'\[([^\]]+)\]\([^)]+\)'),
    (m) => m.group(1) ?? '',
  );
  // Leading heading / list / quote markers per line.
  text = text.replaceAll(
    RegExp(r'^\s*(?:#{1,6}\s+|[-*+]\s+|>\s+)', multiLine: true),
    '',
  );
  // Emphasis markers without touching underscores inside identifiers.
  text = text.replaceAll('**', '');
  text = text.replaceAll('__', '');
  text = text.replaceAllMapped(
    RegExp(r'\*([^*\n]+)\*'),
    (m) => m.group(1) ?? '',
  );
  // Collapse whitespace / newlines.
  text = text.replaceAll(RegExp(r'\s+'), ' ').trim();
  if (text.isEmpty) return '';
  if (text.length <= maxChars) return text;
  final cut = text.substring(0, maxChars - 1);
  final lastSpace = cut.lastIndexOf(' ');
  final boundary = (maxChars * 2) ~/ 3;
  final head = (lastSpace >= boundary ? cut.substring(0, lastSpace) : cut)
      .trimRight();
  return '$head…';
}

class Agent {
  Agent(this.hooks);

  final AgentHooks hooks;
  static final Random _random = Random();

  /// Previous assistant turns keep their declared tool_calls, so any missing
  /// result (stopped run, killed app) is filled in rather than left orphaned.
  static void repairWire(List<Map<String, dynamic>> wire) {
    for (var i = 0; i < wire.length; i++) {
      final message = wire[i];
      if (message['role'] != 'assistant') continue;
      final calls = message['tool_calls'];
      if (calls is! List || calls.isEmpty) continue;
      final ids = <String>[];
      for (final call in calls) {
        if (call is Map && call['id'] != null) ids.add(call['id'].toString());
      }
      final answered = <String>{};
      var insertAt = i + 1;
      while (insertAt < wire.length && wire[insertAt]['role'] == 'tool') {
        answered.add(wire[insertAt]['tool_call_id']?.toString() ?? '');
        insertAt++;
      }
      var shift = 0;
      for (final id in ids) {
        if (answered.contains(id)) continue;
        wire.insert(insertAt + shift, {
          'role': 'tool',
          'tool_call_id': id,
          'content':
              '[no result: the run was stopped before this tool finished]',
        });
        shift++;
      }
    }
  }

  static String _newId() =>
      '${DateTime.now().microsecondsSinceEpoch}-${_random.nextInt(1 << 32)}';

  /// Overlay status text a watching user can actually parse, unlike raw
  /// tool names ("ui snapshot").
  static String _humanToolLabel(String name) => switch (name) {
        'ui_snapshot' => 'Reading the screen',
        'screenshot' => 'Looking at the screen',
        'ui_do' => 'Working on the screen',
        'drive_screen_control' => 'Driving the screen',
        'ui_find' => 'Searching the screen',
        'ui_tap_text' => 'Tapping a button',
        'ui_scroll_to' => 'Scrolling to an item',
        'ui_wait_for' => 'Waiting for the screen',
        'ui_dump' => 'Inspecting the screen',
        'ui_hash' => 'Checking the screen',
        'tap' => 'Tapping',
        'tap_sequence' => 'Tapping in sequence',
        'long_press' => 'Long-pressing',
        'swipe' => 'Swiping',
        'type_text' => 'Typing',
        'press' => 'Pressing a button',
        'open_app' => 'Opening an app',
        'start_screen_control' => 'Starting screen control',
        'stop_screen_control' => 'Stopping screen control',
        _ => name.replaceAll('_', ' '),
      };

  /// True when a text-only turn reads like announced intent ("I'll tap…",
  /// "Tapping X next") rather than a finished answer.
  static bool _looksLikeIntent(String text) {
    final t = text.toLowerCase();
    return t.contains("i'll") ||
        t.contains('i will') ||
        t.contains('let me') ||
        t.contains("i'm going to") ||
        t.contains('going to ') ||
        t.contains('tapping ') ||
        t.contains('opening ') ||
        t.contains('trying ') ||
        t.contains('checking ') ||
        t.contains('looking ') ||
        t.contains('working on') ||
        t.contains('now i');
  }

  Future<AgentRunOutcome> run(List<ChatMessage> history) async {
    var settings = await hooks.settings();
    final baseTools = buildTools(capabilities: hooks.capabilities);
    final mcpServers = await McpStore().load();
    // MCP schemas join the request only after use_mcp activation this run
    // (ToolContext.activatedMcp); byName is rebuilt each step to match.
    var byName = <String, ToolDef>{};
    final baseByName = {for (final tool in baseTools) tool.name: tool};
    final device = await _deviceInfo();

    final memory = await MemoryStore().read();

    final executed = <Map<String, dynamic>>[];
    late final ToolContext ctx;
    ctx = ToolContext(
      settings: settings,
      confirm: hooks.confirm,
      elicit: hooks.elicit,
      storageRoot: device['storageRoot'] as String? ?? '/storage/emulated/0',
      isCancelled: hooks.isCancelled,
      recordedSteps: () => executed,
      mcpServers: mcpServers,
      runner: (name, args) async {
        if (name == 'run_macro' || name == 'save_macro') {
          return ToolResult.error('Macros cannot call other macros.');
        }
        // Macros replay built-in tools only: no macro->macro recursion.
        final tool = baseByName[name];
        if (tool == null) return ToolResult.error('Unknown tool: $name');
        // The runner (macros, self-test) respects the same session gate as
        // top-level dispatch — replayed screen steps need a started session.
        if (screenToolNames.contains(name) &&
            name != 'start_screen_control' &&
            !ctx.screenSession) {
          return ToolResult.error(
              'Screen control is not started. Call start_screen_control first.');
        }
        return tool.run(args, ctx);
      },
    );

    final wire = <Map<String, dynamic>>[];
    for (final message in history) {
      if (message.role == Role.assistant && message.streaming) continue;
      if (message.role == Role.assistant && message.isError) continue;
      if (message.role == Role.tool &&
          (isRunningText(message.text) || message.text.isEmpty)) {
        continue;
      }
      if (message.role == Role.assistant &&
          message.text.isEmpty &&
          message.toolCalls.isEmpty) {
        continue;
      }
      wire.add(message.toWire());
    }
    repairWire(wire);
    wire.insert(0, {
      'role': 'system',
      'content':
          buildSystemPrompt(settings, device, hooks.capabilities, memory),
    });

    var failed = false;
    var finalReply = '';
    AgentRunOutcome outcome() => AgentRunOutcome(
          failed: failed,
          cancelled: hooks.isCancelled(),
          screenSessionOpen: ctx.screenSession,
          stayedInApp: ctx.stayedInApp,
          finalReply: finalReply,
        );

    try {
      // Run-wide counters for the intent nudge and the batching hint.
      var intentNudges = 0;
      var lastToolError = false;
      var snapshotTurns = 0;
      var batchHintShown = false;

      for (var step = 0; settings.maxSteps <= 0 || step < settings.maxSteps; step++) {
        if (hooks.isCancelled()) return outcome();
        // Live settings per step: a mode/permission change made mid-run (or
        // by a queued message in this same run) applies from this batch.
        settings = await hooks.settings();
        ctx.settings = settings;
        // Batching hint, once: repeated snapshot-only turns usually mean the
        // model is walking a predictable flow one screenshot at a time.
        if (snapshotTurns >= 3 && !batchHintShown) {
          batchHintShown = true;
          wire.add({
            'role': 'user',
            'content':
                'You have taken several single-step screen reads this run. If the '
                'next steps are predictable from the labels you already saw, use '
                'drive_screen_control with tapText/waitFor steps in ONE call '
                'instead of snapshot-per-step turns.',
          });
        }

        hooks.setStatus(step == 0 ? 'thinking' : 'thinking (step ${step + 1})');
        final messageId = _newId();
        hooks.append(
            ChatMessage(id: messageId, role: Role.assistant, streaming: true));

        AssistantTurn turn;
        try {
          final prepared = _prepare(wire);
          final activeTools = [
            ...baseTools,
            ...mcpToolDefs(mcpServers, only: ctx.activatedMcp),
          ];
          byName = {for (final tool in activeTools) tool.name: tool};
          final toolSchemas = [for (final tool in activeTools) tool.schema];
          turn = await _askWithFallback(
            settings,
            prepared,
            toolSchemas,
            (delta) {
              hooks.update(messageId,
                  (message) => message.copyWith(text: message.text + delta));
            },
            (delta) {
              hooks.update(
                messageId,
                (message) =>
                    message.copyWith(reasoning: message.reasoning + delta),
              );
            },
          );
        } on LlmException catch (e) {
          failed = true;
          hooks.update(
            messageId,
            (message) => message.copyWith(
              text: message.text.isEmpty
                  ? e.message
                  : '${message.text}\n\n[stopped: ${e.message}]',
              isError: true,
              streaming: false,
            ),
          );
          hooks.setStatus(null);
          return outcome();
        }

        if (turn.finishReason == 'length' && turn.toolCalls.isEmpty) {
          failed = true;
          hooks.update(
            messageId,
            (message) => message.copyWith(
              text:
                  '${message.text}\n\n[the model hit its output limit mid-answer; '
                  'ask for a shorter reply or ask it to continue]',
              streaming: false,
              isError: true,
            ),
          );
          hooks.setStatus(null);
          return outcome();
        }

        final assistant = ChatMessage(
          id: messageId,
          role: Role.assistant,
          text: turn.text,
          reasoning: turn.reasoning,
          toolCalls: turn.toolCalls,
          usage: turn.usage,
        );
        hooks.update(messageId, (_) => assistant);
        debugPrint('agent turn step=$step model=${settings.model} finish=${turn.finishReason} '
            'calls=${turn.toolCalls.length} textLen=${turn.text.length} '
            'reasoningLen=${turn.reasoning.length}');
        wire.add(assistant.toWire());
        hooks.onChanged();

        if (turn.toolCalls.isNotEmpty) {
          // Progress forgives narration: the nudge cap bounds consecutive
          // narration-only turns, not a long drive that acts between them.
          intentNudges = 0;
          if (turn.toolCalls.any((c) => c.name == 'ui_snapshot')) {
            snapshotTurns++;
          }
        }
        if (turn.toolCalls.isEmpty) {
          // Narration-only cutoff: models sometimes end a turn announcing
          // the next action ("Tapping Gmail's add") with no tool call,
          // which silently ends the run mid-task. Nudge back instead —
          // bounded, so a genuine final answer still ends the run.
          if (intentNudges < 2 &&
              (_looksLikeIntent(turn.text) || lastToolError)) {
            intentNudges++;
            wire.add({
              'role': 'user',
              'content':
                  'You ended your turn with narration but no tool call, which stops the run. '
                  'If you intended to act, emit the tool call now. '
                  'Reply with plain text only when the task is actually finished '
                  'or you are asking the user a question.',
            });
            continue;
          }
          finalReply = turn.text;
          hooks.setStatus(null);
          return outcome();
        }

        // Images must arrive after every tool result of this turn, or providers
        // reject a user message sitting between tool responses.
        final imageMessages = <ChatMessage>[];
        final batchNotes = <String>[];

        for (final call in turn.toolCalls) {
          if (hooks.isCancelled()) return outcome();
          final rowId = _newId();
          final tool = byName[call.name];
          hooks.append(ChatMessage(
            id: rowId,
            role: Role.tool,
            toolCallId: call.id,
            toolName: call.name,
            toolArgs: call.arguments,
            text: 'running…',
          ));
          hooks.setStatus(call.name.replaceAll('_', ' '));

          ToolResult result;
          if (tool == null) {
            result = ToolResult.error('Unknown tool: ${call.name}');
          } else if (screenToolNames.contains(call.name) &&
              call.name != 'start_screen_control' &&
              !ctx.screenSession) {
            result = ToolResult.error(
                'Screen control is not started. Call start_screen_control first.');
          } else {
            if (screenToolNames.contains(call.name)) {
              Device.showControlIndicator(_humanToolLabel(call.name))
                  .ignore();
            }
            Map<String, dynamic> args;
            try {
              final decoded = call.arguments.trim().isEmpty
                  ? <String, dynamic>{}
                  : jsonDecode(call.arguments);
              args = decoded is Map
                  ? Map<String, dynamic>.from(decoded)
                  : <String, dynamic>{};
            } catch (e) {
              args = <String, dynamic>{};
              final limitHit = turn.finishReason == 'length';
              result = ToolResult.error(
                'Arguments were not valid JSON (${limitHit ? 'the reply was cut off by the output limit; '
                    'write smaller pieces' : e.toString()}).',
              );
              hooks.update(
                  rowId,
                  (message) =>
                      message.copyWith(text: result.content, isError: true));
              wire.add(ChatMessage(
                id: rowId,
                role: Role.tool,
                toolCallId: call.id,
                text: result.content,
              ).toWire());
              continue;
            }
            // run_command alone is detachable: the app reserves the row and
            // hands back a slot the user's Move-to-background can complete.
            // The loop runs one tool call at a time, so a single context
            // slot is safe; tests without the hook keep the plain call.
            Completer<int?>? commandDetach;
            if (call.name == 'run_command') {
              commandDetach = hooks.beginCommand?.call(rowId);
              ctx.commandDetach = commandDetach;
            }
            try {
              result = await tool.run(args, ctx);
            } on DeviceException catch (e) {
              result = ToolResult.error(e.message);
            } catch (e) {
              result = ToolResult.error('$e');
            } finally {
              if (commandDetach != null) ctx.commandDetach = null;
            }
            // Refused steps return ok('Cancelled…') — never record those: a
            // replay would execute an action the user explicitly declined.
            if (!result.isError &&
                !result.content.startsWith('Cancelled by the user')) {
              executed.add({'tool': call.name, 'args': args});
            }
            lastToolError = result.isError;
          }

          final text = result.content.length > 9000
              ? '${result.content.substring(0, 9000)}\n[truncated]'
              : result.content;
          hooks.update(
              rowId,
              (message) =>
                  message.copyWith(text: text, isError: result.isError));
          wire.add(ChatMessage(
            id: rowId,
            role: Role.tool,
            toolCallId: call.id,
            text: text,
          ).toWire());

          if (result.images.isNotEmpty) {
            final note = ChatMessage(
              id: _newId(),
              role: Role.user,
              text: '[image from ${call.name}]',
              images: result.images,
            );
            imageMessages.add(note);
          }
          hooks.onChanged();
        }

        for (final note in imageMessages) {
          hooks.append(note);
          wire.add(note.toWire());
        }

        // A message typed during the run lands between tool batches, which is
        // exactly where a human would interrupt.
        final injected = hooks.takeQueued?.call();
        if (injected != null) {
          wire.add(injected.toWire());
          hooks.onChanged();
        }

        for (final note in batchNotes) {
          // User role, not system: some providers reject system messages
          // anywhere but the head, exactly when a nudge fires.
          wire.add({'role': 'user', 'content': note});
        }

        if (hooks.isCancelled()) return outcome();
      }

      if (settings.maxSteps > 0) {
        failed = true;
        hooks.setStatus(null);
        hooks.append(ChatMessage(
          id: _newId(),
          role: Role.assistant,
          text:
              'Step limit reached (${settings.maxSteps}). Say "continue" and I will keep going.',
        ));
      }
      return outcome();
    } catch (e) {
      failed = true;
      hooks.setStatus(null);
      hooks.append(ChatMessage(
        id: _newId(),
        role: Role.assistant,
        text: 'Agent stopped: ${e is LlmException ? e.message : e}',
        isError: true,
      ));
      return outcome();
    } finally {
      if (!hooks.isCancelled()) hooks.setStatus(null);
    }
  }

  /// Tries the primary model, then each fallback, but only while nothing has
  /// been streamed yet: switching models mid-answer would splice two replies.
  Future<AssistantTurn> _askWithFallback(
    Settings settings,
    List<Map<String, dynamic>> messages,
    List<Map<String, dynamic>> tools,
    void Function(String delta) onDelta,
    void Function(String delta) onReasoning,
  ) async {
    final chain = <String>[
      settings.model,
      ...settings.fallbackModels
          .where((model) => model.isNotEmpty && model != settings.model),
    ];
    LlmException? last;
    for (var i = 0; i < chain.length; i++) {
      var emitted = false;
      try {
        return await LlmClient(settings.copyWith(model: chain[i]),
                sessionId: hooks.sessionId)
            .chat(
          messages: messages,
          tools: tools,
          onDelta: (delta) {
            emitted = true;
            onDelta(delta);
          },
          onReasoning: onReasoning,
        );
      } on LlmException catch (e) {
        last = e;
        final retryable = e.status == 429 || (e.status ?? 0) >= 500;
        if (!retryable || emitted || i == chain.length - 1) rethrow;
        hooks.setStatus('rate limited · trying ${chain[i + 1]}');
      }
    }
    throw last ?? LlmException('No model answered.');
  }

  Future<Map<String, dynamic>> _deviceInfo() async {
    try {
      return await Device.deviceInfo();
    } catch (_) {
      return const <String, dynamic>{};
    }
  }

  /// Cheap size control, cache-first: drop the oldest image messages
  /// whole, then drop whole messages from the oldest end. Every
  /// surviving message keeps its exact bytes and nothing is ever
  /// prepended, so the prefix the provider cached is still the prefix
  /// being sent.
  List<Map<String, dynamic>> _prepare(List<Map<String, dynamic>> wire) {
    if (wire.length <= 2) return wire;

    var chars = 0;
    for (final message in wire) {
      chars += jsonEncode(message).length;
    }
    if (chars < 700000 && wire.length < 200) return wire;

    // Images are most of the weight: keep only the newest two image
    // messages, dropping the older ones whole. Rewriting a survivor
    // here would invalidate the whole cached prefix.
    final imageIndexes = <int>[
      for (var i = 1; i < wire.length; i++)
        if (wire[i]['role'] == 'user' && wire[i]['content'] is List) i,
    ];
    var pruned = wire;
    if (imageIndexes.length > 2) {
      final oldest = imageIndexes.take(imageIndexes.length - 2).toSet();
      pruned = [
        for (var i = 0; i < wire.length; i++)
          if (!oldest.contains(i)) wire[i],
      ];
    }

    chars = 0;
    for (final message in pruned) {
      chars += jsonEncode(message).length;
    }
    if (chars < 400000 && pruned.length < 200) return pruned;

    // Phone chats do not need deep history, and providers on free tiers
    // charge every token every turn. Keep the recent tail; the cut only
    // ever removes whole messages from the oldest end, so what survives
    // is byte-identical to what a longer request would have carried.
    final system = wire.first;
    final kept = pruned.length <= 60
        ? pruned.sublist(1)
        : pruned.sublist(pruned.length - 60);
    repairWire(kept);
    _dropLeadingTools(kept);

    chars = 0;
    for (final message in kept) {
      chars += jsonEncode(message).length;
    }
    if (chars < 700000) return [system, ...kept];

    // Last resort: hard budget, newest messages win — but the latest
    // user turn and the newest tool result (with the assistant that
    // called it) always ride along, whatever they cost.
    var floor = kept.length;
    for (var i = kept.length - 1; i >= 0; i--) {
      if (kept[i]['role'] == 'user') {
        floor = i;
        break;
      }
    }
    for (var i = kept.length - 1; i >= 0; i--) {
      final message = kept[i];
      if (message['role'] == 'assistant' &&
          message['tool_calls'] is List &&
          (message['tool_calls'] as List).isNotEmpty) {
        floor = min(floor, i);
        break;
      }
    }
    final small = <Map<String, dynamic>>[];
    var budget = 0;
    for (var i = kept.length - 1; i >= 0; i--) {
      final size = jsonEncode(kept[i]).length;
      if (i < floor && budget + size > 400000) break;
      small.insert(0, kept[i]);
      budget += size;
    }
    repairWire(small);
    _dropLeadingTools(small);
    return [system, ...small];
  }

  /// Removes tool results whose assistant tool_calls message was cut off
  /// at the head of a trimmed list; providers reject a leading orphan.
  static void _dropLeadingTools(List<Map<String, dynamic>> wire) {
    while (wire.isNotEmpty && wire.first['role'] == 'tool') {
      wire.removeAt(0);
    }
  }
}
