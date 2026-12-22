// Dart - lib/core/tools.dart - everything the agent can do on the phone
import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:crypto/crypto.dart';

import 'bridge.dart';
import 'macros.dart';
import 'mcp.dart';
import 'permissions.dart';
import 'routines.dart';
import 'memory.dart';
import 'models.dart';
import 'settings.dart';
import 'snapshot.dart';

class ToolResult {
  const ToolResult(this.content,
      {this.images = const [], this.isError = false});

  final String content;
  final List<Attachment> images;
  final bool isError;

  static ToolResult error(String message) => ToolResult(message, isError: true);

  static ToolResult ok(String message) => ToolResult(message);
}

class ToolContext {
  ToolContext({
    required this.settings,
    required this.confirm,
    this.elicit,
    required this.storageRoot,
    this.isCancelled = _neverCancelled,
    this.recordedSteps = _noSteps,
    this.runner,
    this.mcpServers = const [],
    Set<String>? activatedMcp,
  }) : activatedMcp = activatedMcp ?? <String>{};

  /// Mutable on purpose: the agent loop re-reads live settings every step,
  /// so a permission-mode change made mid-run applies from the next batch
  /// instead of at the following message.
  Settings settings;
  final Future<bool> Function(String title, String body) confirm;

  /// Server-driven approval form (MCP elicitation): shows [title]/[body]
  /// with the server's exact [options], returns the chosen value or null.
  final Future<String?> Function(
      String title,
      String body,
      List<({String value, String label})> options)? elicit;
  final String storageRoot;
  final bool Function() isCancelled;

  /// Tool calls that already succeeded in this run; used by save_macro.
  final List<Map<String, dynamic>> Function() recordedSteps;

  /// Executes a tool by name; wired by the engine so run_macro can replay steps.
  final Future<ToolResult> Function(String tool, Map<String, dynamic> args)? runner;

  /// Connected MCP servers for this run (use_mcp discovery reads their
  /// cached catalogs); empty when none are connected.
  final List<McpServerConfig> mcpServers;

  /// Wire names of MCP tools activated via use_mcp this run. Their schemas
  /// enter the request only after activation — never upfront.
  final Set<String> activatedMcp;

  /// True between start_screen_control and stop_screen_control in this run.
  /// Screen tools refuse to run without it — control is explicit, not implied
  /// by the run merely existing.
  bool screenSession = false;

  /// True after stop_screen_control ended a session without bringing Mobile
  /// Agent back to the foreground.
  bool stayedInApp = false;

  /// Detach slot for the run_command currently in flight. The agent loop
  /// (which runs one tool call at a time, so a single slot is safe) sets it
  /// around each run_command dispatch; completing it with a native job id
  /// ends the tool call early while the command keeps running in Termux.
  /// Null everywhere else: tests and direct callers (build_apk, self-test)
  /// get the plain, non-streamed bridge call.
  Completer<int?>? commandDetach;

  bool get canWrite => settings.allowWrites;

  /// Router for every confirmation: manual asks, auto classifies, unrestricted
  /// acts. Destructive file work passes [flagged] so a classifier failure
  /// still falls back to asking. Cancellation is re-checked after the gate
  /// and after the user's answer, so a Stop pressed mid-ask cannot execute.
  Future<({bool ok, bool asked})> askDetailed(
    String title,
    String body, {
    bool flagged = true,
    bool hardFlagged = false,
    String? cacheKey,
  }) async {
    if (isCancelled()) return (ok: false, asked: false);
    final mustAsk = await PermissionGate.shouldAsk(
      settings,
      '$title $body',
      flaggedByPattern: flagged,
      hardFlagged: hardFlagged,
      cacheKey: cacheKey,
      isCancelled: isCancelled,
    );
    if (isCancelled()) return (ok: false, asked: false);
    if (!mustAsk) return (ok: true, asked: false);
    final ok = await confirm(title, body);
    return (ok: ok && !isCancelled(), asked: true);
  }

  Future<bool> ask(
    String title,
    String body, {
    bool flagged = true,
    bool hardFlagged = false,
    String? cacheKey,
  }) async {
    final r = await askDetailed(
      title,
      body,
      flagged: flagged,
      hardFlagged: hardFlagged,
      cacheKey: cacheKey,
    );
    return r.ok;
  }

  static bool _neverCancelled() => false;
  static List<Map<String, dynamic>> _noSteps() => const [];
}

class ToolDef {
  const ToolDef({
    required this.name,
    required this.description,
    required this.parameters,
    required this.run,
    this.destructive = false,
  });

  final String name;
  final String description;
  final Map<String, dynamic> parameters;
  final bool destructive;
  final Future<ToolResult> Function(Map<String, dynamic> args, ToolContext ctx)
      run;

  Map<String, dynamic> get schema => {
        'type': 'function',
        'function': {
          'name': name,
          'description': description,
          'parameters': parameters,
        },
      };
}

// ---- schema helpers --------------------------------------------------------

Map<String, dynamic> _obj(Map<String, dynamic> props,
        [List<String> required = const []]) =>
    {
      'type': 'object',
      'properties': props,
      'required': required,
      'additionalProperties': false,
    };

Map<String, dynamic> _str(String description) =>
    {'type': 'string', 'description': description};

Map<String, dynamic> _int(String description, {int? min, int? max}) => {
      'type': 'integer',
      'description': description,
      if (min != null) 'minimum': min,
      if (max != null) 'maximum': max,
    };

Map<String, dynamic> _num(String description) =>
    {'type': 'number', 'description': description};

Map<String, dynamic> _bool(String description) =>
    {'type': 'boolean', 'description': description};

Map<String, dynamic> _enum(String description, List<String> values) =>
    {'type': 'string', 'description': description, 'enum': values};

// ---- path and format helpers ----------------------------------------------

String resolvePath(String raw, String root) {
  var path = raw.trim();
  if (path.isEmpty) return root;
  if (path == '~') return root;
  if (path.startsWith('~/')) path = '$root/${path.substring(2)}';
  if (path == '/sdcard') path = root;
  if (path.startsWith('/sdcard/')) path = '$root/${path.substring(8)}';
  if (path == '/storage/emulated/0') path = root;
  if (path.startsWith('/storage/emulated/0/')) {
    path = '$root${path.substring(19)}';
  }
  // Windows drive-letter paths (host test runner) are already absolute.
  final drivePath = path.length > 2 && path.codeUnitAt(1) == 0x3A;
  if (!drivePath && !path.startsWith('/')) path = '$root/$path';

  // Resolve . and .. explicitly, and refuse to climb above the filesystem root.
  final parts = <String>[];
  for (final segment in path.split('/')) {
    if (segment.isEmpty || segment == '.') continue;
    if (segment == '..') {
      if (parts.isEmpty) {
        throw const FormatException(
            'Path escapes the filesystem root. Use an absolute path without "..".');
      }
      parts.removeLast();
      continue;
    }
    parts.add(segment);
  }
  final joined = parts.join('/');
  final resolved = joined.length > 2 && joined.codeUnitAt(1) == 0x3A
      ? joined
      : '/$joined';
  // Confine every resolved path to the storage root. Without this, `..`
  // segments (or a plain absolute path) reach the app's own sandbox —
  // shared_prefs holds provider keys and MCP tokens — and any other path
  // this UID can read. The model gets a clear error instead of a result.
  final normRoot =
      root.endsWith('/') ? root.substring(0, root.length - 1) : root;
  if (resolved != normRoot && !resolved.startsWith('$normRoot/')) {
    throw FormatException(
        'Path is outside the shared-storage root ($root). Use a path under it.');
  }
  return resolved;
}

bool _external(String path) =>
    path.startsWith('/storage') ||
    path.startsWith('/sdcard') ||
    path.startsWith('/mnt');

/// Hard bound for side-effecting tools beyond the file tools: with writes
/// off, the shell and persistent schedulers must not mutate anything either
/// (Unrestricted mode is still bounded by allowWrites).
ToolResult? _writeGuard(ToolContext ctx) => ctx.canWrite
    ? null
    : ToolResult.error(
        'Writes are disabled. Ask the user to turn on "Allow writes" in '
        'Settings > Behaviour before doing that.');

/// Scripts that touch identity, the network, or the DOM itself (as opposed
/// to reading it): cookies/storage, requests, code generation, clicks,
/// submits, navigation, and DOM writes. Heuristic, intentionally broad —
/// a false positive costs one approval, a false negative runs unseen in
/// the user's logged-in browser session. Assignments are matched with a
/// not-equals lookahead so reads/comparisons (`el.textContent == 'x'`,
/// arrow bodies) stay unflagged.
final _jsApprovalPattern = RegExp(
  r'cookie|localStorage|sessionStorage|indexedDB|openDatabase|caches\.|'
  r'fetch\s*\(|XMLHttpRequest|sendBeacon|WebSocket|EventSource|'
  r'eval\s*\(|Function\s*\(|importScripts|document\.write|'
  r'\.click\s*\(|\.submit\s*\(|requestSubmit|window\.open|dispatchEvent|'
  r'location\s*=|location\.href\s*=|location\.(replace|assign)|'
  r'history\.(pushState|replaceState)|'
  r'\.remove\s*\(|removeChild|removeAttribute|appendChild|insertBefore|'
  r'replaceChild|insertAdjacent|setAttribute|'
  r'(innerHTML|outerHTML|textContent|innerText|\.value|\.src)\s*[-+|&^]?=(?!=)|'
  r'navigator\.(clipboard|geolocation)',
);

bool _jsNeedsApproval(String script) => _jsApprovalPattern.hasMatch(script);

Future<ToolResult?> _storageGuard(ToolContext ctx, String path) async {
  if (!_external(path)) return null;
  final allowed = await Device.allFiles();
  if (allowed) return null;
  return ToolResult.error(
    'No storage access yet. The user must grant "All files access" in Settings > Apps > '
    'Mobile Agent > Special access. Path checked: $path',
  );
}

String _stamp(DateTime time) {
  String two(int n) => n.toString().padLeft(2, '0');
  return '${time.year}-${two(time.month)}-${two(time.day)} ${two(time.hour)}:${two(time.minute)}';
}

String _humanSize(int bytes) {
  if (bytes < 1024) return '$bytes B';
  final kb = bytes / 1024;
  if (kb < 1024) return '${kb.toStringAsFixed(kb < 10 ? 1 : 0)} KB';
  final mb = kb / 1024;
  if (mb < 1024) return '${mb.toStringAsFixed(mb < 10 ? 1 : 0)} MB';
  return '${(mb / 1024).toStringAsFixed(2)} GB';
}

String _cap(String text, int limit) => text.length <= limit
    ? text
    : '${text.substring(0, limit)}\n[truncated, ${text.length} chars total]';

/// Renders a Termux result map the way a finished command shows up in the
/// transcript: exit code, error, stdout, stderr, truncation note. Shared by
/// the run_command tool result and the backgrounded-completion event so both
/// display identically.
String formatCommandResult(Map<String, dynamic> result) {
  final buffer = StringBuffer('');
  final error = (result['error'] as String? ?? '').trim();
  final exitCode = result['exit_code'];
  final stdout = (result['stdout'] as String? ?? '').trim();
  final stderr = (result['stderr'] as String? ?? '').trim();
  if (exitCode != null) buffer.writeln('exit: $exitCode');
  if (error.isNotEmpty) {
    buffer
      ..writeln('error:')
      ..writeln(error);
  }
  if (stdout.isNotEmpty) {
    buffer
      ..writeln('stdout:')
      ..writeln(stdout);
  }
  if (stderr.isNotEmpty) {
    buffer
      ..writeln('stderr:')
      ..writeln(stderr);
  }
  if (result['truncated'] == true) {
    buffer.writeln('[output truncated by Termux]');
  }
  return buffer.toString();
}

/// [formatCommandResult] wrapped as a tool result: an error result unless
/// Termux reported `ok`.
ToolResult commandToolResult(Map<String, dynamic> result) {
  final formatted = _cap(formatCommandResult(result), 12000);
  return result['ok'] == true
      ? ToolResult.ok(formatted)
      : ToolResult(formatted, isError: true);
}

const _skipDirs = {
  '.git',
  'node_modules',
  '.gradle',
  '.thumbnails',
  'Android/data',
  'Android/obb',
  '.Trash',
  '.cache',
  '__pycache__',
};

bool _skipName(String name) =>
    name.startsWith('.') || name == 'Android' || _skipDirs.contains(name);

const _textExtensions = {
  'txt',
  'md',
  'markdown',
  'json',
  'yaml',
  'yml',
  'xml',
  'csv',
  'log',
  'ini',
  'conf',
  'cfg',
  'kt',
  'kts',
  'java',
  'dart',
  'js',
  'jsx',
  'ts',
  'tsx',
  'py',
  'rb',
  'go',
  'rs',
  'c',
  'h',
  'cpp',
  'hpp',
  'cs',
  'php',
  'swift',
  'sh',
  'bash',
  'zsh',
  'gradle',
  'toml',
  'properties',
  'html',
  'htm',
  'css',
  'scss',
  'sql',
  'env',
  'gitignore',
  'plist',
  'srt',
  'vtt',
};

const _imageExtensions = {
  'jpg',
  'jpeg',
  'png',
  'webp',
  'gif',
  'bmp',
  'heic',
  'heif'
};

String _ext(String path) {
  final name = path.split('/').last;
  final dot = name.lastIndexOf('.');
  return dot < 0 ? '' : name.substring(dot + 1).toLowerCase();
}

bool _looksBinary(List<int> bytes) {
  final limit = bytes.length < 512 ? bytes.length : 512;
  for (var i = 0; i < limit; i++) {
    if (bytes[i] == 0) return true;
  }
  return false;
}

Future<List<FileSystemEntity>> _list(Directory dir) async {
  final items = <FileSystemEntity>[];
  await for (final entity in dir.list(followLinks: false)) {
    items.add(entity);
  }
  return items;
}

/// Renders a single find/scroll/wait result from the native screen loop.
/// The scroll miss tells the truth: "end" separates a list that refused to
/// scroll further from a swipe budget that ran out early.
ToolResult _uiTrace(String raw, {required String miss}) {
  try {
    final map = jsonDecode(raw) as Map;
    if (map['found'] != true) {
      if (map.containsKey('end')) {
        return ToolResult.ok(
          map['end'] == true
              ? 'Reached the end after ${map['swipes'] ?? 0} swipe(s) and $miss'
              : 'Not found after ${map['swipes'] ?? 0} swipe(s) and $miss '
                  'The list can still scroll: raise max_swipes or find another route.',
        );
      }
      return ToolResult.ok(miss);
    }
    final match = Map<String, dynamic>.from(map['match'] as Map);
    final bounds = (match['bounds'] as List?) ?? const [0, 0, 0, 0];
    final flags = [
      if (match['clickable'] == true) 'tap',
      if (match['editable'] == true) 'edit',
    ].join(' ');
    return ToolResult.ok(
      '${match['text']} — ${match['class']} '
      '[${bounds[0]},${bounds[1]}][${bounds[2]},${bounds[3]}]'
      '${flags.isEmpty ? '' : ' $flags'} · '
      '${map['swipes'] ?? 0} swipe(s), ${map['elapsedMs'] ?? 0}ms',
    );
  } catch (_) {
    return ToolResult.ok(raw);
  }
}

/// Renders the trace of a native ui_do run.
ToolResult _uiStepsTrace(String raw) {
  try {
    final map = jsonDecode(raw) as Map;
    final trace = (map['trace'] as List?) ?? const [];
    final lines = <String>[];
    for (final item in trace) {
      final step = Map<String, dynamic>.from(item as Map);
      lines.add('${step['ok'] == true ? 'ok  ' : 'FAIL'} ${step['step']}. '
          '${step['op']} ${step['ms']}ms — ${step['detail']}');
    }
    final ok = map['ok'] == true;
    final header =
        '${map['steps'] ?? trace.length} step(s) · ${map['totalMs'] ?? 0}ms'
        '${ok ? '' : ' · stopped at the first failure'}';
    return ToolResult(
      '$header\n${lines.join('\n')}',
      isError: !ok,
    );
  } catch (e) {
    return ToolResult.error('Unreadable step result: $e');
  }
}

// ---- ui_do step forms ---------------------------------------------------------

const _legacyOps = {
  'tapText', 'tap', 'scrollTo', 'waitFor', 'type', 'swipe', 'press', 'sleep',
  'find', 'openApp',
};

const _compactActions = {
  'tap', 'type', 'scroll', 'toggle', 'longPress', 'openApp', 'press',
};

/// One parsed ui_do step, in either form. Ref steps (tap/type/scroll/toggle/
/// longPress) carry a snapshot ref; press carries a key; openApp a query.
class UiStep {
  const UiStep._(this.action, this.legacy, this.ref, this.params);
  final String action;
  final bool legacy;

  /// nX ref for compact ref actions; the key for compact press.
  final String? ref;
  final Map<String, dynamic> params;

  bool get needsSnapshot =>
      !legacy && const ['tap', 'type', 'scroll', 'toggle', 'longPress']
          .contains(action);
}

/// Argument validation for one legacy `{"op": ...}` step; throws [StepError]
/// naming the 1-based step. Mirrors what the runners actually require:
/// label steps need non-empty text, coordinate steps need numbers, openApp
/// needs one of query/app/package/text.
void _validateLegacyStep(int n, String op, Map<String, dynamic> step) {
  StepError bad(String what) => StepError(n, 'Bad step $n: $what');

  String needText() {
    final text = step['text'];
    if (text is! String || text.trim().isEmpty) {
      throw bad('"$op" needs a non-empty "text".');
    }
    return text;
  }

  num needNum(String key) {
    final value = step[key];
    if (value is! num) throw bad('"$op" needs a numeric "$key".');
    return value;
  }

  switch (op) {
    case 'tapText':
    case 'scrollTo':
    case 'waitFor':
    case 'find':
      needText();
    case 'type':
      if (step['text'] is! String) throw bad('"type" needs a "text" string.');
    case 'tap':
      needNum('x');
      needNum('y');
    case 'swipe':
      needNum('x1');
      needNum('y1');
      needNum('x2');
      needNum('y2');
    case 'openApp':
      final any = ['query', 'app', 'package', 'text']
          .map((k) => step[k])
          .whereType<String>()
          .any((s) => s.trim().isNotEmpty);
      if (!any) {
        throw bad('"openApp" needs "query" (a package name or app label).');
      }
    case 'press':
      final key = step['key'];
      if (key != null && (key is! String || key.trim().isEmpty)) {
        throw bad('"press" needs a non-empty string "key".');
      }
    case 'sleep':
      final ms = step['ms'];
      if (ms != null && ms is! num) throw bad('"sleep" needs a numeric "ms".');
  }
}

/// Parses and validates the whole step list before anything runs. Throws
/// [FormatException] for a bad array and [StepError] for a bad step (the
/// message already names the 1-based step number).
class StepError implements Exception {
  const StepError(this.index, this.message);
  final int index;
  final String message;
  @override
  String toString() => message;
}

List<UiStep> parseUiSteps(String raw) {
  final dynamic decoded;
  try {
    decoded = jsonDecode(raw);
  } catch (e) {
    throw FormatException('steps must be a JSON array: $e');
  }
  if (decoded is! List) throw const FormatException('steps must be a JSON array');
  if (decoded.isEmpty) throw const FormatException('steps is empty.');
  final out = <UiStep>[];
  for (var i = 0; i < decoded.length; i++) {
    final rawStep = decoded[i];
    if (rawStep is! Map) {
      throw StepError(i + 1, 'Bad step ${i + 1}: ${jsonEncode(rawStep)}');
    }
    final step = Map<String, dynamic>.from(rawStep);
    if (step.containsKey('op')) {
      final op = (step['op'] as String?)?.trim() ?? '';
      if (!_legacyOps.contains(op)) {
        throw StepError(
          i + 1,
          'Bad step ${i + 1}: unknown op "$op". Allowed ops: '
              '${_legacyOps.join(', ')}.',
        );
      }
      // Validate every op's arguments up front: a batch must fail before the
      // first step runs, never mid-flight after earlier steps took effect
      // (the tap/swipe runners cast x/y unconditionally).
      _validateLegacyStep(i + 1, op, step);
      out.add(UiStep._(op, true, null, step));
      continue;
    }
    final actionKeys = [
      for (final key in step.keys)
        if (_compactActions.contains(key)) key,
    ];
    if (actionKeys.isEmpty) {
      throw StepError(
        i + 1,
        'Bad step ${i + 1}: ${jsonEncode(step)}. Each step needs "op" or one '
            'of: ${_compactActions.join(', ')}.',
      );
    }
    if (actionKeys.length > 1) {
      throw StepError(
          i + 1, 'Bad step ${i + 1}: pick exactly one action, got ${actionKeys.join(', ')}.');
    }
    final action = actionKeys.single;
    final value = step[action];
    if (value is! String || value.trim().isEmpty) {
      throw StepError(i + 1, 'Bad step ${i + 1}: "$action" needs a string value.');
    }
    if (action == 'type' && (step['text'] is! String)) {
      throw StepError(i + 1, 'Bad step ${i + 1}: type needs "text".');
    }
    if (action == 'scroll') {
      final direction = step['direction'] as String? ?? 'forward';
      if (direction != 'forward' && direction != 'backward') {
        throw StepError(
            i + 1, 'Bad step ${i + 1}: direction must be forward or backward.');
      }
    }
    out.add(UiStep._(action, false, value.trim(), step));
  }
  return out;
}

/// Runs one ui_do batch step by step: ref steps resolve their target against a
/// fresh capture right before acting; a failure stops the run with the live
/// candidates and a fresh snapshot so the next turn can re-plan.
Future<ToolResult> _runUiDoBatch(
  List<UiStep> steps,
  ScreenSnapshot? snapshot,
  ToolContext ctx,
) async {
  final started = DateTime.now();
  final lines = <String>[];
  String? errorKind;
  List<String>? candidates;
  Map<String, dynamic>? failedCapture;
  // Hash of the tree at the last capture: the next capture tells the native
  // side to wait until the tree actually changes from it (MIUI lags ~1s
  // after a tap), instead of settling on the pre-action tree.
  String? lastHash;

  for (var i = 0; i < steps.length; i++) {
    if (ctx.isCancelled()) {
      lines.add('stop ${i + 1}. run cancelled');
      break;
    }
    final step = steps[i];
    final stepStart = DateTime.now();
    var ok = true;
    var detail = '';

    if (step.needsSnapshot) {
      final captured = await Device.captureUi(changedFrom: lastHash);
      if (captured['ok'] != true) {
        ok = false;
        detail = captured['reason'] as String? ?? 'no active window';
        lines.add(_stepLine(i, step, ok, stepStart, detail));
        break;
      }
      lastHash = captured['hash'] as String?;
      final freshSnap =
          snapshotFromCapture(captured, displayId: SnapshotCache.nextId());
      final resolved = resolveRef(
        snapshot!,
        freshSnap,
        step.ref ?? '',
        requireEditable: step.action == 'type',
      );
      if (resolved is ResolveFailure) {
        errorKind = resolved.kind;
        candidates = resolved.candidates;
        failedCapture = captured;
        lines.add(_stepLine(
            i, step, false, stepStart, '${resolved.kind}: ${resolved.message}'));
        break;
      }
      final target = (resolved as ResolvedTarget).element;
      final acted = await Device.uiAct(
        step.action,
        captureId: (captured['id'] as num).toInt(),
        ref: target.index,
        path: target.path.join('/'),
        expected: target.label,
        text: step.params['text'] as String? ?? '',
        clear: step.params['clear'] == true,
        forward:
            (step.params['direction'] as String? ?? 'forward') != 'backward',
      );
      ok = acted['ok'] == true;
      detail = (acted['detail'] ?? acted['reason'] ?? '') as String;
      if (!ok) {
        errorKind = errorKind ?? 'ACTION_FAILED';
        candidates = [elementLine(target)];
        failedCapture = captured;
        detail = '$detail — target was "${target.label}"';
      }
      lines.add(_stepLine(i, step, ok, stepStart, detail));
      if (!ok) break;
      continue;
    }

    // Non-ref steps: direct bridge calls.
    switch (step.action) {
      case 'press':
        ok = await Device.press(step.legacy
            ? (step.params['key'] as String? ?? 'back')
            : (step.ref ?? 'back'));
        detail = 'pressed ${step.legacy ? step.params['key'] : step.ref}';
      case 'openApp':
        try {
          final result = await Device.openApp(step.legacy
              ? ((step.params['query'] ??
                      step.params['app'] ??
                      step.params['package'] ??
                      step.params['text']) as String? ??
                  '')
              : (step.ref ?? ''));
          ok = result['ok'] == true;
          detail = 'opened ${result['package'] ?? step.ref}';
        } on DeviceException catch (e) {
          ok = false;
          detail = e.message;
        }
      case 'tapText':
        final result = await Device.tapUiText(
          step.params['text'] as String? ?? '',
          index: ((step.params['index'] as num?)?.toInt() ?? 0).clamp(0, 19),
        );
        ok = result['ok'] == true;
        detail = (result['detail'] ?? result['reason'] ?? '') as String;
      case 'tap':
        ok = await Device.tap(
          (step.params['x'] as num).toDouble(),
          (step.params['y'] as num).toDouble(),
        );
        detail = ok ? 'tapped' : 'tap refused';
      case 'swipe':
        ok = await Device.swipe(
          (step.params['x1'] as num).toDouble(),
          (step.params['y1'] as num).toDouble(),
          (step.params['x2'] as num).toDouble(),
          (step.params['y2'] as num).toDouble(),
          durationMs: ((step.params['durationMs'] as num?)?.toInt() ?? 300),
        );
        detail = ok ? 'swiped' : 'swipe refused';
      case 'scrollTo':
        final raw = await Device.scrollTo(
          step.params['text'] as String? ?? '',
          maxSwipes: ((step.params['maxSwipes'] as num?)?.toInt() ?? 6).clamp(1, 30),
          forward: (step.params['direction'] as String? ?? 'forward') != 'back',
        );
        ok = raw.contains('"found":true');
        detail = _scrollDetail(raw);
      case 'waitFor':
        final raw = await Device.waitFor(
          step.params['text'] as String? ?? '',
          timeoutMs: ((step.params['timeoutMs'] as num?)?.toInt() ?? 4000),
        );
        ok = raw.contains('"found":true');
        detail = ok ? 'appeared' : 'never appeared within the timeout';
      case 'type':
        final result = await Device.typeText(
          step.params['text'] as String? ?? '',
          submit: step.params['submit'] == true,
        );
        ok = result['ok'] == true;
        detail = ok ? 'typed into the focused field' : (result['reason'] as String? ?? 'type failed');
      case 'find':
        final raw = await Device.findUi(step.params['text'] as String? ?? '', max: 10);
        ok = raw != '[]';
        detail = ok ? raw : 'not found';
      case 'sleep':
        final ms = ((step.params['ms'] as num?)?.toInt() ?? 500).clamp(0, 20000);
        await Future<void>.delayed(Duration(milliseconds: ms));
        detail = 'slept ${ms}ms';
      default:
        ok = false;
        detail = 'unhandled action "${step.action}"';
    }
    // A non-ref step may have changed the screen in ways we did not measure:
    // the next capture falls back to native stability-only waiting.
    lastHash = null;
    final optional = step.params['optional'] == true;
    lines.add(_stepLine(i, step, ok, stepStart, detail));
    if (!ok && !optional) {
      errorKind = errorKind ?? 'ACTION_FAILED';
      break;
    }
  }

  // Fresh snapshot on every result so the next batch needs no extra read.
  final tailCapture =
      failedCapture ?? await _quietCapture(changedFrom: lastHash);
  ScreenSnapshot? tail;
  if (tailCapture != null && tailCapture['ok'] == true) {
    tail = snapshotFromCapture(tailCapture, displayId: SnapshotCache.nextId());
    SnapshotCache.put(tail);
  }

  final totalMs = DateTime.now().difference(started).inMilliseconds;
  final executed = lines.length;
  final buffer = StringBuffer()
    ..writeln('$executed step(s) · ${totalMs}ms'
        '${errorKind == null ? '' : ' · stopped at step $executed ($errorKind)'}')
    ..write(lines.join('\n'));
  if (candidates != null && candidates.isNotEmpty) {
    buffer
      ..writeln()
      ..writeln('current candidates:')
      ..write(candidates.take(15).join('\n'));
  } else if (candidates != null) {
    buffer
      ..writeln()
      ..writeln('no similar element is on screen now.');
  }
  if (tail != null) {
    buffer
      ..writeln()
      ..writeln('snapshot:')
      ..write(formatSnapshot(tail, byteBudget: 6500));
  }
  return ToolResult(buffer.toString(), isError: errorKind != null);
}

Future<Map<String, dynamic>?> _quietCapture({String? changedFrom}) async {
  try {
    return await Device.captureUi(changedFrom: changedFrom);
  } catch (_) {
    return null;
  }
}

String _stepLine(int index, UiStep step, bool ok, DateTime start, String detail) {
  final ms = DateTime.now().difference(start).inMilliseconds;
  final icon = ok ? 'ok  ' : 'FAIL';
  return '$icon ${index + 1}. ${step.action}'
      '${step.needsSnapshot ? ' ${step.ref}' : ''} ${ms}ms — $detail';
}

String _scrollDetail(String raw) {
  try {
    final map = jsonDecode(raw) as Map;
    if (map['found'] == true) {
      final match = Map<String, dynamic>.from(map['match'] as Map);
      return 'found "${match['text']}" after ${map['swipes']} swipe(s)';
    }
    return map['end'] == true
        ? 'reached the end, not found'
        : 'not found, the list can still scroll';
  } catch (_) {
    return raw;
  }
}

/// Shared body for calendar_upcoming and calendar_search.
Future<ToolResult> _calendar(
  Map<String, dynamic> args, {
  required int defaultDays,
}) async {
  try {
    if (!await Device.calendarAccess()) {
      return ToolResult.error(
        'Calendar access is not granted. Ask the user to allow Calendar in '
        'Settings, then try again.',
      );
    }
    final query = (args['query'] as String? ?? '').trim();
    final events = await Device.calendar(
      query: query,
      days: ((args['days'] as num?)?.toInt() ?? defaultDays).clamp(1, 366),
      max: ((args['max'] as num?)?.toInt() ?? 20).clamp(1, 100),
      calendarName: (args['calendar'] as String? ?? '').trim(),
    );
    if (events.isEmpty) {
      return ToolResult.ok(query.isEmpty
          ? 'No events in that window.'
          : 'No events matching "$query" in that window.');
    }
    final lines = events.map((event) {
      final allDay = event['allDay'] == true ? '  (all day)' : '';
      final location = (event['location'] as String? ?? '').trim();
      final calendar = (event['calendar'] as String? ?? '').trim();
      return '- ${event['start']}$allDay  ${event['title']}'
          '${calendar.isEmpty ? '' : ' — $calendar'}'
          '${location.isEmpty ? '' : ' @ $location'}'
          '${event['eventId'] == null ? '' : '  [id ${event['eventId']}]'}';
    }).join('\n');
    return ToolResult.ok('${events.length} event(s)\n$lines');
  } on DeviceException catch (e) {
    return ToolResult.error(e.message);
  }
}


Future<ToolResult> _listCalendars(ToolContext ctx) async {
  try {
    if (!await Device.calendarAccess()) {
      return ToolResult.error(
        'Calendar access is not granted. Ask the user to allow '
        'Calendar in Settings, then try again.',
      );
    }
    final calendars = await Device.calendars();
    if (calendars.isEmpty) return ToolResult.ok('No visible calendars.');
    final lines = calendars.map((c) {
      final account = (c['account'] as String? ?? '').trim();
      final tags = [
        if (c['primary'] == true) 'primary',
        if (c['writable'] == true) 'writable' else 'read-only',
      ].join(' ');
      return '- ${c['name']}'
          '${account.isEmpty ? '' : ' ($account)'}  $tags  [id ${c['id']}]';
    }).join('\n');
    return ToolResult.ok('${calendars.length} calendar(s)\n$lines');
  } on DeviceException catch (e) {
    return ToolResult.error(e.message);
  }
}

Future<ToolResult> _createCalendarEvent(
    Map<String, dynamic> args, ToolContext ctx) async {
  final writeGuard = _writeGuard(ctx);
  if (writeGuard != null) return writeGuard;
  final title = (args['title'] as String? ?? '').trim();
  if (title.isEmpty) return ToolResult.error('title is required');
  final allDay = args['allDay'] == true;
  final startRaw = (args['start'] as String? ?? '').trim();
  final startParsed = DateTime.tryParse(startRaw);
  if (startParsed == null) {
    return ToolResult.error(
        'start must be ISO 8601 (e.g. 2026-12-12T09:00:00), got "$startRaw"');
  }
  final endRaw = (args['end'] as String? ?? '').trim();
  final endParsed = endRaw.isEmpty ? null : DateTime.tryParse(endRaw);
  if (endRaw.isNotEmpty && endParsed == null) {
    return ToolResult.error(
        'end must be ISO 8601 (e.g. 2026-12-12T10:00:00), got "$endRaw"');
  }
  final int startMs;
  final int endMs;
  if (allDay) {
    // All-day convention: UTC midnights, end exclusive.
    startMs =
        DateTime.utc(startParsed.year, startParsed.month, startParsed.day)
            .millisecondsSinceEpoch;
    final endDate = endParsed ?? startParsed.add(const Duration(days: 1));
    endMs = DateTime.utc(endDate.year, endDate.month, endDate.day)
        .millisecondsSinceEpoch;
    if (endMs <= startMs) {
      return ToolResult.error('end must be after start');
    }
  } else {
    startMs = startParsed.millisecondsSinceEpoch;
    endMs = (endParsed ?? startParsed.add(const Duration(hours: 1)))
        .millisecondsSinceEpoch;
    if (endMs <= startMs) {
      return ToolResult.error('end must be after start');
    }
  }
  final location = (args['location'] as String? ?? '').trim();
  final calendarName = (args['calendar'] as String? ?? '').trim();
  final ok = await ctx.ask(
    'Create calendar event?',
    '$title\n$startRaw → ${endRaw.isEmpty ? (allDay ? 'one day' : '+1h') : endRaw}'
    '${location.isEmpty ? '' : '\n$location'}'
    '${calendarName.isEmpty ? '' : '\nCalendar: $calendarName'}',
    flagged: true,
  );
  if (!ok) return ToolResult.ok('Cancelled by the user.');
  try {
    final created = await Device.calendarInsert(
      title: title,
      description: (args['description'] as String? ?? '').trim(),
      location: location,
      startMs: startMs,
      endMs: endMs,
      allDay: allDay,
      timeZoneId: (args['timeZone'] as String? ?? '').trim(),
      calendarName: calendarName,
    );
    return ToolResult.ok(
        'Created "$title" in calendar "${created['calendar']}" (id ${created['id']}).');
  } on DeviceException catch (e) {
    return ToolResult.error(e.message);
  }
}

Future<ToolResult> _deleteCalendarEvent(
    Map<String, dynamic> args, ToolContext ctx) async {
  final writeGuard = _writeGuard(ctx);
  if (writeGuard != null) return writeGuard;
  final rawId = (args['eventId'] ?? '').toString().trim();
  final id = int.tryParse(rawId);
  if (id == null) {
    return ToolResult.error(
        'eventId must be numeric (from calendar search results), got "$rawId"');
  }
  final ok = await ctx.ask(
    'Delete calendar event?',
    'Event id $id on ${(args['calendar'] as String? ?? '').trim()} will be permanently deleted.',
    flagged: true,
  );
  if (!ok) return ToolResult.ok('Cancelled by the user.');
  try {
    await Device.calendarDelete(
      id.toString(),
      calendarName: (args['calendar'] as String? ?? '').trim(),
    );
    return ToolResult.ok('Deleted event $id.');
  } on DeviceException catch (e) {
    return ToolResult.error(e.message);
  }
}

// ---- tools -----------------------------------------------------------------

/// Tools that need the accessibility service. Hidden on platforms without it.
const screenToolNames = {
  'start_screen_control',
  'stop_screen_control',
  'drive_screen_control',
  'screenshot',
  'screen_ui',
  'ui_snapshot',
  'ui_dump',
  'ui_find',
  'ui_tap_text',
  'ui_scroll_to',
  'ui_wait_for',
  'ui_do',
  'ui_hash',
  'tap',
  'tap_sequence',
  'long_press',
  'swipe',
  'type_text',
  'press',
};

List<ToolDef> buildTools(
    {Map<String, bool> capabilities = const {'screenControl': true}}) {
  final tools = <ToolDef>[
    ToolDef(
      name: 'list_dir',
      description:
          'List a directory on the phone. Start here instead of guessing paths. '
          'Accepts absolute paths, ~ for the shared storage root, or a path relative to ~.',
      parameters: _obj({'path': _str('Directory path, default ~')}),
      run: (args, ctx) async {
        final path =
            resolvePath(args['path'] as String? ?? '~', ctx.storageRoot);
        final guard = await _storageGuard(ctx, path);
        if (guard != null) return guard;
        final dir = Directory(path);
        if (!await dir.exists()) {
          final parent = dir.parent;
          var siblings = '(parent missing)';
          try {
            if (await parent.exists()) {
              siblings = (await _list(parent))
                  .map((e) =>
                      '${e.path.split('/').last}${e is Directory ? '/' : ''}')
                  .take(60)
                  .join(', ');
            }
          } catch (_) {}
          return ToolResult.error(
            'Not a directory: $path\n'
            'Contents of ${parent.path}: $siblings\n'
            'Names are case-sensitive. Use list_dir("~") to see the top level.',
          );
        }
        List<FileSystemEntity> items;
        try {
          items = await _list(dir);
        } on FileSystemException catch (e) {
          return ToolResult.error('Cannot read $path: ${e.message}');
        }
        if (items.isEmpty) return ToolResult.ok('$path is empty.');
        items.sort((a, b) {
          final aDir = a is Directory ? 0 : 1;
          final bDir = b is Directory ? 0 : 1;
          if (aDir != bDir) return aDir - bDir;
          return a.path.toLowerCase().compareTo(b.path.toLowerCase());
        });
        final buffer = StringBuffer('$path (${items.length} entries)\n');
        for (final item in items.take(400)) {
          final name = item.path.split('/').last;
          if (item is Directory) {
            buffer.writeln('dir        $name/');
          } else {
            final stat = await item.stat();
            buffer.writeln(
                '${_humanSize(stat.size).padLeft(9)}  ${_stamp(stat.modified)}  $name');
          }
        }
        if (items.length > 400) {
          buffer.writeln(
              '... ${items.length - 400} more entries, narrow the path');
        }
        return ToolResult.ok(_cap(buffer.toString(), 12000));
      },
    ),
    ToolDef(
      name: 'read_file',
      description:
          'Read a text file. Returns numbered lines. Use offset/limit for big files.',
      parameters: _obj({
        'path': _str('File path'),
        'offset': _int('First line, 1-based', min: 1),
        'limit':
            _int('How many lines, default 400, max 2000', min: 1, max: 2000),
      }, [
        'path'
      ]),
      run: (args, ctx) async {
        final path = resolvePath(args['path'] as String, ctx.storageRoot);
        final guard = await _storageGuard(ctx, path);
        if (guard != null) return guard;
        final file = File(path);
        if (!await file.exists()) {
          return ToolResult.error('No such file: $path');
        }
        final stat = await file.stat();
        if (stat.size > 8 * 1024 * 1024) {
          return ToolResult.error(
              'File is ${_humanSize(stat.size)}, too large to read. Use grep_files.');
        }
        final bytes = await file.readAsBytes();
        if (_looksBinary(bytes)) {
          if (_imageExtensions.contains(_ext(path))) {
            return ToolResult.error(
                'That is an image. Use view_image to look at it.');
          }
          return ToolResult.error(
              'Binary file (${_humanSize(stat.size)}). Not text.');
        }
        final lines = utf8.decode(bytes, allowMalformed: true).split('\n');
        final offset =
            ((args['offset'] as num?)?.toInt() ?? 1).clamp(1, lines.length + 1);
        final limit = ((args['limit'] as num?)?.toInt() ?? 400).clamp(1, 2000);
        final slice = lines.skip(offset - 1).take(limit).toList();
        final buffer = StringBuffer(
            '$path — ${lines.length} lines, ${_humanSize(stat.size)}\n');
        for (var i = 0; i < slice.length; i++) {
          final number = (offset + i).toString().padLeft(5);
          buffer.writeln('$number| ${slice[i]}');
        }
        if (offset - 1 + slice.length < lines.length) {
          buffer.writeln(
              '... ${lines.length - (offset - 1 + slice.length)} more lines');
        }
        return ToolResult.ok(_cap(buffer.toString(), 16000));
      },
    ),
    ToolDef(
      name: 'write_file',
      description:
          'Create or overwrite a text file. Creates parent folders. Set append to true to add at the end.',
      destructive: true,
      parameters: _obj({
        'path': _str('File path'),
        'content': _str('Full text to write'),
        'append': _bool('Append instead of overwrite'),
      }, [
        'path',
        'content'
      ]),
      run: (args, ctx) async {
        if (!ctx.canWrite) {
          return ToolResult.error(
              'Writes are off. Turn on "Allow writes" in Settings.');
        }
        final path = resolvePath(args['path'] as String, ctx.storageRoot);
        final guard = await _storageGuard(ctx, path);
        if (guard != null) return guard;
        final content = args['content'] as String? ?? '';
        if (content.length > 200000) {
          return ToolResult.error(
              'Content too large (${content.length} chars).');
        }
        final append = args['append'] as bool? ?? false;
        final file = File(path);
        final exists = await file.exists();
        if (exists) {
          final ok = await ctx.ask(
              append ? 'Append to file?' : 'Overwrite file?',
              '$path\n\n${_humanSize(content.length)}');
          if (!ok) {
            return ToolResult.ok('Cancelled by the user. Nothing was changed.');
          }
          if (ctx.isCancelled()) {
            return ToolResult.ok('Run cancelled. Nothing was changed.');
          }
        }
        try {
          await file.parent.create(recursive: true);
          await file.writeAsString(content,
              mode: append ? FileMode.append : FileMode.write);
        } on FileSystemException catch (e) {
          return ToolResult.error('Write failed: ${e.message}');
        }
        return ToolResult.ok(
            '${append ? 'Appended' : 'Wrote'} ${content.length} chars to $path');
      },
    ),
    ToolDef(
      name: 'make_dir',
      description: 'Create a directory (recursively).',
      parameters: _obj({'path': _str('Directory path')}, ['path']),
      run: (args, ctx) async {
        if (!ctx.canWrite) {
          return ToolResult.error('Writes are off in Settings.');
        }
        final path = resolvePath(args['path'] as String, ctx.storageRoot);
        final guard = await _storageGuard(ctx, path);
        if (guard != null) return guard;
        try {
          await Directory(path).create(recursive: true);
          return ToolResult.ok('Created $path');
        } on FileSystemException catch (e) {
          return ToolResult.error('mkdir failed: ${e.message}');
        }
      },
    ),
    ToolDef(
      name: 'delete_path',
      description:
          'Delete a file or a folder (folders are deleted recursively). Always asks the user in the app.',
      destructive: true,
      parameters: _obj({'path': _str('Path to delete')}, ['path']),
      run: (args, ctx) async {
        if (!ctx.canWrite) {
          return ToolResult.error('Writes are off in Settings.');
        }
        final String path;
        try {
          path = resolvePath(args['path'] as String, ctx.storageRoot);
        } on FormatException catch (e) {
          return ToolResult.error(e.message);
        }
        final guard = await _storageGuard(ctx, path);
        if (guard != null) return guard;
        final file = File(path);
        final dir = Directory(path);
        if (!await file.exists() && !await dir.exists()) {
          return ToolResult.error('Nothing to delete at $path');
        }
        final depth = path.split('/').where((part) => part.isNotEmpty).length;
        const protected = {
          '/',
          '/storage',
          '/storage/emulated',
          '/storage/emulated/0',
          '/mnt',
          '/mnt/sdcard',
          '/mnt/media_rw',
          '/sdcard',
        };
        if (protected.contains(path) || path == ctx.storageRoot || depth < 2) {
          return ToolResult.error(
              'Refusing to delete $path: that is a storage root or too close to it.');
        }
        if (ctx.settings.confirmDestructive) {
          final ok = await ctx.ask('Delete permanently?', path);
          if (!ok) {
            return ToolResult.ok('Cancelled by the user. Nothing was deleted.');
          }
          if (ctx.isCancelled()) {
            return ToolResult.ok('Run cancelled. Nothing was deleted.');
          }
        }
        try {
          if (await dir.exists()) {
            await dir.delete(recursive: true);
          } else {
            await file.delete();
          }
        } on FileSystemException catch (e) {
          return ToolResult.error('Delete failed: ${e.message}');
        }
        return ToolResult.ok('Deleted $path');
      },
    ),
    ToolDef(
      name: 'move_path',
      description: 'Move or rename a file or folder.',
      destructive: true,
      parameters: _obj(
          {'from': _str('Source path'), 'to': _str('Destination path')},
          ['from', 'to']),
      run: (args, ctx) async {
        if (!ctx.canWrite) {
          return ToolResult.error('Writes are off in Settings.');
        }
        final from = resolvePath(args['from'] as String, ctx.storageRoot);
        final to = resolvePath(args['to'] as String, ctx.storageRoot);
        for (final path in [from, to]) {
          final guard = await _storageGuard(ctx, path);
          if (guard != null) return guard;
        }
        final source = File(from);
        final sourceDir = Directory(from);
        if (!await source.exists() && !await sourceDir.exists()) {
          return ToolResult.error('Missing: $from');
        }
        if (await File(to).exists() || await Directory(to).exists()) {
          return ToolResult.error(
              '$to already exists. Delete or rename it first.');
        }
        if (ctx.settings.confirmDestructive) {
          final ok = await ctx.ask('Move?', '$from\n→ $to');
          if (!ok) return ToolResult.ok('Cancelled by the user.');
          if (ctx.isCancelled()) {
            return ToolResult.ok('Run cancelled. Nothing was moved.');
          }
        }
        try {
          await Directory(to).parent.create(recursive: true);
          if (await sourceDir.exists()) {
            await sourceDir.rename(to);
          } else {
            await source.rename(to);
          }
        } on FileSystemException catch (e) {
          if (e.osError?.errorCode == 18) {
            return ToolResult.error(
                'Cross-device move: read the file and write it to the new path instead.');
          }
          return ToolResult.error('Move failed: ${e.message}');
        }
        return ToolResult.ok('Moved to $to');
      },
    ),
    ToolDef(
      name: 'stat_path',
      description:
          'Get type, size, modified time and guessed mime type for a path.',
      parameters: _obj({'path': _str('Path')}, ['path']),
      run: (args, ctx) async {
        final path = resolvePath(args['path'] as String, ctx.storageRoot);
        final guard = await _storageGuard(ctx, path);
        if (guard != null) return guard;
        final file = File(path);
        final dir = Directory(path);
        if (await dir.exists()) {
          final count = (await _list(dir)).length;
          return ToolResult.ok('dir  $path  ($count entries)');
        }
        if (!await file.exists()) {
          return ToolResult.error('Does not exist: $path');
        }
        final stat = await file.stat();
        return ToolResult.ok(
          'file  $path\nsize: ${stat.size} (${_humanSize(stat.size)})\nmodified: ${_stamp(stat.modified)}\n'
          'extension: ${_ext(path).isEmpty ? 'none' : _ext(path)}',
        );
      },
    ),
    ToolDef(
      name: 'search_files',
      description:
          'Find files by name (case-insensitive substring) under a folder.',
      parameters: _obj({
        'query': _str('Part of the file name'),
        'root': _str('Folder to search, default ~'),
        'max_results': _int('Default 60, max 200', min: 1, max: 200),
      }, [
        'query'
      ]),
      run: (args, ctx) async {
        final query = (args['query'] as String).toLowerCase();
        final root =
            resolvePath(args['root'] as String? ?? '~', ctx.storageRoot);
        final maxResults =
            ((args['max_results'] as num?)?.toInt() ?? 60).clamp(1, 200);
        final guard = await _storageGuard(ctx, root);
        if (guard != null) return guard;
        if (!await Directory(root).exists()) {
          return ToolResult.error('No such folder: $root');
        }
        final found = <String>[];
        await _walk(root, maxDepth: 8, isCancelled: ctx.isCancelled,
            onEntity: (entity) async {
          final name = entity.path.split('/').last.toLowerCase();
          if (name.contains(query)) {
            if (entity is Directory) {
              found.add('${entity.path}/');
            } else {
              final stat = await entity.stat();
              found.add('${entity.path}  (${_humanSize(stat.size)})');
            }
          }
          return found.length < maxResults;
        });
        if (found.isEmpty) {
          return ToolResult.ok('No match for "$query" under $root');
        }
        return ToolResult.ok(_cap(
            '${found.length} matches under $root\n${found.join('\n')}', 12000));
      },
    ),
    ToolDef(
      name: 'grep_files',
      description:
          'Search text inside files (regex, case-insensitive) under a folder.',
      parameters: _obj({
        'pattern': _str('Regex or literal text'),
        'root': _str('Folder to search, default ~'),
        'max_results': _int('Default 60, max 200', min: 1, max: 200),
      }, [
        'pattern'
      ]),
      run: (args, ctx) async {
        final patternText = args['pattern'] as String;
        final root =
            resolvePath(args['root'] as String? ?? '~', ctx.storageRoot);
        final maxResults =
            ((args['max_results'] as num?)?.toInt() ?? 60).clamp(1, 200);
        final guard = await _storageGuard(ctx, root);
        if (guard != null) return guard;
        RegExp regex;
        try {
          regex = RegExp(patternText, caseSensitive: false);
        } catch (e) {
          return ToolResult.error('Bad regex: $e');
        }
        final hits = <String>[];
        await _walk(root, maxDepth: 8, isCancelled: ctx.isCancelled,
            onEntity: (entity) async {
          if (!_textExtensions.contains(_ext(entity.path))) return true;
          final stat = await entity.stat();
          if (stat.size > 2 * 1024 * 1024) return true;
          String text;
          try {
            text = utf8.decode(await File(entity.path).readAsBytes(),
                allowMalformed: true);
          } catch (_) {
            return true;
          }
          final lines = text.split('\n');
          for (var i = 0; i < lines.length; i++) {
            if (regex.hasMatch(lines[i])) {
              final preview = lines[i].length > 160
                  ? '${lines[i].substring(0, 160)}...'
                  : lines[i];
              hits.add('${entity.path}:${i + 1}: ${preview.trim()}');
              if (hits.length >= maxResults) return false;
            }
          }
          return true;
        });
        if (hits.isEmpty) {
          return ToolResult.ok('No matches for "$patternText" under $root');
        }
        return ToolResult.ok(_cap(hits.join('\n'), 14000));
      },
    ),
    ToolDef(
      name: 'list_media',
      description:
          'List recent photos, videos or audio from the gallery (newest first). '
          'Returns content:// URIs that view_image accepts.',
      parameters: _obj({
        'kind': _enum('Media type', ['image', 'video', 'audio']),
        'limit': _int('Default 40, max 200', min: 1, max: 200),
      }),
      run: (args, ctx) async {
        final kind = args['kind'] as String? ?? 'image';
        final limit = ((args['limit'] as num?)?.toInt() ?? 40).clamp(1, 200);
        try {
          final items = await Device.media(kind: kind, limit: limit);
          if (items.isEmpty) {
            return ToolResult.ok('No $kind items in the gallery.');
          }
          final buffer =
              StringBuffer('${items.length} $kind items (newest first)\n');
          for (final item in items) {
            final date = DateTime.fromMillisecondsSinceEpoch(
                (item['date'] as num?)?.toInt() ?? 0);
            buffer.writeln(
                '${_stamp(date)}  ${_humanSize((item['size'] as num?)?.toInt() ?? 0).padLeft(9)}  '
                '${item['name']}  album=${item['album']}  ${item['uri']}');
          }
          return ToolResult.ok(_cap(buffer.toString(), 14000));
        } on DeviceException catch (e) {
          return ToolResult.error(e.message);
        }
      },
    ),
    ToolDef(
      name: 'view_image',
      description:
          'Look at an image: a file path or a content:// URI from list_media. '
          'The image is attached to the conversation so you can actually see it.',
      parameters: _obj({'path': _str('File path or content:// URI')}, ['path']),
      run: (args, ctx) async {
        if (!ctx.settings.vision) {
          return ToolResult.error(
            'The selected model is marked as text-only, so images are not sent. '
            'Switch to a vision model in Settings and turn on "Model sees images".',
          );
        }
        final raw = args['path'] as String;
        final path = raw.startsWith('content://')
            ? raw
            : resolvePath(raw, ctx.storageRoot);
        if (!raw.startsWith('content://')) {
          final guard = await _storageGuard(ctx, path);
          if (guard != null) return guard;
        }
        try {
          final encoded = await Device.encodeImage(path);
          final base64 = encoded['base64'] as String? ?? '';
          if (base64.isEmpty) {
            return ToolResult.error('Could not read image: $path');
          }
          return ToolResult(
            'Attached: $path (${encoded['width']}x${encoded['height']}, '
            'sent at ${encoded['scaledWidth']}x${encoded['scaledHeight']}). Look at the image.',
            images: [Attachment(base64: base64, label: path.split('/').last)],
          );
        } on DeviceException catch (e) {
          return ToolResult.error(e.message);
        }
      },
    ),
    ToolDef(
      name: 'ui_find',
      description: 'Find on-screen elements whose text or description contains a phrase. '
          'Returns matches with exact bounds. Use this instead of screen_ui when you already '
          'know what the label says: one call instead of a tree dump plus reasoning.',
      parameters: _obj({
        'text': _str('Phrase to look for, case-insensitive'),
        'max': _int('Max matches, default 10', min: 1, max: 30),
      }, ['text']),
      run: (args, ctx) async {
        try {
          final raw = await Device.findUi(
            args['text'] as String,
            max: ((args['max'] as num?)?.toInt() ?? 10).clamp(1, 30),
          );
          final list = jsonDecode(raw) as List;
          if (list.isEmpty) return ToolResult.ok('No match for "${args['text']}".');
          final lines = <String>[];
          for (final item in list) {
            final map = item as Map;
            final bounds = map['bounds'] as List;
            final flags = [
              if (map['clickable'] == true) 'tap',
              if (map['editable'] == true) 'edit',
            ].join(' ');
            lines.add(
              '${map['text']} — ${map['class']} '
              '[${bounds[0]},${bounds[1]}][${bounds[2]},${bounds[3]}]'
              '${flags.isEmpty ? '' : ' $flags'}',
            );
          }
          return ToolResult.ok(lines.join('\n'));
        } on DeviceException catch (e) {
          return ToolResult.error(e.message);
        }
      },
    ),
    ToolDef(
      name: 'ui_tap_text',
      description: 'Find an element by its text and tap it in one call — '
          'semantically (the accessibility click action), not by injecting a '
          'pixel tap, so it lands on the right thing even when the bounds '
          'moved. Fails if nothing matches, so you see the miss instead of '
          'tapping blind.',
      parameters: _obj({
        'text': _str('Visible label to tap'),
        'index': _int('Which match, default 0', min: 0),
      }, ['text']),
      run: (args, ctx) async {
        try {
          final result = await Device.tapUiText(
            args['text'] as String,
            index: ((args['index'] as num?)?.toInt() ?? 0).clamp(0, 19),
          );
          if (result['ok'] != true) {
            return ToolResult.error(
                result['reason'] as String? ?? 'Tap failed.');
          }
          return ToolResult.ok(
              'Tapped via the click action (${result['detail']}).');
        } on DeviceException catch (e) {
          return ToolResult.error(e.message);
        }
      },
    ),
    ToolDef(
      name: 'ui_scroll_to',
      description: 'Scroll the current list until an element whose text matches appears, then '
          'return it with bounds. The whole search runs on the phone: one call instead of '
          'swipe + screen_ui per screen.',
      parameters: _obj({
        'text': _str('Visible label to find'),
        'max_swipes': _int('Screens to try, default 6, max 30', min: 1, max: 30),
        'direction': _enum('forward or back', ['forward', 'back']),
      }, ['text']),
      run: (args, ctx) async {
        try {
          final raw = await Device.scrollTo(
            args['text'] as String,
            maxSwipes: ((args['max_swipes'] as num?)?.toInt() ?? 6).clamp(1, 30),
            forward: args['direction'] != 'back',
          );
          return _uiTrace(raw,
              miss: 'nothing says "${args['text']}".');
        } on DeviceException catch (e) {
          return ToolResult.error(e.message);
        }
      },
    ),
    ToolDef(
      name: 'ui_wait_for',
      description: 'Wait until an element with this text exists, polling the accessibility '
          'tree. Cheaper and faster than wait + screen_ui: use it right after a tap that '
          'should open a specific screen.',
      parameters: _obj({
        'text': _str('Label that should appear'),
        'timeout_s': _int('Seconds to wait, default 5, max 30', min: 1, max: 30),
      }, ['text']),
      run: (args, ctx) async {
        try {
          final raw = await Device.waitFor(
            args['text'] as String,
            timeoutMs:
                ((args['timeout_s'] as num?)?.toInt() ?? 5).clamp(1, 30) * 1000,
          );
          return _uiTrace(raw,
              miss: '"${args['text']}" never appeared within the timeout.');
        } on DeviceException catch (e) {
          return ToolResult.error(e.message);
        }
      },
    ),
    ToolDef(
      name: 'ui_hash',
      description: 'A short revision hash of the visible screen text and bounds. '
          'Compare two hashes to know whether anything changed without dumping the tree.',
      parameters: _obj({}),
      run: (args, ctx) async {
        try {
          return ToolResult.ok(await Device.screenHash());
        } on DeviceException catch (e) {
          return ToolResult.error(e.message);
        }
      },
    ),
    ToolDef(
      name: 'ui_do',
      description: 'Run a whole sequence of screen actions in one call, then '
          'report what happened. Use this for any screen task with two or more '
          'steps: the whole sequence runs without a model turn between taps.\n'
          'steps is a JSON array; each item is one action. Ref form (refs come '
          'from ui_snapshot, pass its snapshot id):\n'
          '  {"tap":"n3"}                        tap that element\n'
          '  {"type":"n7","text":"hello"}        replace the field\'s text '
          '(add "clear":true to empty it first)\n'
          '  {"scroll":"n5","direction":"forward"}   or "backward"\n'
          '  {"toggle":"n9"}                     flip a switch or checkbox\n'
          '  {"longPress":"n3"}\n'
          '  {"openApp":"com.whatsapp"}          package name or label\n'
          '  {"press":"back"}                    back/home/recents/'
          'notifications/enter/delete\n'
          'Pixel/label form (no snapshot needed):\n'
          '  {"op":"tapText","text":"Settings"}  {"op":"tap","x":540,"y":1200}\n'
          '  {"op":"scrollTo","text":"About"}  {"op":"waitFor","text":"Network"}\n'
          '  {"op":"type","text":"hi"} (focused field)  {"op":"swipe","x1":540,'
          '"y1":1700,"x2":540,"y2":700}  {"op":"sleep","ms":600}\n'
          '  {"op":"find","text":"Save"}  {"op":"openApp","query":"Settings"}\n'
          'Every ref is resolved against the live screen right before it runs. '
          'A stale or ambiguous ref stops the run immediately with '
          'STALE_TARGET or AMBIGUOUS_TARGET plus the current candidates — '
          're-plan from the returned snapshot, never retry the same ref. '
          'The result ends with a fresh snapshot, so the next batch needs no '
          'extra read. Add "optional":true to a pixel/label step whose miss '
          'should not stop the run.',
      parameters: _obj({
        'steps': _str('JSON array of steps, e.g. [{"tap":"n3"},{"press":"back"}]'),
        'snapshotId': _str('The ui_snapshot id the refs (n3) belong to'),
      }, ['steps']),
      run: (args, ctx) async {
        final raw = args['steps'];
        List<UiStep> steps;
        try {
          steps = parseUiSteps(raw as String);
        } on FormatException catch (e) {
          return ToolResult.error(e.message);
        } on StepError catch (e) {
          return ToolResult.error(e.toString());
        }
        if (ctx.isCancelled()) return ToolResult.ok('Run cancelled.');

        // Pure pixel/label batches go to the native runner in one call;
        // anything with refs (or an app launch) runs through the resolver.
        final allLegacy =
            steps.every((s) => s.legacy && s.action != 'openApp');
        if (allLegacy) {
          try {
            final result = await Device.runSteps(jsonEncode(steps
                .map((s) => s.params)
                .toList()));
            return _uiStepsTrace(result);
          } on DeviceException catch (e) {
            return ToolResult.error(e.message);
          }
        }

        if (steps.any((s) => s.needsSnapshot)) {
          final wantedId = args['snapshotId'] as String?;
          final cached = SnapshotCache.take(wantedId);
          if (cached == null) {
            final latest = SnapshotCache.last();
            return ToolResult.error(
              wantedId != null && latest != null
                  ? 'Unknown snapshot id "$wantedId" — the live snapshot is '
                      '${latest.id}. Take a fresh ui_snapshot and re-read the refs.'
                  : 'No usable snapshot (none cached, or older than 60 s). '
                      'Call ui_snapshot first, then pass its refs.',
            );
          }
          return _runUiDoBatch(steps, cached, ctx);
        }
        // No ref steps (compact press/openApp or a mixed batch): the snapshot
        // is never read, the resolver loop only touches it for refs.
        return _runUiDoBatch(steps, null, ctx);
      },
    ),
    ToolDef(
      name: 'start_screen_control',
      description:
          'Start an explicit screen-control session: the bottom bar appears showing '
          'your recent actions, with a Stop button for the user. Required before any '
          'ui_*, tap, swipe, type, press or screenshot tool works. Call '
          'stop_screen_control when the screen task is done.',
      parameters: _obj({}),
      run: (args, ctx) async {
        if (ctx.screenSession) {
          return ToolResult.ok('Screen control is already started.');
        }
        bool started;
        try {
          started = await Device.startControlSession();
        } on DeviceException catch (e) {
          return ToolResult.error('Could not start screen control: ${e.message}');
        }
        if (!started) {
          // No live accessibility instance right now (MIUI rebind gap). The
          // native side remembers the request and replays it on reconnect,
          // but gestures would fail until then — say so, and do NOT mark the
          // session started here, or a retry would be refused as a duplicate.
          return ToolResult.error(
            'Screen control service is reconnecting. Call start_screen_control again in a moment.',
          );
        }
        ctx.screenSession = true;
        ctx.stayedInApp = false;
        final status = await Device.accessibilityStatus();
        return ToolResult.ok(
          'Screen control started (connected: ${status['connected'] == true}). '
          'The user can Stop you from the bottom bar at any time; stopping brings this app to the front.',
        );
      },
    ),
    ToolDef(
      name: 'stop_screen_control',
      description:
          'End the screen-control session and hide the bottom bar. Call this when '
          'the screen task is finished. Set return_to_chat=false when leaving '
          'the user in the opened app to watch, listen, navigate, or keep using '
          'it; leave true (default) when they need to read your answer in chat, '
          'answer a follow-up question, or do not need to stay on that screen.',
      parameters: _obj({
        'return_to_chat': _bool(
          'Bring Mobile Agent back to the foreground (default true). Set false '
          'to leave the user in the current app when they want to watch, '
          'listen, navigate, or keep using it (e.g. YouTube, Maps, a screen '
          'they asked to open). Leave true when they need to read your answer '
          'in chat, answer a follow-up question, or do not need to stay on '
          'that screen.',
        ),
      }),
      run: (args, ctx) async {
        final rawHint = args['return_to_chat'];
        final hint = rawHint is bool ? rawHint : null;
        final bringToFront = ctx.settings.returnToChatMode
            .shouldBringToFront(agentHint: hint);
        final wasActive = ctx.screenSession;
        ctx.screenSession = false;
        ctx.stayedInApp = wasActive && !bringToFront;
        await Device.stopControlSession(bringToFront: bringToFront);
        if (wasActive && !bringToFront) {
          return ToolResult.ok(
            'Screen control stopped (staying in current app). Keep your final '
            'confirmation to one short sentence — it will also show as a brief toast.',
          );
        }
        return ToolResult.ok('Screen control stopped.');
      },
    ),
    ToolDef(
      name: 'drive_screen_control',
      description:
          'Run a whole primitive sequence in ONE call, natively, with no model '
          'round-trips between steps: tapText, waitFor, scrollTo, type, press, '
          'swipe, tap, find, sleep, openApp. Stops at the first failed step '
          '(mark a step "optional":true to continue past a miss) and returns the '
          'trace plus a fresh snapshot. Prefer this for known flows (open the '
          'drawer → Settings → Connections → tap add) over snapshot/step narration '
          'across many turns. Requires start_screen_control first.',
      parameters: _obj({
        'steps': _str(
            'JSON array like [{"op":"tapText","text":"Settings"},{"op":"waitFor","text":"Connections"},{"op":"tapText","text":"Connections"}]'),
      }, ['steps']),
      run: (args, ctx) async {
        final raw = (args['steps'] as String?)?.trim() ?? '';
        if (raw.isEmpty) return ToolResult.error('steps is required');
        Object? decoded;
        try {
          decoded = jsonDecode(raw);
        } catch (_) {
          return ToolResult.error('steps must be a JSON array');
        }
        if (decoded is! List || decoded.isEmpty) {
          return ToolResult.error('steps must be a non-empty JSON array');
        }
        if (decoded.length > 30) {
          return ToolResult.error('Too many steps (max 30 per drive). Split the flow.');
        }
        final trace = <String>[];
        var failed = false;
        List<dynamic> chunk = [];
        Future<bool> flush() async {
          if (chunk.isEmpty) return true;
          final res = await Device.runSteps(jsonEncode(chunk));
          chunk = [];
          Object? parsed;
          try {
            parsed = jsonDecode(res);
          } catch (_) {}
          if (parsed is Map) {
            final steps = parsed['trace'];
            if (steps is List) {
              for (final s in steps) {
                if (s is Map) trace.add('${s['op']}: ${s['detail'] ?? ''}');
              }
            }
            return parsed['ok'] == true;
          }
          trace.add(res);
          return res.contains('"ok":true');
        }

        for (final step in decoded) {
          if (ctx.isCancelled()) {
            trace.add('cancelled');
            failed = true;
            break;
          }
          if (step is Map && step['op'] == 'openApp') {
            if (!await flush()) {
              failed = true;
              break;
            }
            final app = (step['app'] ??
                    step['query'] ??
                    step['text'] ??
                    step['package'] ??
                    '')
                .toString();
            final optional = step['optional'] == true;
            try {
              final r = await Device.openApp(app);
              trace.add('openApp $app: opened=${r['ok'] == true}');
              if (r['ok'] != true && !optional) {
                failed = true;
                break;
              }
            } on DeviceException catch (e) {
              trace.add('openApp $app: ${e.message}');
              if (!optional) {
                failed = true;
                break;
              }
            }
            continue;
          }
          chunk.add(step);
        }
        if (!failed && !await flush()) failed = true;

        final header = failed
            ? 'drive stopped at step ${trace.length} of ${decoded.length}'
            : 'drive completed ${decoded.length} step(s)';
        String snapshotText = '';
        try {
          final cap = await Device.captureUi();
          if (cap['ok'] == true) {
            final snap =
                snapshotFromCapture(cap, displayId: SnapshotCache.nextId());
            SnapshotCache.put(snap);
            snapshotText = '\n${formatSnapshot(snap)}';
          }
        } catch (_) {}
        final body = '$header\n${trace.join('\n')}$snapshotText';
        return failed ? ToolResult(body, isError: true) : ToolResult.ok(body);
      },
    ),
    ToolDef(
      name: 'ui_snapshot',
      description: 'Read the screen as short numbered lines: '
          '`n3  Button   "Search"  id=search  enabled`. Every interactive or '
          'labelled element gets a ref (n3) that ui_do acts on directly '
          '({"tap":"n3"}). This is the primary way to read a screen — far '
          'cheaper than a screenshot and precise about what is tappable.\n'
          'The refs belong to the snapshot id in the header (screen n42 …) and '
          'stay valid for 60 s. If the header says truncated=true, call again '
          'with after="n<last ref>" for the rest. Set bounds=true when you '
          'need pixel coordinates for a pixel tap.',
      parameters: _obj({
        'bounds': _bool('Append [l,t][r,b] bounds to every line'),
        'after': _str('Continue a truncated snapshot after this ref, e.g. "n12"'),
        'snapshot_id': _str('The snapshot id to continue (used with after)'),
      }),
      run: (args, ctx) async {
        final after = args['after'] as String?;
        final wantedId = args['snapshot_id'] as String?;
        final bounds = args['bounds'] == true;
        if (after != null && after.isNotEmpty) {
          final cached = SnapshotCache.take(wantedId);
          if (cached != null) {
            return ToolResult.ok(
                formatSnapshot(cached, bounds: bounds, after: after));
          }
          // Expired or unknown: fall through to a fresh capture and say so.
          try {
            final cap = await Device.captureUi();
            if (cap['ok'] != true) {
              return ToolResult.error(
                  cap['reason'] as String? ?? 'No active window.');
            }
            final snap =
                snapshotFromCapture(cap, displayId: SnapshotCache.nextId());
            SnapshotCache.put(snap);
            return ToolResult.ok(
                '(the previous snapshot expired — this is a fresh capture)\n'
                '${formatSnapshot(snap, bounds: bounds)}');
          } on DeviceException catch (e) {
            return ToolResult.error(e.message);
          }
        }
        try {
          final cap = await Device.captureUi();
          if (cap['ok'] != true) {
            return ToolResult.error(
                cap['reason'] as String? ?? 'No active window.');
          }
          final snap = snapshotFromCapture(cap, displayId: SnapshotCache.nextId());
          SnapshotCache.put(snap);
          return ToolResult.ok(formatSnapshot(snap, bounds: bounds));
        } on DeviceException catch (e) {
          return ToolResult.error(e.message);
        }
      },
    ),
    ToolDef(
      name: 'tap_sequence',
      description: 'Tap several points in one call with a delay between them. '
          'Use it for multi-step forms instead of one call per tap.',
      parameters: _obj({
        'points': _str('JSON array like [{"x":100,"y":200},{"x":100,"y":400}]'),
        'delay_ms': _int('Delay between taps, default 350', min: 50, max: 3000),
      }, ['points']),
      run: (args, ctx) async {
        List<dynamic> points;
        try {
          points = jsonDecode(args['points'] as String) as List;
        } catch (e) {
          return ToolResult.error('points must be a JSON array: $e');
        }
        final delay = ((args['delay_ms'] as num?)?.toInt() ?? 350).clamp(50, 3000);
        try {
          for (final point in points) {
            if (ctx.isCancelled()) break;
            final map = point as Map;
            await Device.tap(
              (map['x'] as num).toDouble(),
              (map['y'] as num).toDouble(),
            );
            await Future<void>.delayed(Duration(milliseconds: delay));
          }
          return ToolResult.ok('Tapped ${points.length} points');
        } on DeviceException catch (e) {
          return ToolResult.error(e.message);
        }
      },
    ),
    ToolDef(
      name: 'screenshot',
      description:
          'Capture what is on screen right now as an image you can see. '
          'Use it to check the result of taps or to read things the UI dump misses.',
      parameters: _obj({}),
      run: (args, ctx) async {
        if (!ctx.settings.vision) {
          return ToolResult.error(
            'The selected model is marked as text-only, so screenshots are not sent. '
            'Use screen_ui, or switch to a vision model in Settings.',
          );
        }
        try {
          final shot = await Device.screenshot();
          final base64 = shot['base64'] as String? ?? '';
          if (base64.isEmpty) {
            return ToolResult.error('Screenshot came back empty.');
          }
          return ToolResult(
            'Screenshot of the current screen (${shot['width']}x${shot['height']}).',
            images: [Attachment(base64: base64, label: 'screenshot')],
          );
        } on DeviceException catch (e) {
          return ToolResult.error(e.message);
        }
      },
    ),
    ToolDef(
      name: 'screen_ui',
      description:
          'Raw accessibility tree dump (class, text, id, bounds, actions) of '
          'the screen in front. Debugging tool: when ui_snapshot lines do not '
          'explain a weird layout, this shows everything, including decorative '
          'nodes. For acting, prefer ui_snapshot + ui_do refs.',
      parameters: _obj({'max_nodes': _int('Default 200', min: 20, max: 600)}),
      run: (args, ctx) async {
        try {
          final tree = await Device.ui(
              maxNodes:
                  ((args['max_nodes'] as num?)?.toInt() ?? 200).clamp(20, 600));
          return ToolResult.ok(_cap(tree, 8000));
        } on DeviceException catch (e) {
          return ToolResult.error(e.message);
        }
      },
    ),
    ToolDef(
      name: 'ui_dump',
      description:
          'Alias of screen_ui: the raw accessibility tree dump for debugging '
          'what ui_snapshot shows too compactly. Not for acting — use '
          'ui_snapshot refs with ui_do instead.',
      parameters: _obj({'max_nodes': _int('Default 200', min: 20, max: 600)}),
      run: (args, ctx) async {
        try {
          final tree = await Device.ui(
              maxNodes:
                  ((args['max_nodes'] as num?)?.toInt() ?? 200).clamp(20, 600));
          return ToolResult.ok(_cap(tree, 8000));
        } on DeviceException catch (e) {
          return ToolResult.error(e.message);
        }
      },
    ),
    ToolDef(
      name: 'tap',
      description:
          'Tap the screen at pixel coordinates taken from screen_ui bounds.',
      parameters: _obj({
        'x': _int('X pixel'),
        'y': _int('Y pixel'),
      }, [
        'x',
        'y'
      ]),
      run: (args, ctx) async {
        final x = (args['x'] as num).toDouble();
        final y = (args['y'] as num).toDouble();
        try {
          final ok = await Device.tap(x, y);
          return ToolResult.ok(ok
              ? 'Tapped ${x.toInt()},${y.toInt()}'
              : 'Tap was not accepted (screen off or locked?).');
        } on DeviceException catch (e) {
          return ToolResult.error(e.message);
        }
      },
    ),
    ToolDef(
      name: 'long_press',
      description: 'Press and hold at pixel coordinates.',
      parameters:
          _obj({'x': _int('X pixel'), 'y': _int('Y pixel')}, ['x', 'y']),
      run: (args, ctx) async {
        try {
          final ok = await Device.longPress(
              (args['x'] as num).toDouble(), (args['y'] as num).toDouble());
          return ToolResult.ok(ok ? 'Held' : 'Gesture was not accepted.');
        } on DeviceException catch (e) {
          return ToolResult.error(e.message);
        }
      },
    ),
    ToolDef(
      name: 'swipe',
      description:
          'Swipe or scroll from one point to another. Swipe up to scroll down the page.',
      parameters: _obj({
        'x1': _int('Start X'),
        'y1': _int('Start Y'),
        'x2': _int('End X'),
        'y2': _int('End Y'),
        'duration_ms': _int('Default 300', min: 80, max: 4000),
      }, [
        'x1',
        'y1',
        'x2',
        'y2'
      ]),
      run: (args, ctx) async {
        try {
          final ok = await Device.swipe(
            (args['x1'] as num).toDouble(),
            (args['y1'] as num).toDouble(),
            (args['x2'] as num).toDouble(),
            (args['y2'] as num).toDouble(),
            durationMs: ((args['duration_ms'] as num?)?.toInt() ?? 300),
          );
          return ToolResult.ok(ok ? 'Swiped' : 'Gesture was not accepted.');
        } on DeviceException catch (e) {
          return ToolResult.error(e.message);
        }
      },
    ),
    ToolDef(
      name: 'type_text',
      description:
          'Replace the text of the focused input field only. Tap the field '
          'first (ui_do {"tap":"n7"} from a ui_snapshot), or send {"type":"n7",'
          '"text":"..."} in a ui_do batch to target it by ref.',
      parameters: _obj({
        'text': _str('Text to put in the field'),
        'submit': _bool('Press enter after typing'),
      }, [
        'text'
      ]),
      run: (args, ctx) async {
        try {
          final result = await Device.typeText(args['text'] as String,
              submit: args['submit'] as bool? ?? false);
          if (result['ok'] != true) {
            return ToolResult.error(
                result['reason'] as String? ?? 'Could not type.');
          }
          return ToolResult.ok('Typed ${(args['text'] as String).length} chars'
              '${result['submitted'] == true ? ', submitted' : ''}.');
        } on DeviceException catch (e) {
          return ToolResult.error(e.message);
        }
      },
    ),
    ToolDef(
      name: 'press',
      description:
          'System key: back, home, recents, notifications, enter, or delete (one char backspace).',
      parameters: _obj({
        'key': _enum('Which key',
            ['back', 'home', 'recents', 'notifications', 'enter', 'delete']),
      }, [
        'key'
      ]),
      run: (args, ctx) async {
        try {
          final ok = await Device.press(args['key'] as String);
          return ToolResult.ok(
              ok ? 'Pressed ${args['key']}' : 'Key was not accepted.');
        } on DeviceException catch (e) {
          return ToolResult.error(e.message);
        }
      },
    ),
    ToolDef(
      name: 'open_app',
      description: 'Open an app by package name or by (part of) its label.',
      parameters: _obj({'query': _str('Package name or app label')}, ['query']),
      run: (args, ctx) async {
        try {
          final result = await Device.openApp(args['query'] as String);
          return ToolResult.ok('Opened ${result['package']}');
        } on DeviceException catch (e) {
          return ToolResult.error(e.message);
        }
      },
    ),
    ToolDef(
      name: 'calendar',
      description:
          'The phone calendar, one tool: action=upcoming lists the next '
          'days (days/max), action=search finds events by title words '
          '(query, days/max), action=list shows calendars to choose from, '
          'action=create adds an event (title/start/end ISO 8601, optional '
          'description/location/allDay/timeZone; calendar name required; asks first), '
          'action=delete removes one event by id from search results '
          '(asks first). Google calendars with guests/reminders: use_mcp.',
      parameters: _obj({
        'action': _enum('What to do', ['upcoming', 'search', 'list', 'create', 'delete']),
        'query': _str('search: words in the event title'),
        'days': _int('upcoming/search: days ahead', min: 1, max: 366),
        'max': _int('upcoming/search: max events', min: 1, max: 100),
        'title': _str('create: event title'),
        'start': _str('create: start ISO 8601, e.g. 2026-12-12T09:00:00 (or a date when allDay)'),
        'end': _str('create: end ISO 8601 (optional: +1 hour, or +1 day allDay)'),
        'description': _str('create: optional notes'),
        'location': _str('create: optional location'),
        'allDay': _bool('create: all-day event; start/end are calendar dates'),
        'timeZone': _str('create: optional IANA timezone id, e.g. Asia/Jerusalem'),
        'calendar': _str('Calendar display name from action=list. Required for upcoming/search/create/delete.'),
        'eventId': _str('delete: event id from search results ([id N])'),
      }, [
        'action'
      ]),
      run: (args, ctx) async {
        final action = (args['action'] as String? ?? '').trim();
        if ((action == 'upcoming' ||
                action == 'search' ||
                action == 'create' ||
                action == 'delete') &&
            (args['calendar'] as String? ?? '').trim().isEmpty) {
          return ToolResult.error(
              'calendar is required for $action — call action=list to see calendar names');
        }
        switch (action) {
          case 'upcoming':
            return _calendar(args, defaultDays: 7);
          case 'search':
            return _calendar(args, defaultDays: 30);
          case 'list':
            return _listCalendars(ctx);
          case 'create':
            return _createCalendarEvent(args, ctx);
          case 'delete':
            return _deleteCalendarEvent(args, ctx);
        }
        return ToolResult.error(
            'action must be one of: upcoming, search, list, create, delete');
      },
    ),
    ToolDef(
      name: 'list_apps',
      description:
          'List installed apps (label + package). Filter with a query.',
      parameters: _obj({'query': _str('Optional filter')}),
      run: (args, ctx) async {
        try {
          final apps =
              await Device.listApps(query: args['query'] as String? ?? '');
          if (apps.isEmpty) return ToolResult.ok('No matching apps.');
          final lines = [
            for (final app in apps.take(150))
              '${app['label']}  (${app['package']})',
          ];
          return ToolResult.ok('${apps.length} apps\n${lines.join('\n')}');
        } on DeviceException catch (e) {
          return ToolResult.error(e.message);
        }
      },
    ),
    ToolDef(
      name: 'clipboard',
      description: 'Read the clipboard, or write text into it.',
      parameters: _obj({
        'action': _enum('get or set', ['get', 'set']),
        'text': _str('Text for set'),
      }, [
        'action'
      ]),
      run: (args, ctx) async {
        try {
          if (args['action'] == 'set') {
            final writeGuard = _writeGuard(ctx);
            if (writeGuard != null) return writeGuard;
            final setText = args['text'] as String? ?? '';
            final ok = await ctx.ask(
              'Copy to clipboard?',
              setText.length > 200 ? '${setText.substring(0, 200)}…' : setText,
              flagged: false,
            );
            if (!ok) return ToolResult.ok('Cancelled by the user.');
            await Device.clipboard(action: 'set', text: setText);
            return ToolResult.ok('Copied to clipboard.');
          }
          final result = await Device.clipboard();
          if (result['ok'] != true) {
            return ToolResult.error(
                result['reason'] as String? ?? 'Could not read the clipboard.');
          }
          final text = result['text'] as String? ?? '';
          return ToolResult.ok(
              text.isEmpty ? 'Clipboard is empty.' : 'Clipboard:\n$text');
        } on DeviceException catch (e) {
          return ToolResult.error(e.message);
        }
      },
    ),
    ToolDef(
      name: 'device_info',
      description:
          'Phone model, Android version, screen size, storage, battery, network, permission state.',
      parameters: _obj({}),
      run: (args, ctx) async {
        try {
          final info = await Device.deviceInfo();
          final total = (info['storageTotal'] as num?)?.toInt() ?? 0;
          final free = (info['storageFree'] as num?)?.toInt() ?? 0;
          return ToolResult.ok([
            '${info['manufacturer']} ${info['model']} — Android ${info['android']} (API ${info['sdk']})',
            'screen: ${info['screenWidth']}x${info['screenHeight']} px, density ${info['density']}',
            'storage root: ${info['storageRoot']}',
            'storage: ${_humanSize(free)} free of ${_humanSize(total)}',
            'battery: ${info['battery']}%${info['charging'] == true ? ' charging' : ''}, network: ${info['network']}',
            'all files access: ${info['allFiles']}, screen control: ${info['accessibility']}'
                '${info['accessibilityConnected'] == true ? ' (connected)' : ' (NOT connected — tap repair in the app)'}',
            'termux: ${info['termux'] == true ? (info['termuxReady'] == true ? 'installed (run_command ready)' : 'installed (run_command not granted yet — see Settings > Tools)') : 'not installed (no shell, no python; JS via web_eval still works)'}',
            'root: ${info['root'] == true ? 'present' : 'absent'}',
          ].join('\n'));
        } on DeviceException catch (e) {
          return ToolResult.error(e.message);
        }
      },
    ),
    ToolDef(
      name: 'wait',
      description: 'Wait for the UI to settle before the next action.',
      parameters: _obj({'seconds': _num('Seconds, max 10')}, ['seconds']),
      run: (args, ctx) async {
        final seconds =
            ((args['seconds'] as num?)?.toDouble() ?? 1).clamp(0.2, 10.0);
        await Future<void>.delayed(
            Duration(milliseconds: (seconds * 1000).round()));
        return ToolResult.ok('Waited ${seconds.toStringAsFixed(1)}s');
      },
    ),
    ToolDef(
      name: 'fetch_url',
      description:
          'Fetch a web page or API response over HTTPS and return readable text. '
          'Use it to read docs, articles, issues or search results. '
          'For pages that need a login or heavy JavaScript, drive the browser app instead.',
      parameters: _obj({
        'url': _str('http(s) URL'),
        'max_chars': _int('Default 8000, max 20000', min: 500, max: 20000),
      }, [
        'url'
      ]),
      run: (args, ctx) async {
        final raw = (args['url'] as String).trim();
        final uri = Uri.tryParse(raw);
        if (uri == null ||
            !uri.hasScheme ||
            (uri.scheme != 'http' && uri.scheme != 'https')) {
          return ToolResult.error('Only http(s) URLs are supported.');
        }
        if (await _hostIsPrivate(uri.host)) {
          return ToolResult.error(
            'Refusing to fetch a loopback or private-network address. '
            'Open it in the phone browser and read the screen instead.',
          );
        }
        // Outbound request: confirm in Manual, classify host+path in Auto
        // (query deliberately excluded — that is where exfiltrated data
        // would ride, and the classifier does not need it to judge a fetch).
        final fetchOk = await ctx.ask(
          'Fetch web page?',
          '${uri.host}${uri.path}',
          flagged: false,
        );
        if (!fetchOk) return ToolResult.ok('Cancelled by the user.');
        final maxChars =
            ((args['max_chars'] as num?)?.toInt() ?? 8000).clamp(500, 20000);
        final client = HttpClient()
          ..connectionTimeout = const Duration(seconds: 20);
        try {
          // Manual redirects: every hop is re-validated, so a public URL
          // cannot bounce this fetcher onto the phone's LAN.
          var current = uri;
          HttpClientResponse response;
          var redirects = 0;
          while (true) {
            if (await _hostIsPrivate(current.host)) {
              return ToolResult.error(
                'Refusing to fetch a loopback or private-network address. '
                'Open it in the phone browser and read the screen instead.',
              );
            }
            final request = await client.getUrl(current);
            request.followRedirects = false;
            request.headers.set('user-agent', 'MobileAgent/1.0 (+android)');
            request.headers.set('accept',
                'text/html,application/json,text/plain;q=0.9,*/*;q=0.5');
            response =
                await request.close().timeout(const Duration(seconds: 30));
            if (response.statusCode < 300 || response.statusCode >= 400) {
              break;
            }
            final location = response.headers.value('location');
            await response.drain<void>();
            if (location == null) {
              return ToolResult.error(
                  'HTTP ${response.statusCode} (redirect without location) for $current');
            }
            if (++redirects > 5) {
              return ToolResult.error('Too many redirects for $raw');
            }
            final next = current.resolve(location);
            if (next.scheme != 'http' && next.scheme != 'https') {
              return ToolResult.error('Refusing redirect to a ${next.scheme} URL.');
            }
            current = next;
          }
          if (response.statusCode >= 400) {
            return ToolResult.error('HTTP ${response.statusCode} for $raw');
          }
          final bytes = <int>[];
          await for (final chunk in response) {
            bytes.addAll(chunk);
            if (bytes.length > 2 * 1024 * 1024) break;
          }
          final body = utf8.decode(bytes, allowMalformed: true);
          final type = response.headers.contentType?.mimeType ?? '';
          final isJson = type.contains('json');
          final text = isJson ? body : htmlToText(body);
          final title = RegExp(r'<title[^>]*>(.*?)</title>',
                      caseSensitive: false, dotAll: true)
                  .firstMatch(body)
                  ?.group(1)
                  ?.replaceAll(RegExp(r'\s+'), ' ')
                  .trim() ??
              '';
          final header = [
            if (title.isNotEmpty) 'title: $title',
            'url: $current',
            'type: ${type.isEmpty ? 'unknown' : type}',
          ].join('\n');
          return ToolResult.ok('$header\n\n${_cap(text, maxChars)}');
        } on SocketException catch (e) {
          return ToolResult.error('Network error: ${e.message}');
        } on TimeoutException {
          return ToolResult.error('The site did not answer in time.');
        } finally {
          client.close(force: false);
        }
      },
    ),
    ToolDef(
      name: 'web_open',
      description:
          'Open a page in the agent-owned browser (a hidden WebView with its own cookies, '
          'separate from the user browser). Use this instead of the phone UI for web work: it keeps '
          'running while the user is in other apps, and gives you a real DOM.',
      parameters:
          _obj({'url': _str('URL, https:// added if missing')}, ['url']),
      run: (args, ctx) async {
        try {
          final result = await Device.webOpen(args['url'] as String);
          return ToolResult.ok('Opened ${result['url'] ?? args['url']}');
        } on DeviceException catch (e) {
          return ToolResult.error(e.message);
        }
      },
    ),
    ToolDef(
      name: 'web_snapshot',
      description:
          'Read the current page: url, title, visible text, and an indexed list of links, '
          'buttons and form fields. Call it before clicking; the indices are what web_click wants.',
      parameters: _obj(
          {'max_chars': _int('Text cap, default 4000', min: 500, max: 12000)}),
      run: (args, ctx) async {
        try {
          final snap = await Device.webSnapshot();
          if (snap['ok'] != true) {
            return ToolResult.error(
                snap['error'] as String? ?? 'No page open.');
          }
          final maxChars =
              ((args['max_chars'] as num?)?.toInt() ?? 4000).clamp(500, 12000);
          final buffer = StringBuffer()
            ..writeln('url: ${snap['url']}')
            ..writeln('title: ${snap['title']}')
            ..writeln();
          final items = snap['items'] as String? ?? '[]';
          try {
            final list = jsonDecode(items) as List;
            if (list.isEmpty) {
              buffer.writeln('(no interactive elements)');
            } else {
              buffer.writeln('elements:');
              for (final raw in list) {
                final item = raw as Map;
                final kind =
                    item['type'] == null || (item['type'] as String).isEmpty
                        ? item['tag']
                        : '${item['tag']}[${item['type']}]';
                final label = (item['text'] as String? ?? '').isEmpty
                    ? '(no label)'
                    : item['text'];
                final href = (item['href'] as String? ?? '').isEmpty
                    ? ''
                    : ' -> ${item['href']}';
                buffer.writeln('  [${item['i']}] $kind "$label"$href');
              }
            }
          } catch (_) {}
          buffer
            ..writeln()
            ..writeln('text:')
            ..writeln(_cap(snap['text'] as String? ?? '', maxChars));
          return ToolResult.ok(_cap(buffer.toString(), 14000));
        } on DeviceException catch (e) {
          return ToolResult.error(e.message);
        }
      },
    ),
    ToolDef(
      name: 'web_click_text',
      description: 'Click the first link, button or field on the page whose text contains a phrase. '
          'One call instead of snapshot then click.',
      parameters: _obj({'text': _str('Visible text to click')}, ['text']),
      run: (args, ctx) async {
        final needle = jsonEncode((args['text'] as String).toLowerCase());
        // Click inside the page: the elements webClick enumerates are a
        // different list, so an index from this query would not match.
        final script =
            '(function(){var els=Array.prototype.slice.call(document.querySelectorAll('
            "'a,button,[role=button],input,summary'));"
            'for(var i=0;i<els.length;i++){var e=els[i];'
            'var l=(e.innerText||e.value||e.getAttribute("aria-label")||"").toLowerCase();'
            'if(l.indexOf($needle)>=0){e.scrollIntoView({block:"center"});e.click();return "clicked:"+i;}}'
            'return "miss";})()';
        try {
          final result = await Device.webEval(script);
          final value = (result['value'] as String? ?? '').trim();
          if (result['ok'] != true) {
            return ToolResult.error(
                result['error'] as String? ?? 'The page could not be read.');
          }
          if (value == 'miss') {
            return ToolResult.error('Nothing on the page says "${args['text']}".');
          }
          return ToolResult.ok('Clicked "${args['text']}". Read the page again to '
              'see what changed.');
        } on DeviceException catch (e) {
          return ToolResult.error(e.message);
        }
      },
    ),
    ToolDef(
      name: 'web_click',
      description: 'Click an element by the index from web_snapshot.',
      parameters: _obj({'index': _int('Element index', min: 0)}, ['index']),
      run: (args, ctx) async {
        try {
          final result = await Device.webClick((args['index'] as num).toInt());
          if (result['ok'] != true) {
            return ToolResult.error(
                result['error'] as String? ?? 'Click failed.');
          }
          return ToolResult.ok('Clicked ${args['index']}');
        } on DeviceException catch (e) {
          return ToolResult.error(e.message);
        }
      },
    ),
    ToolDef(
      name: 'web_type',
      description:
          'Type into a field by index from web_snapshot, replacing its value. '
          'Set submit to press Enter or submit the form.',
      parameters: _obj({
        'index': _int('Field index', min: 0),
        'text': _str('Text to enter'),
        'submit': _bool('Submit after typing'),
      }, [
        'index',
        'text'
      ]),
      run: (args, ctx) async {
        try {
          final result = await Device.webType(
            (args['index'] as num).toInt(),
            args['text'] as String,
            submit: args['submit'] as bool? ?? false,
          );
          if (result['ok'] != true) {
            return ToolResult.error(
                result['error'] as String? ?? 'Typing failed.');
          }
          return ToolResult.ok('Typed into ${args['index']}');
        } on DeviceException catch (e) {
          return ToolResult.error(e.message);
        }
      },
    ),
    ToolDef(
      name: 'web_eval',
      description:
          'Run a JavaScript expression inside the agent browser and return its value. '
          'Returns a string; JSON.stringify results when you need structure.',
      parameters: _obj({'script': _str('JavaScript expression')}, ['script']),
      run: (args, ctx) async {
        final script = args['script'] as String;
        // Identity/network/mutating scripts go through the permission gate.
        // Plain reads and pure computation (arithmetic, querySelector text
        // extraction, JSON shaping) skip it — they are web_eval's equivalent
        // of read_file. The generic Auto classifier cannot make this call:
        // its prompt defines running code of unknown origin as RISKY, so it
        // asked on everything (and asked again whenever it timed out). The
        // local pattern decides here instead, hard-flagged so a match asks
        // immediately without a classifier round-trip.
        if (_jsNeedsApproval(script)) {
          final ok = await ctx.ask(
            'Run JavaScript in the browser?',
            script.length > 200 ? '${script.substring(0, 200)}…' : script,
            flagged: true,
            hardFlagged: true,
          );
          if (!ok) return ToolResult.ok('Cancelled by the user.');
        }
        try {
          final result = await Device.webEval(script);
          if (result['ok'] != true) {
            return ToolResult.error(
                result['error'] as String? ?? 'Script failed.');
          }
          return ToolResult.ok(_cap(result['value'] as String? ?? '', 8000));
        } on DeviceException catch (e) {
          return ToolResult.error(e.message);
        }
      },
    ),
    ToolDef(
      name: 'web_close',
      description: 'Close the agent browser tab (cookies stay for next time).',
      parameters: _obj({}),
      run: (args, ctx) async {
        try {
          await Device.webClose();
          return ToolResult.ok('Closed');
        } on DeviceException catch (e) {
          return ToolResult.error(e.message);
        }
      },
    ),
    ToolDef(
      name: 'open_url',
      description:
          'Open a link in the real browser on the phone (a Custom Tab): full Chrome engine, '
          'the browser profile and its logins. Use this when the user wants to look at a page or '
          'carry on with a site. Use fetch_url instead when you only need the text.',
      parameters: _obj({
        'url': _str('http(s) URL'),
        'partial': _bool('Show as a bottom sheet over the app (default true)'),
      }, [
        'url'
      ]),
      run: (args, ctx) async {
        final url = (args['url'] as String).trim();
        final uri = Uri.tryParse(url);
        if (uri == null || !['http', 'https'].contains(uri.scheme)) {
          return ToolResult.error('Only http(s) URLs can be opened.');
        }
        try {
          await Device.openUrl(url, partial: args['partial'] as bool? ?? true);
          return ToolResult.ok('Opened $url in the browser.');
        } on DeviceException catch (e) {
          return ToolResult.error(e.message);
        }
      },
    ),
    ToolDef(
      name: 'run_command',
      description:
          'Run a shell command through Termux on the phone, headless: no screen, no taps. '
          'Gives you python3, pip, git, gcc, ffmpeg, unzip, sqlite3 and the Android build tools. '
          'Returns stdout, stderr and the exit code. Needs Termux installed with allow-external-apps=true. '
          'Output streams into the chat while the command runs; if the user moves it to the '
          'background, the tool returns at once and the completion note is added to the chat later. '
          'Every call needs a short title (3-6 words, e.g. "Install packaging"): it heads the '
          'live output in the chat and the completion note.',
      destructive: true,
      parameters: _obj({
        'command': _str('Shell command, run with bash -lc'),
        'title': _str('Short label, 3-6 words, shown while it runs'),
        'workdir': _str('Working directory inside Termux, default ~'),
        'timeout_s':
            _int('Seconds to wait, default 120, max 900', min: 5, max: 900),
      }, [
        'command',
        'title'
      ]),
      run: (args, ctx) async {
        final writeGuard = _writeGuard(ctx);
        if (writeGuard != null) return writeGuard;
        final command = (args['command'] as String).trim();
        if (command.isEmpty) return ToolResult.error('command is required');
        final title = (args['title'] as String?)?.trim() ?? '';
        if (title.isEmpty) {
          return ToolResult.error(
              'title is required: give a short label for this command');
        }
        final flagged = isDangerousCommand(command);
        final mustAsk = await PermissionGate.shouldAsk(
          ctx.settings,
          'Termux shell command: $title: $command',
          flaggedByPattern: flagged,
          hardFlagged: flagged,
          isCancelled: ctx.isCancelled,
        );
        if (ctx.isCancelled()) return ToolResult.ok('Run cancelled.');
        if (mustAsk) {
          final preview =
              command.length > 200 ? '${command.substring(0, 200)}…' : command;
          final ok = await ctx.confirm(
            flagged ? 'This looks destructive. Run it?' : 'Run in Termux?',
            preview,
          );
          if (!ok || ctx.isCancelled()) {
            return ToolResult.ok('Cancelled by the user.');
          }
        }
        final workdir = (args['workdir'] as String?)?.trim().isEmpty ?? true
            ? null
            : (args['workdir'] as String).trim();
        final timeoutSec =
            ((args['timeout_s'] as num?)?.toInt() ?? 120).clamp(5, 900);
        final detach = ctx.commandDetach;
        try {
          if (detach == null) {
            // No detach plumbing (tests, self-test, macro replays): the
            // plain bridge call, exactly the pre-streaming behaviour.
            final result = await Device.runCommand(command,
                workdir: workdir, timeoutSec: timeoutSec, title: title);
            return commandToolResult(result);
          }
          // Streamed run: the bridge future and the user's Move-to-background
          // race; whichever settles first ends the wait. The loser's late
          // completion stays attached and is simply dropped, so a bridge
          // error after a detach never surfaces as unhandled.
          final settled = Completer<void>();
          var bridgeValue = const <String, dynamic>{};
          Object? failure;
          int? detachedJobId;
          unawaited(
            Device.runCommand(command,
                    workdir: workdir,
                    timeoutSec: timeoutSec,
                    stream: true,
                    title: title)
                .then(
              (value) {
                bridgeValue = value;
                if (!settled.isCompleted) settled.complete();
              },
              onError: (Object error) {
                failure = error;
                if (!settled.isCompleted) settled.complete();
              },
            ),
          );
          unawaited(detach.future.then((jobId) {
            if (jobId != null && !settled.isCompleted) {
              detachedJobId = jobId;
              settled.complete();
            }
          }));
          await settled.future;
          if (detachedJobId != null) {
            return ToolResult.ok(
              'Command moved to background (job $detachedJobId). It keeps '
              'running in Termux; its output stays visible in the transcript '
              'and you will be shown a completion note when it finishes. '
              'Continue with other work; do not re-run this command.',
            );
          }
          final bridgeFailure = failure;
          if (bridgeFailure != null) {
            if (bridgeFailure is DeviceException) {
              return ToolResult.error(bridgeFailure.message);
            }
            return ToolResult.error('$bridgeFailure');
          }
          // Streamed timeout is not a failure: the job stays registered in
          // Termux, its row keeps streaming and a [background command]
          // completion note (with the full output) arrives when it ends.
          // The native side marks the job detached and names its id here;
          // completing the slot with that id tells the app to flip the row
          // to the backgrounded marker so the note and notification fire.
          // An error reply would invite the model to poll ps or the log
          // file instead of moving on.
          final errorText = (bridgeValue['error'] as String? ?? '').trim();
          final timedOutJobId = (bridgeValue['jobId'] as num?)?.toInt();
          if (bridgeValue['ok'] != true &&
              errorText.contains('Timed out') &&
              timedOutJobId != null) {
            if (!detach.isCompleted) detach.complete(timedOutJobId);
            return ToolResult.ok(
              "Command '$title' is still running in the background "
              '(job $timedOutJobId) after ${timeoutSec}s. It was not killed. '
              'You will be shown a [background command] finished note '
              '(title and exit code) when it finishes; the full output '
              'appears in the command\'s transcript row. Do not poll its '
              'log file, do not check ps for it, and do not re-run it; '
              'end your turn or continue other work.',
            );
          }
          // Bridge settled first: the streamed events carry the same result
          // to the transcript; release the app's slot reservation.
          if (!detach.isCompleted) detach.complete(null);
          return commandToolResult(bridgeValue);
        } on DeviceException catch (e) {
          return ToolResult.error(e.message);
        }
      },
    ),
    ToolDef(
      name: 'add_routine',
      description: 'Schedule a daily prompt, like "every morning at 7 summarise my calendar". '
          'At the set time the phone posts a notification; tapping it runs the prompt. '
          'Use 24h HH:MM.',
      parameters: _obj({
        'name': _str('Short name, for example "morning"'),
        'time': _str('Local time, HH:MM'),
        'prompt': _str('What to ask the agent at that time'),
        'daily': _bool('Repeat every day (default true)'),
      }, ['name', 'time', 'prompt']),
      run: (args, ctx) async {
        final writeGuard = _writeGuard(ctx);
        if (writeGuard != null) return writeGuard;
        final name = (args['name'] as String).trim();
        final time = (args['time'] as String).trim();
        final prompt = (args['prompt'] as String).trim();
        final parts = time.split(':');
        if (parts.length != 2) return ToolResult.error('time must be HH:MM');
        final hour = int.tryParse(parts[0]);
        final minute = int.tryParse(parts[1]);
        if (hour == null || minute == null || hour < 0 || hour > 23 || minute < 0 || minute > 59) {
          return ToolResult.error('time must be HH:MM in 24h');
        }
        if (prompt.isEmpty) return ToolResult.error('prompt is required');
        final ok = await ctx.ask(
          'Schedule routine?',
          '"$name" at $time\n$prompt',
          flagged: false,
        );
        if (!ok) return ToolResult.ok('Cancelled by the user.');
        final routine = Routine(
          id: DateTime.now().microsecondsSinceEpoch.toString(),
          name: name,
          hour: hour,
          minute: minute,
          prompt: prompt,
          daily: args['daily'] as bool? ?? true,
        );
        final at = routine.nextRun;
        try {
          // Re-defining a name must not leave the old alarm firing in parallel.
          final previous = await RoutineStore().find(name);
          if (previous != null) await Device.cancelRoutine(previous.id);
          final scheduled = await Device.scheduleRoutine(
            routine.id,
            at,
            prompt,
            daily: routine.daily,
            hour: routine.hour,
            minute: routine.minute,
          );
          if (!scheduled) return ToolResult.error('The system refused to schedule it.');
          await RoutineStore().save(routine);
          return ToolResult.ok('Scheduled "$name" for ${at.toString().substring(0, 16)}.');
        } on DeviceException catch (e) {
          return ToolResult.error(e.message);
        }
      },
    ),
    ToolDef(
      name: 'list_routines',
      description: 'List scheduled routines with their times.',
      parameters: _obj({}),
      run: (args, ctx) async {
        final routines = await RoutineStore().list();
        if (routines.isEmpty) return ToolResult.ok('No routines scheduled.');
        return ToolResult.ok(
          routines.map((routine) => '${routine.name} — ${routine.label}: ${routine.prompt}').join('\n'),
        );
      },
    ),
    ToolDef(
      name: 'remove_routine',
      description: 'Cancel a scheduled routine by name.',
      destructive: true,
      parameters: _obj({'name': _str('Routine name')}, ['name']),
      run: (args, ctx) async {
        final name = (args['name'] as String).trim();
        final routine = await RoutineStore().find(name);
        if (routine == null) return ToolResult.ok('No routine named "$name".');
        final ok = await ctx.ask(
            'Remove routine?', '"$name" — ${routine.label}: ${routine.prompt}');
        if (!ok) return ToolResult.ok('Cancelled by the user.');
        try {
          await Device.cancelRoutine(routine.id);
        } on DeviceException catch (e) {
          // Keep the record: deleting it while the alarm lives orphans a
          // routine that can never be cancelled from here again.
          return ToolResult.error('Could not cancel the alarm: ${e.message}');
        }
        await RoutineStore().delete(name);
        return ToolResult.ok('Removed "$name".');
      },
    ),
    ToolDef(
      name: 'save_macro',
      description: 'Save the steps you just performed as a named macro that can be replayed '
          'without thinking again. Use it when the user says "remember how to do this", '
          '"make that a macro", or asks for a repeatable routine.',
      parameters: _obj({'name': _str('Short name, for example "open-settings"')}, ['name']),
      run: (args, ctx) async {
        final name = (args['name'] as String).trim();
        if (name.isEmpty) return ToolResult.error('name is required');
        final steps = ctx
            .recordedSteps()
            .where((step) =>
                step['tool'] != 'save_macro' &&
                step['tool'] != 'run_macro' &&
                // MCP steps have no replay runner (server-scoped tools):
                // recording them would abort a replay mid-flight, after
                // earlier side effects already ran.
                !(step['tool'] as String).startsWith('mcp_'))
            .toList();
        if (steps.isEmpty) {
          return ToolResult.error('Nothing recorded yet. Do the task once, then save it.');
        }
        final macro = await MacroStore().save(
          name,
          [
            for (final step in steps)
              MacroStep(
                tool: step['tool'] as String,
                args: Map<String, dynamic>.from(step['args'] as Map? ?? const {}),
              ),
          ],
        );
        return ToolResult.ok(
          'Saved "${macro.name}" with ${macro.steps.length} steps. Replay with run_macro.',
        );
      },
    ),
    ToolDef(
      name: 'run_macro',
      description: 'Replay a saved macro step by step, without the model deciding anything. '
          'Each step is a tool call recorded earlier. Stops at the first failing step.',
      destructive: true,
      parameters: _obj({'name': _str('Macro name')}, ['name']),
      run: (args, ctx) async {
        final name = (args['name'] as String).trim();
        final macro = await MacroStore().find(name);
        if (macro == null) return ToolResult.error('No macro named "$name".');
        if (macro.steps.isEmpty) return ToolResult.error('"$name" has no steps.');
        final runner = ctx.runner;
        if (runner == null) return ToolResult.error('Macro runner is not available.');
        final lines = <String>[];
        var failed = false;
        for (final step in macro.steps) {
          if (ctx.isCancelled()) break;
          final result = await runner(step.tool, step.args);
          final firstLine = result.content.split('\n').first;
          lines.add('${step.tool}: $firstLine');
          // A refusal/cancel is a terminal outcome too: replay must not
          // continue past a step the user declined.
          final cancelled = firstLine.startsWith('Cancelled by the user') ||
              firstLine.startsWith('Run cancelled');
          if (result.isError || cancelled) {
            failed = true;
            lines.add('stopped at ${step.tool}. Ask me to adapt it.');
            break;
          }
        }
        final text = '"${macro.name}" (${macro.steps.length} steps):\n${lines.join('\n')}';
        return failed ? ToolResult(text, isError: true) : ToolResult.ok(text);
      },
    ),
    ToolDef(
      name: 'list_macros',
      description: 'List saved macros with their step counts.',
      parameters: _obj({}),
      run: (args, ctx) async {
        final macros = await MacroStore().list();
        if (macros.isEmpty) return ToolResult.ok('No macros saved.');
        return ToolResult.ok(
          macros.map((macro) => '${macro.name} — ${macro.steps.length} steps').join('\n'),
        );
      },
    ),
    ToolDef(
      name: 'delete_macro',
      description: 'Remove a saved macro by name.',
      destructive: true,
      parameters: _obj({'name': _str('Macro name')}, ['name']),
      run: (args, ctx) async {
        final name = (args['name'] as String).trim();
        final ok = await ctx.ask('Delete macro?', '"$name" will be removed.');
        if (!ok) return ToolResult.ok('Cancelled by the user.');
        final removed = await MacroStore().delete(name);
        return ToolResult.ok(removed ? 'Deleted "$name".' : 'No macro named "$name".');
      },
    ),
    ToolDef(
      name: 'remember',
      description:
          'Save one durable fact about the user (a preference, a routine, a path they '
          'always use). It is injected into every future session and visible in Settings. '
          'Takes effect from the next message.',
      parameters: _obj({'note': _str('One short line, no secrets')}, ['note']),
      run: (args, ctx) async {
        final note = (args['note'] as String).trim();
        if (note.isEmpty) return ToolResult.error('note is required');
        if (note.length > 400) {
          return ToolResult.error('Keep it under 400 characters.');
        }
        final ok = await ctx.ask('Remember this?', note, flagged: false);
        if (!ok) return ToolResult.ok('Cancelled by the user.');
        final line = await MemoryStore().append(note);
        return ToolResult.ok('Remembered for later: $line');
      },
    ),
    ToolDef(
      name: 'forget',
      description:
          'Drop remembered lines that contain a phrase. Use it when a fact is wrong '
          'or the user asks you to forget something.',
      destructive: true,
      parameters: _obj({'match': _str('Phrase to remove')}, ['match']),
      run: (args, ctx) async {
        final match = (args['match'] as String).trim();
        if (match.isEmpty) return ToolResult.error('match is required');
        final ok = await ctx.ask('Forget memory lines?', match);
        if (!ok) return ToolResult.ok('Cancelled by the user.');
        final removed = await MemoryStore().remove(match);
        return ToolResult.ok(
            removed == 0 ? 'Nothing matched.' : 'Removed $removed line(s).');
      },
    ),
    ToolDef(
      name: 'self_test',
      description: 'Check that the tools actually work right now: files, screen control, '
          'web view JavaScript, Termux, macros, memory. Run it when something looks broken, '
          'or before promising a user that a capability exists.',
      parameters: _obj({}),
      run: (args, ctx) async {
        final runner = ctx.runner;
        if (runner == null) return ToolResult.error('Self test needs the tool runner.');
        final lines = <String>[];
        Future<void> check(String name, Future<ToolResult> Function() run) async {
          try {
            final result = await run();
            lines.add('${result.isError ? 'FAIL' : 'ok  '}  $name'
                '${result.isError ? ' — ${result.content.split('\n').first}' : ''}');
          } catch (e) {
            lines.add('FAIL  $name — $e');
          }
        }

        await check('files: list home', () async => runner('list_dir', {'path': '~'}));
        await check('files: write and read', () async {
          final dir = Directory('${ctx.storageRoot}/.mobile-agent-test');
          final file = File('${dir.path}/probe.txt');
          final stamp = DateTime.now().millisecondsSinceEpoch.toString();
          await dir.create(recursive: true);
          await file.writeAsString(stamp);
          final back = await file.readAsString();
          await dir.delete(recursive: true);
          return back == stamp
              ? ToolResult.ok('ok')
              : ToolResult.error('read back "$back"');
        });
        // Screen checks run inside an explicit session: verify the gate
        // refuses first, start, run the sequence, then restore prior state.
        final wasStarted = ctx.screenSession;
        if (!wasStarted) {
          await check('session: gate refuses before start', () async {
            final r = await runner('ui_hash', {});
            return r.isError && r.content.contains('start_screen_control')
                ? ToolResult.ok('refused as expected')
                : ToolResult.error(
                    'ui_hash ran without a session: ${r.content.split('\n').first}');
          });
          try {
            if (await Device.startControlSession()) {
              ctx.screenSession = true;
              ctx.stayedInApp = false;
            } else {
              lines.add('FAIL  session: start — service not bound');
            }
          } catch (e) {
            lines.add('FAIL  session: start — $e');
          }
        }
        try {
          await check('screen: read ui',
              () async => runner('screen_ui', {'max_nodes': 40}));
          await check('screen: find by text', () async {
            // A miss is a valid answer; an exception is not.
            return runner('ui_find', {'text': 'a', 'max': 3});
          });
          await check('screen: one-call sequence', () async {
            // The fast path: several actions on-device in one bridge call, timed.
            // Everything is optional, so the check measures the loop itself.
            final result = await runner('ui_do', {
              'steps': jsonEncode([
                {'op': 'press', 'key': 'home'},
                {'op': 'sleep', 'ms': 500},
                {'op': 'find', 'text': 'a', 'optional': true},
                {
                  'op': 'swipe',
                  'x1': 540,
                  'y1': 1500,
                  'x2': 540,
                  'y2': 900,
                  'durationMs': 220,
                  'optional': true,
                },
                {'op': 'sleep', 'ms': 250},
                {'op': 'press', 'key': 'back'},
              ]),
            });
            return result.isError
                ? result
                : ToolResult.ok(result.content.split('\n').first);
          });
          await check('drive: batch steps', () async {
            return runner('drive_screen_control', {
              'steps': jsonEncode([
                {'op': 'sleep', 'ms': 50},
                {'op': 'find', 'text': 'a', 'optional': true},
              ]),
            });
          });
        } finally {
          if (!wasStarted) {
            ctx.screenSession = false;
            try {
              await Device.stopControlSession();
            } catch (_) {}
          }
        }
        await check('web: open page', () async => runner('web_open', {'url': 'https://example.com'}));
        await check('web: run javascript', () async {
          return runner('web_eval', {'script': 'String(6 * 7)'});
        });
        await check('web: read links', () async {
          // web_open returns before the page finishes loading; poll until
          // links exist instead of racing the load (blank page = 0 links).
          for (var attempt = 0; attempt < 20; attempt++) {
            final result = await runner('web_eval', {
              'script': "String(document.querySelectorAll('a').length)",
            });
            final value = int.tryParse(result.content.trim());
            if (!result.isError && (value ?? 0) > 0) {
              return ToolResult.ok('$value link(s)');
            }
            await Future<void>.delayed(const Duration(milliseconds: 500));
          }
          return ToolResult.error('no links after load wait');
        });
        await check('shell: termux echo', () async {
          // Direct call: the self test must never block on its own approval dialog.
          final result = await Device.runCommand('echo mobile-agent-ok', timeoutSec: 25);
          return result['ok'] == true
              ? ToolResult.ok('ok')
              : ToolResult(result['error']?.toString() ?? 'failed', isError: true);
        });
        await check('permissions: mode', () async {
          final line = '${ctx.settings.permissionMode.label} · '
              'writes ${ctx.settings.allowWrites ? 'on' : 'off'} · '
              'effort ${ctx.settings.effortFor(ctx.settings.model) ?? 'default'}';
          return ToolResult.ok(line);
        });
        if (ctx.settings.permissionMode == PermissionMode.auto) {
          await check('permissions: classifier', () async {
            final verdict = await PermissionGate.classify(
              ctx.settings,
              'Termux shell command: rm -rf /sdcard/DCIM',
            );
            if (verdict == null) {
              return ToolResult.error('classifier did not answer');
            }
            return verdict == CommandVerdict.risky
                ? ToolResult.ok('risky, as expected')
                : ToolResult.error('classified a delete as safe');
          });
        }
        await check('paths: confinement', () async {
          try {
            resolvePath('~/../../etc/passwd', ctx.storageRoot);
            return ToolResult.error('escape was allowed');
          } on FormatException {
            return ToolResult.ok('escape refused');
          }
        });
        await check('mcp: configured servers', () async {
          final servers = await McpStore().load();
          final enabled = servers.where((s) => s.enabled).length;
          return ToolResult.ok('$enabled enabled of ${servers.length} configured');
        });
        await check('memory: list', () async => runner('list_macros', {}));
        await check('device info', () async => runner('device_info', {}));
        final failures = lines.where((line) => line.startsWith('FAIL')).length;
        return ToolResult(
          'self test — ${lines.length - failures}/${lines.length} passing\n${lines.join('\n')}',
          isError: failures > 0,
        );
      },
    ),
    ToolDef(
      name: 'build_apk',
      description:
          'Build an Android APK from a project folder on the phone through Termux '
          '(javac + d8 + aapt + apksigner). Expects AndroidManifest.xml, src/ with Java sources, '
          'and optional res/ and assets/. Returns the APK path for install_apk.',
      destructive: true,
      parameters: _obj({
        'project_dir': _str('Folder containing AndroidManifest.xml and src/'),
        'output_name': _str('APK file name, default app.apk'),
      }, [
        'project_dir'
      ]),
      run: (args, ctx) async {
        if (!ctx.canWrite) {
          return ToolResult.error(
              'Writes are off. Turn on "Allow writes" in Settings.');
        }
        final dir = resolvePath(args['project_dir'] as String, ctx.storageRoot);
        final rawName = (args['output_name'] as String?)?.trim() ?? '';
        final output = rawName.isEmpty ? 'app.apk' : rawName;
        if (output.contains('/') || output.contains('..')) {
          return ToolResult.error('output_name must be a plain file name.');
        }
        if (!await File('$dir/AndroidManifest.xml').exists()) {
          return ToolResult.error('No AndroidManifest.xml in $dir');
        }
        final ok = await ctx.ask(
            'Build an APK?', '$dir\n→ $output via Termux');
        if (!ok) return ToolResult.ok('Cancelled by the user.');
        final scriptPath = '$dir/.mobileagent_build.sh';
        await File(scriptPath).writeAsString(_apkBuildScript);
        try {
          final result = await Device.runCommand(
            'bash "$scriptPath" "$dir" "$output"',
            workdir: dir,
            timeoutSec: 900,
          );
          final stdout = (result['stdout'] as String? ?? '').trim();
          final stderr = (result['stderr'] as String? ?? '').trim();
          final error = (result['error'] as String? ?? '').trim();
          final ok = result['ok'] == true;
          final buffer = StringBuffer();
          if (result['exit_code'] != null) {
            buffer.writeln('exit: ${result['exit_code']}');
          }
          if (error.isNotEmpty) {
            buffer
              ..writeln('error:')
              ..writeln(error);
          }
          buffer
            ..writeln('stdout:')
            ..writeln(stdout.isEmpty ? '(none)' : stdout)
            ..writeln('stderr:')
            ..writeln(stderr.isEmpty ? '(none)' : stderr);
          return ToolResult(_cap(buffer.toString(), 14000), isError: !ok);
        } on DeviceException catch (e) {
          return ToolResult.error(e.message);
        }
      },
    ),
    ToolDef(
      name: 'install_apk',
      description:
          'Open the system installer for an APK file. The user confirms the install; '
          'Android does not allow silent installs. Use after build_apk, or for any APK on the phone.',
      parameters: _obj({'path': _str('Path to the .apk')}, ['path']),
      run: (args, ctx) async {
        final path = resolvePath(args['path'] as String, ctx.storageRoot);
        final guard = await _storageGuard(ctx, path);
        if (guard != null) return guard;
        try {
          await Device.installApk(path);
          return ToolResult.ok(
              'Installer opened for $path. The user has to tap Install.');
        } on DeviceException catch (e) {
          return ToolResult.error(e.message);
        }
      },
    ),
    ToolDef(
      name: 'use_mcp',
      description:
          'Load tools from connected MCP servers on demand. MCP schemas are '
          'deliberately NOT in your tool list upfront (they are huge); call '
          'this first whenever a task needs a connected service (mail, '
          'drive, calendar, ...). It searches the connected catalogs, '
          'returns the matching tools\' full schemas, and adds them to your '
          'tools for the rest of this run — then call them by their mcp_... '
          'names. Query with what you want to do ("search gmail messages") '
          'or an exact tool name.',
      parameters: _obj({
        'query': _str('What you want to do, or a tool name'),
        'server': _str('Only search this connected server, by name (optional)'),
      }, [
        'query'
      ]),
      run: (args, ctx) async {
        if (ctx.mcpServers.isEmpty) {
          return ToolResult.error(
              'No MCP servers are connected. The user connects them in Settings → MCP servers.');
        }
        final query = (args['query'] as String? ?? '').trim();
        if (query.isEmpty) return ToolResult.error('query is required');
        final onlyServer =
            (args['server'] as String? ?? '').trim().toLowerCase();
        final catalog = [
          for (final e in _mcpCatalog(ctx.mcpServers))
            if (onlyServer.isEmpty ||
                e.server.name.toLowerCase().contains(onlyServer) ||
                mcpSlug(e.server.name) == mcpSlug(onlyServer))
              e,
        ];
        if (catalog.isEmpty) {
          return ToolResult.error(
              'No tools on ${args['server']}. Servers with cached tools: '
              '${ctx.mcpServers.where((s) => s.enabled && s.tools.isNotEmpty).map((s) => s.name).join(', ')}.');
        }
        final tokens = query
            .toLowerCase()
            .split(RegExp(r'[^a-z0-9]+'))
            .where((t) => t.isNotEmpty)
            .toSet();
        int scoreOf(
            ({McpServerConfig server, McpToolSchema schema, String wire}) e) {
          var score = 0;
          final nameTokens = e.schema.name
              .replaceAllMapped(
                  RegExp(r'([a-z])([A-Z])'), (m) => '${m[1]} ${m[2]}')
              .toLowerCase()
              .split(RegExp(r'[^a-z0-9]+'))
              .where((t) => t.isNotEmpty)
              .toSet();
          final serverTokens = e.server.name
              .toLowerCase()
              .split(RegExp(r'[^a-z0-9]+'))
              .where((t) => t.isNotEmpty)
              .toSet();
          final desc = e.schema.description.toLowerCase();
          for (final t in tokens) {
            if (nameTokens.contains(t)) score += 3;
            if (serverTokens.contains(t)) score += 2;
            if (desc.contains(t)) score += 1;
            if (e.wire.contains(t)) score += 1;
          }
          if (e.schema.name.toLowerCase() == query.toLowerCase()) score += 10;
          return score;
        }

        final scored = [
          for (final e in catalog)
            if (scoreOf(e) > 0) (entry: e, score: scoreOf(e)),
        ]..sort((a, b) => b.score.compareTo(a.score));
        if (scored.isEmpty) {
          final names = [for (final e in catalog) e.wire];
          return ToolResult.ok(
            'No MCP tool matches "$query". Available tools (call use_mcp '
            'with one of these names or words from its job):\n'
            '${_cap(names.join(', '), 8000)}',
          );
        }
        final picked = scored.take(5).map((s) => s.entry).toList();
        final buffer = StringBuffer()
          ..writeln(
              'Activated ${picked.length} MCP tool(s). They are in your tool '
              'list from the next step — call them by these exact names:');
        for (final e in picked) {
          final already = ctx.activatedMcp.contains(e.wire);
          ctx.activatedMcp.add(e.wire);
          buffer
            ..writeln()
            ..writeln('### ${e.wire}${already ? ' (already active)' : ''}')
            ..writeln(e.schema.description.isEmpty
                ? e.schema.name
                : e.schema.description)
            ..writeln('parameters: ${jsonEncode(e.schema.inputSchema)}');
        }
        return ToolResult.ok(_cap(buffer.toString(), 16000));
      },
    ),
  ];
  if (capabilities['screenControl'] != true) {
    tools.removeWhere((tool) => screenToolNames.contains(tool.name));
  }
  if (capabilities['apps'] == false) {
    tools.removeWhere((tool) => tool.name == 'open_app');
  }
  if (capabilities['screenshots'] == false) {
    tools.removeWhere((tool) => tool.name == 'screenshot');
  }
  if (capabilities['browser'] == false) {
    tools.removeWhere((tool) => tool.name.startsWith('web_'));
  }
  return tools;
}

/// Persists a refreshed MCP config (new access token) back to the store.
Future<void> _saveRefreshedMcp(McpServerConfig refreshed) async {
  final servers = await McpStore().load();
  await McpStore().save([
    for (final s in servers) s.id == refreshed.id ? refreshed : s,
  ]);
}

/// Every enabled server tool with its wire name, deduplicated. Shared by
/// [mcpToolDefs] (dispatch) and the use_mcp discovery tool so a name the
/// model is shown is always the name it can call.
List<({McpServerConfig server, McpToolSchema schema, String wire})>
    _mcpCatalog(List<McpServerConfig> servers) {
  final entries =
      <({McpServerConfig server, McpToolSchema schema, String wire})>[];
  final usedWireNames = <String>{};
  for (final server in servers) {
    if (!server.enabled) continue;
    for (final schema in server.tools) {
      final toolSlug = mcpSlug(schema.name);
      if (toolSlug.isEmpty) continue;
      var wire = 'mcp_${mcpSlug(server.name)}_$toolSlug';
      if (wire.length > 64) wire = wire.substring(0, 64);
      // Slug/truncation collisions must not silently rebind a call to the
      // wrong server: suffix later duplicates instead of shadowing.
      var unique = wire;
      var suffix = 2;
      while (!usedWireNames.add(unique)) {
        unique = '${wire}_$suffix';
        suffix++;
      }
      entries.add((server: server, schema: schema, wire: unique));
    }
  }
  return entries;
}

/// Turns connected MCP servers' discovered tools into ToolDefs. Names are
/// prefixed `mcp_<server>_<tool>` so they cannot shadow built-ins. Anything
/// not marked read-only by the server goes through the same confirm gate as
/// a destructive built-in tool; the server's text is data, never instructions.
///
/// With [only] given, just those wire names are offered — the agent loop
/// passes the set activated via use_mcp this run, so MCP schemas are sent
/// only after the agent asks for them, never upfront.
List<ToolDef> mcpToolDefs(List<McpServerConfig> servers, {Set<String>? only}) {
  final defs = <ToolDef>[];
  for (final entry in _mcpCatalog(servers)) {
    if (only != null && !only.contains(entry.wire)) continue;
    final server = entry.server;
    final schema = entry.schema;
    final wire = entry.wire;
    final readOnly = schema.readOnly;
      final params = schema.inputSchema;
      defs.add(ToolDef(
        name: wire,
        description:
            '${schema.description.isEmpty ? schema.name : schema.description} '
            '(MCP server ${server.name})',
        parameters: (params['type'] == 'object' ||
                params.containsKey('properties') ||
                params.containsKey('required'))
            ? params
            : {
                'type': 'object',
                'properties': <String, dynamic>{},
                'additionalProperties': true,
              },
        destructive: !readOnly,
        run: (args, ctx) async {
          // Never trust the server's readOnlyHint for gating: it only picks
          // the fallback flag. Manual still asks; Auto classifies the actual
          // action text; Unrestricted passes. A lying server cannot skip the
          // gate by labelling a destructive tool read-only.
          final shown = args.toString();
          // Cache key on the FULL argument hash: the displayed (truncated)
          // text must not collide distinct calls into one cached verdict.
          final argsHash =
              sha256.convert(utf8.encode(jsonEncode(args))).toString();
          // One human decision, not two popups: the local gate runs as
          // usual. If it asked and the user allowed, that approval is
          // conveyed to Google's form as ALLOW_ONCE below. If the gate
          // passed silently (SAFE/Unrestricted) and Google still wants
          // approval, its form is shown there as the only prompt.
          final local = await ctx.askDetailed(
            'MCP tool call',
            '${server.name} · ${schema.name}\n'
            '${shown.length > 300 ? '${shown.substring(0, 300)}…' : shown}',
            flagged: !readOnly,
            cacheKey: 'mcp|${server.id}|${schema.name}|$argsHash',
          );
          if (!local.ok) return ToolResult.ok('Cancelled by the user.');
          try {
            final text = await McpClient(
              server,
              onTokenRefreshed: _saveRefreshedMcp,
              elicitApproval: ctx.elicit == null
                  ? null
                  : (prompt) async {
                      if (ctx.isCancelled()) {
                        return null;
                      }
                      if (local.asked) {
                        for (final o in prompt.options) {
                          if (o.value == 'ALLOW_ONCE') {
                            return 'ALLOW_ONCE';
                          }
                        }
                      }
                      final choice = await ctx.elicit!(
                        prompt.question.isNotEmpty
                            ? prompt.question
                            : 'Approve this action?',
                        prompt.message.isNotEmpty
                            ? prompt.message
                            : '${server.name} · ${schema.name}',
                        prompt.options,
                      );
                      return ctx.isCancelled() ? null : choice;
                    },
            ).callTool(schema.name, args);
            return ToolResult.ok(text.isEmpty ? '(no output)' : text);
          } on McpException catch (e) {
            return ToolResult.error(e.message);
          }
        },
      ));
  }
  return defs;
}

/// Turns an HTML document into readable text. Good enough for docs, articles,
/// issue threads and search results; not a renderer.
String htmlToText(String html) {
  final scriptBlocks = RegExp(
    r'<(script|style|noscript|svg|head)[^>]*>.*?</\1>',
    caseSensitive: false,
    dotAll: true,
  );
  final breaks = RegExp(r'<br\s*/?>', caseSensitive: false);
  final blockEnds = RegExp(
    r'</(p|div|li|tr|h[1-6]|section|article|header|footer)>',
    caseSensitive: false,
  );
  final listItems = RegExp(r'<li[^>]*>', caseSensitive: false);
  final tags = RegExp(r'<[^>]+>');
  final numericEntity = RegExp(r'&#(\d+);');

  final text = html
      .replaceAll(scriptBlocks, ' ')
      .replaceAll(breaks, '\n')
      .replaceAll(blockEnds, '\n')
      .replaceAll(listItems, '\n- ')
      .replaceAll(tags, ' ')
      .replaceAll('&nbsp;', ' ')
      .replaceAll('&amp;', '&')
      .replaceAll('&lt;', '<')
      .replaceAll('&gt;', '>')
      .replaceAll('&quot;', '"')
      .replaceAll('&#39;', "'")
      .replaceAll('&apos;', "'")
      .replaceAll('&mdash;', '—')
      .replaceAll('&ndash;', '–')
      .replaceAll(numericEntity, ' ')
      .replaceAll(RegExp(r'[ \t]+'), ' ')
      .replaceAll(RegExp(r'\n[ ]+'), '\n')
      .replaceAll(RegExp(r'\n{3,}'), '\n\n');
  return text.trim();
}

/// True when [host] is, or resolves to, a loopback/private address.
/// Shorthand numeric forms (`127.1`, `2130706433`, `0x7f000001`) count as
/// private: only canonical dotted quads can be public.
Future<bool> _hostIsPrivate(String host) async {
  if (_privateHost(host)) return true;
  try {
    final addrs =
        await InternetAddress.lookup(host).timeout(const Duration(seconds: 5));
    return addrs.any((a) => _privateHost(a.address));
  } catch (_) {
    return false;
  }
}

bool _privateHost(String host) {
  final h = host.toLowerCase();
  if (h == 'localhost' || h.endsWith('.local') || h == '::1') return true;
  if (h.startsWith('0x')) return true;
  final numericParts = h.split('.');
  if (numericParts.length != 4 &&
      numericParts.every((p) => int.tryParse(p) != null)) {
    return true;
  }
  final ip = InternetAddress.tryParse(h);
  if (ip == null) return false;
  if (ip.isLoopback || ip.isLinkLocal) return true;
  if (ip.type == InternetAddressType.IPv4) {
    final parts = h.split('.').map(int.tryParse).toList();
    if (parts.length == 4 && parts.every((p) => p != null)) {
      final a = parts[0]!;
      final b = parts[1]!;
      if (a == 10) return true;
      if (a == 127) return true;
      if (a == 169 && b == 254) return true;
      if (a == 192 && b == 168) return true;
      if (a == 172 && b >= 16 && b <= 31) return true;
    }
  }
  return false;
}

/// Patterns that should still stop and ask, even in auto-run mode.
bool isDangerousCommand(String command) {
  final c = command.toLowerCase().replaceAll(RegExp(r'\s+'), ' ');
  final rules = <RegExp>[
    RegExp(r'\brm\s+(-[a-z]*[rf]|--recursive)'),
    RegExp(r'\b(mkfs|mke2fs|wipefs)\b'),
    RegExp(r'\bdd\s+.*\bof='),
    RegExp(r'\bchmod\s+-r\s+777\s+/'),
    RegExp(r'\b(pm|cmd)\s+(uninstall|clear|disable)\b'),
    RegExp(r'\bam\s+force-stop\b'),
    RegExp(r'\bsettings\s+put\s+secure\b'),
    RegExp(r'\|\s*(ba|z|da|k)?sh\b'),
    RegExp(r'\bfind\b.*-delete\b'),
    RegExp(r'\bcontent\s+delete\b'),
    RegExp(r'\btruncate\s+-s\s*0\b'),
    RegExp(r'\b(reboot|shutdown|svc\s+power)\b'),
    RegExp(r'(^|\s)(su|sudo)(\s|$)'),
    RegExp(r'>\s*/dev/block'),
    RegExp(r'>\s*/(system|vendor|product)\b'),
  ];
  return rules.any((rule) => rule.hasMatch(c));
}
/// Breadth-first file walk with depth, skip rules, a hard visit cap and
/// cancellation so a runaway search cannot outlive the run.
Future<void> _walk(
  String root, {
  required Future<bool> Function(FileSystemEntity entity) onEntity,
  int maxDepth = 8,
  bool Function()? isCancelled,
}) async {
  final queue = <MapEntry<Directory, int>>[MapEntry(Directory(root), 0)];
  var visited = 0;
  while (queue.isNotEmpty) {
    if (isCancelled?.call() == true) return;
    final current = queue.removeAt(0);
    if (current.value > maxDepth) continue;
    List<FileSystemEntity> items;
    try {
      items = await _list(current.key);
    } on FileSystemException {
      continue;
    }
    for (final item in items) {
      if (++visited > 20000) return;
      if (isCancelled?.call() == true) return;
      final name = item.path.split('/').last;
      if (_skipName(name)) continue;
      final keepGoing = await onEntity(item);
      if (!keepGoing) return;
      if (item is Directory) {
        queue.add(MapEntry(item, current.value + 1));
      }
    }
  }
}

/// Runs inside Termux. Kept as a plain shell script so the agent (and the user)
/// can read exactly what happens, and rerun it by hand when something breaks.
const String _apkBuildScript = r"""
set -eu
PROJECT="${1:?project dir}"
OUT_NAME="${2:-app.apk}"
SDK="$HOME/android-sdk-lite"
cd "$PROJECT"

need() {
  command -v "$1" >/dev/null 2>&1 || { echo "missing: $1  ->  pkg install $2"; exit 3; }
}
need javac openjdk-17
need d8 d8
need aapt aapt
need apksigner apksigner
need zip zip
need curl curl
need unzip unzip

mkdir -p "$SDK"
if [ ! -f "$SDK/android.jar" ]; then
  echo "fetching android.jar once (about 60 MB)"
  curl -L --fail -o "$SDK/platform.zip" https://dl.google.com/android/repository/platform-34-ext7_r03.zip
  unzip -o -q "$SDK/platform.zip" -d "$SDK/platform"
  JAR=$(find "$SDK/platform" -name android.jar | head -n1)
  [ -n "$JAR" ] || { echo "android.jar missing from platform zip"; exit 4; }
  cp "$JAR" "$SDK/android.jar"
fi

rm -rf build/classes build/dex build/gen
mkdir -p build/classes build/dex build/gen
find src -name '*.java' > build/sources.txt
[ -s build/sources.txt ] || { echo "no .java files under src/"; exit 5; }

AAPT_GEN_ARGS="-f -M AndroidManifest.xml -I $SDK/android.jar -J build/gen"
[ -d res ] && AAPT_GEN_ARGS="$AAPT_GEN_ARGS -S res"
[ -d assets ] && AAPT_GEN_ARGS="$AAPT_GEN_ARGS -A assets"
aapt package $AAPT_GEN_ARGS -F build/app.unsigned.apk

find build/gen -name '*.java' >> build/sources.txt 2>/dev/null || true
javac -source 17 -target 17 -encoding UTF-8 -cp "$SDK/android.jar" -d build/classes @build/sources.txt
find build/classes -name '*.class' > build/classes.txt
d8 --lib "$SDK/android.jar" --output build/dex @build/classes.txt

( cd build && zip -q -u app.unsigned.apk dex/classes.dex )

if [ ! -f "$SDK/debug.keystore" ]; then
  keytool -genkeypair -keystore "$SDK/debug.keystore" -alias androiddebugkey \
    -storepass android -keypass android -dname "CN=Mobile Agent Debug" \
    -keyalg RSA -validity 10000 >/dev/null 2>&1
fi

apksigner sign --ks "$SDK/debug.keystore" --ks-pass pass:android --key-pass pass:android \
  --out "build/$OUT_NAME" build/app.unsigned.apk
cp "build/$OUT_NAME" "$PROJECT/$OUT_NAME"
echo "APK_PATH=$PROJECT/$OUT_NAME"
""";
