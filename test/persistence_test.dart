// Dart - test/persistence_test.dart - storage, migration and corruption handling
//
// Host-only: path_provider is stubbed on the plugins.flutter.io/path_provider
// channel (the default MethodChannelPathProvider is what runs under flutter
// test, so the channel stub is enough) and shared_preferences uses its
// in-memory mock. Everything lands in a fresh temp directory per test.
import 'dart:convert';
import 'dart:io';

import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:mobile_agent/core/memory.dart';
import 'package:mobile_agent/core/models.dart';
import 'package:mobile_agent/core/runtime_config.dart';
import 'package:mobile_agent/core/settings.dart';
import 'package:mobile_agent/core/store.dart';
import 'package:shared_preferences/shared_preferences.dart';

// Mirrors the private key in SettingsStore; keep in sync if it ever changes.
const _settingsKey = 'mobile_agent.settings.v2';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  Directory supportDir = Directory.systemTemp.createTempSync('persist_');

  void pointSupportAt(Directory dir) {
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(
      const MethodChannel('plugins.flutter.io/path_provider'),
      (call) async {
        if (call.method == 'getApplicationSupportDirectory') return dir.path;
        return null;
      },
    );
  }

  setUp(() async {
    supportDir = await Directory.systemTemp.createTemp('persist_test_');
    pointSupportAt(supportDir);
    SharedPreferences.setMockInitialValues(<String, Object>{});
  });

  tearDown(() async {
    if (await supportDir.exists()) await supportDir.delete(recursive: true);
  });

  group('settings', () {
    test('every field survives a json round trip', () {
      final settings = Settings(
        provider: 'openrouter',
        baseUrl: 'https://example.test/v1',
        apiKey: 'sk-test',
        model: 'vendor/model-a',
        temperature: 0.7,
        maxTokens: 2048,
        maxSteps: 25,
        stream: false,
        allowWrites: false,
        confirmDestructive: false,
        permissionMode: PermissionMode.auto,
        returnToChatMode: ReturnToChatMode.never,
        classifierModel: 'classifier/model',
        showToolDetails: true,
        vision: false,
        onboarded: true,
        systemPrompt: 'be brief',
        fallbackModels: const ['vendor/model-b'],
        keys: const {'openrouter': 'sk-stored', 'opencode': 'sk-old'},
        recentModels: const ['vendor/model-a', 'vendor/model-b'],
        favoriteModels: const ['vendor/model-b'],
        effortByModel: const {'vendor/model-a': 'high'},
      );

      final restored = Settings.fromJson(
        Map<String, dynamic>.from(
            jsonDecode(jsonEncode(settings.toJson())) as Map),
      );

      expect(restored.provider, 'openrouter');
      expect(restored.baseUrl, 'https://example.test/v1');
      expect(restored.apiKey, 'sk-test');
      expect(restored.model, 'vendor/model-a');
      expect(restored.temperature, 0.7);
      expect(restored.maxTokens, 2048);
      expect(restored.maxSteps, 25);
      expect(restored.stream, isFalse);
      expect(restored.allowWrites, isFalse);
      expect(restored.confirmDestructive, isFalse);
      expect(restored.permissionMode, PermissionMode.auto);
      expect(restored.returnToChatMode, ReturnToChatMode.never);
      expect(restored.classifierModel, 'classifier/model');
      expect(restored.showToolDetails, isTrue);
      expect(restored.vision, isFalse);
      expect(restored.onboarded, isTrue);
      expect(restored.systemPrompt, 'be brief');
      expect(restored.fallbackModels, ['vendor/model-b']);
      expect(restored.keys, {
        'openrouter': 'sk-stored',
        'opencode': 'sk-old',
      });
      expect(restored.recentModels, ['vendor/model-a', 'vendor/model-b']);
      expect(restored.favoriteModels, ['vendor/model-b']);
      expect(restored.effortByModel, {'vendor/model-a': 'high'});
      expect(restored.effortFor('vendor/model-a'), 'high');
      // autoApproveShell stays a readable alias of the mode, not a field.
      expect(restored.autoApproveShell, isFalse);
    });

    test('unknown keys are ignored', () {
      final restored = Settings.fromJson({
        'model': 'vendor/model-a',
        'totallyUnknownField': 42,
        'permissionMode': 'no_such_mode',
        'returnToChatMode': 'no_such_mode',
        'keys': {'p': 'k', 'badEntry': 5},
        'effortByModel': {'m': 'low', 'badEntry': 7},
        'fallbackModels': ['ok/model', 42, '', '  '],
        'recentModels': ['ok/model', 42],
      });
      expect(restored.model, 'vendor/model-a');
      // An unknown mode name falls back to manual, not a throw.
      expect(restored.permissionMode, PermissionMode.manual);
      expect(restored.returnToChatMode, ReturnToChatMode.auto);
      expect(restored.keys, {'p': 'k'});
      expect(restored.effortByModel, {'m': 'low'});
      expect(restored.fallbackModels, ['ok/model']);
      expect(restored.recentModels, ['ok/model']);
    });

    test('legacy autoApproveShell boolean migrates to a permission mode', () {
      expect(Settings.fromJson({'autoApproveShell': true}).permissionMode,
          PermissionMode.unrestricted);
      expect(Settings.fromJson({'autoApproveShell': false}).permissionMode,
          PermissionMode.manual);
      expect(Settings.fromJson({}).permissionMode, PermissionMode.manual);
      // An explicit mode wins over the stale boolean.
      expect(
        Settings.fromJson({
          'permissionMode': 'auto',
          'autoApproveShell': true,
        }).permissionMode,
        PermissionMode.auto,
      );
    });

    test('a corrupt saved blob falls back to defaults without throwing',
        () async {
      SharedPreferences.setMockInitialValues(
          {_settingsKey: '{"baseUrl": "https://x", "model": '});
      final loaded = await SettingsStore().load();
      expect(loaded.baseUrl, Settings.defaultBaseUrl);
      expect(loaded.model, Settings.defaultModel);
      expect(loaded.permissionMode, PermissionMode.manual);
      expect(loaded.effortByModel, isEmpty);
    });

    test('settings store round trips through prefs', () async {
      final store = SettingsStore();
      await store.save(Settings(
        baseUrl: 'https://saved.test/v1',
        model: 'saved/model',
        permissionMode: PermissionMode.unrestricted,
      ));
      final loaded = await store.load();
      expect(loaded.baseUrl, 'https://saved.test/v1');
      expect(loaded.model, 'saved/model');
      expect(loaded.permissionMode, PermissionMode.unrestricted);
    });
  });

  group('runtime config', () {
    test('apply never takes the security fields from the file', () {
      final base = Settings(
        allowWrites: false,
        confirmDestructive: true,
        permissionMode: PermissionMode.manual,
        returnToChatMode: ReturnToChatMode.never,
        classifierModel: 'gate/model',
        showToolDetails: true,
      );
      final applied = RuntimeConfig.apply(base, {
        'allowWrites': true,
        'confirmDestructive': 'false',
        'permissionMode': 'unrestricted',
        'returnToChatMode': 'always',
        'autoApproveShell': 'yes',
        'classifierModel': 'evil/model',
        'showToolDetails': false,
        'onboarded': false,
        'provider': 'evil',
        'apiKey': 'evil',
        'keys': {'evil': 'evil'},
        'fallbackModels': ['evil/model'],
        'recentModels': ['evil/model'],
        'favoriteModels': ['evil/model'],
        'effortByModel': {'evil/model': 'max'},
      });
      expect(applied.allowWrites, isFalse);
      expect(applied.confirmDestructive, isTrue);
      expect(applied.permissionMode, PermissionMode.manual);
      expect(applied.returnToChatMode, ReturnToChatMode.never);
      expect(applied.classifierModel, 'gate/model');
      expect(applied.showToolDetails, isTrue);
      expect(applied.onboarded, base.onboarded);
      expect(applied.provider, base.provider);
      expect(applied.apiKey, base.apiKey);
      expect(applied.keys, base.keys);
      expect(applied.fallbackModels, base.fallbackModels);
      expect(applied.recentModels, base.recentModels);
      expect(applied.favoriteModels, base.favoriteModels);
      expect(applied.effortByModel, base.effortByModel);
    });

    test('read tolerates a missing, empty and garbage file', () async {
      expect(await RuntimeConfig.read(), isEmpty);

      final file = await RuntimeConfig.file();
      await file.parent.create(recursive: true);
      await file.writeAsString('   ');
      expect(await RuntimeConfig.read(), isEmpty);

      await file.writeAsString('{not json at all');
      expect(await RuntimeConfig.read(), isEmpty);

      // A json scalar is not an override map either.
      await file.writeAsString('"just a string"');
      expect(await RuntimeConfig.read(), isEmpty);
    });

    test('write merges a patch and keeps existing keys', () async {
      await RuntimeConfig.write({'model': 'patched/model', 'maxSteps': 7});
      await RuntimeConfig.write({'maxSteps': 12, 'systemPrompt': 'hi'});
      final read = await RuntimeConfig.read();
      expect(read, {
        'model': 'patched/model',
        'maxSteps': 12,
        'systemPrompt': 'hi',
      });
      // The file on disk is readable indented json, not a binary blob.
      final raw = await (await RuntimeConfig.file()).readAsString();
      expect(jsonDecode(raw), read);
    });

    test('clear removes the file and is safe when it is absent', () async {
      await RuntimeConfig.write({'model': 'x'});
      expect((await RuntimeConfig.file()).existsSync(), isTrue);
      await RuntimeConfig.clear();
      expect((await RuntimeConfig.file()).existsSync(), isFalse);
      await RuntimeConfig.clear(); // no throw on a second clear
      expect(await RuntimeConfig.read(), isEmpty);
    });

    test('apply still applies the allowed knobs from the file', () {
      final applied = RuntimeConfig.apply(Settings(), {
        'model': 'file/model',
        'baseUrl': 'https://file.test/v1',
        'maxSteps': '30',
        'temperature': '0.5',
        'stream': 'no',
        'vision': 'yes',
        'systemPrompt': 'from file',
      });
      expect(applied.model, 'file/model');
      expect(applied.baseUrl, 'https://file.test/v1');
      expect(applied.maxSteps, 30);
      expect(applied.temperature, 0.5);
      expect(applied.stream, isFalse);
      expect(applied.vision, isTrue);
      expect(applied.systemPrompt, 'from file');
    });
  });

  group('thread store', () {
    test('save / load / list / delete round trip', () async {
      final store = await ThreadStore.open();
      final thread = ChatThread(id: 't1', title: 'First')
        ..messages.addAll([
          ChatMessage(
            id: 'm1',
            role: Role.assistant,
            text: 'doing it',
            reasoning: 'because',
            toolCalls: const [
              ToolCall(id: 'c1', name: 'tap', arguments: '{"x":1}'),
            ],
            usage: const Usage(prompt: 10, completion: 5),
          ),
          ChatMessage(
            id: 'm2',
            role: Role.tool,
            toolCallId: 'c1',
            toolName: 'tap',
            toolArgs: '{"x":1}',
            text: 'tapped',
            isError: true,
          ),
          ChatMessage(
            id: 'm3',
            role: Role.user,
            text: 'edited text',
            edited: true,
            images: const [
              Attachment(base64: 'QUJD', mime: 'image/png', label: 'shot'),
            ],
          ),
        ]);
      await store.save(thread);

      final loaded = await store.load('t1');
      expect(loaded, isNotNull);
      expect(loaded!.title, 'First');
      expect(loaded.messages, hasLength(3));
      expect(loaded.messages[0].reasoning, 'because');
      expect(loaded.messages[0].toolCalls.single.id, 'c1');
      expect(loaded.messages[0].toolCalls.single.arguments, '{"x":1}');
      expect(loaded.messages[0].usage?.total, 15);
      expect(loaded.messages[1].toolCallId, 'c1');
      expect(loaded.messages[1].toolName, 'tap');
      expect(loaded.messages[1].toolArgs, '{"x":1}');
      expect(loaded.messages[1].isError, isTrue);
      expect(loaded.messages[2].edited, isTrue);
      final image = loaded.messages[2].images.single;
      expect(image.base64, 'QUJD');
      expect(image.mime, 'image/png');
      expect(image.label, 'shot');

      final metas = await store.list();
      expect(metas, hasLength(1));
      expect(metas.single.id, 't1');
      expect(metas.single.title, 'First');
      expect(metas.single.count, 3);
      expect(metas.single.updatedAt.millisecondsSinceEpoch,
          thread.updatedAt.millisecondsSinceEpoch);

      await store.delete('t1');
      expect(await store.load('t1'), isNull);
      expect(await store.list(), isEmpty);
    });

    test('list sorts newest first', () async {
      final store = await ThreadStore.open();
      await store.save(ChatThread(id: 'a'));
      await Future<void>.delayed(const Duration(milliseconds: 20));
      await store.save(ChatThread(id: 'b'));
      await Future<void>.delayed(const Duration(milliseconds: 20));
      await store.save(ChatThread(id: 'c'));
      final ids = [for (final meta in await store.list()) meta.id];
      expect(ids, ['c', 'b', 'a']);
    });

    test('prune keeps the newest threads', () async {
      final store = await ThreadStore.open();
      await store.save(ChatThread(id: 'old1'));
      await Future<void>.delayed(const Duration(milliseconds: 20));
      await store.save(ChatThread(id: 'mid'));
      await Future<void>.delayed(const Duration(milliseconds: 20));
      await store.save(ChatThread(id: 'new'));
      await store.prune(keep: 2);
      final ids = [for (final meta in await store.list()) meta.id];
      expect(ids, ['new', 'mid']);
      expect(await store.load('old1'), isNull);
      // keep >= count is a no-op, which is what protects an active thread.
      await store.prune(keep: 40);
      expect((await store.list()).length, 2);
    });

    test('a half-written json thread is skipped, not fatal', () async {
      final store = await ThreadStore.open();
      await store.save(ChatThread(id: 'good'));
      final badFile = File('${store.dir.path}/broken.json');
      await badFile.writeAsString('{"id": "broken", "title": "trun');
      final metas = await store.list();
      expect([for (final m in metas) m.id], ['good']);
      expect(await store.load('broken'), isNull);
      await store.prune(keep: 40); // broken file does not crash the pruner
      expect(badFile.existsSync(), isTrue); // not managed as a thread file
    });

    test('a broken sidecar falls back to the thread json', () async {
      final store = await ThreadStore.open();
      final good = ChatThread(id: 'legacy', title: 'From json');
      await store.save(good);
      await File('${store.dir.path}/legacy.meta')
          .writeAsString('{corrupted sidecar');
      final metas = await store.list();
      expect(metas, hasLength(1));
      expect(metas.single.id, 'legacy');
      expect(metas.single.title, 'From json');
      expect(metas.single.count, 0);
    });

    test('save keeps only the newest images on disk', () async {
      final store = await ThreadStore.open();
      final thread = ChatThread(id: 'imgs');
      for (var i = 0; i < 8; i++) {
        thread.messages.add(ChatMessage(
          id: 'm$i',
          role: Role.user,
          text: 'pic $i',
          images: [Attachment(base64: 'img$i')],
        ));
      }
      await store.save(thread);
      final loaded = (await store.load('imgs'))!;
      // The 6 newest images keep their pixels; older ones get a placeholder.
      for (var i = 0; i < 2; i++) {
        expect(loaded.messages[i].images, isEmpty);
        expect(loaded.messages[i].text, 'pic $i\n[image not stored]');
      }
      for (var i = 2; i < 8; i++) {
        expect(loaded.messages[i].images.single.base64, 'img$i');
      }
    });

    test('load returns null for an unknown thread', () async {
      final store = await ThreadStore.open();
      expect(await store.load('never_saved'), isNull);
    });
  });

  group('memory store', () {
    test('append adds one dated line', () async {
      final store = MemoryStore();
      final line = await store.append('likes dark theme');
      expect(
        RegExp(r'^- \d{4}-\d{2}-\d{2} \d{2}:\d{2} — likes dark theme$')
            .hasMatch(line),
        isTrue,
      );
      final text = await store.read();
      expect(text, line);
      expect(text.split('\n'), hasLength(1));

      await store.append('second note');
      final after = await store.read();
      expect(after.split('\n'), hasLength(2));
      expect(after.contains('likes dark theme'), isTrue);
      expect(after.contains('second note'), isTrue);
    });

    test('remove by substring, case-insensitive', () async {
      final store = MemoryStore();
      await store.append('prefers COFFEE in the morning');
      await store.append('hates rain');
      expect(await store.remove('coffee'), 1);
      final text = await store.read();
      expect(text.contains('COFFEE'), isFalse);
      expect(text.contains('hates rain'), isTrue);
      expect(await store.remove('not present anywhere'), 0);
      // Text is unchanged after a no-op removal.
      expect(await store.read(), text);
    });

    test('read and write cap at 12k characters', () async {
      final store = MemoryStore();
      final blob = 'x' * (MemoryStore.maxChars + 500);
      await store.write(blob);
      expect((await store.read()).length, MemoryStore.maxChars);
    });

    test('append drops the oldest lines, never the new one', () async {
      final store = MemoryStore();
      // Seed a file over the cap with many long lines.
      final seed = [
        for (var i = 0; i < 40; i++) 'old line $i ${'y' * 300}',
      ].join('\n');
      await store.write(seed);
      expect(seed.length, greaterThan(MemoryStore.maxChars));

      final line = await store.append('the newest note');
      final text = await store.read();
      expect(text.length, lessThanOrEqualTo(MemoryStore.maxChars));
      expect(text.endsWith(line), isTrue);
      expect(text.contains('the newest note'), isTrue);
      // The oldest lines went first.
      expect(text.contains('old line 0 '), isFalse);
    });
  });

  group('chat thread serialization', () {
    test('tool calls, images, edited, reasoning and usage all survive', () {
      final thread = ChatThread(id: 't_full', title: 'Everything')
        ..updatedAt = DateTime.fromMillisecondsSinceEpoch(1700000000000)
        ..messages.addAll([
          ChatMessage(
            id: 'a1',
            role: Role.assistant,
            text: 'answering',
            reasoning: 'thinking out loud',
            toolCalls: const [
              ToolCall(id: 'call_1', name: 'shell', arguments: '{"cmd":"ls"}'),
              ToolCall(id: 'call_2', name: 'screenshot', arguments: '{}'),
            ],
            usage: const Usage(prompt: 123, completion: 45),
            createdAt: DateTime.fromMillisecondsSinceEpoch(1700000001000),
          ),
          ChatMessage(
            id: 'u1',
            role: Role.user,
            text: 'look at this',
            edited: true,
            images: const [
              Attachment(base64: 'aGk=', mime: 'image/png', label: 'x.png'),
            ],
            createdAt: DateTime.fromMillisecondsSinceEpoch(1700000002000),
          ),
          ChatMessage(
            id: 'r1',
            role: Role.tool,
            toolCallId: 'call_1',
            toolName: 'shell',
            toolArgs: '{"cmd":"ls"}',
            text: 'file list',
            isError: false,
            createdAt: DateTime.fromMillisecondsSinceEpoch(1700000003000),
          ),
        ]);

      final restored =
          ChatThread.fromJson(Map<String, dynamic>.from(
              jsonDecode(thread.toJsonString()) as Map));

      expect(restored.id, 't_full');
      expect(restored.title, 'Everything');
      expect(restored.updatedAt.millisecondsSinceEpoch, 1700000000000);
      expect(restored.messages, hasLength(3));

      final assistant = restored.messages[0];
      expect(assistant.role, Role.assistant);
      expect(assistant.text, 'answering');
      expect(assistant.reasoning, 'thinking out loud');
      expect(assistant.toolCalls, hasLength(2));
      expect(assistant.toolCalls[0].id, 'call_1');
      expect(assistant.toolCalls[0].name, 'shell');
      expect(assistant.toolCalls[0].arguments, '{"cmd":"ls"}');
      expect(assistant.usage?.prompt, 123);
      expect(assistant.usage?.completion, 45);
      expect(assistant.createdAt.millisecondsSinceEpoch, 1700000001000);

      final user = restored.messages[1];
      expect(user.edited, isTrue);
      expect(user.images.single.base64, 'aGk=');
      expect(user.images.single.mime, 'image/png');
      expect(user.images.single.label, 'x.png');

      final tool = restored.messages[2];
      expect(tool.role, Role.tool);
      expect(tool.toolCallId, 'call_1');
      expect(tool.toolName, 'shell');
      expect(tool.toolArgs, '{"cmd":"ls"}');
      expect(tool.isError, isFalse);
    });

    test('missing fields default sanely', () {
      final thread = ChatThread.fromJson({'id': 't_min'});
      expect(thread.title, 'New chat');
      expect(thread.messages, isEmpty);
      expect(thread.updatedAt.millisecondsSinceEpoch, 0);
      expect(thread.messages, isNot(throwsA(anything)));

      final message = ChatThread.fromJson({
        'id': 't_min',
        'messages': [{}],
      }).messages.single;
      expect(message.role, Role.user);
      expect(message.text, '');
      expect(message.reasoning, '');
      expect(message.images, isEmpty);
      expect(message.toolCalls, isEmpty);
      expect(message.toolCallId, isNull);
      expect(message.isError, isFalse);
      expect(message.edited, isFalse);
      expect(message.usage, isNull);
      expect(message.id, isNotEmpty);
      // createdAt falls back to now, within a sane window.
      expect(
        DateTime.now().difference(message.createdAt).inMinutes.abs(),
        lessThan(5),
      );
    });

    test('streaming flag is not persisted and defaults to false', () {
      final message = ChatMessage(id: 'm', role: Role.assistant, streaming: true);
      final restored = ChatMessage.fromJson(
        Map<String, dynamic>.from(jsonDecode(jsonEncode(message.toJson())) as Map),
      );
      expect(restored.streaming, isFalse);
    });
  });
}
