// Dart - test/usage_test.dart - Go quota: parse, fail-soft fetch, cache, screen
//
// The endpoint is a local HTTP server, so nothing here needs the real
// provider, a network or a key. The screen tests inject the fetch result
// through the test seam instead of opening sockets (widget tests cannot
// wait on real IO); the network path itself is covered by the plain
// tests below against the same server.
import 'dart:convert';
import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:mobile_agent/core/models.dart';
import 'package:mobile_agent/core/settings.dart';
import 'package:mobile_agent/core/store.dart';
import 'package:mobile_agent/core/usage.dart';
import 'package:mobile_agent/ui/theme.dart';
import 'package:mobile_agent/ui/usage_screen.dart';

Widget harness(Widget child) => MaterialApp(
      theme: buildAppTheme(),
      home: child,
    );

GoUsage sampleUsage() => GoUsage(
      rolling: UsageWindow(
        percent: 31,
        status: 'ok',
        resetsAt: DateTime.now().add(const Duration(hours: 6, minutes: 5)),
      ),
      weekly: UsageWindow(
        percent: 71,
        status: 'ok',
        resetsAt: DateTime.now().add(const Duration(days: 3)),
      ),
      monthly: UsageWindow(
        percent: 38,
        status: 'ok',
        resetsAt: DateTime.now().add(const Duration(days: 19)),
      ),
      fetchedAt: DateTime.now(),
    );

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  // Real loopback sockets: the test binding's own HttpClient answers 400
  // to everything, so lift the override as llm_wire_test does.
  HttpOverrides.global = null;

  late HttpServer server;
  late String baseUrl;
  var hits = 0;
  var status = 200;
  var body = '';
  var delay = const Duration();
  final auth = <String>[];

  setUp(() async {
    hits = 0;
    status = 200;
    delay = const Duration();
    auth.clear();
    body = jsonEncode({
      'usage': {
        'rolling': {
          'status': 'ok',
          'percent': 31,
          'resetsAt': DateTime.now()
              .add(const Duration(hours: 6, minutes: 5))
              .toUtc()
              .toIso8601String(),
        },
        'weekly': {
          'status': 'ok',
          'percent': 71,
          'resetsAt': DateTime.now()
              .add(const Duration(days: 3))
              .toUtc()
              .toIso8601String(),
        },
        'monthly': {
          'status': 'ok',
          'percent': 38,
          'resetsAt': DateTime.now()
              .add(const Duration(days: 19))
              .toUtc()
              .toIso8601String(),
        },
      }
    });
    server = await HttpServer.bind(InternetAddress.loopbackIPv4, 0);
    // The per-run path segment keeps the process-wide usage cache from
    // colliding across tests even if the OS reuses the port.
    final run = DateTime.now().microsecondsSinceEpoch;
    baseUrl = 'http://127.0.0.1:${server.port}/go$run/openai/v1';
    server.listen((request) async {
      if (!request.uri.path.endsWith('/v1/usage')) {
        request.response.statusCode = 404;
        await request.response.close();
        return;
      }
      hits++;
      auth.add(request.headers.value(HttpHeaders.authorizationHeader) ?? '');
      if (delay > Duration.zero) await Future<void>.delayed(delay);
      try {
        request.response.statusCode = status;
        request.response.headers.contentType = ContentType.json;
        request.response.write(body);
        await request.response.close();
      } catch (_) {
        // The client may have timed out and gone away; that is the case
        // under test, not a failure.
      }
    });
  });

  tearDown(() async {
    await server.close(force: true);
  });

  Settings opencode() => Settings(
        provider: 'opencode',
        baseUrl: baseUrl,
        apiKey: 'test-key',
        model: 'qwen3.8-flash',
      );

  test('usageUrlFor derives the quota endpoint from the chat base', () {
    expect(
      usageUrlFor('https://opencode.ai/inference/go/openai/v1'),
      'https://opencode.ai/inference/go/v1/usage',
    );
    expect(
      usageUrlFor('https://opencode.ai/inference/go/openai/v1/chat/completions'),
      'https://opencode.ai/inference/go/v1/usage',
    );
    expect(
      usageUrlFor('https://opencode.ai/inference/go/openai/v1/'),
      'https://opencode.ai/inference/go/v1/usage',
    );
  });

  test('fetch parses the three windows and carries the bearer key', () async {
    final result = await fetchGoUsage(opencode());
    expect(result.error, isNull);
    final usage = result.usage!;
    expect(usage.rolling.percent, 31);
    expect(usage.weekly.percent, 71);
    expect(usage.monthly.percent, 38);
    expect(usage.rolling.status, 'ok');
    expect(usage.rolling.resetsAt, isNotNull);
    expect(hits, 1);
    expect(auth.single, 'Bearer test-key');
  });

  test('percent clamps to 0..100; a bad shape parses to null', () {
    final usage = GoUsage.tryParse({
      'usage': {
        'rolling': {'status': 'ok', 'percent': 131},
        'weekly': {'percent': -4},
        'monthly': {
          'percent': 38,
          'resetsAt': '2026-12-22T17:25:09.000Z',
        },
      },
    })!;
    expect(usage.rolling.percent, 100);
    expect(usage.weekly.percent, 0);
    expect(usage.weekly.resetsAt, isNull);
    expect(usage.monthly.percent, 38);
    expect(usage.monthly.resetsAt!.year, 2026);
    expect(GoUsage.tryParse(const {}), isNull);
    expect(GoUsage.tryParse({'usage': const {}}), isNull);
    expect(
      GoUsage.tryParse({
        'usage': {'rolling': 3},
      }),
      isNull,
    );
  });

  test('non-200 and bad JSON come back failed, never thrown', () async {
    status = 500;
    var result = await fetchGoUsage(opencode());
    expect(result.usage, isNull);
    expect(result.error, contains('500'));

    body = 'not json at all';
    status = 200;
    result = await fetchGoUsage(opencode());
    expect(result.usage, isNull);
    expect(result.error, contains('JSON'));

    body = jsonEncode({'unrelated': true});
    result = await fetchGoUsage(opencode());
    expect(result.usage, isNull);
    expect(result.error, isNotNull);
  });

  test('a slow endpoint times out into a failed result', () async {
    delay = const Duration(milliseconds: 800);
    final result = await fetchGoUsage(opencode(),
        timeout: const Duration(milliseconds: 150));
    expect(result.usage, isNull);
    expect(result.error, contains('timed out'));
  });

  test('reset label: hours under a day, weekday beyond', () {
    final now = DateTime(2026, 12, 3, 13, 0);
    expect(
      resetLabel(now.add(const Duration(hours: 6, minutes: 36)), now),
      'resets in 6h',
    );
    expect(resetLabel(now.add(const Duration(minutes: 45)), now),
        'resets in 45m');
    expect(
      resetLabel(now.add(const Duration(hours: 23, minutes: 59)), now),
      'resets in 23h',
    );
    expect(resetLabel(DateTime(2026, 12, 7), now), 'resets Mon 07 Dec');
    expect(resetLabel(DateTime(2026, 12, 22, 17, 25), now),
        'resets Tue 22 Dec');
    expect(resetLabel(now, now), 'resets now');
  });

  test('threshold colours: accent under 75, danger from 75 up', () {
    expect(usageFillColor(0), kAccent);
    expect(usageFillColor(74), kAccent);
    expect(usageFillColor(75), kDanger);
    expect(usageFillColor(90), kDanger);
    expect(usageFillColor(100), kDanger);
  });

  test('the 60 s cache repeats without a second hit, then expires', () async {
    var clock = DateTime(2026, 12, 3, 12, 0);
    final settings = opencode();
    final first = await fetchGoUsageCached(settings, now: () => clock);
    expect(first.usage, isNotNull);
    expect(hits, 1);

    // Inside the window the cache answers; the endpoint sees nothing.
    clock = clock.add(const Duration(seconds: 30));
    final cached = await fetchGoUsageCached(settings, now: () => clock);
    expect(cached.usage!.rolling.percent, 31);
    expect(hits, 1);

    // Past the window the endpoint is asked again.
    clock = clock.add(const Duration(seconds: 31));
    await fetchGoUsageCached(settings, now: () => clock);
    expect(hits, 2);

    // Force skips the cache even inside the window.
    await fetchGoUsageCached(settings, force: true, now: () => clock);
    expect(hits, 3);
  });

  testWidgets('the screen renders the three windows', (tester) async {
    await tester.pumpWidget(harness(UsageScreen(
      settings: opencode(),
      fetcher: (settings, {force = false}) async =>
          GoUsageResult.ok(sampleUsage()),
    )));
    await tester.pump(const Duration(milliseconds: 50));

    expect(find.text('Rolling'), findsOneWidget);
    expect(find.text('Weekly'), findsOneWidget);
    expect(find.text('Monthly'), findsOneWidget);
    expect(find.text('31%'), findsOneWidget);
    expect(find.text('71%'), findsOneWidget);
    expect(find.text('38%'), findsOneWidget);
    expect(find.text('resets in 6h'), findsOneWidget);
    expect(
      find.textContaining(RegExp(r'^resets \w{3} \d{2} \w{3}$')),
      findsNWidgets(2),
    );
    expect(
      find.textContaining(RegExp(r'^Updated \d{2}:\d{2}$')),
      findsOneWidget,
    );
    expect(find.byType(RefreshIndicator), findsOneWidget);
  });

  testWidgets('the bar fill recolours at the 75 percent threshold',
      (tester) async {
    final usage = GoUsage(
      rolling: UsageWindow(percent: 74, status: 'ok', resetsAt: DateTime.now()),
      weekly: UsageWindow(percent: 75, status: 'ok', resetsAt: DateTime.now()),
      monthly: UsageWindow(percent: 90, status: 'ok', resetsAt: DateTime.now()),
      fetchedAt: DateTime.now(),
    );
    await tester.pumpWidget(harness(UsageScreen(
      settings: opencode(),
      fetcher: (settings, {force = false}) async => GoUsageResult.ok(usage),
    )));
    await tester.pump(const Duration(milliseconds: 50));

    expect(tester.widget<Text>(find.text('74%')).style?.color, kAccent);
    expect(tester.widget<Text>(find.text('75%')).style?.color, kDanger);
    expect(tester.widget<Text>(find.text('90%')).style?.color, kDanger);
    final bars =
        tester.widgetList<LinearProgressIndicator>(find.byType(LinearProgressIndicator));
    expect(bars.map((bar) => bar.valueColor!.value),
        containsAll(<Color>[kAccent, kDanger, kDanger]));
  });

  testWidgets('a failing endpoint shows Usage unavailable and no bars',
      (tester) async {
    await tester.pumpWidget(harness(UsageScreen(
      settings: opencode(),
      fetcher: (settings, {force = false}) async =>
          const GoUsageResult.failed('HTTP 503'),
    )));
    await tester.pump(const Duration(milliseconds: 50));

    expect(find.text('Usage unavailable'), findsOneWidget);
    expect(find.textContaining('HTTP 503'), findsOneWidget);
    expect(find.text('Rolling'), findsNothing);
    expect(find.byType(LinearProgressIndicator), findsNothing);
  });

  testWidgets('a provider without the endpoint gets one line, no bars',
      (tester) async {
    final settings = Settings(
      provider: 'groq',
      baseUrl: 'https://api.groq.com/openai/v1',
      apiKey: 'gsk_test',
    );
    await tester.pumpWidget(harness(UsageScreen(settings: settings)));
    await tester.pump(const Duration(milliseconds: 50));

    expect(find.textContaining('has no usage endpoint'), findsOneWidget);
    expect(find.text('Rolling'), findsNothing);
    expect(find.byType(LinearProgressIndicator), findsNothing);
  });

  test('storedDeviceUsage sums every stored thread from disk', () async {
    final dir = await Directory.systemTemp.createTemp('device_usage_');
    addTearDown(() => dir.deleteSync(recursive: true));
    final store = ThreadStore(dir);
    await store.save(ChatThread(id: 't1')
      ..messages.addAll([
        ChatMessage(
          id: 'a1',
          role: Role.assistant,
          text: 'one',
          usage: const Usage(
              prompt: 1532, completion: 5, cached: 1408, listCost: 0.0002328),
        ),
        ChatMessage(id: 'u1', role: Role.user, text: 'hi'),
        // Assistant replies without usage never count.
        ChatMessage(id: 'a2', role: Role.assistant, text: 'no usage'),
      ]));
    await store.save(ChatThread(id: 't2')
      ..messages.addAll([
        ChatMessage(
          id: 'a3',
          role: Role.assistant,
          text: 'two',
          usage: const Usage(prompt: 1000, completion: 10, cached: 1000),
        ),
      ]));

    final totals = await storedDeviceUsage(store);
    expect(totals.turns, 2);
    expect(totals.prompt, 2532);
    expect(totals.completion, 15);
    expect(totals.cached, 2408);
    expect(totals.cachePercent, 95);
    expect(totals.listCost, closeTo(0.0002328, 1e-9));

    // An unreadable thread file is skipped, not fatal.
    File('${dir.path}/broken.json').writeAsStringSync('{oops');
    expect((await storedDeviceUsage(store)).turns, 2);
  });

  testWidgets('the device card sits above the three quota bars',
      (tester) async {
    await tester.pumpWidget(harness(UsageScreen(
      settings: opencode(),
      fetcher: (settings, {force = false}) async =>
          GoUsageResult.ok(sampleUsage()),
      deviceUsage: () async => const DeviceUsage(
        turns: 12,
        prompt: 214000,
        completion: 12400,
        cached: 198000,
        listCost: 0.04307,
      ),
    )));
    await tester.pump(const Duration(milliseconds: 50));

    expect(find.text('This device'), findsOneWidget);
    expect(
      find.text('214k in · 198k cached (93%) · 12.4k out'),
      findsOneWidget,
    );
    expect(find.text(r'list cost $0.0431'), findsOneWidget);
    // Geometry, not tree order: the card precedes the Rolling row.
    final card = tester.getTopLeft(find.text('This device')).dy;
    final rolling = tester.getTopLeft(find.text('Rolling')).dy;
    expect(card, lessThan(rolling));
  });

  testWidgets('the device card omits the percent and the cost line when '
      'nothing was cached or billed', (tester) async {
    await tester.pumpWidget(harness(UsageScreen(
      settings: opencode(),
      fetcher: (settings, {force = false}) async =>
          GoUsageResult.ok(sampleUsage()),
      deviceUsage: () async => const DeviceUsage(
        turns: 3,
        prompt: 500,
        completion: 50,
      ),
    )));
    await tester.pump(const Duration(milliseconds: 50));

    expect(find.text('This device'), findsOneWidget);
    expect(find.text('500 in · 0 cached · 50 out'), findsOneWidget);
    expect(find.textContaining('list cost'), findsNothing);

    // No stored usage at all: no card. A full unmount first, so the
    // screen state from the scenario above cannot leak into this one.
    await tester.pumpWidget(harness(const SizedBox()));
    await tester.pump(const Duration(milliseconds: 50));
    await tester.pumpWidget(harness(UsageScreen(
      settings: opencode(),
      fetcher: (settings, {force = false}) async =>
          GoUsageResult.ok(sampleUsage()),
      deviceUsage: () async => const DeviceUsage(),
    )));
    await tester.pump(const Duration(milliseconds: 50));
    expect(find.text('This device'), findsNothing);
  });

  testWidgets('pull-to-refresh forces a second fetch', (tester) async {
    var calls = 0;
    await tester.pumpWidget(harness(UsageScreen(
      settings: opencode(),
      fetcher: (settings, {force = false}) async {
        calls++;
        return GoUsageResult.ok(sampleUsage());
      },
    )));
    await tester.pump(const Duration(milliseconds: 50));
    expect(calls, 1);

    await tester.fling(find.byType(RefreshIndicator), const Offset(0, 400), 800);
    await tester.pump();
    await tester.pump(const Duration(milliseconds: 100));
    await tester.pump(const Duration(seconds: 1));

    expect(calls, 2);
    expect(find.text('31%'), findsOneWidget);
  });
}
