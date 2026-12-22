// Dart - lib/core/settings.dart - provider config, stored on device
import 'dart:convert';

import 'package:shared_preferences/shared_preferences.dart';

import 'bridge.dart';
import 'secrets.dart';

/// How much the agent may do without asking.
///
/// Chosen by the user only. Nothing the agent can write
/// (agent-config.json) touches this: it is the permission gate itself.
enum PermissionMode {
  /// Every side effect that changes the phone asks first.
  manual,

  /// A small classifier reads each command. Only what it calls destructive asks.
  auto,

  /// Acts without asking. Still bounded by allowWrites and the tool set.
  unrestricted;

  String get label => switch (this) {
        PermissionMode.manual => 'Manual',
        PermissionMode.auto => 'Auto',
        PermissionMode.unrestricted => 'Unrestricted',
      };

  String get detail => switch (this) {
        PermissionMode.manual => 'Ask before every shell command or write.',
        PermissionMode.auto => 'A small model classifies each command; risky ones ask.',
        PermissionMode.unrestricted => 'Run everything without asking.',
      };

  static PermissionMode fromWire(Object? value, {bool legacyAutoApprove = false}) {
    for (final mode in PermissionMode.values) {
      if (mode.name == value) return mode;
    }
    return legacyAutoApprove ? PermissionMode.unrestricted : PermissionMode.manual;
  }
}

/// Whether finishing a screen-control session returns Mobile Agent to the front.
enum ReturnToChatMode {
  /// Let the agent decide per task via stop_screen_control's return_to_chat.
  auto,

  /// Always bring Mobile Agent back to the foreground.
  always,

  /// Stay in the target app on normal completion (errors and Stop still return).
  never;

  String get label => switch (this) {
        ReturnToChatMode.auto => 'Auto',
        ReturnToChatMode.always => 'Always',
        ReturnToChatMode.never => 'Never',
      };

  String get detail => switch (this) {
        ReturnToChatMode.auto =>
          'Let the agent decide — stay in apps you asked to open or play, return for answers.',
        ReturnToChatMode.always =>
          'Always come back to chat when screen control ends.',
        ReturnToChatMode.never =>
          'Stay in the target app on completion (errors and Stop still return).',
      };

  static ReturnToChatMode fromWire(Object? value) {
    for (final mode in ReturnToChatMode.values) {
      if (mode.name == value) return mode;
    }
    return ReturnToChatMode.auto;
  }

  /// Single source of truth for runtime cleanup and stop_screen_control.
  bool shouldBringToFront({bool? agentHint, bool failed = false}) {
    if (failed) return true;
    return switch (this) {
      ReturnToChatMode.always => true,
      ReturnToChatMode.never => false,
      ReturnToChatMode.auto => agentHint ?? true,
    };
  }
}

/// Presets that only need a base URL (and sometimes a model) to be usable.
/// They exist so switching providers does not mean deleting and retyping URLs.
class ProviderPreset {
  const ProviderPreset({
    required this.id,
    required this.label,
    required this.baseUrl,
    this.model,
    this.vision = true,
    this.hint = '',
  });

  final String id;
  final String label;
  final String baseUrl;
  final String? model;
  final bool vision;
  final String hint;

  static const opencode = ProviderPreset(
    id: 'opencode',
    label: 'OpenCode Go',
    baseUrl: 'https://opencode.ai/inference/go/openai/v1',
    model: 'qwen3.8-flash',
    hint: 'Subscription key from opencode.ai/console',
  );

  static const openrouter = ProviderPreset(
    id: 'openrouter',
    label: 'OpenRouter',
    baseUrl: 'https://openrouter.ai/api/v1',
    model: 'anthropic/claude-sonnet-4.5',
    hint: 'One key, every model',
  );

  static const openai = ProviderPreset(
    id: 'openai',
    label: 'OpenAI',
    baseUrl: 'https://api.openai.com/v1',
    model: 'gpt-4o-mini',
    hint: 'Uses /chat/completions',
  );

  static const groq = ProviderPreset(
    id: 'groq',
    label: 'Groq',
    baseUrl: 'https://api.groq.com/openai/v1',
    model: 'llama-3.3-70b-versatile',
    hint: 'Fast free tier, low token limits',
  );

  static const gemini = ProviderPreset(
    id: 'gemini',
    label: 'Google Gemini',
    baseUrl: 'https://generativelanguage.googleapis.com/v1beta/openai',
    model: 'gemini-3.5-flash-lite',
    hint: 'Free key from aistudio.google.com/apikey',
  );

  static const custom = ProviderPreset(
    id: 'custom',
    label: 'Custom',
    baseUrl: '',
    hint: 'Any OpenAI-compatible base URL',
  );

  static const all = <ProviderPreset>[
    opencode,
    openrouter,
    openai,
    groq,
    gemini,
    custom
  ];

  static ProviderPreset byId(String id) =>
      all.firstWhere((preset) => preset.id == id, orElse: () => custom);
}

class Settings {
  Settings({
    String? baseUrl,
    this.apiKey = '',
    String? model,
    this.temperature,
    this.maxTokens,
    this.maxSteps = 0,
    this.stream = true,
    this.allowWrites = true,
    this.confirmDestructive = true,
    PermissionMode? permissionMode,
    bool? autoApproveShell,
    this.returnToChatMode = ReturnToChatMode.auto,
    this.classifierModel = '',
    this.showToolDetails = false,
    bool? vision,
    this.onboarded = false,
    this.systemPrompt = '',
    List<String>? fallbackModels,
    this.provider = 'opencode',
    this.keys = const {},
    this.recentModels = const [],
    this.favoriteModels = const [],
    this.effortByModel = const {},
    this.responsesModels = const {},
  })  : permissionMode = permissionMode ??
            (autoApproveShell == true
                ? PermissionMode.unrestricted
                : PermissionMode.manual),
        baseUrl = (baseUrl == null || baseUrl.trim().isEmpty)
            ? defaultBaseUrl
            : baseUrl,
        model = (model == null || model.trim().isEmpty) ? defaultModel : model,
        fallbackModels = fallbackModels ?? const [],
        vision = vision ?? kModelSeesImages;

  /// Defaults come from lib/core/secrets.dart when it defines a preset.
  static String get defaultBaseUrl => kBaseUrl.trim().isEmpty
      ? ProviderPreset.openrouter.baseUrl
      : kBaseUrl.trim();

  static String get defaultModel =>
      kModel.trim().isEmpty ? ProviderPreset.openrouter.model! : kModel.trim();

  static List<String> get defaultFallbackModels =>
      List<String>.of(kFallbackModels);

  final String provider;
  final String baseUrl;
  final String apiKey;
  final String model;
  final double? temperature;
  final int? maxTokens;
  final int maxSteps;
  final bool stream;
  final bool allowWrites;
  final bool confirmDestructive;
  final PermissionMode permissionMode;
  final ReturnToChatMode returnToChatMode;
  final String classifierModel;
  final bool showToolDetails;
  final bool vision;
  final bool onboarded;
  final String systemPrompt;

  /// Effective user override for the classifier model, or empty when Auto mode
  /// should use the active regular [model]. Single source of truth for both
  /// [effectiveClassifierModel] and the Settings UI field.
  String get classifierModelOverride => classifierModel.trim();

  /// Model used by Auto permission mode. Empty means "use the active regular
  /// model" on every provider.
  String get effectiveClassifierModel =>
      classifierModelOverride.isEmpty ? model : classifierModelOverride;

  /// Kept as a readable alias: the old boolean meant "never ask".
  bool get autoApproveShell => permissionMode == PermissionMode.unrestricted;

  /// Per-model reasoning effort ("low" / "medium" / "high" / "max"). Empty
  /// means the provider default.
  final Map<String, String> effortByModel;

  String? effortFor(String id) => effortByModel[id];

  /// Model ids the provider catalog routes over the Responses API
  /// (`recommended_api == 'responses'`). Learned from /models on every
  /// catalog load and persisted here; empty until the first load.
  final Set<String> responsesModels;

  bool usesResponses(String id) => responsesModels.contains(id);

  /// A copy with the reasoning effort for [modelId] set. A null or empty
  /// [level] removes the override, which is how "Default" is stored.
  Settings withEffort(String modelId, String? level) {
    final next = Map<String, String>.of(effortByModel);
    if (level == null || level.isEmpty) {
      next.remove(modelId);
    } else {
      next[modelId] = level;
    }
    return copyWith(effortByModel: next);
  }

  /// Keys typed per provider, so switching does not lose the old one.
  final Map<String, String> keys;

  /// Newest first, capped when written.
  final List<String> recentModels;
  final List<String> favoriteModels;

  /// Tried in order when the primary model answers 429 or 5xx.
  final List<String> fallbackModels;

  String get effectiveApiKey {
    final typed = apiKey.trim();
    if (typed.isNotEmpty) return typed;
    final saved = (keys[provider] ?? '').trim();
    if (saved.isNotEmpty) return saved;
    return provider == 'opencode' ? kApiKey : '';
  }

  bool get hasKey => effectiveApiKey.isNotEmpty;

  Settings copyWith({
    String? provider,
    String? baseUrl,
    String? apiKey,
    String? model,
    double? temperature,
    bool clearTemperature = false,
    int? maxTokens,
    bool clearMaxTokens = false,
    int? maxSteps,
    bool? stream,
    bool? allowWrites,
    bool? confirmDestructive,
    PermissionMode? permissionMode,
    bool? autoApproveShell,
    ReturnToChatMode? returnToChatMode,
    String? classifierModel,
    bool? showToolDetails,
    bool? vision,
    bool? onboarded,
    String? systemPrompt,
    List<String>? fallbackModels,
    Map<String, String>? keys,
    List<String>? recentModels,
    List<String>? favoriteModels,
    Map<String, String>? effortByModel,
    Set<String>? responsesModels,
  }) =>
      Settings(
        provider: provider ?? this.provider,
        baseUrl: baseUrl ?? this.baseUrl,
        apiKey: apiKey ?? this.apiKey,
        model: model ?? this.model,
        temperature:
            clearTemperature ? null : (temperature ?? this.temperature),
        maxTokens: clearMaxTokens ? null : (maxTokens ?? this.maxTokens),
        maxSteps: maxSteps ?? this.maxSteps,
        stream: stream ?? this.stream,
        allowWrites: allowWrites ?? this.allowWrites,
        confirmDestructive: confirmDestructive ?? this.confirmDestructive,
        permissionMode: permissionMode ??
            (autoApproveShell == null
                ? this.permissionMode
                : (autoApproveShell
                    ? PermissionMode.unrestricted
                    : PermissionMode.manual)),
        returnToChatMode: returnToChatMode ?? this.returnToChatMode,
        classifierModel: classifierModel ?? this.classifierModel,
        showToolDetails: showToolDetails ?? this.showToolDetails,
        vision: vision ?? this.vision,
        onboarded: onboarded ?? this.onboarded,
        systemPrompt: systemPrompt ?? this.systemPrompt,
        fallbackModels: fallbackModels ?? this.fallbackModels,
        keys: keys ?? this.keys,
        recentModels: recentModels ?? this.recentModels,
        favoriteModels: favoriteModels ?? this.favoriteModels,
        effortByModel: effortByModel ?? this.effortByModel,
        responsesModels: responsesModels ?? this.responsesModels,
      );
  Map<String, dynamic> toJson() => {
        'provider': provider,
        'baseUrl': baseUrl,
        'apiKey': apiKey,
        'model': model,
        'temperature': temperature,
        'maxTokens': maxTokens,
        'maxSteps': maxSteps,
        'stream': stream,
        'allowWrites': allowWrites,
        'confirmDestructive': confirmDestructive,
        'permissionMode': permissionMode.name,
        'autoApproveShell': autoApproveShell,
        'returnToChatMode': returnToChatMode.name,
        'classifierModel': classifierModel,
        'showToolDetails': showToolDetails,
        'vision': vision,
        'onboarded': onboarded,
        'systemPrompt': systemPrompt,
        'fallbackModels': fallbackModels,
        'keys': keys,
        'recentModels': recentModels,
        'favoriteModels': favoriteModels,
        'effortByModel': effortByModel,
        'responsesModels': responsesModels.toList(),
      };

  factory Settings.fromJson(Map<String, dynamic> json) {
    final keys = <String, String>{
      for (final entry in (json['keys'] as Map? ?? const {}).entries)
        if (entry.value is String) entry.key.toString(): entry.value as String,
    };
    final provider = json['provider'] as String? ?? 'opencode';
    final apiKey = json['apiKey'] as String? ?? keys[provider] ?? '';
    return Settings(
      provider: provider,
      baseUrl: json['baseUrl'] as String?,
      apiKey: apiKey,
      model: json['model'] as String?,
      temperature: (json['temperature'] as num?)?.toDouble(),
      maxTokens: (json['maxTokens'] as num?)?.toInt(),
      maxSteps: (json['maxSteps'] as num?)?.toInt() ?? 0,
      stream: json['stream'] as bool? ?? true,
      allowWrites: json['allowWrites'] as bool? ?? true,
      confirmDestructive: json['confirmDestructive'] as bool? ?? true,
      permissionMode: json['permissionMode'] == null
          ? null
          : PermissionMode.fromWire(json['permissionMode']),
      autoApproveShell: json['permissionMode'] == null
          ? (json['autoApproveShell'] as bool? ?? false)
          : null,
      returnToChatMode: ReturnToChatMode.fromWire(json['returnToChatMode']),
      classifierModel: json['classifierModel'] as String? ?? '',
      showToolDetails: json['showToolDetails'] as bool? ?? false,
      vision: json['vision'] as bool?,
      onboarded: json['onboarded'] as bool? ?? false,
      systemPrompt: json['systemPrompt'] as String? ?? '',
      fallbackModels: [
        for (final model in (json['fallbackModels'] as List? ?? const []))
          if (model is String && model.trim().isNotEmpty) model.trim(),
      ],
      keys: keys,
      recentModels: [
        for (final model in (json['recentModels'] as List? ?? const []))
          if (model is String && model.isNotEmpty) model,
      ],
      favoriteModels: [
        for (final model in (json['favoriteModels'] as List? ?? const []))
          if (model is String && model.isNotEmpty) model,
      ],
      effortByModel: {
        for (final entry in (json['effortByModel'] as Map? ?? const {}).entries)
          if (entry.value is String && (entry.value as String).isNotEmpty)
            entry.key.toString(): entry.value as String,
      },
      responsesModels: {
        for (final model in (json['responsesModels'] as List? ?? const []))
          if (model is String && model.isNotEmpty) model,
      },
    );
  }
}

/// At-rest encryption for preference blobs that carry secrets (provider keys
/// in Settings, OAuth tokens in the MCP store). The blob is encrypted with an
/// Android-Keystore AES-GCM key on device; the `enc1:` prefix marks the
/// format so legacy plaintext blobs still load (and migrate on next save).
/// Where the native side is unavailable (host tests) the plaintext is stored
/// as-is — same format as before, never a crash.
const _encPrefix = 'enc1:';

Future<String> encryptAtRest(String plain) async {
  try {
    return '$_encPrefix${await Device.secureEncrypt(plain)}';
  } catch (_) {
    return plain;
  }
}

/// Inverse of [encryptAtRest]; null when an encrypted blob cannot be read
/// (key lost) so callers fall back to defaults instead of garbage.
Future<String?> decryptAtRest(String stored) async {
  if (!stored.startsWith(_encPrefix)) return stored;
  try {
    final plain =
        await Device.secureDecrypt(stored.substring(_encPrefix.length));
    return plain.isEmpty ? null : plain;
  } catch (_) {
    return null;
  }
}

class SettingsStore {
  // v2 splits provider from base URL and adds per-provider keys. Bumping the
  // key drops pre-release settings that predate provider selection.
  static const _key = 'mobile_agent.settings.v2';

  Future<Settings> load() async {
    final prefs = await SharedPreferences.getInstance();
    final raw = prefs.getString(_key);
    if (raw == null || raw.isEmpty) return Settings();
    final plain = await decryptAtRest(raw);
    if (plain == null || plain.isEmpty) return Settings();
    try {
      return Settings.fromJson(
          Map<String, dynamic>.from(jsonDecode(plain) as Map));
    } catch (_) {
      return Settings();
    }
  }

  Future<void> save(Settings settings) async {
    final prefs = await SharedPreferences.getInstance();
    await prefs.setString(
        _key, await encryptAtRest(jsonEncode(settings.toJson())));
  }
}
