// Kotlin - agent/RunController.kt - application-scoped run lifecycle owner
//
// Lives in AppContainer for the whole process, never in an Activity/ViewModel:
// rotation or Activity destruction detaches the Compose view only. The
// persisted thread in ThreadStore is the source of truth: process death loses
// the in-memory controller state (run token, queue, pending confirm, streamed
// command rows) and the OS stops AgentRunService with the process; the next
// launch reloads the latest thread file and starts fresh.
package com.mobileagent.agent

import androidx.annotation.VisibleForTesting
import com.mobileagent.app.AppEvent
import com.mobileagent.app.AppEvents
import com.mobileagent.llm.LlmClient
import com.mobileagent.model.Attachment
import com.mobileagent.model.ChatMessage
import com.mobileagent.model.ChatThread
import com.mobileagent.model.ReturnToChatMode
import com.mobileagent.model.Role
import com.mobileagent.model.Settings
import com.mobileagent.model.ThreadMeta
import com.mobileagent.model.asStringOrNull
import com.mobileagent.model.backgroundedRowText
import com.mobileagent.model.commandTitleFromArgs
import com.mobileagent.model.isRunningText
import com.mobileagent.model.runningRowText
import com.mobileagent.model.tolerantJson
import com.mobileagent.platform.PlatformFacade
import com.mobileagent.storage.MacroStore
import com.mobileagent.storage.MemoryStore
import com.mobileagent.storage.RoutineStore
import com.mobileagent.storage.RuntimeConfigStore
import com.mobileagent.storage.SettingsStore
import com.mobileagent.storage.ThreadStore
import com.mobileagent.tools.ElicitOption
import com.mobileagent.tools.McpToolSource
import com.mobileagent.tools.ToolProvider
import com.mobileagent.tools.ToolRegistry
import com.mobileagent.tools.formatCommandResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicLong

/** A confirmation dialog or MCP elicitation awaiting an answer. */
data class PendingConfirm(
    val id: Long,
    val title: String,
    val body: String,
    /** Server options for an elicitation form; null = plain Allow/Deny. */
    val options: List<ElicitOption>? = null,
)

/** A message typed while a run was live; [threadId] pins it to its chat. */
data class QueuedMessage(
    val text: String,
    val images: List<Attachment> = emptyList(),
    val threadId: String = "",
)

/** Read-only view of one streamed run_command job (`_CommandJob` in Dart). */
data class CommandJobRow(
    val rowId: String,
    val jobId: Int? = null,
    val command: String = "",
    val title: String? = null,
    val tail: String = "",
    val detached: Boolean = false,
    val done: Boolean = false,
    val stopped: Boolean = false,
)

/** Snapshot the Compose layer renders. [viewingRun] is true only while the
 * open thread owns the live run (cross-thread run status scoping). */
data class ChatState(
    val threadId: String,
    val title: String = "New chat",
    val messages: List<ChatMessage> = emptyList(),
    val running: Boolean = false,
    val runThreadId: String? = null,
    val status: String? = null,
    val queued: List<QueuedMessage> = emptyList(),
    val pendingConfirm: PendingConfirm? = null,
    val threads: List<ThreadMeta> = emptyList(),
) {
    val viewingRun: Boolean get() = running && runThreadId == threadId
}

/** The engine seam: production runs the ported [Agent]; tests script it. */
fun interface RunEngine {
    suspend fun run(hooks: AgentHooks, history: List<ChatMessage>)
}

class RunController(
    private val events: AppEvents,
    private val facade: PlatformFacade,
    private val threads: ThreadStore? = null,
    private val settingsStore: SettingsStore? = null,
    private val runtimeConfig: RuntimeConfigStore? = null,
    private val memoryStore: MemoryStore? = null,
    private val macros: MacroStore? = null,
    private val routines: RoutineStore? = null,
    private val tools: ToolProvider = ToolRegistry(emptyList()),
    private val mcp: McpToolSource? = null,
    private val capabilities: suspend () -> Map<String, Any?> = { facade.capabilities() },
    private val deviceInfo: suspend () -> Map<String, Any?> = { facade.deviceInfo() },
    private val llmFactory: (Settings, String?) -> LlmClient = { s, sid ->
        LlmClient(s, sessionId = sid)
    },
    private val permissionGate: PermissionGate = PermissionGate.shared,
    engine: RunEngine? = null,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val confirmTimeoutMs: Long = 120_000L,
    private val now: () -> Instant = { Instant.now() },
) {
    private val lock = Any()
    private val idSeq = AtomicLong(0)
    private val saveMutex = Mutex()
    private var thread: ChatThread = ChatThread(newId())

    private val _state = MutableStateFlow(
        ChatState(threadId = thread.id, title = thread.title),
    )
    val state: StateFlow<ChatState> = _state.asStateFlow()

    private val _settings = MutableStateFlow(Settings())
    val settings: StateFlow<Settings> = _settings.asStateFlow()

    private val _memory = MutableStateFlow("")
    val memory: StateFlow<String> = _memory.asStateFlow()

    private val _runtimeOverrides = MutableStateFlow<Map<String, JsonElement>>(emptyMap())
    val runtimeOverrides: StateFlow<Map<String, JsonElement>> = _runtimeOverrides.asStateFlow()

    private val _loaded = MutableStateFlow(false)
    val loaded: StateFlow<Boolean> = _loaded.asStateFlow()

    private val _runningFlow = MutableStateFlow(false)

    /** Granular projections of [state] for Phase 7 UI bindings. */
    val running: StateFlow<Boolean> = _runningFlow.asStateFlow()

    private val _queuedFlow = MutableStateFlow<List<QueuedMessage>>(emptyList())
    val queued: StateFlow<List<QueuedMessage>> = _queuedFlow.asStateFlow()

    private val _threadsFlow = MutableStateFlow<List<ThreadMeta>>(emptyList())
    val threadsFlow: StateFlow<List<ThreadMeta>> = _threadsFlow.asStateFlow()

    private val _pendingConfirmFlow = MutableStateFlow<PendingConfirm?>(null)
    val pendingConfirm: StateFlow<PendingConfirm?> = _pendingConfirmFlow.asStateFlow()

    private val _commandJobsFlow = MutableStateFlow<List<CommandJobRow>>(emptyList())
    val commandJobs: StateFlow<List<CommandJobRow>> = _commandJobsFlow.asStateFlow()

    /** ID of the assistant message currently being spoken via on-device TTS, or null. */
    val speakingMessageId: StateFlow<String?> get() = facade.ttsController.speakingMessageId

    suspend fun toggleSpeakMessage(messageId: String, text: String): Boolean =
        facade.ttsController.toggleMessage(messageId, text)

    fun stopSpeaking() {
        facade.stopTts()
    }

    // ---- guarded run/transcript state --------------------------------------

    private var runToken = 0
    private var isRunning = false
    private var status: String? = null
    private var activeRunThread: ChatThread? = null
    private var runJob: Job? = null
    private val queuedList = mutableListOf<QueuedMessage>()
    private val pendingCommands = linkedMapOf<String, CommandJob>()
    private val commandJobMap = mutableMapOf<Int, CommandJob>()
    private var pending: PendingConfirmEntry? = null
    private var threadMetas: List<ThreadMeta> = emptyList()
    private var deletedThreadIds = mutableSetOf<String>()
    private var loadedOnce = false
    private var audioModeActive = false

    fun setAudioMode(active: Boolean) {
        synchronized(lock) {
            audioModeActive = active
        }
        if (active) facade.ttsController.warmUp()
    }

    @Volatile
    private var testLlmEndpoint: TestLlmEndpoint? = null

    private val engineImpl: RunEngine = engine ?: RunEngine { hooks, history ->
        Agent(
            hooks = hooks,
            tools = tools,
            mcp = mcp,
            memoryStore = memoryStore,
            macros = macros,
            routines = routines,
            platform = facade,
            runtimeConfig = runtimeConfig,
            settingsStore = settingsStore,
            deviceInfo = deviceInfo,
            permissionGate = permissionGate,
            showIndicator = { facade.showControlIndicator(it) },
            llmFactory = llmFactory,
        ).run(history)
    }

    init {
        scope.launch {
            events.events.collect { onAppEvent(it) }
        }
    }

    // ---- lifecycle ---------------------------------------------------------

    /** Loads settings, runtime overrides, memory and the latest saved thread.
     * Idempotent across Activity recreations; call once per process. */
    suspend fun load() {
        synchronized(lock) {
            if (loadedOnce) return
            loadedOnce = true
        }
        val storedSettings = try {
            settingsStore?.load()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (storedSettings != null) _settings.value = storedSettings
        val overrides = try {
            runtimeConfig?.read()
        } catch (_: Exception) {
            null
        } ?: emptyMap()
        _runtimeOverrides.value = overrides
        _memory.value = try {
            memoryStore?.read() ?: ""
        } catch (_: Exception) {
            ""
        }
        val metas = try {
            threads?.list() ?: emptyList()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
        val stored = metas.firstOrNull()?.let { meta ->
            try {
                threads?.load(meta.id)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
        synchronized(lock) {
            threadMetas = metas
            thread = stored ?: ChatThread(newId())
            publishLocked()
        }
        _loaded.value = true
    }

    // ---- settings / memory / runtime overrides -----------------------------

    /** Saved settings with agent-config.json overrides applied per call, so a
     * model-written override or a Settings change mid-run applies next batch. */
    fun effectiveSettings(): Settings {
        val base = _settings.value
        val overrides = try {
            runtimeConfig?.read() ?: emptyMap()
        } catch (_: Exception) {
            emptyMap()
        }
        val applied = try {
            com.mobileagent.model.RuntimeConfig.apply(base, overrides)
        } catch (_: Exception) {
            base
        }
        val endpoint = testLlmEndpoint
        return if (endpoint == null) {
            applied
        } else {
            applied.copyWith(
                baseUrl = endpoint.baseUrl,
                model = endpoint.model,
                apiKey = endpoint.apiKey,
            )
        }
    }

    suspend fun updateSettings(next: Settings) {
        val prev = _settings.value
        _settings.value = next
        if (prev.effectiveClassifierModel != next.effectiveClassifierModel ||
            prev.provider != next.provider ||
            prev.baseUrl != next.baseUrl ||
            prev.effectiveApiKey != next.effectiveApiKey
        ) {
            permissionGate.clearCache()
        }
        // Serialized saves: an older blob finishing last must never overwrite
        // a newer one. A failed save still releases the next writer.
        val store = settingsStore ?: return
        saveMutex.withLock {
            store.save(next)
        }
    }

    suspend fun setMemory(text: String) {
        try {
            memoryStore?.write(text)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
        refreshMemory()
    }

    suspend fun clearRuntimeOverrides() {
        try {
            runtimeConfig?.clear()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
        _runtimeOverrides.value = emptyMap()
    }

    fun refreshMemory() {
        _memory.value = try {
            memoryStore?.read() ?: ""
        } catch (_: Exception) {
            ""
        }
    }

    /** Re-reads the thread index from disk (AppState.refresh). */
    suspend fun reloadThreads() {
        val store = threads ?: return
        val metas = try {
            withContext(ioDispatcher) { store.list() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return
        }
        synchronized(lock) {
            threadMetas = metas
            publishLocked()
        }
    }

    private fun refreshRuntimeOverrides() {
        _runtimeOverrides.value = try {
            runtimeConfig?.read() ?: emptyMap()
        } catch (_: Exception) {
            emptyMap()
        }
    }

    // ---- chat / run lifecycle ----------------------------------------------

    /** Starts a run for the current thread, or queues the message while one is
     * already live. Claims the run synchronously so a double tap cannot start
     * two engines. */
    fun send(text: String, images: List<Attachment> = emptyList()): Boolean =
        sendInternal(text, images, inheritedStayInApp = false)

    private fun sendInternal(
        text: String,
        images: List<Attachment>,
        inheritedStayInApp: Boolean,
    ): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty() && images.isEmpty()) return false
        val claim: Pair<ChatThread, Int>? = synchronized(lock) {
            if (isRunning) {
                queuedList.add(QueuedMessage(trimmed, images, thread.id))
                publishLocked()
                null
            } else {
                val target = thread
                runToken++
                val token = runToken
                isRunning = true
                status = null
                activeRunThread = target
                target.messages.add(
                    ChatMessage(id = newId(), role = Role.USER, text = trimmed, images = images),
                )
                if (target.title == "New chat") {
                    val base = if (trimmed.isEmpty()) "Image" else trimmed
                    target.title = if (base.length > 42) "${base.substring(0, 42)}..." else base
                }
                publishLocked()
                target to token
            }
        }
        if (claim == null) return true
        if (!inheritedStayInApp) facade.stopTts()
        launchRun(claim.second, claim.first, inheritedStayInApp = inheritedStayInApp)
        return true
    }

    /** Queues a message for when the current run finishes (steer-lite). */
    fun queue(text: String, images: List<Attachment> = emptyList()) {
        if (text.trim().isEmpty() && images.isEmpty()) return
        synchronized(lock) {
            queuedList.add(QueuedMessage(text, images, thread.id))
            publishLocked()
        }
    }

    fun cancelQueued(index: Int) {
        synchronized(lock) {
            if (index < 0 || index >= queuedList.size) return
            queuedList.removeAt(index)
            publishLocked()
        }
    }

    /** Hands the oldest queued message for the run's thread to the live run;
     * the engine puts it after the current tool batch. */
    fun takeQueuedForRun(): ChatMessage? = synchronized(lock) {
        val runThread = activeRunThread ?: thread
        val index = queuedList.indexOfFirst { it.threadId.isEmpty() || it.threadId == runThread.id }
        if (index < 0) return@synchronized null
        val next = queuedList.removeAt(index)
        val message = ChatMessage(
            id = newId(),
            role = Role.USER,
            text = next.text.trim(),
            images = next.images,
        )
        runThread.messages.add(message)
        publishLocked()
        message
    }

    /** Stops the live run (Ctrl-C, not a queue wipe) and lets the oldest queued
     * message for this thread start as a fresh run. */
    fun stop() {
        class StopPlan(val displaced: PendingConfirmEntry?, val target: ChatThread, val job: Job?)

        val plan = synchronized(lock) {
            val displaced = pending
            pending = null
            runToken++
            val target = activeRunThread ?: thread
            val job = runJob
            status = null
            isRunning = false
            activeRunThread = null
            runJob = null
            for (i in target.messages.indices) {
                val message = target.messages[i]
                if (message.streaming) {
                    target.messages[i] = message.copyWith(streaming = false)
                }
                if (message.role == Role.TOOL && isRunningText(message.text)) {
                    target.messages[i] = message.copyWith(
                        text = "[stopped before this tool finished]",
                        isError = true,
                    )
                }
            }
            for (command in commandJobMap.values) command.stopped = true
            publishLocked()
            StopPlan(displaced, target, job)
        }
        plan.displaced?.let { if (!it.deferred.isCompleted) it.deferred.complete(null) }
        plan.job?.cancel()
        facade.stopTts()
        scope.launch {
            try {
                facade.stopRun()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
            try {
                facade.stopControlSession(bringToFront = true)
                facade.bringToFront()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
            try {
                facade.hideControlIndicator()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
            persistThread(plan.target)
            drainQueue()
        }
    }

    private fun launchRun(
        token: Int,
        runThread: ChatThread,
        inheritedStayInApp: Boolean = false,
    ) {
        val job = scope.launch {
            persistThread(runThread)
            if (isStale(token)) return@launch
            try {
                facade.startRun("Agent is working on your phone")
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
            if (isStale(token)) {
                try {
                    facade.stopRun()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
                return@launch
            }
            refreshRuntimeOverrides()
            val caps = try {
                capabilities()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                mapOf("screenControl" to true)
            }
            var outcome: AgentRunOutcome? = null
            val hooks = buildHooks(token, runThread, caps, onOutcome = { outcome = it })
            val (history, runStartIndex) = synchronized(lock) {
                runThread.messages.toList() to runThread.messages.size
            }
            try {
                engineImpl.run(hooks, history)
            } finally {
                cleanupRun(
                    token = token,
                    runThread = runThread,
                    outcome = outcome,
                    runStartIndex = runStartIndex,
                    inheritedStayInApp = inheritedStayInApp,
                )
            }
        }
        synchronized(lock) {
            if (token == runToken) runJob = job else job.cancel()
        }
    }

    private suspend fun cleanupRun(
        token: Int,
        runThread: ChatThread,
        outcome: AgentRunOutcome? = null,
        runStartIndex: Int = 0,
        inheritedStayInApp: Boolean = false,
    ) {
        if (isStale(token)) return
        synchronized(lock) {
            if (token != runToken) return
            status = null
            for (i in runThread.messages.indices) {
                val message = runThread.messages[i]
                if (message.streaming) {
                    runThread.messages[i] = message.copyWith(streaming = false)
                }
            }
        }
        try {
            facade.stopRun()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
        val hadScreenContext = (outcome?.hadScreenSession == true) || inheritedStayInApp
        val mode = effectiveSettings().returnToChatMode
        val bringToFront = when {
            outcome == null -> mode.shouldBringToFront()
            outcome.failed -> true
            outcome.stayedInApp -> mode == ReturnToChatMode.ALWAYS
            else -> mode.shouldBringToFront()
        }
        try {
            facade.stopControlSession(bringToFront = bringToFront)
            if (bringToFront && hadScreenContext) {
                facade.bringToFront()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
        val stayedAfterScreenWork = outcome != null &&
            !outcome.failed &&
            !bringToFront &&
            (outcome.stayedInApp || hadScreenContext)
        if (stayedAfterScreenWork && !isStale(token)) {
            val summary = lastAssistantToast(runThread, fromIndex = runStartIndex)
            if (summary != null) {
                try {
                    facade.toast(summary, long = true, onlyIfBackground = true)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
            }
        }
        refreshMemory()
        persistThread(runThread)
        var released = false
        synchronized(lock) {
            if (token == runToken && activeRunThread === runThread) {
                isRunning = false
                activeRunThread = null
                runJob = null
                status = null
                publishLocked()
                released = true
            }
        }
        if (released) drainQueue(afterStayInApp = stayedAfterScreenWork)
    }

    private fun lastAssistantToast(runThread: ChatThread, fromIndex: Int): String? {
        val raw = synchronized(lock) {
            val start = fromIndex.coerceIn(0, runThread.messages.size)
            runThread.messages
                .subList(start, runThread.messages.size)
                .lastOrNull { it.role == Role.ASSISTANT && !it.isError && it.text.isNotBlank() }
                ?.text
        } ?: return null
        return formatBackgroundToast(raw).takeIf { it.isNotEmpty() }
    }

    private fun drainQueue(afterStayInApp: Boolean = false) {
        val next: QueuedMessage = synchronized(lock) {
            if (isRunning || queuedList.isEmpty()) return
            val index = queuedList.indexOfFirst { it.threadId.isEmpty() || it.threadId == thread.id }
            if (index < 0) return
            queuedList.removeAt(index)
        }
        sendInternal(next.text, next.images, inheritedStayInApp = afterStayInApp)
    }

    private fun isStale(token: Int): Boolean = synchronized(lock) { token != runToken }

    private fun buildHooks(
        token: Int,
        runThread: ChatThread,
        caps: Map<String, Any?>,
        onOutcome: (AgentRunOutcome) -> Unit = {},
    ): AgentHooks = AgentHooks(
        settings = { effectiveSettings() },
        append = { message ->
            var speakDirect = false
            synchronized(lock) {
                if (token == runToken) {
                    runThread.messages.add(message)
                    if (runThread === thread) publishLocked()
                    speakDirect = audioModeActive &&
                        runThread === thread &&
                        message.role == Role.ASSISTANT &&
                        !message.isError &&
                        !message.streaming &&
                        message.text.isNotBlank()
                }
            }
            if (speakDirect) {
                facade.ttsController.onStreamingText(message.id, message.text, streaming = false)
            }
        },
        update = { id, change ->
            var streamedForTts: ChatMessage? = null
            synchronized(lock) {
                if (token == runToken) {
                    val index = runThread.messages.indexOfFirst { it.id == id }
                    if (index >= 0) {
                        val next = change(runThread.messages[index])
                        val job = jobForRowLocked(id)
                        val stored = if (job != null && job.detached && !job.done && !job.stopped) {
                            val marker = if (job.tail.isEmpty()) {
                                backgroundedRowText
                            } else {
                                "$backgroundedRowText\n${job.tail}"
                            }
                            next.copyWith(text = marker)
                        } else {
                            next
                        }
                        runThread.messages[index] = stored
                        if (runThread === thread) publishLocked()
                        if (audioModeActive &&
                            runThread === thread &&
                            stored.role == Role.ASSISTANT &&
                            !stored.isError
                        ) {
                            streamedForTts = stored
                        }
                    }
                }
            }
            if (streamedForTts != null) {
                facade.ttsController.onStreamingText(
                    messageId = streamedForTts!!.id,
                    markdownText = streamedForTts!!.text,
                    streaming = streamedForTts!!.streaming,
                )
            }
        },
        setStatus = { value ->
            synchronized(lock) {
                if (token == runToken) {
                    status = value
                    publishLocked()
                }
            }
        },
        confirm = { title, body -> requestConfirm(title, body) },
        elicit = { title, body, options -> requestElicit(title, body, options) },
        isCancelled = { synchronized(lock) { token != runToken } },
        onChanged = {
            synchronized(lock) {
                if (token == runToken && runThread === thread) publishLocked()
            }
        },
        sessionId = runThread.id,
        capabilities = caps.mapValues { it.value == true },
        takeQueued = { takeQueuedForRun() },
        beginCommand = { rowId -> beginCommand(rowId) },
        onOutcome = { outcome ->
            synchronized(lock) {
                if (token == runToken) onOutcome(outcome)
            }
        },
        audioMode = synchronized(lock) { audioModeActive },
    )

    // ---- confirmation routing ------------------------------------------------

    suspend fun requestConfirm(title: String, body: String): Boolean =
        requestPending(title, body, null, notify = true) == "allow"

    /** Server-driven approval form: returns the chosen option value or null. */
    suspend fun requestElicit(
        title: String,
        body: String,
        options: List<ElicitOption>,
    ): String? = requestPending(title, body, options, notify = false)

    private suspend fun requestPending(
        title: String,
        body: String,
        options: List<ElicitOption>?,
        notify: Boolean,
    ): String? {
        val next = PendingConfirmEntry(
            idSeq.incrementAndGet(),
            title,
            body,
            options,
            CompletableDeferred(),
        )
        val displaced = synchronized(lock) {
            val previous = pending
            pending = next
            publishLocked()
            previous
        }
        displaced?.let { if (!it.deferred.isCompleted) it.deferred.complete(null) }
        if (notify) {
            scope.launch {
                try {
                    facade.notifyConfirm(title, body)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
            }
        }
        val timer = scope.launch {
            delay(confirmTimeoutMs)
            synchronized(lock) {
                if (pending === next) {
                    pending = null
                    publishLocked()
                }
            }
            if (!next.deferred.isCompleted) next.deferred.complete(null)
        }
        val answer = next.deferred.await()
        timer.cancel()
        if (notify) {
            scope.launch {
                try {
                    facade.dismissConfirm()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
            }
        }
        synchronized(lock) {
            if (pending === next) {
                pending = null
                publishLocked()
            }
        }
        return answer
    }

    fun answerPending(value: String?) {
        val current = synchronized(lock) {
            val active = pending ?: return
            pending = null
            publishLocked()
            active
        }
        if (!current.deferred.isCompleted) current.deferred.complete(value)
    }

    /** Legacy bool answer (shade notification): maps onto the pending ask. */
    fun answerConfirm(allow: Boolean) {
        val current = synchronized(lock) { pending } ?: return
        val options = current.options
        if (options == null) {
            answerPending(if (allow) "allow" else "deny")
            return
        }
        if (allow) {
            val first = options.firstOrNull()?.value
            if (first == null) {
                answerPending("allow")
                return
            }
            var chosen = first
            for (option in options) {
                if (option.value == "ALLOW_ONCE") chosen = option.value
            }
            answerPending(chosen)
        } else {
            var deny = "deny"
            for (option in options) {
                if (option.value == "DENY_ONCE") deny = option.value
            }
            answerPending(deny)
        }
    }

    // ---- threads -------------------------------------------------------------

    fun newChat() {
        facade.stopTts()
        val old = synchronized(lock) {
            val previous = thread
            thread = ChatThread(newId())
            publishLocked()
            previous
        }
        scope.launch { persistThread(old) }
    }

    fun openThread(id: String) {
        val old = synchronized(lock) { thread }
        if (old.id != id) facade.stopTts()
        scope.launch {
            persistThread(old)
            val loadedThread = try {
                withContext(ioDispatcher) { threads?.load(id) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (loadedThread == null) return@launch
            synchronized(lock) {
                if (thread === old) {
                    thread = loadedThread
                    publishLocked()
                }
            }
        }
    }

    /** Rewrites earlier messages and runs again from the edit (Dart editMessage). */
    suspend fun editMessage(
        id: String,
        text: String,
        images: List<Attachment> = emptyList(),
    ) {
        val trimmed = text.trim()
        if (trimmed.isEmpty() && images.isEmpty()) return
        val start: Pair<ChatThread, Int>? = synchronized(lock) {
            if (isRunning) {
                queuedList.add(QueuedMessage(text, images, thread.id))
                publishLocked()
                null
            } else {
                val target = thread
                val index = target.messages.indexOfFirst { it.id == id }
                if (index < 0) {
                    null
                } else {
                    val original = target.messages[index]
                    while (target.messages.size > index) {
                        target.messages.removeAt(target.messages.size - 1)
                    }
                    target.messages.add(
                        original.copyWith(text = trimmed, images = images, edited = true),
                    )
                    runToken++
                    val token = runToken
                    isRunning = true
                    status = null
                    activeRunThread = target
                    publishLocked()
                    target to token
                }
            }
        }
        if (start == null) return
        facade.stopTts()
        launchRun(start.second, start.first)
    }

    /** Drops the last answer and re-runs from the trailing user message. */
    suspend fun retryLast() {
        val start: Pair<ChatThread, Int>? = synchronized(lock) {
            if (isRunning) {
                null
            } else {
                val target = thread
                runToken++
                val token = runToken
                isRunning = true
                status = null
                activeRunThread = target
                while (target.messages.isNotEmpty() && target.messages.last().role != Role.USER) {
                    target.messages.removeAt(target.messages.size - 1)
                }
                publishLocked()
                target to token
            }
        }
        if (start == null) return
        facade.stopTts()
        launchRun(start.second, start.first)
    }

    /** Deletes the thread file along with its queue entries and live run. */
    suspend fun deleteThread(id: String) {
        synchronized(lock) { deletedThreadIds.add(id) }
        val active = synchronized(lock) {
            activeRunThread?.id == id || thread.id == id
        }
        if (active) {
            facade.stopTts()
            cancelRunForDelete()
        }
        synchronized(lock) {
            queuedList.removeAll { it.threadId == id }
            publishLocked()
        }
        try {
            withContext(ioDispatcher) { threads?.delete(id) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
        val metas = try {
            withContext(ioDispatcher) { threads?.list() ?: emptyList() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
        synchronized(lock) {
            threadMetas = metas
            if (thread.id == id) thread = ChatThread(newId())
            publishLocked()
        }
    }

    /** Dart _cancelRun: clears the pending ask, bumps the token, stops the
     * foreground service and clears streaming flags; never drains the queue. */
    private suspend fun cancelRunForDelete() {
        val waiting = synchronized(lock) {
            val current = pending
            pending = null
            current
        }
        waiting?.let { if (!it.deferred.isCompleted) it.deferred.complete(null) }
        var wasRunning = false
        var job: Job? = null
        synchronized(lock) {
            if (isRunning) {
                wasRunning = true
                runToken++
                status = null
                isRunning = false
                activeRunThread = null
                job = runJob
                runJob = null
                for (i in thread.messages.indices) {
                    val message = thread.messages[i]
                    if (message.streaming) {
                        thread.messages[i] = message.copyWith(streaming = false)
                    }
                }
                publishLocked()
            }
        }
        if (wasRunning) {
            job?.cancel()
            try {
                facade.stopRun()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
            try {
                facade.stopControlSession(bringToFront = true)
                facade.bringToFront()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
            try {
                facade.hideControlIndicator()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
    }

    private suspend fun persistThread(target: ChatThread) {
        val store = threads ?: return
        if (synchronized(lock) { target.id in deletedThreadIds }) return
        try {
            val snapshot = synchronized(lock) {
                if (target.messages.isEmpty()) return
                ChatThread(
                    id = target.id,
                    title = target.title,
                    messages = target.messages.toMutableList(),
                    updatedAt = target.updatedAt,
                )
            }
            val metas = withContext(ioDispatcher) {
                store.save(snapshot)
                store.prune()
                store.list()
            }
            synchronized(lock) {
                threadMetas = metas
                publishLocked()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    // ---- streamed Termux command rows ---------------------------------------

    /** Reserves [rowId] for the run_command in flight; the slash command row
     * completes with a native job id when backgrounded. */
    fun beginCommand(rowId: String): CompletableDeferred<Int?> {
        val slot = CommandJob(
            rowId = rowId,
            thread = synchronized(lock) { activeRunThread ?: thread },
            completer = CompletableDeferred(),
        )
        synchronized(lock) {
            pendingCommands[rowId] = slot
            publishLocked()
        }
        scope.launch {
            val jobId = try {
                slot.completer.await()
            } catch (_: CancellationException) {
                return@launch
            }
            if (jobId == null) {
                synchronized(lock) {
                    pendingCommands.remove(rowId)
                    publishLocked()
                }
            } else if (synchronized(lock) { commandJobMap.containsKey(jobId) }) {
                backgroundCommand(jobId)
            }
        }
        return slot.completer
    }

    fun onTermuxStarted(jobId: Int) {
        synchronized(lock) {
            if (commandJobMap.containsKey(jobId)) return
            if (pendingCommands.isEmpty()) return
            // Single-flight: one run_command runs at a time.
            val rowId = pendingCommands.keys.last()
            val slot = pendingCommands.remove(rowId) ?: return
            slot.jobId = jobId
            commandJobMap[jobId] = slot
            // A stop between the reservation and this push must still win.
            if (!isRunning) slot.stopped = true
            updateCommandRowLocked(slot) { it.copyWith(toolJobId = jobId) }
            publishLocked()
        }
    }

    fun onTermuxOutput(jobId: Int, delta: String) {
        val job = synchronized(lock) {
            val slot = commandJobMap[jobId] ?: return
            if (slot.stopped || slot.done) return
            slot.tail = capCommandTail(slot.tail + delta)
            refreshCommandRowLocked(slot)
            publishLocked()
            slot
        }
        val current = now()
        if (Duration.between(job.lastPersist, current).toMillis() >= 2000) {
            job.lastPersist = current
            scope.launch { persistThread(job.thread) }
        }
    }

    fun onTermuxDone(jobId: Int, result: Map<String, Any?>) {
        val job = synchronized(lock) {
            val slot = commandJobMap.remove(jobId) ?: return
            slot.done = true
            if (!slot.stopped) {
                val formatted = formatCommandResult(result).let {
                    if (it.length > 12000) "${it.substring(0, 12000)}\n[truncated]" else it
                }
                updateCommandRowLocked(slot) { message ->
                    message.copyWith(text = formatted, isError = result["ok"] != true)
                }
                if (slot.detached) {
                    val exit = result["exit_code"]
                    val title = (result["title"] as? String ?: "").trim()
                    val note = if (title.isEmpty()) {
                        "[background command] finished, exit $exit"
                    } else {
                        "[background command] $title finished, exit $exit"
                    }
                    slot.thread.messages.add(
                        ChatMessage(id = newId(), role = Role.ASSISTANT, text = note),
                    )
                }
            }
            publishLocked()
            slot
        }
        scope.launch { persistThread(job.thread) }
    }

    fun backgroundCommand(jobId: Int) {
        val job = synchronized(lock) {
            val slot = commandJobMap[jobId] ?: return
            if (slot.done || slot.stopped || slot.detached) return
            slot.detached = true
            refreshCommandRowLocked(slot)
            publishLocked()
            slot
        }
        scope.launch {
            try {
                facade.detachCommand(jobId)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
            if (!job.completer.isCompleted) job.completer.complete(jobId)
        }
    }

    private fun refreshCommandRowLocked(job: CommandJob) {
        val marker = if (job.detached) backgroundedRowText else runningRowText
        updateCommandRowLocked(job) { message ->
            message.copyWith(text = if (job.tail.isEmpty()) marker else "$marker\n${job.tail}")
        }
    }

    private fun updateCommandRowLocked(job: CommandJob, change: (ChatMessage) -> ChatMessage) {
        val index = job.thread.messages.indexOfFirst { it.id == job.rowId }
        if (index >= 0) job.thread.messages[index] = change(job.thread.messages[index])
    }

    private fun jobForRowLocked(rowId: String): CommandJob? {
        for (job in commandJobMap.values) {
            if (job.rowId == rowId) return job
        }
        return pendingCommands[rowId]
    }

    private fun capCommandTail(tail: String): String =
        if (tail.length <= 12000) tail else tail.substring(tail.length - 12000)

    // ---- app events ----------------------------------------------------------

    private fun onAppEvent(event: AppEvent) {
        when (event) {
            is AppEvent.ConfirmAnswer -> answerConfirm(event.allow)
            AppEvent.ControlStopped -> stop()
            is AppEvent.TermuxStarted -> onTermuxStarted(event.jobId)
            is AppEvent.TermuxOutput -> onTermuxOutput(event.jobId, event.delta)
            is AppEvent.TermuxDone -> onTermuxDone(event.jobId, event.args)
            else -> {}
        }
    }

    // ---- test seams ----------------------------------------------------------

    /** Test-only LLM endpoint override: production leaves this null, so no
     * shipped user-facing behavior changes. */
    data class TestLlmEndpoint(
        val baseUrl: String,
        val model: String = "fake-model",
        val apiKey: String = "fake-key",
    )

    @VisibleForTesting
    fun overrideLlmEndpointForTests(
        baseUrl: String,
        model: String = "fake-model",
        apiKey: String = "fake-key",
    ) {
        testLlmEndpoint = TestLlmEndpoint(baseUrl, model, apiKey)
    }

    @VisibleForTesting
    fun clearLlmEndpointOverrideForTests() {
        testLlmEndpoint = null
    }

    // ---- internals -----------------------------------------------------------

    private class PendingConfirmEntry(
        val id: Long,
        val title: String,
        val body: String,
        val options: List<ElicitOption>?,
        val deferred: CompletableDeferred<String?>,
    )

    private class CommandJob(
        val rowId: String,
        val thread: ChatThread,
        val completer: CompletableDeferred<Int?>,
    ) {
        var jobId: Int? = null
        var detached = false
        var done = false
        var stopped = false
        var tail = ""
        var lastPersist: Instant = Instant.EPOCH
    }

    private fun newId(): String = "${System.currentTimeMillis()}-${idSeq.incrementAndGet()}"

    private fun publishLocked() {
        val current = thread
        val pendingSnapshot = pending?.let { PendingConfirm(it.id, it.title, it.body, it.options) }
        val queuedSnapshot = queuedList.toList()
        val messageSnapshot = current.messages.toList()
        _state.value = ChatState(
            threadId = current.id,
            title = current.title,
            messages = messageSnapshot,
            running = isRunning,
            runThreadId = activeRunThread?.id,
            status = status,
            queued = queuedSnapshot,
            pendingConfirm = pendingSnapshot,
            threads = threadMetas,
        )
        _runningFlow.value = isRunning
        _queuedFlow.value = queuedSnapshot
        _threadsFlow.value = threadMetas
        _pendingConfirmFlow.value = pendingSnapshot
        _commandJobsFlow.value = commandJobsSnapshotLocked()
    }

    private fun commandJobsSnapshotLocked(): List<CommandJobRow> {
        val rows = ArrayList<CommandJobRow>(commandJobMap.size + pendingCommands.size)
        for (job in commandJobMap.values) rows.add(commandJobRowLocked(job))
        for (slot in pendingCommands.values) rows.add(commandJobRowLocked(slot))
        return rows
    }

    private fun commandJobRowLocked(job: CommandJob): CommandJobRow {
        val row = job.thread.messages.firstOrNull { it.id == job.rowId }
        return CommandJobRow(
            rowId = job.rowId,
            jobId = job.jobId,
            command = commandFromArgs(row?.toolArgs),
            title = commandTitleFromArgs(row?.toolArgs),
            tail = job.tail,
            detached = job.detached,
            done = job.done,
            stopped = job.stopped,
        )
    }

    private fun commandFromArgs(args: String?): String {
        if (args.isNullOrBlank()) return ""
        return try {
            val obj = tolerantJson.parseToJsonElement(args) as? JsonObject ?: return ""
            obj["command"].asStringOrNull() ?: ""
        } catch (_: Exception) {
            ""
        }
    }
}

private val FENCED_CODE_RE = Regex("```[\\s\\S]*?```")
private val INLINE_CODE_RE = Regex("`([^`]+)`")
private val MARKDOWN_LINK_RE = Regex("\\[([^\\]]+)]\\([^)]+\\)")
private val HEADING_PREFIX_RE = Regex("^#{1,6}\\s+", setOf(RegexOption.MULTILINE))
private val LIST_PREFIX_RE = Regex("^\\s*[-*•]\\s+", setOf(RegexOption.MULTILINE))
private val EMPHASIS_RE = Regex("(\\*\\*|__|\\*|~~)(.*?)\\1")
private val WHITESPACE_RE = Regex("\\s+")

/** Strips common Markdown chrome and caps length for a one-line Android toast. */
internal fun formatBackgroundToast(raw: String, maxChars: Int = 140): String {
    var s = raw.replace(FENCED_CODE_RE, " ")
    val codeSpans = mutableListOf<String>()
    s = INLINE_CODE_RE.replace(s) { match ->
        val idx = codeSpans.size
        codeSpans.add(match.groupValues[1])
        "\u0000$idx\u0000"
    }
    s = s.replace(MARKDOWN_LINK_RE, "$1")
    s = s.replace(HEADING_PREFIX_RE, "")
    s = s.replace(LIST_PREFIX_RE, "")
    // Run twice to unwrap nested bold+italic (e.g. ***done*** or **_done_**).
    s = s.replace(EMPHASIS_RE, "$2")
    s = s.replace(EMPHASIS_RE, "$2")
    for (i in codeSpans.indices) {
        s = s.replace("\u0000$i\u0000", codeSpans[i])
    }
    s = s.replace(WHITESPACE_RE, " ").trim()
    if (s.length <= maxChars) return s
    return "${s.substring(0, (maxChars - 1).coerceAtLeast(1)).trimEnd()}…"
}
