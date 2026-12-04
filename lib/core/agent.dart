// Dart - lib/core/agent.dart - the tool loop
import 'dart:convert';
import 'dart:math';

import 'bridge.dart';
import 'llm.dart';
import 'memory.dart';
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
    required this.isCancelled,
    required this.onChanged,
    this.sessionId,
    this.capabilities = const {'screenControl': true},
    this.takeQueued,
  });

  final Future<Settings> Function() settings;
  final void Function(ChatMessage message) append;
  final void Function(String id, ChatMessage Function(ChatMessage) change)
      update;
  final void Function(String? status) setStatus;
  final Future<bool> Function(String title, String body) confirm;
  final bool Function() isCancelled;
  final void Function() onChanged;
  final String? sessionId;
  final Map<String, bool> capabilities;

  /// Pulls a message the user typed while this run was live. The app has
  /// already added it to the transcript; the engine only feeds it to the model.
  final ChatMessage? Function()? takeQueued;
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

  /// Cheap content fingerprint. Same bytes -> same string, so a tool that keeps
  /// answering the same thing is visible without keeping the whole output.
  static String _digest(String text) {
    var hash = 0x811c9dc5;
    for (final unit in text.codeUnits) {
      hash ^= unit;
      hash = (hash * 0x01000193) & 0x7fffffff;
    }
    return '${hash.toRadixString(16)}:${text.length}';
  }

  /// True when the tail of [recent] repeats a 2- or 3-call cycle three times.
  static List<String>? _cycle(List<String> recent) {
    for (final period in const [2, 3]) {
      if (recent.length < period * 3) continue;
      final tail = recent.sublist(recent.length - period * 3);
      var same = true;
      for (var i = period; i < tail.length; i++) {
        if (tail[i] != tail[i - period]) {
          same = false;
          break;
        }
      }
      if (same) return tail.sublist(0, period);
    }
    return null;
  }

  static String _shortCall(String signature) {
    final split = signature.indexOf(':');
    if (split <= 0) return signature;
    final args = signature.substring(split + 1);
    final short = args.length > 40 ? '${args.substring(0, 40)}…' : args;
    return '${signature.substring(0, split)} $short';
  }

  Future<void> run(List<ChatMessage> history) async {
    final settings = await hooks.settings();
    final tools = buildTools(capabilities: hooks.capabilities);
    final byName = {for (final tool in tools) tool.name: tool};
    final device = await _deviceInfo();

    final memory = await MemoryStore().read();

    final executed = <Map<String, dynamic>>[];
    late final ToolContext ctx;
    ctx = ToolContext(
      settings: settings,
      confirm: hooks.confirm,
      storageRoot: device['storageRoot'] as String? ?? '/storage/emulated/0',
      isCancelled: hooks.isCancelled,
      recordedSteps: () => executed,
      runner: (name, args) async {
        if (name == 'run_macro' || name == 'save_macro') {
          return ToolResult.error('Macros cannot call other macros.');
        }
        final tool = byName[name];
        if (tool == null) return ToolResult.error('Unknown tool: $name');
        return tool.run(args, ctx);
      },
    );

    final wire = <Map<String, dynamic>>[];
    for (final message in history) {
      if (message.role == Role.assistant && message.streaming) continue;
      if (message.role == Role.assistant && message.isError) continue;
      if (message.role == Role.tool &&
          (message.text == 'running…' || message.text.isEmpty)) {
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

    try {
      // Run-wide progress tracking. A model that loops usually does it across
      // steps, not inside one batch, so these live outside the step loop:
      //   callCounts      identical call with identical arguments
      //   stalledResults  identical call returning byte-identical output
      //   recentCalls     tail used to spot A-B-A-B oscillation
      //   unchangedScreens several screen reads in a row with the same pixels
      final callCounts = <String, int>{};
      final resultDigests = <String, String>{};
      final stalledResults = <String, int>{};
      final recentCalls = <String>[];
      var unchangedScreens = 0;
      var nudges = 0;
      String? previousScreenDigest;

      for (var step = 0; settings.maxSteps <= 0 || step < settings.maxSteps; step++) {
        // Hard ceiling even in unlimited mode: a looping model must not bill forever.
        if (step >= 10000) {
          hooks.setStatus(null);
          hooks.append(ChatMessage(
            id: _newId(),
            role: Role.assistant,
            text: 'Stopped after 10000 steps. Say "continue" if it should keep going.',
            isError: true,
          ));
          return;
        }
        if (hooks.isCancelled()) return;

        hooks.setStatus(step == 0 ? 'thinking' : 'thinking (step ${step + 1})');
        final messageId = _newId();
        hooks.append(
            ChatMessage(id: messageId, role: Role.assistant, streaming: true));

        AssistantTurn turn;
        try {
          final prepared = _prepare(wire);
          final toolSchemas = [for (final tool in tools) tool.schema];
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
          return;
        }

        if (turn.finishReason == 'length' && turn.toolCalls.isEmpty) {
          hooks.update(
            messageId,
            (message) => message.copyWith(
              text:
                  '${message.text}\n\n[the model hit its output limit mid-answer; '
                  'raise Max tokens in Settings or ask for a shorter reply]',
              streaming: false,
              isError: true,
            ),
          );
          hooks.setStatus(null);
          return;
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
        wire.add(assistant.toWire());
        hooks.onChanged();

        if (turn.toolCalls.isEmpty) {
          hooks.setStatus(null);
          return;
        }

        // Images must arrive after every tool result of this turn, or providers
        // reject a user message sitting between tool responses.
        final imageMessages = <ChatMessage>[];
        final batchNotes = <String>[];
        var stopBecause = '';

        for (final call in turn.toolCalls) {
          if (hooks.isCancelled()) return;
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
          } else {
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
            try {
              result = await tool.run(args, ctx);
            } on DeviceException catch (e) {
              result = ToolResult.error(e.message);
            } catch (e) {
              result = ToolResult.error('$e');
            }
            if (!result.isError) {
              executed.add({'tool': call.name, 'args': args});
            }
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

          // Loop detection: identical calls, identical results, A-B-A-B
          // oscillation, and screens that stop changing. Nudge a few times,
          // then stop rather than burn steps and tokens.
          final signature = '${call.name}:${call.arguments.trim()}';
          final digest = _digest(text);
          final previous = resultDigests[signature];
          final sameResult = previous != null && previous == digest;
          resultDigests[signature] = digest;
          callCounts[signature] = (callCounts[signature] ?? 0) + 1;
          final seen = callCounts[signature]!;
          stalledResults[signature] =
              sameResult ? (stalledResults[signature] ?? 0) + 1 : 0;
          recentCalls.add(signature);
          if (recentCalls.length > 12) recentCalls.removeAt(0);

          if (call.name == 'screen_ui' ||
              call.name == 'ui_snapshot' ||
              call.name == 'screenshot') {
            unchangedScreens =
                previousScreenDigest == digest ? unchangedScreens + 1 : 0;
            previousScreenDigest = digest;
          }

          final cycle = _cycle(recentCalls);
          final stalled = stalledResults[signature] ?? 0;

          if (seen >= 6) {
            stopBecause = 'the identical call ${call.name} ran $seen times';
          } else if (stalled >= 4) {
            stopBecause =
                '${call.name} returned the same output $stalled times in a row';
          } else if (unchangedScreens >= 4) {
            stopBecause =
                'the screen stayed the same across $unchangedScreens reads';
          } else if (cycle != null && nudges >= 2) {
            stopBecause =
                'you kept alternating ${cycle.map(_shortCall).join(' → ')}';
          }

          if (stopBecause.isEmpty) {
            String? nudge;
            if (seen == 3) {
              nudge = 'You have made the identical call ${call.name} three '
                  'times and nothing changed. Read the result, then do '
                  'something different or say what is blocking you.';
            } else if (stalled == 2) {
              nudge = '${call.name} returned the same thing twice in a row. '
                  'Repeating it cannot change the answer: work out why, use a '
                  'different tool, or ask the user.';
            } else if (unchangedScreens == 2) {
              nudge = 'The screen is unchanged before and after your last '
                  'actions. The tap probably missed or the app is stuck. Read '
                  'screen_ui, choose a different element, or press back — do '
                  'not tap the same coordinates again.';
            } else if (cycle != null) {
              nudge = 'You are alternating '
                  '${cycle.map(_shortCall).join(' → ')}. That is a loop, not '
                  'progress. Decide, then do one thing that moves the task '
                  'forward.';
            }
            if (nudge != null) {
              if (nudges >= 3) {
                stopBecause = 'it kept looping after three warnings';
              } else {
                nudges++;
                batchNotes.add(nudge);
              }
            }
          }

          if (stopBecause.isNotEmpty) break;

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

        if (stopBecause.isNotEmpty) {
          hooks.setStatus(null);
          hooks.append(ChatMessage(
            id: _newId(),
            role: Role.assistant,
            text: 'Stopped: $stopBecause. Tell me what should change and I '
                'will take another run at it.',
            isError: true,
          ));
          return;
        }

        // A message typed during the run lands between tool batches, which is
        // exactly where a human would interrupt.
        final injected = hooks.takeQueued?.call();
        if (injected != null) {
          wire.add(injected.toWire());
          hooks.onChanged();
        }

        for (final note in batchNotes) {
          wire.add({'role': 'system', 'content': note});
        }

        if (hooks.isCancelled()) return;
      }

      if (settings.maxSteps > 0) {
        hooks.setStatus(null);
        hooks.append(ChatMessage(
          id: _newId(),
          role: Role.assistant,
          text:
              'Step limit reached (${settings.maxSteps}). Say "continue" and I will keep going.',
        ));
      }
    } catch (e) {
      hooks.setStatus(null);
      hooks.append(ChatMessage(
        id: _newId(),
        role: Role.assistant,
        text: 'Agent stopped: ${e is LlmException ? e.message : e}',
        isError: true,
      ));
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
