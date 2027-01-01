// Kotlin - app/AppContainer.kt - application-scoped services, hooks and event wiring
package com.mobileagent.app

import android.app.Application
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import com.mobileagent.A11yService
import com.mobileagent.AgentRunService
import com.mobileagent.ConfirmReceiver
import com.mobileagent.TermuxBridge
import com.mobileagent.agent.AppState
import com.mobileagent.agent.FacadeAppStatePlatform
import com.mobileagent.agent.RunController
import com.mobileagent.mcp.McpOAuth
import com.mobileagent.mcp.McpOAuthTokens
import com.mobileagent.mcp.McpRedirectSource
import com.mobileagent.mcp.McpRepository
import com.mobileagent.mcp.McpStore
import com.mobileagent.platform.ActivityGateway
import com.mobileagent.platform.PlatformFacade
import com.mobileagent.storage.MacroStore
import com.mobileagent.storage.MemoryStore
import com.mobileagent.storage.RoutineStore
import com.mobileagent.storage.RuntimeConfigStore
import com.mobileagent.storage.SettingsStore
import com.mobileagent.storage.ThreadStore
import com.mobileagent.tools.ToolRegistry
import com.mobileagent.tools.buildTools
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Application-scoped graph. Everything that background runs need (events,
 * facade, hooks, encryptor, stores and the run controller) lives here instead
 * of on an Activity or a Flutter engine, so destroying the Activity does not
 * break a run.
 */
class AppContainer(private val app: Application) {

    val events: AppEvents = AppEvents()
    val gateway: ActivityGateway = ActivityGateway(events)
    val facade: PlatformFacade = PlatformFacade(app, events, gateway)

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    val memoryStore: MemoryStore = MemoryStore(app.filesDir)
    val macroStore: MacroStore = MacroStore(app.filesDir)
    val routineStore: RoutineStore = RoutineStore(app.filesDir)

    /** Encrypted MCP server configs (DataStore `mobile_agent_kotlin_mcp`). */
    val mcpStore: McpStore = McpStore.create(app)

    private val mcpRedirectEvents: Flow<String> = events.events
        .filterIsInstance<AppEvent.OAuthRedirect>()
        .map { it.uri }

    /** OAuth deep links: cold pending redirect via PlatformFacade, warm via AppEvents. */
    private val mcpRedirects: McpRedirectSource = object : McpRedirectSource {
        override suspend fun takePending(): String? = facade.takeOAuthRedirect()

        override val events: Flow<String>
            get() = mcpRedirectEvents
    }

    /** Production MCP source wired into the agent loop (use_mcp + dynamic mcp_*). */
    val mcpSource: McpRepository = McpRepository(
        store = mcpStore,
        oauth = McpOAuth(
            redirects = mcpRedirects,
            resumeEvents = events.resumes,
        ),
    )

    /** Application-scoped app state (Phase 6): owns catalog, permissions/MCP
     * and delegates the run lifecycle to [RunController]. */
    val appState: AppState = AppState(
        controller = RunController(
            events = events,
            facade = facade,
            threads = ThreadStore.open(app.filesDir),
            settingsStore = SettingsStore.create(app),
            runtimeConfig = RuntimeConfigStore(app.filesDir),
            memoryStore = memoryStore,
            macros = macroStore,
            routines = routineStore,
            tools = ToolRegistry(buildTools()),
            mcp = mcpSource,
            scope = appScope,
        ),
        platform = FacadeAppStatePlatform(facade),
        scope = appScope,
        mcpStore = mcpStore,
        events = events,
        mcpDiscover = { server -> mcpSource.discover(server) },
        mcpSignIn = { clientId, clientSecret, scopes, androidRedirect ->
            this.mcpSignIn(clientId, clientSecret, scopes, androidRedirect)
        },
    )

    /** Run lifecycle owner for the whole process; alias of [appState]'s controller. */
    val runController: RunController get() = appState.controller

    /** Starts the one-time boot from the process scope, so a destroyed or
     * recreated Activity can never cancel the first load mid-flight. */
    fun bootAppState() {
        appScope.launch { appState.load() }
    }

    private val stopReceiver = StopBroadcastReceiver(events)
    private var receiverRegistered = false

    fun onCreate() {
        // Activity-independent hooks: the overlay Stop button and Termux job
        // pushes keep working while no Activity exists.
        A11yService.onStopRequested = { events.onStopRequested() }
        A11yService.isAppInForeground = { events.isInForeground }
        TermuxBridge.onJobEvent = { method, args -> events.onTermuxEvent(method, args) }
        gateway.onDetach = { facade.cancelSpeech() }
        registerStopReceiver()
    }

    private fun registerStopReceiver() {
        val filter = IntentFilter(AgentRunService.ACTION_STOP).apply {
            addAction(ConfirmReceiver.ACTION_CONFIRM)
        }
        try {
            ContextCompat.registerReceiver(
                app,
                stopReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            receiverRegistered = true
        } catch (_: Throwable) {
        }
    }

    /** Handles an OAuth deep link intent from cold start or onNewIntent. */
    fun onOAuthIntent(intent: Intent?) {
        events.onOAuthUri(intent?.data?.toString())
    }

    /**
     * Google OAuth sign-in for Settings (Phase 7): opens the consent URL in a
     * Custom Tab (partial = false) and consumes cold/warm deep links through
     * [mcpRedirects].
     */
    suspend fun mcpSignIn(
        clientId: String,
        clientSecret: String = "",
        scopes: List<String>,
        androidRedirect: Boolean = false,
    ): McpOAuthTokens = mcpSource.signIn(
        clientId = clientId,
        clientSecret = clientSecret,
        scopes = scopes,
        open = { url -> facade.openUrl(url, partial = false) },
        androidRedirect = androidRedirect,
    )

    fun onActivityResumed() {
        events.setForeground(true)
    }

    fun onActivityPaused() {
        events.setForeground(false)
    }
}
