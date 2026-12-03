// Dart - lib/core/macros.dart - replayable tool sequences the agent records itself
import 'dart:convert';
import 'dart:io';

import 'package:path_provider/path_provider.dart';

class MacroStep {
  const MacroStep({required this.tool, required this.args});

  final String tool;
  final Map<String, dynamic> args;

  Map<String, dynamic> toJson() => {'tool': tool, 'args': args};

  factory MacroStep.fromJson(Map<String, dynamic> json) => MacroStep(
        tool: json['tool'] as String? ?? '',
        args: Map<String, dynamic>.from((json['args'] as Map?) ?? const {}),
      );
}

class Macro {
  const Macro({
    required this.id,
    required this.name,
    required this.steps,
    required this.createdAt,
  });

  final String id;
  final String name;
  final List<MacroStep> steps;
  final DateTime createdAt;

  Map<String, dynamic> toJson() => {
        'id': id,
        'name': name,
        'createdAt': createdAt.millisecondsSinceEpoch,
        'steps': [for (final step in steps) step.toJson()],
      };

  factory Macro.fromJson(Map<String, dynamic> json) => Macro(
        id: json['id'] as String? ?? '',
        name: json['name'] as String? ?? 'macro',
        createdAt: DateTime.fromMillisecondsSinceEpoch(json['createdAt'] as int? ?? 0),
        steps: [
          for (final step in (json['steps'] as List? ?? const []))
            MacroStep.fromJson(Map<String, dynamic>.from(step as Map)),
        ],
      );
}

class MacroStore {
  static const maxMacros = 20;
  static const maxSteps = 40;

  Future<File> _file() async {
    final base = await getApplicationSupportDirectory();
    return File('${base.path}/macros.json');
  }

  Future<List<Macro>> list() async {
    try {
      final file = await _file();
      if (!await file.exists()) return const [];
      final raw = jsonDecode(await file.readAsString());
      if (raw is! List) return const [];
      return [
        for (final item in raw)
          if (item is Map) Macro.fromJson(Map<String, dynamic>.from(item)),
      ];
    } catch (_) {
      return const [];
    }
  }

  Future<void> _write(List<Macro> macros) async {
    final file = await _file();
    await file.parent.create(recursive: true);
    await file.writeAsString(jsonEncode([for (final macro in macros) macro.toJson()]));
  }

  Future<Macro> save(String name, List<MacroStep> steps) async {
    final macros = List<Macro>.of(await list());
    final trimmed = steps.take(maxSteps).toList();
    final existing = macros.indexWhere(
      (macro) => macro.name.toLowerCase() == name.toLowerCase(),
    );
    final macro = Macro(
      id: existing >= 0 ? macros[existing].id : DateTime.now().microsecondsSinceEpoch.toString(),
      name: name,
      steps: trimmed,
      createdAt: DateTime.now(),
    );
    if (existing >= 0) {
      macros[existing] = macro;
    } else {
      macros.add(macro);
    }
    while (macros.length > maxMacros) {
      macros.removeAt(0);
    }
    await _write(macros);
    return macro;
  }

  Future<bool> delete(String name) async {
    final macros = List<Macro>.of(await list());
    final before = macros.length;
    macros.removeWhere((macro) => macro.name.toLowerCase() == name.toLowerCase());
    if (macros.length == before) return false;
    await _write(macros);
    return true;
  }

  Future<Macro?> find(String name) async {
    final macros = await list();
    for (final macro in macros) {
      if (macro.name.toLowerCase() == name.toLowerCase()) return macro;
    }
    return null;
  }
}
