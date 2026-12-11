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
  PendingConfirm(this.title, this.body, this.completer, {this.options});

  final String title;
  final String body;
  final Completer<String?> completer;

  /// Server offered choices (form elicitation); null = legacy Allow/Cancel.
  final List<({String value, String label})>? options;
}

class QueuedMessage {
  const QueuedMessage(this.text, this.images, {this.threadId = ''});

  final String text;
  final List<Attachment> images;

  /// Thread the message was typed in. Queue drainage only delivers to its
  /// own thread — a mid-run thread switch must not steal it into another chat.
  final String threadId;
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

  /// Prompt received from outside the app (Tasker/adb/another app), awaiting
  /// the user's Run/Discard tap in chat. Never auto-sent: external text does
  /// not get the agent's authority without a human in the loop.
  String? pendingExternalPrompt;

  /// Threads deleted while a run could still persist them back to disk.
  final Set<String> _deletedThreadIds = {};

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
      if (pending != null) {
        // Held for explicit Run/Discard in chat — never auto-sent, and never
        // dropped just because a run is live (the old drain lost those).
        pendingExternalPrompt = pending;
      }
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
      // Persist which models route over the Responses API so the transport
      // choice survives restarts, before any catalog load this session.
      final responsesIds = {
        for (final m in catalog)
          if (m.responses) m.id,
      };
      if (responsesIds.length != settings.responsesModels.length ||
          !responsesIds.containsAll(settings.responsesModels)) {
        settings = settings.copyWith(responsesModels: responsesIds);
        await _settingsStore.save(settings);
      }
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
      if (!waiting.completer.isCompleted) waiting.completer.complete(null);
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
    _deletedThreadIds.add(id);
    if (thread.id == id || _runThread?.id == id) await _cancelRun();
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
    // Capture the target thread now: switching chats during the awaits below
    // must not run the new thread with this message stranded in the old one.
    final targetThread = thread;
    running = true;
    targetThread.messages.add(ChatMessage(
      id: _newId(),
      role: Role.user,
      text: trimmed,
      images: images,
    ));
    if (targetThread.title == 'New chat') {
      targetThread.title = trimmed.isEmpty ? 'Image' : trimmed;
      if (targetThread.title.length > 42) {
        targetThread.title = '${targetThread.title.substring(0, 42)}...';
      }
    }
    notifyListeners();
    if (!allFiles || !screenControl) await refresh();
    await _persistThread(targetThread);
    if (!identical(thread, targetThread)) {
      // The user switched chats while this send was being prepared. The
      // message stays persisted in its own thread; release the run claim
      // (and drain anything queued for the now-current thread) instead of
      // stranding `running` true forever.
      running = false;
      notifyListeners();
      _drainQueue();
      return;
    }
    await _run();
  }

  /// Queues a message for when the current run finishes (steer-lite).
  void queue(String text, {List<Attachment> images = const []}) {
    if (text.trim().isEmpty && images.isEmpty) return;
    queued = [...queued, QueuedMessage(text, images, threadId: thread.id)];
    notifyListeners();
  }

  void runExternalPrompt() {
    final prompt = pendingExternalPrompt;
    pendingExternalPrompt = null;
    notifyListeners();
    if (prompt != null) unawaited(send(prompt));
  }

  void dismissExternalPrompt() {
    pendingExternalPrompt = null;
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
    final targetId = (_runThread ?? thread).id;
    final index =
        queued.indexWhere((q) => q.threadId.isEmpty || q.threadId == targetId);
    if (index < 0) return null;
    final next = queued[index];
    queued = [...queued]..removeAt(index);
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
    // Capture the thread like send() does: switching chats during the
    // persist below must not run the new thread with this edit stranded.
    final targetThread = thread;
    final index =
        targetThread.messages.indexWhere((message) => message.id == id);
    if (index < 0) return;
    final original = targetThread.messages[index];
    targetThread.messages.removeRange(index, targetThread.messages.length);
    targetThread.messages.add(original.copyWith(
      text: trimmed,
      images: images,
      edited: true,
    ));
    running = true;
    notifyListeners();
    await _persistThread(targetThread);
    if (!identical(thread, targetThread)) {
      running = false;
      notifyListeners();
      _drainQueue();
      return;
    }
    await _run();
  }

  void _drainQueue() {
    if (queued.isEmpty || running) return;
    final index =
        queued.indexWhere((q) => q.threadId.isEmpty || q.threadId == thread.id);
    if (index < 0) return;
    final next = queued[index];
    queued = [...queued]..removeAt(index);
    unawaited(send(next.text, images: next.images));
  }

  Future<void> retryLast() async {
    if (running) return;
    running = true;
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
      if (!waiting.completer.isCompleted) waiting.completer.complete(null);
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
      // Recomputed per call from the live fields, so a settings change made
      // mid-run (composer chip or Settings) reaches the permission gate on
      // the next tool batch instead of the next message.
      settings: () async {
        try {
          final overrides = await RuntimeConfig.read();
          return RuntimeConfig.apply(settings, overrides);
        } catch (_) {
          return effective;
        }
      },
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
      elicit: requestElicit,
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
        try {
          await Device.stopControlSession();
        } catch (_) {}
        memory = await MemoryStore().read();
        await _persistThread(runThread);
        // Clear running only after cleanup finishes: clearing it before the
        // awaits lets a fresh send start a run that this finally then stops.
        running = false;
        if (identical(runThread, thread)) notifyListeners();
        _drainQueue();
      }
    }
  }

  Future<String?> _requestPending(
    String title,
    String body, {
    List<({String value, String label})>? options,
    bool notify = true,
  }) async {
    // Only one dialog can exist; a displaced engine gets a definite "no".
    final displaced = pending;
    if (displaced != null && !displaced.completer.isCompleted) {
      displaced.completer.complete(null);
    }
    final completer = Completer<String?>();
    pending = PendingConfirm(title, body, completer, options: options);
    notifyListeners();
    if (notify) {
      unawaited(Device.notifyConfirm(title, body).catchError((_) {}));
    }
    // Fail closed: an unanswered confirm (lost push, stale dialog) must not
    // strand the run forever.
    final timer = Timer(const Duration(minutes: 2), () {
      if (identical(pending?.completer, completer)) {
        pending = null;
        if (!completer.isCompleted) completer.complete(null);
        notifyListeners();
      }
    });
    final answer = await completer.future;
    timer.cancel();
    if (notify) {
      unawaited(Device.dismissConfirm().catchError((_) {}));
    }
    if (pending?.completer == completer) pending = null;
    notifyListeners();
    return answer;
  }

  Future<bool> requestConfirm(String title, String body) async {
    return (await _requestPending(title, body)) == 'allow';
  }

  /// Server-driven approval form: returns the chosen option value, or null
  /// when dismissed. Never auto-answered — only the dialog host answers.
  Future<String?> requestElicit(
    String title,
    String body,
    List<({String value, String label})> options,
  ) =>
      _requestPending(title, body, options: options, notify: false);

  void answerPending(String? value) {
    final current = pending;
    if (current == null) return;
    pending = null;
    if (!current.completer.isCompleted) current.completer.complete(value);
    notifyListeners();
  }

  /// Legacy bool answers (shade notification): map onto the pending ask —
  /// first offered choice on allow, the deny choice (or cancel) on refuse.
  void answerConfirm(bool allow) {
    final current = pending;
    if (current == null) return;
    final options = current.options;
    if (options == null) {
      answerPending(allow ? 'allow' : 'deny');
      return;
    }
    if (allow) {
      var first = options.first.value;
      for (final o in options) {
        if (o.value == 'ALLOW_ONCE') first = o.value;
      }
      answerPending(first);
      return;
    }
    var deny = 'deny';
    for (final o in options) {
      if (o.value == 'DENY_ONCE') {
        deny = o.value;
      }
    }
    answerPending(deny);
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
    if (_deletedThreadIds.contains(target.id)) return;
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
