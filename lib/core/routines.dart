// Dart - lib/core/routines.dart - scheduled prompts (our own Tasker-lite)
import 'dart:convert';
import 'dart:io';

import 'package:path_provider/path_provider.dart';

class Routine {
  const Routine({
    required this.id,
    required this.name,
    required this.hour,
    required this.minute,
    required this.prompt,
    this.daily = true,
  });

  final String id;
  final String name;
  final int hour;
  final int minute;
  final String prompt;
  final bool daily;

  String get label {
    String two(int value) => value.toString().padLeft(2, '0');
    return '${two(hour)}:${two(minute)}${daily ? ' daily' : ''}';
  }

  /// Next occurrence, local time.
  DateTime get nextRun {
    final now = DateTime.now();
    var at = DateTime(now.year, now.month, now.day, hour, minute);
    if (!at.isAfter(now)) at = at.add(const Duration(days: 1));
    return at;
  }

  Map<String, dynamic> toJson() => {
        'id': id,
        'name': name,
        'hour': hour,
        'minute': minute,
        'prompt': prompt,
        'daily': daily,
      };

  factory Routine.fromJson(Map<String, dynamic> json) => Routine(
        id: json['id'] as String? ?? '',
        name: json['name'] as String? ?? 'routine',
        hour: (json['hour'] as num?)?.toInt() ?? 7,
        minute: (json['minute'] as num?)?.toInt() ?? 0,
        prompt: json['prompt'] as String? ?? '',
        daily: json['daily'] as bool? ?? true,
      );
}

class RoutineStore {
  Future<File> _file() async {
    final base = await getApplicationSupportDirectory();
    return File('${base.path}/routines.json');
  }

  Future<List<Routine>> list() async {
    try {
      final file = await _file();
      if (!await file.exists()) return const [];
      final raw = jsonDecode(await file.readAsString());
      if (raw is! List) return const [];
      return [
        for (final item in raw)
          if (item is Map) Routine.fromJson(Map<String, dynamic>.from(item)),
      ];
    } catch (_) {
      return const [];
    }
  }

  Future<void> _write(List<Routine> routines) async {
    final file = await _file();
    await file.parent.create(recursive: true);
    await file.writeAsString(jsonEncode([for (final routine in routines) routine.toJson()]));
  }

  Future<Routine> save(Routine routine) async {
    final routines = List<Routine>.of(await list());
    final index = routines.indexWhere(
      (item) => item.name.toLowerCase() == routine.name.toLowerCase(),
    );
    if (index >= 0) {
      routines[index] = routine;
    } else {
      routines.add(routine);
    }
    await _write(routines);
    return routine;
  }

  Future<bool> delete(String name) async {
    final routines = List.of(await list());
    final before = routines.length;
    routines.removeWhere((item) => item.name.toLowerCase() == name.toLowerCase());
    if (routines.length == before) return false;
    await _write(routines);
    return true;
  }

  Future<Routine?> find(String name) async {
    for (final routine in await list()) {
      if (routine.name.toLowerCase() == name.toLowerCase()) return routine;
    }
    return null;
  }
}
