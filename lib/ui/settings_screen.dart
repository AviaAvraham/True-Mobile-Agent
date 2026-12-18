// Dart - lib/ui/settings_screen.dart - provider, behaviour, permissions
import 'dart:async';
import 'dart:convert';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../core/bridge.dart';
import '../core/llm.dart';
import '../core/mcp.dart';
import '../core/mcp_oauth.dart';
import '../core/models.dart';
import '../core/perm_flow.dart';
import '../core/settings.dart';
import '../state/app_state.dart';
import 'route_observer.dart';
import 'theme.dart';
import 'usage_screen.dart';
import 'widgets.dart';

class SettingsScreen extends StatefulWidget {
  const SettingsScreen({super.key, this.modelsFetcher});

  /// Optional test seam for [_ModelPicker]; production uses [LlmClient].
  final Future<List<ModelInfo>> Function(Settings)? modelsFetcher;

  @override
  State<SettingsScreen> createState() => _SettingsScreenState();
}

class _SettingsScreenState extends State<SettingsScreen>
    with WidgetsBindingObserver, RouteAware {
  late final AppState _app;
  late final TextEditingController _baseUrl;
  late final TextEditingController _apiKey;
  late final TextEditingController _model;
  late final TextEditingController _fallback;
  late final TextEditingController _classifierModel;
  late final TextEditingController _temperature;
  late final TextEditingController _maxTokens;
  late final TextEditingController _maxSteps;
  late final TextEditingController _systemPrompt;
  late final TextEditingController _memory;
  late String _provider;
  late bool _stream;
  late bool _allowWrites;
  late bool _confirmDestructive;
  late PermissionMode _permissionMode;
  late bool _showUsage;
  bool _revealKey = false;
  bool _testing = false;
  bool _memoryDirty = false;
  Timer? _saveTimer;
  bool _loopRunning = false;
  String _loopResult = '';

  /// A grant whose verdict arrives later: the user is inside the system
  /// Settings page or its runtime dialog and this screen sees them come
  /// back on resume.
  PermKind? _pendingGrant;

  /// Settings category page: 0 = category list, otherwise the page whose
  /// cards were moved under [_categoryTitle]. Cards themselves are unchanged;
  /// the build just offers them per page so each screen stays short.
  int _page = 0;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _app = AppScope.read(context);
    final settings = _app.settings;
    _baseUrl = TextEditingController(text: settings.baseUrl);
    _apiKey = TextEditingController(text: settings.apiKey);
    _model = TextEditingController(text: settings.model);
    _fallback = TextEditingController(text: settings.fallbackModels.join(', '));
    _classifierModel = TextEditingController();
    _temperature =
        TextEditingController(text: settings.temperature?.toString() ?? '');
    _maxTokens =
        TextEditingController(text: settings.maxTokens?.toString() ?? '');
    _maxSteps = TextEditingController(text: settings.maxSteps.toString());
    _systemPrompt = TextEditingController(text: settings.systemPrompt);
    _memory = TextEditingController(text: _app.memory);
    _seedControllers(settings);
    // Shown: read the real state rather than trusting the boot snapshot.
    // A grant that landed outside this screen (system Settings, adb) is
    // on the rows at first paint.
    unawaited(_app.refreshPermissions());
  }

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    routeObserver.subscribe(this, ModalRoute.of(context) as PageRoute);
  }

  /// Seeds every controller/field from [s] (initState + restore-defaults).
  void _seedControllers(Settings s) {
    _baseUrl.text = s.baseUrl;
    _apiKey.text = s.apiKey;
    _model.text = s.model;
    _fallback.text = s.fallbackModels.join(', ');
    _classifierModel.text = s.classifierModelOverride;
    _temperature.text = s.temperature?.toString() ?? '';
    _maxTokens.text = s.maxTokens?.toString() ?? '';
    _maxSteps.text = s.maxSteps.toString();
    _systemPrompt.text = s.systemPrompt;
    _provider = s.provider;
    _stream = s.stream;
    _allowWrites = s.allowWrites;
    _confirmDestructive = s.confirmDestructive;
    _permissionMode = s.permissionMode;
    _showUsage = s.showToolDetails;
  }

  @override
  void dispose() {
    _saveTimer?.cancel();
    WidgetsBinding.instance.removeObserver(this);
    routeObserver.unsubscribe(this);
    _app.permDialogHook = null;
    _app.permStateHook = null;
    _baseUrl.dispose();
    _apiKey.dispose();
    _model.dispose();
    _fallback.dispose();
    _classifierModel.dispose();
    _temperature.dispose();
    _maxTokens.dispose();
    _maxSteps.dispose();
    _systemPrompt.dispose();
    _memory.dispose();
    super.dispose();
  }

  Settings _collect() {
    final temperature = double.tryParse(_temperature.text.trim());
    final maxTokens = int.tryParse(_maxTokens.text.trim());
    final maxSteps = int.tryParse(_maxSteps.text.trim());
    final keys = Map<String, String>.of(_app.settings.keys);
    if (_apiKey.text.trim().isEmpty) {
      keys.remove(_provider);
    } else {
      keys[_provider] = _apiKey.text.trim();
    }
    return _app.settings.copyWith(
      provider: _provider,
      keys: keys,
      baseUrl: _baseUrl.text.trim().isEmpty
          ? Settings.defaultBaseUrl
          : _baseUrl.text.trim(),
      apiKey: _apiKey.text.trim(),
      model: _model.text.trim().isEmpty
          ? Settings.defaultModel
          : _model.text.trim(),
      temperature: temperature,
      clearTemperature: temperature == null,
      maxTokens: maxTokens,
      clearMaxTokens: maxTokens == null,
      maxSteps: (maxSteps ?? _app.settings.maxSteps).clamp(0, 80),
      stream: _stream,
      allowWrites: _allowWrites,
      confirmDestructive: _confirmDestructive,
      permissionMode: _permissionMode,
      classifierModel: _classifierModel.text.trim(),
      showToolDetails: _showUsage,
      systemPrompt: _systemPrompt.text.trim(),
      fallbackModels: [
        for (final model in _fallback.text.split(','))
          if (model.trim().isNotEmpty) model.trim(),
      ],
    );
  }

  /// Autosave: every change persists without a Save button. Switches/chips
  /// persist immediately; text fields debounce so a burst of keystrokes is
  /// one write. Memory keeps its own card Save (it is not a Settings field).
  void _persistNow() {
    _saveTimer?.cancel();
    unawaited(_app.updateSettings(_collect()));
  }

  void _scheduleAutosave() {
    _saveTimer?.cancel();
    _saveTimer = Timer(const Duration(milliseconds: 600), _persistNow);
  }

  void _flushAutosave() {
    if (_saveTimer?.isActive ?? false) {
      _saveTimer?.cancel();
      _persistNow();
    }
  }

  /// Reset Settings fields to defaults. API keys, memory, MCP servers,
  /// permissions and chats are deliberately untouched.
  Future<void> _restoreDefaults() async {
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (dialog) => AlertDialog(
        backgroundColor: kPanel,
        title: const Text('Restore default settings?',
            style: TextStyle(fontSize: 16, color: kText)),
        content: const Text(
          'Provider, model, behaviour, permission mode, step limits and the '
          'extra system prompt go back to defaults.\n\n'
          'Kept: your API keys, memory, MCP servers, permissions and chats.',
          style: TextStyle(fontSize: 13, color: kDim, height: 1.45),
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.of(dialog).pop(false),
            style: TextButton.styleFrom(foregroundColor: kDim),
            child: const Text('Cancel'),
          ),
          FilledButton(
            onPressed: () => Navigator.of(dialog).pop(true),
            style: FilledButton.styleFrom(
              backgroundColor: kDanger,
              foregroundColor: Colors.white,
            ),
            child: const Text('Restore defaults'),
          ),
        ],
      ),
    );
    if (confirmed != true || !mounted) return;
    _saveTimer?.cancel();
    final defaults = Settings().copyWith(keys: _app.settings.keys);
    await _app.updateSettings(defaults);
    if (!mounted) return;
    setState(() => _seedControllers(defaults));
    ScaffoldMessenger.of(context).showSnackBar(
      const SnackBar(content: Text('Settings restored to defaults')),
    );
  }

  // ---- permission grants ---------------------------------------------------
  //
  // One flow for every row: re-read the state, then hand off to the system.
  // The hand-off resolves on the platform's own events, never a timer: the
  // runtime dialog's answer push, the appop watch that fires when the
  // platform commits the grant, and the resume from a Settings page or
  // MIUI's out-of-task flows. Shown and re-focused, the rows re-read their
  // state. A still-missing permission ends in the explain sheet, never a
  // silently stuck "grant" button.

  Future<void> _grant(PermKind kind) async {
    final result = await attemptGrant(
      readGranted: () => _readGranted(kind),
      openSystem: () => _openSystem(kind),
    );
    if (!mounted) return;
    switch (result.outcome) {
      case GrantOutcome.alreadyGranted:
        await _app.refresh();
        if (!mounted) return;
        _snack('${kind.label} is already granted');
      case GrantOutcome.systemOpened:
        // Nothing here: the dialog answer, the appop watch and the resume
        // close the loop.
    }
  }

  /// The row's own definition of granted, straight from the device.
  Future<bool> _readGranted(PermKind kind) async {
    switch (kind) {
      case PermKind.allFiles:
        return await Device.allFiles();
      case PermKind.screenControl:
        var status = await Device.accessibilityStatus();
        if (status['connected'] == true) return true;
        if (status['enabled'] != true) return false;
        // Enabled but not bound yet: MIUI rebinds on its own cadence. One
        // bounded wait, then whatever the state says stands.
        await Future<void>.delayed(const Duration(seconds: 2));
        status = await Device.accessibilityStatus();
        return status['connected'] == true;
      case PermKind.media:
        return (await Device.deviceInfo())['media'] == true;
      case PermKind.notifications:
        return (await Device.deviceInfo())['notifications'] == true;
      case PermKind.calendar:
        return await Device.calendarAccess();
    }
  }

  Future<void> _openSystem(PermKind kind) async {
    // Every system hand-off arms the platform's own triggers. The appop
    // watch covers every kind: a runtime grant, MIUI's gallery hand-off for
    // media, and even the All-files appop commit. The dialog answer arms
    // only for the runtime rows; the Settings pages owe the resume.
    _pendingGrant = kind;
    _armStateWatcher(kind);
    switch (kind) {
      case PermKind.allFiles:
        await Device.requestAllFiles();
      case PermKind.screenControl:
        await Device.openAccessibilitySettings();
      case PermKind.media:
        _armDialogAnswer(kind);
        await Device.requestMedia();
      case PermKind.notifications:
        _armDialogAnswer(kind);
        await Device.requestNotifications();
      case PermKind.calendar:
        _armDialogAnswer(kind);
        await Device.requestCalendar();
    }
  }

  /// The runtime dialog usually answers without pausing the app, so the
  /// native answer push resolves the loop instead of a resume. The push is
  /// only a hint, never the verdict: the row's own state is re-read before
  /// anything is reported, and a "granted" push whose state has not landed
  /// reports nothing — the appop watch or the resume still owes the close.
  void _armDialogAnswer(PermKind kind) {
    _app.permDialogHook = (pushGranted) {
      // A resume or the appop watch may already have resolved this grant,
      // so only a matching pending consumes the push.
      if (_pendingGrant != kind) return;
      unawaited(_resolveDialogAnswer(kind, pushGranted));
    };
  }

  Future<void> _resolveDialogAnswer(PermKind kind, bool pushGranted) async {
    if (!mounted || _pendingGrant != kind) return;
    final nowGranted = await _readGranted(kind);
    if (!mounted || _pendingGrant != kind) return;
    switch (verdictOnDialogAnswer(
        pushGranted: pushGranted, nowGranted: nowGranted)) {
      case ReturnVerdict.none:
        // The grant may still be mid-flight; the watch and the resume are
        // armed.
        return;
      case ReturnVerdict.granted:
        await _finishGranted(kind);
      case ReturnVerdict.stillMissing:
        await _finishStillMissing(kind);
    }
  }

  /// The appop watch fired: the platform says this package's permission
  /// state changed, which is the state source itself — not a guess. Not a
  /// verdict on its own: only a pending that now reads granted closes
  /// here; a still-missing one keeps waiting, because the change may be
  /// for another permission mid-flow and the dialog answer or the resume
  /// still owes the dead-end verdict.
  void _armStateWatcher(PermKind kind) {
    _app.permStateHook = () {
      if (!mounted || _pendingGrant != kind) return;
      unawaited(_resolveStatePush(kind));
    };
  }

  Future<void> _resolveStatePush(PermKind kind) async {
    if (!mounted || _pendingGrant != kind) return;
    final nowGranted = await _readGranted(kind);
    if (!mounted || _pendingGrant != kind) return;
    if (nowGranted) await _finishGranted(kind);
  }

  /// Closes a grant loop that went through the system: re-read the state,
  /// report success, or show exactly what is still missing.
  Future<void> _resolveReturn(PermKind? pending) async {
    final granted = pending == null ? false : await _readGranted(pending);
    switch (verdictOnReturn(pending: pending, nowGranted: granted)) {
      case ReturnVerdict.none:
        return;
      case ReturnVerdict.granted:
        await _finishGranted(pending!);
      case ReturnVerdict.stillMissing:
        await _finishStillMissing(pending!);
    }
  }

  /// The permission is real now: drop the pending state, disarm the
  /// watchers and refresh so the row flips immediately.
  Future<void> _finishGranted(PermKind kind) async {
    if (_pendingGrant != kind) return;
    _pendingGrant = null;
    _disarmWatchers();
    await _app.refresh();
    if (!mounted) return;
    _snack('${kind.label} granted');
  }

  /// The user came back without the permission: refresh the row and end in
  /// the explain sheet, never a silently stuck "grant" button.
  Future<void> _finishStillMissing(PermKind kind) async {
    if (_pendingGrant != kind) return;
    _pendingGrant = null;
    _disarmWatchers();
    await _app.refresh();
    if (!mounted) return;
    await _showExplainSheet(kind);
  }

  void _disarmWatchers() {
    _app.permDialogHook = null;
    _app.permStateHook = null;
  }

  void _snack(String text) {
    if (!mounted) return;
    ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text(text)));
  }

  Future<void> _showExplainSheet(PermKind kind) async {
    final explain = explainFor(kind);
    await showModalBottomSheet<void>(
      context: context,
      backgroundColor: kPanel,
      showDragHandle: true,
      isScrollControlled: true,
      builder: (sheet) => SafeArea(
        child: Padding(
          padding: const EdgeInsets.fromLTRB(18, 0, 18, 18),
          child: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              Text(explain.title,
                  style: const TextStyle(
                      fontSize: 16, fontWeight: FontWeight.w600, color: kText)),
              const SizedBox(height: 8),
              Text(explain.body,
                  style:
                      const TextStyle(fontSize: 13, color: kDim, height: 1.45)),
              const SizedBox(height: 10),
              Text('BY HAND',
                  style: kMono.copyWith(
                      fontSize: 10.5, color: kDim, letterSpacing: 1.1)),
              const SizedBox(height: 4),
              Text(explain.byHand,
                  style: const TextStyle(
                      fontSize: 12.5, color: kText, height: 1.45)),
              const SizedBox(height: 10),
              Text('FROM A COMPUTER',
                  style: kMono.copyWith(
                      fontSize: 10.5, color: kDim, letterSpacing: 1.1)),
              const SizedBox(height: 6),
              _AdbLine(command: explain.adb),
            ],
          ),
        ),
      ),
    );
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state != AppLifecycleState.resumed) return;
    // The system Settings pages and MIUI's out-of-task dialogs all come
    // back through a resume: re-read the pending permission and let the
    // verdict close the loop. The pending is not consumed eagerly, so a
    // grant that lands a moment later still has the appop watch armed.
    unawaited(_resolveReturn(_pendingGrant));
  }

  @override
  void didPopNext() {
    // Focused again: something sat above this route and is gone. The rows
    // re-read the real state so nothing stale survives the trip.
    unawaited(_app.refreshPermissions());
  }

  void _selectProvider(ProviderPreset preset) {
    if (preset.id == _provider) return;
    _saveTimer?.cancel();
    // Keep any key typed for the provider being left inside a single atomic
    // Settings write so concurrent encrypted saves cannot land out of order.
    final keys = Map<String, String>.of(_app.settings.keys);
    final leavingKey = _apiKey.text.trim();
    if (leavingKey.isEmpty) {
      keys.remove(_provider);
    } else {
      keys[_provider] = leavingKey;
    }
    setState(() {
      _provider = preset.id;
      if (preset.baseUrl.isNotEmpty) _baseUrl.text = preset.baseUrl;
      if (preset.model != null) _model.text = preset.model!;
      _apiKey.text = keys[preset.id] ?? '';
      _fallback.text = preset.id == 'opencode'
          ? Settings.defaultFallbackModels.join(', ')
          : '';
      _classifierModel.text = '';
    });
    unawaited(_app.updateSettings(_collect().copyWith(keys: keys)));
  }

  Future<void> _test() async {
    setState(() => _testing = true);
    try {
      final settings = _collect();
      final models = await LlmClient(settings).modelsDetailed();
      if (!mounted) return;
      final contains = models.any((model) => model.id == settings.model);
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(
          content: Text(
            models.isEmpty
                ? 'Reached the provider but it listed no models.'
                : 'Connected. ${models.length} models available'
                    '${contains ? ', including ${modelDisplayName(models, settings.model)}' : ''}.',
          ),
        ),
      );
    } catch (e) {
      if (!mounted) return;
      ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text('$e')));
    } finally {
      if (mounted) setState(() => _testing = false);
    }
  }

  Future<void> _measureScreenLoop() async {
    setState(() {
      _loopRunning = true;
      _loopResult = '';
    });
    final started = DateTime.now();
    try {
      // Stay inside this screen: a home/back probe would replace the route and
      // take the measured line with it.
      final steps = jsonEncode([
        {'op': 'find', 'text': 'a', 'optional': true},
        {
          'op': 'swipe',
          'x1': 540,
          'y1': 1500,
          'x2': 540,
          'y2': 800,
          'durationMs': 220,
          'optional': true,
        },
        {'op': 'sleep', 'ms': 250},
        {'op': 'find', 'text': 'a', 'optional': true},
      ]);
      final raw = await Device.runSteps(steps);
      debugPrint('screen-loop $raw');
      final parsed = jsonDecode(raw) as Map;
      final roundTrip = DateTime.now().difference(started).inMilliseconds;
      if (!mounted) return;
      setState(() {
        _loopResult = '${parsed['steps']} steps · '
            '${parsed['totalMs']} ms in the bridge · '
            '$roundTrip ms round trip';
      });
    } catch (e) {
      if (!mounted) return;
      setState(() => _loopResult = 'Failed: $e');
    } finally {
      if (mounted) setState(() => _loopRunning = false);
    }
  }

  // ---- tools & MCP servers -------------------------------------------------

  final Set<String> _mcpBusy = {};
  bool _googleConnecting = false;
  bool _googleExpanded = false;

  Future<void> _storeMcp(McpServerConfig next) async {
    final exists = _app.mcpServers.any((s) => s.id == next.id);
    await _app.saveMcpServers([
      for (final s in _app.mcpServers) s.id == next.id ? next : s,
      if (!exists) next,
    ]);
  }

  /// Discover a server's tools and cache them; the agent offers exactly the
  /// cached list until the next successful connect.
  Future<bool> _mcpConnect(McpServerConfig server,
      {bool silent = false}) async {
    if (_mcpBusy.contains(server.id)) return false;
    setState(() => _mcpBusy.add(server.id));
    try {
      final tools =
          await McpClient(server, onTokenRefreshed: _storeMcp).discover();
      // Re-read: discover() may have refreshed tokens (persisted via the
      // callback) — writing back the stale snapshot would revert them.
      final fresh = _app.mcpServers
          .firstWhere((s) => s.id == server.id, orElse: () => server);
      await _storeMcp(fresh.copyWith(tools: tools, lastError: ''));
      if (!silent && mounted) {
        _snack('${server.name} connected · ${tools.length} tools');
      }
      return true;
    } catch (e) {
      final message = e is McpException ? e.message : '$e';
      final fresh = _app.mcpServers
          .firstWhere((s) => s.id == server.id, orElse: () => server);
      await _storeMcp(fresh.copyWith(lastError: message));
      if (!silent && mounted) {
        _snack('${server.name}: $message');
      }
      return false;
    } finally {
      if (mounted) setState(() => _mcpBusy.remove(server.id));
    }
  }

  /// Unified Google connect: one OAuth sign-in for the chosen presets'
  /// scopes (reused when an existing grant already covers them), then
  /// silent tool discovery. Presets Google did not grant stay disabled;
  /// unchosen baseline servers are disabled, not deleted.
  Future<void> _connectGoogle({bool force = false}) async {
    if (_googleConnecting) {
      return;
    }
    setState(() => _googleConnecting = true);
    try {
      final endpoints = {for (final p in baselineMcpServers) p.endpoint};
      final scopes = baselineScopesFor(endpoints);
      final donor =
          force ? null : reusableGoogleConfig(_app.mcpServers, scopes);
      var clientId = donor?.clientId ?? '';
      var clientSecret = donor?.clientSecret ?? '';
      var refreshToken = donor?.refreshToken ?? '';
      var accessToken = donor?.token ?? '';
      var accessExpiryMs = donor?.accessExpiryMs ?? 0;
      var effectiveEndpoints = endpoints;
      if (donor == null) {
        for (final s in _app.mcpServers) {
          if (s.isGoogle && s.clientId.isNotEmpty) {
            clientId = s.clientId;
            clientSecret = s.clientSecret;
            break;
          }
        }
        if (clientId.isEmpty) {
          clientId = kDefaultGoogleOAuthClientId;
        }
        // Bundled Android client is secretless; manual Desktop clients
        // must supply their secret.
        var androidRedirect = clientId == kDefaultGoogleOAuthClientId;
        if (androidRedirect) {
          clientSecret = '';
        } else if (clientSecret.isEmpty) {
          clientSecret = kDefaultGoogleOAuthClientSecret;
        }
        if (clientId.isEmpty || (!androidRedirect && clientSecret.isEmpty)) {
          final creds = await _askClientIdDialog(
            'Google',
            initialId: clientId,
            initialSecret: clientSecret,
          );
          if (creds == null || !mounted) {
            return;
          }
          clientId = creds.id;
          androidRedirect = clientId == kDefaultGoogleOAuthClientId;
          clientSecret = androidRedirect ? '' : creds.secret;
        }
        if (clientId.isEmpty ||
            (!androidRedirect && clientSecret.isEmpty) ||
            !mounted) {
          return;
        }
        try {
          final tokens = await McpOAuth().signIn(
            clientId: clientId,
            clientSecret: clientSecret,
            androidRedirect: androidRedirect,
            scopes: scopes,
            open: (url) => Device.openUrl(url, partial: false),
          );
          accessToken = tokens.accessToken;
          accessExpiryMs = tokens.expiryMs;
          if (tokens.refreshToken.isNotEmpty) {
            refreshToken = tokens.refreshToken;
          }
          if (tokens.scopes.isNotEmpty) {
            final granted = tokens.scopes.toSet();
            effectiveEndpoints = {
              for (final p in baselineMcpServers)
                if (granted.containsAll(p.scopes)) p.endpoint,
            };
            if (effectiveEndpoints.isEmpty) {
              if (!mounted) {
                return;
              }
              _snack('Google granted no usable access — nothing connected');
              return;
            }
          }
        } catch (e) {
          if (!mounted) {
            return;
          }
          _snack(
              'Google sign-in failed: ${e is McpException ? e.message : e}');
          return;
        }
      }
      if (!mounted) {
        return;
      }
      await _app.saveMcpServers(applyGoogleConnection(
        _app.mcpServers,
        effectiveEndpoints,
        token: accessToken,
        refreshToken: refreshToken,
        clientId: clientId,
        clientSecret: clientSecret,
        accessExpiryMs: accessExpiryMs,
      ));
      if (!mounted) {
        return;
      }
      var failures = 0;
      for (final preset in baselineMcpServers) {
        if (!effectiveEndpoints.contains(preset.endpoint)) {
          continue;
        }
        final cfg = _app.mcpServers
            .firstWhere((s) => s.endpoint == preset.endpoint);
        if (!await _mcpConnect(cfg, silent: true)) {
          failures++;
        }
        if (!mounted) {
          return;
        }
      }
      if (!mounted) {
        return;
      }
      final toolTotal = [
        for (final s in _app.mcpServers)
          if (effectiveEndpoints.contains(s.endpoint)) s.tools.length,
      ].fold<int>(0, (a, b) => a + b);
      _snack(failures == 0
          ? 'Google connected · ${effectiveEndpoints.length} services, $toolTotal tools'
          : 'Google connected with errors · $failures service(s) failed — see list');
    } finally {
      if (mounted) {
        setState(() => _googleConnecting = false);
      }
    }
  }

  McpPreset? _baselinePresetFor(McpServerConfig s) {
    final ep = s.endpoint.endsWith('/mcp/v1self')
        ? '${s.endpoint.substring(0, s.endpoint.length - 6)}v1'
        : s.endpoint;
    for (final p in baselineMcpServers) {
      if (p.endpoint == ep) {
        return p;
      }
    }
    return null;
  }

  bool _isBaselineGoogle(McpServerConfig s) => _baselinePresetFor(s) != null;

  /// One collapsed entry for all baseline Google servers (Google itself
  /// has no single endpoint — one per product — but the agent already
  /// sees their merged tools).
  Widget _googleGroupTile(List<McpServerConfig> servers) {
    final google = [for (final s in servers) if (_isBaselineGoogle(s)) s];
    if (google.isEmpty) {
      return const SizedBox.shrink();
    }
    var tools = 0;
    var anyOn = false;
    for (final s in google) {
      tools += s.tools.length;
      if (s.enabled && s.tools.isNotEmpty) {
        anyOn = true;
      }
    }
    return Padding(
      padding: const EdgeInsets.only(bottom: 12),
      child: Column(
        children: [
          InkWell(
            onTap: () => setState(() => _googleExpanded = !_googleExpanded),
            child: Padding(
              padding: const EdgeInsets.symmetric(vertical: 8),
              child: Row(
                children: [
                  Icon(
                    anyOn ? Icons.check_circle : Icons.radio_button_unchecked,
                    size: 16,
                    color: anyOn ? kOk : kDim,
                  ),
                  const SizedBox(width: 10),
                  Expanded(
                    child: Column(
                      crossAxisAlignment: CrossAxisAlignment.start,
                      children: [
                        const Text('Google Workspace',
                            style:
                                TextStyle(fontSize: 14, color: kText)),
                        Text('${google.length} services · $tools tools',
                            style: const TextStyle(
                                fontSize: 11.5, color: kDim)),
                      ],
                    ),
                  ),
                  Icon(
                      _googleExpanded
                          ? Icons.expand_less
                          : Icons.expand_more,
                      color: kDim),
                ],
              ),
            ),
          ),
          if (_googleExpanded)
            for (final s in google) _mcpServerTile(s),
        ],
      ),
    );
  }

  Future<void> _mcpRemove(McpServerConfig server) async {
    await _app.saveMcpServers(
      [for (final s in _app.mcpServers) if (s.id != server.id) s],
    );
    if (!mounted) return;
    _snack('${server.name} removed');
  }

  /// Fallback Google setup (no bundled creds): the user creates a
  /// Desktop-app OAuth client in their own Google Cloud project and pastes
  /// ID + secret here. Stored only on this phone (encrypted at rest).
  Future<({String id, String secret})?> _askClientIdDialog(
    String serverName, {
    String initialId = '',
    String initialSecret = '',
  }) async {
    final controller = TextEditingController(text: initialId);
    final secretController = TextEditingController(text: initialSecret);
    final creds = await showDialog<({String id, String secret})>(
      context: context,
      builder: (dialog) => AlertDialog(
        backgroundColor: kPanel,
        title: Text(
          'Sign in to $serverName',
          style: const TextStyle(fontSize: 16, color: kText),
        ),
        content: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            const Text(
              'One-time setup (about 2 minutes, one page):\n'
              '1. Open console.cloud.google.com → Personal mode onboarding.\n'
              '2. Create or pick a project, Application type: Desktop app.\n'
              '3. Agree to the policy — Google enables the APIs and creates the client for you.\n'
              '4. Paste Client ID and Client Secret here, then Continue.',
              style: TextStyle(fontSize: 12.5, color: kDim, height: 1.45),
            ),
            const SizedBox(height: 12),
            TextField(
              controller: controller,
              autocorrect: false,
              enableSuggestions: false,
              decoration: const InputDecoration(
                labelText: 'OAuth Client ID',
                hintText: '…apps.googleusercontent.com',
              ),
            ),
            const SizedBox(height: 12),
            TextField(
              controller: secretController,
              autocorrect: false,
              enableSuggestions: false,
              obscureText: true,
              decoration: const InputDecoration(
                labelText: 'OAuth Client Secret',
                hintText: 'GOCSPX-…',
              ),
            ),
          ],
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.of(dialog).pop(),
            style: TextButton.styleFrom(foregroundColor: kDim),
            child: const Text('Cancel'),
          ),
          FilledButton(
            onPressed: () {
              final value = controller.text.trim();
              if (value.isEmpty) {
                ScaffoldMessenger.of(dialog).showSnackBar(
                  const SnackBar(content: Text('Paste the Client ID first')),
                );
                return;
              }
              Navigator.of(dialog).pop(
                (id: value, secret: secretController.text.trim()),
              );
            },
            style: FilledButton.styleFrom(
              backgroundColor: kAccent,
              foregroundColor: const Color(0xFF170C03),
            ),
            child: const Text('Continue to sign-in'),
          ),
        ],
      ),
    );
    Future.delayed(const Duration(milliseconds: 400), () {
      controller.dispose();
      secretController.dispose();
    });
    return creds;
  }

  /// Browser OAuth sign-in for a Google MCP server: consent in a Custom
  /// Tab, tokens stored on the config, refreshed transparently afterwards.
  Future<void> _mcpSignIn(McpServerConfig server) async {
    var cfg = server;
    // Bundled Android client is secretless; manual Desktop clients need one.
    if (cfg.clientId.isEmpty ||
        (cfg.clientId != kDefaultGoogleOAuthClientId &&
            cfg.clientSecret.isEmpty)) {
      var id = cfg.clientId.isNotEmpty
          ? cfg.clientId
          : kDefaultGoogleOAuthClientId;
      var secret = id == kDefaultGoogleOAuthClientId
          ? ''
          : (cfg.clientSecret.isNotEmpty
              ? cfg.clientSecret
              : kDefaultGoogleOAuthClientSecret);
      if (id.isEmpty ||
          (id != kDefaultGoogleOAuthClientId && secret.isEmpty)) {
        final creds = await _askClientIdDialog(
          cfg.name,
          initialId: id,
          initialSecret: secret,
        );
        if (creds == null || !mounted) return;
        id = creds.id;
        secret =
            id == kDefaultGoogleOAuthClientId ? '' : creds.secret;
      }
      if (id.isEmpty ||
          (id != kDefaultGoogleOAuthClientId && secret.isEmpty) ||
          !mounted) {
        return;
      }
      cfg = cfg.copyWith(clientId: id, clientSecret: secret);
      await _storeMcp(cfg);
      if (!mounted) return;
    }
    if (_mcpBusy.contains(cfg.id)) return;
    setState(() => _mcpBusy.add(cfg.id));
    var signedIn = false;
    try {
      final tokens = await McpOAuth().signIn(
        clientId: cfg.clientId,
        clientSecret: cfg.clientId == kDefaultGoogleOAuthClientId
            ? ''
            : cfg.clientSecret,
        androidRedirect: cfg.clientId == kDefaultGoogleOAuthClientId,
        scopes:
            cfg.scopes.isNotEmpty ? cfg.scopes : _scopesForEndpoint(cfg.endpoint),
        open: (url) => Device.openUrl(url, partial: false),
      );
      cfg = cfg.copyWith(
        token: tokens.accessToken,
        refreshToken: tokens.refreshToken.isNotEmpty
            ? tokens.refreshToken
            : cfg.refreshToken,
        accessExpiryMs: tokens.expiryMs,
        lastError: '',
      );
      await _storeMcp(cfg);
      signedIn = true;
      if (!mounted) return;
      _snack('${cfg.name} signed in');
    } catch (e) {
      if (!mounted) return;
      _snack('${cfg.name}: ${e is McpException ? e.message : e}');
    } finally {
      if (mounted) setState(() => _mcpBusy.remove(cfg.id));
    }
    if (!mounted || !signedIn) return;
    await _mcpConnect(cfg);
  }

  /// Add (existing == null) or edit a custom MCP server: name, endpoint and
  /// an optional bearer token (PAT / access token).
  Future<void> _showMcpDialog([McpServerConfig? existing]) async {
    final nameC = TextEditingController(text: existing?.name ?? '');
    final urlC = TextEditingController(text: existing?.endpoint ?? '');
    final tokenC = TextEditingController(text: existing?.token ?? '');
    final initialClientId = (existing?.clientId.isNotEmpty ?? false)
        ? existing!.clientId
        : (existing?.isGoogle ?? false)
            ? kDefaultGoogleOAuthClientId
            : '';
    final clientC = TextEditingController(text: initialClientId);
    final initialClientSecret =
        (existing?.clientSecret.isNotEmpty ?? false)
            ? existing!.clientSecret
            : (existing?.isGoogle ?? false)
                ? kDefaultGoogleOAuthClientSecret
                : '';
    final secretC = TextEditingController(text: initialClientSecret);
    final saved = await showDialog<McpServerConfig>(
      context: context,
      builder: (dialog) => AlertDialog(
        backgroundColor: kPanel,
        title: Text(
          existing == null ? 'Add MCP server' : 'Edit MCP server',
          style: const TextStyle(fontSize: 16, color: kText),
        ),
        content: SingleChildScrollView(
          child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            TextField(
              controller: nameC,
              autocorrect: false,
              decoration: const InputDecoration(labelText: 'Name'),
            ),
            const SizedBox(height: 10),
            TextField(
              controller: urlC,
              autocorrect: false,
              keyboardType: TextInputType.url,
              decoration: const InputDecoration(
                labelText: 'Endpoint URL',
                hintText: 'https://example.com/mcp',
              ),
            ),
            const SizedBox(height: 10),
            TextField(
              controller: tokenC,
              autocorrect: false,
              enableSuggestions: false,
              obscureText: true,
              decoration: const InputDecoration(
                labelText: 'Token (optional)',
                hintText: 'Bearer token or API key',
              ),
            ),
            const SizedBox(height: 10),
            TextField(
              controller: clientC,
              autocorrect: false,
              enableSuggestions: false,
              decoration: const InputDecoration(
                labelText: 'OAuth Client ID (Google servers)',
              ),
            ),
            const SizedBox(height: 10),
            TextField(
              controller: secretC,
              autocorrect: false,
              enableSuggestions: false,
              obscureText: true,
              decoration: const InputDecoration(
                labelText: 'OAuth Client Secret (Google servers)',
              ),
            ),
          ],
          ),
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.of(dialog).pop(),
            style: TextButton.styleFrom(foregroundColor: kDim),
            child: const Text('Cancel'),
          ),
          FilledButton(
            onPressed: () {
              final endpoint = urlC.text.trim();
              if (!_mcpEndpointOk(endpoint)) {
                ScaffoldMessenger.of(dialog).showSnackBar(
                  const SnackBar(
                    content: Text(
                        'Use an https endpoint (http only for loopback/LAN)'),
                  ),
                );
                return;
              }
              final host = Uri.tryParse(endpoint)?.host ?? '';
              final name = nameC.text.trim().isNotEmpty
                  ? nameC.text.trim()
                  : (host.isNotEmpty ? host : 'MCP server');
              final built = existing == null
                  ? McpServerConfig(
                      id: 'custom-${DateTime.now().microsecondsSinceEpoch}',
                      name: name,
                      endpoint: endpoint,
                      token: tokenC.text.trim(),
                      clientId: clientC.text.trim(),
                      clientSecret: secretC.text.trim(),
                    )
                  : existing.copyWith(
                      name: name,
                      endpoint: endpoint,
                      token: tokenC.text.trim(),
                      clientId: clientC.text.trim().isNotEmpty
                          ? clientC.text.trim()
                          : existing.clientId,
                      clientSecret: secretC.text.trim().isNotEmpty
                          ? secretC.text.trim()
                          : existing.clientSecret,
                    );
              Navigator.of(dialog).pop(built);
            },
            style: FilledButton.styleFrom(
              backgroundColor: kAccent,
              foregroundColor: const Color(0xFF170C03),
            ),
            child: const Text('Save & connect'),
          ),
        ],
      ),
    );
    // The dialog route is still animating out when the future completes;
    // disposing now throws used-after-dispose in the exiting subtree.
    Future.delayed(const Duration(milliseconds: 400), () {
      nameC.dispose();
      urlC.dispose();
      tokenC.dispose();
      clientC.dispose();
      secretC.dispose();
    });
    if (saved == null || !mounted) return;
    if (!_mcpEndpointOk(saved.endpoint)) {
      _snack('Use an https endpoint (http only for loopback/LAN)');
      return;
    }
    await _storeMcp(saved);
    if (!mounted) return;
    await _mcpConnect(saved);
  }

  Future<void> _showTermuxSheet() async {
    final installed = _app.device['termux'] == true;
    final ready = _app.device['termuxReady'] == true;
    await showModalBottomSheet<void>(
      context: context,
      backgroundColor: kPanel,
      showDragHandle: true,
      isScrollControlled: true,
      builder: (sheet) => SafeArea(
        child: Padding(
          padding: const EdgeInsets.fromLTRB(18, 0, 18, 18),
          child: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              const Text('Termux',
                  style: TextStyle(
                      fontSize: 16, fontWeight: FontWeight.w600, color: kText)),
              const SizedBox(height: 8),
              Text(
                ready
                    ? 'Ready: the agent can run shell commands, Python and git on this phone.'
                    : installed
                        ? 'Installed, but Mobile Agent cannot run commands yet.'
                        : 'Not installed.',
                style: const TextStyle(
                    fontSize: 13, color: kDim, height: 1.45),
              ),
              if (!ready) ...[
                const SizedBox(height: 10),
                const Text(
                  'SETUP',
                  style: TextStyle(
                      fontSize: 10.5, color: kDim, letterSpacing: 1.1),
                ),
                const SizedBox(height: 4),
                const Text(
                  '1. Install Termux from F-Droid and open it once.\n'
                  '2. In Termux, allow external apps:',
                  style: TextStyle(fontSize: 12.5, color: kText, height: 1.45),
                ),
                const SizedBox(height: 6),
                const _AdbLine(
                  command:
                      'echo "allow-external-apps=true" >> ~/.termux/termux.properties',
                ),
                const SizedBox(height: 6),
                const Text(
                  '3. The first shell command asks Android for the Run commands permission.',
                  style: TextStyle(fontSize: 12.5, color: kText, height: 1.45),
                ),
              ],
              if (installed) ...[
                const SizedBox(height: 12),
                FilledButton(
                  onPressed: () async {
                    Navigator.of(sheet).pop();
                    try {
                      await Device.openApp('com.termux');
                    } catch (e) {
                      if (!mounted) return;
                      _snack('Could not open Termux: $e');
                    }
                  },
                  style: FilledButton.styleFrom(
                    backgroundColor: kAccent,
                    foregroundColor: const Color(0xFF170C03),
                    minimumSize: const Size(0, 38),
                  ),
                  child: const Text('Open Termux'),
                ),
              ],
            ],
          ),
        ),
      ),
    );
  }

  Future<void> _showShizukuSheet() async {
    final installed = _app.device['shizuku'] == true;
    await showModalBottomSheet<void>(
      context: context,
      backgroundColor: kPanel,
      showDragHandle: true,
      builder: (sheet) => SafeArea(
        child: Padding(
          padding: const EdgeInsets.fromLTRB(18, 0, 18, 18),
          child: Column(
            mainAxisSize: MainAxisSize.min,
            crossAxisAlignment: CrossAxisAlignment.start,
            children: [
              const Text('Shizuku',
                  style: TextStyle(
                      fontSize: 16, fontWeight: FontWeight.w600, color: kText)),
              const SizedBox(height: 8),
              Text(
                installed ? 'Detected on this phone.' : 'Not installed.',
                style: const TextStyle(
                    fontSize: 13, color: kDim, height: 1.45),
              ),
              const SizedBox(height: 8),
              const Text(
                'Apps that use Shizuku get adb-shell powers without root: '
                'silent installs, permission grants, appop and settings '
                'changes for other apps.',
                style: TextStyle(fontSize: 12.5, color: kText, height: 1.45),
              ),
              const SizedBox(height: 8),
              const Text(
                'Mobile Agent only detects it here; it does not use Shizuku itself.',
                style: TextStyle(fontSize: 12.5, color: kDim, height: 1.45),
              ),
            ],
          ),
        ),
      ),
    );
  }

  Future<void> _pickModel({
    TextEditingController? target,
    String title = 'Model',
  }) async {
    FocusScope.of(context).unfocus();
    final controller = target ?? _model;
    final picked = await showModalBottomSheet<String>(
      context: context,
      isScrollControlled: true,
      backgroundColor: kPanel,
      showDragHandle: true,
      builder: (_) => _ModelPicker(
        settings: _collect(),
        current: controller.text.trim(),
        title: title,
        fetcher: widget.modelsFetcher,
      ),
    );
    if (!mounted) return;
    if (picked != null && picked.isNotEmpty) {
      setState(() => controller.text = picked);
      _persistNow();
    }
  }

  @override
  Widget build(BuildContext context) {
    final app = AppScope.of(context);
    final usingBuiltInKey =
        _apiKey.text.trim().isEmpty && app.settings.effectiveApiKey.isNotEmpty;
    if (!_memoryDirty && _memory.text != app.memory) {
      _memory.text = app.memory;
    }

    final grantedCount = [
      app.allFiles,
      app.screenControl,
      app.mediaAccess,
      app.calendarAccess,
      app.notificationsAllowed,
    ].where((e) => e).length;
    final mcpOn = app.mcpServers.where((s) => s.enabled).length;

    return PopScope(
      // Category pages are state, not routes: system back returns to the
      // category list instead of leaving Settings.
      canPop: _page == 0,
      onPopInvokedWithResult: (didPop, _) {
        _flushAutosave();
        if (!didPop) {
          setState(() => _page = 0);
        }
      },
      child: Scaffold(
      appBar: AppBar(
        title: Text(_page == 0 ? 'Settings' : _categoryTitle(_page)),
        leading: IconButton(
          icon: Icon(Icons.arrow_back),
          onPressed: () {
            _flushAutosave();
            if (_page == 0) {
              Navigator.of(context).maybePop();
            } else {
              setState(() => _page = 0);
            }
          },
        ),
      ),
      body: ListView(
        // A fresh scroll position per category: the root list must not
        // inherit a subpage's offset (or the reverse).
        key: ValueKey(_page),
        padding: EdgeInsets.fromLTRB(14, 8, 14, 32),
        children: [
          if (_page == 0) ...[
            _categoryTile(
              icon: Icons.smart_toy_outlined,
              title: 'Model',
              subtitle: 'Provider, API key and model',
              color: const Color(0xFFF59E0B),
              onTap: () => _openCategory(1),
            ),
            _categoryTile(
              icon: Icons.tune,
              title: 'Behaviour',
              subtitle: 'Responses, writes, permission mode, prompt and memory',
              color: const Color(0xFF2DD4BF),
              onTap: () => _openCategory(2),
            ),
            _categoryTile(
              icon: Icons.shield_outlined,
              title: 'Phone access',
              subtitle: 'Permissions and on-device tools',
              color: const Color(0xFF4ADE80),
              status: '$grantedCount/5 granted',
              onTap: () => _openCategory(3),
            ),
            _categoryTile(
              icon: Icons.hub_outlined,
              title: 'Connections',
              subtitle: 'MCP servers',
              color: const Color(0xFFA78BFA),
              status: app.mcpServers.isEmpty ? 'none' : '$mcpOn on',
              onTap: () => _openCategory(4),
            ),
            _categoryTile(
              icon: Icons.info_outline,
              title: 'About',
              subtitle: 'Diagnostics and build info',
              color: const Color(0xFF60A5FA),
              onTap: () => _openCategory(5),
            ),
          ],
          if (_page == 1)
          SectionCard(
            title: 'Provider',
            trailing: Row(
              mainAxisSize: MainAxisSize.min,
              children: [
                TextButton(
                  onPressed: () => Navigator.of(context).push(
                    MaterialPageRoute<void>(
                      builder: (_) => UsageScreen(settings: _collect()),
                    ),
                  ),
                  style: TextButton.styleFrom(
                    foregroundColor: kAccent,
                    padding: EdgeInsets.zero,
                    minimumSize: Size(0, 28),
                  ),
                  child: Text('Usage', style: TextStyle(fontSize: 12.5)),
                ),
                const SizedBox(width: 14),
                TextButton(
                  onPressed: _testing ? null : _test,
                  style: TextButton.styleFrom(
                    foregroundColor: kAccent,
                    padding: EdgeInsets.zero,
                    minimumSize: Size(0, 28),
                  ),
                  child: _testing
                      ? SizedBox(
                          width: 14,
                          height: 14,
                          child: CircularProgressIndicator(
                              strokeWidth: 1.4, color: kAccent),
                        )
                      : Text('Test', style: TextStyle(fontSize: 12.5)),
                ),
              ],
            ),
            children: [
              Wrap(
                spacing: 8,
                runSpacing: 8,
                children: [
                  for (final preset in ProviderPreset.all)
                    ChoiceChip(
                      label: Text(
                        preset.label,
                        style: TextStyle(
                          fontSize: 12,
                          color: _provider == preset.id
                              ? Color(0xFF170C03)
                              : kText,
                        ),
                      ),
                      selected: _provider == preset.id,
                      selectedColor: kAccent,
                      checkmarkColor: const Color(0xFF170C03),
                      backgroundColor: kPanelHi,
                      side: BorderSide(color: kLine),
                      // Re-tapping the selected chip fires onSelected(false);
                      // ignoring it keeps unsaved field edits intact.
                      onSelected: (selected) {
                        if (selected) _selectProvider(preset);
                      },
                    ),
                ],
              ),
              SizedBox(height: 6),
              Text(
                ProviderPreset.byId(_provider).hint,
                style: TextStyle(fontSize: 11.5, color: kDim),
              ),
              SizedBox(height: 10),
              TextField(
                controller: _baseUrl,
                onChanged: (_) => _scheduleAutosave(),
                keyboardType: TextInputType.url,
                autocorrect: false,
                decoration: InputDecoration(
                  labelText: 'Base URL',
                  hintText: 'https://opencode.ai/inference/go/openai/v1',
                ),
              ),
              SizedBox(height: 10),
              TextField(
                controller: _apiKey,
                obscureText: !_revealKey,
                autocorrect: false,
                enableSuggestions: false,
                onChanged: (_) {
                  setState(() {});
                  _scheduleAutosave();
                },
                decoration: InputDecoration(
                  labelText: usingBuiltInKey
                      ? 'API key (from secrets.dart)'
                      : 'API key',
                  hintText: usingBuiltInKey
                      ? 'Building with the key from secrets.dart'
                      : 'sk-…',
                  suffixIcon: IconButton(
                    icon: Icon(
                      _revealKey
                          ? Icons.visibility_off_outlined
                          : Icons.visibility_outlined,
                      size: 18,
                    ),
                    onPressed: () => setState(() => _revealKey = !_revealKey),
                  ),
                ),
              ),
              SizedBox(height: 10),
              Text(
                'The picker lists whatever the provider reports at /models. '
                'OpenCode Console free models (…-free, big-pickle) only run '
                'inside OpenCode itself: a third-party app gets 429, so they '
                'are not offered here. Go models are the ones that work.',
                style: TextStyle(fontSize: 11.5, color: kDim, height: 1.45),
              ),
              SizedBox(height: 10),
              TextField(
                controller: _model,
                onChanged: (_) => _scheduleAutosave(),
                autocorrect: false,
                decoration: InputDecoration(
                  labelText: 'Model',
                  hintText: Settings.defaultModel,
                  suffixIcon: IconButton(
                    tooltip: 'Pick from provider',
                    icon: Icon(Icons.list_alt, size: 18),
                    onPressed: _pickModel,
                  ),
                ),
              ),
              SizedBox(height: 10),
              TextField(
                controller: _fallback,
                onChanged: (_) => _scheduleAutosave(),
                autocorrect: false,
                decoration: InputDecoration(
                  labelText: 'Fallback models',
                  hintText: 'comma separated, tried on 429/5xx',
                ),
              ),
              SizedBox(height: 10),
              ListenableBuilder(
                listenable: Listenable.merge([_model, _classifierModel]),
                builder: (context, _) {
                  final regularModel = _model.text.trim().isEmpty
                      ? Settings.defaultModel
                      : _model.text.trim();
                  final hasOverride = Settings(
                    provider: _provider,
                    classifierModel: _classifierModel.text,
                  ).classifierModelOverride.isNotEmpty;
                  return TextField(
                    controller: _classifierModel,
                    onChanged: (_) => _scheduleAutosave(),
                    autocorrect: false,
                    enableSuggestions: false,
                    decoration: InputDecoration(
                      labelText: 'Classifier model',
                      hintText: 'Same as model',
                      helperText: hasOverride
                          ? 'Used by Auto mode'
                          : 'Auto mode · using $regularModel',
                      helperMaxLines: 2,
                      helperStyle: TextStyle(fontSize: 11, color: kDim),
                      suffixIcon: Row(
                        mainAxisSize: MainAxisSize.min,
                        children: [
                          if (hasOverride)
                            IconButton(
                              tooltip: 'Use regular model',
                              visualDensity: VisualDensity.compact,
                              constraints: const BoxConstraints(
                                  minWidth: 40, minHeight: 44),
                              icon: Icon(Icons.close, size: 17),
                              onPressed: () {
                                _classifierModel.clear();
                                _persistNow();
                              },
                            ),
                          IconButton(
                            tooltip: 'Pick classifier model from provider',
                            visualDensity: VisualDensity.compact,
                            constraints: const BoxConstraints(
                                minWidth: 40, minHeight: 44),
                            icon: Icon(Icons.list_alt, size: 18),
                            onPressed: () => _pickModel(
                              target: _classifierModel,
                              title: 'Classifier model',
                            ),
                          ),
                        ],
                      ),
                    ),
                  );
                },
              ),
              SizedBox(height: 12),
              Row(
                children: [
                  Expanded(
                    child: TextField(
                      controller: _temperature,
                      onChanged: (_) => _scheduleAutosave(),
                      keyboardType:
                          TextInputType.numberWithOptions(decimal: true),
                      decoration: InputDecoration(
                          labelText: 'Temperature', hintText: 'default'),
                    ),
                  ),
                  SizedBox(width: 10),
                  Expanded(
                    child: TextField(
                      controller: _maxTokens,
                      onChanged: (_) => _scheduleAutosave(),
                      keyboardType: TextInputType.number,
                      decoration: InputDecoration(
                          labelText: 'Max tokens', hintText: 'default'),
                    ),
                  ),
                ],
              ),
            ],
          ),
          if (_page == 2)
          SectionCard(
            title: 'Behaviour',
            children: [
              _switchRow('Stream responses', 'Show words as they arrive',
                  _stream, (v) {
                setState(() => _stream = v);
                _persistNow();
              }),
              _switchRow('Allow writes', 'Create, edit and delete files',
                  _allowWrites, (v) {
                setState(() => _allowWrites = v);
                _persistNow();
              }),
              _switchRow(
                  'Confirm destructive actions',
                  'Ask before delete or overwrite (off = act without asking)',
                  _confirmDestructive, (v) {
                setState(() => _confirmDestructive = v);
                _persistNow();
              }),
              const SizedBox(height: 4),
              Align(
                alignment: AlignmentDirectional.centerStart,
                child: Text('Permission mode',
                    style: TextStyle(fontSize: 13.5, color: kText)),
              ),
              const SizedBox(height: 6),
              Wrap(
                spacing: 8,
                runSpacing: 8,
                children: [
                  for (final mode in PermissionMode.values)
                    ChoiceChip(
                      label: Text(mode.label,
                          style: const TextStyle(fontSize: 12)),
                      selected: _permissionMode == mode,
                      showCheckmark: false,
                      selectedColor: kAccentSoft,
                      backgroundColor: kPanelHi,
                      side: BorderSide(
                          color: _permissionMode == mode ? kAccent : kLine),
                      labelStyle: TextStyle(
                        color: _permissionMode == mode ? kAccent : kText,
                      ),
                      onSelected: (_) {
                        setState(() => _permissionMode = mode);
                        // Applies immediately, like the composer chip:
                        // backing out of Settings without Save must not
                        // silently discard a mode change.
                        unawaited(_app.updateSettings(
                          _app.settings.copyWith(permissionMode: mode),
                        ));
                      },
                    ),
                ],
              ),
              const SizedBox(height: 6),
              Text(
                _permissionMode.detail,
                style: TextStyle(fontSize: 11.5, color: kDim, height: 1.4),
              ),
              _switchRow('Show token usage', 'Under each answer', _showUsage,
                  (v) {
                setState(() => _showUsage = v);
                _persistNow();
              }),
              SizedBox(height: 6),
              TextField(
                controller: _maxSteps,
                onChanged: (_) => _scheduleAutosave(),
                keyboardType: TextInputType.number,
                decoration: InputDecoration(
                  labelText: 'Max steps per message',
                  helperText: '0 = no limit',
                  helperStyle: TextStyle(color: kDim, fontSize: 11.5),
                ),
              ),
            ],
          ),
          if (_page == 3)
          SectionCard(
            title: 'Permissions',
            trailing: TextButton(
              onPressed: () => app.refresh(),
              style: TextButton.styleFrom(
                foregroundColor: kAccent,
                padding: EdgeInsets.zero,
                minimumSize: Size(0, 28),
              ),
              child: Text('Refresh', style: TextStyle(fontSize: 12.5)),
            ),
            children: [
              PermRow(
                label: 'All files access',
                ok: app.allFiles,
                actionLabel: app.allFiles ? 'granted' : 'grant',
                onAction: () => _grant(PermKind.allFiles),
                detail: 'Read and write anywhere in shared storage',
              ),
              PermRow(
                label: 'Screen control',
                ok: app.screenControl,
                actionLabel: app.screenControl ? 'granted' : 'grant',
                onAction: () => _grant(PermKind.screenControl),
                detail: 'Read the screen, tap, swipe, type in other apps',
              ),
              PermRow(
                label: 'Photos and video',
                ok: app.mediaAccess,
                actionLabel: app.mediaAccess ? 'granted' : 'grant',
                onAction: () => _grant(PermKind.media),
                detail: 'Used for list_media; file paths work without it',
              ),
              PermRow(
                label: 'Calendar (read-only)',
                ok: app.calendarAccess,
                actionLabel: app.calendarAccess ? 'granted' : 'grant',
                onAction: () => _grant(PermKind.calendar),
                detail:
                    'calendar read/write; no OAuth',
              ),
              PermRow(
                label: 'Notifications',
                ok: app.notificationsAllowed,
                actionLabel: app.notificationsAllowed ? 'granted' : 'grant',
                onAction: () => _grant(PermKind.notifications),
                detail: 'Keeps long runs alive and visible',
              ),
            ],
          ),
          if (_page == 3)
          SectionCard(
            title: 'Tools',
            trailing: TextButton(
              onPressed: () => app.refresh(),
              style: TextButton.styleFrom(
                foregroundColor: kAccent,
                padding: EdgeInsets.zero,
                minimumSize: Size(0, 28),
              ),
              child: Text('Refresh', style: TextStyle(fontSize: 12.5)),
            ),
            children: [
              PermRow(
                label: 'Termux',
                ok: app.device['termuxReady'] == true,
                actionLabel: app.device['termuxReady'] == true
                    ? 'ready'
                    : app.device['termux'] == true
                        ? 'set up'
                        : 'recommended',
                onAction: _showTermuxSheet,
                detail:
                    'Recommended — shell, Python, git and APK builds (run_command)',
              ),
              PermRow(
                label: 'Shizuku',
                ok: app.device['shizuku'] == true,
                actionLabel: app.device['shizuku'] == true
                    ? 'detected'
                    : 'not installed',
                onAction: _showShizukuSheet,
                detail:
                    'Apps that use it get adb-shell powers without root; detected only here',
              ),
            ],
          ),
          if (_page == 4)
          SectionCard(
            title: 'MCP servers',
            trailing: TextButton(
              onPressed: () => _showMcpDialog(),
              style: TextButton.styleFrom(
                foregroundColor: kAccent,
                padding: EdgeInsets.zero,
                minimumSize: Size(0, 28),
              ),
              child: Text('Add custom', style: TextStyle(fontSize: 12.5)),
            ),
            children: [
              Text(
                'External tools the agent can call, from servers you connect. '
                'Only add servers you trust — their tool text reaches the model.',
                style: TextStyle(fontSize: 12, color: kDim, height: 1.45),
              ),
              const SizedBox(height: 10),
              if (app.mcpServers.isEmpty)
                Text(
                  'No servers connected yet.',
                  style: TextStyle(fontSize: 12.5, color: kDim),
                ),
              for (final server in app.mcpServers)
                if (!_isBaselineGoogle(server)) _mcpServerTile(server),
              _googleGroupTile(app.mcpServers),
              Text(
                'GOOGLE',
                style: kMono.copyWith(
                    fontSize: 10.5, color: kDim, letterSpacing: 1.1),
              ),
              const SizedBox(height: 6),
              PermRow(
                label: 'Google Workspace',
                ok: app.mcpServers
                    .any((s) => _isBaselineGoogle(s) && s.refreshToken.isNotEmpty),
                actionLabel: _googleConnecting
                    ? 'Working…'
                    : app.mcpServers.any(_isBaselineGoogle)
                        ? 'Reconnect'
                        : 'Connect',
                onAction: _googleConnecting
                    ? () {}
                    : () => _connectGoogle(
                          force: app.mcpServers.any(_isBaselineGoogle),
                        ),
                detail: 'One sign-in for Gmail, Calendar, Drive, Docs, '
                    'Sheets, Slides, Chat and Tasks. Google shows every '
                    'permission before you approve — untick there whatever '
                    'you don\'t want. Tokens refresh automatically.',
              ),
              Text(
                'Custom servers take a token or API key via Add custom.',
                style: TextStyle(fontSize: 11.5, color: kDim, height: 1.45),
              ),
            ],
          ),
          if (_page == 2)
          SectionCard(
            title: 'System prompt',
            children: [
              TextField(
                controller: _systemPrompt,
                onChanged: (_) => _scheduleAutosave(),
                minLines: 3,
                maxLines: 8,
                style: kMono.copyWith(color: kText, fontSize: 12.5),
                decoration: InputDecoration(
                  hintText:
                      'Extra instructions appended to the built-in prompt',
                ),
              ),
            ],
          ),
          if (_page == 2)
          SectionCard(
            title: 'Memory',
            trailing: TextButton(
              onPressed: () async {
                final messenger = ScaffoldMessenger.of(context);
                await app.setMemory(_memory.text);
                if (!mounted) return;
                setState(() => _memoryDirty = false);
                messenger.showSnackBar(
                  const SnackBar(content: Text('Memory saved')),
                );
              },
              style: TextButton.styleFrom(
                foregroundColor: kAccent,
                padding: EdgeInsets.zero,
                minimumSize: Size(0, 28),
              ),
              child: Text('Save', style: TextStyle(fontSize: 12.5)),
            ),
            children: [
              TextField(
                controller: _memory,
                minLines: 3,
                maxLines: 10,
                onChanged: (_) => setState(() => _memoryDirty = true),
                style: kMono.copyWith(color: kText, fontSize: 12.5),
                decoration: InputDecoration(
                  hintText:
                      'Facts the agent keeps about you. It can add its own with remember.',
                ),
              ),
              SizedBox(height: 6),
              Text(
                '${_memory.text.length} of 12000 characters · loaded into every session',
                style: kMono.copyWith(fontSize: 10.5, color: kDim),
              ),
            ],
          ),
          if (_page == 5)
          SectionCard(
            title: 'Screen loop',
            children: [
              Text(
                'Screen actions run on the phone in one bridge call. This measures '
                'a home + swipe + find + back sequence.',
                style: TextStyle(fontSize: 12, color: kDim, height: 1.4),
              ),
              const SizedBox(height: 8),
              Row(
                children: [
                  FilledButton(
                    onPressed: _loopRunning ? null : _measureScreenLoop,
                    style: FilledButton.styleFrom(
                      backgroundColor: kAccent,
                      foregroundColor: const Color(0xFF170C03),
                      minimumSize: const Size(0, 38),
                    ),
                    child: Text(_loopRunning ? 'Running…' : 'Measure'),
                  ),
                  const SizedBox(width: 12),
                  Expanded(
                    child: Text(
                      _loopResult.isEmpty ? 'Not measured yet.' : _loopResult,
                      style: kMono.copyWith(fontSize: 10.5, color: kText),
                    ),
                  ),
                ],
              ),
            ],
          ),
          if (_page == 5)
          SectionCard(
            title: 'About',
            children: [
              Text(
                'Mobile Agent${app.device['versionName'] is String && (app.device['versionName'] as String).isNotEmpty ? ' ${app.device['versionName']}' : ''}',
                style: TextStyle(fontSize: 14, color: kText),
              ),
              SizedBox(height: 4),
              Text(
                'Tools: ${app.capabilities.keys.where((k) => app.capabilities[k] == true).join(', ')}',
                style: kMono.copyWith(fontSize: 11),
              ),
              SizedBox(height: 4),
              Text(
                app.runtimeOverrides.isEmpty
                    ? 'No runtime overrides.'
                    : 'Runtime overrides: ${app.runtimeOverrides.keys.join(', ')}',
                style: kMono.copyWith(fontSize: 11),
              ),
              if (app.runtimeOverrides.isNotEmpty)
                Align(
                  alignment: AlignmentDirectional.centerStart,
                  child: TextButton(
                    onPressed: () async {
                      await app.clearRuntimeOverrides();
                      if (!context.mounted) return;
                      ScaffoldMessenger.of(context).showSnackBar(
                        SnackBar(content: Text('Runtime overrides cleared')),
                      );
                    },
                    style: TextButton.styleFrom(
                      foregroundColor: kDanger,
                      padding: EdgeInsets.zero,
                      minimumSize: Size(0, 30),
                    ),
                    child: Text('Clear runtime overrides',
                        style: TextStyle(fontSize: 12)),
                  ),
                ),
              Align(
                alignment: AlignmentDirectional.centerStart,
                child: TextButton(
                  onPressed: _restoreDefaults,
                  style: TextButton.styleFrom(
                    foregroundColor: kDanger,
                    padding: EdgeInsets.zero,
                    minimumSize: Size(0, 30),
                  ),
                  child: Text('Restore default settings',
                      style: TextStyle(fontSize: 12)),
                ),
              ),
              SizedBox(height: 4),
              Text(
                'Keys and chats stay on this device. Everything the model sees is what you or the tools send to the provider you configured.',
                style: TextStyle(fontSize: 12, color: kDim, height: 1.45),
              ),
            ],
          ),
        ],
      ),
      ),
    );
  }

  String _categoryTitle(int page) => switch (page) {
        1 => 'Model',
        2 => 'Behaviour',
        3 => 'Phone access',
        4 => 'Connections',
        _ => 'About',
      };

  void _openCategory(int page) {
    setState(() => _page = page);
    // The access page owes a fresh read: grants may have landed elsewhere.
    if (page == 3) unawaited(_app.refreshPermissions());
  }

  Widget _categoryTile({
    required IconData icon,
    required String title,
    required String subtitle,
    String? status,
    Color? color,
    required VoidCallback onTap,
  }) {
    return Container(
      margin: const EdgeInsets.only(bottom: 10),
      decoration: BoxDecoration(
        color: kPanel,
        borderRadius: BorderRadius.circular(18),
        border: Border.all(color: kLine),
        boxShadow: const [
          BoxShadow(color: Color(0x33000000), blurRadius: 14, offset: Offset(0, 5)),
        ],
      ),
      child: InkWell(
        onTap: onTap,
        borderRadius: BorderRadius.circular(18),
        child: Padding(
          padding: const EdgeInsets.all(16),
          child: Row(
            children: [
              Container(
                width: 40,
                height: 40,
                decoration: BoxDecoration(
                  color: (color ?? kAccent).withValues(alpha: 0.16),
                  borderRadius: BorderRadius.circular(12),
                ),
                child: Icon(icon, size: 20, color: color ?? kAccent),
              ),
              const SizedBox(width: 14),
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      title,
                      style: const TextStyle(
                        fontSize: 15,
                        fontWeight: FontWeight.w600,
                        color: kText,
                      ),
                    ),
                    const SizedBox(height: 2),
                    Text(
                      subtitle,
                      style: const TextStyle(
                        fontSize: 12,
                        color: kDim,
                        height: 1.35,
                      ),
                    ),
                  ],
                ),
              ),
              if (status != null) ...[
                const SizedBox(width: 10),
                Text(status, style: kMono.copyWith(fontSize: 11)),
              ],
              const SizedBox(width: 4),
              const Icon(Icons.chevron_right, size: 18, color: kDim),
            ],
          ),
        ),
      ),
    );
  }

  Widget _mcpServerTile(McpServerConfig server) {
    final busy = _mcpBusy.contains(server.id);
    final connected = server.tools.isNotEmpty;
    return Padding(
      padding: const EdgeInsets.only(bottom: 12),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Icon(
                connected && server.enabled
                    ? Icons.check_circle
                    : Icons.radio_button_unchecked,
                size: 16,
                color: connected && server.enabled ? kOk : kDim,
              ),
              const SizedBox(width: 10),
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(server.name,
                        style: TextStyle(fontSize: 14, color: kText)),
                    Text(
                      '${Uri.tryParse(server.endpoint)?.host ?? server.endpoint}'
                      '${connected ? ' · ${server.tools.length} tools' : ' · not connected'}'
                      '${server.enabled ? '' : ' · off'}',
                      style: TextStyle(fontSize: 11.5, color: kDim),
                    ),
                  ],
                ),
              ),
              Switch.adaptive(
                value: server.enabled,
                // Disabled while connecting: a toggle mid-flight would be
                // overwritten when discovery finishes with the old config.
                onChanged: busy
                    ? null
                    : (v) {
                  unawaited(_app.saveMcpServers([
                    for (final s in _app.mcpServers)
                      s.id == server.id ? s.copyWith(enabled: v) : s,
                  ]));
                },
              ),
            ],
          ),
          if (server.lastError.isNotEmpty)
            Padding(
              padding: const EdgeInsets.only(top: 4),
              child: Text(
                server.lastError,
                style: kMono.copyWith(
                    fontSize: 10.5, color: kDanger, height: 1.4),
              ),
            ),
          Wrap(
            spacing: 8,
            children: [
              if (server.isGoogle && server.refreshToken.isEmpty)
                TextButton(
                  onPressed: busy ? null : () => _mcpSignIn(server),
                  style: TextButton.styleFrom(
                    foregroundColor: kAccent,
                    padding: EdgeInsets.zero,
                    minimumSize: const Size(0, 32),
                  ),
                  child: Text(
                    busy ? 'Working…' : 'Sign in',
                    style: const TextStyle(fontSize: 12.5),
                  ),
                ),
              TextButton(
                onPressed: busy ? null : () => _mcpConnect(server),
                style: TextButton.styleFrom(
                  foregroundColor: kAccent,
                  padding: EdgeInsets.zero,
                  minimumSize: const Size(0, 32),
                ),
                child: Text(
                  busy
                      ? 'Connecting…'
                      : connected
                          ? 'Refresh tools'
                          : 'Connect',
                  style: const TextStyle(fontSize: 12.5),
                ),
              ),
              TextButton(
                onPressed: busy ? null : () => _showMcpDialog(server),
                style: TextButton.styleFrom(
                  foregroundColor: kDim,
                  padding: EdgeInsets.zero,
                  minimumSize: const Size(0, 32),
                ),
                child:
                    const Text('Edit', style: TextStyle(fontSize: 12.5)),
              ),
              TextButton(
                onPressed: busy ? null : () => _mcpRemove(server),
                style: TextButton.styleFrom(
                  foregroundColor: kDanger,
                  padding: EdgeInsets.zero,
                  minimumSize: const Size(0, 32),
                ),
                child:
                    const Text('Remove', style: TextStyle(fontSize: 12.5)),
              ),
            ],
          ),
        ],
      ),
    );
  }

  Widget _switchRow(
      String title, String subtitle, bool value, ValueChanged<bool> onChanged) {
    return SwitchListTile.adaptive(
      contentPadding: EdgeInsets.zero,
      dense: true,
      title: Text(title, style: TextStyle(fontSize: 14, color: kText)),
      subtitle: Text(subtitle, style: TextStyle(fontSize: 11.5, color: kDim)),
      value: value,
      onChanged: onChanged,
    );
  }
}

class _ModelPicker extends StatefulWidget {
  const _ModelPicker({
    required this.settings,
    required this.current,
    this.title,
    this.fetcher,
  });

  final Settings settings;
  final String current;
  final String? title;
  final Future<List<ModelInfo>> Function(Settings)? fetcher;

  @override
  State<_ModelPicker> createState() => _ModelPickerState();
}

class _ModelPickerState extends State<_ModelPicker> {
  // Detailed list so rows can show the provider's display name; the raw id
  // is only the value picked back into the Model field.
  late Future<List<ModelInfo>> _future = _load();

  Future<List<ModelInfo>> _load() =>
      widget.fetcher?.call(widget.settings) ??
      LlmClient(widget.settings).modelsDetailed();
  final TextEditingController _filter = TextEditingController();
  String _query = '';

  @override
  void dispose() {
    _filter.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    return Padding(
      padding:
          EdgeInsets.only(bottom: MediaQuery.of(context).viewInsets.bottom),
      child: SizedBox(
        height: MediaQuery.of(context).size.height * 0.72,
        child: Column(
          children: [
            if (widget.title != null && widget.title!.isNotEmpty)
              Padding(
                padding: const EdgeInsets.fromLTRB(16, 0, 16, 8),
                child: Align(
                  alignment: AlignmentDirectional.centerStart,
                  child: Text(
                    widget.title!,
                    style: TextStyle(
                      fontSize: 15,
                      fontWeight: FontWeight.w600,
                      color: kText,
                    ),
                  ),
                ),
              ),
            Padding(
              padding: EdgeInsets.fromLTRB(16, 0, 16, 10),
              child: TextField(
                controller: _filter,
                onChanged: (v) => setState(() => _query = v.toLowerCase()),
                decoration: InputDecoration(
                  hintText: 'Filter models',
                  prefixIcon: Icon(Icons.search, size: 18),
                ),
              ),
            ),
            Expanded(
              child: FutureBuilder<List<ModelInfo>>(
                future: _future,
                builder: (context, snapshot) {
                  if (snapshot.connectionState != ConnectionState.done) {
                    return Center(
                      child: SizedBox(
                        width: 18,
                        height: 18,
                        child: CircularProgressIndicator(
                            strokeWidth: 1.5, color: kAccent),
                      ),
                    );
                  }
                  if (snapshot.hasError) {
                    return Center(
                      child: Padding(
                        padding: EdgeInsets.all(24),
                        child: Column(
                          mainAxisSize: MainAxisSize.min,
                          children: [
                            Text('${snapshot.error}',
                                textAlign: TextAlign.center,
                                style: TextStyle(color: kDim)),
                            SizedBox(height: 12),
                            TextButton(
                              onPressed: () =>
                                  setState(() => _future = _load()),
                              child: Text('Try again',
                                  style: TextStyle(color: kAccent)),
                            ),
                          ],
                        ),
                      ),
                    );
                  }
                  final models = (snapshot.data ?? <ModelInfo>[])
                      // Chat-capable only: embedding/decision models from
                      // /models cannot answer completions (composer sheet
                      // applies the same filter).
                      .where((model) => model.chat)
                      .where((model) =>
                          _query.isEmpty ||
                          model.id.toLowerCase().contains(_query) ||
                          model.label.toLowerCase().contains(_query))
                      .toList();
                  if (models.isEmpty) {
                    return Center(
                        child:
                            Text('No models', style: TextStyle(color: kDim)));
                  }
                  return ListView.builder(
                    itemCount: models.length,
                    itemBuilder: (context, index) {
                      final model = models[index];
                      return ListTile(
                        dense: true,
                        selected: model.id == widget.current,
                        title: Text(
                          model.label,
                          maxLines: 1,
                          overflow: TextOverflow.ellipsis,
                          style: kMono.copyWith(
                            color: model.id == widget.current ? kAccent : kText,
                            fontSize: 12.5,
                          ),
                        ),
                        onTap: () => Navigator.of(context).pop(model.id),
                      );
                    },
                  );
                },
              ),
            ),
          ],
        ),
      ),
    );
  }
}

/// OAuth scopes for a Google MCP endpoint not added from a preset.
List<String> _scopesForEndpoint(String endpoint) {
  for (final preset in baselineMcpServers) {
    if (preset.endpoint == endpoint) return preset.scopes;
  }
  if (endpoint.contains('gmail')) {
    return const ['https://www.googleapis.com/auth/gmail.modify'];
  }
  if (endpoint.contains('drive')) {
    return const ['https://www.googleapis.com/auth/drive'];
  }
  if (endpoint.contains('docs')) {
    return const ['https://www.googleapis.com/auth/documents'];
  }
  if (endpoint.contains('sheets')) {
    return const ['https://www.googleapis.com/auth/spreadsheets'];
  }
  if (endpoint.contains('slides')) {
    return const ['https://www.googleapis.com/auth/presentations'];
  }
  if (endpoint.contains('chat')) {
    return const [
      'https://www.googleapis.com/auth/chat.spaces.readonly',
      'https://www.googleapis.com/auth/chat.messages.create',
    ];
  }
  if (endpoint.contains('tasks')) {
    return const ['https://www.googleapis.com/auth/tasks'];
  }
  return const ['https://www.googleapis.com/auth/calendar'];
}

/// https anywhere; http only on loopback/LAN (bearer tokens travel in-band).
bool _mcpEndpointOk(String raw) {
  final uri = Uri.tryParse(raw);
  if (uri == null || uri.host.isEmpty) return false;
  if (uri.scheme == 'https') return true;
  if (uri.scheme != 'http') return false;
  return uri.host == 'localhost' ||
      uri.host == '127.0.0.1' ||
      uri.host == '::1' ||
      uri.host.startsWith('192.168.') ||
      uri.host.startsWith('10.') ||
      RegExp(r'^172\.(1[6-9]|2\d|3[01])\.').hasMatch(uri.host);
}

/// The explain sheet's copyable adb line. The confirmation is inline — a
/// snackbar from inside a modal sheet would need a messenger above the
/// navigator, and a two-second "Copied" on the button says it just as well.
class _AdbLine extends StatefulWidget {
  const _AdbLine({required this.command});

  final String command;

  @override
  State<_AdbLine> createState() => _AdbLineState();
}

class _AdbLineState extends State<_AdbLine> {
  bool _copied = false;

  @override
  Widget build(BuildContext context) {
    return Container(
      width: double.infinity,
      padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 8),
      decoration: BoxDecoration(
        color: kPanelHi,
        borderRadius: BorderRadius.circular(10),
        border: Border.all(color: kLine),
      ),
      child: Row(
        children: [
          Expanded(
            child: Text(
              widget.command,
              style: kMono.copyWith(fontSize: 10.5, color: kText, height: 1.5),
            ),
          ),
          const SizedBox(width: 8),
          TextButton(
            onPressed: () async {
              await Clipboard.setData(ClipboardData(text: widget.command));
              if (!mounted) return;
              setState(() => _copied = true);
              await Future<void>.delayed(const Duration(seconds: 2));
              if (mounted) setState(() => _copied = false);
            },
            style: TextButton.styleFrom(
              foregroundColor: _copied ? kOk : kAccent,
              padding: const EdgeInsets.symmetric(horizontal: 8),
              minimumSize: const Size(0, 30),
            ),
            child: Text(_copied ? 'Copied' : 'Copy',
                style: const TextStyle(fontSize: 12)),
          ),
        ],
      ),
    );
  }
}
