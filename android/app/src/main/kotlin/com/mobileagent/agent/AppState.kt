// Kotlin - agent/AppState.kt - Phase 6 application-scoped state holder
//
// Ports the non-run half of lib/state/app_state.dart (boot/refresh, catalog,
// permissions/device probes, MCP servers, external prompt, permission hooks,
// settings/save delegation). Run lifecycle, transcript, queue, confirmations,
// thread persistence and Termux command jobs stay owned by [RunController];
// AppState delegates to it and re-exposes its StateFlows so Phase 7 Compose
// binds to one object.
//
// Emission ownership:
//   RunController -> state, running, queued, threads, pendingConfirm,
//                    commandJobs, settings, memory, runtimeOverrides, loaded
//   AppState      -> catalog, catalogError, catalogLoading, allFiles,
//                    screenControl, mediaAccess, calendarAccess,
//                    notificationsAllowed, capabilities, device, mcpServers,
//                    pendingExternalPrompt
package com.mobileagent.agent

import androidx.annotation.VisibleForTesting
import com.mobileagent.app.AppEvent
import com.mobileagent.app.AppEvents
import com.mobileagent.llm.LlmClient
import com.mobileagent.llm.LlmException
import com.mobileagent.mcp.McpOAuthTokens
import com.mobileagent.mcp.McpStore
import com.mobileagent.model.Attachment
import com.mobileagent.model.ChatMessage
import com.mobileagent.model.ModelInfo
import com.mobileagent.model.Settings
import com.mobileagent.model.ThreadMeta
import com.mobileagent.platform.PlatformFacade
import com.mobileagent.tools.ElicitOption
import com.mobileagent.tools.McpException
import com.mobileagent.tools.McpServerConfig
import com.mobileagent.tools.McpToolSchema
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement

/** Platform probes AppState needs; production wraps [PlatformFacade], tests fake. */
interface AppStatePlatform {
    suspend fun capabilities(): Map<String, Any?>
    suspend fun allFiles(): Boolean
    suspend fun accessibilityStatus(): Map<String, Boolean>
    suspend fun fixAccessibility(): Boolean
    suspend fun deviceInfo(): Map<String, Any?>
    suspend fun calendarAccess(): Boolean
    suspend fun takePrompt(): String?
}

class FacadeAppStatePlatform(private val facade: PlatformFacade) : AppStatePlatform {
    override suspend fun capabilities(): Map<String, Any?> = facade.capabilities()
    override suspend fun allFiles(): Boolean = facade.allFiles()
    override suspend fun accessibilityStatus(): Map<String, Boolean> = facade.accessibilityStatus()
    override suspend fun fixAccessibility(): Boolean = facade.fixAccessibility()
    override suspend fun deviceInfo(): Map<String, Any?> = facade.deviceInfo()
    override suspend fun calendarAccess(): Boolean = facade.calendarAccess()
    override suspend fun takePrompt(): String? = facade.takePrompt()
}

class AppState(
    val controller: RunController,
    private val platform: AppStatePlatform,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val mcpStore: McpStore? = null,
    private val events: AppEvents? = null,
    /** Catalog fetch seam: production calls LlmClient.modelsDetailed(). */
    private val modelsLoader: suspend (Settings) -> List<ModelInfo> = { settings ->
        LlmClient(settings).modelsDetailed(cacheResponses = false)
    },
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val sleep: suspend (Long) -> Unit = { delay(it) },
    /** MCP discovery seam for Settings (production: McpRepository.discover). */
    private val mcpDiscover: (suspend (McpServerConfig) -> List<McpToolSchema>)? = null,
    /** Google OAuth sign-in seam for Settings (production: AppContainer.mcpSignIn). */
    private val mcpSignIn: (suspend (String, String, List<String>, Boolean) -> McpOAuthTokens)? = null,
) {
    // ---- run-owned projections (single owner: RunController) ----------------

    val state: StateFlow<ChatState> get() = controller.state
    val running: StateFlow<Boolean> get() = controller.running
    val queued: StateFlow<List<QueuedMessage>> get() = controller.queued
    val threads: StateFlow<List<ThreadMeta>> get() = controller.threadsFlow
    val pendingConfirm: StateFlow<PendingConfirm?> get() = controller.pendingConfirm
    val commandJobs: StateFlow<List<CommandJobRow>> get() = controller.commandJobs
    val settings: StateFlow<Settings> get() = controller.settings
    val memory: StateFlow<String> get() = controller.memory
    val runtimeOverrides: StateFlow<Map<String, JsonElement>> get() = controller.runtimeOverrides
    val loaded: StateFlow<Boolean> get() = controller.loaded

    // ---- app-owned state ----------------------------------------------------

    private val _catalog = MutableStateFlow<List<ModelInfo>>(emptyList())
    val catalog: StateFlow<List<ModelInfo>> = _catalog.asStateFlow()

    private val _catalogError = MutableStateFlow("")
    val catalogError: StateFlow<String> = _catalogError.asStateFlow()

    private val _catalogLoading = MutableStateFlow(false)
    val catalogLoading: StateFlow<Boolean> = _catalogLoading.asStateFlow()
    private val catalogLock = Any()
    private var catalogGeneration = 0

    private val _allFiles = MutableStateFlow(false)
    val allFiles: StateFlow<Boolean> = _allFiles.asStateFlow()

    private val _screenControl = MutableStateFlow(false)
    val screenControl: StateFlow<Boolean> = _screenControl.asStateFlow()

    /** True once the first permission probe finished, so the UI can avoid
     * flashing a "limited access" banner from the pre-load defaults. */
    private val _permissionsReady = MutableStateFlow(false)
    val permissionsReady: StateFlow<Boolean> = _permissionsReady.asStateFlow()

    private val _mediaAccess = MutableStateFlow(false)
    val mediaAccess: StateFlow<Boolean> = _mediaAccess.asStateFlow()

    private val _calendarAccess = MutableStateFlow(false)
    val calendarAccess: StateFlow<Boolean> = _calendarAccess.asStateFlow()

    private val _notificationsAllowed = MutableStateFlow(false)
    val notificationsAllowed: StateFlow<Boolean> = _notificationsAllowed.asStateFlow()

    private val _capabilities = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    val capabilities: StateFlow<Map<String, Boolean>> = _capabilities.asStateFlow()

    private val _device = MutableStateFlow<Map<String, Any?>>(emptyMap())
    val device: StateFlow<Map<String, Any?>> = _device.asStateFlow()

    private val _mcpServers = MutableStateFlow<List<McpServerConfig>>(emptyList())
    val mcpServers: StateFlow<List<McpServerConfig>> = _mcpServers.asStateFlow()

    private val _pendingExternalPrompt = MutableStateFlow<String?>(null)
    val pendingExternalPrompt: StateFlow<String?> = _pendingExternalPrompt.asStateFlow()

    /** Armed before opening a runtime-permission dialog; fires once on result. */
    var permDialogHook: ((Boolean) -> Unit)? = null

    /** Armed while a grant is in flight; survives fires (MIUI hand-offs). */
    var permStateHook: (() -> Unit)? = null

    private val bootLock = Any()
    private var booted = false
    private var lastRepairMs = 0L
    private var accessibilityRetryJob: Job? = null
    /** First time the service was seen enabled-but-not-connected; reset on connect. */
    private var disconnectedSinceMs: Long? = null

    init {
        val source = events
        if (source != null) {
            scope.launch {
                source.events.collect { event ->
                    when (event) {
                        AppEvent.PermissionsChanged -> permStateChanged()
                        is AppEvent.PermissionResult -> permDialogAnswered(event.granted)
                        else -> {}
                    }
                }
            }
        }
    }

    // ---- boot / refresh -----------------------------------------------------

    /** Dart boot(): load persisted state, refresh probes/threads/memory,
     * load MCP servers and warm the catalog. Idempotent per process. */
    suspend fun load() {
        val first = synchronized(bootLock) {
            if (booted) false else {
                booted = true
                true
            }
        }
        if (!first) return
        try {
            controller.load()
            refresh()
            loadMcpServers()
            scope.launch { loadCatalog() }
        } catch (e: CancellationException) {
            // A cancelled boot must not wedge the next one.
            synchronized(bootLock) { booted = false }
            throw e
        }
    }

    /** Full refresh (Dart AppState.refresh): capabilities, permissions and a
     * throttled accessibility repair (20 s, never while a run owns the screen),
     * then threads, memory and the pending external prompt. */
    suspend fun refresh() {
        var a11yEnabled = false
        try {
            _capabilities.value = platform.capabilities().mapValues { it.value == true }
            _allFiles.value = platform.allFiles()
            val status = platform.accessibilityStatus()
            val enabled = status["enabled"] == true
            a11yEnabled = enabled
            val connected = status["connected"] == true
            if (enabled && !connected) {
                if (disconnectedSinceMs == null) disconnectedSinceMs = nowMs()
            } else {
                disconnectedSinceMs = null
            }
            val repaired = platform.accessibilityStatus()
            _screenControl.value = repaired["connected"] == true
            val info = platform.deviceInfo()
            _device.value = info
            _mediaAccess.value = info["media"] == true
            _notificationsAllowed.value = info["notifications"] == true
            _calendarAccess.value = platform.calendarAccess()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Native bridge only exists on Android.
        }
        accessibilityRetryJob?.cancel()
        if (a11yEnabled && !_screenControl.value && !controller.running.value) {
            // Enabled but unbound: a reinstall, process kill or MIUI drop left
            // the service stale. Give a natural bind a short window, then
            // toggle once (throttled, like the Dart app) so screen control
            // self-heals without tapping the banner.
            accessibilityRetryJob = scope.launch {
                try {
                    repeat(8) {
                        delay(250)
                        refreshPermissions()
                        if (_screenControl.value || controller.running.value) return@launch
                    }
                    val now = nowMs()
                    if (now - lastRepairMs < 20_000L) return@launch
                    val status = try {
                        platform.accessibilityStatus()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        emptyMap()
                    }
                    if (status["enabled"] != true || status["connected"] == true) return@launch
                    lastRepairMs = now
                    try {
                        platform.fixAccessibility()
                        delay(900)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                    }
                    refreshPermissions()
                } finally {
                    _permissionsReady.value = true
                }
            }
        } else {
            _permissionsReady.value = true
        }
        try {
            controller.reloadThreads()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
        controller.refreshMemory()
        try {
            val pending = platform.takePrompt()
            if (pending != null) _pendingExternalPrompt.value = pending
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    /** Re-reads only the permission flags Settings rows show. */
    suspend fun refreshPermissions() {
        try {
            _allFiles.value = platform.allFiles()
            val status = platform.accessibilityStatus()
            _screenControl.value = status["connected"] == true
            val info = platform.deviceInfo()
            _device.value = info
            _mediaAccess.value = info["media"] == true
            _notificationsAllowed.value = info["notifications"] == true
            _calendarAccess.value = platform.calendarAccess()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Native bridge only exists on Android.
        }
    }

    /** Explicit accessibility rebind; a stuck banner taps at most every 15 s.
     * Never toggles while the service may still be binding: requires a
     * sustained disconnect (>= 10 s) first, and never while a run is live. */
    suspend fun repairScreenControl() {
        val now = nowMs()
        if (controller.running.value || now - lastRepairMs < 15_000L) {
            refresh()
            return
        }
        val status = try {
            platform.accessibilityStatus()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        val enabled = status?.get("enabled") == true
        val connected = status?.get("connected") == true
        if (connected || !enabled) {
            if (connected) disconnectedSinceMs = null
            refresh()
            return
        }
        val since = disconnectedSinceMs ?: now.also { disconnectedSinceMs = it }
        if (now - since < 10_000L) {
            refresh()
            return
        }
        lastRepairMs = now
        try {
            platform.fixAccessibility()
            sleep(900)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
        refresh()
    }

    // ---- settings / memory / runtime overrides ------------------------------

    suspend fun updateSettings(next: Settings) {
        val prev = controller.settings.value
        val endpointChanged = prev.provider != next.provider ||
            prev.baseUrl != next.baseUrl ||
            prev.effectiveApiKey != next.effectiveApiKey
        val effective = if (endpointChanged) {
            next.copyWith(responsesModels = emptySet())
        } else {
            next
        }
        if (endpointChanged) {
            // Invalidate synchronously before awaiting the DataStore save so an
            // in-flight catalog load from the old endpoint cannot persist its
            // responsesModels into the new settings.
            synchronized(catalogLock) {
                catalogGeneration++
                _catalog.value = emptyList()
                _catalogError.value = ""
                _catalogLoading.value = false
                LlmClient.clearResponsesCache()
            }
        }
        controller.updateSettings(effective)
    }

    /** App-scoped settings write that survives screen disposal (e.g. Back). */
    fun updateSettingsAsync(next: Settings) {
        scope.launch { updateSettings(next) }
    }

    suspend fun setMemory(text: String) {
        controller.setMemory(text)
    }

    suspend fun clearRuntimeOverrides() {
        controller.clearRuntimeOverrides()
    }

    // ---- catalog -------------------------------------------------------------

    /** Loads /models once; a failed load keeps the previous list and exposes
     * the reason. Concurrent calls dedupe, force bypasses the non-empty cache. */
    suspend fun loadCatalog(force: Boolean = false) {
        val start: Boolean
        val generation: Int
        val target: Settings
        synchronized(catalogLock) {
            generation = catalogGeneration
            target = controller.effectiveSettings()
            start = if (_catalogLoading.value) {
                false
            } else if (!force && _catalog.value.isNotEmpty()) {
                false
            } else {
                _catalogLoading.value = true
                true
            }
        }
        if (!start) return
        _catalogError.value = ""
        try {
            val loaded = modelsLoader(target)
            val responsesIds = loaded.filter { it.responses }.map { it.id }.toSet()
            synchronized(catalogLock) {
                if (generation != catalogGeneration) return
                _catalog.value = loaded
                LlmClient.setResponsesCache(responsesIds)
            }
            val current = controller.settings.value
            if (responsesIds.size != current.responsesModels.size ||
                !responsesIds.containsAll(current.responsesModels)
            ) {
                val updated = current.copyWith(responsesModels = responsesIds)
                try {
                    controller.updateSettings(updated)
                } catch (_: Exception) {
                }
                if (generation != synchronized(catalogLock) { catalogGeneration }) return
            }
            if (loaded.isEmpty()) _catalogError.value = "The provider returned no models."
        } catch (e: LlmException) {
            if (generation == synchronized(catalogLock) { catalogGeneration }) {
                _catalogError.value = e.message
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (generation == synchronized(catalogLock) { catalogGeneration }) {
                _catalogError.value = e.toString()
            }
        } finally {
            synchronized(catalogLock) {
                if (generation == catalogGeneration) {
                    _catalogLoading.value = false
                }
            }
        }
    }

    fun modelInfo(id: String): ModelInfo? = _catalog.value.firstOrNull { it.id == id }

    // ---- MCP servers ---------------------------------------------------------

    suspend fun loadMcpServers() {
        val store = mcpStore ?: return
        try {
            _mcpServers.value = store.load()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    suspend fun saveMcpServers(next: List<McpServerConfig>) {
        _mcpServers.value = next
        val store = mcpStore ?: return
        try {
            store.save(next)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }

    /** Settings connect: discover tools for [server] (tokens refreshed by the
     * source are persisted to the store; callers reload afterwards). */
    suspend fun discoverMcpTools(server: McpServerConfig): List<McpToolSchema> {
        val discover = mcpDiscover ?: throw McpException("MCP discovery is unavailable.")
        return discover(server)
    }

    /** Settings OAuth sign-in seam (browser/loopback flow handled by the host). */
    suspend fun mcpOAuthSignIn(
        clientId: String,
        clientSecret: String,
        scopes: List<String>,
        androidRedirect: Boolean,
    ): McpOAuthTokens {
        val signIn = mcpSignIn ?: throw McpException("Google sign-in is unavailable.")
        return signIn(clientId, clientSecret, scopes, androidRedirect)
    }

    /** Direct device read for one permission (grant loop fresh-state reads). */
    suspend fun readGranted(kind: PermKind): Boolean {
        return when (kind) {
            PermKind.ALL_FILES -> platform.allFiles()
            PermKind.SCREEN_CONTROL -> {
                var status = platform.accessibilityStatus()
                if (status["connected"] == true) return true
                if (status["enabled"] != true) return false
                // Enabled but not bound yet: MIUI rebinds on its own cadence. One
                // bounded wait, then whatever the state says stands.
                sleep(2000)
                status = platform.accessibilityStatus()
                status["connected"] == true
            }
            PermKind.MEDIA -> platform.deviceInfo()["media"] == true
            PermKind.NOTIFICATIONS -> platform.deviceInfo()["notifications"] == true
            PermKind.CALENDAR -> platform.calendarAccess()
        }
    }

    // ---- permission hooks ----------------------------------------------------

    fun permDialogAnswered(granted: Boolean) {
        val hook = permDialogHook
        permDialogHook = null
        hook?.invoke(granted)
    }

    fun permStateChanged() {
        val hook = permStateHook
        if (hook != null) {
            hook()
            return
        }
        scope.launch { refreshPermissions() }
    }

    // ---- external prompt -----------------------------------------------------

    fun runExternalPrompt() {
        val prompt = _pendingExternalPrompt.value
        _pendingExternalPrompt.value = null
        if (prompt != null) scope.launch { send(prompt) }
    }

    fun dismissExternalPrompt() {
        _pendingExternalPrompt.value = null
    }

    // ---- run delegation (owner: RunController) -------------------------------

    suspend fun send(text: String, images: List<Attachment> = emptyList()): Boolean {
        if (!controller.running.value) {
            val trimmed = text.trim()
            if (trimmed.isEmpty() && images.isEmpty()) return false
            if (!allFiles.value || !screenControl.value) refresh()
        }
        return controller.send(text, images)
    }

    fun queue(text: String, images: List<Attachment> = emptyList()) {
        controller.queue(text, images)
    }

    fun cancelQueued(index: Int) {
        controller.cancelQueued(index)
    }

    fun takeQueuedForRun(): ChatMessage? = controller.takeQueuedForRun()

    fun stop() {
        controller.stop()
    }

    fun newChat() {
        controller.newChat()
    }

    fun openThread(id: String) {
        controller.openThread(id)
    }

    suspend fun deleteThread(id: String) {
        controller.deleteThread(id)
    }

    suspend fun editMessage(
        id: String,
        text: String,
        images: List<Attachment> = emptyList(),
    ) {
        controller.editMessage(id, text, images)
    }

    suspend fun retryLast() {
        controller.retryLast()
    }

    suspend fun requestConfirm(title: String, body: String): Boolean =
        controller.requestConfirm(title, body)

    suspend fun requestElicit(
        title: String,
        body: String,
        options: List<ElicitOption>,
    ): String? = controller.requestElicit(title, body, options)

    fun answerPending(value: String?) {
        controller.answerPending(value)
    }

    fun answerConfirm(allow: Boolean) {
        controller.answerConfirm(allow)
    }

    fun beginCommand(rowId: String) = controller.beginCommand(rowId)

    fun onTermuxStarted(jobId: Int) {
        controller.onTermuxStarted(jobId)
    }

    fun onTermuxOutput(jobId: Int, delta: String) {
        controller.onTermuxOutput(jobId, delta)
    }

    fun onTermuxDone(jobId: Int, result: Map<String, Any?>) {
        controller.onTermuxDone(jobId, result)
    }

    fun backgroundCommand(jobId: Int) {
        controller.backgroundCommand(jobId)
    }

    fun effectiveSettings(): Settings = controller.effectiveSettings()

    @VisibleForTesting
    fun overrideLlmEndpointForTests(
        baseUrl: String,
        model: String = "fake-model",
        apiKey: String = "fake-key",
    ) {
        controller.overrideLlmEndpointForTests(baseUrl, model, apiKey)
    }

    @VisibleForTesting
    fun clearLlmEndpointOverrideForTests() {
        controller.clearLlmEndpointOverrideForTests()
    }
}
