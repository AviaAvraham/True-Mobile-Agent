// Dart - test/composer_test.dart - composer controls and model-sheet effort menu
//
// Covers the parts of the composer alignment that can be checked on the host:
// the attach button's +/✕ label, the permission-mode chip, the location
// snippet shape, and the model sheet's trailing effort text plus its popover.
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';

import 'package:mobile_agent/core/location.dart';
import 'package:mobile_agent/core/models.dart';
import 'package:mobile_agent/core/settings.dart';
import 'package:mobile_agent/ui/chat_screen.dart';
import 'package:mobile_agent/ui/model_sheet.dart';
import 'package:mobile_agent/ui/theme.dart';

Widget harness(Widget child) => MaterialApp(
      theme: buildAppTheme(),
      home: Scaffold(body: child),
    );

const _effortModel = ModelInfo(
  id: 'reasoning-model',
  name: 'Reasoner',
  efforts: ['max', 'high', 'low'],
);

void main() {
  testWidgets('attach button reads + closed and ✕ while its menu is open',
      (tester) async {
    var taps = 0;
    await tester.pumpWidget(harness(AttachButton(
      open: false,
      busy: false,
      onTap: () => taps++,
    )));

    expect(find.byIcon(Icons.add), findsOneWidget);
    expect(find.byIcon(Icons.close), findsNothing);

    await tester.tap(find.byIcon(Icons.add));
    expect(taps, 1);

    await tester.pumpWidget(harness(AttachButton(
      open: true,
      busy: false,
      onTap: () {},
    )));

    expect(find.byIcon(Icons.close), findsOneWidget);
    expect(find.byIcon(Icons.add), findsNothing);
  });

  testWidgets('attach button shows a spinner and ignores taps while picking',
      (tester) async {
    var taps = 0;
    await tester.pumpWidget(harness(AttachButton(
      open: false,
      busy: true,
      onTap: () => taps++,
    )));

    expect(find.byType(CircularProgressIndicator), findsOneWidget);
    await tester.tap(find.byType(SizedBox).first);
    expect(taps, 0);
  });

  testWidgets('permission chip names the current mode and opens its sheet',
      (tester) async {
    final tapped = <PermissionMode>[];
    await tester.pumpWidget(harness(Column(
      mainAxisSize: MainAxisSize.min,
      children: [
        for (final mode in PermissionMode.values)
          PermissionChip(mode: mode, onTap: () => tapped.add(mode)),
      ],
    )));

    expect(find.text('Manual'), findsOneWidget);
    expect(find.text('Auto'), findsOneWidget);
    expect(find.text('Unrestricted'), findsOneWidget);

    await tester.tap(find.text('Auto'));
    expect(tapped, [PermissionMode.auto]);

    // Re-rendering with another mode is what the app does after the sheet
    // applies a choice; the label follows the saved setting.
    await tester.pumpWidget(harness(PermissionChip(
      mode: PermissionMode.unrestricted,
      onTap: () {},
    )));
    expect(find.text('Unrestricted'), findsOneWidget);
    expect(find.text('Manual'), findsNothing);
  });

  test('location snippet carries both coordinates and a maps link', () {
    final text = formatLocationSnippet(32.0852999, 34.7817676);
    expect(text, startsWith('Location: '));
    expect(text, contains('32.08530'));
    expect(text, contains('34.78177'));
    expect(text, contains('https://maps.google.com/?q=32.08530,34.78177'));
  });

  testWidgets('no trailing effort text on a model without effort levels',
      (tester) async {
    String? anchorLabel;
    await tester.pumpWidget(harness(ModelRow(
      model: const ModelInfo(id: 'step-5', name: 'Step 5'),
      selected: false,
      effort: 'high',
      onTap: () {},
      onEffortTap: (context) => anchorLabel = 'tapped',
    )));

    expect(find.text('Default'), findsNothing);
    expect(find.text('High'), findsNothing);
    expect(find.text('step-5'), findsNothing);
    expect(anchorLabel, isNull);
  });

  testWidgets('effort-capable row prints Default until a level is stored',
      (tester) async {
    await tester.pumpWidget(harness(ModelRow(
      model: _effortModel,
      selected: false,
      onTap: () {},
      onEffortTap: (_) {},
    )));
    expect(find.text('Default'), findsOneWidget);

    await tester.pumpWidget(harness(ModelRow(
      model: _effortModel,
      selected: false,
      effort: 'high',
      onTap: () {},
      onEffortTap: (_) {},
    )));
    expect(find.text('High'), findsOneWidget);
    expect(find.text('Default'), findsNothing);
  });

  testWidgets('tapping the trailing effort text hands over a laid-out anchor',
      (tester) async {
    BuildContext? received;
    await tester.pumpWidget(harness(ModelRow(
      model: _effortModel,
      selected: false,
      effort: 'max',
      onTap: () {},
      onEffortTap: (context) => received = context,
    )));

    await tester.tap(find.text('Max'));
    expect(received, isNotNull);
    expect(received!.findRenderObject(), isA<RenderBox>());
  });

  testWidgets('only the selected row carries the provider subtitle',
      (tester) async {
    await tester.pumpWidget(harness(Column(
      mainAxisSize: MainAxisSize.min,
      children: [
        ModelRow(
          model: const ModelInfo(id: 'chosen-model', name: 'Chosen'),
          selected: true,
          provider: 'OpenCode Go',
          onTap: () {},
        ),
        ModelRow(
          model: const ModelInfo(id: 'other-model', name: 'Other'),
          selected: false,
          provider: 'OpenCode Go',
          onTap: () {},
        ),
      ],
    )));

    expect(find.text('OpenCode Go'), findsOneWidget);
    // Raw ids are lookup-only: neither row prints one.
    expect(find.text('chosen-model'), findsNothing);
    expect(find.text('other-model'), findsNothing);
  });

  testWidgets('a training row warns through the provider, not the id',
      (tester) async {
    await tester.pumpWidget(harness(ModelRow(
      model:
          const ModelInfo(id: 'beam-contributor', name: 'Beam', training: true),
      selected: true,
      provider: 'OpenCode Go',
      onTap: () {},
    )));

    expect(find.textContaining('OpenCode Go'), findsOneWidget);
    expect(find.textContaining('needs "allow training"'), findsOneWidget);
    expect(find.text('beam-contributor'), findsNothing);
  });

  test('modelDisplayName prefers the provider name and never invents one', () {
    const catalog = [
      ModelInfo(id: 'deepseek-v4.1-flash', name: 'DeepSeek V4.1 Flash 1017'),
      ModelInfo(id: 'idless'),
    ];
    expect(modelDisplayName(const <ModelInfo>[], 'deepseek-v4.1-flash'),
        'deepseek-v4.1-flash');
    expect(modelDisplayName(catalog, 'deepseek-v4.1-flash'),
        'DeepSeek V4.1 Flash 1017');
    // No name from the provider: the id is all there is to show.
    expect(modelDisplayName(catalog, 'idless'), 'idless');
    expect(modelDisplayName(catalog, 'custom/model'), 'custom/model');
  });

  testWidgets('effort popover checks the saved level and reports the pick',
      (tester) async {
    final picks = <String?>[];
    final anchorKey = GlobalKey();
    await tester.pumpWidget(harness(
      Builder(
        builder: (context) => SizedBox(
          key: anchorKey,
          child: TextButton(
            onPressed: () => showEffortMenu(
              context: context,
              anchor: anchorKey.currentContext!,
              levels: _effortModel.efforts,
              current: 'high',
              onPick: picks.add,
            ),
            child: const Text('open'),
          ),
        ),
      ),
    ));

    await tester.tap(find.text('open'));
    await tester.pumpAndSettle();

    expect(find.text('Max'), findsOneWidget);
    expect(find.text('High'), findsOneWidget);
    expect(find.text('Low'), findsOneWidget);
    expect(find.text('Default'), findsOneWidget);
    // Exactly one row is ticked: the saved level.
    expect(find.byIcon(Icons.check_circle), findsOneWidget);

    await tester.tap(find.text('Max'));
    await tester.pumpAndSettle();
    expect(picks, ['max']);

    await tester.tap(find.text('open'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Default'));
    await tester.pumpAndSettle();
    expect(picks, ['max', null]);
  });

  testWidgets('dismissing the effort popover changes nothing', (tester) async {
    final picks = <String?>[];
    final anchorKey = GlobalKey();
    await tester.pumpWidget(harness(
      Builder(
        builder: (context) => SizedBox(
          key: anchorKey,
          child: TextButton(
            onPressed: () => showEffortMenu(
              context: context,
              anchor: anchorKey.currentContext!,
              levels: _effortModel.efforts,
              current: null,
              onPick: picks.add,
            ),
            child: const Text('open'),
          ),
        ),
      ),
    ));

    await tester.tap(find.text('open'));
    await tester.pumpAndSettle();
    expect(find.byIcon(Icons.check_circle), findsOneWidget); // on Default

    await tester.tapAt(const Offset(4, 4));
    await tester.pumpAndSettle();
    expect(picks, isEmpty);
  });

  test('withEffort stores per model and Default clears only that override', () {
    var settings = Settings(effortByModel: const {'first': 'high'});

    settings = settings.withEffort('second', 'low');
    expect(settings.effortFor('first'), 'high');
    expect(settings.effortFor('second'), 'low');

    // Clearing one model leaves the other one alone.
    settings = settings.withEffort('first', null);
    expect(settings.effortFor('first'), isNull);
    expect(settings.effortFor('second'), 'low');

    // An empty string is the same as Default.
    settings = settings.withEffort('second', '');
    expect(settings.effortFor('second'), isNull);
    expect(settings.effortByModel, isEmpty);
  });

  test('effort labels are capitalised, Default for no override', () {
    expect(effortLabel(null), 'Default');
    expect(effortLabel(''), 'Default');
    expect(effortLabel('high'), 'High');
    expect(effortLabel('max'), 'Max');
  });

  test('effort levels are offered strongest first, unknown labels kept', () {
    expect(orderedEfforts(['low', 'high', 'max']), ['max', 'high', 'low']);
    expect(
        orderedEfforts(['low', 'medium', 'high']), ['high', 'medium', 'low']);
    expect(orderedEfforts(['turbo', 'low']), ['low', 'turbo']);
    expect(orderedEfforts([]), isEmpty);
  });

  testWidgets('the popover lists Max above Low', (tester) async {
    final anchorKey = GlobalKey();
    await tester.pumpWidget(harness(
      Builder(
        builder: (context) => SizedBox(
          key: anchorKey,
          child: TextButton(
            onPressed: () => showEffortMenu(
              context: context,
              anchor: anchorKey.currentContext!,
              levels: const ['low', 'high', 'max'],
              current: null,
              onPick: (_) {},
            ),
            child: const Text('open'),
          ),
        ),
      ),
    ));

    await tester.tap(find.text('open'));
    await tester.pumpAndSettle();
    expect(
      tester.getTopLeft(find.text('Max')).dy,
      lessThan(tester.getTopLeft(find.text('Low')).dy),
    );
  });

  group('composer card', () {
    Widget card(
      TextEditingController controller,
      FocusNode focus, {
      bool running = false,
      bool hasAttachments = false,
      String chipModel = 'vendor/model-x',
      VoidCallback? onSend,
      VoidCallback? onStop,
    }) {
      return harness(ComposerCard(
        controller: controller,
        focusNode: focus,
        attach: AttachButton(open: false, busy: false, onTap: () {}),
        chips: Row(
          children: [
            PermissionChip(mode: PermissionMode.manual, onTap: () {}),
            const SizedBox(width: 6),
            Flexible(
              child: ModelChip(model: chipModel, onTap: () {}),
            ),
          ],
        ),
        running: running,
        hasAttachments: hasAttachments,
        onMic: () {},
        onSend: onSend ?? () {},
        onStop: onStop ?? () {},
      ));
    }

    testWidgets('empty unfocused card shows +, chips, mic and send',
        (tester) async {
      final controller = TextEditingController();
      final focus = FocusNode();
      addTearDown(controller.dispose);
      addTearDown(focus.dispose);
      await tester.pumpWidget(card(controller, focus));

      expect(find.byType(AttachButton), findsOneWidget);
      expect(find.byType(MicButton), findsOneWidget);
      expect(find.byType(SendButton), findsOneWidget);
      expect(find.byType(TextField), findsOneWidget);
      // Chips are permanent residents: present at rest, no focus, no text.
      expect(find.byType(PermissionChip), findsOneWidget);
      expect(find.byType(ModelChip), findsOneWidget);

      final field = tester.widget<TextField>(find.byType(TextField));
      expect(field.decoration?.hintText, 'Message');
      expect(field.minLines, 1);
      expect(field.maxLines, 5);
      expect(field.textInputAction, isNull);
      // Defaults untouched: no autofill hints, no flavour overrides.
      expect(field.autofillHints, isEmpty);
      expect(field.autocorrect, isTrue);
      expect(field.enableSuggestions, isTrue);

      // The compact one-line field sits above one centred controls row.
      final fieldY = tester.getCenter(find.byType(TextField)).dy;
      final sendY = tester.getCenter(find.byType(SendButton)).dy;
      expect(fieldY, lessThan(sendY));
      expect(tester.getCenter(find.byType(MicButton)).dy, closeTo(sendY, 1));
      expect(tester.getCenter(find.byType(AttachButton)).dy, closeTo(sendY, 1));
      expect(
          tester.getCenter(find.byType(PermissionChip)).dy, closeTo(sendY, 1));
      expect(tester.getCenter(find.byType(ModelChip)).dy, closeTo(sendY, 1));

      // Nothing to send yet.
      final send = tester.widget<IconButton>(find.descendant(
        of: find.byType(SendButton),
        matching: find.byType(IconButton),
      ));
      expect(send.onPressed, isNull);
      expect(find.byIcon(Icons.arrow_upward_rounded), findsOneWidget);
    });

    testWidgets('chips present when empty and unfocused, after focus and typing',
        (tester) async {
      final controller = TextEditingController();
      final focus = FocusNode();
      addTearDown(controller.dispose);
      addTearDown(focus.dispose);
      await tester.pumpWidget(card(controller, focus));

      bool chipsThere() =>
          find.byType(PermissionChip).evaluate().length == 1 &&
          find.byType(ModelChip).evaluate().length == 1;

      // Empty and unfocused.
      expect(chipsThere(), isTrue);

      // Focused, still empty.
      focus.requestFocus();
      await tester.pump();
      expect(chipsThere(), isTrue);

      // Typing.
      await tester.enterText(find.byType(TextField), 'hello phone');
      await tester.pump();
      expect(chipsThere(), isTrue);

      // Keyboard down with text.
      focus.unfocus();
      await tester.pump();
      expect(chipsThere(), isTrue);

      // Cleared again.
      controller.clear();
      await tester.pump();
      expect(chipsThere(), isTrue);

      // The field element survived every state change.
      expect(find.byType(TextField), findsOneWidget);
      expect(focus.hasFocus, isFalse);
      expect(controller.text, isEmpty);
    });

    testWidgets('first character keeps the field element and focus node alive',
        (tester) async {
      final controller = TextEditingController();
      final focus = FocusNode();
      addTearDown(controller.dispose);
      addTearDown(focus.dispose);
      await tester.pumpWidget(card(controller, focus));

      focus.requestFocus();
      await tester.pump();
      final fieldElement = tester.element(find.byType(TextField));
      final editableElement = tester.element(find.byType(EditableText));
      final originalNode =
          tester.widget<TextField>(find.byType(TextField)).focusNode;
      expect(identical(originalNode, focus), isTrue);
      expect(focus.hasFocus, isTrue);

      await tester.enterText(find.byType(TextField), 'h');
      await tester.pump();

      expect(tester.element(find.byType(TextField)), same(fieldElement));
      expect(tester.element(find.byType(EditableText)), same(editableElement));
      expect(
        tester.widget<TextField>(find.byType(TextField)).focusNode,
        same(originalNode),
      );
      expect(focus.hasFocus, isTrue);
      expect(controller.text, 'h');
    });

    testWidgets('typing keeps the chips and enables send', (tester) async {
      final controller = TextEditingController();
      final focus = FocusNode();
      addTearDown(controller.dispose);
      addTearDown(focus.dispose);
      var sends = 0;
      await tester.pumpWidget(card(controller, focus, onSend: () => sends++));

      await tester.enterText(find.byType(TextField), 'hello phone');
      await tester.pump();

      expect(find.byType(PermissionChip), findsOneWidget);
      expect(find.byType(ModelChip), findsOneWidget);
      final send = tester.widget<IconButton>(find.descendant(
        of: find.byType(SendButton),
        matching: find.byType(IconButton),
      ));
      expect(send.onPressed, isNotNull);

      await tester.tap(find.byType(SendButton));
      expect(sends, 1);
    });

    testWidgets('clearing the field keeps the chips and disables send',
        (tester) async {
      final controller = TextEditingController(text: 'draft');
      final focus = FocusNode();
      addTearDown(controller.dispose);
      addTearDown(focus.dispose);
      await tester.pumpWidget(card(controller, focus));

      expect(find.byType(PermissionChip), findsOneWidget);
      expect(find.byType(ModelChip), findsOneWidget);

      controller.clear();
      await tester.pump();

      expect(find.byType(PermissionChip), findsOneWidget);
      expect(find.byType(ModelChip), findsOneWidget);
      final send = tester.widget<IconButton>(find.descendant(
        of: find.byType(SendButton),
        matching: find.byType(IconButton),
      ));
      expect(send.onPressed, isNull);
    });

    testWidgets('a live run with an empty field offers the stop square',
        (tester) async {
      final controller = TextEditingController();
      final focus = FocusNode();
      addTearDown(controller.dispose);
      addTearDown(focus.dispose);
      var stops = 0;
      await tester.pumpWidget(
          card(controller, focus, running: true, onStop: () => stops++));

      expect(find.byIcon(Icons.stop_rounded), findsOneWidget);
      expect(find.byIcon(Icons.arrow_upward_rounded), findsNothing);
      await tester.tap(find.byType(SendButton));
      expect(stops, 1);
    });

    testWidgets('focus and unfocus never change the controls row',
        (tester) async {
      final controller = TextEditingController();
      final focus = FocusNode();
      addTearDown(controller.dispose);
      addTearDown(focus.dispose);
      await tester.pumpWidget(card(controller, focus));

      expect(find.byType(PermissionChip), findsOneWidget);
      expect(find.byType(ModelChip), findsOneWidget);

      final fieldElement = tester.element(find.byType(TextField));
      focus.requestFocus();
      await tester.pump();

      // Focus reveals nothing new: the chips were already in the controls
      // row, and the field element is untouched by the focus change.
      expect(find.byType(PermissionChip), findsOneWidget);
      expect(find.byType(ModelChip), findsOneWidget);
      expect(tester.element(find.byType(TextField)), same(fieldElement));
      final fieldY = tester.getCenter(find.byType(TextField)).dy;
      final sendY = tester.getCenter(find.byType(SendButton)).dy;
      expect(fieldY, lessThan(sendY));
      expect(tester.getCenter(find.byType(MicButton)).dy, closeTo(sendY, 1));
      expect(tester.getCenter(find.byType(AttachButton)).dy, closeTo(sendY, 1));
      expect(
          tester.getCenter(find.byType(PermissionChip)).dy, closeTo(sendY, 1));
      expect(tester.getCenter(find.byType(ModelChip)).dy, closeTo(sendY, 1));

      // Keyboard down with nothing typed: the row is exactly as it was.
      focus.unfocus();
      await tester.pump();
      expect(find.byType(PermissionChip), findsOneWidget);
      expect(find.byType(ModelChip), findsOneWidget);
      expect(tester.element(find.byType(TextField)), same(fieldElement));
    });

    testWidgets('enabled send fills with the accent; empty stays neutral',
        (tester) async {
      final controller = TextEditingController();
      final focus = FocusNode();
      addTearDown(controller.dispose);
      addTearDown(focus.dispose);
      await tester.pumpWidget(card(controller, focus));

      IconButton button() => tester.widget<IconButton>(find.descendant(
            of: find.byType(SendButton),
            matching: find.byType(IconButton),
          ));

      // Empty: the dimmed light neutral fill with the dim arrow, exactly
      // the at-rest look — not an accent that reads as active.
      final idle = button().style!;
      expect(
        idle.backgroundColor!.resolve({WidgetState.disabled}),
        SendButton.fill.withValues(alpha: 0.34),
      );
      expect(
        idle.foregroundColor!.resolve({WidgetState.disabled}),
        kInk.withValues(alpha: 0.55),
      );

      await tester.enterText(find.byType(TextField), 'hello phone');
      await tester.pump();

      final enabled = button().style!;
      expect(
        enabled.backgroundColor!.resolve(const <WidgetState>{}),
        kAccent,
      );
      expect(
        enabled.foregroundColor!.resolve(const <WidgetState>{}),
        SendButton.onAccent,
      );
      // Only the colours changed: size and radius are pinned.
      expect(tester.getSize(find.byType(SendButton)), const Size(46, 46));
      final shape = enabled.shape!.resolve(const <WidgetState>{})
          as RoundedRectangleBorder;
      expect(shape.borderRadius, BorderRadius.circular(16));
    });

    testWidgets('+ both chips mic and send share one row below the field',
        (tester) async {
      final controller = TextEditingController();
      final focus = FocusNode();
      addTearDown(controller.dispose);
      addTearDown(focus.dispose);
      await tester.pumpWidget(card(controller, focus));

      await tester.enterText(find.byType(TextField), 'hello phone');
      await tester.pump();

      final field = tester.getCenter(find.byType(TextField));
      final attach = tester.getCenter(find.byType(AttachButton));
      final permission = tester.getCenter(find.byType(PermissionChip));
      final model = tester.getCenter(find.byType(ModelChip));
      final mic = tester.getCenter(find.byType(MicButton));
      final send = tester.getCenter(find.byType(SendButton));

      for (final control in [attach, permission, model, mic, send]) {
        expect(field.dy, lessThan(control.dy));
        expect(control.dy, closeTo(send.dy, 1));
      }
      expect(attach.dx, lessThan(permission.dx));
      expect(permission.dx, lessThan(model.dx));
      expect(model.dx, lessThan(mic.dx));
      expect(mic.dx, lessThan(send.dx));

      // The field retains its full-width slot; only the controls share a row.
      final cardWidth = tester.getSize(find.byType(ComposerCard)).width;
      expect(tester.getSize(find.byType(TextField)).width,
          greaterThan(cardWidth * 0.8));
    });

    testWidgets('the chip shows the pretty name, never the raw id',
        (tester) async {
      const catalog = [
        ModelInfo(id: 'deepseek-v4.1-flash', name: 'DeepSeek V4.1 Flash 1017'),
      ];
      final controller = TextEditingController();
      final focus = FocusNode();
      addTearDown(controller.dispose);
      addTearDown(focus.dispose);
      // The screen resolves the id once and hands the chip a display name;
      // this mirrors that wiring without an AppState.
      await tester.pumpWidget(card(
        controller,
        focus,
        chipModel: modelDisplayName(catalog, 'deepseek-v4.1-flash'),
      ));
      await tester.enterText(find.byType(TextField), 'hi');
      await tester.pump();

      expect(find.textContaining('DeepSeek V4.1 Flash'), findsOneWidget);
      expect(find.textContaining('deepseek-v4.1-flash'), findsNothing);
    });

    testWidgets('model rows carry neither a star nor a tick', (tester) async {
      await tester.pumpWidget(harness(Column(
        mainAxisSize: MainAxisSize.min,
        children: [
          ModelRow(
            model: _effortModel,
            selected: true,
            effort: 'high',
            onTap: () {},
            onEffortTap: (_) {},
          ),
          ModelRow(
            model: const ModelInfo(id: 'plain-model', name: 'Plain'),
            selected: false,
            onTap: () {},
          ),
        ],
      )));

      expect(find.byIcon(Icons.star), findsNothing);
      expect(find.byIcon(Icons.star_border), findsNothing);
      expect(find.byIcon(Icons.check_circle), findsNothing);
      // Effort text is still the only trailing control.
      expect(find.text('High'), findsOneWidget);
    });
  });
}
