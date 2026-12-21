// Dart - test/auto_follow_test.dart - transcript auto-follow gesture coverage
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';

import 'package:mobile_agent/ui/chat_screen.dart';

Widget transcript({
  required ScrollController controller,
  required int contentSize,
  required double tailHeight,
  double height = 400,
}) =>
    MaterialApp(
      home: Scaffold(
        body: SizedBox(
          width: 400,
          height: height,
          child: AutoFollowScroll(
            controller: controller,
            conversationId: 'thread',
            contentSize: contentSize,
            child: ListView.builder(
              controller: controller,
              itemCount: 30,
              itemBuilder: (context, index) => SizedBox(
                height: index == 29 ? tailHeight : 60,
                child: Text(index == 29 ? 'streamed token' : 'row $index'),
              ),
            ),
          ),
        ),
      ),
    );

Future<void> dragList(WidgetTester tester, double dy) async {
  final gesture = await tester.startGesture(
    tester.getCenter(find.byType(ListView)),
  );
  await gesture.moveBy(Offset(0, dy));
  await tester.pump(const Duration(milliseconds: 100));
  await gesture.up();
  await tester.pump();
}

void main() {
  testWidgets('user drag up stops follow and a streamed token keeps the offset',
      (tester) async {
    final controller = ScrollController();
    addTearDown(controller.dispose);
    await tester.pumpWidget(
        transcript(controller: controller, contentSize: 1, tailHeight: 60));
    await tester.pump();
    expect(controller.offset, closeTo(controller.position.maxScrollExtent, 1));

    await dragList(tester, 160);
    expect(
        controller.offset, lessThan(controller.position.maxScrollExtent - 32));
    final readingOffset = controller.offset;

    await tester.pumpWidget(
        transcript(controller: controller, contentSize: 2, tailHeight: 180));
    await tester.pump();
    await tester.pump();

    expect(controller.offset, closeTo(readingOffset, 0.01));
  });

  testWidgets('returning to the end re-enables follow for appended content',
      (tester) async {
    final controller = ScrollController();
    addTearDown(controller.dispose);
    await tester.pumpWidget(
        transcript(controller: controller, contentSize: 1, tailHeight: 60));
    await tester.pump();
    await dragList(tester, 180);
    expect(
        controller.offset, lessThan(controller.position.maxScrollExtent - 32));

    await dragList(tester, -500);
    expect(controller.offset, closeTo(controller.position.maxScrollExtent, 1));

    await tester.pumpWidget(
        transcript(controller: controller, contentSize: 2, tailHeight: 180));
    await tester.pump();
    await tester.pump();

    expect(controller.offset, closeTo(controller.position.maxScrollExtent, 1));
  });

  testWidgets('expanded content growth does not snap on the next tool call',
      (tester) async {
    final controller = ScrollController();
    addTearDown(controller.dispose);
    await tester.pumpWidget(
        transcript(controller: controller, contentSize: 1, tailHeight: 60));
    await tester.pump();
    expect(controller.offset, closeTo(controller.position.maxScrollExtent, 1));

    // Expanding a tool group grows the list without changing contentSize
    // (the expansion is widget-local): the user is now far from the end
    // while follow was still armed by the initial pin.
    await tester.pumpWidget(
        transcript(controller: controller, contentSize: 1, tailHeight: 600));
    await tester.pump();
    final readingOffset = controller.offset;
    expect(controller.position.maxScrollExtent - readingOffset,
        greaterThan(32));

    // A new tool call arrives: growth must not yank the expanded view down.
    await tester.pumpWidget(
        transcript(controller: controller, contentSize: 2, tailHeight: 660));
    await tester.pump();
    await tester.pump();

    expect(controller.offset, closeTo(readingOffset, 0.01));
  });

  testWidgets('near the end but beyond 32 px does not snap on new content',
      (tester) async {
    final controller = ScrollController();
    addTearDown(controller.dispose);
    await tester.pumpWidget(
        transcript(controller: controller, contentSize: 1, tailHeight: 60));
    await tester.pump();

    await dragList(tester, 75);
    final readingOffset = controller.offset;
    expect(
        controller.position.maxScrollExtent - readingOffset, greaterThan(32));
    expect(controller.position.maxScrollExtent - readingOffset, lessThan(180));

    await tester.pumpWidget(
        transcript(controller: controller, contentSize: 2, tailHeight: 180));
    await tester.pump();
    await tester.pump();

    expect(controller.offset, closeTo(readingOffset, 0.01));
  });

  testWidgets('keyboard shrink keeps follow for the next streamed token',
      (tester) async {
    final controller = ScrollController();
    addTearDown(controller.dispose);
    await tester.pumpWidget(
        transcript(controller: controller, contentSize: 1, tailHeight: 60));
    await tester.pump();
    expect(controller.offset, closeTo(controller.position.maxScrollExtent, 1));

    // The keyboard opens while typing: the viewport shrinks, so scroll extent
    // grows even though the content and the user's position did not change.
    await tester.pumpWidget(transcript(
        controller: controller, contentSize: 1, tailHeight: 60, height: 250));
    await tester.pump();
    await tester.pump();

    // Sending adds the message and the reply streams while the keyboard is up.
    await tester.pumpWidget(transcript(
        controller: controller, contentSize: 2, tailHeight: 180, height: 250));
    await tester.pump();
    await tester.pump();

    expect(controller.offset, closeTo(controller.position.maxScrollExtent, 1));
  });
}
