// Dart - lib/state/app_state.dart - single source of truth for the UI
import 'dart:async';

import 'package:flutter/widgets.dart';

import '../core/agent.dart';
import '../core/bridge.dart';
import '../core/llm.dart';
import '../core/memory.dart';
import '../core/mcp.dart';
import '../core/models.dart';
import '../core/permissions.dart';
import '../core/runtime_config.dart';
import '../core/settings.dart';
import '../core/store.dart';
import '../core/tools.dart' show formatCommandResult;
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

/// One live streamed run_command: the transcript row that shows it, the
/// thread object that owns the row (held directly: events keep landing after
/// the run ended and the user switched chats), and the slot the tool call
/// races against.
class _CommandJob {
  _CommandJob({
    required this.rowId,
    required this.thread,
    required this.completer,
  });

  final String rowId;
  final ChatThread thread;
  final Completer<int?> completer;

  /// Native job id, bound when termuxStarted arrives.
  int? jobId;

  /// Set when the user moved the command to the background.
  bool detached = false;

  /// Set when the completion event landed.
  bool done = false;

  /// Set when the run was stopped: late output/done events must not
  /// resurrect the row.
  bool stopped = false;

  /// Streamed tail shown on the row while it runs (head dropped past 12k).
  String tail = '';

  /// Last store write for this row; output events are throttled against it.
  DateTime lastPersist = DateTime.fromMillisecondsSinceEpoch(0);
}

class AppState extends ChangeNotifier {
  AppState._(
    this._settingsStore,
    this._store,
    this.settings,
    this.thread, {
    Future<List<ModelInfo>> Function(Settings)? catalogFetcher,
  }) : _catalogFetcher = catalogFetcher;

  final SettingsStore _settingsStore;
  final ThreadStore _store;
  final Future<List<ModelInfo>> Function(Settings)? _catalogFetcher;

  Settings settings;
  ChatThread thread;
  ChatThread? _runThread;

  /// Claims the single engine for [target] before any await, so a double tap
  /// cannot start two runs and a stop always knows which thread it stops.
  void _claimRun(ChatThread target) {
    _runThread = target;
    running = true;
  }

  /// Ends the run owned by [owned], or whatever run is live when [owned] is
  /// null. A stale [owned] (a newer run already claimed) is ignored, so the
  /// newer run keeps its thread and its `running` flag.
  void _releaseRun([ChatThread? owned]) {
    if (owned != null && !identical(_runThread, owned)) return;
    _runThread = null;
    running = false;
  }

  List<ChatMessage> get messages => thread.messages;

  bool running = false;
  String? status;

  /// True only while the open thread owns the live run. A run in another
  /// thread must not paint its status row (or stop button) under an idle
  /// chat the user switched to.
  bool get viewingRun => running && _runThread?.id == thread.id;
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

  /// run_command rows reserved by the agent loop, awaiting their native job
  /// id. Keyed by row id; the agent loop runs one command at a time.
  final Map<String, _CommandJob> _pendingCommands = {};

  /// Streamed command jobs by native job id; a job is removed by its done
  /// event (or a stop) and never outlives it.
  final Map<int, _CommandJob> _commandJobs = {};

  // ---- streamed Termux command jobs ---------------------------------------

  /// AgentHooks.beginCommand: reserves [rowId] for the run_command in
  /// flight. termuxStarted re-keys the slot by native job id. The tool
  /// completes the slot with:
  ///  - null when the bridge settled first and nothing ever streamed —
  ///    the reservation is dropped;
  ///  - a job id when the command went to the background — either the user
  ///    tapped Move-to-background or the bridge timed out on a live
  ///    streamed job (tools.dart reports the timeout that way). Routing
  ///    both through backgroundCommand flips the row to the backgrounded
  ///    marker and makes the [background command] completion note and the
  ///    native notification fire; it is idempotent for the tapped path.
  Completer<int?> beginCommand(String rowId) {
    final slot = _CommandJob(
      rowId: rowId,
      thread: _runThread ?? thread,
      completer: Completer<int?>(),
    );
    _pendingCommands[rowId] = slot;
    unawaited(slot.completer.future.then((jobId) {
      if (jobId == null) {
        _pendingCommands.remove(rowId);
        return;
      }
      if (_commandJobs.containsKey(jobId)) {
        unawaited(backgroundCommand(jobId));
      }
    }));
    return slot.completer;
  }

  /// Native push: a streamed command actually started in Termux. Binds the
  /// pending row slot to the native job id so output events can find it.
  void onTermuxStarted(int jobId) {
    if (_commandJobs.containsKey(jobId)) return;
    if (_pendingCommands.isEmpty) return;
    // Single-flight: the agent loop runs one run_command at a time, so the
    // newest reservation is the one this start belongs to.
    final rowId = _pendingCommands.keys.last;
    final slot = _pendingCommands.remove(rowId)!;
    slot.jobId = jobId;
    _commandJobs[jobId] = slot;
    // A stop between the reservation and this push must still win: the row
    // was already rewritten and late events must not resurrect it.
    if (!running) slot.stopped = true;
    _updateCommandRow(slot, (message) => message.copyWith(toolJobId: jobId));
    notifySoon();
  }

  /// Native push: new streamed output for a running command. The row shows
  /// the live tail while it runs, on the same persist path every row change
  /// uses — it works after the run ended too, through the job's thread.
  void onTermuxOutput(int jobId, String delta) {
    final job = _commandJobs[jobId];
    if (job == null || job.stopped || job.done) return;
    job.tail = _capCommandTail('${job.tail}$delta');
    _refreshCommandRow(job);
    notifySoon();
    _persistCommandJob(job);
  }

  /// Native push: a streamed command finished. The row gets the final
  /// formatted result; a backgrounded command also posts a visible note in
  /// the thread so the completion is seen even after the agent moved on.
  Future<void> onTermuxDone(int jobId, Map<String, dynamic> result) async {
    final job = _commandJobs.remove(jobId);
    if (job == null) return;
    job.done = true;
    if (!job.stopped) {
      final formatted = formatCommandResult(result);
      final capped = formatted.length > 12000
          ? '${formatted.substring(0, 12000)}\n[truncated]'
          : formatted;
      _updateCommandRow(
        job,
        (message) => message.copyWith(
          text: capped,
          isError: result['ok'] != true,
        ),
      );
      if (job.detached) {
        final exit = result['exit_code'];
        final title = (result['title'] as String? ?? '').trim();
        // The note is a wake-up marker only — no output body. The full
        // result lives in the tool row above, and a body here would land
        // in history as an assistant message the model echoes back in its
        // final reply.
        job.thread.messages.add(ChatMessage(
          id: _newId(),
          role: Role.assistant,
          text: title.isEmpty
              ? '[background command] finished, exit $exit'
              : '[background command] $title finished, exit $exit',
        ));
      }
    }
    await _persistThread(job.thread);
    if (identical(job.thread, thread)) {
      notifyListeners();
    } else {
      notifySoon();
    }
  }

  /// "Move to background": the command keeps running in Termux, the tool call
  /// returns early through its slot, and the finish arrives later as an
  /// event plus a notification. Idempotent: a second tap on an already
  /// backgrounded row changes nothing.
  Future<void> backgroundCommand(int jobId) async {
    final job = _commandJobs[jobId];
    if (job == null || job.done || job.stopped || job.detached) return;
    job.detached = true;
    _refreshCommandRow(job);
    notifyListeners();
    try {
      await Device.detachCommand(jobId);
    } catch (_) {}
    if (!job.completer.isCompleted) job.completer.complete(jobId);
  }

  _CommandJob? _jobForRow(String rowId) {
    for (final job in _commandJobs.values) {
      if (job.rowId == rowId) return job;
    }
    return _pendingCommands[rowId];
  }

  /// Rewrites the job's row with its live marker plus the streamed tail.
  void _refreshCommandRow(_CommandJob job) {
    final marker = job.detached ? backgroundedRowText : runningRowText;
    _updateCommandRow(
      job,
      (message) => message.copyWith(
        text: job.tail.isEmpty ? marker : '$marker\n${job.tail}',
      ),
    );
  }

  void _updateCommandRow(
      _CommandJob job, ChatMessage Function(ChatMessage) change) {
    final index =
        job.thread.messages.indexWhere((message) => message.id == job.rowId);
    if (index < 0) return;
    job.thread.messages[index] = change(job.thread.messages[index]);
  }

  /// Tail cap for the live row: keep the newest 12k characters.
  static String _capCommandTail(String tail) =>
      tail.length <= 12000 ? tail : tail.substring(tail.length - 12000);

  /// Output events arrive every ~400 ms and the store rewrites the whole
  /// thread, so persist at most every 2 s per job. The done event always
  /// persists, so the final row text is never lost.
  Future<void> _persistCommandJob(_CommandJob job) async {
    final now = DateTime.now();
    if (now.difference(job.lastPersist) < const Duration(seconds: 2)) return;
    job.lastPersist = now;
    await _persistThread(job.thread);
  }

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
  bool get catalogLoading => _catalogLoading;
  int _catalogGeneration = 0;

  int _runToken = 0;
  Timer? _notifyTimer;
  Future<void> _saveQueue = Future<void>.value();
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
    ThreadStore store, {
    Future<List<ModelInfo>> Function(Settings)? catalogFetcher,
  }) async {
    final settings = await settingsStore.load();
    return AppState._(
      settingsStore,
      store,
      settings,
      ChatThread(id: 'test-thread'),
      catalogFetcher: catalogFetcher,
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
    final prev = settings;
    final endpointChanged = prev.provider != next.provider ||
        prev.baseUrl != next.baseUrl ||
        prev.effectiveApiKey != next.effectiveApiKey;
    final effective = endpointChanged
        ? next.copyWith(responsesModels: const {})
        : next;
    settings = effective;
    if (prev.effectiveClassifierModel != effective.effectiveClassifierModel ||
        endpointChanged) {
      PermissionGate.clearCache();
    }
    if (endpointChanged) {
      LlmClient.clearResponsesCache();
      catalog = const [];
      catalogError = '';
      _catalogLoading = false;
      _catalogGeneration++;
    }
    notifyListeners();
    await _saveSettings(effective);
  }

  /// Serializes settings writes so overlapping saves land in order; without it
  /// an older blob finishing last overwrites a newer one.
  Future<void> _saveSettings(Settings next) {
    final save = _saveQueue.then((_) => _settingsStore.save(next));
    // Keep the chain alive even if a save fails so later updates still write.
    _saveQueue = save.catchError((_) {});
    return save;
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
    final generation = _catalogGeneration;
    final target = settings;
    _catalogLoading = true;
    catalogError = '';
    notifyListeners();
    try {
      final loaded = await (_catalogFetcher?.call(target) ??
          LlmClient(target).modelsDetailed(cacheResponses: false));
      if (generation != _catalogGeneration) return;
      catalog = loaded;
      if (loaded.isEmpty) {
        catalogError = 'The provider returned no models.';
      }
      // Persist which models route over the Responses API so the transport
      // choice survives restarts, before any catalog load this session.
      final responsesIds = {
        for (final m in loaded)
          if (m.responses) m.id,
      };
      LlmClient.setResponsesCache(responsesIds);
      if (responsesIds.length != settings.responsesModels.length ||
          !responsesIds.containsAll(settings.responsesModels)) {
        final updated = settings.copyWith(responsesModels: responsesIds);
        settings = updated;
        try {
          await _saveSettings(updated);
        } catch (_) {}
        if (generation != _catalogGeneration) return;
      }
    } on LlmException catch (e) {
      if (generation != _catalogGeneration) return;
      catalogError = e.message;
    } catch (e) {
      if (generation != _catalogGeneration) return;
      catalogError = '$e';
    } finally {
      if (generation == _catalogGeneration) {
        _catalogLoading = false;
        notifyListeners();
      }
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
    status = null;
    _releaseRun();
    try {
      await Device.stopRun();
    } catch (_) {}
    try {
      await Device.hideControlIndicator();
    } catch (_) {}
    try {
      await Device.stopControlSession(bringToFront: true);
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
    // Queued messages bound to the deleted thread can never drain; the
    // others keep waiting.
    queued = [
      for (final entry in queued)
        if (entry.threadId != id) entry,
    ];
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
    _claimRun(targetThread);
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
      _releaseRun(targetThread);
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
    _claimRun(targetThread);
    notifyListeners();
    await _persistThread(targetThread);
    if (!identical(thread, targetThread)) {
      _releaseRun(targetThread);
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
    _claimRun(thread);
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
    status = null;
    final target = _runThread ?? thread;
    _releaseRun();
    for (var i = 0; i < target.messages.length; i++) {
      final message = target.messages[i];
      if (message.streaming) {
        target.messages[i] = message.copyWith(streaming: false);
      }
      // StartsWith, not equality: a streamed row carries its output tail
      // after the marker and must be caught the same as the bare one.
      if (message.role == Role.tool && isRunningText(message.text)) {
        target.messages[i] = message.copyWith(
          text: '[stopped before this tool finished]',
          isError: true,
        );
      }
    }
    // Live streamed jobs: flag them so late output/done events from Termux
    // cannot resurrect rows the stop just closed.
    for (final job in _commandJobs.values) {
      job.stopped = true;
    }
    try {
      await Device.stopRun();
    } catch (_) {}
    try {
      await Device.hideControlIndicator();
    } catch (_) {}
    try {
      await Device.stopControlSession(bringToFront: true);
    } catch (_) {}
    await _persistThread(target);
    notifyListeners();
    // Stop is Ctrl-C, not a queue wipe: the run aborts, but messages the
    // user queued mid-run survive and the oldest one for this thread
    // starts as a fresh run. The token bump above keeps the interrupted
    // run's own finally-drain from racing this one, and _drainQueue's
    // running check keeps a send that already claimed the run (during the
    // awaits above) from being double-started.
    _drainQueue();
  }

  Future<void> _run() async {
    final token = ++_runToken;
    final runThread = thread;
    _claimRun(runThread);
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
        final next = change(runThread.messages[index]);
        // The "moved to background" ack lands here right after the detach;
        // the row must stay a live streaming row (spinner + tail), so the
        // app's own backgrounded text wins over the ack until the job ends.
        final job = _jobForRow(id);
        if (job != null && job.detached && !job.done && !job.stopped) {
          final marker = job.tail.isEmpty
              ? backgroundedRowText
              : '$backgroundedRowText\n${job.tail}';
          runThread.messages[index] = next.copyWith(text: marker);
        } else {
          runThread.messages[index] = next;
        }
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
      beginCommand: beginCommand,
    );

    var outcome = const AgentRunOutcome(failed: true);
    try {
      outcome = await Agent(hooks).run(List.of(runThread.messages));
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
        final bringToFront = settings.returnToChatMode.shouldBringToFront(
          agentHint: outcome.stayedInApp ? false : null,
          failed: outcome.failed,
        );
        final stayedByFinally =
            outcome.screenSessionOpen && !bringToFront && !outcome.failed;
        try {
          await Device.stopControlSession(bringToFront: bringToFront);
        } catch (_) {}
        final stayedInApp = !outcome.failed &&
            !outcome.cancelled &&
            (outcome.stayedInApp || stayedByFinally);
        if (stayedInApp) {
          final snippet = formatBackgroundToast(outcome.finalReply);
          if (snippet.isNotEmpty) {
            try {
              await Device.toast(snippet, long: true, onlyIfBackground: true);
            } catch (_) {}
          }
        }
        memory = await MemoryStore().read();
        await _persistThread(runThread);
        // Clear running only after cleanup finishes: clearing it before the
        // awaits lets a fresh send start a run that this finally then stops.
        _releaseRun(runThread);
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
