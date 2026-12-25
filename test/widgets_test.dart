// Dart - test/widgets_test.dart - widget-level coverage of the message UI
//
// MessageView, EmptyHero, ModelChip, EffortChip. Everything runs against a
// MaterialApp + Scaffold with the app theme; no AppState involved. The
// turn summary (tool rows, reasoning) lives in turn_summary_test.dart.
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
      'assistant reasoning is not rendered by MessageView; the turn '
      'summary owns it, the answer still renders', (tester) async {
    final message = assistantMessage(
      text: '## Answer title\nplain answer',
      reasoning: 'hidden chain of thought',
    );
    await tester.pumpWidget(harness(MessageView(message: message)));

    // No thinking block and no reasoning text: reasoning belongs to the
    // TurnSummary panel, not to the message body.
    expect(find.text('thinking'), findsNothing);
    expect(find.text('thinking…'), findsNothing);
    expect(find.text('hidden chain of thought'), findsNothing);
    expect(find.text('Answer title'), findsOneWidget);
    expect(find.byType(MarkdownBody), findsOneWidget);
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
    // Right-aligned with the bubble (icon's trailing edge on the bubble's
    // trailing text edge, within its tap padding).
    expect(copy.dx, greaterThan(body.dx));
    expect(
        tester.getTopRight(find.byIcon(Icons.copy_rounded)).dx,
        greaterThanOrEqualTo(
            tester.getTopRight(find.text('hello phone')).dx - 12));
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

  testWidgets('the per-reply usage line gains the cached share', (tester) async {
    final cached = ChatMessage(
      id: 'a-cached',
      role: Role.assistant,
      text: 'Done.',
      usage: const Usage(prompt: 3000, completion: 200, cached: 2400),
    );
    await tester.pumpWidget(
        harness(MessageView(message: cached, showUsage: true)));
    expect(find.text('3k in (2.4k cached) / 200 out'), findsOneWidget);

    final uncached = ChatMessage(
      id: 'a-uncached',
      role: Role.assistant,
      text: 'Done.',
      usage: const Usage(prompt: 3000, completion: 200),
    );
    await tester.pumpWidget(
        harness(MessageView(message: uncached, showUsage: true)));
    expect(find.text('3k in / 200 out'), findsOneWidget);
    expect(find.textContaining('cached'), findsNothing);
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

  testWidgets('tapping a markdown link opens the default browser bridge',
      (tester) async {
    const channel = MethodChannel('mobileagent/device');
    final calls = <MethodCall>[];
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(channel, (call) async {
      calls.add(call);
      return {'ok': true};
    });
    addTearDown(() {
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
          .setMockMethodCallHandler(channel, null);
    });

    await tester.pumpWidget(
        harness(const MarkdownView('[example](https://example.com/docs)')));
    await tester.pump();

    await tester.tap(find.byType(SelectableText));
    await tester.pump();

    final opened =
        calls.where((c) => c.method == 'openExternalUrl').toList();
    expect(opened, hasLength(1));
    expect((opened.single.arguments as Map)['url'],
        'https://example.com/docs');

    await tester.pumpWidget(const SizedBox.shrink());
  });

  testWidgets('showAppSnackBar dismisses immediately when tapped',
      (tester) async {
    await tester.pumpWidget(
      harness(
        Builder(
          builder: (context) => TextButton(
            onPressed: () => showAppSnackBar(
              context,
              'Saved successfully',
              tone: AppSnackTone.success,
              duration: const Duration(seconds: 10),
            ),
            child: const Text('Trigger'),
          ),
        ),
      ),
    );

    await tester.tap(find.text('Trigger'));
    await tester.pumpAndSettle();

    expect(find.text('Saved successfully'), findsOneWidget);
    expect(find.byIcon(Icons.close), findsOneWidget);

    await tester.tap(find.text('Saved successfully'));
    await tester.pumpAndSettle();

    expect(find.text('Saved successfully'), findsNothing);
  });

  testWidgets('showAppSnackBar replaces an active notification instead of stacking',
      (tester) async {
    await tester.pumpWidget(
      harness(
        Builder(
          builder: (context) => Column(
            children: [
              TextButton(
                onPressed: () => showAppSnackBar(
                  context,
                  'First notice',
                  duration: const Duration(seconds: 10),
                ),
                child: const Text('One'),
              ),
              TextButton(
                onPressed: () => showAppSnackBar(
                  context,
                  'Second notice',
                  tone: AppSnackTone.error,
                  duration: const Duration(seconds: 10),
                ),
                child: const Text('Two'),
              ),
            ],
          ),
        ),
      ),
    );

    await tester.tap(find.text('One'));
    await tester.pumpAndSettle();
    expect(find.text('First notice'), findsOneWidget);

    await tester.tap(find.text('Two'));
    await tester.pumpAndSettle();
    expect(find.text('First notice'), findsNothing);
    expect(find.text('Second notice'), findsOneWidget);

    final pill = tester.widget<Material>(
      find.ancestor(
        of: find.text('Second notice'),
        matching: find.byWidgetPredicate(
          (w) =>
              w is Material &&
              w.color == kPanelHi &&
              w.shape is RoundedRectangleBorder,
        ),
      ),
    );
    final shape = pill.shape! as RoundedRectangleBorder;
    expect(shape.side.color, kDanger.withValues(alpha: 0.55));
    final label = tester.widget<Text>(find.text('Second notice'));
    expect(label.maxLines, 4);
    expect(label.overflow, TextOverflow.ellipsis);

    await tester.tap(find.text('Second notice'));
    await tester.pumpAndSettle();
    expect(find.text('Second notice'), findsNothing);
  });
}
