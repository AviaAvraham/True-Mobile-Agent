// Kotlin - ui/SettingsScreen.kt - Phase 7c port of lib/ui/settings_screen.dart
// Five categories (Model, Behaviour, Phone access, Connections, About):
// provider/model picker/test, behaviour + permission mode autosave, permission
// grant loop (appop watch, dialog answer, resume, explain sheet), MCP/Google
// connections, Termux/Shizuku sheets, screen-loop/about diagnostics.
package com.mobileagent.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.mobileagent.agent.AppState
import com.mobileagent.agent.GrantOutcome
import com.mobileagent.agent.PermKind
import com.mobileagent.agent.ReturnVerdict
import com.mobileagent.agent.attemptGrant
import com.mobileagent.agent.explainFor
import com.mobileagent.agent.verdictOnDialogAnswer
import com.mobileagent.agent.verdictOnReturn
import com.mobileagent.llm.LlmClient
import com.mobileagent.mcp.McpOAuthTokens
import com.mobileagent.mcp.applyGoogleConnection
import com.mobileagent.mcp.baselineMcpServers
import com.mobileagent.mcp.baselineScopesFor
import com.mobileagent.mcp.kDefaultGoogleOAuthClientId
import com.mobileagent.mcp.kDefaultGoogleOAuthClientSecret
import com.mobileagent.mcp.reusableGoogleConfig
import com.mobileagent.model.ModelInfo
import com.mobileagent.model.PermissionMode
import com.mobileagent.model.ProviderPreset
import com.mobileagent.model.ReturnToChatMode
import com.mobileagent.model.SettingChoice
import com.mobileagent.model.Settings
import com.mobileagent.model.modelDisplayName
import com.mobileagent.tools.McpException
import com.mobileagent.tools.McpServerConfig
import com.mobileagent.tools.McpToolSchema
import com.mobileagent.ui.theme.AppPalette
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.net.URI

/** Field state for the settings form (seeded from Settings, autosaved). */
internal class SettingsFormState(initial: Settings, initialMemory: String) {
    var provider by mutableStateOf(initial.provider)
    var baseUrl by mutableStateOf(initial.baseUrl)
    var apiKey by mutableStateOf(initial.apiKey)
    var classifierModel by mutableStateOf(initial.classifierModelOverride)
    var maxSteps by mutableStateOf(initial.maxSteps.toString())
    var systemPrompt by mutableStateOf(initial.systemPrompt)
    var stream by mutableStateOf(initial.stream)
    var allowWrites by mutableStateOf(initial.allowWrites)
    var confirmDestructive by mutableStateOf(initial.confirmDestructive)
    var permissionMode by mutableStateOf(initial.permissionMode)
    var returnToChatMode by mutableStateOf(initial.returnToChatMode)
    var showUsage by mutableStateOf(initial.showToolDetails)
    var memory by mutableStateOf(initialMemory)
    var memoryDirty by mutableStateOf(false)
    var revealKey by mutableStateOf(false)
    var testing by mutableStateOf(false)
    var loopRunning by mutableStateOf(false)
    var loopResult by mutableStateOf("")
    var page by mutableIntStateOf(0)
    var pendingGrant by mutableStateOf<PermKind?>(null)
    var googleConnecting by mutableStateOf(false)
    var googleExpanded by mutableStateOf(false)
    val mcpBusy = mutableStateListOf<String>()
    var saveJob: Job? = null
}

internal fun seedForm(form: SettingsFormState, s: Settings) {
    form.baseUrl = s.baseUrl
    form.apiKey = s.apiKey
    form.classifierModel = s.classifierModelOverride
    form.maxSteps = s.maxSteps.toString()
    form.systemPrompt = s.systemPrompt
    form.provider = s.provider
    form.stream = s.stream
    form.allowWrites = s.allowWrites
    form.confirmDestructive = s.confirmDestructive
    form.permissionMode = s.permissionMode
    form.returnToChatMode = s.returnToChatMode
    form.showUsage = s.showToolDetails
}

internal fun collectFormSettings(base: Settings, form: SettingsFormState): Settings {
    val maxSteps = form.maxSteps.trim().toIntOrNull()
    val keys = base.keys.toMutableMap()
    if (form.apiKey.trim().isEmpty()) {
        keys.remove(form.provider)
    } else {
        keys[form.provider] = form.apiKey.trim()
    }
    return base.copyWith(
        provider = form.provider,
        keys = keys,
        baseUrl = form.baseUrl.trim().ifEmpty { Settings.defaultBaseUrl },
        apiKey = form.apiKey.trim(),
        clearTemperature = true,
        clearMaxTokens = true,
        maxSteps = (maxSteps ?: base.maxSteps).coerceIn(0, 80),
        stream = form.stream,
        allowWrites = form.allowWrites,
        confirmDestructive = form.confirmDestructive,
        permissionMode = form.permissionMode,
        returnToChatMode = form.returnToChatMode,
        classifierModel = form.classifierModel.trim(),
        showToolDetails = form.showUsage,
        systemPrompt = form.systemPrompt.trim(),
        fallbackModels = emptyList(),
    )
}

/** https anywhere; http only on loopback/LAN (bearer tokens travel in-band). */
internal fun mcpEndpointOk(raw: String): Boolean {
    val uri = try {
        URI(raw)
    } catch (_: Exception) {
        return false
    }
    val host = uri.host ?: return false
    if (host.isEmpty()) return false
    if (uri.scheme == "https") return true
    if (uri.scheme != "http") return false
    return host == "localhost" ||
        host == "127.0.0.1" ||
        host == "::1" ||
        host == "[::1]" ||
        host.startsWith("192.168.") ||
        host.startsWith("10.") ||
        Regex("^172\\.(1[6-9]|2\\d|3[01])\\.").containsMatchIn(host)
}

/** OAuth scopes for a Google MCP endpoint not added from a preset. */
internal fun scopesForEndpoint(endpoint: String): List<String> {
    for (preset in baselineMcpServers) {
        if (preset.endpoint == endpoint) return preset.scopes
    }
    return when {
        endpoint.contains("gmail") -> listOf("https://www.googleapis.com/auth/gmail.modify")
        endpoint.contains("drive") -> listOf("https://www.googleapis.com/auth/drive")
        endpoint.contains("docs") -> listOf("https://www.googleapis.com/auth/documents")
        endpoint.contains("sheets") -> listOf("https://www.googleapis.com/auth/spreadsheets")
        endpoint.contains("slides") -> listOf("https://www.googleapis.com/auth/presentations")
        endpoint.contains("chat") -> listOf(
            "https://www.googleapis.com/auth/chat.spaces.readonly",
            "https://www.googleapis.com/auth/chat.messages.create",
        )
        endpoint.contains("tasks") -> listOf("https://www.googleapis.com/auth/tasks")
        else -> listOf("https://www.googleapis.com/auth/calendar")
    }
}

internal fun canonicalBaselineEndpoint(endpoint: String): String =
    if (endpoint.endsWith("/mcp/v1self")) {
        endpoint.substring(0, endpoint.length - 6) + "v1"
    } else {
        endpoint
    }

internal fun isBaselineGoogle(server: McpServerConfig): Boolean {
    val ep = canonicalBaselineEndpoint(server.endpoint)
    return baselineMcpServers.any { it.endpoint == ep }
}

private class McpDialogState(val existing: McpServerConfig?) {
    var name by mutableStateOf(existing?.name ?: "")
    var endpoint by mutableStateOf(existing?.endpoint ?: "")
    var token by mutableStateOf(existing?.token ?: "")
    var clientId by mutableStateOf(
        when {
            !existing?.clientId.isNullOrEmpty() -> existing!!.clientId
            existing?.isGoogle == true -> kDefaultGoogleOAuthClientId
            else -> ""
        },
    )
    var clientSecret by mutableStateOf(
        when {
            !existing?.clientSecret.isNullOrEmpty() -> existing!!.clientSecret
            existing?.isGoogle == true -> kDefaultGoogleOAuthClientSecret
            else -> ""
        },
    )
    var error by mutableStateOf("")
}

private class ClientIdDialogState(
    val serverName: String,
    initialId: String,
    initialSecret: String,
) {
    var id by mutableStateOf(initialId)
    var secret by mutableStateOf(initialSecret)
    var error by mutableStateOf("")
    val result = CompletableDeferred<Pair<String, String>?>()
}

private fun jsonText(el: JsonElement?): String = when (el) {
    null -> ""
    is JsonPrimitive -> el.content
    else -> el.toString()
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalComposeUiApi::class)
@Composable
fun SettingsScreen(
    appState: AppState,
    modifier: Modifier = Modifier,
    active: Boolean = true,
    onBack: () -> Unit = {},
    onOpenUsage: () -> Unit = {},
) = ProvideAppNotice {
    val settings by appState.settings.collectAsState()
    val memoryState by appState.memory.collectAsState()
    val runtimeOverrides by appState.runtimeOverrides.collectAsState()
    val capabilities by appState.capabilities.collectAsState()
    val device by appState.device.collectAsState()
    val mcpServers by appState.mcpServers.collectAsState()
    val allFiles by appState.allFiles.collectAsState()
    val screenControl by appState.screenControl.collectAsState()
    val mediaAccess by appState.mediaAccess.collectAsState()
    val calendarAccess by appState.calendarAccess.collectAsState()
    val notificationsAllowed by appState.notificationsAllowed.collectAsState()

    val form = remember { SettingsFormState(appState.settings.value, appState.memory.value) }
    val scope = rememberCoroutineScope()
    val bridge = LocalUiBridge.current
    val focusManager = LocalFocusManager.current
    val notices = LocalAppNotice.current!!
    val lifecycleOwner = LocalLifecycleOwner.current

    var classifierPicker by remember { mutableStateOf(false) }
    var mcpDialog by remember { mutableStateOf<McpDialogState?>(null) }
    var clientIdDialog by remember { mutableStateOf<ClientIdDialogState?>(null) }
    var restoreConfirm by remember { mutableStateOf(false) }
    var explainKind by remember { mutableStateOf<PermKind?>(null) }
    var showTermux by remember { mutableStateOf(false) }
    var showShizuku by remember { mutableStateOf(false) }

    // Shown: read the real state rather than trusting the boot snapshot.
    LaunchedEffect(Unit) { appState.refreshPermissions() }
    var wasCovered by remember { mutableStateOf(false) }
    LaunchedEffect(active) {
        if (!active) {
            wasCovered = true
        } else if (wasCovered) {
            wasCovered = false
            // Returning from a route pushed over Settings (Usage) re-reads the
            // permission rows, as Dart did when the pushed route popped.
            appState.refreshPermissions()
        }
    }
    LaunchedEffect(memoryState) {
        if (!form.memoryDirty && form.memory != memoryState) form.memory = memoryState
    }
    DisposableEffect(Unit) {
        onDispose {
            form.saveJob?.cancel()
            appState.permDialogHook = null
            appState.permStateHook = null
        }
    }

    fun notice(text: String, tone: AppNoticeTone = AppNoticeTone.INFO) {
        notices.show(text, tone = tone)
    }

    fun persistNow() {
        form.saveJob?.cancel()
        form.saveJob = null
        val next = collectFormSettings(appState.settings.value, form)
        appState.updateSettingsAsync(next)
    }

    fun scheduleAutosave() {
        form.saveJob?.cancel()
        form.saveJob = scope.launch {
            delay(600)
            form.saveJob = null
            val next = collectFormSettings(appState.settings.value, form)
            appState.updateSettings(next)
        }
    }

    fun flushAutosave() {
        val job = form.saveJob
        if (job != null && job.isActive) {
            job.cancel()
            form.saveJob = null
        }
        if (job != null) persistNow()
    }

    fun cancelAutosave() {
        form.saveJob?.cancel()
        form.saveJob = null
    }

    // ---- permission grant loop ---------------------------------------------

    fun disarmWatchers() {
        appState.permDialogHook = null
        appState.permStateHook = null
    }

    suspend fun finishGranted(kind: PermKind) {
        if (form.pendingGrant != kind) return
        form.pendingGrant = null
        disarmWatchers()
        appState.refresh()
        notice("${kind.label} granted", tone = AppNoticeTone.SUCCESS)
    }

    suspend fun finishStillMissing(kind: PermKind) {
        if (form.pendingGrant != kind) return
        form.pendingGrant = null
        disarmWatchers()
        appState.refresh()
        explainKind = kind
    }

    suspend fun resolveDialogAnswer(kind: PermKind, pushGranted: Boolean) {
        if (form.pendingGrant != kind) return
        val nowGranted = appState.readGranted(kind)
        if (form.pendingGrant != kind) return
        when (verdictOnDialogAnswer(pushGranted = pushGranted, nowGranted = nowGranted)) {
            ReturnVerdict.NONE -> {}
            ReturnVerdict.GRANTED -> finishGranted(kind)
            ReturnVerdict.STILL_MISSING -> finishStillMissing(kind)
        }
    }

    suspend fun resolveStatePush(kind: PermKind) {
        if (form.pendingGrant != kind) return
        val nowGranted = appState.readGranted(kind)
        if (form.pendingGrant != kind) return
        if (nowGranted) finishGranted(kind)
    }

    suspend fun resolveReturn() {
        val pending = form.pendingGrant
        val granted = if (pending == null) false else appState.readGranted(pending)
        when (verdictOnReturn(pending = pending, nowGranted = granted)) {
            ReturnVerdict.NONE -> {}
            ReturnVerdict.GRANTED -> finishGranted(pending!!)
            ReturnVerdict.STILL_MISSING -> finishStillMissing(pending!!)
        }
    }

    fun armDialogAnswer(kind: PermKind) {
        appState.permDialogHook = { pushGranted ->
            if (form.pendingGrant == kind) {
                scope.launch { resolveDialogAnswer(kind, pushGranted) }
            }
        }
    }

    fun armStateWatcher(kind: PermKind) {
        appState.permStateHook = {
            if (form.pendingGrant == kind) {
                scope.launch { resolveStatePush(kind) }
            }
        }
    }

    suspend fun openSystem(kind: PermKind) {
        form.pendingGrant = kind
        armStateWatcher(kind)
        when (kind) {
            PermKind.ALL_FILES -> bridge.requestAllFilesSuspend()
            PermKind.SCREEN_CONTROL -> bridge.openAccessibilitySettings()
            PermKind.MEDIA -> {
                armDialogAnswer(kind)
                bridge.requestMedia()
            }
            PermKind.NOTIFICATIONS -> {
                armDialogAnswer(kind)
                bridge.requestNotifications()
            }
            PermKind.CALENDAR -> {
                armDialogAnswer(kind)
                bridge.requestCalendar()
            }
        }
    }

    fun grant(kind: PermKind) {
        scope.launch {
            try {
                val result = attemptGrant(
                    readGranted = { appState.readGranted(kind) },
                    openSystem = { openSystem(kind) },
                )
                when (result.outcome) {
                    GrantOutcome.ALREADY_GRANTED -> {
                        appState.refresh()
                        notice("${kind.label} is already granted")
                    }
                    GrantOutcome.SYSTEM_OPENED -> {}
                }
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                notice("Grant failed: ${e.message ?: e}", tone = AppNoticeTone.ERROR)
            }
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                scope.launch { resolveReturn() }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // ---- MCP / Google -------------------------------------------------------

    suspend fun storeMcp(next: McpServerConfig) {
        val current = appState.mcpServers.value
        val exists = current.any { it.id == next.id }
        val list = current.map { if (it.id == next.id) next else it } +
            if (!exists) listOf(next) else emptyList()
        appState.saveMcpServers(list)
    }

    suspend fun mcpConnect(server: McpServerConfig, silent: Boolean = false): Boolean {
        if (form.mcpBusy.contains(server.id)) return false
        form.mcpBusy.add(server.id)
        try {
            val tools = appState.discoverMcpTools(server)
            // Re-read: discover() may have refreshed tokens (persisted by the
            // source) — writing back the stale snapshot would revert them.
            appState.loadMcpServers()
            val fresh = appState.mcpServers.value.firstOrNull { it.id == server.id } ?: server
            storeMcp(fresh.copy(tools = tools, lastError = ""))
            if (!silent) {
                notice("${server.name} connected · ${tools.size} tools", tone = AppNoticeTone.SUCCESS)
            }
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            val message = if (e is McpException) (e.message ?: "") else (e.message ?: e.toString())
            val fresh = appState.mcpServers.value.firstOrNull { it.id == server.id } ?: server
            storeMcp(fresh.copy(lastError = message))
            if (!silent) notice("${server.name}: $message", tone = AppNoticeTone.ERROR)
            return false
        } finally {
            form.mcpBusy.remove(server.id)
        }
    }

    suspend fun askClientId(
        serverName: String,
        initialId: String,
        initialSecret: String,
    ): Pair<String, String>? {
        val state = ClientIdDialogState(serverName, initialId, initialSecret)
        clientIdDialog = state
        return state.result.await()
    }

    suspend fun mcpSignInFlow(server: McpServerConfig) {
        var cfg = server
        if (cfg.clientId.isEmpty() ||
            (cfg.clientId != kDefaultGoogleOAuthClientId && cfg.clientSecret.isEmpty())
        ) {
            var id = cfg.clientId.ifEmpty { kDefaultGoogleOAuthClientId }
            var secret = if (id == kDefaultGoogleOAuthClientId) {
                ""
            } else {
                cfg.clientSecret.ifEmpty { kDefaultGoogleOAuthClientSecret }
            }
            if (id.isEmpty() || (id != kDefaultGoogleOAuthClientId && secret.isEmpty())) {
                val creds = askClientId(cfg.name, id, secret) ?: return
                id = creds.first
                secret = if (id == kDefaultGoogleOAuthClientId) "" else creds.second
            }
            if (id.isEmpty() || (id != kDefaultGoogleOAuthClientId && secret.isEmpty())) return
            cfg = cfg.copy(clientId = id, clientSecret = secret)
            storeMcp(cfg)
        }
        if (form.mcpBusy.contains(cfg.id)) return
        form.mcpBusy.add(cfg.id)
        var signedIn = false
        try {
            val tokens = appState.mcpOAuthSignIn(
                clientId = cfg.clientId,
                clientSecret = if (cfg.clientId == kDefaultGoogleOAuthClientId) "" else cfg.clientSecret,
                scopes = cfg.scopes.ifEmpty { scopesForEndpoint(cfg.endpoint) },
                androidRedirect = cfg.clientId == kDefaultGoogleOAuthClientId,
            )
            cfg = cfg.copy(
                token = tokens.accessToken,
                refreshToken = tokens.refreshToken.ifEmpty { cfg.refreshToken },
                accessExpiryMs = tokens.expiryMs,
                lastError = "",
            )
            storeMcp(cfg)
            signedIn = true
            notice("${cfg.name} signed in", tone = AppNoticeTone.SUCCESS)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            val message = if (e is McpException) (e.message ?: "") else (e.message ?: e.toString())
            notice("${cfg.name}: $message", tone = AppNoticeTone.ERROR)
        } finally {
            form.mcpBusy.remove(cfg.id)
        }
        if (!signedIn) return
        mcpConnect(cfg)
    }

    fun connectGoogle(force: Boolean = false) {
        if (form.googleConnecting) return
        scope.launch {
            form.googleConnecting = true
            try {
                val endpoints = baselineMcpServers.map { it.endpoint }.toSet()
                val scopes = baselineScopesFor(endpoints)
                val donor = if (force) null else reusableGoogleConfig(appState.mcpServers.value, scopes)
                var clientId = donor?.clientId ?: ""
                var clientSecret = donor?.clientSecret ?: ""
                var refreshToken = donor?.refreshToken ?: ""
                var accessToken = donor?.token ?: ""
                var accessExpiryMs = donor?.accessExpiryMs ?: 0L
                var effectiveEndpoints = endpoints
                if (donor == null) {
                    for (s in appState.mcpServers.value) {
                        if (s.isGoogle && s.clientId.isNotEmpty()) {
                            clientId = s.clientId
                            clientSecret = s.clientSecret
                            break
                        }
                    }
                    if (clientId.isEmpty()) clientId = kDefaultGoogleOAuthClientId
                    // Bundled Android client is secretless; manual Desktop
                    // clients must supply their secret.
                    var androidRedirect = clientId == kDefaultGoogleOAuthClientId
                    if (androidRedirect) {
                        clientSecret = ""
                    } else if (clientSecret.isEmpty()) {
                        clientSecret = kDefaultGoogleOAuthClientSecret
                    }
                    if (clientId.isEmpty() || (!androidRedirect && clientSecret.isEmpty())) {
                        val creds = askClientId("Google", clientId, clientSecret) ?: return@launch
                        clientId = creds.first
                        androidRedirect = clientId == kDefaultGoogleOAuthClientId
                        clientSecret = if (androidRedirect) "" else creds.second
                    }
                    if (clientId.isEmpty() ||
                        (!androidRedirect && clientSecret.isEmpty())
                    ) {
                        return@launch
                    }
                    try {
                        val tokens = appState.mcpOAuthSignIn(
                            clientId = clientId,
                            clientSecret = clientSecret,
                            scopes = scopes,
                            androidRedirect = androidRedirect,
                        )
                        accessToken = tokens.accessToken
                        accessExpiryMs = tokens.expiryMs
                        if (tokens.refreshToken.isNotEmpty()) refreshToken = tokens.refreshToken
                        if (tokens.scopes.isNotEmpty()) {
                            val granted = tokens.scopes.toSet()
                            effectiveEndpoints = baselineMcpServers
                                .filter { granted.containsAll(it.scopes) }
                                .map { it.endpoint }
                                .toSet()
                            if (effectiveEndpoints.isEmpty()) {
                                notice(
                                    "Google granted no usable access — nothing connected",
                                    tone = AppNoticeTone.ERROR,
                                )
                                return@launch
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        val message = if (e is McpException) (e.message ?: "") else (e.message ?: e.toString())
                        notice("Google sign-in failed: $message", tone = AppNoticeTone.ERROR)
                        return@launch
                    }
                }
                appState.saveMcpServers(
                    applyGoogleConnection(
                        appState.mcpServers.value,
                        effectiveEndpoints,
                        token = accessToken,
                        refreshToken = refreshToken,
                        clientId = clientId,
                        clientSecret = clientSecret,
                        accessExpiryMs = accessExpiryMs,
                    ),
                )
                var failures = 0
                for (preset in baselineMcpServers) {
                    if (preset.endpoint !in effectiveEndpoints) continue
                    val cfg = appState.mcpServers.value.firstOrNull { it.endpoint == preset.endpoint }
                        ?: continue
                    if (!mcpConnect(cfg, silent = true)) failures++
                }
                val toolTotal = appState.mcpServers.value
                    .filter { it.endpoint in effectiveEndpoints }
                    .sumOf { it.tools.size }
                notice(
                    if (failures == 0) {
                        "Google connected · ${effectiveEndpoints.size} services, $toolTotal tools"
                    } else {
                        "Google connected with errors · $failures service(s) failed — see list"
                    },
                    tone = if (failures == 0) AppNoticeTone.SUCCESS else AppNoticeTone.ERROR,
                )
            } finally {
                form.googleConnecting = false
            }
        }
    }

    fun removeMcp(server: McpServerConfig) {
        scope.launch {
            appState.saveMcpServers(appState.mcpServers.value.filter { it.id != server.id })
            notice("${server.name} removed")
        }
    }

    // ---- provider / model / test / loop ------------------------------------

    fun selectProvider(preset: ProviderPreset) {
        if (preset.id == form.provider) return
        cancelAutosave()
        // Keep any key typed for the provider being left inside a single atomic
        // Settings write so concurrent encrypted saves cannot land out of order.
        val keys = appState.settings.value.keys.toMutableMap()
        val leavingKey = form.apiKey.trim()
        if (leavingKey.isEmpty()) {
            keys.remove(form.provider)
        } else {
            keys[form.provider] = leavingKey
        }
        form.provider = preset.id
        if (preset.baseUrl.isNotEmpty()) form.baseUrl = preset.baseUrl
        form.apiKey = keys[preset.id] ?: ""
        form.classifierModel = ""
        val next = collectFormSettings(appState.settings.value, form)
            .copyWith(keys = keys, model = preset.model)
        appState.updateSettingsAsync(next)
    }

    fun testConnection() {
        if (form.testing) return
        form.testing = true
        val snapshot = collectFormSettings(appState.settings.value, form)
        scope.launch {
            try {
                val models = LlmClient(snapshot).modelsDetailed(cacheResponses = false)
                val contains = models.any { it.id == snapshot.model }
                val copy = if (models.isEmpty()) {
                    "Reached the provider but it listed no models."
                } else {
                    "Connected. ${models.size} models available" +
                        (if (contains) ", including ${modelDisplayName(models, snapshot.model)}" else "") +
                        "."
                }
                notice(
                    copy,
                    tone = if (models.isEmpty()) AppNoticeTone.INFO else AppNoticeTone.SUCCESS,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                notice(e.toString(), tone = AppNoticeTone.ERROR)
            } finally {
                form.testing = false
            }
        }
    }

    fun measureScreenLoop() {
        form.loopRunning = true
        form.loopResult = ""
        scope.launch {
            val started = System.currentTimeMillis()
            try {
                val steps = """[{"op":"find","text":"a","optional":true},""" +
                    """{"op":"swipe","x1":540,"y1":1500,"x2":540,"y2":800,"durationMs":220,"optional":true},""" +
                    """{"op":"sleep","ms":250},{"op":"find","text":"a","optional":true}]"""
                val raw = bridge.runSteps(steps)
                val parsed = Json.parseToJsonElement(raw) as JsonObject
                val roundTrip = System.currentTimeMillis() - started
                form.loopResult = "${jsonText(parsed["steps"])} steps · " +
                    "${jsonText(parsed["totalMs"])} ms in the bridge · " +
                    "$roundTrip ms round trip"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                form.loopResult = "Failed: ${e.message ?: e}"
            } finally {
                form.loopRunning = false
            }
        }
    }

    fun openClassifierPicker() {
        focusManager.clearFocus()
        // Flush any pending Base URL / API key edit so AppState invalidates the
        // cached catalog and the sheet loads from what is currently on screen.
        flushAutosave()
        classifierPicker = true
    }

    fun restoreDefaults() {
        scope.launch {
            cancelAutosave()
            val defaults = Settings().copyWith(
                keys = appState.settings.value.keys,
                fallbackModels = emptyList(),
            )
            appState.updateSettingsAsync(defaults)
            seedForm(form, defaults)
            notice("Settings restored to defaults")
        }
    }

    fun openCategory(page: Int) {
        form.page = page
        // The access page owes a fresh read: grants may have landed elsewhere.
        if (page == 3) scope.launch { appState.refreshPermissions() }
    }

    fun topBack() {
        flushAutosave()
        if (form.page == 0) {
            onBack()
        } else {
            form.page = 0
        }
    }

    val anyOverlay = classifierPicker || mcpDialog != null || clientIdDialog != null ||
        restoreConfirm || explainKind != null || showTermux || showShizuku

    BackHandler(enabled = active && (anyOverlay || form.page != 0)) {
        when {
            classifierPicker -> classifierPicker = false
            clientIdDialog != null -> {
                val st = clientIdDialog
                clientIdDialog = null
                st?.result?.complete(null)
            }
            mcpDialog != null -> mcpDialog = null
            restoreConfirm -> restoreConfirm = false
            explainKind != null -> explainKind = null
            showTermux -> showTermux = false
            showShizuku -> showShizuku = false
            else -> {
                flushAutosave()
                form.page = 0
            }
        }
    }

    val grantedCount = listOf(
        allFiles,
        screenControl,
        mediaAccess,
        calendarAccess,
        notificationsAllowed,
    ).count { it }
    val mcpOn = mcpServers.count { it.enabled }

    Box(
        modifier = modifier
            .fillMaxSize()
            .testTag("settings_screen")
            .semantics { testTagsAsResourceId = true },
    ) {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = AppPalette.ink,
            topBar = {
                SettingsTopBar(
                    title = if (form.page == 0) "Settings" else categoryTitle(form.page),
                    onBack = { topBack() },
                )
            },
        ) { padding ->
            key(form.page) {
                Column(
                    modifier = Modifier
                        .padding(padding)
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(start = 14.dp, top = 8.dp, end = 14.dp, bottom = 32.dp),
                ) {
                    when (form.page) {
                        0 -> {
                            CategoryTile(
                                icon = AppIcons.Sparkles,
                                title = "Model",
                                subtitle = "Provider, API key and classifier model",
                                color = Color(0xFFF59E0B),
                                tag = "category_model",
                                onTap = { openCategory(1) },
                            )
                            CategoryTile(
                                icon = AppIcons.Tune,
                                title = "Behaviour",
                                subtitle = "Responses, writes, permission mode, prompt and memory",
                                color = Color(0xFF2DD4BF),
                                tag = "category_behaviour",
                                onTap = { openCategory(2) },
                            )
                            CategoryTile(
                                icon = AppIcons.Shield,
                                title = "Phone access",
                                subtitle = "Permissions and on-device tools",
                                color = Color(0xFF4ADE80),
                                status = "$grantedCount/5 granted",
                                tag = "category_phone_access",
                                onTap = { openCategory(3) },
                            )
                            CategoryTile(
                                icon = AppIcons.Hub,
                                title = "Connections",
                                subtitle = "MCP servers",
                                color = Color(0xFFA78BFA),
                                status = if (mcpServers.isEmpty()) "none" else "$mcpOn on",
                                tag = "category_connections",
                                onTap = { openCategory(4) },
                            )
                            CategoryTile(
                                icon = AppIcons.Info,
                                title = "About",
                                subtitle = "Diagnostics and build info",
                                color = Color(0xFF60A5FA),
                                tag = "category_about",
                                onTap = { openCategory(5) },
                            )
                        }

                        1 -> {
                            SectionCard(
                                title = "Provider",
                                trailing = {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        TextAction(
                                            text = "Usage",
                                            color = AppPalette.accent,
                                            tag = "settings_usage_button",
                                            onClick = {
                                                flushAutosave()
                                                onOpenUsage()
                                            },
                                        )
                                        Spacer(Modifier.width(14.dp))
                                        if (form.testing) {
                                            AppSpinner(
                                                size = 14.dp,
                                                strokeWidth = 1.4.dp,
                                                modifier = Modifier.testTag("settings_test_spinner"),
                                            )
                                        } else {
                                            TextAction(
                                                text = "Test",
                                                color = AppPalette.accent,
                                                tag = "settings_test_button",
                                                onClick = { testConnection() },
                                            )
                                        }
                                    }
                                },
                            ) {
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    for (preset in ProviderPreset.all) {
                                        ProviderChip(
                                            label = preset.label,
                                            selected = form.provider == preset.id,
                                            tag = "provider_${preset.id}",
                                            onClick = { selectProvider(preset) },
                                        )
                                    }
                                }
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    text = ProviderPreset.byId(form.provider).hint,
                                    style = TextStyle(fontSize = 11.5.sp, color = AppPalette.dim),
                                )
                                Spacer(Modifier.height(10.dp))
                                SettingsField(
                                    value = form.baseUrl,
                                    onValueChange = {
                                        form.baseUrl = it
                                        scheduleAutosave()
                                    },
                                    label = "Base URL",
                                    hint = "https://opencode.ai/inference/go/openai/v1",
                                    tag = "settings_base_url",
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                                )
                                Spacer(Modifier.height(10.dp))
                                val usingBuiltInKey =
                                    form.apiKey.trim().isEmpty() && settings.effectiveApiKey.isNotEmpty()
                                SettingsField(
                                    value = form.apiKey,
                                    onValueChange = {
                                        form.apiKey = it
                                        scheduleAutosave()
                                    },
                                    label = if (usingBuiltInKey) {
                                        "API key (from build)"
                                    } else {
                                        "API key"
                                    },
                                    hint = if (usingBuiltInKey) {
                                        "Building with the build-time key"
                                    } else {
                                        "sk-…"
                                    },
                                    tag = "settings_api_key",
                                    obscure = !form.revealKey,
                                    trailingIcon = {
                                        IconAction(
                                            icon = if (form.revealKey) {
                                                AppIcons.VisibilityOff
                                            } else {
                                                AppIcons.Visibility
                                            },
                                            tooltip = if (form.revealKey) "Hide API key" else "Show API key",
                                            onClick = { form.revealKey = !form.revealKey },
                                            size = 18.dp,
                                        )
                                    },
                                )
                                if (form.provider == "opencode") {
                                    Spacer(Modifier.height(10.dp))
                                    Text(
                                        text = "The picker lists whatever the provider reports at /models. " +
                                            "OpenCode Console free models (…-free, big-pickle) only run " +
                                            "inside OpenCode itself: a third-party app gets 429, so they " +
                                            "are not offered here. Go models are the ones that work.",
                                        style = TextStyle(
                                            fontSize = 11.5.sp,
                                            color = AppPalette.dim,
                                            lineHeight = (11.5 * 1.45f).sp,
                                        ),
                                    )
                                }
                                Spacer(Modifier.height(10.dp))
                                val hasOverride = form.classifierModel.trim().isNotEmpty()
                                SettingsField(
                                    value = form.classifierModel,
                                    onValueChange = {
                                        form.classifierModel = it
                                        scheduleAutosave()
                                    },
                                    label = "Classifier model",
                                    hint = "Same as chat model",
                                    tag = "settings_classifier_model",
                                    trailingIcon = {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            if (hasOverride) {
                                                IconAction(
                                                    icon = AppIcons.Close,
                                                    tooltip = "Use chat model",
                                                    onClick = {
                                                        form.classifierModel = ""
                                                        persistNow()
                                                    },
                                                    size = 17.dp,
                                                    modifier = Modifier.testTag("classifier_clear_button"),
                                                )
                                            }
                                            IconAction(
                                                icon = AppIcons.ListAlt,
                                                tooltip = "Pick classifier model from provider",
                                                onClick = { openClassifierPicker() },
                                                size = 18.dp,
                                                modifier = Modifier.testTag("classifier_pick_button"),
                                            )
                                        }
                                    },
                                    supporting = if (hasOverride) {
                                        "Used by Auto mode"
                                    } else {
                                        "Auto mode · uses chat model when empty"
                                    },
                                    supportingTag = "settings_classifier_helper",
                                )
                            }
                        }

                        2 -> {
                            SectionCard(title = "Behaviour") {
                                SwitchRow(
                                    title = "Stream responses",
                                    subtitle = "Show words as they arrive",
                                    checked = form.stream,
                                    tag = "settings_switch_stream",
                                    onCheckedChange = { v ->
                                        form.stream = v
                                        persistNow()
                                    },
                                )
                                SwitchRow(
                                    title = "Allow writes",
                                    subtitle = "Create, edit and delete files",
                                    checked = form.allowWrites,
                                    tag = "settings_switch_allow_writes",
                                    onCheckedChange = { v ->
                                        form.allowWrites = v
                                        persistNow()
                                    },
                                )
                                SwitchRow(
                                    title = "Confirm destructive actions",
                                    subtitle = "Ask before delete or overwrite (off = act without asking)",
                                    checked = form.confirmDestructive,
                                    tag = "settings_switch_confirm_destructive",
                                    onCheckedChange = { v ->
                                        form.confirmDestructive = v
                                        persistNow()
                                    },
                                )
                                Spacer(Modifier.height(4.dp))
                                SettingChoiceGroup(
                                    title = "Permission mode",
                                    options = PermissionMode.entries,
                                    selected = form.permissionMode,
                                    tagPrefix = "mode_chip",
                                    onSelect = { mode ->
                                        form.permissionMode = mode
                                        val next = appState.settings.value.copyWith(permissionMode = mode)
                                        appState.updateSettingsAsync(next)
                                    },
                                )
                                Spacer(Modifier.height(10.dp))
                                SettingChoiceGroup(
                                    title = "Return to chat",
                                    options = ReturnToChatMode.entries,
                                    selected = form.returnToChatMode,
                                    tagPrefix = "return_chip",
                                    detailTag = "settings_return_to_chat_detail",
                                    onSelect = { mode ->
                                        form.returnToChatMode = mode
                                        val next = appState.settings.value.copyWith(returnToChatMode = mode)
                                        appState.updateSettingsAsync(next)
                                    },
                                )
                                SwitchRow(
                                    title = "Show token usage",
                                    subtitle = "Under each answer",
                                    checked = form.showUsage,
                                    tag = "settings_switch_show_usage",
                                    onCheckedChange = { v ->
                                        form.showUsage = v
                                        persistNow()
                                    },
                                )
                                Spacer(Modifier.height(6.dp))
                                SettingsField(
                                    value = form.maxSteps,
                                    onValueChange = {
                                        form.maxSteps = it
                                        scheduleAutosave()
                                    },
                                    label = "Max steps per message",
                                    tag = "settings_max_steps",
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    supporting = "0 = no limit",
                                    supportingTag = "settings_max_steps_helper",
                                )
                            }
                            SectionCard(title = "System prompt") {
                                SettingsField(
                                    value = form.systemPrompt,
                                    onValueChange = {
                                        form.systemPrompt = it
                                        scheduleAutosave()
                                    },
                                    label = "",
                                    hint = "Extra instructions appended to the built-in prompt",
                                    tag = "settings_system_prompt",
                                    mono = true,
                                    minLines = 3,
                                    maxLines = 8,
                                )
                            }
                            SectionCard(
                                title = "Memory",
                                trailing = {
                                    TextAction(
                                        text = "Save",
                                        color = AppPalette.accent,
                                        tag = "settings_memory_save",
                                        onClick = {
                                            scope.launch {
                                                appState.setMemory(form.memory)
                                                form.memoryDirty = false
                                                notice("Memory saved", tone = AppNoticeTone.SUCCESS)
                                            }
                                        },
                                    )
                                },
                            ) {
                                SettingsField(
                                    value = form.memory,
                                    onValueChange = {
                                        form.memory = it
                                        form.memoryDirty = true
                                    },
                                    label = "",
                                    hint = "Facts the agent keeps about you. It can add its own with remember.",
                                    tag = "settings_memory",
                                    mono = true,
                                    minLines = 3,
                                    maxLines = 10,
                                )
                                Spacer(Modifier.height(6.dp))
                                Text(
                                    text = "${form.memory.length} of 12000 characters · loaded into every session",
                                    style = AppPalette.mono(size = 10.5f, color = AppPalette.dim),
                                    modifier = Modifier.testTag("settings_memory_counter"),
                                )
                            }
                        }

                        3 -> {
                            PermissionsStatusSection(
                                allFiles = allFiles,
                                screenControl = screenControl,
                                mediaAccess = mediaAccess,
                                calendarAccess = calendarAccess,
                                notificationsAllowed = notificationsAllowed,
                                onGrant = { kind -> grant(kind) },
                                onRefresh = { scope.launch { appState.refresh() } },
                            )
                            SectionCard(
                                title = "Tools",
                                trailing = {
                                    TextAction(
                                        text = "Refresh",
                                        color = AppPalette.accent,
                                        tag = "tools_refresh",
                                        onClick = { scope.launch { appState.refresh() } },
                                    )
                                },
                            ) {
                                val termuxReady = device["termuxReady"] == true
                                val termux = device["termux"] == true
                                val shizuku = device["shizuku"] == true
                                PermRow(
                                    label = "Termux",
                                    ok = termuxReady,
                                    actionLabel = when {
                                        termuxReady -> "ready"
                                        termux -> "set up"
                                        else -> "recommended"
                                    },
                                    onAction = { showTermux = true },
                                    modifier = Modifier.testTag("tools_row_termux"),
                                    detail = "Recommended — shell, Python, git and APK builds (run_command)",
                                )
                                PermRow(
                                    label = "Shizuku",
                                    ok = shizuku,
                                    actionLabel = if (shizuku) "detected" else "not installed",
                                    onAction = { showShizuku = true },
                                    modifier = Modifier.testTag("tools_row_shizuku"),
                                    detail = "Apps that use it get adb-shell powers without root; detected only here",
                                )
                            }
                        }

                        4 -> {
                            val googleServers = mcpServers.filter { isBaselineGoogle(it) }
                            SectionCard(
                                title = "MCP servers",
                                trailing = {
                                    TextAction(
                                        text = "Add custom",
                                        color = AppPalette.accent,
                                        tag = "mcp_add_custom",
                                        onClick = { mcpDialog = McpDialogState(null) },
                                    )
                                },
                            ) {
                                Text(
                                    text = "External tools the agent can call, from servers you connect. " +
                                        "Only add servers you trust — their tool text reaches the model.",
                                    style = TextStyle(
                                        fontSize = 12.sp,
                                        color = AppPalette.dim,
                                        lineHeight = (12 * 1.45f).sp,
                                    ),
                                )
                                Spacer(Modifier.height(10.dp))
                                if (mcpServers.isEmpty()) {
                                    Text(
                                        text = "No servers connected yet.",
                                        style = TextStyle(fontSize = 12.5.sp, color = AppPalette.dim),
                                    )
                                }
                                for (server in mcpServers) {
                                    if (!isBaselineGoogle(server)) {
                                        McpServerTile(
                                            server = server,
                                            busy = form.mcpBusy.contains(server.id),
                                            onToggle = { v ->
                                                scope.launch {
                                                    appState.saveMcpServers(
                                                        appState.mcpServers.value.map {
                                                            if (it.id == server.id) it.copy(enabled = v) else it
                                                        },
                                                    )
                                                }
                                            },
                                            onConnect = { scope.launch { mcpConnect(server) } },
                                            onSignIn = { scope.launch { mcpSignInFlow(server) } },
                                            onEdit = { mcpDialog = McpDialogState(server) },
                                            onRemove = { removeMcp(server) },
                                        )
                                    }
                                }
                                GoogleGroupTile(
                                    google = googleServers,
                                    expanded = form.googleExpanded,
                                    onToggle = { form.googleExpanded = !form.googleExpanded },
                                    busyIds = form.mcpBusy,
                                    onToggleServer = { server, v ->
                                        scope.launch {
                                            appState.saveMcpServers(
                                                appState.mcpServers.value.map {
                                                    if (it.id == server.id) it.copy(enabled = v) else it
                                                },
                                            )
                                        }
                                    },
                                    onConnect = { server -> scope.launch { mcpConnect(server) } },
                                    onSignIn = { server -> scope.launch { mcpSignInFlow(server) } },
                                    onEdit = { server -> mcpDialog = McpDialogState(server) },
                                    onRemove = { server -> removeMcp(server) },
                                )
                                Text(
                                    text = "GOOGLE",
                                    style = AppPalette.mono(
                                        size = 10.5f,
                                        color = AppPalette.dim,
                                        letterSpacing = 1.1f,
                                    ),
                                )
                                Spacer(Modifier.height(6.dp))
                                val anyBaseline = googleServers.isNotEmpty()
                                PermRow(
                                    label = "Google Workspace",
                                    ok = googleServers.any { it.refreshToken.isNotEmpty() },
                                    actionLabel = when {
                                        form.googleConnecting -> "Working…"
                                        anyBaseline -> "Reconnect"
                                        else -> "Connect"
                                    },
                                    onAction = {
                                        if (!form.googleConnecting) {
                                            connectGoogle(force = anyBaseline)
                                        }
                                    },
                                    modifier = Modifier.testTag("mcp_google_row"),
                                    detail = "One sign-in for Gmail, Calendar, Drive, Docs, " +
                                        "Sheets, Slides, Chat and Tasks. Google shows every " +
                                        "permission before you approve — untick there whatever " +
                                        "you don't want. Tokens refresh automatically.",
                                )
                                Text(
                                    text = "Custom servers take a token or API key via Add custom.",
                                    style = TextStyle(
                                        fontSize = 11.5.sp,
                                        color = AppPalette.dim,
                                        lineHeight = (11.5 * 1.45f).sp,
                                    ),
                                )
                            }
                        }

                        else -> {
                            SectionCard(title = "Screen loop") {
                                Text(
                                    text = "Screen actions run on the phone in one bridge call. " +
                                        "This measures a home + swipe + find + back sequence.",
                                    style = TextStyle(
                                        fontSize = 12.sp,
                                        color = AppPalette.dim,
                                        lineHeight = (12 * 1.4f).sp,
                                    ),
                                )
                                Spacer(Modifier.height(8.dp))
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    AccentButton(
                                        text = if (form.loopRunning) "Running…" else "Measure",
                                        enabled = !form.loopRunning,
                                        tag = "settings_measure",
                                        onClick = { measureScreenLoop() },
                                    )
                                    Spacer(Modifier.width(12.dp))
                                    Text(
                                        text = if (form.loopResult.isEmpty()) {
                                            "Not measured yet."
                                        } else {
                                            form.loopResult
                                        },
                                        style = AppPalette.mono(size = 10.5f, color = AppPalette.text),
                                        modifier = Modifier
                                            .weight(1f)
                                            .testTag("settings_loop_result"),
                                    )
                                }
                            }
                            SectionCard(title = "About") {
                                val versionName = device["versionName"] as? String
                                Text(
                                    text = "Mobile Agent" +
                                        if (!versionName.isNullOrEmpty()) " $versionName" else "",
                                    style = TextStyle(fontSize = 14.sp, color = AppPalette.text),
                                )
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    text = "Tools: " + capabilities
                                        .filter { it.value }
                                        .keys
                                        .joinToString(", "),
                                    style = AppPalette.mono(size = 11f),
                                    modifier = Modifier.testTag("settings_tools_line"),
                                )
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    text = if (runtimeOverrides.isEmpty()) {
                                        "No runtime overrides."
                                    } else {
                                        "Runtime overrides: ${runtimeOverrides.keys.joinToString(", ")}"
                                    },
                                    style = AppPalette.mono(size = 11f),
                                    modifier = Modifier.testTag("settings_overrides_line"),
                                )
                                if (runtimeOverrides.isNotEmpty()) {
                                    Box(
                                        modifier = Modifier
                                            .clickable {
                                                scope.launch {
                                                    appState.clearRuntimeOverrides()
                                                    notice("Runtime overrides cleared")
                                                }
                                            }
                                            .semantics { role = Role.Button }
                                            .padding(vertical = 6.dp)
                                            .testTag("settings_clear_overrides"),
                                    ) {
                                        Text(
                                            text = "Clear runtime overrides",
                                            style = TextStyle(fontSize = 12.sp, color = AppPalette.danger),
                                        )
                                    }
                                }
                                Box(
                                    modifier = Modifier
                                        .clickable { restoreConfirm = true }
                                        .semantics { role = Role.Button }
                                        .padding(vertical = 6.dp)
                                        .testTag("settings_restore_defaults"),
                                ) {
                                    Text(
                                        text = "Restore default settings",
                                        style = TextStyle(fontSize = 12.sp, color = AppPalette.danger),
                                    )
                                }
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    text = "Keys and chats stay on this device. Everything the model sees " +
                                        "is what you or the tools send to the provider you configured.",
                                    style = TextStyle(
                                        fontSize = 12.sp,
                                        color = AppPalette.dim,
                                        lineHeight = (12 * 1.45f).sp,
                                    ),
                                )
                            }
                        }
                    }
                }
            }
        }

        // ---- overlays (in-tree per 7b convention; back closes the top one) ----

        if (classifierPicker) {
            ModelSheetDialog(
                appState = appState,
                title = "Classifier model",
                selectedId = settings.effectiveClassifierModel,
                showEffort = false,
                onSelect = { model ->
                    form.classifierModel = model.id
                    persistNow()
                },
                onDismiss = { classifierPicker = false },
            )
        }

        val mcpState = mcpDialog
        if (mcpState != null) {
            McpDialogOverlay(
                state = mcpState,
                onDismiss = { mcpDialog = null },
                onSave = { saved ->
                    mcpDialog = null
                    scope.launch {
                        storeMcp(saved)
                        mcpConnect(saved)
                    }
                },
            )
        }

        val clientState = clientIdDialog
        if (clientState != null) {
            ClientIdDialogOverlay(
                state = clientState,
                onCancel = {
                    clientIdDialog = null
                    clientState.result.complete(null)
                },
                onContinue = { creds ->
                    clientIdDialog = null
                    clientState.result.complete(creds)
                },
            )
        }

        if (restoreConfirm) {
            DialogOverlay(
                tag = "restore_defaults_dialog",
                title = "Restore default settings?",
                onDismiss = { restoreConfirm = false },
                actions = {
                    DialogTextAction(
                        text = "Cancel",
                        color = AppPalette.dim,
                        tag = "restore_cancel",
                        onClick = { restoreConfirm = false },
                    )
                    Spacer(Modifier.width(10.dp))
                    DialogFilledAction(
                        text = "Restore defaults",
                        background = AppPalette.danger,
                        foreground = Color.White,
                        tag = "restore_confirm",
                        onClick = {
                            restoreConfirm = false
                            restoreDefaults()
                        },
                    )
                },
            ) {
                Text(
                    text = "Provider, model, behaviour, permission mode, step limits and the " +
                        "extra system prompt go back to defaults.\n\n" +
                        "Kept: your API keys, memory, MCP servers, permissions and chats.",
                    style = TextStyle(
                        fontSize = 13.sp,
                        color = AppPalette.dim,
                        lineHeight = (13 * 1.45f).sp,
                    ),
                )
            }
        }

        val explain = explainKind
        if (explain != null) {
            val copy = explainFor(explain)
            BottomSheetOverlay(
                tag = "permission_explain_sheet",
                onDismiss = { explainKind = null },
            ) {
                Column(
                    modifier = Modifier.padding(start = 18.dp, end = 18.dp, bottom = 18.dp),
                ) {
                    Text(
                        text = copy.title,
                        style = TextStyle(
                            fontSize = 16.sp,
                            fontWeight = FontWeight.W600,
                            color = AppPalette.text,
                        ),
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = copy.body,
                        style = TextStyle(
                            fontSize = 13.sp,
                            color = AppPalette.dim,
                            lineHeight = (13 * 1.45f).sp,
                        ),
                    )
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = "BY HAND",
                        style = AppPalette.mono(
                            size = 10.5f,
                            color = AppPalette.dim,
                            letterSpacing = 1.1f,
                        ),
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = copy.byHand,
                        style = TextStyle(
                            fontSize = 12.5.sp,
                            color = AppPalette.text,
                            lineHeight = (12.5 * 1.45f).sp,
                        ),
                    )
                    Spacer(Modifier.height(10.dp))
                    Text(
                        text = "FROM A COMPUTER",
                        style = AppPalette.mono(
                            size = 10.5f,
                            color = AppPalette.dim,
                            letterSpacing = 1.1f,
                        ),
                    )
                    Spacer(Modifier.height(6.dp))
                    AdbLine(command = copy.adb)
                }
            }
        }

        if (showTermux) {
            TermuxSheet(
                installed = device["termux"] == true,
                ready = device["termuxReady"] == true,
                onDismiss = { showTermux = false },
                onOpenTermux = {
                    showTermux = false
                    scope.launch {
                        try {
                            bridge.openApp("com.termux")
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            notice("Could not open Termux: ${e.message ?: e}", tone = AppNoticeTone.ERROR)
                        }
                    }
                },
            )
        }

        if (showShizuku) {
            ShizukuSheet(
                installed = device["shizuku"] == true,
                onDismiss = { showShizuku = false },
            )
        }
    }
}

// ---- page building blocks ---------------------------------------------------

@Composable
private fun SettingsTopBar(title: String, onBack: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(AppPalette.ink)
            .statusBarsPadding(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp)
                .padding(start = 4.dp, end = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconAction(
                icon = AppIcons.ArrowBack,
                tooltip = "Back",
                onClick = onBack,
                size = 20.dp,
                padding = 10.dp,
            )
            Spacer(Modifier.width(4.dp))
            Text(
                text = title,
                style = TextStyle(
                    fontSize = 17.sp,
                    fontWeight = FontWeight.W600,
                    color = AppPalette.text,
                ),
            )
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(AppPalette.line))
    }
}

private fun categoryTitle(page: Int): String = when (page) {
    1 -> "Model"
    2 -> "Behaviour"
    3 -> "Phone access"
    4 -> "Connections"
    else -> "About"
}

@Composable
private fun CategoryTile(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    subtitle: String,
    color: Color,
    tag: String,
    onTap: () -> Unit,
    status: String? = null,
) {
    val shape = RoundedCornerShape(18.dp)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 10.dp)
            .shadow(14.dp, shape, ambientColor = Color(0x33000000), spotColor = Color(0x33000000))
            .clip(shape)
            .background(AppPalette.panel)
            .border(1.dp, AppPalette.line, shape)
            .clickable(onClick = onTap)
            .semantics { role = Role.Button }
            .padding(16.dp)
            .testTag(tag),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .background(color.copy(alpha = 0.16f), RoundedCornerShape(12.dp)),
                contentAlignment = Alignment.Center,
            ) {
                AppIcon(
                    icon = icon,
                    contentDescription = null,
                    size = 20.dp,
                    tint = color,
                )
            }
            Spacer(Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = TextStyle(
                        fontSize = 15.sp,
                        fontWeight = FontWeight.W600,
                        color = AppPalette.text,
                    ),
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    style = TextStyle(
                        fontSize = 12.sp,
                        color = AppPalette.dim,
                        lineHeight = (12 * 1.35f).sp,
                    ),
                )
            }
            if (status != null) {
                Spacer(Modifier.width(10.dp))
                Text(
                    text = status,
                    style = AppPalette.mono(size = 11f),
                )
            }
            Spacer(Modifier.width(4.dp))
            AppIcon(
                icon = AppIcons.ChevronRight,
                contentDescription = null,
                size = 18.dp,
                tint = AppPalette.dim,
            )
        }
    }
}

/** Dart's settings fields disabled autocorrect/suggestions, and secret
 * fields asked for the password keyboard. */
internal fun settingsFieldKeyboardOptions(
    defaults: KeyboardOptions,
    obscure: Boolean,
): KeyboardOptions {
    val base = defaults.copy(autoCorrectEnabled = false)
    return if (obscure &&
        (base.keyboardType == KeyboardType.Text || base.keyboardType == KeyboardType.Unspecified)
    ) {
        base.copy(keyboardType = KeyboardType.Password)
    } else {
        base
    }
}

@Composable
private fun SettingsField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    tag: String,
    modifier: Modifier = Modifier,
    hint: String? = null,
    mono: Boolean = false,
    minLines: Int = 1,
    maxLines: Int = if (minLines > 1) 8 else 1,
    obscure: Boolean = false,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    trailingIcon: (@Composable () -> Unit)? = null,
    supporting: String? = null,
    supportingTag: String? = null,
) {
    Column(modifier = modifier.fillMaxWidth()) {
        val labelContent: (@Composable () -> Unit)? = if (label.isNotEmpty()) {
            { Text(text = label, style = TextStyle(fontSize = 13.sp)) }
        } else {
            null
        }
        val placeholderContent: (@Composable () -> Unit)? = hint?.let {
            { Text(text = it, style = TextStyle(fontSize = if (mono) 12.5.sp else 13.sp)) }
        }
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier.fillMaxWidth().testTag(tag),
            label = labelContent,
            placeholder = placeholderContent,
            textStyle = if (mono) {
                AppPalette.mono(size = 12.5f, color = AppPalette.text)
            } else {
                TextStyle(fontSize = 13.5.sp, color = AppPalette.text)
            },
            singleLine = minLines == 1,
            minLines = minLines,
            maxLines = maxLines,
            visualTransformation = if (obscure) {
                PasswordVisualTransformation()
            } else {
                VisualTransformation.None
            },
            keyboardOptions = settingsFieldKeyboardOptions(keyboardOptions, obscure),
            trailingIcon = trailingIcon,
            colors = OutlinedTextFieldDefaults.colors(
                focusedTextColor = AppPalette.text,
                unfocusedTextColor = AppPalette.text,
                focusedContainerColor = AppPalette.field,
                unfocusedContainerColor = AppPalette.field,
                cursorColor = AppPalette.accent,
                focusedBorderColor = AppPalette.accent,
                unfocusedBorderColor = AppPalette.line,
                focusedLabelColor = AppPalette.accent,
                unfocusedLabelColor = AppPalette.dim,
                focusedPlaceholderColor = AppPalette.dim,
                unfocusedPlaceholderColor = AppPalette.dim,
            ),
        )
        if (supporting != null) {
            Text(
                text = supporting,
                style = TextStyle(fontSize = 11.sp, color = AppPalette.dim),
                modifier = Modifier
                    .padding(start = 4.dp, top = 2.dp)
                    .then(if (supportingTag != null) Modifier.testTag(supportingTag) else Modifier),
            )
        }
    }
}

@Composable
private fun ProviderChip(
    label: String,
    selected: Boolean,
    tag: String,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (selected) AppPalette.accent else AppPalette.panelHi)
            .border(1.dp, AppPalette.line, RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .semantics { role = Role.Button }
            .padding(horizontal = 10.dp, vertical = 8.dp)
            .testTag(tag),
    ) {
        Text(
            text = label,
            style = TextStyle(
                fontSize = 12.sp,
                color = if (selected) AppPalette.onAccent else AppPalette.text,
            ),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun <T : SettingChoice> SettingChoiceGroup(
    title: String,
    options: List<T>,
    selected: T,
    tagPrefix: String,
    detailTag: String? = null,
    onSelect: (T) -> Unit,
) {
    Text(
        text = title,
        style = TextStyle(fontSize = 13.5.sp, color = AppPalette.text),
    )
    Spacer(Modifier.height(6.dp))
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        for (option in options) {
            ChoiceChip(
                label = option.label,
                selected = selected == option,
                tag = "${tagPrefix}_${option.wire}",
                onClick = { onSelect(option) },
            )
        }
    }
    Spacer(Modifier.height(6.dp))
    Text(
        text = selected.detail,
        style = TextStyle(
            fontSize = 11.5.sp,
            color = AppPalette.dim,
            lineHeight = (11.5 * 1.4f).sp,
        ),
        modifier = if (detailTag != null) Modifier.testTag(detailTag) else Modifier,
    )
}

@Composable
private fun ChoiceChip(
    label: String,
    selected: Boolean,
    tag: String,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (selected) AppPalette.accentSoft else AppPalette.panelHi)
            .border(1.dp, if (selected) AppPalette.accent else AppPalette.line, RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .semantics { role = Role.RadioButton }
            .padding(horizontal = 10.dp, vertical = 8.dp)
            .testTag(tag),
    ) {
        Text(
            text = label,
            style = TextStyle(
                fontSize = 12.sp,
                color = if (selected) AppPalette.accent else AppPalette.text,
            ),
        )
    }
}

@Composable
private fun SwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    tag: String,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(vertical = 6.dp)
            .testTag(tag),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = TextStyle(fontSize = 14.sp, color = AppPalette.text))
            Text(text = subtitle, style = TextStyle(fontSize = 11.5.sp, color = AppPalette.dim))
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.testTag("${tag}_switch"),
        )
    }
}

@Composable
private fun TextAction(
    text: String,
    color: Color,
    tag: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .semantics { role = Role.Button }
            .padding(horizontal = 4.dp, vertical = 6.dp)
            .testTag(tag),
    ) {
        Text(
            text = text,
            style = TextStyle(
                fontSize = 12.5.sp,
                color = if (enabled) color else color.copy(alpha = 0.4f),
            ),
        )
    }
}

@Composable
private fun AccentButton(
    text: String,
    onClick: () -> Unit,
    tag: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(if (enabled) AppPalette.accent else AppPalette.accent.copy(alpha = 0.4f))
            .clickable(enabled = enabled, onClick = onClick)
            .semantics { role = Role.Button }
            .padding(horizontal = 14.dp, vertical = 10.dp)
            .testTag(tag),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = TextStyle(
                fontSize = 13.sp,
                fontWeight = FontWeight.W500,
                color = AppPalette.onAccent,
            ),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun McpServerTile(
    server: McpServerConfig,
    busy: Boolean,
    onToggle: (Boolean) -> Unit,
    onConnect: () -> Unit,
    onSignIn: () -> Unit,
    onEdit: () -> Unit,
    onRemove: () -> Unit,
) {
    val connected = server.tools.isNotEmpty()
    val host = try {
        URI(server.endpoint).host?.takeIf { it.isNotEmpty() } ?: server.endpoint
    } catch (_: Exception) {
        server.endpoint
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 12.dp)
            .testTag("mcp_tile_${server.id}"),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            AppIcon(
                icon = if (connected && server.enabled) AppIcons.CheckCircle else AppIcons.RadioUnchecked,
                contentDescription = null,
                size = 16.dp,
                tint = if (connected && server.enabled) AppPalette.ok else AppPalette.dim,
            )
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(text = server.name, style = TextStyle(fontSize = 14.sp, color = AppPalette.text))
                Text(
                    text = "$host" +
                        (if (connected) " · ${server.tools.size} tools" else " · not connected") +
                        (if (server.enabled) "" else " · off"),
                    style = TextStyle(fontSize = 11.5.sp, color = AppPalette.dim),
                )
            }
            Switch(
                checked = server.enabled,
                onCheckedChange = onToggle,
                enabled = !busy,
                modifier = Modifier.testTag("mcp_enabled_${server.id}"),
            )
        }
        if (server.lastError.isNotEmpty()) {
            Text(
                text = server.lastError,
                style = AppPalette.mono(
                    size = 10.5f,
                    color = AppPalette.danger,
                    lineHeight = 1.4f,
                ),
                modifier = Modifier.padding(top = 4.dp).testTag("mcp_error_${server.id}"),
            )
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            if (server.isGoogle && server.refreshToken.isEmpty()) {
                TextAction(
                    text = if (busy) "Working…" else "Sign in",
                    color = AppPalette.accent,
                    tag = "mcp_signin_${server.id}",
                    enabled = !busy,
                    onClick = onSignIn,
                )
            }
            TextAction(
                text = when {
                    busy -> "Connecting…"
                    connected -> "Refresh tools"
                    else -> "Connect"
                },
                color = AppPalette.accent,
                tag = "mcp_connect_${server.id}",
                enabled = !busy,
                onClick = onConnect,
            )
            TextAction(
                text = "Edit",
                color = AppPalette.dim,
                tag = "mcp_edit_${server.id}",
                enabled = !busy,
                onClick = onEdit,
            )
            TextAction(
                text = "Remove",
                color = AppPalette.danger,
                tag = "mcp_remove_${server.id}",
                enabled = !busy,
                onClick = onRemove,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GoogleGroupTile(
    google: List<McpServerConfig>,
    expanded: Boolean,
    onToggle: () -> Unit,
    busyIds: List<String>,
    onToggleServer: (McpServerConfig, Boolean) -> Unit,
    onConnect: (McpServerConfig) -> Unit,
    onSignIn: (McpServerConfig) -> Unit,
    onEdit: (McpServerConfig) -> Unit,
    onRemove: (McpServerConfig) -> Unit,
) {
    if (google.isEmpty()) return
    var tools = 0
    var anyOn = false
    for (s in google) {
        tools += s.tools.size
        if (s.enabled && s.tools.isNotEmpty()) anyOn = true
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 12.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onToggle)
                .semantics { role = Role.Button }
                .padding(vertical = 8.dp)
                .testTag("mcp_google_group"),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AppIcon(
                icon = if (anyOn) AppIcons.CheckCircle else AppIcons.RadioUnchecked,
                contentDescription = null,
                size = 16.dp,
                tint = if (anyOn) AppPalette.ok else AppPalette.dim,
            )
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Google Workspace",
                    style = TextStyle(fontSize = 14.sp, color = AppPalette.text),
                )
                Text(
                    text = "${google.size} services · $tools tools",
                    style = TextStyle(fontSize = 11.5.sp, color = AppPalette.dim),
                )
            }
            AppIcon(
                icon = if (expanded) AppIcons.ExpandLess else AppIcons.ExpandMore,
                contentDescription = null,
                size = 20.dp,
                tint = AppPalette.dim,
            )
        }
        if (expanded) {
            for (s in google) {
                McpServerTile(
                    server = s,
                    busy = busyIds.contains(s.id),
                    onToggle = { v -> onToggleServer(s, v) },
                    onConnect = { onConnect(s) },
                    onSignIn = { onSignIn(s) },
                    onEdit = { onEdit(s) },
                    onRemove = { onRemove(s) },
                )
            }
        }
    }
}

// ---- overlays -----------------------------------------------------------------

@Composable
private fun DialogOverlay(
    tag: String,
    title: String,
    onDismiss: () -> Unit,
    actions: @Composable RowScope.() -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    Box(modifier = Modifier.fillMaxSize()) {
        Box(
            modifier = Modifier
                .matchParentSize()
                .background(Color.Black.copy(alpha = 0.55f))
                .clickable(onClick = onDismiss)
                .testTag("dialog_scrim"),
        )
        Column(
            modifier = Modifier
                .align(Alignment.Center)
                .padding(horizontal = 20.dp)
                .widthIn(max = 420.dp)
                .fillMaxWidth()
                .background(AppPalette.panel, RoundedCornerShape(18.dp))
                .pointerInput(Unit) { detectTapGestures { } }
                .padding(18.dp)
                .testTag(tag),
        ) {
            Text(
                text = title,
                style = TextStyle(fontSize = 16.sp, color = AppPalette.text),
            )
            Spacer(Modifier.height(12.dp))
            Column(
                modifier = Modifier
                    .heightIn(max = 480.dp)
                    .verticalScroll(rememberScrollState()),
                content = content,
            )
            Spacer(Modifier.height(12.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
                content = actions,
            )
        }
    }
}

@Composable
private fun DialogTextAction(
    text: String,
    color: Color,
    tag: String,
    onClick: () -> Unit,
) {
    TextAction(text = text, color = color, tag = tag, onClick = onClick)
}

@Composable
private fun DialogFilledAction(
    text: String,
    background: Color,
    foreground: Color,
    tag: String,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .background(background)
            .clickable(onClick = onClick)
            .semantics { role = Role.Button }
            .padding(horizontal = 14.dp, vertical = 10.dp)
            .testTag(tag),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = TextStyle(fontSize = 13.sp, fontWeight = FontWeight.W500, color = foreground),
        )
    }
}

@Composable
private fun BottomSheetOverlay(
    tag: String,
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    Box(modifier = Modifier.fillMaxSize()) {
        Box(
            modifier = Modifier
                .matchParentSize()
                .background(Color.Black.copy(alpha = 0.45f))
                .clickable(onClick = onDismiss)
                .testTag("sheet_scrim"),
        )
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .background(
                    AppPalette.panel,
                    RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
                )
                .pointerInput(Unit) { detectTapGestures { } }
                .navigationBarsPadding()
                .testTag(tag),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 10.dp, bottom = 8.dp),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier
                        .size(width = 36.dp, height = 4.dp)
                        .background(AppPalette.line, RoundedCornerShape(2.dp)),
                )
            }
            content()
        }
    }
}

@Composable
private fun McpDialogOverlay(
    state: McpDialogState,
    onDismiss: () -> Unit,
    onSave: (McpServerConfig) -> Unit,
) {
    DialogOverlay(
        tag = "mcp_dialog",
        title = if (state.existing == null) "Add MCP server" else "Edit MCP server",
        onDismiss = onDismiss,
        actions = {
            DialogTextAction(
                text = "Cancel",
                color = AppPalette.dim,
                tag = "mcp_dialog_cancel",
                onClick = onDismiss,
            )
            Spacer(Modifier.width(10.dp))
            DialogFilledAction(
                text = "Save & connect",
                background = AppPalette.accent,
                foreground = AppPalette.onAccent,
                tag = "mcp_dialog_save",
                onClick = {
                    val endpoint = state.endpoint.trim()
                    if (!mcpEndpointOk(endpoint)) {
                        state.error = "Use an https endpoint (http only for loopback/LAN)"
                    } else {
                        val host = try {
                            URI(endpoint).host ?: ""
                        } catch (_: Exception) {
                            ""
                        }
                        val name = state.name.trim().ifEmpty {
                            host.ifEmpty { "MCP server" }
                        }
                        val existing = state.existing
                        val built = if (existing == null) {
                            McpServerConfig(
                                id = "custom-${System.currentTimeMillis()}",
                                name = name,
                                endpoint = endpoint,
                                token = state.token.trim(),
                                clientId = state.clientId.trim(),
                                clientSecret = state.clientSecret.trim(),
                            )
                        } else {
                            existing.copy(
                                name = name,
                                endpoint = endpoint,
                                token = state.token.trim(),
                                clientId = state.clientId.trim().ifEmpty { existing.clientId },
                                clientSecret = state.clientSecret.trim().ifEmpty { existing.clientSecret },
                            )
                        }
                        onSave(built)
                    }
                },
            )
        },
    ) {
        if (state.error.isNotEmpty()) {
            Text(
                text = state.error,
                style = TextStyle(fontSize = 12.sp, color = AppPalette.danger),
                modifier = Modifier.padding(bottom = 8.dp).testTag("mcp_dialog_error"),
            )
        }
        SettingsField(
            value = state.name,
            onValueChange = { state.name = it },
            label = "Name",
            tag = "mcp_name",
        )
        Spacer(Modifier.height(10.dp))
        SettingsField(
            value = state.endpoint,
            onValueChange = { state.endpoint = it },
            label = "Endpoint URL",
            hint = "https://example.com/mcp",
            tag = "mcp_endpoint",
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
        )
        Spacer(Modifier.height(10.dp))
        SettingsField(
            value = state.token,
            onValueChange = { state.token = it },
            label = "Token (optional)",
            hint = "Bearer token or API key",
            tag = "mcp_token",
            obscure = true,
        )
        Spacer(Modifier.height(10.dp))
        SettingsField(
            value = state.clientId,
            onValueChange = { state.clientId = it },
            label = "OAuth Client ID (Google servers)",
            tag = "mcp_client_id",
        )
        Spacer(Modifier.height(10.dp))
        SettingsField(
            value = state.clientSecret,
            onValueChange = { state.clientSecret = it },
            label = "OAuth Client Secret (Google servers)",
            tag = "mcp_client_secret",
            obscure = true,
        )
    }
}

@Composable
private fun ClientIdDialogOverlay(
    state: ClientIdDialogState,
    onCancel: () -> Unit,
    onContinue: (Pair<String, String>) -> Unit,
) {
    DialogOverlay(
        tag = "client_id_dialog",
        title = "Sign in to ${state.serverName}",
        onDismiss = onCancel,
        actions = {
            DialogTextAction(
                text = "Cancel",
                color = AppPalette.dim,
                tag = "client_id_cancel",
                onClick = onCancel,
            )
            Spacer(Modifier.width(10.dp))
            DialogFilledAction(
                text = "Continue to sign-in",
                background = AppPalette.accent,
                foreground = AppPalette.onAccent,
                tag = "client_id_continue",
                onClick = {
                    val value = state.id.trim()
                    if (value.isEmpty()) {
                        state.error = "Paste the Client ID first"
                    } else {
                        onContinue(value to state.secret.trim())
                    }
                },
            )
        },
    ) {
        Text(
            text = "One-time setup (about 2 minutes, one page):\n" +
                "1. Open console.cloud.google.com → Personal mode onboarding.\n" +
                "2. Create or pick a project, Application type: Desktop app.\n" +
                "3. Agree to the policy — Google enables the APIs and creates the client for you.\n" +
                "4. Paste Client ID and Client Secret here, then Continue.",
            style = TextStyle(
                fontSize = 12.5.sp,
                color = AppPalette.dim,
                lineHeight = (12.5 * 1.45f).sp,
            ),
        )
        Spacer(Modifier.height(12.dp))
        if (state.error.isNotEmpty()) {
            Text(
                text = state.error,
                style = TextStyle(fontSize = 12.sp, color = AppPalette.danger),
                modifier = Modifier.padding(bottom = 8.dp).testTag("client_id_error"),
            )
        }
        SettingsField(
            value = state.id,
            onValueChange = { state.id = it },
            label = "OAuth Client ID",
            hint = "…apps.googleusercontent.com",
            tag = "client_id",
        )
        Spacer(Modifier.height(12.dp))
        SettingsField(
            value = state.secret,
            onValueChange = { state.secret = it },
            label = "OAuth Client Secret",
            hint = "GOCSPX-…",
            tag = "client_secret",
            obscure = true,
        )
    }
}

@Composable
private fun TermuxSheet(
    installed: Boolean,
    ready: Boolean,
    onDismiss: () -> Unit,
    onOpenTermux: () -> Unit,
) {
    BottomSheetOverlay(tag = "termux_sheet", onDismiss = onDismiss) {
        Column(modifier = Modifier.padding(start = 18.dp, end = 18.dp, bottom = 18.dp)) {
            Text(
                text = "Termux",
                style = TextStyle(
                    fontSize = 16.sp,
                    fontWeight = FontWeight.W600,
                    color = AppPalette.text,
                ),
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = when {
                    ready -> "Ready: the agent can run shell commands, Python and git on this phone."
                    installed -> "Installed, but Mobile Agent cannot run commands yet."
                    else -> "Not installed."
                },
                style = TextStyle(
                    fontSize = 13.sp,
                    color = AppPalette.dim,
                    lineHeight = (13 * 1.45f).sp,
                ),
            )
            if (!ready) {
                Spacer(Modifier.height(10.dp))
                Text(
                    text = "SETUP",
                    style = TextStyle(fontSize = 10.5.sp, color = AppPalette.dim, letterSpacing = 1.1.sp),
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "1. Install Termux from F-Droid and open it once.\n" +
                        "2. In Termux, allow external apps:",
                    style = TextStyle(
                        fontSize = 12.5.sp,
                        color = AppPalette.text,
                        lineHeight = (12.5 * 1.45f).sp,
                    ),
                )
                Spacer(Modifier.height(6.dp))
                AdbLine(command = "echo \"allow-external-apps=true\" >> ~/.termux/termux.properties")
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "3. The first shell command asks Android for the Run commands permission.",
                    style = TextStyle(
                        fontSize = 12.5.sp,
                        color = AppPalette.text,
                        lineHeight = (12.5 * 1.45f).sp,
                    ),
                )
            }
            if (installed) {
                Spacer(Modifier.height(12.dp))
                AccentButton(
                    text = "Open Termux",
                    tag = "termux_open_app",
                    onClick = onOpenTermux,
                )
            }
        }
    }
}

@Composable
private fun ShizukuSheet(
    installed: Boolean,
    onDismiss: () -> Unit,
) {
    BottomSheetOverlay(tag = "shizuku_sheet", onDismiss = onDismiss) {
        Column(modifier = Modifier.padding(start = 18.dp, end = 18.dp, bottom = 18.dp)) {
            Text(
                text = "Shizuku",
                style = TextStyle(
                    fontSize = 16.sp,
                    fontWeight = FontWeight.W600,
                    color = AppPalette.text,
                ),
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = if (installed) "Detected on this phone." else "Not installed.",
                style = TextStyle(
                    fontSize = 13.sp,
                    color = AppPalette.dim,
                    lineHeight = (13 * 1.45f).sp,
                ),
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = "Apps that use Shizuku get adb-shell powers without root: " +
                    "silent installs, permission grants, appop and settings " +
                    "changes for other apps.",
                style = TextStyle(
                    fontSize = 12.5.sp,
                    color = AppPalette.text,
                    lineHeight = (12.5 * 1.45f).sp,
                ),
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = "Mobile Agent only detects it here; it does not use Shizuku itself.",
                style = TextStyle(
                    fontSize = 12.5.sp,
                    color = AppPalette.dim,
                    lineHeight = (12.5 * 1.45f).sp,
                ),
            )
        }
    }
}

@Composable
private fun AdbLine(command: String) {
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    var copied by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(AppPalette.panelHi, RoundedCornerShape(10.dp))
            .border(1.dp, AppPalette.line, RoundedCornerShape(10.dp))
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = command,
            style = AppPalette.mono(size = 10.5f, color = AppPalette.text, lineHeight = 1.5f),
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(8.dp))
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .clickable {
                    clipboard.setText(AnnotatedString(command))
                    copied = true
                    scope.launch {
                        delay(2000)
                        copied = false
                    }
                }
                .semantics { role = Role.Button }
                .padding(horizontal = 8.dp, vertical = 6.dp)
                .testTag("adb_copy"),
        ) {
            Text(
                text = if (copied) "Copied" else "Copy",
                style = TextStyle(
                    fontSize = 12.sp,
                    color = if (copied) AppPalette.ok else AppPalette.accent,
                ),
            )
        }
    }
}
