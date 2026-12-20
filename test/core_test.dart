// Dart - test/core_test.dart - pure-Dart checks for the wire format and stream parser
import 'dart:convert';

import 'package:flutter_test/flutter_test.dart';
import 'package:mobile_agent/core/agent.dart';
import 'package:mobile_agent/core/llm.dart';
import 'package:mobile_agent/core/models.dart';
import 'package:mobile_agent/core/permissions.dart';
import 'package:mobile_agent/core/prompts.dart';
import 'package:mobile_agent/core/runtime_config.dart';
import 'package:mobile_agent/core/settings.dart';
import 'package:mobile_agent/core/tools.dart';

void main() {
  group('StreamAccumulator', () {
    test('joins content deltas', () {
      final acc = StreamAccumulator();
      acc.feed({
        'choices': [
          {
            'delta': {'content': 'Hel'},
          },
        ],
      });
      acc.feed({
        'choices': [
          {
            'delta': {'content': 'lo'},
          },
        ],
      });
      final turn = acc.build();
      expect(turn.text, 'Hello');
      expect(turn.toolCalls, isEmpty);
    });

    test('assembles partial tool calls by index', () {
      final acc = StreamAccumulator();
      acc.feed({
        'choices': [
          {
            'delta': {
              'tool_calls': [
                {
                  'index': 0,
                  'id': 'call_a',
                  'function': {'name': 'list_dir', 'arguments': '{"path"'},
                },
              ],
            },
          },
        ],
      });
      acc.feed({
        'choices': [
          {
            'delta': {
              'tool_calls': [
                {
                  'index': 0,
                  'function': {'arguments': ':"~/DCIM"}'},
                },
              ],
            },
          },
        ],
      });
      final turn = acc.build();
      expect(turn.toolCalls, hasLength(1));
      expect(turn.toolCalls.first.id, 'call_a');
      expect(turn.toolCalls.first.name, 'list_dir');
      expect(jsonDecode(turn.toolCalls.first.arguments), {'path': '~/DCIM'});
    });

    test('captures usage and finish reason', () {
      final acc = StreamAccumulator();
      acc.feed({
        'choices': [
          {'delta': <String, dynamic>{}, 'finish_reason': 'stop'},
        ],
        'usage': {'prompt_tokens': 12, 'completion_tokens': 7},
      });
      final turn = acc.build();
      expect(turn.finishReason, 'stop');
      expect(turn.usage?.prompt, 12);
      expect(turn.usage?.total, 19);
    });
  });

  group('wire format', () {
    test('assistant tool call keeps empty content as null', () {
      final message = ChatMessage(
        id: 'm1',
        role: Role.assistant,
        toolCalls: const [
          ToolCall(id: 'c1', name: 'tap', arguments: '{"x":1,"y":2}'),
        ],
      );
      final wire = message.toWire();
      expect(wire['role'], 'assistant');
      expect(wire['content'], isNull);
      expect((wire['tool_calls'] as List).length, 1);
    });

    test('an edited user message survives a json round trip', () {
      final message = ChatMessage(
        id: 'm3',
        role: Role.user,
        text: 'revised',
        edited: true,
        reasoning: 'why not',
      );
      final restored = ChatMessage.fromJson(
        Map<String, dynamic>.from(jsonDecode(jsonEncode(message.toJson())) as Map),
      );
      expect(restored.edited, isTrue);
      expect(restored.text, 'revised');
      expect(restored.reasoning, 'why not');
    });

    test('user message with image becomes a content array', () {      final message = ChatMessage(
        id: 'm2',
        role: Role.user,
        text: 'look',
        images: const [Attachment(base64: 'AAAA', label: 'shot.jpg')],
      );
      final wire = message.toWire();
      final parts = wire['content'] as List;
      expect(parts.first['type'], 'text');
      expect(parts.last['type'], 'image_url');
      expect(parts.last['image_url']['url'], startsWith('data:image/jpeg;base64,'));
    });

    test('tool message carries the call id', () {
      final message = ChatMessage(id: 'm3', role: Role.tool, toolCallId: 'c1', text: 'ok');
      expect(message.toWire(), {'role': 'tool', 'tool_call_id': 'c1', 'content': 'ok'});
    });

    test('round trips through json', () {
      final message = ChatMessage(
        id: 'm4',
        role: Role.assistant,
        text: 'done',
        usage: const Usage(prompt: 3, completion: 2),
      );
      final restored = ChatMessage.fromJson(
        Map<String, dynamic>.from(jsonDecode(jsonEncode(message.toJson())) as Map),
      );
      expect(restored.text, 'done');
      expect(restored.usage?.total, 5);
      expect(restored.role, Role.assistant);
    });

    test('Usage.fromJson parses the cached/reasoning/cost blocks', () {
      // The exact shape the OpenCode Go endpoint reports today.
      final usage = Usage.fromJson(const {
        'prompt_tokens': 1532,
        'completion_tokens': 5,
        'prompt_tokens_details': {'cached_tokens': 1408},
        'completion_tokens_details': {'reasoning_tokens': 5},
        'cost': 0,
        'opencode': {
          'billing_source': 'go',
          'list_cost': 0.0002328,
          'allowance': 0.00013968,
          'tokens': {
            'input': 1532,
            'output': 5,
            'reasoning': 5,
            'cache_read': 1408,
            'cache_write_5m': 0,
            'cache_write_1h': 0,
          },
        },
      });
      expect(usage.prompt, 1532);
      expect(usage.completion, 5);
      expect(usage.cached, 1408);
      expect(usage.reasoning, 5);
      expect(usage.listCost, closeTo(0.0002328, 1e-9));
      expect(usage.allowance, closeTo(0.00013968, 1e-9));
      expect(usage.cachePercent, 92);
    });

    test('Usage.fromJson without the detail blocks stays all-zero', () {
      final bare = Usage.fromJson(const {
        'prompt_tokens': 12,
        'completion_tokens': 3,
      });
      expect(bare.prompt, 12);
      expect(bare.completion, 3);
      expect(bare.cached, 0);
      expect(bare.reasoning, 0);
      expect(bare.listCost, 0);
      expect(bare.allowance, 0);
      expect(bare.cachePercent, 0);

      // Old persisted messages: the shorthand keys only, or nothing.
      final persisted = Usage.fromJson(const {'prompt': 9, 'completion': 1});
      expect(persisted.prompt, 9);
      expect(persisted.cached, 0);
      expect(Usage.fromJson(const {}).total, 0);
    });

    test('Usage keeps cached/reasoning/cost across a json round trip', () {
      final usage = Usage.fromJson(const {
        'prompt_tokens': 1532,
        'completion_tokens': 5,
        'prompt_tokens_details': {'cached_tokens': 1408},
        'completion_tokens_details': {'reasoning_tokens': 5},
        'opencode': {'list_cost': 0.0002328, 'allowance': 0.00013968},
      });
      final restored = Usage.fromJson(
        Map<String, dynamic>.from(jsonDecode(jsonEncode(usage.toJson()))),
      );
      expect(restored.cached, 1408);
      expect(restored.reasoning, 5);
      expect(restored.listCost, closeTo(0.0002328, 1e-9));
      expect(restored.allowance, closeTo(0.00013968, 1e-9));
      expect(restored.cachePercent, 92);
      // Zero fields never bloat the persisted form.
      expect(const Usage().toJson(), {'prompt': 0, 'completion': 0});
    });

    test('cache percentage maths', () {
      // The measured pair: 1408 of 1532 served from the cache.
      expect(cachePercentOf(1408, 1532), 92);
      // The usage-screen example: 198k of 214k.
      expect(cachePercentOf(198000, 214000), 93);
      // Fully cached, over-cached and empty cases.
      expect(cachePercentOf(4200, 4200), 100);
      expect(cachePercentOf(5000, 4200), 100);
      expect(cachePercentOf(0, 4200), 0);
      expect(cachePercentOf(1408, 0), 0);
    });
  });

  group('paths', () {
    const root = '/storage/emulated/0';

    test('expands ~ and sdcard', () {
      expect(resolvePath('~', root), root);
      expect(resolvePath('~/DCIM', root), '$root/DCIM');
      expect(resolvePath('/sdcard/Download', root), '$root/Download');
    });

    test('keeps absolute paths inside the root, refuses outside ones', () {
      expect(resolvePath('/storage/emulated/0/DCIM/x.jpg', root),
          '$root/DCIM/x.jpg');
      expect(resolvePath('notes.txt', root), '$root/notes.txt');
      expect(() => resolvePath('/system/build.prop', root),
          throwsFormatException);
    });
  });

  group('wire repair', () {
    test('fills in tool results that are missing', () {
      final wire = <Map<String, dynamic>>[
        {'role': 'user', 'content': 'hi'},
        {
          'role': 'assistant',
          'content': null,
          'tool_calls': [
            {
              'id': 'a',
              'type': 'function',
              'function': {'name': 'list_dir', 'arguments': '{}'},
            },
            {
              'id': 'b',
              'type': 'function',
              'function': {'name': 'tap', 'arguments': '{}'},
            },
          ],
        },
        {'role': 'tool', 'tool_call_id': 'a', 'content': 'ok'},
      ];
      Agent.repairWire(wire);
      final toolIds = [
        for (final message in wire)
          if (message['role'] == 'tool') message['tool_call_id'],
      ];
      expect(toolIds, ['a', 'b']);
      expect(wire.length, 4);
    });
  });

  group('path safety', () {
    const root = '/storage/emulated/0';

    test('refuses to climb out of the storage root', () {
      expect(() => resolvePath('/../..', root), throwsFormatException);
      // ".." that stays inside the root resolves; climbing out throws.
      expect(resolvePath('~/DCIM/..', root), root);
      expect(() => resolvePath('~/../../', root), throwsFormatException);
    });

    test('normalises dot segments inside the root', () {
      expect(resolvePath('~/DCIM/../Download/./x.txt', root), '$root/Download/x.txt');
    });
  });

  group('runtime overrides', () {
    test('accepts strings for numbers and rejects junk', () {
      final applied = RuntimeConfig.apply(Settings(), {
        'maxSteps': '12',
        'vision': 'true',
        'model': 'x/y',
        'maxStepsBogus': 5,
      });
      expect(applied.maxSteps, 12);
      expect(applied.vision, isTrue);
      expect(applied.model, 'x/y');
    });

    test('cannot turn off the safety flags from the writable file', () {
      final base = Settings(allowWrites: false, confirmDestructive: true);
      final applied = RuntimeConfig.apply(base, {
        'allowWrites': 'true',
        'confirmDestructive': false,
        'autoApproveShell': true,
      });
      expect(applied.allowWrites, isFalse);
      expect(applied.confirmDestructive, isTrue);
      expect(applied.autoApproveShell, isFalse);
    });

    test('clamps absurd step counts', () {
      final applied = RuntimeConfig.apply(Settings(), {'maxSteps': 100000});
      expect(applied.maxSteps, 10000);
    });

    test('zero means no step limit', () {
      final applied = RuntimeConfig.apply(Settings(), {'maxSteps': 0});
      expect(applied.maxSteps, 0);
    });
  });

  group('html to text', () {
    test('drops scripts and styles, keeps structure', () {
      const html = '''
<html><head><title>T</title><style>p{color:red}</style></head>
<body><script>alert(1)</script><h1>Hello</h1><p>World &amp; friends</p>
<ul><li>one</li><li>two</li></ul></body></html>''';
      final text = htmlToText(html);
      expect(text.contains('alert'), isFalse);
      expect(text.contains('color:red'), isFalse);
      expect(text.contains('Hello'), isTrue);
      expect(text.contains('World & friends'), isTrue);
      expect(text.contains('- one'), isTrue);
      expect(text.contains('<'), isFalse);
    });
  });

  group('screenshot capability', () {    test('drops screenshot when the platform cannot take one', () {
      final tools = buildTools(capabilities: {'screenControl': true, 'screenshots': false});
      expect(tools.any((t) => t.name == 'screenshot'), isFalse);
      expect(tools.any((t) => t.name == 'screen_ui'), isTrue);
    });
  });

  group('settings', () {
    test('survives a json round trip', () {
      final settings = Settings(
        baseUrl: 'https://example.test/v1',
        model: 'some/model',
        temperature: 0.2,
        maxSteps: 12,
        vision: true,
        permissionMode: PermissionMode.auto,
        effortByModel: const {'some/model': 'high'},
      );
      final restored = Settings.fromJson(
        Map<String, dynamic>.from(jsonDecode(jsonEncode(settings.toJson())) as Map),
      );
      expect(restored.baseUrl, 'https://example.test/v1');
      expect(restored.model, 'some/model');
      expect(restored.temperature, 0.2);
      expect(restored.maxSteps, 12);
      expect(restored.vision, isTrue);
      expect(restored.permissionMode, PermissionMode.auto);
      expect(restored.effortFor('some/model'), 'high');
    });

    test('the old boolean still migrates to a permission mode', () {
      final restored = Settings.fromJson({'autoApproveShell': true});
      expect(restored.permissionMode, PermissionMode.unrestricted);
      final manual = Settings.fromJson({});
      expect(manual.permissionMode, PermissionMode.manual);
    });

    test('permission mode cannot be changed from agent-config.json', () {
      final base = Settings(permissionMode: PermissionMode.manual);
      final applied = RuntimeConfig.apply(base, {
        'permissionMode': 'unrestricted',
        'autoApproveShell': true,
      });
      expect(applied.permissionMode, PermissionMode.manual);
    });

    test('manual and unrestricted gates are decided locally', () async {
      final manual = Settings(permissionMode: PermissionMode.manual);
      expect(
        await PermissionGate.shouldAsk(manual, 'rm -rf ~/x', flaggedByPattern: true),
        isTrue,
      );
      final open = Settings(permissionMode: PermissionMode.unrestricted);
      expect(
        await PermissionGate.shouldAsk(open, 'rm -rf ~/x', flaggedByPattern: true),
        isFalse,
      );
      final off = Settings(
        permissionMode: PermissionMode.manual,
        confirmDestructive: false,
      );
      expect(
        await PermissionGate.shouldAsk(off, 'rm -rf ~/x', flaggedByPattern: true),
        isFalse,
      );
    });

    test('tool schemas are valid function definitions', () {
      final tools = buildTools();
      expect(tools.length, greaterThan(15));
      for (final tool in tools) {
        final schema = tool.schema;
        expect(schema['type'], 'function');
        final fn = schema['function'] as Map<String, dynamic>;
        expect(fn['name'], tool.name);
        expect(fn['parameters']['type'], 'object');
      }
    });

    test('screen tools disappear without the capability', () {
      final tools = buildTools(capabilities: {'screenControl': false});
      expect(tools.any((t) => screenToolNames.contains(t.name)), isFalse);
      expect(tools.any((t) => t.name == 'list_dir'), isTrue);
    });

    test('open_app stays available without screen control', () {
      final tools = buildTools(capabilities: {'screenControl': false});
      expect(tools.any((t) => t.name == 'open_app'), isTrue);
      expect(tools.any((t) => t.name == 'list_apps'), isTrue);
    });

    test('open_app hides when the bridge has no apps capability', () {
      final tools = buildTools(capabilities: {'screenControl': true, 'apps': false});
      expect(tools.any((t) => t.name == 'open_app'), isFalse);
      expect(tools.any((t) => t.name == 'list_apps'), isFalse);
    });

    test('system prompt lists open_app outside the screen-control gate', () {
      final prompt = buildSystemPrompt(Settings(), const {});
      final gateLine = prompt.split('\n').firstWhere(
          (line) => line.contains('call start_screen_control before any screen tool'));
      expect(gateLine, isNot(contains('open_app')));
      expect(prompt, contains('open_app launches an app'));
    });
  });
}
