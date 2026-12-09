// Dart - test/snapshot_test.dart - numbered screen refs, host-only
//
// Covers the pure parts of the read-act protocol: the snapshot formatter
// (roles, label merging, flags, byte budget, pagination, duplicate context),
// the ref resolver (moved / renamed / duplicate / removed / disabled), ui_do
// step parsing, and the orchestrator's stop-at-failure through a stubbed
// bridge channel.
import 'dart:convert';

import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:mobile_agent/core/snapshot.dart';
import 'package:mobile_agent/core/settings.dart';
import 'package:mobile_agent/core/tools.dart';

const _deviceChannel = MethodChannel('mobileagent/device');

Map<String, Object?> _node(
  String path,
  String cls, {
  String t = '',
  String d = '',
  String h = '',
  String r = '',
  List<int> b = const [0, 0, 100, 60],
  required int f,
  String x = '',
}) =>
    {'p': path, 'c': cls, 't': t, 'd': d, 'h': h, 'r': r, 'b': b, 'f': f, 'x': x};

Map<String, dynamic> _capture(
  List<Map<String, Object?>> nodes, {
  int id = 1,
  String pkg = 'com.example',
  String window = 'Activity',
  bool ime = false,
  List<String> overlays = const [],
}) =>
    {
      'ok': true,
      'id': id,
      'package': pkg,
      'window': window,
      'width': 1080,
      'height': 2400,
      'ime': ime,
      'overlays': overlays,
      'nodes': nodes,
    };

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  final deviceCalls = <({String method, Map<String, dynamic> args})>[];
  Object? Function(String, Map<String, dynamic>)? deviceReply;

  Future<Object?> deviceHandler(MethodCall call) async {
    final args = call.arguments == null
        ? const <String, dynamic>{}
        : Map<String, dynamic>.from(call.arguments as Map);
    deviceCalls.add((method: call.method, args: args));
    if (deviceReply != null) return deviceReply!(call.method, args);
    return switch (call.method) {
      'uiCapture' => _capture(const []),
      'uiAct' => {'ok': true, 'detail': 'tapped "x"'},
      // Presses, taps, swipes, typing and app launches succeed by default.
      _ => {'ok': true},
    };
  }

  setUp(() {
    deviceCalls.clear();
    deviceReply = null;
    SnapshotCache.resetForTest();
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(_deviceChannel, deviceHandler);
  });

  tearDown(() {
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(_deviceChannel, null);
  });

  Future<ToolResult> run(String name, Map<String, dynamic> args) => {
        for (final tool in buildTools()) tool.name: tool,
      }[name]!
          .run(
              args,
              ToolContext(
                settings: Settings(),
                confirm: (_, __) async => true,
                storageRoot: '/tmp',
              ));

  ScreenSnapshot snap(List<Map<String, Object?>> nodes, {String id = 'n401'}) =>
      snapshotFromCapture(_capture(nodes), displayId: id);

  group('roles', () {
    test('widget classes normalise onto the short vocabulary', () {
      expect(roleOf('android.widget.EditText', kFlagEditable), 'Edit');
      expect(roleOf('android.widget.TextView', kFlagEditable), 'Edit');
      expect(roleOf('android.widget.Button', 0), 'Button');
      expect(roleOf('android.widget.ImageButton', 0), 'Button');
      expect(roleOf('android.widget.Switch', 0), 'Switch');
      expect(roleOf('android.widget.CheckBox', 0), 'Checkbox');
      expect(roleOf('android.widget.SeekBar', 0), 'Slider');
      expect(roleOf('android.widget.RecyclerView', kFlagScrollable), 'List');
      expect(roleOf('android.widget.ImageView', 0), 'Image');
      expect(roleOf('android.webkit.WebView', 0), 'WebView');
      expect(roleOf('android.widget.TextView', 0), 'Text');
      // Compose/Flutter containers: clickable generic views read as buttons.
      expect(roleOf('android.view.View', kFlagClickable), 'Button');
      expect(
          roleOf('android.compose.ui.platform.ComposeView', kFlagClickable),
          'Button');
      // Unknown classes pass through instead of being invented away.
      expect(roleOf('com.custom.Whatever', 0), 'Whatever');
    });
  });

  group('label merging', () {
    test('text, description and hint join only when they differ', () {
      expect(mergeLabel('Search', 'Search', ''), 'Search');
      expect(mergeLabel('Send', 'Send the message', ''), 'Send · Send the message');
      expect(mergeLabel('', '', 'Type a message'), 'Type a message');
      expect(mergeLabel('To', 'To', 'To'), 'To');
    });

    test('long labels cap at 80 characters', () {
      final merged = mergeLabel('x' * 200, 'y' * 90, '');
      expect(merged.length, 80);
      expect(merged.endsWith('…'), isTrue);
    });

    test('a row without its own label inherits its children text', () {
      final s = snap([
        _node('0', 'android.view.View', b: const [0, 0, 1080, 200], f: kFlagClickable | kFlagEnabled),
        _node('0/0', 'android.widget.TextView', t: 'Alice', f: kFlagEnabled, x: ''),
        _node('0/1', 'android.widget.TextView', t: 'Hey, are you free?', f: kFlagEnabled, x: ''),
      ]);
      expect(s.elements, hasLength(3));
      expect(s.elements.first.label, 'Alice · Hey, are you free?');
      expect(s.elements.first.role, 'Button');
    });
  });

  group('filtering and flags', () {
    test('decorative unlabelled non-interactive nodes are skipped', () {
      final s = snap([
        _node('0', 'android.widget.FrameLayout', f: kFlagEnabled),
        _node('0/0', 'android.widget.ImageView', f: kFlagEnabled),
        _node('0/1', 'android.widget.TextView', t: 'Settings', f: kFlagEnabled),
        _node('0/2', 'android.widget.Button', t: 'OK', f: kFlagClickable | kFlagEnabled),
      ]);
      // Root frame, unlabelled image gone; text and button stay.
      expect(s.elements, hasLength(2));
      expect(s.elements.first.label, 'Settings');
      expect(s.elements.last.label, 'OK');
    });

    test('zero-bounds elements are not visible and not offered', () {
      final s = snap([
        _node('0/0', 'android.widget.Button', t: 'Ghost',
            b: const [0, 0, 0, 0], f: kFlagClickable | kFlagEnabled),
        _node('0/1', 'android.widget.Button', t: 'Real', f: kFlagClickable | kFlagEnabled),
      ]);
      expect(s.elements, hasLength(1));
      expect(s.elements.single.label, 'Real');
    });

    test('flag text prints only the interesting state', () {
      final s = snap([
        _node('0/0', 'android.widget.Button', t: 'A', f: kFlagClickable | kFlagEnabled),
        _node('0/1', 'android.widget.EditText', t: 'B',
            f: kFlagEditable | kFlagEnabled | kFlagFocused),
        _node('0/2', 'android.widget.Button', t: 'C', f: kFlagClickable),
        _node('0/3', 'android.widget.CheckBox', t: 'D',
            f: kFlagCheckable | kFlagEnabled | kFlagChecked),
      ]);
      final text = formatSnapshot(s);
      expect(text, contains('n0   Button    "A"'));
      expect(text, contains('enabled'));
      expect(text, contains('focused'));
      expect(text, contains('n2   Button    "C"'));
      expect(text, contains('disabled'));
      expect(text, contains('checked'));
    });
  });

  group('header and budget', () {
    test('header carries package, size, focus ref, ime and truncated flag', () {
      final s = snapshotFromCapture(
        _capture([
          _node('0', 'android.widget.TextView', t: 'Title', f: kFlagEnabled),
          _node('0/0', 'android.widget.EditText', t: 'Query',
              f: kFlagEditable | kFlagEnabled | kFlagFocused),
        ], pkg: 'com.whatsapp', window: 'Dialog', ime: true,
            overlays: const ['com.android.systemui system']),
        displayId: 'n42',
      );
      final text = formatSnapshot(s);
      expect(
          text,
          startsWith('screen n42 com.whatsapp 1080x2400 window=Dialog '
              'focus=n1 ime=open truncated=false'));
      expect(text, contains('overlays: com.android.systemui system'));
    });

    test('8 KB budget truncates on a line boundary and flags the header', () {
      final nodes = <Map<String, Object?>>[
        for (var i = 0; i < 400; i++)
          _node('0/$i', 'android.widget.Button',
              t: 'Button number $i with a decently long label to fill bytes',
              r: 'com.example:id/b$i',
              f: kFlagClickable | kFlagEnabled),
      ];
      final s = snap(nodes, id: 'n7');
      final text = formatSnapshot(s);

      expect(text, contains('truncated=true'));
      expect(utf8.encode(text).length, lessThanOrEqualTo(8192));
      // Never cut mid-line: every body line starts with a ref column.
      final lines = text.split('\n');
      for (final line in lines) {
        if (line.isEmpty || line.startsWith('screen ') ||
            line.startsWith('[truncated')) {
          continue;
        }
        expect(line, matches(RegExp(r'^n\d+\s+\S')));
      }
      // The hint names the ref to continue from.
      expect(
          text,
          contains(RegExp(
              r'\[truncated after n\d+ — call ui_snapshot with after="n\d+" for the rest\]')));
    });

    test('after= resumes at the next ref with the same snapshot id', () {
      final nodes = <Map<String, Object?>>[
        for (var i = 0; i < 300; i++)
          _node('0/$i', 'android.widget.Button', t: 'B$i',
              f: kFlagClickable | kFlagEnabled),
      ];
      final s = snap(nodes, id: 'n9');
      final page1 = formatSnapshot(s);
      final lastRef =
          RegExp(r'after="n(\d+)" for the rest\]').firstMatch(page1)!.group(1)!;
      final page2 = formatSnapshot(s, after: 'n$lastRef');

      expect(page2, startsWith('screen n9 com.example 1080x2400'));
      expect(page2, isNot(contains('n$lastRef   Button')));
      expect(page2, contains('n${int.parse(lastRef) + 1}'));
    });
  });

  group('repeated labels get context', () {
    test('duplicates inherit their section, identical ones get ordinals', () {
      final s = snap([
        _node('0', 'android.widget.TextView', t: 'Camera', f: kFlagEnabled),
        _node('0/0', 'android.widget.Button', t: 'Allow',
            f: kFlagClickable | kFlagEnabled, x: 'Camera'),
        _node('1', 'android.widget.TextView', t: 'Microphone', f: kFlagEnabled),
        _node('1/0', 'android.widget.Button', t: 'Allow',
            f: kFlagClickable | kFlagEnabled, x: 'Microphone'),
        _node('2/0', 'android.widget.Button', t: 'Allow',
            f: kFlagClickable | kFlagEnabled, x: ''),
        _node('3/0', 'android.widget.Button', t: 'Allow',
            f: kFlagClickable | kFlagEnabled, x: ''),
      ]);
      final text = formatSnapshot(s);
      expect(text, contains('"Allow" (in "Camera")'));
      expect(text, contains('"Allow" (in "Microphone")'));
      // No distinguishing ancestor: ordinals.
      expect(text, contains('"Allow" #3'));
      expect(text, contains('"Allow" #4'));
    });
  });

  group('ref resolution', () {
    test('a moved element still resolves by label', () {
      final before = snap([
        _node('0/1/2', 'android.widget.Button', t: 'Battery',
            r: 'com.example:id/row', f: kFlagClickable | kFlagEnabled),
      ], id: 'n50');
      final after = snap([
        _node('0/0', 'android.widget.TextView', t: 'Other', f: kFlagEnabled),
        _node('0/9/4', 'android.widget.Button', t: 'Battery',
            r: 'com.example:id/row', f: kFlagClickable | kFlagEnabled),
      ]);
      final resolved = resolveRef(before, after, 'n0');
      expect(resolved, isA<ResolvedTarget>());
      expect((resolved as ResolvedTarget).element.path, [0, 9, 4]);
    });

    test('a renamed element fails with STALE_TARGET', () {
      final before = snap([
        _node('0/1/2', 'android.widget.Button', t: 'Send',
            r: 'com.example:id/send', f: kFlagClickable | kFlagEnabled),
      ], id: 'n51');
      final after = snap([
        _node('0/1/2', 'android.widget.Button', t: 'Submit',
            r: 'com.example:id/send', f: kFlagClickable | kFlagEnabled),
      ]);
      final resolved = resolveRef(before, after, 'n0');
      expect(resolved, isA<ResolveFailure>());
      expect((resolved as ResolveFailure).kind, 'STALE_TARGET');
      expect(resolved.message, contains('gone from the live screen'));
    });

    test('a new duplicate fails with AMBIGUOUS_TARGET and both candidates', () {
      final before = snap([
        _node('0/1/2', 'android.widget.Button', t: 'Allow',
            f: kFlagClickable | kFlagEnabled, x: 'Camera'),
      ], id: 'n52');
      final after = snap([
        _node('0/1/2', 'android.widget.Button', t: 'Allow',
            f: kFlagClickable | kFlagEnabled, x: 'Camera'),
        _node('0/5/0', 'android.widget.Button', t: 'Allow',
            f: kFlagClickable | kFlagEnabled, x: 'Camera'),
      ]);
      final resolved = resolveRef(before, after, 'n0');
      expect(resolved, isA<ResolveFailure>());
      final failure = resolved as ResolveFailure;
      expect(failure.kind, 'AMBIGUOUS_TARGET');
      expect(failure.candidates, hasLength(2));
      expect(failure.candidates.first, startsWith('n0'));
      expect(failure.candidates.last, startsWith('n1'));
    });

    test('a removed element fails with STALE_TARGET and near candidates', () {
      final before = snap([
        _node('0/1/2', 'android.widget.Button', t: 'Battery',
            f: kFlagClickable | kFlagEnabled),
      ], id: 'n53');
      final after = snap([
        _node('0/3', 'android.widget.Button', t: 'Battery usage',
            f: kFlagClickable | kFlagEnabled),
      ]);
      final resolved = resolveRef(before, after, 'n0');
      expect(resolved, isA<ResolveFailure>());
      final failure = resolved as ResolveFailure;
      expect(failure.kind, 'STALE_TARGET');
      expect(failure.candidates.single, contains('Battery usage'));
    });

    test('an enabled=false match blocks the action', () {
      final before = snap([
        _node('0/1', 'android.widget.Button', t: 'Send',
            f: kFlagClickable | kFlagEnabled),
      ], id: 'n54');
      final after = snap([
        _node('0/1', 'android.widget.Button', t: 'Send', f: kFlagClickable),
      ]);
      final resolved = resolveRef(before, after, 'n0');
      expect(resolved, isA<ResolveFailure>());
      expect((resolved as ResolveFailure).kind, 'TARGET_DISABLED');
    });

    test('a type ref must resolve to an editable field', () {
      final before = snap([
        _node('0/1', 'android.widget.EditText', t: 'Message',
            f: kFlagEditable | kFlagEnabled),
        _node('0/2', 'android.widget.Button', t: 'Send',
            f: kFlagClickable | kFlagEnabled),
      ], id: 'n55');
      final after = snap([
        _node('0/1', 'android.widget.EditText', t: 'Message',
            f: kFlagEditable | kFlagEnabled),
        _node('0/2', 'android.widget.Button', t: 'Send',
            f: kFlagClickable | kFlagEnabled),
      ]);
      final resolved = resolveRef(before, after, 'n1',
          requireEditable: true);
      expect(resolved, isA<ResolveFailure>());
      expect((resolved as ResolveFailure).kind, 'TARGET_NOT_EDITABLE');
    });

    test('identical labels resolve through their section context', () {
      final before = snap([
        _node('0', 'android.widget.TextView', t: 'Camera', f: kFlagEnabled),
        _node('0/0', 'android.widget.Button', t: 'Allow',
            f: kFlagClickable | kFlagEnabled, x: 'Camera'),
        _node('1', 'android.widget.TextView', t: 'Microphone', f: kFlagEnabled),
        _node('1/0', 'android.widget.Button', t: 'Allow',
            f: kFlagClickable | kFlagEnabled, x: 'Microphone'),
      ], id: 'n56');
      final after = snap([
        _node('0', 'android.widget.TextView', t: 'Camera', f: kFlagEnabled),
        _node('0/0', 'android.widget.Button', t: 'Allow',
            f: kFlagClickable | kFlagEnabled, x: 'Camera'),
        _node('1', 'android.widget.TextView', t: 'Microphone', f: kFlagEnabled),
        _node('1/0', 'android.widget.Button', t: 'Allow',
            f: kFlagClickable | kFlagEnabled, x: 'Microphone'),
      ]);
      final resolved = resolveRef(before, after, 'n3');
      expect(resolved, isA<ResolvedTarget>());
      expect((resolved as ResolvedTarget).element.path, [1, 0]);
    });

    test('an unknown ref is a stale failure, not a crash', () {
      final before = snap(const [], id: 'n57');
      final resolved = resolveRef(before, snap(const []), 'n99');
      expect(resolved, isA<ResolveFailure>());
      expect((resolved as ResolveFailure).kind, 'STALE_TARGET');
    });
  });

  group('step parsing', () {
    test('compact ref steps parse with their params', () {
      final steps = parseUiSteps(jsonEncode([
        {'tap': 'n3'},
        {'type': 'n7', 'text': 'hello', 'clear': true},
        {'scroll': 'n5', 'direction': 'backward'},
        {'toggle': 'n9'},
        {'longPress': 'n3'},
        {'openApp': 'com.whatsapp'},
        {'press': 'back'},
      ]));
      expect(steps, hasLength(7));
      expect(steps.every((s) => !s.legacy), isTrue);
      expect(steps[0].action, 'tap');
      expect(steps[0].ref, 'n3');
      expect(steps[1].needsSnapshot, isTrue);
      expect(steps[1].params['text'], 'hello');
      expect(steps[5].action, 'openApp');
      expect(steps[5].needsSnapshot, isFalse);
      expect(steps[6].action, 'press');
      expect(steps[6].ref, 'back');
    });

    test('legacy op steps still parse and keep their form', () {
      final steps = parseUiSteps(jsonEncode([
        {'op': 'tapText', 'text': 'Settings'},
        {'op': 'tap', 'x': 540, 'y': 1200},
        {'op': 'sleep', 'ms': 300},
      ]));
      expect(steps.every((s) => s.legacy), isTrue);
      expect(steps[1].needsSnapshot, isFalse);
    });

    test('bad steps name their 1-based index', () {
      expect(
        () => parseUiSteps('[{"tap":"n3"},{"tap":"n4","type":"n9"}]'),
        throwsA(isA<StepError>().having(
            (e) => e.index, 'index', 2).having(
            (e) => e.toString(), 'text', contains('exactly one action'))),
      );
      expect(
        () => parseUiSteps('[{"op":"tap","x":10,"y":20},{"op":"fly"}]'),
        throwsA(isA<StepError>().having((e) => e.index, 'index', 2)),
      );
      expect(
        () => parseUiSteps('[{"type":"n7"}]'),
        throwsA(isA<StepError>().having(
            (e) => e.index, 'index', 1).having(
            (e) => e.toString(), 'text', contains('type needs "text"'))),
      );
      expect(
        () => parseUiSteps('[42]'),
        throwsA(isA<StepError>().having((e) => e.index, 'index', 1)),
      );
      expect(() => parseUiSteps('[]'), throwsFormatException);
      expect(() => parseUiSteps('{"op":"tap"}'), throwsFormatException);
    });

    test('legacy ops validate their arguments before anything runs', () {
      StepError errorAt(String raw) {
        try {
          parseUiSteps(raw);
        } on StepError catch (e) {
          return e;
        }
        fail('expected StepError for $raw');
      }

      // Label steps need non-empty text.
      expect(errorAt('[{"op":"tapText"}]').index, 1);
      expect(errorAt('[{"op":"scrollTo","text":"  "}]').toString(),
          contains('needs a non-empty "text"'));
      expect(errorAt('[{"op":"waitFor"}]').index, 1);
      expect(errorAt('[{"op":"find","text":3}]').index, 1);
      // Coordinate steps need numbers (the runners cast unconditionally).
      expect(errorAt('[{"op":"tap","x":10}]').toString(),
          contains('numeric "y"'));
      expect(errorAt('[{"op":"swipe","x1":0,"y1":0,"x2":9}]').toString(),
          contains('numeric "y2"'));
      // openApp needs a target; type needs its string.
      expect(errorAt('[{"op":"openApp"}]').toString(), contains('"query"'));
      expect(errorAt('[{"op":"type","text":7}]').index, 1);
      // A bad later step fails the whole batch at its own index.
      expect(
        errorAt('[{"op":"sleep","ms":10},{"op":"tapText"}]').index,
        2,
      );
      // Valid forms still parse.
      final ok = parseUiSteps(jsonEncode([
        {'op': 'openApp', 'app': 'Settings'},
        {'op': 'press'},
        {'op': 'sleep'},
      ]));
      expect(ok, hasLength(3));
    });
  });

  group('ui_do batches over the bridge', () {
    test('a ref batch runs, prints step lines and appends a snapshot', () async {
      SnapshotCache.put(snap([
        _node('0/1', 'android.widget.Button', t: 'Battery',
            r: 'com.example:id/b', f: kFlagClickable | kFlagEnabled),
        _node('0/2', 'android.widget.EditText', t: 'Search',
            f: kFlagEditable | kFlagEnabled),
      ], id: 'n60'));

      deviceReply = (method, args) => switch (method) {
            'uiCapture' => _capture([
                _node('0/1', 'android.widget.Button', t: 'Battery',
                    r: 'com.example:id/b', f: kFlagClickable | kFlagEnabled),
                _node('0/2', 'android.widget.EditText', t: 'Search',
                    f: kFlagEditable | kFlagEnabled),
              ], id: 77),
            'uiAct' => args['action'] == 'type'
                ? {'ok': true, 'detail': 'typed 5 char(s) into "Search"'}
                : {'ok': true, 'detail': 'tapped "Battery"'},
            _ => {'ok': true},
          };

      final result = await run('ui_do', {
        'steps': jsonEncode([
          {'tap': 'n0'},
          {'type': 'n1', 'text': 'hello'},
          {'press': 'back'},
        ]),
        'snapshotId': 'n60',
      });

      expect(result.isError, isFalse);
      expect(result.content, startsWith('3 step(s) ·'));
      expect(result.content, contains('ok   1. tap n0'));
      expect(result.content, contains('typed 5 char(s)'));
      expect(result.content, contains('pressed back'));
      expect(result.content, contains('snapshot:'));
      // The appended snapshot got a fresh id and is now the cached one.
      final tailId = RegExp('snapshot:\\nscreen (n\\d+) ')
              .firstMatch(result.content)!
              .group(1)!;
      expect(result.content, contains('screen $tailId com.example 1080x2400'));
      expect(SnapshotCache.last()?.id, tailId);
      // One capture before each ref step plus one for the tail; press is local.
      final captures =
          deviceCalls.where((c) => c.method == 'uiCapture').length;
      expect(captures, 3);
      final acts = deviceCalls.where((c) => c.method == 'uiAct').toList();
      expect(acts, hasLength(2));
      expect(acts.first.args['action'], 'tap');
      expect(acts.first.args['captureId'], 77);
      expect(acts.first.args['expected'], 'Battery');
      expect(acts.last.args['action'], 'type');
      expect(acts.last.args['text'], 'hello');
    });

    test('a stale ref stops the run at that step with live candidates', () async {
      SnapshotCache.put(snap([
        _node('0/1', 'android.widget.Button', t: 'Battery',
            f: kFlagClickable | kFlagEnabled),
      ], id: 'n62'));

      deviceReply = (method, args) => switch (method) {
            'uiCapture' => _capture([
                _node('0/3', 'android.widget.Button', t: 'Battery usage',
                    f: kFlagClickable | kFlagEnabled),
                _node('0/4', 'android.widget.Button', t: 'Storage',
                    f: kFlagClickable | kFlagEnabled),
              ], id: 78),
            _ => null,
          };

      final result = await run('ui_do', {
        'steps': jsonEncode([
          {'tap': 'n0'},
          {'tap': 'n0'},
        ]),
        'snapshotId': 'n62',
      });

      expect(result.isError, isTrue);
      expect(result.content, contains('stopped at step 1 (STALE_TARGET)'));
      expect(result.content, contains('STALE_TARGET: "Battery" (n0)'));
      expect(result.content, contains('current candidates:'));
      expect(result.content, contains('"Battery usage"'));
      // Never fell back to coordinates: no act call was ever made.
      expect(deviceCalls.where((c) => c.method == 'uiAct'), isEmpty);
    });

    test('the run stops at the failing step and never reaches the next', () async {
      SnapshotCache.put(snap([
        _node('0/1', 'android.widget.Button', t: 'Keep',
            f: kFlagClickable | kFlagEnabled),
        _node('0/2', 'android.widget.Button', t: 'Gone',
            f: kFlagClickable | kFlagEnabled),
        _node('0/3', 'android.widget.Button', t: 'Third',
            f: kFlagClickable | kFlagEnabled),
      ], id: 'n63'));

      deviceReply = (method, args) => switch (method) {
            // Two identical "Gone" rows: step 2 must come back AMBIGUOUS.
            'uiCapture' => _capture([
                _node('0/1', 'android.widget.Button', t: 'Keep',
                    f: kFlagClickable | kFlagEnabled),
                _node('0/9', 'android.widget.Button', t: 'Gone',
                    f: kFlagClickable | kFlagEnabled, x: 'Section one'),
                _node('0/7', 'android.widget.Button', t: 'Gone',
                    f: kFlagClickable | kFlagEnabled, x: 'Section one'),
              ], id: 80),
            'uiAct' => {'ok': true, 'detail': 'tapped "Keep"'},
            _ => null,
          };

      final result = await run('ui_do', {
        'steps': jsonEncode([
          {'tap': 'n0'},
          {'tap': 'n1'},
          {'tap': 'n0'},
        ]),
        'snapshotId': 'n63',
      });

      expect(result.isError, isTrue);
      expect(result.content, contains('ok   1. tap n0'));
      expect(result.content, contains('FAIL 2. tap n1'));
      expect(result.content, contains('AMBIGUOUS_TARGET'));
      expect(result.content, contains('now appears 2 times'));
      // Step 3 never ran: one act, and step 1's capture is the only resolution
      // walk plus the failing step's.
      expect(deviceCalls.where((c) => c.method == 'uiAct').length, 1);
    });

    test('ref steps without a usable snapshot refuse to run', () async {
      final result = await run('ui_do', {
        'steps': jsonEncode([
          {'tap': 'n3'},
        ]),
      });
      expect(result.isError, isTrue);
      expect(result.content, contains('Call ui_snapshot first'));
      expect(deviceCalls, isEmpty);
    });

    test('a type step refuses a non-editable target', () async {
      SnapshotCache.put(snap([
        _node('0/1', 'android.widget.EditText', t: 'Search',
            f: kFlagEditable | kFlagEnabled),
      ], id: 'n64'));
      deviceReply = (method, args) => switch (method) {
            'uiCapture' => _capture([
                _node('0/1', 'android.widget.Button', t: 'Search',
                    f: kFlagClickable | kFlagEnabled),
              ], id: 81),
            _ => null,
          };
      final result = await run('ui_do', {
        'steps': jsonEncode([
          {'type': 'n0', 'text': 'hi'},
        ]),
        'snapshotId': 'n64',
      });
      expect(result.isError, isTrue);
      expect(result.content, contains('TARGET_NOT_EDITABLE'));
      // No typing happened.
      expect(deviceCalls.where((c) => c.method == 'uiAct'), isEmpty);
    });

    test('the focused-only type error passes through unchanged', () async {
      deviceReply = (method, args) => switch (method) {
            'typeText' => {
                'ok': false,
                'reason':
                    'No text field has focus. Tap the field first (or use a ui_do type ref), then type.'
              },
            _ => {'ok': true},
          };
      // A mixed batch (compact press + legacy type) runs through the
      // orchestrator, so the bridge's focused-only reason is what surfaces.
      final result = await run('ui_do', {
        'steps': jsonEncode([
          {'press': 'back'},
          {'op': 'type', 'text': 'hello'},
        ]),
      });
      expect(result.isError, isTrue);
      expect(result.content, contains('FAIL 2. type'));
      expect(result.content, contains('No text field has focus'));

      // The bare type_text tool carries the same contract.
      final direct = await run('type_text', {'text': 'hello'});
      expect(direct.isError, isTrue);
      expect(direct.content, contains('No text field has focus'));
    });
  });

  group('ui_snapshot tool', () {
    test('captures, caches and formats; pagination needs no second capture',
        () async {
      var captures = 0;
      deviceReply = (method, args) => switch (method) {
            'uiCapture' => () {
                  captures++;
                  return _capture([
                    for (var i = 0; i < 500; i++)
                      _node('0/$i', 'android.widget.Button', t: 'Row $i',
                          f: kFlagClickable | kFlagEnabled),
                  ], id: 90 + captures);
                }(),
            _ => null,
          };

      final first = await run('ui_snapshot', {});
      expect(first.isError, isFalse);
      final id =
          RegExp(r'screen (n\d+) ').firstMatch(first.content)!.group(1)!;
      expect(first.content, startsWith('screen $id com.example'));
      expect(first.content, contains('truncated=true'));
      expect(captures, 1);

      final lastRef =
          RegExp(r'after="n(\d+)"').firstMatch(first.content)!.group(1)!;
      final page = await run('ui_snapshot', {'after': 'n$lastRef'});
      expect(page.isError, isFalse);
      expect(page.content, startsWith('screen $id com.example'));
      // Served from the cache: no fresh bridge walk for the continuation.
      expect(captures, 1);
    });

    test('bounds=true appends pixel bounds per line', () async {
      deviceReply = (method, args) => switch (method) {
            'uiCapture' => _capture([
                _node('0/0', 'android.widget.Button', t: 'OK',
                    b: const [10, 20, 210, 90], f: kFlagClickable | kFlagEnabled),
              ], id: 95),
            _ => null,
          };
      final result = await run('ui_snapshot', {'bounds': true});
      expect(result.content, contains('[10,20][210,90]'));
    });
  });

  group('scroll end detection messages', () {
    test('end=true reads as reached-the-end; end=false says the list moves',
        () async {
      deviceReply = (method, args) => switch (method) {
            'uiScrollTo' =>
              '{"found":false,"swipes":4,"end":true,"elapsedMs":900}',
            _ => null,
          };
      final end = await run('ui_scroll_to', {'text': 'About phone'});
      expect(end.isError, isFalse);
      expect(end.content,
          contains('Reached the end after 4 swipe(s) and nothing says'));

      deviceReply = (method, args) => switch (method) {
            'uiScrollTo' =>
              '{"found":false,"swipes":6,"end":false,"elapsedMs":1200}',
            _ => null,
          };
      final more = await run('ui_scroll_to', {'text': 'About phone'});
      expect(more.content, contains('The list can still scroll'));
      expect(more.content, contains('raise max_swipes'));
    });
  });
}
