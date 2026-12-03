// Dart - lib/core/usage.dart - OpenCode Go quota endpoint, fails soft
import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'models.dart';
import 'settings.dart';
import 'store.dart';

/// One quota window: how full it is, when it clears, and the provider's
/// own status word for it.
class UsageWindow {
  const UsageWindow({
    required this.percent,
    this.resetsAt,
    this.status = 'ok',
  });

  final int percent;
  final DateTime? resetsAt;
  final String status;

  factory UsageWindow.fromJson(Map<String, dynamic> json) => UsageWindow(
        percent: ((json['percent'] as num?)?.toInt() ?? 0).clamp(0, 100),
        resetsAt: DateTime.tryParse(json['resetsAt'] as String? ?? ''),
        status: json['status'] as String? ?? 'ok',
      );
}

/// The rolling / weekly / monthly quota the Go usage endpoint reports.
class GoUsage {
  const GoUsage({
    required this.rolling,
    required this.weekly,
    required this.monthly,
    required this.fetchedAt,
  });

  final UsageWindow rolling;
  final UsageWindow weekly;
  final UsageWindow monthly;
  final DateTime fetchedAt;

  /// null when the payload is not the expected `usage.rolling/weekly/monthly`
  /// shape, so a malformed body never reaches the UI as fake numbers.
  static GoUsage? tryParse(Map<String, dynamic> json) {
    final usage = json['usage'];
    if (usage is! Map) return null;
    final rolling = usage['rolling'];
    final weekly = usage['weekly'];
    final monthly = usage['monthly'];
    if (rolling is! Map || weekly is! Map || monthly is! Map) return null;
    return GoUsage(
      rolling: UsageWindow.fromJson(Map<String, dynamic>.from(rolling)),
      weekly: UsageWindow.fromJson(Map<String, dynamic>.from(weekly)),
      monthly: UsageWindow.fromJson(Map<String, dynamic>.from(monthly)),
      fetchedAt: DateTime.now(),
    );
  }
}

/// A fetch that never throws: either usage or a one-line reason.
class GoUsageResult {
  const GoUsageResult.ok(GoUsage this.usage) : error = null;
  const GoUsageResult.failed(String this.error) : usage = null;

  final GoUsage? usage;
  final String? error;
}

/// Token totals already stored on this phone, summed over every
/// persisted assistant reply. Pure disk reads, no network.
class DeviceUsage {
  const DeviceUsage({
    this.turns = 0,
    this.prompt = 0,
    this.completion = 0,
    this.cached = 0,
    this.listCost = 0,
  });

  /// Assistant replies that carried usage.
  final int turns;
  final int prompt;
  final int completion;
  final int cached;
  final double listCost;

  int get cachePercent => cachePercentOf(cached, prompt);
}

/// Sums [Usage] over every stored thread. Unreadable or missing thread
/// files are skipped, so one broken save never blanks the totals.
Future<DeviceUsage> storedDeviceUsage(ThreadStore store) async {
  final metas = await store.list();
  var turns = 0, prompt = 0, completion = 0, cached = 0;
  var listCost = 0.0;
  for (final meta in metas) {
    final thread = await store.load(meta.id);
    if (thread == null) continue;
    for (final message in thread.messages) {
      if (message.role != Role.assistant) continue;
      final usage = message.usage;
      if (usage == null) continue;
      turns++;
      prompt += usage.prompt;
      completion += usage.completion;
      cached += usage.cached;
      listCost += usage.listCost;
    }
  }
  return DeviceUsage(
    turns: turns,
    prompt: prompt,
    completion: completion,
    cached: cached,
    listCost: listCost,
  );
}

/// Derives the quota endpoint from the chat base URL:
/// `…/inference/go/openai/v1` -> `…/inference/go/v1/usage`.
String usageUrlFor(String baseUrl) {
  var base = baseUrl.trim();
  while (base.endsWith('/')) {
    base = base.substring(0, base.length - 1);
  }
  const chatSuffix = '/chat/completions';
  if (base.toLowerCase().endsWith(chatSuffix)) {
    base = base.substring(0, base.length - chatSuffix.length);
  }
  const openaiSuffix = '/openai/v1';
  if (base.toLowerCase().endsWith(openaiSuffix)) {
    base = base.substring(0, base.length - openaiSuffix.length);
  }
  return '$base/v1/usage';
}

/// Reopening the screen within this window serves the cached fetch, so a
/// quick back-and-forth does not re-hit the endpoint.
const Duration usageCacheTtl = Duration(seconds: 60);

GoUsage? _cached;
DateTime? _cachedAt;
String _cachedKey = '';

/// GET /usage with the same key the chat client uses. A missing key, a
/// timeout, a non-200 or a bad body all come back as a failed result;
/// quota is never worth crashing a screen over.
Future<GoUsageResult> fetchGoUsage(
  Settings settings, {
  Duration timeout = const Duration(seconds: 10),
}) async {
  final key = settings.effectiveApiKey;
  if (key.isEmpty) {
    return const GoUsageResult.failed('no API key set');
  }
  final http = HttpClient()..connectionTimeout = timeout;
  try {
    final request = await http
        .getUrl(Uri.parse(usageUrlFor(settings.baseUrl)))
        .timeout(timeout);
    request.headers.set('authorization', 'Bearer $key');
    request.headers.set('user-agent', 'MobileAgent/1.0');
    final response = await request.close().timeout(timeout);
    if (response.statusCode < 200 || response.statusCode >= 300) {
      return GoUsageResult.failed('HTTP ${response.statusCode}');
    }
    final body = await response.transform(utf8.decoder).join().timeout(timeout);
    final Object? decoded;
    try {
      decoded = jsonDecode(body);
    } catch (_) {
      return const GoUsageResult.failed('the response was not JSON');
    }
    if (decoded is! Map) {
      return const GoUsageResult.failed('unexpected response shape');
    }
    final usage = GoUsage.tryParse(Map<String, dynamic>.from(decoded));
    return usage == null
        ? const GoUsageResult.failed('no usage windows in the response')
        : GoUsageResult.ok(usage);
  } on TimeoutException {
    return const GoUsageResult.failed('timed out');
  } on SocketException catch (e) {
    return GoUsageResult.failed('network error: ${e.message}');
  } on HttpException catch (e) {
    return GoUsageResult.failed('HTTP error: ${e.message}');
  } catch (_) {
    return const GoUsageResult.failed('could not read the response');
  } finally {
    http.close(force: false);
  }
}

/// [fetchGoUsage] behind a 60 s process cache. [force] skips the cache
/// (pull-to-refresh); [now] lets tests move the clock.
Future<GoUsageResult> fetchGoUsageCached(
  Settings settings, {
  bool force = false,
  DateTime Function()? now,
}) async {
  final clock = now ?? DateTime.now;
  final key = '${settings.baseUrl}|${settings.effectiveApiKey}';
  if (!force && _cached != null && key == _cachedKey) {
    final age = clock().difference(_cachedAt!);
    if (age < usageCacheTtl) return GoUsageResult.ok(_cached!);
  }
  final result = await fetchGoUsage(settings);
  if (result.usage != null) {
    _cached = result.usage;
    _cachedAt = clock();
    _cachedKey = key;
  }
  return result;
}

const List<String> _weekdayNames = [
  'Mon', 'Tue', 'Wed', 'Thu', 'Fri', 'Sat', 'Sun',
];

const List<String> _monthNames = [
  'Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun',
  'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec',
];

/// `resets in 6h` while the window clears within a day, otherwise the
/// calendar form `resets Mon 07 Dec`. A reset already past reads
/// `resets now`.
String resetLabel(DateTime resetsAt, DateTime now) {
  final remaining = resetsAt.difference(now);
  if (remaining.inMinutes <= 0) return 'resets now';
  if (remaining.inHours < 24) {
    return remaining.inHours == 0
        ? 'resets in ${remaining.inMinutes}m'
        : 'resets in ${remaining.inHours}h';
  }
  final weekday = _weekdayNames[resetsAt.weekday - 1];
  final month = _monthNames[resetsAt.month - 1];
  final day = resetsAt.day.toString().padLeft(2, '0');
  return 'resets $weekday $day $month';
}
