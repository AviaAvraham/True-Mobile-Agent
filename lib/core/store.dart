// Dart - lib/core/store.dart - chat threads on disk
import 'dart:convert';
import 'dart:io';

import 'package:path_provider/path_provider.dart';

import 'models.dart';

class ThreadStore {
  ThreadStore(this.dir);

  final Directory dir;

  static Future<ThreadStore> open() async {
    final base = await getApplicationSupportDirectory();
    final threads = Directory('${base.path}/threads');
    if (!await threads.exists()) await threads.create(recursive: true);
    return ThreadStore(threads);
  }

  File _file(String id) => File('${dir.path}/$id.json');

  File _meta(String id) => File('${dir.path}/$id.meta');

  Future<List<ThreadMeta>> list() async {
    if (!await dir.exists()) return const [];
    final metas = <ThreadMeta>[];
    await for (final entity in dir.list()) {
      if (entity is! File) continue;
      if (entity.path.endsWith('.meta')) {
        final id = entity.path
            .split(Platform.pathSeparator)
            .last
            .replaceAll('.meta', '');
        // The json may have been listed first (order is not guaranteed on
        // every filesystem); never emit the same thread twice.
        if (metas.any((m) => m.id == id)) continue;
        try {
          final json = Map<String, dynamic>.from(
              jsonDecode(await entity.readAsString()) as Map);
          metas.add(ThreadMeta(
            id: json['id'] as String,
            title: json['title'] as String? ?? 'Chat',
            updatedAt: DateTime.fromMillisecondsSinceEpoch(
                json['updatedAt'] as int? ?? 0),
            count: (json['count'] as num?)?.toInt() ?? 0,
          ));
        } catch (_) {
          // Ignore a broken sidecar; a full read will rebuild it on next save.
        }
      } else if (entity.path.endsWith('.json')) {
        final id = entity.path
            .split(Platform.pathSeparator)
            .last
            .replaceAll('.json', '');
        if (metas.any((m) => m.id == id)) continue;
        // Legacy or interrupted write: fall back to reading the thread itself.
        try {
          final json = Map<String, dynamic>.from(
              jsonDecode(await entity.readAsString()) as Map);
          metas.add(ThreadMeta(
            id: json['id'] as String? ?? id,
            title: json['title'] as String? ?? 'Chat',
            updatedAt: DateTime.fromMillisecondsSinceEpoch(
                json['updatedAt'] as int? ?? 0),
            count: (json['messages'] as List?)?.length ?? 0,
          ));
        } catch (_) {}
      }
    }
    metas.sort((a, b) => b.updatedAt.compareTo(a.updatedAt));
    return metas;
  }

  Future<ChatThread?> load(String id) async {
    final file = _file(id);
    if (!await file.exists()) return null;
    try {
      return ChatThread.fromJson(Map<String, dynamic>.from(
          jsonDecode(await file.readAsString()) as Map));
    } catch (_) {
      return null;
    }
  }

  Future<void> save(ChatThread thread) async {
    thread.updatedAt = DateTime.now();
    final payload = <String, dynamic>{
      'id': thread.id,
      'title': thread.title,
      'updatedAt': thread.updatedAt.millisecondsSinceEpoch,
      'messages': [
        for (final message in _forDisk(thread.messages)) message.toJson()
      ],
    };
    // Write then rename, so a kill mid-write cannot truncate a saved chat.
    final tmp = File('${dir.path}/${thread.id}.json.tmp');
    await tmp.writeAsString(jsonEncode(payload), flush: true);
    await tmp.rename(_file(thread.id).path);
    await _meta(thread.id).writeAsString(jsonEncode({
      'id': thread.id,
      'title': thread.title,
      'updatedAt': thread.updatedAt.millisecondsSinceEpoch,
      'count': thread.messages.length,
    }));
  }

  Future<void> delete(String id) async {
    for (final file in [_file(id), _meta(id)]) {
      if (await file.exists()) await file.delete();
    }
  }

  /// Keeps files small without touching what is on screen: only the newest
  /// images keep their pixels on disk.
  List<ChatMessage> _forDisk(List<ChatMessage> messages) {
    final copy = List<ChatMessage>.of(messages);
    var kept = 0;
    for (var i = copy.length - 1; i >= 0; i--) {
      final message = copy[i];
      if (message.images.isEmpty) continue;
      kept += message.images.length;
      if (kept > 6) {
        copy[i] = message.copyWith(
          images: const [],
          text: '${message.text}\n[image not stored]'.trim(),
        );
      }
    }
    return copy;
  }

  Future<void> prune({int keep = 40}) async {
    final metas = await list();
    for (final meta in metas.skip(keep)) {
      await delete(meta.id);
    }
  }
}
