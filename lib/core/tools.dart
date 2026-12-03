// Dart - lib/core/tools.dart - everything the agent can do on the phone
import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'bridge.dart';
import 'macros.dart';
import 'permissions.dart';
import 'routines.dart';
import 'memory.dart';
import 'models.dart';
import 'runtime_config.dart';
import 'settings.dart';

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
    required this.storageRoot,
    this.isCancelled = _neverCancelled,
    this.recordedSteps = _noSteps,
    this.runner,
  });

  final Settings settings;
  final Future<bool> Function(String title, String body) confirm;
  final String storageRoot;
  final bool Function() isCancelled;

  /// Tool calls that already succeeded in this run; used by save_macro.
  final List<Map<String, dynamic>> Function() recordedSteps;

  /// Executes a tool by name; wired by the engine so run_macro can replay steps.
  final Future<ToolResult> Function(String tool, Map<String, dynamic> args)? runner;

  bool get canWrite => settings.allowWrites;

  /// Router for every confirmation: manual asks, auto classifies, unrestricted
  /// acts. Destructive file work passes [flagged] so a classifier failure
  /// still falls back to asking.
  Future<bool> ask(String title, String body, {bool flagged = true}) async {
    final mustAsk = await PermissionGate.shouldAsk(
      settings,
      '$title $body',
      flaggedByPattern: flagged,
    );
    if (!mustAsk) return true;
    return confirm(title, body);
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
  final resolved = parts.join('/');
  return resolved.length > 2 && resolved.codeUnitAt(1) == 0x3A
      ? resolved
      : '/$resolved';
}

bool _external(String path) =>
    path.startsWith('/storage') ||
    path.startsWith('/sdcard') ||
    path.startsWith('/mnt');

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
ToolResult _uiTrace(String raw, {required String miss}) {
  try {
    final map = jsonDecode(raw) as Map;
    if (map['found'] != true) return ToolResult.ok(miss);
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
          '${location.isEmpty ? '' : ' @ $location'}';
    }).join('\n');
    return ToolResult.ok('${events.length} event(s)\n$lines');
  } on DeviceException catch (e) {
    return ToolResult.error(e.message);
  }
}

// ---- tools -----------------------------------------------------------------

/// Tools that need the accessibility service. Hidden on platforms without it.
const screenToolNames = {
  'screenshot',
  'screen_ui',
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
        if (exists && !append) {
          final ok = await ctx.ask(
              'Overwrite file?', '$path\n\n${_humanSize(content.length)}');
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
        final path = resolvePath(args['path'] as String, ctx.storageRoot);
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
      description: 'Find an element by its text and tap its centre in one call. '
          'Fails if nothing matches, so you see the miss instead of tapping blind.',
      parameters: _obj({
        'text': _str('Visible label to tap'),
        'index': _int('Which match, default 0', min: 0),
      }, ['text']),
      run: (args, ctx) async {
        try {
          final raw = await Device.findUi(args['text'] as String, max: 10);
          final list = jsonDecode(raw) as List;
          if (list.isEmpty) return ToolResult.error('Nothing on screen says "${args['text']}".');
          final index = ((args['index'] as num?)?.toInt() ?? 0).clamp(0, list.length - 1);
          final bounds = (list[index] as Map)['bounds'] as List;
          final x = ((bounds[0] as num) + (bounds[2] as num)) / 2;
          final y = ((bounds[1] as num) + (bounds[3] as num)) / 2;
          final ok = await Device.tap(x.toDouble(), y.toDouble());
          return ToolResult.ok(ok
              ? 'Tapped "${args['text']}" at ${x.toInt()},${y.toInt()}'
              : 'Tap was not accepted.');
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
              miss: 'Scrolled to the end and nothing says "${args['text']}".');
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
      description: 'Run a sequence of screen actions on the phone in one call, then report '
          'what happened. Use this for any task with two or more steps: the device executes '
          'them back-to-back without waiting for a model turn, so a tap-scroll-type flow '
          'finishes in about a second. Stops at the first step that fails.\n'
          'steps is a JSON array. Each item has "op" plus:\n'
          '  {"op":"tapText","text":"Settings"}      find by label and tap it\n'
          '  {"op":"scrollTo","text":"About phone","maxSwipes":6}\n'
          '  {"op":"waitFor","text":"Network","timeoutMs":4000}\n'
          '  {"op":"type","text":"hello","submit":true}  into the focused field\n'
          '  {"op":"tap","x":540,"y":1200}\n'
          '  {"op":"swipe","x1":540,"y1":1700,"x2":540,"y2":700}\n'
          '  {"op":"press","key":"back"}            back/home/recents/enter\n'
          '  {"op":"sleep","ms":600}\n'
          '  {"op":"find","text":"Save"}            check without acting\n'
          'Add "optional":true to a step whose miss should not stop the run.',
      parameters: _obj({
        'steps': _str('JSON array of steps, e.g. [{"op":"tapText","text":"Settings"}]'),
      }, ['steps']),
      run: (args, ctx) async {
        final raw = args['steps'];
        List<dynamic> steps;
        try {
          steps = jsonDecode(raw as String) as List;
        } catch (e) {
          return ToolResult.error('steps must be a JSON array: $e');
        }
        if (steps.isEmpty) return ToolResult.error('steps is empty.');
        final allowed = {
          'tapText', 'tap', 'scrollTo', 'waitFor', 'type', 'swipe', 'press',
          'sleep', 'find',
        };
        for (final step in steps) {
          if (step is! Map || !allowed.contains(step['op'])) {
            return ToolResult.error(
                'Bad step ${jsonEncode(step)}. Allowed ops: ${allowed.join(', ')}.');
          }
        }
        if (ctx.isCancelled()) return ToolResult.ok('Run cancelled.');
        try {
          final result = await Device.runSteps(jsonEncode(steps));
          return _uiStepsTrace(result);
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
          'Dump the accessibility tree of the screen in front: class, text, id, bounds, actions. '
          'Far cheaper than a screenshot and gives exact tap coordinates. Always call this before tapping.',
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
          'Replace the text of the focused input field. Use screen_ui to find the field and tap it first.',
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
      name: 'calendar_upcoming',
      description: 'Read the phone calendar from now through the next few days. '
          'Read-only: you can look, never create or edit events. Needs calendar '
          'access granted by the user.',
      parameters: _obj({
        'days': _int('How many days ahead, default 7, max 60', min: 1, max: 60),
        'max': _int('Max events, default 20, max 100', min: 1, max: 100),
      }),
      run: (args, ctx) => _calendar(args, defaultDays: 7),
    ),
    ToolDef(
      name: 'calendar_search',
      description: 'Search calendar events by title over the next days. '
          'Read-only. Use it for "when is my dentist appointment".',
      parameters: _obj({
        'query': _str('Words in the event title'),
        'days': _int('How many days ahead, default 30', min: 1, max: 366),
        'max': _int('Max events, default 20', min: 1, max: 100),
      }, ['query']),
      run: (args, ctx) => _calendar(args, defaultDays: 30),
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
            await Device.clipboard(
                action: 'set', text: args['text'] as String? ?? '');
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
            'termux: ${info['termux'] == true ? 'installed (run_command works)' : 'not installed (no shell, no python; JS via web_eval still works)'}',
            'shizuku: ${info['shizuku'] == true ? 'installed' : 'absent'} · root: ${info['root'] == true ? 'present' : 'absent'}',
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
      name: 'configure_agent',
      description:
          'Change your own runtime settings: system prompt, model, step limit, '
          'image support. Saved to agent-config.json and applied to the next message. '
          'Use it when the user asks you to behave differently from now on. '
          'Write access and delete confirmations are deliberately not yours to change.',
      parameters: _obj({
        'systemPrompt': _str('Extra standing instructions for yourself'),
        'model': _str('Model id to switch to'),
        'maxSteps': _int('Tool round-trips per message', min: 1, max: 80),
        'vision': _bool('The new model can see images'),
        'accent': _str('Accent colour as #RRGGBB, to restyle the app'),
      }),
      run: (args, ctx) async {
        final patch = <String, dynamic>{};
        for (final key in [
          'systemPrompt',
          'model',
          'maxSteps',
          'vision',
          'accent'
        ]) {
          if (args[key] != null) patch[key] = args[key];
        }
        if (patch.isEmpty) return ToolResult.error('Nothing to change.');
        try {
          await RuntimeConfig.write(patch);
        } on FileSystemException catch (e) {
          return ToolResult.error(
              'Could not write agent-config.json: ${e.message}');
        }
        return ToolResult.ok(
          'Applied from the next message: ${patch.entries.map((e) => '${e.key}=${e.value}').join(', ')}',
        );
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
        if (_privateHost(uri.host)) {
          return ToolResult.error(
            'Refusing to fetch a loopback or private-network address. '
            'Open it in the phone browser and read the screen instead.',
          );
        }
        final maxChars =
            ((args['max_chars'] as num?)?.toInt() ?? 8000).clamp(500, 20000);
        final client = HttpClient()
          ..connectionTimeout = const Duration(seconds: 20);
        try {
          final request = await client.getUrl(uri);
          request.headers.set('user-agent', 'MobileAgent/1.0 (+android)');
          request.headers.set('accept',
              'text/html,application/json,text/plain;q=0.9,*/*;q=0.5');
          final response =
              await request.close().timeout(const Duration(seconds: 30));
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
            'url: ${response.redirects.isEmpty ? raw : response.redirects.last.location}',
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
        try {
          final result = await Device.webEval(args['script'] as String);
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
          'Returns stdout, stderr and the exit code. Needs Termux installed with allow-external-apps=true.',
      destructive: true,
      parameters: _obj({
        'command': _str('Shell command, run with bash -lc'),
        'workdir': _str('Working directory inside Termux, default ~'),
        'timeout_s':
            _int('Seconds to wait, default 120, max 900', min: 5, max: 900),
      }, [
        'command'
      ]),
      run: (args, ctx) async {
        final command = (args['command'] as String).trim();
        if (command.isEmpty) return ToolResult.error('command is required');
        final flagged = isDangerousCommand(command);
        final mustAsk = await PermissionGate.shouldAsk(
          ctx.settings,
          'Termux shell command: $command',
          flaggedByPattern: flagged,
        );
        if (mustAsk) {
          final preview =
              command.length > 200 ? '${command.substring(0, 200)}…' : command;
          final ok = await ctx.confirm(
            flagged ? 'This looks destructive. Run it?' : 'Run in Termux?',
            preview,
          );
          if (!ok) return ToolResult.ok('Cancelled by the user.');
        }
        try {
          final result = await Device.runCommand(
            command,
            workdir: (args['workdir'] as String?)?.trim().isEmpty ?? true
                ? null
                : (args['workdir'] as String).trim(),
            timeoutSec:
                ((args['timeout_s'] as num?)?.toInt() ?? 120).clamp(5, 900),
          );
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
          if (result['ok'] == true) {
            return ToolResult.ok(_cap(buffer.toString(), 12000));
          }
          return ToolResult(_cap(buffer.toString(), 12000), isError: true);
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
        try {
          await Device.cancelRoutine(routine.id);
        } on DeviceException catch (_) {}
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
            .where((step) => step['tool'] != 'save_macro' && step['tool'] != 'run_macro')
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
          if (result.isError) {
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
        await check('screen: read ui', () async => runner('screen_ui', {'max_nodes': 40}));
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
        await check('web: open page', () async => runner('web_open', {'url': 'https://example.com'}));
        await check('web: run javascript', () async {
          return runner('web_eval', {'script': 'String(6 * 7)'});
        });
        await check('web: read links', () async {
          final result = await runner('web_eval', {
            'script': "String(document.querySelectorAll('a').length)",
          });
          final value = int.tryParse(result.content.trim());
          return !result.isError && (value ?? 0) > 0
              ? ToolResult.ok('$value link(s)')
              : ToolResult.error(result.content.split('\n').first);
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
        if (ctx.settings.confirmDestructive) {
          final ok =
              await ctx.confirm('Build an APK?', '$dir\n→ $output via Termux');
          if (!ok) return ToolResult.ok('Cancelled by the user.');
        }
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
  ];
  if (capabilities['screenControl'] != true) {
    tools.removeWhere((tool) => screenToolNames.contains(tool.name));
  }
  if (capabilities['screenshots'] == false) {
    tools.removeWhere((tool) => tool.name == 'screenshot');
  }
  if (capabilities['browser'] == false) {
    tools.removeWhere((tool) => tool.name.startsWith('web_'));
  }
  return tools;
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

bool _privateHost(String host) {
  final h = host.toLowerCase();
  if (h == 'localhost' || h.endsWith('.local') || h == '::1') return true;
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
