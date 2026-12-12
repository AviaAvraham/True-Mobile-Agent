// Dart - test/inline_transcript_test.dart - flat chronological transcript
//
// Covers the entry builder (splitTranscript: user/body/thinking/tool-run
// interleaved in order, consecutive calls grouped, last-body flags), the
// collapsed tool-run line (+ N commands/tools, failed suffix), the inline
// widgets (collapsed by default, tap to expand, live auto-open, per-entry
// persistence), and formatTokens.
import 'package:flutter/material.dart';
import 'package:flutter/semantics.dart'
    show SemanticsData, SemanticsFlag, SemanticsNode;
import 'package:flutter_test/flutter_test.dart';

import 'package:mobile_agent/core/models.dart';
import 'package:mobile_agent/ui/theme.dart';
import 'package:mobile_agent/ui/widgets.dart';

Widget harness(Widget child) => MaterialApp(
      theme: buildAppTheme(),
      home: Scaffold(body: child),
    );

ChatMessage assistant({
  String id = 'a1',
  String text = '',
  String reasoning = '',
  bool streaming = false,
  Usage? usage,
}) =>
    ChatMessage(
      id: id,
      role: Role.assistant,
      text: text,
      reasoning: reasoning,
      streaming: streaming,
      usage: usage,
    );

ChatMessage toolRow(
  String id, {
  String name = 'read_file',
  String args = '{}',
  String text = 'ok',
  bool error = false,
}) =>
    ChatMessage(
      id: id,
      role: Role.tool,
      text: text,
      toolName: name,
      toolArgs: args,
      isError: error,
    );

const shellArgs = '{"command": "adb install -r dist/app.apk"}';

/// Walks the semantics tree for the node carrying [label].
SemanticsData? semanticsDataOf(SemanticsNode node, String label) {
  if (node.label == label) return node.getSemanticsData();
  SemanticsData? found;
  node.visitChildren((child) {
    final data = semanticsDataOf(child, label);
    if (data != null) {
      found = data;
      return false;
    }
    return true;
  });
  return found;
}

void main() {
  test('formatTokens: compact up the magnitudes', () {
    expect(formatTokens(0), '0');
    expect(formatTokens(999), '999');
    expect(formatTokens(1000), '1k');
    expect(formatTokens(4200), '4.2k');
    expect(formatTokens(12500), '12.5k');
    expect(formatTokens(1300000), '1.3M');
    expect(formatTokens(4000000), '4M');
    expect(formatTokens(12345678), '12.3M');
  });

  test('toolGroupLine: counts, singulars, failed suffix', () {
    expect(toolGroupLine(commands: 5), '+ 5 commands');
    expect(toolGroupLine(commands: 1, tools: 1), '+ 1 command, 1 tool');
    expect(toolGroupLine(tools: 2, failed: 1), '+ 2 tools · 1 failed');
    expect(toolGroupLine(tools: 1), '+ 1 tool');
    expect(toolGroupLine(), '');
  });

  test('splitTranscript interleaves entries in transcript order', () {
    final messages = [
      ChatMessage(id: 'u1', role: Role.user, text: 'go'),
      assistant(id: 'a1', reasoning: 'r1', text: 'first'),
      toolRow('t1'),
      toolRow('t2', name: 'run_command', args: shellArgs),
      assistant(id: 'a2', reasoning: 'r2', text: 'second'),
      ChatMessage(id: 'u2', role: Role.user, text: 'again'),
      assistant(id: 'a3', text: 'done'),
      ChatMessage(id: 's1', role: Role.system, text: 'ignored'),
    ];
    final entries = splitTranscript(messages);
    expect(
      entries.map((e) => e.kind).toList(),
      [
        TranscriptEntryKind.user,
        TranscriptEntryKind.thinking,
        TranscriptEntryKind.body,
        TranscriptEntryKind.tools,
        TranscriptEntryKind.thinking,
        TranscriptEntryKind.body,
        TranscriptEntryKind.user,
        TranscriptEntryKind.body,
      ],
    );
    expect(entries[0].message?.id, 'u1');
    expect(entries[1].message?.id, 'a1');
    expect(entries[3].tools.map((m) => m.id), ['t1', 't2']);
    // Usage/copy live on the last body segment of each turn only.
    expect(entries[2].isLastBodyOfTurn, isFalse);
    expect(entries[5].isLastBodyOfTurn, isTrue);
    expect(entries[7].isLastBodyOfTurn, isTrue);
  });

  test('splitTranscript groups only consecutive calls', () {
    final entries = splitTranscript([
      ChatMessage(id: 'u1', role: Role.user, text: 'go'),
      assistant(id: 'a1'),
      toolRow('t1'),
      assistant(id: 'a2', text: 'middle'),
      toolRow('t2'),
      assistant(id: 'a3', text: 'end'),
    ]);
    final groups = entries
        .where((e) => e.kind == TranscriptEntryKind.tools)
        .toList();
    expect(groups, hasLength(2));
    expect(groups[0].tools.map((m) => m.id), ['t1']);
    expect(groups[1].tools.map((m) => m.id), ['t2']);
  });

  test('toolActivities previews truncate at a fixed character budget', () {
    final long = 'x' * 100;
    final activities = toolActivities([
      toolRow('t', name: 'run_command', args: '{"command": "$long"}'),
    ]);
    expect(activities.single.preview.length, 65);
    expect(activities.single.preview.endsWith('…'), isTrue);
  });

  testWidgets('a tool run collapses to one muted line, tap expands rows',
      (tester) async {
    await tester.pumpWidget(harness(ToolActivityGroup(
      calls: [
        toolRow('ig-t1', name: 'ui_do', args: '{"steps": []}'),
        toolRow('ig-t2', name: 'run_command', args: shellArgs, text: 'exit: 0'),
      ],
    )));
    await tester.pump(const Duration(milliseconds: 50));

    expect(find.text('+ 1 command, 1 tool'), findsOneWidget);
    expect(find.byIcon(Icons.expand_more), findsOneWidget);
    // Collapsed by default: no rows visible.
    expect(find.text('Tool'), findsNothing);
    expect(find.text('Command'), findsNothing);

    await tester.tap(find.text('+ 1 command, 1 tool'));
    await tester.pump(const Duration(milliseconds: 50));

    expect(find.byIcon(Icons.expand_less), findsOneWidget);
    expect(find.text('Tool'), findsOneWidget);
    expect(find.text('Command'), findsOneWidget);
    expect(find.byIcon(Icons.build_outlined), findsOneWidget);
    expect(find.byIcon(Icons.terminal), findsOneWidget);
  });

  testWidgets('a live tool run shows a spinner and stays collapsed',
      (tester) async {
    await tester.pumpWidget(harness(ToolActivityGroup(calls: [
      toolRow('ig-live', text: 'running…', args: '{"path": "/sd"}'),
    ])));
    // Never pumpAndSettle: the spinner animates forever.
    await tester.pump(const Duration(milliseconds: 50));

    expect(find.text('+ 1 tool'), findsOneWidget);
    expect(find.byType(CircularProgressIndicator), findsWidgets);
    // Collapsed even while live: rows appear only on tap.
    expect(find.text('Tool'), findsNothing);
    expect(find.text('running…'), findsNothing);

    await tester.tap(find.text('+ 1 tool'));
    await tester.pump(const Duration(milliseconds: 50));
    expect(find.text('Tool'), findsOneWidget);
  });

  testWidgets('expanded state persists per entry id across rebuilds',
      (tester) async {
    Widget build(String firstId) => harness(ToolActivityGroup(calls: [
          assistantTool(firstId),
        ]));

    await tester.pumpWidget(build('ig-p1'));
    await tester.pump(const Duration(milliseconds: 50));
    expect(find.text('Tool'), findsNothing);

    await tester.tap(find.text('+ 1 tool'));
    await tester.pump(const Duration(milliseconds: 50));
    expect(find.text('Tool'), findsOneWidget);

    // Unmount entirely, then remount the same entry id: survives.
    await tester.pumpWidget(harness(const SizedBox()));
    await tester.pumpWidget(build('ig-p1'));
    await tester.pump(const Duration(milliseconds: 50));
    expect(find.text('Tool'), findsOneWidget);

    // A different entry id is independent and starts collapsed.
    await tester.pumpWidget(build('ig-p2'));
    await tester.pump(const Duration(milliseconds: 50));
    expect(find.text('Tool'), findsNothing);

    // Collapsing again also persists.
    await tester.pumpWidget(build('ig-p1'));
    await tester.pump(const Duration(milliseconds: 50));
    await tester.tap(find.text('+ 1 tool'));
    await tester.pump(const Duration(milliseconds: 50));
    expect(find.text('Tool'), findsNothing);
    await tester.pumpWidget(harness(const SizedBox()));
    await tester.pumpWidget(build('ig-p1'));
    await tester.pump(const Duration(milliseconds: 50));
    expect(find.text('Tool'), findsNothing);
  });

  testWidgets('rows never wrap: one line, ellipsized, at narrow width',
      (tester) async {
    const longCommand =
        'flutter build apk --debug --target-platform android-arm64 && adb install -r dist/app.apk';
    await tester.pumpWidget(harness(Center(
      child: SizedBox(
        width: 220,
        child: ToolActivityGroup(calls: [
          toolRow('ig-n1',
              name: 'run_command',
              args: '{"command": "$longCommand"}',
              text: 'exit: 0'),
        ]),
      ),
    )));
    await tester.pump(const Duration(milliseconds: 50));

    await tester.tap(find.text('+ 1 command'));
    await tester.pump(const Duration(milliseconds: 50));

    // No RenderFlex overflow at 220 px.
    expect(tester.takeException(), isNull);
    final preview = tester.widget<Text>(find.textContaining('flutter build'));
    expect(preview.maxLines, 1);
    expect(preview.overflow, TextOverflow.ellipsis);
    expect(preview.softWrap, isFalse);
  });

  testWidgets('tapping a row expands its full output in place',
      (tester) async {
    await tester.pumpWidget(harness(ToolActivityGroup(calls: [
      toolRow('ig-d1',
          text: 'first line\nRESULT-PAYLOAD-42',
          args: '{"path": "/sdcard/x.txt"}'),
    ])));
    await tester.pump(const Duration(milliseconds: 50));
    await tester.tap(find.text('+ 1 tool'));
    await tester.pump(const Duration(milliseconds: 50));

    expect(find.textContaining('RESULT-PAYLOAD-42'), findsNothing);
    await tester.tap(find.text('Tool'));
    await tester.pump(const Duration(milliseconds: 50));

    expect(find.byType(ToolOutputBlock), findsOneWidget);
    expect(find.text('args  {"path": "/sdcard/x.txt"}'), findsOneWidget);
    expect(find.textContaining('RESULT-PAYLOAD-42'), findsOneWidget);

    await tester.tap(find.text('Tool'));
    await tester.pump(const Duration(milliseconds: 50));
    expect(find.byType(ToolOutputBlock), findsNothing);
  });

  testWidgets('a failed call keeps the suffix and danger styling',
      (tester) async {
    await tester.pumpWidget(harness(ToolActivityGroup(calls: [
      toolRow('ig-f1',
          name: 'run_command',
          args: '{"command": "rm -rf /"}',
          text: 'permission denied',
          error: true),
    ])));
    await tester.pump(const Duration(milliseconds: 50));

    // The line carries the failure so a collapse never hides it.
    expect(find.text('+ 1 command · 1 failed'), findsOneWidget);

    await tester.tap(find.text('+ 1 command · 1 failed'));
    await tester.pump(const Duration(milliseconds: 50));

    expect(find.text('Command failed'), findsOneWidget);
    final label =
        tester.widget<Text>(find.text('Command failed')).style?.color;
    expect(label, kDanger);
    final glyph = tester.widget<Icon>(find.byIcon(Icons.terminal)).color;
    expect(glyph, kDanger);

    await tester.tap(find.text('Command failed'));
    await tester.pump(const Duration(milliseconds: 50));
    final output =
        tester.widget<Text>(find.textContaining('permission denied').last);
    expect(output.style?.color, kDanger);
  });

  testWidgets('thinking renders as a Thought row, collapsed until tapped',
      (tester) async {
    await tester.pumpWidget(harness(ThinkingInline(
      message: assistant(
          id: 'ig-th1',
          reasoning: 'first thought line\nmore reasoning depth here'),
    )));
    await tester.pump(const Duration(milliseconds: 50));

    // Old row shape: icon, label, one-line mono preview of the reasoning.
    expect(find.text('Thought'), findsOneWidget);
    expect(find.byIcon(Icons.psychology_outlined), findsOneWidget);
    expect(find.text('first thought line'), findsOneWidget);
    expect(find.byType(ToolOutputBlock), findsNothing);
    expect(find.textContaining('more reasoning depth'), findsNothing);

    await tester.tap(find.text('Thought'));
    await tester.pump(const Duration(milliseconds: 50));
    expect(find.byType(ToolOutputBlock), findsOneWidget);
    expect(find.textContaining('more reasoning depth'), findsOneWidget);
    expect(find.textContaining('args'), findsNothing);

    // Streaming: collapsed with a spinner in place of the icon; tapping
    // expands, tapping again collapses and it stays collapsed.
    await tester.pumpWidget(harness(ThinkingInline(
      message: assistant(
          id: 'ig-th2', reasoning: 'live reasoning', streaming: true),
    )));
    await tester.pump(const Duration(milliseconds: 50));
    expect(find.text('Thought'), findsOneWidget);
    expect(find.byType(CircularProgressIndicator), findsOneWidget);
    expect(find.byType(ToolOutputBlock), findsNothing);

    await tester.tap(find.text('Thought'));
    await tester.pump(const Duration(milliseconds: 50));
    expect(find.byType(ToolOutputBlock), findsOneWidget);
    await tester.tap(find.text('Thought'));
    await tester.pump(const Duration(milliseconds: 50));
    expect(find.byType(ToolOutputBlock), findsNothing);
  });

  test('splitTranscript emits thinking for usage-only reasoning turns',
      () async {
    final entries = splitTranscript([
      ChatMessage(id: 'u1', role: Role.user, text: 'go'),
      assistant(
        id: 'a1',
        text: '527',
        usage: const Usage(prompt: 9000, completion: 80, reasoning: 53),
      ),
      assistant(id: 'a2', text: 'no thinking here'),
    ]);
    expect(
      entries.map((e) => e.kind).toList(),
      [
        TranscriptEntryKind.user,
        TranscriptEntryKind.thinking,
        TranscriptEntryKind.body,
        TranscriptEntryKind.body,
      ],
    );
  });

  testWidgets('a summary-less thought row says so honestly', (tester) async {
    await tester.pumpWidget(harness(ThinkingInline(
      message: assistant(
        id: 'ig-th3',
        usage: const Usage(prompt: 9000, completion: 80, reasoning: 484),
      ),
    )));
    await tester.pump(const Duration(milliseconds: 50));

    expect(find.text('Thought'), findsOneWidget);
    expect(
        find.textContaining('summary unavailable'), findsOneWidget);
    await tester.tap(find.text('Thought'));
    await tester.pump(const Duration(milliseconds: 50));
    expect(find.byType(ToolOutputBlock), findsOneWidget);
    expect(find.textContaining('484 reasoning tokens'), findsOneWidget);
    expect(find.textContaining('no readable summary'), findsOneWidget);
  });

  testWidgets('the group line and rows expose buttons with semantics labels',
      (tester) async {
    final handle = tester.ensureSemantics();
    try {
      await tester.pumpWidget(harness(ToolActivityGroup(calls: [
        toolRow('ig-s1',
            name: 'run_command', args: shellArgs, text: 'exit: 0'),
      ])));
      await tester.pump(const Duration(milliseconds: 50));
      // The binding's pipelineOwner is the one carrying the semantics tree;
      // newer bindings deprecate the getter although framework tests still
      // use it, so the one ignore keeps `flutter analyze` clean.
      // ignore: deprecated_member_use
      final root = tester.binding.pipelineOwner.semanticsOwner!.rootSemanticsNode!;

      final collapsed = semanticsDataOf(root, '+ 1 command, collapsed');
      expect(collapsed, isNotNull);
      expect(collapsed!.hasFlag(SemanticsFlag.isButton), isTrue);

      await tester.tap(find.bySemanticsLabel('+ 1 command, collapsed'));
      await tester.pump(const Duration(milliseconds: 50));
      expect(
        find.bySemanticsLabel('+ 1 command, expanded'),
        findsOneWidget,
      );

      final row =
          semanticsDataOf(root, 'Command: adb install -r dist/app.apk');
      expect(row, isNotNull);
      expect(row!.hasFlag(SemanticsFlag.isButton), isTrue);
    } finally {
      handle.dispose();
    }
  });
}

/// One finished tool call whose entry id is its own message id.
ChatMessage assistantTool(String id) => toolRow(id, text: 'RESULT-42');
