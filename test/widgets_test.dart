// Dart - test/widgets_test.dart - widget-level coverage of the message UI
//
// MessageView, ToolRow, EmptyHero, ModelChip, EffortChip. Everything runs
// against a MaterialApp + Scaffold with the app theme; no AppState involved.
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_markdown/flutter_markdown.dart';
import 'package:flutter_test/flutter_test.dart';

import 'package:mobile_agent/core/models.dart';
import 'package:mobile_agent/core/settings.dart';
import 'package:mobile_agent/ui/model_sheet.dart';
import 'package:mobile_agent/ui/theme.dart';
import 'package:mobile_agent/ui/widgets.dart';

Widget harness(Widget child) => MaterialApp(
      theme: buildAppTheme(),
      home: Scaffold(body: child),
    );

ChatMessage userMessage({String text = 'hello phone', bool edited = false}) =>
    ChatMessage(id: 'u1', role: Role.user, text: text, edited: edited);

ChatMessage assistantMessage({
  String text = 'Answer text.',
  String reasoning = '',
  bool edited = false,
}) =>
    ChatMessage(
      id: 'a1',
      role: Role.assistant,
      text: text,
      reasoning: reasoning,
      edited: edited,
    );

void main() {
  testWidgets('user message shows pencil and copy icons, pencil left of copy',
      (tester) async {
    final message = userMessage();
    ChatMessage? edited;
    await tester.pumpWidget(harness(MessageView(
      message: message,
      onEdit: (m) => edited = m,
    )));

    final edit = find.byIcon(Icons.edit_outlined);
    final copy = find.byIcon(Icons.copy_rounded);
    expect(edit, findsOneWidget);
    expect(copy, findsOneWidget);

    expect(tester.getCenter(edit).dx, lessThan(tester.getCenter(copy).dx));
    await tester.tap(edit);
    expect(edited, same(message));
  });

  testWidgets('tapping the pencil calls onEdit with that message',
      (tester) async {
    final message = userMessage();
    ChatMessage? edited;
    await tester.pumpWidget(harness(MessageView(
      message: message,
      onEdit: (m) => edited = m,
    )));

    await tester.tap(find.byIcon(Icons.edit_outlined));
    expect(edited, same(message));
  });

  testWidgets('copy icon puts the message text on the clipboard',
      (tester) async {
    final message = userMessage(text: 'copy this exact string');
    String? clipboardText;
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(SystemChannels.platform, (call) async {
      if (call.method == 'Clipboard.setData') {
        clipboardText = (call.arguments as Map)['text'] as String;
      }
      return null;
    });
    addTearDown(() {
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
          .setMockMethodCallHandler(SystemChannels.platform, null);
    });

    await tester.pumpWidget(harness(MessageView(message: message)));
    await tester.tap(find.byIcon(Icons.copy_rounded));
    await tester.pumpAndSettle();

    expect(clipboardText, 'copy this exact string');
  });

  testWidgets(
      'assistant with reasoning shows one collapsed thinking block that '
      'opens on tap, answer rendered as markdown outside it', (tester) async {
    final message = assistantMessage(
      text: '## Answer title\nplain answer',
      reasoning: 'hidden chain of thought',
    );
    await tester.pumpWidget(harness(MessageView(message: message)));

    expect(find.text('thinking'), findsOneWidget);
    // Collapsed: reasoning hidden, answer visible.
    expect(find.text('hidden chain of thought'), findsNothing);
    expect(find.text('Answer title'), findsOneWidget);
    // Markdown rendered: the raw heading marker never reaches the screen.
    expect(find.textContaining('##'), findsNothing);
    expect(find.byType(MarkdownBody), findsOneWidget);

    await tester.tap(find.text('thinking'));
    await tester.pumpAndSettle();

    expect(find.text('hidden chain of thought'), findsOneWidget);
    expect(find.text('Answer title'), findsOneWidget);
  });

  testWidgets('assistant reply renders copy and no edit control',
      (tester) async {
    await tester.pumpWidget(harness(
      MessageView(
        message: assistantMessage(),
        onEdit: (_) {},
      ),
    ));

    expect(find.byIcon(Icons.edit_outlined), findsNothing);
    expect(find.byIcon(Icons.copy_rounded), findsOneWidget);
  });

  testWidgets('the edited badge never appears on an assistant reply',
      (tester) async {
    await tester.pumpWidget(harness(
      MessageView(
        message: assistantMessage(edited: true),
        onEdit: (_) {},
      ),
    ));

    expect(find.text('edited'), findsNothing);
    expect(find.byIcon(Icons.edit_outlined), findsNothing);
  });

  testWidgets('user message with edited: true shows the edited label',
      (tester) async {
    await tester.pumpWidget(
        harness(MessageView(message: userMessage(edited: true))));
    expect(find.text('edited'), findsOneWidget);
  });

  testWidgets('user message without edit shows no edited label',
      (tester) async {
    await tester.pumpWidget(harness(MessageView(message: userMessage())));
    expect(find.text('edited'), findsNothing);
  });

  testWidgets(
      'the user action row sits below the bubble, aligned to its '
      'trailing edge', (tester) async {
    await tester.pumpWidget(harness(MessageView(
      message: userMessage(),
      onEdit: (_) {},
    )));

    final body = tester.getCenter(find.text('hello phone'));
    final copy = tester.getCenter(find.byIcon(Icons.copy_rounded));
    final pencil = tester.getCenter(find.byIcon(Icons.edit_outlined));

    // Geometry, not tree order: the actions are below the message body.
    expect(copy.dy, greaterThan(body.dy));
    expect(pencil.dy, greaterThan(body.dy));
    // Right-aligned with the bubble.
    expect(copy.dx, greaterThan(body.dx));
    expect(tester.getTopRight(find.byIcon(Icons.copy_rounded)).dx,
        greaterThan(tester.getTopRight(find.text('hello phone')).dx));
  });

  testWidgets(
      'the assistant action row sits below the markdown body and is '
      'copy-only', (tester) async {
    await tester.pumpWidget(
        harness(MessageView(message: assistantMessage(text: 'Answer body.'))));

    final body = tester.getCenter(find.text('Answer body.'));
    final copy = tester.getCenter(find.byIcon(Icons.copy_rounded));

    expect(copy.dy, greaterThan(body.dy));
  });

  testWidgets('an image-only user message shows no action row at all',
      (tester) async {
    final message = ChatMessage(
      id: 'u2',
      role: Role.user,
      text: '',
      images: const [Attachment(base64: '', label: 'photo.jpg')],
    );
    await tester.pumpWidget(harness(MessageView(message: message)));

    expect(find.byIcon(Icons.copy_rounded), findsNothing);
    expect(find.byIcon(Icons.edit_outlined), findsNothing);
    expect(find.byType(AttachmentThumb), findsOneWidget);
  });

  testWidgets(
      'tool row while running: spinner visible, output body hidden even '
      'when expanded', (tester) async {
    final message = ChatMessage(
      id: 't1',
      role: Role.tool,
      text: 'running…',
      toolName: 'list_files',
      toolArgs: '{"path": "/sdcard"}',
    );
    await tester.pumpWidget(harness(ToolRow(message: message)));
    // Never pumpAndSettle: the spinner animates forever.
    await tester.pump(const Duration(milliseconds: 50));

    expect(find.byType(CircularProgressIndicator), findsOneWidget);
    // Collapsed and expanded: a running tool never shows its output body.
    expect(find.text('running…'), findsNothing);
    await tester.tap(find.text('list_files'));
    await tester.pump(const Duration(milliseconds: 50));
    expect(find.text('args  {"path": "/sdcard"}'), findsOneWidget);
    expect(find.text('running…'), findsNothing);
  });

  testWidgets('tool row expands args and output on tap', (tester) async {
    final message = ChatMessage(
      id: 't2',
      role: Role.tool,
      text: 'first line summary\nRESULT-PAYLOAD-42',
      toolName: 'read_file',
      toolArgs: '{"path": "/sdcard/x.txt"}',
    );
    await tester.pumpWidget(harness(ToolRow(message: message)));
    await tester.pump(const Duration(milliseconds: 50));

    // Collapsed: only the first-line summary is visible.
    expect(find.text('first line summary'), findsOneWidget);
    expect(find.textContaining('RESULT-PAYLOAD-42'), findsNothing);

    await tester.tap(find.text('first line summary'));
    await tester.pump(const Duration(milliseconds: 50));

    expect(find.text('args  {"path": "/sdcard/x.txt"}'), findsOneWidget);
    expect(find.textContaining('RESULT-PAYLOAD-42'), findsOneWidget);
  });

  testWidgets('tool row error is marked with error icon and tinted',
      (tester) async {
    final message = ChatMessage(
      id: 't3',
      role: Role.tool,
      text: 'permission denied',
      toolName: 'shell',
      toolArgs: '{"cmd": "rm -rf /"}',
      isError: true,
    );
    await tester.pumpWidget(harness(ToolRow(message: message)));
    await tester.pump(const Duration(milliseconds: 50));

    expect(find.byIcon(Icons.error_outline), findsOneWidget);

    final container = tester.widget<Container>(find.descendant(
      of: find.byType(ToolRow),
      matching: find.byType(Container),
    ).first);
    final border = (container.decoration! as BoxDecoration).border! as Border;
    expect(border.top.color, kDanger.withValues(alpha: 0.45));

    await tester.tap(find.text('permission denied'));
    await tester.pump(const Duration(milliseconds: 50));
    final output =
        tester.widget<Text>(find.text('permission denied').last);
    expect(output.style?.color, kDanger);
  });

  testWidgets('EmptyHero suggestions report their exact text', (tester) async {
    final received = <String>[];
    await tester
        .pumpWidget(harness(EmptyHero(onSuggestion: received.add)));

    for (final suggestion in EmptyHero.suggestions) {
      expect(find.text(suggestion), findsOneWidget);
      await tester.tap(find.text(suggestion));
      expect(received.last, suggestion);
    }
    expect(received, EmptyHero.suggestions);
  });

  testWidgets('ModelChip ellipsizes long ids and calls onTap', (tester) async {
    var tapped = 0;
    const longId =
        'provider/org/some-very-long-model-name-that-exceeds-the-limit';
    final short = longId.split('/').last;
    await tester.pumpWidget(
        harness(ModelChip(model: longId, onTap: () => tapped++)));

    final expected = '${short.substring(0, 21)}…';
    final label = tester.widget<Text>(find.text(expected));
    expect(label.maxLines, 1);
    expect(label.overflow, TextOverflow.ellipsis);
    expect(find.text(short), findsNothing);

    await tester.tap(find.text(expected));
    expect(tapped, 1);
  });

  testWidgets('EffortChip hidden when the model has no effort levels',
      (tester) async {
    await tester.pumpWidget(harness(EffortChip(
      settings: Settings(),
      model: const ModelInfo(id: 'plain-model'),
      onChanged: (_) {},
    )));

    expect(find.byIcon(Icons.tune), findsNothing);
  });

  testWidgets('EffortChip cycles default → low → high → max → default',
      (tester) async {
    const modelId = 'reasoning-model';
    final captured = <String?>[];
    var settings = Settings(effortByModel: const {});
    final model =
        const ModelInfo(id: modelId, efforts: ['low', 'high', 'max']);

    Future<void> tapChip() async {
      await tester.pumpWidget(harness(EffortChip(
        settings: settings,
        model: model,
        onChanged: (level) {
          captured.add(level);
          settings = settings.copyWith(
            effortByModel: {
              ...settings.effortByModel,
              if (level == null)
                modelId: ''
              else
                modelId: level,
            },
          );
        },
      )));
      final shown = settings.effortByModel[modelId];
      expect(
        find.text(shown == null || shown.isEmpty ? 'auto' : shown),
        findsOneWidget,
      );
      await tester.tap(find.byIcon(Icons.tune));
      await tester.pump(const Duration(milliseconds: 50));
    }

    await tapChip(); // default -> low
    expect(captured, ['low']);
    await tapChip(); // low -> high
    expect(captured, ['low', 'high']);
    await tapChip(); // high -> max
    expect(captured, ['low', 'high', 'max']);
    await tapChip(); // max -> default (null)
    expect(captured, ['low', 'high', 'max', null]);
  });
}
