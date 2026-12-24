// Dart - lib/core/runtime_config.dart - agent-editable settings, applied live
//
// The running agent (or you, via adb) can write agent-config.json in the app's
// support directory. The next message picks it up without reinstalling
// anything. This is the in-app "patch my own environment" hook.
import 'dart:convert';
import 'dart:io';
import 'dart:ui';

import 'package:path_provider/path_provider.dart';

import 'settings.dart';

class RuntimeConfig {
  static const fileName = 'agent-config.json';

  static Future<File> file() async {
    final base = await getApplicationSupportDirectory();
    return File('${base.path}/$fileName');
  }

  static Future<Map<String, dynamic>> read() async {
    try {
      final f = await file();
      if (!await f.exists()) return <String, dynamic>{};
      final raw = await f.readAsString();
      if (raw.trim().isEmpty) return <String, dynamic>{};
      final decoded = jsonDecode(raw);
      return decoded is Map ? Map<String, dynamic>.from(decoded) : <String, dynamic>{};
    } catch (_) {
      return <String, dynamic>{};
    }
  }

  static Future<void> write(Map<String, dynamic> patch) async {
    final f = await file();
    // read() may hand back a const map on some paths; copy before addAll.
    final current = Map<String, dynamic>.of(await read());
    current.addAll(patch);
    await f.parent.create(recursive: true);
    await f.writeAsString(const JsonEncoder.withIndent('  ').convert(current));
  }

  /// Accent colour override, "#RRGGBB". Null when absent or invalid.
  static Color? accent(Map<String, dynamic> overrides) {
    final raw = overrides['accent'];
    if (raw is! String) return null;
    var hex = raw.trim().replaceFirst('#', '');
    if (hex.length == 6) hex = 'FF$hex';
    final value = int.tryParse(hex, radix: 16);
    return value == null ? null : Color(value);
  }

  /// Applies the file over the saved settings, without touching prefs.
  /// Anything malformed is ignored rather than thrown: the file is written by
  /// a model, so strings for numbers and similar are normal.
  static Settings apply(Settings base, Map<String, dynamic> overrides) {
    if (overrides.isEmpty) return base;

    int? asInt(Object? value) => value is num
        ? value.toInt()
        : (value is String ? int.tryParse(value.trim()) : null);
    bool? asBool(Object? value) {
      if (value is bool) return value;
      if (value is String) {
        final text = value.trim().toLowerCase();
        if (text == 'true' || text == 'yes' || text == '1') return true;
        if (text == 'false' || text == 'no' || text == '0') return false;
      }
      return null;
    }

    String? asString(Object? value) =>
        value is String && value.trim().isNotEmpty ? value : null;

    return Settings(
      provider: base.provider,
      keys: base.keys,
      apiKey: base.apiKey,
      baseUrl: asString(overrides['baseUrl']) ?? base.baseUrl,
      model: asString(overrides['model']) ?? base.model,
      temperature: overrides.containsKey('temperature')
          ? (overrides['temperature'] is num
              ? (overrides['temperature'] as num).toDouble()
              : double.tryParse(overrides['temperature']?.toString() ?? ''))
          : base.temperature,
      maxTokens: overrides.containsKey('maxTokens')
          ? asInt(overrides['maxTokens'])
          : base.maxTokens,
      maxSteps: (asInt(overrides['maxSteps']) ?? base.maxSteps).clamp(0, 10000),
      stream: asBool(overrides['stream']) ?? base.stream,
      // Security-critical flags are never taken from the model-writable file:
      // otherwise the agent can switch off its own confirmation gate.
      allowWrites: base.allowWrites,
      confirmDestructive: base.confirmDestructive,
      permissionMode: base.permissionMode,
      returnToChatMode: base.returnToChatMode,
      classifierModel: base.classifierModel,
      showToolDetails: base.showToolDetails,
      vision: asBool(overrides['vision']) ?? base.vision,
      onboarded: base.onboarded,
      systemPrompt: asString(overrides['systemPrompt']) ?? base.systemPrompt,
      fallbackModels: base.fallbackModels,
      recentModels: base.recentModels,
      favoriteModels: base.favoriteModels,
      effortByModel: base.effortByModel,
      responsesModels: base.responsesModels,
    );
  }

  /// Deletes an override file. Saved settings take over again.
  static Future<void> clear() async {
    try {
      final f = await file();
      if (await f.exists()) await f.delete();
    } catch (_) {}
  }
}
