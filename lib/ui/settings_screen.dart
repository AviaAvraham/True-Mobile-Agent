// Dart - lib/ui/settings_screen.dart - provider, behaviour, permissions
import 'dart:async';
import 'dart:convert';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import '../core/bridge.dart';
import '../core/llm.dart';
import '../core/mcp.dart';
import '../core/models.dart';
import '../core/perm_flow.dart';
import '../core/settings.dart';
import '../state/app_state.dart';
import 'route_observer.dart';
import 'theme.dart';
import 'usage_screen.dart';
import 'widgets.dart';

class SettingsScreen extends StatefulWidget {
  const SettingsScreen({super.key});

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
  bool _loopRunning = false;
  String _loopResult = '';

  /// A grant whose verdict arrives later: the user is inside the system
  /// Settings page or its runtime dialog and this screen sees them come
  /// back on resume.
  PermKind? _pendingGrant;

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
    _temperature =
        TextEditingController(text: settings.temperature?.toString() ?? '');
    _maxTokens =
        TextEditingController(text: settings.maxTokens?.toString() ?? '');
    _maxSteps = TextEditingController(text: settings.maxSteps.toString());
    _systemPrompt = TextEditingController(text: settings.systemPrompt);
    _memory = TextEditingController(text: _app.memory);
    _provider = settings.provider;
    _stream = settings.stream;
    _allowWrites = settings.allowWrites;
    _confirmDestructive = settings.confirmDestructive;
    _permissionMode = settings.permissionMode;
    _showUsage = settings.showToolDetails;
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

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    routeObserver.unsubscribe(this);
    _app.permDialogHook = null;
    _app.permStateHook = null;
    _baseUrl.dispose();
    _apiKey.dispose();
    _model.dispose();
    _fallback.dispose();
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
      maxSteps: (maxSteps ?? 24).clamp(1, 80),
      stream: _stream,
      allowWrites: _allowWrites,
      confirmDestructive: _confirmDestructive,
      permissionMode: _permissionMode,
      showToolDetails: _showUsage,
      systemPrompt: _systemPrompt.text.trim(),
      fallbackModels: [
        for (final model in _fallback.text.split(','))
          if (model.trim().isNotEmpty) model.trim(),
      ],
    );
  }

  Future<void> _save() async {
    await _app.updateSettings(_collect());
    if (!mounted) return;
    ScaffoldMessenger.of(context)
        .showSnackBar(SnackBar(content: Text('Saved')));
    Navigator.of(context).maybePop();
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
    setState(() {
      _provider = preset.id;
      if (preset.baseUrl.isNotEmpty) _baseUrl.text = preset.baseUrl;
      if (preset.model != null) _model.text = preset.model!;
      _apiKey.text = _app.settings.keys[preset.id] ?? '';
    });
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

  Future<void> _storeMcp(McpServerConfig next) async {
    final exists = _app.mcpServers.any((s) => s.id == next.id);
    await _app.saveMcpServers([
      for (final s in _app.mcpServers) s.id == next.id ? next : s,
      if (!exists) next,
    ]);
  }

  /// Discover a server's tools and cache them; the agent offers exactly the
  /// cached list until the next successful connect.
  Future<void> _mcpConnect(McpServerConfig server) async {
    if (_mcpBusy.contains(server.id)) return;
    setState(() => _mcpBusy.add(server.id));
    try {
      final tools = await McpClient(server).discover();
      await _storeMcp(server.copyWith(tools: tools, lastError: ''));
      if (!mounted) return;
      _snack('${server.name} connected · ${tools.length} tools');
    } catch (e) {
      final message = e is McpException ? e.message : '$e';
      await _storeMcp(server.copyWith(lastError: message));
      if (!mounted) return;
      _snack('${server.name}: $message');
    } finally {
      if (mounted) setState(() => _mcpBusy.remove(server.id));
    }
  }

  Future<void> _mcpAddPreset(McpPreset preset) async {
    if (_app.mcpServers.any((s) => s.endpoint == preset.endpoint)) {
      _snack('${preset.name} is already added');
      return;
    }
    final config = McpServerConfig(
      id: mcpSlug(preset.name),
      name: preset.name,
      endpoint: preset.endpoint,
    );
    await _storeMcp(config);
    if (!mounted) return;
    await _mcpConnect(config);
  }

  Future<void> _mcpRemove(McpServerConfig server) async {
    await _app.saveMcpServers(
      [for (final s in _app.mcpServers) if (s.id != server.id) s],
    );
    if (!mounted) return;
    _snack('${server.name} removed');
  }

  /// Add (existing == null) or edit a custom MCP server: name, endpoint and
  /// an optional bearer token (PAT / access token).
  Future<void> _showMcpDialog([McpServerConfig? existing]) async {
    final nameC = TextEditingController(text: existing?.name ?? '');
    final urlC = TextEditingController(text: existing?.endpoint ?? '');
    final tokenC = TextEditingController(text: existing?.token ?? '');
    final saved = await showDialog<McpServerConfig>(
      context: context,
      builder: (dialog) => AlertDialog(
        backgroundColor: kPanel,
        title: Text(
          existing == null ? 'Add MCP server' : 'Edit MCP server',
          style: const TextStyle(fontSize: 16, color: kText),
        ),
        content: Column(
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
              final endpoint = urlC.text.trim();
              final host = Uri.tryParse(endpoint)?.host ?? '';
              Navigator.of(dialog).pop(McpServerConfig(
                id: existing?.id ??
                    'custom-${DateTime.now().microsecondsSinceEpoch}',
                name: nameC.text.trim().isNotEmpty
                    ? nameC.text.trim()
                    : (host.isNotEmpty ? host : 'MCP server'),
                endpoint: endpoint,
                token: tokenC.text.trim(),
                enabled: existing?.enabled ?? true,
                tools: existing?.tools ?? const [],
              ));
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
    nameC.dispose();
    urlC.dispose();
    tokenC.dispose();
    if (saved == null || !mounted) return;
    final uri = Uri.tryParse(saved.endpoint);
    if (uri == null ||
        (uri.scheme != 'https' && uri.scheme != 'http') ||
        uri.host.isEmpty) {
      _snack('Not a valid endpoint URL');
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
                  '2. In Termux, allow external apps:\n'
                  '3. The first shell command asks Android for the Run commands permission.',
                  style: TextStyle(fontSize: 12.5, color: kText, height: 1.45),
                ),
                const SizedBox(height: 6),
                const _AdbLine(
                  command:
                      'echo "allow-external-apps=true" >> ~/.termux/termux.properties',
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

  Future<void> _pickModel() async {
    final picked = await showModalBottomSheet<String>(
      context: context,
      isScrollControlled: true,
      backgroundColor: kPanel,
      showDragHandle: true,
      builder: (_) => _ModelPicker(settings: _collect(), current: _model.text),
    );
    if (picked != null && picked.isNotEmpty) {
      setState(() => _model.text = picked);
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

    return Scaffold(
      appBar: AppBar(
        title: Text('Settings'),
        leading: IconButton(
          icon: Icon(Icons.arrow_back),
          onPressed: () => Navigator.of(context).maybePop(),
        ),
        actions: [
          TextButton(
            onPressed: _save,
            child: Text('Save', style: TextStyle(color: kAccent, fontSize: 15)),
          ),
          SizedBox(width: 4),
        ],
      ),
      body: ListView(
        padding: EdgeInsets.fromLTRB(14, 8, 14, 32),
        children: [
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
                      backgroundColor: kPanelHi,
                      side: BorderSide(color: kLine),
                      onSelected: (_) => _selectProvider(preset),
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
                onChanged: (_) => setState(() {}),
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
                autocorrect: false,
                decoration: InputDecoration(
                  labelText: 'Fallback models',
                  hintText: 'comma separated, tried on 429/5xx',
                ),
              ),
              SizedBox(height: 12),
              Row(
                children: [
                  Expanded(
                    child: TextField(
                      controller: _temperature,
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
                      keyboardType: TextInputType.number,
                      decoration: InputDecoration(
                          labelText: 'Max tokens', hintText: 'default'),
                    ),
                  ),
                ],
              ),
            ],
          ),
          SectionCard(
            title: 'Behaviour',
            children: [
              _switchRow('Stream responses', 'Show words as they arrive',
                  _stream, (v) => setState(() => _stream = v)),
              _switchRow('Allow writes', 'Create, edit and delete files',
                  _allowWrites, (v) => setState(() => _allowWrites = v)),
              _switchRow(
                  'Confirm destructive actions',
                  'Ask before delete or overwrite (off = act without asking)',
                  _confirmDestructive,
                  (v) => setState(() => _confirmDestructive = v)),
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
                      onSelected: (_) => setState(() => _permissionMode = mode),
                    ),
                ],
              ),
              const SizedBox(height: 6),
              Text(
                _permissionMode.detail,
                style: TextStyle(fontSize: 11.5, color: kDim, height: 1.4),
              ),
              _switchRow('Show token usage', 'Under each answer', _showUsage,
                  (v) => setState(() => _showUsage = v)),
              SizedBox(height: 6),
              TextField(
                controller: _maxSteps,
                keyboardType: TextInputType.number,
                decoration: InputDecoration(
                  labelText: 'Max steps per message',
                  helperText: '0 = no limit',
                  helperStyle: TextStyle(color: kDim, fontSize: 11.5),
                ),
              ),
            ],
          ),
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
                    'calendar_upcoming / calendar_search; no OAuth, no writes',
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
              for (final server in app.mcpServers) _mcpServerTile(server),
              Text(
                'BASELINE',
                style: kMono.copyWith(
                    fontSize: 10.5, color: kDim, letterSpacing: 1.1),
              ),
              const SizedBox(height: 6),
              for (final preset in baselineMcpServers)
                if (!app.mcpServers
                    .any((s) => s.endpoint == preset.endpoint))
                  PermRow(
                    label: preset.name,
                    ok: false,
                    actionLabel: 'add',
                    onAction: () => _mcpAddPreset(preset),
                    detail: preset.blurb,
                  ),
              Text(
                'Google servers need OAuth sign-in, which is not wired yet: '
                'adding one shows its connect result, and a pasted access '
                'token (Edit) works meanwhile. Custom servers take a token '
                'or API key.',
                style: TextStyle(fontSize: 11.5, color: kDim, height: 1.45),
              ),
            ],
          ),
          SectionCard(
            title: 'System prompt',
            children: [
              TextField(
                controller: _systemPrompt,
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
              SizedBox(height: 4),
              Text(
                'Keys and chats stay on this device. Everything the model sees is what you or the tools send to the provider you configured.',
                style: TextStyle(fontSize: 12, color: kDim, height: 1.45),
              ),
            ],
          ),
        ],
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
                activeColor: kAccent,
                onChanged: (v) {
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
      activeColor: kAccent,
    );
  }
}

class _ModelPicker extends StatefulWidget {
  const _ModelPicker({required this.settings, required this.current});

  final Settings settings;
  final String current;

  @override
  State<_ModelPicker> createState() => _ModelPickerState();
}

class _ModelPickerState extends State<_ModelPicker> {
  // Detailed list so rows can show the provider's display name; the raw id
  // is only the value picked back into the Model field.
  late Future<List<ModelInfo>> _future =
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
                              onPressed: () => setState(() => _future =
                                  LlmClient(widget.settings).modelsDetailed()),
                              child: Text('Try again',
                                  style: TextStyle(color: kAccent)),
                            ),
                          ],
                        ),
                      ),
                    );
                  }
                  final models = (snapshot.data ?? <ModelInfo>[])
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
