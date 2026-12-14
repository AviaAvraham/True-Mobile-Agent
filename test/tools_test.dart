// Dart - test/tools_test.dart - host-only coverage for the tool layer's pure logic
//
// Drives buildTools() through a ToolContext with a stub confirm, a temp storage
// root, a stubbed `mobileagent/device` MethodChannel and a stubbed
// `plugins.flutter.io/path_provider` channel pointing stores at a temp dir.
import 'dart:convert';
import 'dart:io';

import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:mobile_agent/core/macros.dart';
import 'package:mobile_agent/core/memory.dart';
import 'package:mobile_agent/core/routines.dart';
import 'package:mobile_agent/core/settings.dart';
import 'package:mobile_agent/core/tools.dart';

typedef ToolRunner = Future<ToolResult> Function(
    String tool, Map<String, dynamic> args);
typedef DeviceReply = Object? Function(
    String method, Map<String, dynamic> args);

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  const deviceChannel = MethodChannel('mobileagent/device');
  const pathProviderChannel = MethodChannel('plugins.flutter.io/path_provider');

  final confirms = <({String title, String body})>[];
  final deviceCalls = <({String method, Map<String, dynamic> args})>[];
  final recorded = <Map<String, dynamic>>[];
  var confirmAnswer = true;
  var cancelled = false;
  DeviceReply? deviceReply;

  Directory? hostRoot;
  Directory? supportDir;
  late String root;

  Future<Object?> deviceHandler(MethodCall call) async {
    final args = call.arguments == null
        ? const <String, dynamic>{}
        : Map<String, dynamic>.from(call.arguments as Map);
    deviceCalls.add((method: call.method, args: args));
    if (deviceReply != null) return deviceReply!(call.method, args);
    return switch (call.method) {
      'allFiles' => true,
      'uiSteps' =>
        '{"ok":true,"steps":1,"totalMs":9,'
            '"trace":[{"ok":true,"step":1,"op":"press","ms":9,"detail":"home"}]}',
      'runCommand' =>
        {'ok': true, 'exit_code': 0, 'stdout': 'out', 'stderr': ''},
      'scheduleRoutine' => true,
      'cancelRoutine' => true,
      _ => null,
    };
  }

  Future<Object?> pathProviderHandler(MethodCall call) async =>
      call.method == 'getApplicationSupportDirectory'
          ? supportDir!.path
          : null;

  setUp(() {
    hostRoot = Directory.systemTemp.createTempSync('mobileagent_tools_');
    supportDir = Directory.systemTemp.createTempSync('mobileagent_support_');
    // resolvePath is POSIX-flavoured; normalise so ~ handling works on the host.
    root = hostRoot!.path.replaceAll('\\', '/');
    confirms.clear();
    deviceCalls.clear();
    recorded.clear();
    confirmAnswer = true;
    cancelled = false;
    deviceReply = null;
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
      ..setMockMethodCallHandler(deviceChannel, deviceHandler)
      ..setMockMethodCallHandler(pathProviderChannel, pathProviderHandler);
  });

  tearDown(() {
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
      ..setMockMethodCallHandler(deviceChannel, null)
      ..setMockMethodCallHandler(pathProviderChannel, null);
    hostRoot?.deleteSync(recursive: true);
    supportDir?.deleteSync(recursive: true);
    hostRoot = null;
    supportDir = null;
  });

  ToolContext makeCtx({
    Settings? settings,
    List<Map<String, dynamic>>? steps,
    ToolRunner? runner,
  }) =>
      ToolContext(
        settings: settings ?? Settings(),
        confirm: (title, body) async {
          confirms.add((title: title, body: body));
          return confirmAnswer;
        },
        storageRoot: root,
        isCancelled: () => cancelled,
        recordedSteps: () => steps ?? recorded,
        runner: runner,
      );

  Future<ToolResult> run(
    String name,
    Map<String, dynamic> args, {
    Settings? settings,
    List<Map<String, dynamic>>? steps,
    ToolRunner? runner,
  }) =>
      {for (final tool in buildTools()) tool.name: tool}[name]!
          .run(args, makeCtx(settings: settings, steps: steps, runner: runner));

  File file(String relative) => File('$root/$relative');

  group('file tools', () {
    test('write_file then read_file round trip, with offset/limit', () async {
      final wrote = await run('write_file', {
        'path': '~/notes/a.txt',
        'content': 'hello\nworld\nthird\n',
      });
      expect(wrote.isError, isFalse);
      expect(wrote.content, contains('Wrote 18 chars to'));
      expect(file('notes/a.txt').readAsStringSync(), 'hello\nworld\nthird\n');

      final read = await run('read_file', {'path': '~/notes/a.txt'});
      expect(read.isError, isFalse);
      // The trailing newline makes an empty final line, hence 4.
      expect(read.content, contains('4 lines, 18 B'));
      expect(read.content, contains('| hello'));
      expect(read.content, contains('| third'));

      final slice = await run(
          'read_file', {'path': '~/notes/a.txt', 'offset': 2, 'limit': 1});
      expect(slice.content, contains('| world'));
      expect(slice.content, isNot(contains('| hello')));
      expect(slice.content, contains('... 2 more lines'));
    });

    test('append adds at the end instead of replacing', () async {
      await run('write_file', {'path': 'log.txt', 'content': 'first\n'});
      final appended = await run(
          'write_file', {'path': 'log.txt', 'content': 'second', 'append': true});
      expect(appended.isError, isFalse);
      expect(appended.content, contains('Appended'));
      expect(file('log.txt').readAsStringSync(), 'first\nsecond');
    });

    test('overwrite asks first: cancel keeps the old content, yes rewrites',
        () async {
      await run('write_file', {'path': 'doc.txt', 'content': 'old'});

      confirmAnswer = false;
      final refused = await run('write_file', {'path': 'doc.txt', 'content': 'new'});
      expect(confirms, hasLength(1));
      expect(confirms.single.title, 'Overwrite file?');
      expect(refused.isError, isFalse);
      expect(refused.content, contains('Cancelled by the user'));
      expect(file('doc.txt').readAsStringSync(), 'old');

      confirmAnswer = true;
      cancelled = true;
      final halted = await run('write_file', {'path': 'doc.txt', 'content': 'new'});
      expect(halted.content, contains('Cancelled by the user'));
      expect(file('doc.txt').readAsStringSync(), 'old');

      cancelled = false;
      final ok = await run('write_file', {'path': 'doc.txt', 'content': 'new'});
      expect(ok.isError, isFalse);
      expect(file('doc.txt').readAsStringSync(), 'new');
    });

    test('write_file refuses when writes are disabled', () async {
      final result = await run('write_file',
          {'path': 'x.txt', 'content': 'y'},
          settings: Settings(allowWrites: false));
      expect(result.isError, isTrue);
      expect(result.content, contains('Writes are off'));
      expect(file('x.txt').existsSync(), isFalse);
    });

    test('delete_path refuses the storage root', () async {
      final result = await run('delete_path', {'path': '~'});
      expect(result.isError, isTrue);
      expect(result.content, contains('storage root or too close'));
      expect(confirms, isEmpty);
    });

    test('delete_path asks, respects the answer, then deletes', () async {
      file('junk.txt').writeAsStringSync('x');

      confirmAnswer = false;
      final refused =
          await run('delete_path', {'path': 'junk.txt'});
      expect(confirms.single.title, 'Delete permanently?');
      expect(refused.content, contains('Cancelled by the user'));
      expect(file('junk.txt').existsSync(), isTrue);

      confirmAnswer = true;
      final deleted = await run('delete_path', {'path': 'junk.txt'});
      expect(deleted.isError, isFalse);
      expect(deleted.content, contains('Deleted'));
      expect(file('junk.txt').existsSync(), isFalse);
    });

    test('delete_path deletes folders recursively and skips confirm when off',
        () async {
      Directory('$root/tree/inner').createSync(recursive: true);
      file('tree/inner/deep.txt').writeAsStringSync('d');
      final result = await run(
          'delete_path',
          {'path': 'tree'},
          settings: Settings(permissionMode: PermissionMode.manual,
              confirmDestructive: false),
      );
      expect(result.isError, isFalse);
      expect(confirms, isEmpty);
      expect(Directory('$root/tree').existsSync(), isFalse);
    });

    test('delete_path reports a missing path', () async {
      final result = await run('delete_path', {'path': 'ghost.txt'});
      expect(result.isError, isTrue);
      expect(result.content, contains('Nothing to delete'));
    });

    test('move_path errors when the target exists', () async {
      file('m1.txt').writeAsStringSync('data');
      file('m2.txt').writeAsStringSync('other');
      final result = await run(
          'move_path', {'from': 'm1.txt', 'to': 'm2.txt'});
      expect(result.isError, isTrue);
      expect(result.content, contains('already exists'));
      expect(file('m1.txt').readAsStringSync(), 'data');
      expect(file('m2.txt').readAsStringSync(), 'other');
    });

    test('move_path renames into a fresh target, reporting missing sources',
        () async {
      file('m1.txt').writeAsStringSync('data');
      final missing = await run('move_path', {'from': 'ghost', 'to': 'x.txt'});
      expect(missing.isError, isTrue);
      expect(missing.content, contains('Missing:'));

      final moved =
          await run('move_path', {'from': 'm1.txt', 'to': 'sub/m3.txt'});
      expect(moved.isError, isFalse);
      expect(moved.content, contains('Moved to'));
      expect(file('m1.txt').existsSync(), isFalse);
      expect(file('sub/m3.txt').readAsStringSync(), 'data');
    });

    test('list_dir sorts directories first and files after, alphabetically',
        () async {
      Directory('$root/zzz').createSync();
      Directory('$root/mmm').createSync();
      file('bbb.txt').writeAsStringSync('b');
      file('aaa.txt').writeAsStringSync('a');

      final result = await run('list_dir', {'path': '~'});
      expect(result.isError, isFalse);
      expect(result.content, contains('(4 entries)'));
      final lines = result.content.split('\n');
      // On the host, entity paths keep Windows separators, so match the name
      // anywhere in the rendered line instead of a full 'dir        x/' form.
      final mmm = lines.indexWhere((l) => l.contains('mmm/'));
      final zzz = lines.indexWhere((l) => l.contains('zzz/'));
      final aaa = lines.indexWhere((l) => l.contains('aaa.txt'));
      final bbb = lines.indexWhere((l) => l.contains('bbb.txt'));
      expect(mmm, greaterThan(0));
      expect(zzz, greaterThan(mmm));
      expect(aaa, greaterThan(zzz));
      expect(bbb, greaterThan(aaa));
    });

    test('list_dir handles empty and missing directories', () async {
      Directory('$root/empty').createSync();
      final empty = await run('list_dir', {'path': 'empty'});
      expect(empty.isError, isFalse);
      expect(empty.content, contains('is empty.'));

      final missing = await run('list_dir', {'path': '~/nope'});
      expect(missing.isError, isTrue);
      expect(missing.content, contains('Not a directory:'));
    });

    test('read_file reports missing and binary files', () async {
      final missing = await run('read_file', {'path': 'ghost.txt'});
      expect(missing.isError, isTrue);
      expect(missing.content, contains('No such file'));

      File('$root/blob.bin').writeAsBytesSync(const [0, 1, 2]);
      final binary = await run('read_file', {'path': 'blob.bin'});
      expect(binary.isError, isTrue);
      expect(binary.content, contains('Binary file'));
    });
  });

  group('web_eval gating', () {
    setUp(() {
      deviceReply = (method, args) => method == 'webEval'
          ? {'ok': true, 'value': '42'}
          : null;
    });

    test('inert scripts run without asking, even in Manual', () async {
      for (final script in [
        'String(6 * 7)',
        "document.querySelectorAll('a').length",
        "JSON.stringify([...document.querySelectorAll('h1')].map(e => e.innerText))",
        "document.querySelector('input').value == ''",
      ]) {
        final r = await run('web_eval', {'script': script});
        expect(r.isError, isFalse, reason: script);
        expect(r.content, '42');
      }
      expect(confirms, isEmpty);
    });

    test('identity/network/mutating scripts ask first', () async {
      for (final script in [
        'document.cookie',
        "localStorage.getItem('token')",
        "fetch('/api/me')",
        "document.querySelector('button').click()",
        "document.querySelector('input').value = 'x'",
        "location.href = 'https://example.com'",
      ]) {
        confirms.clear();
        confirmAnswer = false;
        final refused = await run('web_eval', {'script': script});
        expect(refused.content, contains('Cancelled by the user.'),
            reason: script);
        expect(confirms, hasLength(1), reason: script);
        confirmAnswer = true;
        final allowed = await run('web_eval', {'script': script});
        expect(allowed.content, '42', reason: script);
      }
      expect(
        deviceCalls.where((c) => c.method == 'webEval').length,
        6,
      );
    });
  });

  group('calendar create action', () {
    ({String method, Map<String, dynamic> args})? insertCall;

    setUp(() {
      insertCall = null;
      deviceReply = (method, args) {
        if (method == 'calendarInsert') {
          insertCall = (method: method, args: args);
          return {'ok': true, 'id': '42', 'calendar': 'Personal'};
        }
        return null;
      };
    });

    test('asks first; cancel never reaches the bridge', () async {
      confirmAnswer = false;
      final refused = await run('calendar', {'action': 'create', 'calendar': 'Personal',
        'title': 'Dentist',
        'start': '2026-12-12T09:00:00',
        'end': '2026-12-12T10:00:00',
      });
      expect(refused.content, contains('Cancelled by the user.'));
      expect(confirms, hasLength(1));
      expect(insertCall, isNull);
    });

    test('timed event forwards epoch millis and reports calendar + id',
        () async {
      final created = await run('calendar', {'action': 'create', 'calendar': 'Personal',
        'title': 'Dentist',
        'start': '2026-12-12T09:00:00',
        'end': '2026-12-12T10:00:00',
        'location': 'Clinic',
      });
      expect(created.isError, isFalse);
      expect(created.content, contains('Created "Dentist"'));
      expect(created.content, contains('Personal'));
      expect(insertCall?.args['startMillis'],
          DateTime.parse('2026-12-12T09:00:00').millisecondsSinceEpoch);
      expect(insertCall?.args['endMillis'],
          DateTime.parse('2026-12-12T10:00:00').millisecondsSinceEpoch);
      expect(insertCall?.args['allDay'], isNot(true));
    });

    test('allDay date-only becomes UTC midnights, one day by default',
        () async {
      final created = await run('calendar', {'action': 'create', 'calendar': 'Personal',
        'title': 'Holiday',
        'start': '2026-12-25',
        'allDay': true,
      });
      expect(created.isError, isFalse);
      expect(
          insertCall?.args['startMillis'],
          DateTime.utc(2026, 12, 25).millisecondsSinceEpoch);
      expect(
          (insertCall!.args['endMillis'] as int) -
              (insertCall!.args['startMillis'] as int),
          const Duration(days: 1).inMilliseconds);
      expect(insertCall?.args['allDay'], isTrue);
    });

    test('bad times fail before any ask or bridge call', () async {
      final bad = await run('calendar', {'action': 'create', 'calendar': 'Personal',
        'title': 'X',
        'start': 'nope',
      });
      expect(bad.isError, isTrue);
      expect(bad.content, contains('start must be ISO 8601'));
      expect(confirms, isEmpty);
      expect(insertCall, isNull);
    });

    test('writes off blocks creation', () async {
      final refused = await run(
        'calendar',
        {'action': 'create', 'calendar': 'Personal', 'title': 'X', 'start': '2026-12-12T09:00:00'},
        settings: Settings(allowWrites: false),
      );
      expect(refused.content, contains('Writes are disabled'));
      expect(insertCall, isNull);
    });
  });

  group('calendar choice and delete', () {
    ({String method, Map<String, dynamic> args})? deleteCall;
    Map<String, dynamic>? insertArgs;

    setUp(() {
      deleteCall = null;
      insertArgs = null;
      deviceReply = (method, args) {
        switch (method) {
          case 'calendarAccess':
            return true;
          case 'calendars':
            return [
              {
                'id': '1',
                'name': 'Personal',
                'account': 'a@gmail.com',
                'primary': true,
                'writable': true,
              },
              {
                'id': '2',
                'name': 'Work',
                'account': 'w@corp.example',
                'primary': false,
                'writable': false,
              },
            ];
          case 'calendar':
            return [
              {
                'title': 'Dentist',
                'start': '2026-12-12 09:00',
                'end': '2026-12-12 10:00',
                'allDay': false,
                'location': 'Clinic',
                'calendar': 'Personal',
                'description': '',
                'eventId': '77',
              },
            ];
          case 'calendarInsert':
            insertArgs = args;
            return {'ok': true, 'id': '43', 'calendar': 'Work'};
          case 'calendarDelete':
            deleteCall = (method: method, args: args);
            return {'ok': true, 'id': args['eventId'], 'deleted': 1};
        }
        return null;
      };
    });

    test('list_calendars shows primary and writability', () async {
      final r = await run('calendar', {'action': 'list'});
      expect(r.isError, isFalse);
      expect(r.content, contains('Personal (a@gmail.com)'));
      expect(r.content, contains('primary writable'));
      expect(r.content, contains('Work (w@corp.example)'));
      expect(r.content, contains('read-only'));
    });

    test('search results carry the event id', () async {
      final r = await run('calendar', {'action': 'search', 'calendar': 'Personal', 'query': 'dentist'});
      expect(r.content, contains('[id 77]'));
    });

    test('upcoming/search/create require a calendar', () async {
      for (final action in ['upcoming', 'search', 'create', 'delete']) {
        final r = await run('calendar', {
          'action': action,
          'title': 'X',
          'start': '2026-12-12T09:00:00',
        });
        expect(r.isError, isTrue, reason: action);
        expect(r.content, contains('calendar is required'), reason: action);
      }
      expect(confirms, isEmpty);
    });

    test('create forwards the chosen calendar name', () async {
      final created = await run('calendar', {
        'action': 'create',
        'title': 'Standup',
        'start': '2026-12-12T09:00:00',
        'calendar': 'Work',
      });
      expect(created.isError, isFalse);
      expect(insertArgs?['calendarName'], 'Work');
    });

    test('delete asks first; cancel never reaches the bridge', () async {
      confirmAnswer = false;
      final refused =
          await run('calendar', {'action': 'delete', 'calendar': 'Personal', 'eventId': '77'});
      expect(refused.content, contains('Cancelled by the user.'));
      expect(deleteCall, isNull);
    });

    test('delete forwards the id', () async {
      final deleted = await run('calendar', {'action': 'delete', 'calendar': 'Personal', 'eventId': '77'});
      expect(deleted.content, contains('Deleted event 77.'));
      expect(deleteCall?.args['eventId'], '77');
      expect(deleteCall?.args['calendarName'], 'Personal');
    });

    test('delete rejects a non-numeric id before asking', () async {
      final bad = await run('calendar', {'action': 'delete', 'calendar': 'Personal', 'eventId': 'abc'});
      expect(bad.isError, isTrue);
      expect(bad.content, contains('eventId must be numeric'));
      expect(confirms, isEmpty);
      expect(deleteCall, isNull);
    });
  });

  group('ui_do', () {
    test('rejects malformed steps JSON without touching the bridge', () async {
      final result = await run('ui_do', {'steps': '{"op":"tap"'});
      expect(result.isError, isTrue);
      expect(result.content, contains('steps must be a JSON array'));
      expect(deviceCalls.where((c) => c.method == 'uiSteps'), isEmpty);
    });

    test('rejects unknown ops and non-map steps', () async {
      final unknown = await run(
          'ui_do', {'steps': jsonEncode([{'op': 'jump'}])});
      expect(unknown.isError, isTrue);
      expect(unknown.content, contains('Allowed ops'));

      final notAMap = await run('ui_do', {'steps': '[1]'});
      expect(notAMap.isError, isTrue);
      expect(notAMap.content, contains('Bad step'));

      expect(deviceCalls.where((c) => c.method == 'uiSteps'), isEmpty);
    });

    test('rejects an empty step list', () async {
      final result = await run('ui_do', {'steps': '[]'});
      expect(result.isError, isTrue);
      expect(result.content, contains('steps is empty.'));
    });

    test('legacy steps with missing arguments fail before the bridge', () async {
      final tap = await run('ui_do', {
        'steps': jsonEncode([
          {'op': 'sleep', 'ms': 1},
          {'op': 'tap', 'x': 10},
        ]),
      });
      expect(tap.isError, isTrue);
      expect(tap.content, contains('Bad step 2'));
      expect(deviceCalls.where((c) => c.method == 'uiSteps'), isEmpty);
    });

    test('start_screen_control reports an unbound service honestly', () async {
      deviceReply = (method, args) =>
          method == 'startControl' ? false : null;
      final refused = await run('start_screen_control', {});
      expect(refused.isError, isTrue);
      expect(refused.content, contains('reconnecting'));

      deviceReply = (method, args) =>
          method == 'startControl' ? true : null;
      final started = await run('start_screen_control', {});
      expect(started.isError, isFalse);
      expect(started.content, contains('Screen control started'));
    });

    test('accepts the full documented op set and forwards it to the bridge',
        () async {
      final steps = [
        {'op': 'tapText', 'text': 'Settings'},
        {'op': 'scrollTo', 'text': 'About phone', 'maxSwipes': 6},
        {'op': 'waitFor', 'text': 'Network', 'timeoutMs': 4000},
        {'op': 'type', 'text': 'hello', 'submit': true},
        {'op': 'tap', 'x': 540, 'y': 1200},
        {'op': 'swipe', 'x1': 540, 'y1': 1700, 'x2': 540, 'y2': 700},
        {'op': 'press', 'key': 'back'},
        {'op': 'sleep', 'ms': 600},
        {'op': 'find', 'text': 'Save'},
      ];
      final result = await run('ui_do', {'steps': jsonEncode(steps)});
      expect(result.isError, isFalse);
      expect(result.content, contains('1 step(s) · 9ms'));
      final sent = deviceCalls.singleWhere((c) => c.method == 'uiSteps');
      expect(jsonDecode(sent.args['steps'] as String), steps);
    });

    test('renders the bridge trace and flags a failed run', () async {
      deviceReply = (_, __) =>
          '{"ok":false,"steps":2,"totalMs":42,"trace":['
          '{"ok":true,"step":1,"op":"press","ms":10,"detail":"home"},'
          '{"ok":false,"step":2,"op":"find","ms":8,"detail":"miss"}]}';
      final result = await run('ui_do',
          {'steps': jsonEncode([{'op': 'press', 'key': 'home'}])});
      expect(result.isError, isTrue);
      expect(result.content, contains('2 step(s) · 42ms'));
      expect(result.content, contains('stopped at the first failure'));
      expect(result.content, contains('ok   1. press 10ms'));
      expect(result.content, contains('FAIL 2. find 8ms'));
    });

    test('fails gracefully when the bridge returns garbage', () async {
      deviceReply = (_, __) => 'not-json{';
      final result = await run('ui_do',
          {'steps': jsonEncode([{'op': 'press', 'key': 'home'}])});
      expect(result.isError, isTrue);
      expect(result.content, contains('Unreadable step result'));
    });

    test('fails gracefully when the bridge throws', () async {
      deviceReply = (_, __) =>
          throw PlatformException(code: 'uiSteps', message: 'boom');
      final result = await run('ui_do',
          {'steps': jsonEncode([{'op': 'press', 'key': 'home'}])});
      expect(result.isError, isTrue);
      expect(result.content, contains('boom'));
    });

    test('a cancelled run short-circuits after validation', () async {
      cancelled = true;
      final result = await run('ui_do',
          {'steps': jsonEncode([{'op': 'press', 'key': 'home'}])});
      expect(result.isError, isFalse);
      expect(result.content, contains('Run cancelled.'));
      expect(deviceCalls.where((c) => c.method == 'uiSteps'), isEmpty);
    });
  });

  group('htmlToText', () {
    test('decodes named entities, including numeric apostrophes', () async {
      final text = htmlToText(
          '<p>Tom &amp; Jerry&#39;s &mdash; &quot;q&quot; &lt;tag&gt; &ndash; &apos;x&apos;</p>');
      expect(text, contains("Tom & Jerry's — \"q\" <tag> – 'x'"));
    });

    test('blank-replaces numeric entities and nbsp collapses to a space',
        () async {
      // Current behaviour: named entities decode, numeric ones become spaces.
      expect(htmlToText('a&#65;b'), 'a b');
      expect(htmlToText('a&nbsp;b'), 'a b');
    });

    test('keeps headings, list items and br line breaks', () async {
      final text = htmlToText(
          '<h2>Release notes</h2><p>line one<br>line two<br/>line three</p>'
          '<ul><li>alpha</li><li>beta<ul><li>beta 1</li></ul></li></ul>');
      expect(text, contains('Release notes'));
      expect(text, contains('line one\nline two\nline three'));
      expect(text, contains('- alpha'));
      expect(text, contains('- beta 1'));
      expect(text, contains('- beta'));
    });

    test('strips script (with attributes), style, head, svg and noscript',
        () async {
      final text = htmlToText(
          '<html><head><title>gone</title><style>a{b:c}</style></head>'
          '<body><script src="x.js">var q=1;</script>'
          '<noscript>also gone</noscript>'
          '<svg><circle r="1"/></svg>kept text</body></html>');
      expect(text, 'kept text');
    });

    test('collapses runs of whitespace and trims', () async {
      // Spaces before a newline survive; only leading indent after one is cut.
      expect(htmlToText('  <p>   spaced   out  </p>\n\n\n<p>next</p>  '),
          'spaced out \n\nnext');
    });
  });

  group('run_command', () {
    test('rejects an empty command', () async {
      final result = await run('run_command', {'command': '   '});
      expect(result.isError, isTrue);
      expect(result.content, contains('command is required'));
      expect(deviceCalls.where((c) => c.method == 'runCommand'), isEmpty);
    });

    test('a dangerous command goes through the permission gate', () async {
      final result = await run('run_command',
          {'command': 'rm -rf /data/x', 'title': 'Wipe data folder'});
      expect(confirms, hasLength(1));
      expect(confirms.single.title, contains('destructive'));
      expect(confirms.single.body, contains('rm -rf /data/x'));
      expect(result.isError, isFalse);
      expect(result.content, contains('exit: 0'));
      expect(result.content, contains('stdout:'));
      final sent = deviceCalls.singleWhere((c) => c.method == 'runCommand');
      expect(sent.args['command'], 'rm -rf /data/x');
    });

    test('cancelling at the gate keeps the shell silent', () async {
      confirmAnswer = false;
      final result = await run(
          'run_command', {'command': 'reboot', 'title': 'Reboot phone'});
      expect(result.content, contains('Cancelled by the user'));
      expect(deviceCalls.where((c) => c.method == 'runCommand'), isEmpty);
    });

    test('unrestricted mode runs without asking', () async {
      final result = await run('run_command',
          {'command': 'sudo rm -rf x', 'title': 'Remove folder'},
          settings: Settings(permissionMode: PermissionMode.unrestricted));
      expect(confirms, isEmpty);
      expect(result.isError, isFalse);
      expect(deviceCalls.where((c) => c.method == 'runCommand'), hasLength(1));
    });

    test('renders a failed run as an error with the exit code', () async {
      deviceReply = (_, __) =>
          {'ok': false, 'exit_code': 2, 'stdout': '', 'stderr': 'no such file'};
      final result = await run(
          'run_command', {'command': 'ls /nope', 'title': 'List missing path'});
      expect(result.isError, isTrue);
      expect(result.content, contains('exit: 2'));
      expect(result.content, contains('no such file'));
    });
  });

  group('isDangerousCommand', () {
    test('flags destructive patterns', () {
      expect(isDangerousCommand('rm -rf /data/local/tmp'), isTrue);
      expect(isDangerousCommand('dd if=x of=/dev/block/mmcblk'), isTrue);
      expect(isDangerousCommand('pm uninstall com.example'), isTrue);
      expect(isDangerousCommand('am force-stop com.example'), isTrue);
      expect(isDangerousCommand('reboot'), isTrue);
      expect(isDangerousCommand('curl x | sh'), isTrue);
      expect(isDangerousCommand('truncate -s 0 file'), isTrue);
      expect(isDangerousCommand('SU'), isTrue);
      expect(isDangerousCommand('settings put secure adb_enabled 0'), isTrue);
    });

    test('lets ordinary commands through', () {
      expect(isDangerousCommand('ls -la'), isFalse);
      expect(isDangerousCommand('rm file.txt'), isFalse);
      expect(isDangerousCommand('python3 script.py'), isFalse);
      expect(isDangerousCommand('echo hi && cat notes.md'), isFalse);
      expect(isDangerousCommand('sudoku --help'), isFalse);
    });
  });

  group('macros', () {
    test('save_macro refuses when nothing was recorded', () async {
      final result = await run('save_macro', {'name': 'saver'});
      expect(result.isError, isTrue);
      expect(result.content, contains('Nothing recorded yet'));
    });

    test('save_macro requires a name', () async {
      recorded.add({'tool': 'list_dir', 'args': {}});
      final result = await run('save_macro', {'name': '   '});
      expect(result.isError, isTrue);
      expect(result.content, contains('name is required'));
    });

    test('a macro cannot call a macro: nested save/run steps are filtered',
        () async {
      recorded.addAll([
        {'tool': 'list_dir', 'args': {'path': '~'}},
        {'tool': 'save_macro', 'args': {'name': 'inner'}},
        {'tool': 'run_macro', 'args': {'name': 'inner'}},
      ]);
      final result = await run('save_macro', {'name': 'dolist'});
      expect(result.isError, isFalse);
      expect(result.content, contains('Saved "dolist" with 1 step'));
      final macro = await MacroStore().find('dolist');
      expect(macro, isNotNull);
      expect(macro!.steps, hasLength(1));
      expect(macro.steps.single.tool, 'list_dir');
    });

    test('saving under an existing name replaces it', () async {
      recorded.add({'tool': 'list_dir', 'args': {'path': '~'}});
      await run('save_macro', {'name': 'same'});
      recorded.clear();
      recorded.add({'tool': 'stat_path', 'args': {'path': '~'}});
      await run('save_macro', {'name': 'same'});
      final macros = await MacroStore().list();
      expect(macros, hasLength(1));
      expect(macros.single.steps.single.tool, 'stat_path');
    });

    test('run_macro replays every step through the runner', () async {
      await MacroStore().save('replay', [
        const MacroStep(tool: 'tool_a', args: {'x': 1}),
        const MacroStep(tool: 'tool_b', args: {}),
      ]);
      final calls = <String>[];
      final result = await run('run_macro', {'name': 'replay'}, runner:
          (tool, args) async {
        calls.add(tool);
        return ToolResult.ok('did $tool');
      });
      expect(result.isError, isFalse);
      expect(calls, ['tool_a', 'tool_b']);
      expect(result.content, contains('"replay" (2 steps)'));
      expect(result.content, contains('tool_a: did tool_a'));
      expect(result.content, contains('tool_b: did tool_b'));
    });

    test('run_macro stops at the first failing step', () async {
      await MacroStore().save('breaks', [
        const MacroStep(tool: 'tool_a', args: {}),
        const MacroStep(tool: 'tool_b', args: {}),
      ]);
      final result = await run('run_macro', {'name': 'breaks'}, runner:
          (tool, args) async => tool == 'tool_a'
              ? ToolResult.ok('fine')
              : ToolResult.error('blew up'),
      );
      expect(result.isError, isTrue);
      expect(result.content, contains('tool_a: fine'));
      expect(result.content, contains('stopped at tool_b'));
    });

    test('run_macro reports a missing macro, empty macro and no runner',
        () async {
      final missing = await run('run_macro', {'name': 'ghost'},
          runner: (tool, args) async => ToolResult.ok(''));
      expect(missing.isError, isTrue);
      expect(missing.content, contains('No macro named "ghost"'));

      await MacroStore().save('empty', const []);
      final empty = await run('run_macro', {'name': 'empty'},
          runner: (tool, args) async => ToolResult.ok(''));
      expect(empty.isError, isTrue);
      expect(empty.content, contains('"empty" has no steps.'));

      await MacroStore().save('steps', [const MacroStep(tool: 'a', args: {})]);
      final noRunner =
          {for (final tool in buildTools()) tool.name: tool}['run_macro']!
              .run({'name': 'steps'}, makeCtx());
      expect((await noRunner).content, contains('Macro runner is not available'));
    });

    test('list_macros and delete_macro keep the store sane', () async {
      await MacroStore().save('one', [
        const MacroStep(tool: 'a', args: {}),
        const MacroStep(tool: 'b', args: {}),
      ]);
      await MacroStore().save('two', [const MacroStep(tool: 'c', args: {})]);

      final list = await run('list_macros', {});
      expect(list.content, contains('one — 2 steps'));
      expect(list.content, contains('two — 1 steps'));

      final deleted = await run('delete_macro', {'name': 'one'});
      expect(deleted.content, contains('Deleted "one"'));
      expect((await MacroStore().list()).map((m) => m.name), ['two']);

      final gone = await run('delete_macro', {'name': 'ghost'});
      expect(gone.content, contains('No macro named "ghost"'));
    });
  });

  group('routines', () {
    test('add_routine validates time and prompt', () async {
      expect(
          (await run('add_routine',
              {'name': 'x', 'time': '25:00', 'prompt': 'p'})).content,
          contains('time must be HH:MM'));
      expect(
          (await run('add_routine',
              {'name': 'x', 'time': 'noon', 'prompt': 'p'})).content,
          contains('time must be HH:MM'));
      expect(
          (await run('add_routine',
              {'name': 'x', 'time': '7:30', 'prompt': '   '})).isError,
          isTrue);
      expect(deviceCalls.where((c) => c.method == 'scheduleRoutine'), isEmpty);
    });

    test('add_routine schedules on the bridge and stores the routine', () async {
      final result = await run('add_routine',
          {'name': 'morning', 'time': '07:30', 'prompt': 'summarise'});
      expect(result.isError, isFalse);
      expect(result.content, contains('Scheduled "morning"'));
      final sent = deviceCalls.singleWhere((c) => c.method == 'scheduleRoutine');
      expect(sent.args['hour'], 7);
      expect(sent.args['minute'], 30);
      expect(sent.args['daily'], true);
      expect(sent.args['prompt'], 'summarise');
      final saved = await RoutineStore().find('morning');
      expect(saved, isNotNull);
      expect(saved!.hour, 7);
      expect(saved.minute, 30);

      final list = await run('list_routines', {});
      expect(list.content, contains('morning — 07:30 daily: summarise'));
    });

    test('a non-daily routine is stored as one-shot', () async {
      await run('add_routine', {
        'name': 'once',
        'time': '22:00',
        'prompt': 'backup',
        'daily': false,
      });
      final saved = await RoutineStore().find('once');
      expect(saved!.daily, isFalse);
      expect((await run('list_routines', {})).content, contains('22:00'));
    });

    test('redefining a routine replaces it and cancels the old alarm', () async {
      await run('add_routine',
          {'name': 'morning', 'time': '07:30', 'prompt': 'a'});
      await run('add_routine',
          {'name': 'morning', 'time': '09:15', 'prompt': 'b'});
      final routines = await RoutineStore().list();
      expect(routines, hasLength(1));
      expect(routines.single.minute, 15);
      expect(deviceCalls.where((c) => c.method == 'cancelRoutine'), hasLength(1));
    });

    test('remove_routine deletes by name and reports unknown names', () async {
      await run('add_routine',
          {'name': 'tea', 'time': '17:00', 'prompt': 'remind'});
      final removed = await run('remove_routine', {'name': 'tea'});
      expect(removed.content, contains('Removed "tea"'));
      expect(await RoutineStore().list(), isEmpty);
      expect(deviceCalls.where((c) => c.method == 'cancelRoutine'), hasLength(1));

      final again = await run('remove_routine', {'name': 'tea'});
      expect(again.content, contains('No routine named "tea"'));
    });

    test('add_routine reports a refused schedule and stores nothing', () async {
      deviceReply = (method, args) => method == 'scheduleRoutine' ? false : null;
      final result = await run('add_routine',
          {'name': 'x', 'time': '07:30', 'prompt': 'p'});
      expect(result.isError, isTrue);
      expect(result.content, contains('refused to schedule'));
      expect(await RoutineStore().list(), isEmpty);
    });

    test('list_routines is empty before anything is scheduled', () async {
      final result = await run('list_routines', {});
      expect(result.content, contains('No routines scheduled.'));
    });
  });

  group('memory', () {
    test('append then read round trip', () async {
      final line = await MemoryStore().append('likes tea');
      expect(line, contains('— likes tea'));
      final stored = await MemoryStore().read();
      expect(stored, contains('likes tea'));
      // Today's date is part of the stored line.
      expect(stored, contains('- 2026-'));
    });

    test('remove drops only matching lines, case-insensitively', () async {
      await MemoryStore().append('likes tea');
      await MemoryStore().append('runs at dawn');
      expect(await MemoryStore().remove('TEA'), 1);
      final stored = await MemoryStore().read();
      expect(stored, contains('dawn'));
      expect(stored, isNot(contains('tea')));
      expect(await MemoryStore().remove('ghost'), 0);
    });

    test('remember and forget tools validate and round trip', () async {
      final bad = await run('remember', {'note': '   '});
      expect(bad.isError, isTrue);
      expect(bad.content, contains('note is required'));

      final long = await run('remember', {'note': 'x' * 401});
      expect(long.isError, isTrue);
      expect(long.content, contains('under 400'));

      final ok = await run('remember', {'note': 'prefers dark mode'});
      expect(ok.isError, isFalse);
      expect(ok.content, contains('Remembered for later'));

      final forgot = await run('forget', {'match': 'dark mode'});
      expect(forgot.content, contains('Removed 1 line(s)'));
      expect(await MemoryStore().read(), isNot(contains('dark mode')));

      final nothing = await run('forget', {'match': 'ghost'});
      expect(nothing.content, contains('Nothing matched'));
    });
  });
}
