// Dart - test/turn_summary_test.dart - one collapsible summary per turn
//
// Covers the grouping (splitTranscript), the header line (counts by kind,
// singular, zero-dropped, failed suffix, Running prefix), the panel rows
// (kinds, icons, previews, failure), the collapse-on-first-answer-token
// rule, per-group-id persistence of the expanded state, and the single-line
// row layout at narrow widths.
//
// The expanded/collapsed choice lives in a process-wide map keyed by group
// id, so every test uses its own ids to stay independent.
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
  List<ToolCall> toolCalls = const [],
  Usage? usage,
}) =>
    ChatMessage(
      id: id,
      role: Role.assistant,
      text: text,
      reasoning: reasoning,
      streaming: streaming,
      toolCalls: toolCalls,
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
  test('header line: counts by kind, zero categories dropped', () {
    expect(turnHeaderLine(tools: 12, commands: 8, thoughts: 2),
        'Used 12 tools, 8 commands, 2 thoughts');
    expect(turnHeaderLine(tools: 3, commands: 0, thoughts: 2),
        'Used 3 tools, 2 thoughts');
    expect(turnHeaderLine(tools: 0, commands: 3, thoughts: 0),
        'Used 3 commands');
    // The spec's own example: never call everything tools.
    expect(turnHeaderLine(tools: 0, commands: 3, thoughts: 2),
        'Used 3 commands, 2 thoughts');
  });

  test('header line: singular forms', () {
    expect(turnHeaderLine(tools: 1, commands: 1, thoughts: 1),
        'Used 1 tool, 1 command, 1 thought');
    expect(turnHeaderLine(commands: 1), 'Used 1 command');
    expect(turnHeaderLine(thoughts: 1), 'Used 1 thought');
  });

  test('header line: failed suffix and live prefix', () {
    expect(turnHeaderLine(tools: 2, failed: 1), 'Used 2 tools · 1 failed');
    expect(turnHeaderLine(commands: 3, failed: 2), 'Used 3 commands · 2 failed');
    expect(turnHeaderLine(tools: 3, commands: 2, running: true),
        'Running · 3 tools, 2 commands');
    expect(turnHeaderLine(commands: 1, failed: 1, running: true),
        'Running · 1 command · 1 failed');
    expect(turnHeaderLine(tools: 0, commands: 0, thoughts: 0), '');
  });

  test('header line: token totals append after the counts', () {
    expect(
      turnHeaderLine(tools: 1, tokensIn: 4200, tokensOut: 900),
      'Used 1 tool · 4.2k in / 900 out',
    );
    expect(
      turnHeaderLine(
          tools: 12, commands: 8, thoughts: 2, tokensIn: 4200, tokensOut: 900),
      'Used 12 tools, 8 commands, 2 thoughts · 4.2k in / 900 out',
    );
    // One side missing: the whole segment is omitted.
    expect(turnHeaderLine(tools: 1, tokensIn: 4200), 'Used 1 tool');
    expect(turnHeaderLine(tools: 1, tokensOut: 900), 'Used 1 tool');
    // The segment survives the live prefix and the failed suffix.
    expect(
      turnHeaderLine(
          commands: 1, failed: 1, running: true, tokensIn: 4000, tokensOut: 250),
      'Running · 1 command · 1 failed · 4k in / 250 out',
    );
  });

  test('header line: the cached segment rides inside the token part', () {
    // The spec's own example shape.
    expect(
      turnHeaderLine(
          tools: 3, tokensIn: 16900, tokensOut: 95, tokensCached: 15400),
      'Used 3 tools · 16.9k in (15.4k cached) / 95 out',
    );
    // Fully cached: same number twice, still both shown.
    expect(
      turnHeaderLine(
          tools: 1, tokensIn: 4200, tokensOut: 900, tokensCached: 4200),
      'Used 1 tool · 4.2k in (4.2k cached) / 900 out',
    );
    // Zero or missing cached: no segment, the old form exactly.
    expect(
      turnHeaderLine(tools: 1, tokensIn: 4200, tokensOut: 900, tokensCached: 0),
      'Used 1 tool · 4.2k in / 900 out',
    );
    expect(
      turnHeaderLine(tools: 1, tokensIn: 4200, tokensOut: 900),
      'Used 1 tool · 4.2k in / 900 out',
    );
    // Cached alone (no in/out totals) shows nothing extra.
    expect(turnHeaderLine(tools: 1, tokensCached: 4200), 'Used 1 tool');
  });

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

  test('splitTranscript: user bubbles and one group per turn', () {
    final messages = [
      ChatMessage(id: 'u1', role: Role.user, text: 'go'),
      assistant(id: 'a1'),
      toolRow('t1'),
      toolRow('t2'),
      ChatMessage(id: 'u2', role: Role.user, text: '[image from screen_ui]'),
      assistant(id: 'a2', text: 'done'),
      ChatMessage(id: 's1', role: Role.system, text: 'ignored'),
    ];
    final entries = splitTranscript(messages);
    expect(entries.length, 4);
    expect(entries[0].userMessage?.id, 'u1');
    expect(entries[1].turn?.id, 'a1');
    expect(entries[1].turn?.messages.map((m) => m.id), ['a1', 't1', 't2']);
    expect(entries[2].userMessage?.id, 'u2');
    expect(entries[3].turn?.id, 'a2');
    expect(entries[3].turn?.messages, hasLength(1));
  });

  test('row previews truncate at a fixed character budget', () {
    final long = 'x' * 100;
    final activities = turnActivities(TurnGroup(id: 'g', messages: [
      toolRow('t', name: 'run_command', args: '{"command": "$long"}'),
    ]));
    expect(activities.single.preview.length, 65);
    expect(activities.single.preview.endsWith('…'), isTrue);
  });

  testWidgets('a finished turn renders one header with all three kinds',
      (tester) async {
    final group = TurnGroup(id: 'g-kinds', messages: [
      assistant(id: 'a1', reasoning: 'deliberating'),
      toolRow('t1', name: 'ui_do', args: '{"steps": []}'),
      toolRow('t2', name: 'run_command', args: shellArgs, text: 'exit: 0'),
    ]);
    await tester.pumpWidget(harness(TurnSummary(group: group)));
    await tester.pump(const Duration(milliseconds: 50));

    expect(find.text('Used 1 tool, 1 command, 1 thought'), findsOneWidget);
    expect(find.byIcon(Icons.expand_more), findsOneWidget);
    // Collapsed by default: no rows visible.
    expect(find.text('Tool'), findsNothing);
    expect(find.text('Command'), findsNothing);
    expect(find.text('Thought'), findsNothing);

    await tester.tap(find.text('Used 1 tool, 1 command, 1 thought'));
    await tester.pump(const Duration(milliseconds: 50));

    expect(find.byIcon(Icons.expand_less), findsOneWidget);
    expect(find.text('Tool'), findsOneWidget);
    expect(find.text('Command'), findsOneWidget);
    expect(find.text('Thought'), findsOneWidget);
    expect(find.byIcon(Icons.build_outlined), findsOneWidget);
    expect(find.byIcon(Icons.terminal), findsOneWidget);
    expect(find.byIcon(Icons.psychology_outlined), findsOneWidget);
  });

  testWidgets('zero categories are dropped and singulars are correct',
      (tester) async {
    final group = TurnGroup(id: 'g-zero', messages: [
      assistant(id: 'a1', text: 'done'),
      toolRow('t1', name: 'run_command', args: shellArgs, text: 'exit: 0'),
    ]);
    await tester.pumpWidget(harness(TurnSummary(group: group)));
    await tester.pump(const Duration(milliseconds: 50));

    expect(find.text('Used 1 command'), findsOneWidget);
    expect(find.textContaining('tool'), findsNothing);
    expect(find.textContaining('thought'), findsNothing);
  });

  testWidgets('a multi-step turn counts tools, commands and thoughts together',
      (tester) async {
    final group = TurnGroup(id: 'g-multi', messages: [
      assistant(id: 'a1', reasoning: 'step one thinking'),
      toolRow('t1', name: 'ui_do', args: '{"steps": []}'),
      toolRow('t2', name: 'run_command', args: shellArgs),
      toolRow('t3', name: 'read_file', args: '{"path": "/sdcard/a.txt"}'),
      assistant(id: 'a2', reasoning: 'step two thinking', text: 'All done.'),
    ]);
    await tester.pumpWidget(harness(TurnSummary(group: group)));
    await tester.pump(const Duration(milliseconds: 50));

    expect(find.text('Used 2 tools, 1 command, 2 thoughts'), findsOneWidget);
    // Both answers render below the header, in order.
    expect(find.text('All done.'), findsOneWidget);
  });

  testWidgets('a live turn keeps the panel open with a Running header',
      (tester) async {
    final group = TurnGroup(id: 'g-live', messages: [
      assistant(id: 'a1', reasoning: 'thinking it over', toolCalls: const [
        ToolCall(id: 'c1', name: 'read_file', arguments: '{}'),
      ]),
      toolRow('t1', text: 'running…', args: '{"path": "/sd"}'),
    ]);
    await tester.pumpWidget(harness(TurnSummary(group: group)));
    // Never pumpAndSettle: the spinners animate forever.
    await tester.pump(const Duration(milliseconds: 50));

    expect(find.text('Running · 1 tool, 1 thought'), findsOneWidget);
    // Spinner where "Used" sits, plus the active row's glyph.
    expect(find.byType(CircularProgressIndicator), findsNWidgets(2));
    // The finished thought keeps its icon; the running tool does not show
    // its placeholder or output.
    expect(find.byIcon(Icons.psychology_outlined), findsOneWidget);
    expect(find.text('running…'), findsNothing);
    expect(find.byIcon(Icons.terminal), findsNothing);
  });

  testWidgets('the first answer token collapses the panel for the turn',
      (tester) async {
    TurnSummary build({required String text, required bool streaming}) =>
        TurnSummary(group: TurnGroup(id: 'g-answer', messages: [
          assistant(id: 'a1', text: text, reasoning: 'deliberating',
              streaming: streaming),
          toolRow('t1', text: 'RESULT-42', args: '{"path": "/sd"}'),
        ]));

    // Live with no answer text: the panel stays open.
    await tester.pumpWidget(harness(build(text: '', streaming: true)));
    await tester.pump(const Duration(milliseconds: 50));
    expect(find.text('Running · 1 tool, 1 thought'), findsOneWidget);
    expect(find.text('Tool'), findsOneWidget);
    expect(find.text('Thought'), findsOneWidget);

    // First answer token arrives: collapse to the header, answer visible.
    await tester
        .pumpWidget(harness(build(text: 'The answer begins', streaming: true)));
    await tester.pump(const Duration(milliseconds: 50));
    expect(find.text('Running · 1 tool, 1 thought'), findsOneWidget);
    expect(find.text('Tool'), findsNothing);
    expect(find.text('Thought'), findsNothing);
    expect(find.text('The answer begins'), findsOneWidget);

    // Run finished: "Used", and the turn stays collapsed until tapped.
    await tester
        .pumpWidget(harness(build(text: 'The answer begins', streaming: false)));
    await tester.pump(const Duration(milliseconds: 50));
    expect(find.text('Used 1 tool, 1 thought'), findsOneWidget);
    expect(find.text('Tool'), findsNothing);
  });

  testWidgets('the expanded state is remembered per group id across rebuilds',
      (tester) async {
    TurnGroup make() => TurnGroup(id: 'g-persist', messages: [
          assistant(id: 'a1', text: 'Answer.'),
          toolRow('t1', text: 'RESULT-42'),
        ]);

    await tester.pumpWidget(harness(TurnSummary(group: make())));
    await tester.pump(const Duration(milliseconds: 50));
    expect(find.text('Used 1 tool'), findsOneWidget);
    expect(find.text('Tool'), findsNothing);

    await tester.tap(find.text('Used 1 tool'));
    await tester.pump(const Duration(milliseconds: 50));
    expect(find.text('Tool'), findsOneWidget);

    // Unmount entirely, then remount the same group id: the choice survives
    // a fresh State, so it is keyed by message id, not by the widget.
    await tester.pumpWidget(harness(const SizedBox()));
    await tester.pumpWidget(harness(TurnSummary(group: make())));
    await tester.pump(const Duration(milliseconds: 50));
    expect(find.text('Tool'), findsOneWidget);

    // A different turn id is independent and starts collapsed.
    await tester.pumpWidget(harness(TurnSummary(group: TurnGroup(
      id: 'g-other',
      messages: [assistant(id: 'a2', text: 'Other.'), toolRow('t2')],
    ))));
    await tester.pump(const Duration(milliseconds: 50));
    expect(find.text('Used 1 tool'), findsOneWidget);
    expect(find.text('Tool'), findsNothing);

    // Collapsing again also persists.
    await tester.pumpWidget(harness(TurnSummary(group: make())));
    await tester.pump(const Duration(milliseconds: 50));
    await tester.tap(find.text('Used 1 tool'));
    await tester.pump(const Duration(milliseconds: 50));
    expect(find.text('Tool'), findsNothing);
    await tester.pumpWidget(harness(const SizedBox()));
    await tester.pumpWidget(harness(TurnSummary(group: make())));
    await tester.pump(const Duration(milliseconds: 50));
    expect(find.text('Tool'), findsNothing);
  });

  testWidgets('rows never wrap: one line, ellipsized, at narrow width',
      (tester) async {
    const longCommand =
        'flutter build apk --debug --target-platform android-arm64 && adb install -r dist/app.apk';
    final group = TurnGroup(id: 'g-narrow', messages: [
      assistant(id: 'a1', text: 'Built.'),
      toolRow('t1',
          name: 'run_command',
          args: '{"command": "$longCommand"}',
          text: 'exit: 0'),
    ]);
    await tester.pumpWidget(harness(Center(
      child: SizedBox(width: 220, child: TurnSummary(group: group)),
    )));
    await tester.pump(const Duration(milliseconds: 50));

    await tester.tap(find.text('Used 1 command'));
    await tester.pump(const Duration(milliseconds: 50));

    // No RenderFlex overflow at 220 px.
    expect(tester.takeException(), isNull);
    final preview = tester.widget<Text>(find.textContaining('flutter build'));
    expect(preview.maxLines, 1);
    expect(preview.overflow, TextOverflow.ellipsis);
    expect(preview.softWrap, isFalse);
    // Glyph, label and preview share one 32 px line.
    final icon = tester.getCenter(find.byIcon(Icons.terminal));
    final label = tester.getCenter(find.text('Command'));
    final text = tester.getCenter(find.textContaining('flutter build'));
    expect(label.dy, text.dy);
    expect(icon.dy, text.dy);
    expect((text.dy - icon.dy).abs(), lessThan(16));
  });

  testWidgets('tapping a row expands its full output in place, reusing the '
      'shared tool-output renderer', (tester) async {
    final group = TurnGroup(id: 'g-detail', messages: [
      assistant(id: 'a1', text: 'Summary.'),
      toolRow('t1',
          text: 'first line\nRESULT-PAYLOAD-42',
          args: '{"path": "/sdcard/x.txt"}'),
    ]);
    await tester.pumpWidget(harness(TurnSummary(group: group)));
    await tester.pump(const Duration(milliseconds: 50));
    await tester.tap(find.text('Used 1 tool'));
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

  testWidgets('a thought row opens the full reasoning, with no args line',
      (tester) async {
    final group = TurnGroup(id: 'g-thought', messages: [
      assistant(id: 'a1',
          text: 'Answer.',
          reasoning: 'first thought line\nmore reasoning depth here'),
    ]);
    await tester.pumpWidget(harness(TurnSummary(group: group)));
    await tester.pump(const Duration(milliseconds: 50));
    expect(find.text('Used 1 thought'), findsOneWidget);

    await tester.tap(find.text('Used 1 thought'));
    await tester.pump(const Duration(milliseconds: 50));
    expect(find.byIcon(Icons.psychology_outlined), findsOneWidget);
    // Row preview is the first line of the reasoning.
    expect(find.text('first thought line'), findsOneWidget);
    expect(find.textContaining('more reasoning depth'), findsNothing);

    await tester.tap(find.text('Thought'));
    await tester.pump(const Duration(milliseconds: 50));
    expect(find.byType(ToolOutputBlock), findsOneWidget);
    expect(find.textContaining('more reasoning depth'), findsOneWidget);
    expect(find.textContaining('args'), findsNothing);
  });

  testWidgets('the header sums token usage over the turn', (tester) async {
    final group = TurnGroup(id: 'g-tokens', messages: [
      assistant(
          id: 'a1',
          reasoning: 'step one',
          usage: const Usage(prompt: 3000, completion: 200)),
      toolRow('t1', text: 'ok'),
      assistant(
          id: 'a2',
          text: 'Done.',
          usage: const Usage(prompt: 1200, completion: 700)),
    ]);
    await tester.pumpWidget(harness(TurnSummary(group: group)));
    await tester.pump(const Duration(milliseconds: 50));
    expect(
      find.text('Used 1 tool, 1 thought · 4.2k in / 900 out'),
      findsOneWidget,
    );
  });

  testWidgets('the header sums cached tokens over the turn too',
      (tester) async {
    final group = TurnGroup(id: 'g-tokens-cached', messages: [
      assistant(
          id: 'a1',
          reasoning: 'step one',
          usage: const Usage(prompt: 3000, completion: 200, cached: 1800)),
      toolRow('t1', text: 'ok'),
      assistant(
          id: 'a2',
          text: 'Done.',
          usage: const Usage(prompt: 1200, completion: 700, cached: 800)),
    ]);
    await tester.pumpWidget(harness(TurnSummary(group: group)));
    await tester.pump(const Duration(milliseconds: 50));
    expect(
      find.text('Used 1 tool, 1 thought · 4.2k in (2.6k cached) / 900 out'),
      findsOneWidget,
    );
  });

  testWidgets('a turn without usage keeps the old header, no token segment',
      (tester) async {
    final group = TurnGroup(id: 'g-notokens', messages: [
      assistant(id: 'a1', text: 'Done.'),
      toolRow('t1', text: 'ok'),
    ]);
    await tester.pumpWidget(harness(TurnSummary(group: group)));
    await tester.pump(const Duration(milliseconds: 50));
    expect(find.text('Used 1 tool'), findsOneWidget);
    expect(find.textContaining(' in / '), findsNothing);
  });

  testWidgets('a failed call keeps its row: danger label, failed suffix',
      (tester) async {
    final group = TurnGroup(id: 'g-failed', messages: [
      assistant(id: 'a1', text: 'It failed.'),
      toolRow('t1',
          name: 'run_command',
          args: '{"command": "rm -rf /"}',
          text: 'permission denied',
          error: true),
    ]);
    await tester.pumpWidget(harness(TurnSummary(group: group)));
    await tester.pump(const Duration(milliseconds: 50));

    // The header carries the failure so a collapse never hides it.
    expect(find.text('Used 1 command · 1 failed'), findsOneWidget);

    await tester.tap(find.text('Used 1 command · 1 failed'));
    await tester.pump(const Duration(milliseconds: 50));

    expect(find.text('Command failed'), findsOneWidget);
    final label =
        tester.widget<Text>(find.text('Command failed')).style?.color;
    expect(label, kDanger);
    final glyph = tester.widget<Icon>(find.byIcon(Icons.terminal)).color;
    expect(glyph, kDanger);

    await tester.tap(find.text('Command failed'));
    await tester.pump(const Duration(milliseconds: 50));
    final output = tester.widget<Text>(
        find.textContaining('permission denied').last);
    expect(output.style?.color, kDanger);
  });

  testWidgets('the header and rows expose buttons with full semantics labels',
      (tester) async {
    final handle = tester.ensureSemantics();
    try {
      final group = TurnGroup(id: 'g-sem', messages: [
        assistant(id: 'a1', reasoning: 'deliberating'),
        toolRow('t1', name: 'run_command', args: shellArgs, text: 'exit: 0'),
      ]);
      await tester.pumpWidget(harness(TurnSummary(group: group)));
      await tester.pump(const Duration(milliseconds: 50));
      // The binding's pipelineOwner is the one carrying the semantics tree;
      // newer bindings deprecate the getter although framework tests still
      // use it, so the one ignore keeps `flutter analyze` clean.
      // ignore: deprecated_member_use
      final root = tester.binding.pipelineOwner.semanticsOwner!.rootSemanticsNode!;

      final collapsed =
          semanticsDataOf(root, 'Used 1 command, 1 thought, collapsed');
      expect(collapsed, isNotNull);
      expect(collapsed!.hasFlag(SemanticsFlag.isButton), isTrue);

      await tester.tap(
          find.bySemanticsLabel('Used 1 command, 1 thought, collapsed'));
      await tester.pump(const Duration(milliseconds: 50));
      expect(
        find.bySemanticsLabel('Used 1 command, 1 thought, expanded'),
        findsOneWidget,
      );

      final row = semanticsDataOf(root, 'Command: adb install -r dist/app.apk');
      expect(row, isNotNull);
      expect(row!.hasFlag(SemanticsFlag.isButton), isTrue);
    } finally {
      handle.dispose();
    }
  });
}
