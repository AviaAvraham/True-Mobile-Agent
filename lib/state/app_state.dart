// Dart - lib/state/app_state.dart - single source of truth for the UI
import 'dart:async';

import 'package:flutter/widgets.dart';

import '../core/agent.dart';
import '../core/bridge.dart';
import '../core/llm.dart';
import '../core/memory.dart';
import '../core/mcp.dart';
import '../core/models.dart';
import '../core/runtime_config.dart';
import '../core/settings.dart';
import '../core/store.dart';
import '../ui/theme.dart';

class PendingConfirm {
  PendingConfirm(this.title, this.body, this.completer);

  final String title;
  final String body;
  final Completer<bool> completer;
}

class QueuedMessage {
  const QueuedMessage(this.text, this.images);

  final String text;
  final List<Attachment> images;
}

class AppState extends ChangeNotifier {
  AppState._(this._settingsStore, this._store, this.settings, this.thread);

  final SettingsStore _settingsStore;
  final ThreadStore _store;

  Settings settings;
  ChatThread thread;
  ChatThread? _runThread;

  List<ChatMessage> get messages => thread.messages;

  bool running = false;
  String? status;
  PendingConfirm? pending;
  List<QueuedMessage> queued = const [];
  List<ThreadMeta> threads = const [];
  bool allFiles = false;
  bool screenControl = false;
  bool mediaAccess = false;
  bool calendarAccess = false;
  bool notificationsAllowed = false;
  Map<String, bool> capabilities = const {};
  Map<String, dynamic> device = const {};
  Map<String, dynamic> runtimeOverrides = const {};
  String memory = '';

  /// MCP servers the user connected in Settings (see core/mcp.dart). The
  /// agent offers their discovered tools only while enabled and connected.
  List<McpServerConfig> mcpServers = const [];

  /// Armed by the Settings screen before it opens a runtime-permission
  /// dialog; fired once when the native side reports the dialog closed.
  void Function(bool granted)? permDialogHook;

  /// Armed by the Settings screen while a grant is in flight; fired each
  /// time the native appop watch reports this package's permission state
  /// changed. Unlike the dialog hook it survives a fire: a multi-step
  /// hand-off (MIUI's gallery trip) can change the state more than once.
  void Function()? permStateHook;

  /// Native push: the system runtime-permission dialog was answered. The
  /// row that armed the hook finishes its grant loop; nothing happens when
  /// no row is waiting.
  void permDialogAnswered(bool granted) {
    final hook = permDialogHook;
    permDialogHook = null;
    if (hook != null) hook(granted);
  }

  /// Native push: an appop-backed permission state changed for this
  /// package (the watcher in MainActivity). An armed Settings row resolves
  /// its pending grant against a fresh read; otherwise the rows just
  /// re-read their flags so nothing shows stale state.
  void permStateChanged() {
    final hook = permStateHook;
    if (hook != null) {
      hook();
      return;
    }
    unawaited(refreshPermissions());
  }

  /// Re-reads only the permission flags the Settings rows show. Cheaper
  /// and quieter than [refresh]: no accessibility repair, no thread
  /// store, no prompt pickup — the shown/focused re-reads and the
  /// appop-watch push only owe the rows.
  Future<void> refreshPermissions() async {
    try {
      allFiles = await Device.allFiles();
      final status = await Device.accessibilityStatus();
      screenControl = status['connected'] == true;
      device = await Device.deviceInfo();
      mediaAccess = device['media'] == true;
      notificationsAllowed = device['notifications'] == true;
      calendarAccess = await Device.calendarAccess();
    } catch (_) {
      // Native bridge only exists on Android.
    }
    notifyListeners();
  }

  /// Provider catalog, shared by the picker and the composer's effort chip.
  List<ModelInfo> catalog = const [];
  String catalogError = '';
  bool _catalogLoading = false;

  int _runToken = 0;
  Timer? _notifyTimer;
  DateTime _lastRepair = DateTime.fromMillisecondsSinceEpoch(0);

  static Future<AppState> boot() async {
    final settingsStore = SettingsStore();
    final settings = await settingsStore.load();
    final store = await ThreadStore.open();
    final metas = await store.list();
    final overrides = await RuntimeConfig.read();
    final accent = RuntimeConfig.accent(overrides);
    if (accent != null) setAccent(accent);
    ChatThread thread;
    if (metas.isEmpty) {
      thread = ChatThread(id: _newId());
    } else {
      thread =
          await store.load(metas.first.id) ?? ChatThread(id: metas.first.id);
    }
    final state = AppState._(settingsStore, store, settings, thread);
    state.threads = metas;
    await state.refresh();
    await state.loadMcpServers();
    // Warm the catalog so the composer's effort chip knows the model's levels
    // without opening the picker. Failure is silent: the picker reports it.
    unawaited(state.loadCatalog());
    return state;
  }

  static String _newId() => DateTime.now().microsecondsSinceEpoch.toString();

  /// Test seam: an AppState around injected stores, without boot()'s
  /// catalog warm-up or update work, so host widget tests can pump the
  /// screens without touching the network.
  @visibleForTesting
  static Future<AppState> forTest(
    SettingsStore settingsStore,
    ThreadStore store,
  ) async {
    final settings = await settingsStore.load();
    return AppState._(
      settingsStore,
      store,
      settings,
      ChatThread(id: 'test-thread'),
    );
  }

  Future<void> refresh() async {
    try {
      capabilities = await Device.capabilities();
      allFiles = await Device.allFiles();
      final status = await Device.accessibilityStatus();
      debugPrint('refresh a11y enabled=${status['enabled']} '
          'connected=${status['connected']} running=$running');
      if (status['enabled'] == true &&
          status['connected'] != true &&
          !running) {
        // A reinstall leaves the binding stale; toggling repairs it. But MIUI
        // also drops the binding for a second during its own rebinds, and
        // toggling on every resume turns that into churn. Once per 20s is
        // enough, and never while a run owns the screen.
        final now = DateTime.now();
        if (now.difference(_lastRepair) > const Duration(seconds: 20)) {
          _lastRepair = now;
          debugPrint('repair: toggling accessibility at $now');
          await Device.fixAccessibility();
          await Future<void>.delayed(const Duration(milliseconds: 800));
        }
      }
      final repaired = await Device.accessibilityStatus();
      screenControl = repaired['connected'] == true;
      device = await Device.deviceInfo();
      mediaAccess = device['media'] == true;
      notificationsAllowed = device['notifications'] == true;
      calendarAccess = await Device.calendarAccess();
    } catch (_) {
      // Native bridge only exists on Android.
    }
    try {
      threads = await _store.list();
    } catch (_) {}
    memory = await MemoryStore().read();
    try {
      final pending = await Device.takePrompt();
      if (pending != null && !running) unawaited(send(pending));
    } catch (_) {}
    notifyListeners();
  }

  void setStatus(String? value) {
    status = value;
    notifySoon();
  }

  void notifySoon() {
    if (_notifyTimer?.isActive ?? false) return;
    _notifyTimer = Timer(const Duration(milliseconds: 25), notifyListeners);
  }

  Future<void> updateSettings(Settings next) async {
    settings = next;
    await _settingsStore.save(next);
    notifyListeners();
  }

  /// Drops agent-config.json so the saved Settings apply again.
  Future<void> clearRuntimeOverrides() async {
    await RuntimeConfig.clear();
    runtimeOverrides = const {};
    notifyListeners();
  }

  // ---- MCP servers -------------------------------------------------------

  Future<void> loadMcpServers() async {
    try {
      mcpServers = await McpStore().load();
    } catch (_) {}
  }

  Future<void> saveMcpServers(List<McpServerConfig> next) async {
    mcpServers = next;
    try {
      await McpStore().save(next);
    } catch (_) {}
    notifyListeners();
  }

  /// Forces an accessibility rebind and refreshes the state.
  Future<void> repairScreenControl() async {
    final now = DateTime.now();
    if (now.difference(_lastRepair) < const Duration(seconds: 5)) {
      // A stuck banner must not turn taps into a toggle loop.
      await refresh();
      return;
    }
    _lastRepair = now;
    debugPrint('repairScreenControl: explicit repair');
    try {
      await Device.fixAccessibility();
      await Future<void>.delayed(const Duration(milliseconds: 900));
    } catch (_) {}
    await refresh();
  }

  Future<void> setMemory(String text) async {
    await MemoryStore().write(text);
    memory = await MemoryStore().read();
    notifyListeners();
  }

  /// Loads /models once. The picker and the effort chip both read [catalog];
  /// a failed load keeps the previous list and exposes the reason.
  Future<void> loadCatalog({bool force = false}) async {
    if (_catalogLoading) return;
    if (!force && catalog.isNotEmpty) return;
    _catalogLoading = true;
    catalogError = '';
    notifyListeners();
    try {
      catalog = await LlmClient(settings).modelsDetailed();
      if (catalog.isEmpty) catalogError = 'The provider returned no models.';
    } on LlmException catch (e) {
      catalogError = e.message;
    } catch (e) {
      catalogError = '$e';
    } finally {
      _catalogLoading = false;
      notifyListeners();
    }
  }

  ModelInfo? modelInfo(String id) {
    for (final model in catalog) {
      if (model.id == id) return model;
    }
    return null;
  }

  Future<void> newChat() async {
    // A live run keeps going in its own thread; switching chats must not kill it.
    await _persist();
    thread = ChatThread(id: _newId());
    notifyListeners();
  }

  Future<void> openThread(String id) async {
    await _persist();
    final loaded = await _store.load(id);
    if (loaded == null) return;
    thread = loaded;
    notifyListeners();
  }

  /// Stops whatever is running and makes sure late tool results are dropped.
  Future<void> _cancelRun() async {
    // Any dialog belongs to the run being cancelled.
    final waiting = pending;
    if (waiting != null) {
      pending = null;
      if (!waiting.completer.isCompleted) waiting.completer.complete(false);
    }
    if (!running) return;
    _runToken++;
    running = false;
    status = null;
    try {
      await Device.stopRun();
    } catch (_) {}
    try {
      await Device.hideControlIndicator();
    } catch (_) {}
    for (var i = 0; i < thread.messages.length; i++) {
      if (thread.messages[i].streaming) {
        thread.messages[i] = thread.messages[i].copyWith(streaming: false);
      }
    }
  }

  Future<void> deleteThread(String id) async {
    if (thread.id == id) await _cancelRun();
    await _store.delete(id);
    threads = await _store.list();
    if (thread.id == id) {
      thread = ChatThread(id: _newId());
    }
    notifyListeners();
  }

  Future<void> send(String text, {List<Attachment> images = const []}) async {
    if (running) {
      queue(text, images: images);
      return;
    }
    final trimmed = text.trim();
    if (trimmed.isEmpty && images.isEmpty) return;

    // Claim the run before any await, so a double tap cannot start two engines.
    running = true;
    thread.messages.add(ChatMessage(
      id: _newId(),
      role: Role.user,
      text: trimmed,
      images: images,
    ));
    if (thread.title == 'New chat') {
      thread.title = trimmed.isEmpty ? 'Image' : trimmed;
      if (thread.title.length > 42) {
        thread.title = '${thread.title.substring(0, 42)}...';
      }
    }
    notifyListeners();
    if (!allFiles || !screenControl) await refresh();
    await _persist();
    await _run();
  }

  /// Queues a message for when the current run finishes (steer-lite).
  void queue(String text, {List<Attachment> images = const []}) {
    if (text.trim().isEmpty && images.isEmpty) return;
    queued = [...queued, QueuedMessage(text, images)];
    notifyListeners();
  }

  void cancelQueued(int index) {
    if (index < 0 || index >= queued.length) return;
    final next = List<QueuedMessage>.of(queued)..removeAt(index);
    queued = next;
    notifyListeners();
  }

  /// Hands the oldest queued message to a live run. The app adds the bubble to
  /// the run's transcript; the engine puts it after the current tool batch.
  ChatMessage? takeQueuedForRun() {
    if (queued.isEmpty) return null;
    final next = queued.first;
    queued = queued.sublist(1);
    final message = ChatMessage(
      id: _newId(),
      role: Role.user,
      text: next.text.trim(),
      images: next.images,
    );
    (_runThread ?? thread).messages.add(message);
    notifyListeners();
    return message;
  }

  /// Rewrites an earlier user message and runs again from that point. Later
  /// messages belong to the old answer, so they go.
  Future<void> editMessage(
    String id,
    String text, {
    List<Attachment> images = const [],
  }) async {
    final trimmed = text.trim();
    if (trimmed.isEmpty && images.isEmpty) return;
    if (running) {
      queue(text, images: images);
      return;
    }
    final index = thread.messages.indexWhere((message) => message.id == id);
    if (index < 0) return;
    final original = thread.messages[index];
    thread.messages.removeRange(index, thread.messages.length);
    thread.messages.add(original.copyWith(
      text: trimmed,
      images: images,
      edited: true,
    ));
    notifyListeners();
    await _persist();
    await _run();
  }

  void _drainQueue() {
    if (queued.isEmpty || running) return;
    final next = queued.first;
    queued = queued.sublist(1);
    unawaited(send(next.text, images: next.images));
  }

  Future<void> retryLast() async {
    if (running) return;
    while (
        thread.messages.isNotEmpty && thread.messages.last.role != Role.user) {
      thread.messages.removeLast();
    }
    notifyListeners();
    await _run();
  }

  Future<void> stop() async {
    final waiting = pending;
    if (waiting != null) {
      pending = null;
      if (!waiting.completer.isCompleted) waiting.completer.complete(false);
    }
    _runToken++;
    running = false;
    status = null;
    final target = _runThread ?? thread;
    for (var i = 0; i < target.messages.length; i++) {
      final message = target.messages[i];
      if (message.streaming) {
        target.messages[i] = message.copyWith(streaming: false);
      }
      if (message.role == Role.tool && message.text == 'running…') {
        target.messages[i] = message.copyWith(
          text: '[stopped before this tool finished]',
          isError: true,
        );
      }
    }
    // A queued message belongs to the interrupted conversation, not the next one.
    queued = const [];
    try {
      await Device.stopRun();
    } catch (_) {}
    try {
      await Device.hideControlIndicator();
    } catch (_) {}
    await _persistThread(target);
    notifyListeners();
  }

  Future<void> _run() async {
    final token = ++_runToken;
    final runThread = thread;
    _runThread = runThread;
    if (running && !identical(runThread, thread)) return;
    Settings effective = settings;
    runtimeOverrides = const {};
    try {
      final overrides = await RuntimeConfig.read();
      runtimeOverrides = overrides;
      effective = RuntimeConfig.apply(settings, overrides);
      final accent = RuntimeConfig.accent(overrides);
      if (accent != null) setAccent(accent);
    } catch (_) {
      // A broken override file must never stop a send.
    }
    if (token != _runToken) return;
    running = true;
    notifyListeners();
    try {
      await Device.startRun('Agent is working on your phone');
      await Device.armControlIndicator();
    } catch (_) {}
    final hooks = AgentHooks(
      settings: () async => effective,
      append: (message) {
        if (token != _runToken) return;
        runThread.messages.add(message);
        if (identical(runThread, thread)) notifyListeners();
      },
      update: (id, change) {
        if (token != _runToken) return;
        final index = runThread.messages.indexWhere((m) => m.id == id);
        if (index < 0) return;
        runThread.messages[index] = change(runThread.messages[index]);
        notifySoon();
      },
      setStatus: (value) {
        if (token != _runToken) return;
        setStatus(value);
      },
      confirm: requestConfirm,
      isCancelled: () => token != _runToken,
      onChanged: () => notifySoon(),
      sessionId: runThread.id,
      capabilities: capabilities,
      takeQueued: takeQueuedForRun,
    );

    try {
      await Agent(hooks).run(List.of(runThread.messages));
    } finally {
      // A superseded run must not touch the current one's state or the service.
      if (token == _runToken) {
        running = false;
        status = null;
        for (var i = 0; i < runThread.messages.length; i++) {
          if (runThread.messages[i].streaming) {
            runThread.messages[i] =
                runThread.messages[i].copyWith(streaming: false);
          }
        }
        try {
          await Device.stopRun();
        } catch (_) {}
        try {
          await Device.hideControlIndicator();
        } catch (_) {}
        memory = await MemoryStore().read();
        await _persistThread(runThread);
        if (identical(runThread, thread)) notifyListeners();
        _drainQueue();
      }
    }
  }

  Future<bool> requestConfirm(String title, String body) async {
    // Only one dialog can exist; a displaced engine gets a definite "no".
    final displaced = pending;
    if (displaced != null && !displaced.completer.isCompleted) {
      displaced.completer.complete(false);
    }
    final completer = Completer<bool>();
    pending = PendingConfirm(title, body, completer);
    notifyListeners();
    unawaited(Device.notifyConfirm(title, body).catchError((_) {}));
    final answer = await completer.future;
    unawaited(Device.dismissConfirm().catchError((_) {}));
    if (pending?.completer == completer) pending = null;
    notifyListeners();
    return answer;
  }

  void answerConfirm(bool allow) {
    final current = pending;
    if (current == null) return;
    pending = null;
    if (!current.completer.isCompleted) current.completer.complete(allow);
    notifyListeners();
  }

  Future<void> _persist() async {
    try {
      if (thread.messages.isEmpty) return;
      await _store.save(thread);
      await _store.prune();
      threads = await _store.list();
    } catch (_) {}
  }

  Future<void> _persistThread(ChatThread target) async {
    try {
      if (target.messages.isEmpty) return;
      await _store.save(target);
      await _store.prune();
      threads = await _store.list();
    } catch (_) {}
  }

  @override
  void dispose() {
    _notifyTimer?.cancel();
    super.dispose();
  }
}

class AppScope extends InheritedNotifier<AppState> {
  const AppScope({super.key, required AppState state, required super.child})
      : super(notifier: state);

  static AppState of(BuildContext context) {
    final scope = context.dependOnInheritedWidgetOfExactType<AppScope>();
    assert(scope != null, 'AppScope is missing above this widget');
    return scope!.notifier!;
  }

  static AppState read(BuildContext context) {
    final scope = context.getInheritedWidgetOfExactType<AppScope>();
    assert(scope != null, 'AppScope is missing above this widget');
    return scope!.notifier!;
  }
}
