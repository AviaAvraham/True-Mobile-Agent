// Dart - lib/core/memory.dart - durable notes the agent keeps about the user
import 'dart:io';

import 'package:path_provider/path_provider.dart';

class MemoryStore {
  static const fileName = 'memory.md';
  static const maxChars = 12000;

  Future<File> file() async {
    final base = await getApplicationSupportDirectory();
    return File('${base.path}/$fileName');
  }

  Future<String> read() async {
    try {
      final f = await file();
      if (!await f.exists()) return '';
      final text = await f.readAsString();
      return text.length > maxChars ? text.substring(0, maxChars) : text;
    } catch (_) {
      return '';
    }
  }

  Future<void> write(String text) async {
    final f = await file();
    await f.parent.create(recursive: true);
    final trimmed = text.length > maxChars ? text.substring(0, maxChars) : text;
    await f.writeAsString(trimmed);
  }

  Future<String> append(String note) async {
    final existing = await read();
    final stamp = DateTime.now();
    String two(int value) => value.toString().padLeft(2, '0');
    final line =
        '- ${stamp.year}-${two(stamp.month)}-${two(stamp.day)} ${two(stamp.hour)}:${two(stamp.minute)} — ${note.trim()}';
    // Never truncate the tail: drop the oldest lines until the new one fits.
    final lines =
        existing.split('\n').where((value) => value.trim().isNotEmpty).toList();
    while (lines.isNotEmpty && '${lines.join('\n')}\n$line'.length > maxChars) {
      lines.removeAt(0);
    }
    final next = [...lines, line].join('\n');
    await write(next);
    return line;
  }

  /// Removes every line containing [needle]. Returns how many went.
  Future<int> remove(String needle) async {
    final existing = await read();
    if (existing.isEmpty) return 0;
    final lower = needle.toLowerCase();
    final kept = <String>[];
    var removed = 0;
    for (final line in existing.split('\n')) {
      if (line.toLowerCase().contains(lower)) {
        removed++;
        continue;
      }
      kept.add(line);
    }
    if (removed > 0) await write(kept.join('\n'));
    return removed;
  }
}
