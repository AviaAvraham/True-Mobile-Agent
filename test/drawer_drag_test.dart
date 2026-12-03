// Dart - test/drawer_drag_test.dart - native full-surface drawer drag coverage
import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';

Widget harness({
  GlobalKey<ScaffoldState>? scaffoldKey,
  Widget? child,
}) =>
    MaterialApp(
      home: Builder(
        builder: (context) => Scaffold(
          key: scaffoldKey,
          drawer: const Drawer(child: Center(child: Text('Chats'))),
          drawerEdgeDragWidth: MediaQuery.sizeOf(context).width,
          body: child ??
              const SizedBox.expand(
                child: ColoredBox(color: Colors.black),
              ),
        ),
      ),
    );

Future<TestGesture> dragRight(
  WidgetTester tester,
  Offset start,
  double distance,
) async {
  final gesture = await tester.startGesture(start);
  var moved = 0.0;
  while (moved < distance) {
    final step = (distance - moved).clamp(0.0, 30.0);
    await gesture.moveBy(Offset(step, 0));
    moved += step;
    await tester.pump(const Duration(milliseconds: 100));
  }
  return gesture;
}

void main() {
  testWidgets('a rightward fling started mid-surface opens the drawer',
      (tester) async {
    final key = GlobalKey<ScaffoldState>();
    await tester.pumpWidget(harness(scaffoldKey: key));

    await tester.flingFrom(
      const Offset(480, 300),
      const Offset(120, 0),
      1200,
    );
    await tester.pumpAndSettle();

    expect(key.currentState!.isDrawerOpen, isTrue);
  });

  testWidgets('a rightward fling started at the left edge still opens it',
      (tester) async {
    final key = GlobalKey<ScaffoldState>();
    await tester.pumpWidget(harness(scaffoldKey: key));

    await tester.flingFrom(const Offset(8, 400), const Offset(120, 0), 1200);
    await tester.pumpAndSettle();

    expect(key.currentState!.isDrawerOpen, isTrue);
  });

  testWidgets('a leftward fling on the closed surface does nothing',
      (tester) async {
    final key = GlobalKey<ScaffoldState>();
    await tester.pumpWidget(harness(scaffoldKey: key));

    await tester.flingFrom(const Offset(300, 400), const Offset(-120, 0), 1200);
    await tester.pumpAndSettle();

    expect(key.currentState!.isDrawerOpen, isFalse);
  });

  testWidgets('a slow short drag follows the finger then snaps closed',
      (tester) async {
    final key = GlobalKey<ScaffoldState>();
    await tester.pumpWidget(harness(scaffoldKey: key));
    final gesture = await dragRight(tester, const Offset(200, 400), 90);
    final drawer = find.byType(Drawer, skipOffstage: false);
    final draggedX = tester.getTopLeft(drawer).dx;
    final closedX = -tester.getSize(drawer).width;
    expect(draggedX, greaterThan(closedX + 45));
    expect(draggedX, lessThan(0));

    // Let the velocity tracker go quiet: distance, not a fling, decides this.
    await tester.pump(const Duration(milliseconds: 400));
    await gesture.up();
    await tester.pumpAndSettle();
    expect(key.currentState!.isDrawerOpen, isFalse);
    expect(find.byType(Drawer, skipOffstage: false), findsNothing);
  });

  testWidgets('a slow drag past half opens by distance without a fling',
      (tester) async {
    final key = GlobalKey<ScaffoldState>();
    await tester.pumpWidget(harness(scaffoldKey: key));

    final gesture = await dragRight(tester, const Offset(200, 400), 210);
    await tester.pump(const Duration(milliseconds: 400));
    await gesture.up();
    await tester.pumpAndSettle();

    expect(key.currentState!.isDrawerOpen, isTrue);
    expect(tester.getTopLeft(find.byType(Drawer)).dx, closeTo(0, 0.1));
  });

  testWidgets('a vertical fling scrolls and never opens the drawer',
      (tester) async {
    final key = GlobalKey<ScaffoldState>();
    final scroll = ScrollController();
    addTearDown(scroll.dispose);
    await tester.pumpWidget(harness(
      scaffoldKey: key,
      child: ListView.builder(
        controller: scroll,
        itemCount: 80,
        itemBuilder: (context, index) => ListTile(title: Text('row $index')),
      ),
    ));

    await tester.flingFrom(const Offset(200, 400), const Offset(0, -400), 1200);
    await tester.pumpAndSettle();

    expect(key.currentState!.isDrawerOpen, isFalse);
    expect(scroll.offset, greaterThan(0));
  });

  testWidgets('taps on message actions inside the surface are not swallowed',
      (tester) async {
    final key = GlobalKey<ScaffoldState>();
    var tapped = 0;
    await tester.pumpWidget(harness(
      scaffoldKey: key,
      child: Center(
        child: InkWell(
          onTap: () => tapped++,
          child: const Padding(
            padding: EdgeInsets.all(12),
            child: Icon(Icons.copy_rounded),
          ),
        ),
      ),
    ));

    await tester.tap(find.byIcon(Icons.copy_rounded));

    expect(tapped, 1);
    expect(key.currentState!.isDrawerOpen, isFalse);
  });

  testWidgets('a leftward drag on the open drawer closes it', (tester) async {
    final key = GlobalKey<ScaffoldState>();
    await tester.pumpWidget(harness(scaffoldKey: key));
    key.currentState!.openDrawer();
    await tester.pumpAndSettle();
    expect(key.currentState!.isDrawerOpen, isTrue);

    await tester.flingFrom(const Offset(180, 300), const Offset(-120, 0), 900);
    await tester.pumpAndSettle();

    expect(key.currentState!.isDrawerOpen, isFalse);
  });
}
