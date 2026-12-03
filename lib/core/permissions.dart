// Dart - lib/core/permissions.dart - the permission gate for side effects
//
// Manual   : ask every time.
// Auto     : a small model reads the command and only risky ones ask.
// Unrestricted: never ask.
//
// The classifier is a plain completion against the same provider: no tools, no
// session, tiny output. When it fails (offline, 429, no key) the regex list in
// tools.dart decides, so the gate never silently opens.
import 'dart:async';

import 'package:flutter/foundation.dart' show visibleForTesting;

import 'llm.dart';
import 'settings.dart';

enum CommandVerdict { safe, risky }

class PermissionGate {
  /// Test seam: when set, it fully replaces the network classifier (cache
  /// included). Null in production, so public behaviour is unchanged.
  @visibleForTesting
  static Future<CommandVerdict?> Function(Settings settings, String action)?
      classifierOverride;
  /// Bounded cache: command text -> verdict. Enough for a session's repeats.
  static final Map<String, CommandVerdict> _cache = {};

  static int get cachedCount => _cache.length;

  static void clearCache() => _cache.clear();

  /// True when the user must be asked before this side effect runs.
  ///
  /// [flaggedByPattern] is the local regex verdict; it is the fallback when the
  /// classifier cannot answer, never an override of a confident classifier.
  static Future<bool> shouldAsk(
    Settings settings,
    String action, {
    required bool flaggedByPattern,
  }) async {
    if (!settings.confirmDestructive) return false;
    switch (settings.permissionMode) {
      case PermissionMode.unrestricted:
        return false;
      case PermissionMode.manual:
        return true;
      case PermissionMode.auto:
        final verdict = await classify(settings, action);
        if (verdict == null) return flaggedByPattern;
        return verdict == CommandVerdict.risky;
    }
  }

  /// One SAFE/RISKY answer, or null when the model could not be reached.
  static Future<CommandVerdict?> classify(Settings settings, String action) async {
    final override = classifierOverride;
    if (override != null) return override(settings, action);

    final key = '${settings.classifierModel}\u0000$action';
    final cached = _cache[key];
    if (cached != null) return cached;

    final base = settings.copyWith(
      model: settings.classifierModel,
      temperature: 0,
      maxTokens: 6,
      stream: false,
      fallbackModels: const [],
    );
    final client = LlmClient(base, sessionId: 'permission-gate');
    try {
      final turn = await client
          .chat(
            messages: [
              {
                'role': 'system',
                'content':
                    'You classify actions an Android agent wants to perform. '
                    'Answer with exactly one word: SAFE or RISKY.\n'
                    'RISKY means it can delete or overwrite user data, spend money, '
                    'uninstall or disable something, change system settings, contact '
                    'people, publish, or run code of unknown origin. '
                    'Reading, listing, copying to a new file and launching an app are SAFE.',
              },
              {'role': 'user', 'content': action},
            ],
            tools: const [],
          )
          .timeout(const Duration(seconds: 12));
      final word = turn.text.trim().toUpperCase();
      final verdict = word.contains('RISKY')
          ? CommandVerdict.risky
          : word.contains('SAFE')
              ? CommandVerdict.safe
              : null;
      if (verdict == null) return null;
      if (_cache.length > 240) _cache.clear();
      _cache[key] = verdict;
      return verdict;
    } on LlmException {
      return null;
    } catch (_) {
      return null;
    }
  }
}
