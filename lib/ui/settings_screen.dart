// Dart - lib/ui/settings_screen.dart - provider, behaviour, permissions
import 'dart:convert';

import 'package:flutter/material.dart';

import '../core/bridge.dart';
import '../core/llm.dart';
import '../core/models.dart';
import '../core/settings.dart';
import '../state/app_state.dart';
import 'theme.dart';
import 'usage_screen.dart';
import 'widgets.dart';

class SettingsScreen extends StatefulWidget {
  const SettingsScreen({super.key});

  @override
  State<SettingsScreen> createState() => _SettingsScreenState();
}

class _SettingsScreenState extends State<SettingsScreen> {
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

  @override
  void initState() {
    super.initState();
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
  }

  @override
  void dispose() {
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
                    '${contains
                        ? ', including ${modelDisplayName(models, settings.model)}'
                        : ''}.',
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
                      label: Text(mode.label, style: const TextStyle(fontSize: 12)),
                      selected: _permissionMode == mode,
                      showCheckmark: false,
                      selectedColor: kAccentSoft,
                      backgroundColor: kPanelHi,
                      side: BorderSide(
                          color: _permissionMode == mode ? kAccent : kLine),
                      labelStyle: TextStyle(
                        color: _permissionMode == mode ? kAccent : kText,
                      ),
                      onSelected: (_) =>
                          setState(() => _permissionMode = mode),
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
                onAction: () async {
                  await Device.requestAllFiles();
                },
                detail: 'Read and write anywhere in shared storage',
              ),
              PermRow(
                label: 'Screen control',
                ok: app.screenControl,
                actionLabel: app.screenControl ? 'granted' : 'grant',
                onAction: () async {
                  await Device.openAccessibilitySettings();
                },
                detail: 'Read the screen, tap, swipe, type in other apps',
              ),
              PermRow(
                label: 'Photos and video',
                ok: app.mediaAccess,
                actionLabel: app.mediaAccess ? 'granted' : 'grant',
                onAction: () async {
                  await Device.requestMedia();
                },
                detail: 'Used for list_media; file paths work without it',
              ),
              PermRow(
                label: 'Calendar (read-only)',
                ok: app.calendarAccess,
                actionLabel: app.calendarAccess ? 'granted' : 'grant',
                onAction: () async {
                  await Device.requestCalendar();
                  await Future<void>.delayed(const Duration(milliseconds: 600));
                  await app.refresh();
                },
                detail: 'calendar_upcoming / calendar_search; no OAuth, no writes',
              ),
              PermRow(
                label: 'Notifications',
                ok: app.notificationsAllowed,
                actionLabel: app.notificationsAllowed ? 'granted' : 'grant',
                onAction: () async {
                  await Device.requestNotifications();
                },
                detail: 'Keeps long runs alive and visible',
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
                'Mobile Agent 1.0.0',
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
  late Future<List<ModelInfo>> _future = LlmClient(widget.settings).modelsDetailed();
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
                            color: model.id == widget.current
                                ? kAccent
                                : kText,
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
