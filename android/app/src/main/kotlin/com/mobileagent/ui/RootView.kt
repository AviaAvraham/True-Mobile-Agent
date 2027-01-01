// Kotlin - ui/RootView.kt - app root: setup-vs-chat gate, route shell,
// confirmation host, accent application, notification request
// and resume refresh (Dart lib/main.dart + route_observer).
package com.mobileagent.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.mobileagent.agent.AppState
import com.mobileagent.agent.PendingConfirm
import com.mobileagent.llm.GoUsageClient
import com.mobileagent.model.RuntimeConfig
import com.mobileagent.model.Settings
import com.mobileagent.ui.theme.AppPalette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class AppRoute { CHAT, SETTINGS, USAGE }

/** Reports the active route for test assertions (no production subscribers). */
object AppRouteObserver {
    private val _route = MutableStateFlow(AppRoute.CHAT)
    val route: StateFlow<AppRoute> = _route.asStateFlow()

    fun report(next: AppRoute) {
        _route.value = next
    }

    fun resetForTests() {
        _route.value = AppRoute.CHAT
    }
}

@Composable
fun RootView(
    appState: AppState,
    modifier: Modifier = Modifier,
    initialRoute: AppRoute = AppRoute.CHAT,
    bridge: UiBridge? = null,
    /** Test seam for the Usage screen; production uses the shared cached client. */
    usageFetcher: UsageFetcher? = null,
    /** Test seam for the Usage device card. */
    deviceUsage: DeviceUsageSource? = null,
) = ProvideAppNotice {
    val settings by appState.settings.collectAsState()
    val pending by appState.pendingConfirm.collectAsState()
    val overrides by appState.runtimeOverrides.collectAsState()
    val backStack = remember { mutableStateListOf(initialRoute) }
    val route = backStack.last()

    if (bridge != null) {
        CompositionLocalProvider(LocalUiBridge provides bridge) {
            RootScaffold(
                appState = appState,
                settings = settings,
                pending = pending,
                overrides = overrides,
                route = route,
                backStack = backStack,
                modifier = modifier,
                usageFetcher = usageFetcher,
                deviceUsage = deviceUsage,
            )
        }
    } else {
        RootScaffold(
            appState = appState,
            settings = settings,
            pending = pending,
            overrides = overrides,
            route = route,
            backStack = backStack,
            modifier = modifier,
            usageFetcher = usageFetcher,
            deviceUsage = deviceUsage,
        )
    }
}

@Composable
private fun RootScaffold(
    appState: AppState,
    settings: Settings,
    pending: PendingConfirm?,
    overrides: Map<String, kotlinx.serialization.json.JsonElement>,
    route: AppRoute,
    backStack: MutableList<AppRoute>,
    modifier: Modifier,
    usageFetcher: UsageFetcher?,
    deviceUsage: DeviceUsageSource?,
) {
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current
    val uiBridge = LocalUiBridge.current
    val loaded by appState.loaded.collectAsState()

    // Accent override from agent-config.json (runtime mutable).
    LaunchedEffect(overrides) {
        val accent = RuntimeConfig.accent(overrides)
        if (accent != null) AppPalette.setAccentColor(accent) else AppPalette.resetAccent()
    }

    // A genuine background -> foreground transition refreshes app state (Dart
    // didChangeAppLifecycleState).
    DisposableEffect(lifecycleOwner) {
        var backgrounded = false
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> backgrounded = true
                Lifecycle.Event.ON_RESUME -> {
                    if (backgrounded) {
                        backgrounded = false
                        if (appState.loaded.value) {
                            scope.launch { appState.refresh() }
                        }
                    }
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Ask for the notification permission once, the first time onboarding
    // completes; a missing Activity or denied prompt must never crash.
    var askedNotifications by remember { mutableStateOf(false) }
    LaunchedEffect(settings.onboarded) {
        if (settings.onboarded && !askedNotifications) {
            askedNotifications = true
            try {
                uiBridge.requestNotifications()
            } catch (_: Throwable) {
            }
        }
    }

    LaunchedEffect(route) { AppRouteObserver.report(route) }

    // Shared across route changes so the 60 s quota cache behaves like Dart's
    // process-wide cache.
    val usageClient = remember { if (usageFetcher == null) GoUsageClient() else null }
    val effectiveFetcher: UsageFetcher = usageFetcher ?: { s, force ->
        withContext(Dispatchers.IO) { usageClient!!.fetchCached(s, force) }
    }

    val popRoute: () -> Unit = {
        if (backStack.size > 1) backStack.removeAt(backStack.size - 1)
    }

    BackHandler(enabled = backStack.size > 1) {
        popRoute()
    }

    Box(modifier = modifier.fillMaxSize()) {
        // Wait for persisted settings before choosing setup vs chat so the
        // setup screen never flashes for an already-onboarded user.
        if (!loaded) {
            Box(Modifier.fillMaxSize().background(AppPalette.ink))
            return@Box
        }
        val showSetup = !settings.onboarded && route == AppRoute.CHAT
        if (showSetup) {
            SetupScreen(
                appState = appState,
                onOpenSettings = { backStack.add(AppRoute.SETTINGS) },
            )
        } else {
            // Keep the chat mounted underneath pushed routes so composer
            // drafts/attachments survive Settings/Usage round trips.
            ChatScreen(
                appState = appState,
                active = route == AppRoute.CHAT,
                onOpenSettings = { backStack.add(AppRoute.SETTINGS) },
            )
            // Settings stays mounted while Usage is pushed on top, so its
            // category page, scroll and unsaved Memory text survive returning
            // from Usage (Dart pushed Usage as a route over the live screen).
            val settingsInStack = backStack.contains(AppRoute.SETTINGS)
            if (settingsInStack) {
                val settingsCovered = route != AppRoute.SETTINGS
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(AppPalette.ink)
                        .then(
                            if (settingsCovered) {
                                Modifier.clearAndSetSemantics { }
                            } else {
                                Modifier
                            },
                        ),
                ) {
                    SettingsScreen(
                        appState = appState,
                        active = !settingsCovered,
                        onBack = popRoute,
                        onOpenUsage = { backStack.add(AppRoute.USAGE) },
                    )
                }
            }
            if (route != AppRoute.CHAT && route != AppRoute.SETTINGS) {
                val absorbTaps = route == AppRoute.USAGE && settingsInStack
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(AppPalette.ink)
                        .then(
                            if (absorbTaps) {
                                Modifier.pointerInput(Unit) { detectTapGestures { } }
                            } else {
                                Modifier
                            },
                        ),
                ) {
                    when (route) {
                        AppRoute.USAGE -> UsageScreen(
                            settings = settings,
                            fetcher = effectiveFetcher,
                            deviceUsage = deviceUsage,
                            onBack = popRoute,
                        )
                        AppRoute.SETTINGS, AppRoute.CHAT -> Unit
                    }
                }
            }
        }

        if (pending != null) {
            PendingConfirmDialog(
                pending = pending,
                onAnswer = { value -> appState.answerPending(value) },
            )
        }
    }
}

@Composable
private fun PendingConfirmDialog(
    pending: PendingConfirm,
    onAnswer: (String?) -> Unit,
) {
    var answered by remember(pending.id) { mutableStateOf(false) }
    fun answer(value: String?) {
        if (answered) return
        answered = true
        onAnswer(value)
    }
    AlertDialog(
        onDismissRequest = {},
        containerColor = AppPalette.panel,
        title = {
            Text(
                text = pending.title,
                style = TextStyle(fontSize = 16.sp, color = AppPalette.text),
            )
        },
        text = {
            val options = pending.options
            if (options == null) {
                Text(
                    text = pending.body,
                    style = TextStyle(
                        fontSize = 13.5.sp,
                        color = AppPalette.dim,
                        lineHeight = (13.5 * 1.45f).sp,
                    ),
                )
            } else {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    MarkdownView(text = pending.body, color = AppPalette.dim)
                    for (option in options) {
                        if (option.value == "DENY_ONCE") {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .border(1.dp, AppPalette.line, RoundedCornerShape(12.dp))
                                    .clickable { answer(option.value) }
                                    .padding(vertical = 10.dp)
                                    .testTag("dialog_option_${option.value}"),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = option.label,
                                    style = TextStyle(fontSize = 13.sp, color = AppPalette.danger),
                                )
                            }
                        } else {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(AppPalette.accent)
                                    .clickable { answer(option.value) }
                                    .padding(vertical = 10.dp)
                                    .testTag("dialog_option_${option.value}"),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = option.label,
                                    style = TextStyle(fontSize = 13.sp, color = Color.Black),
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            if (pending.options == null) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .background(AppPalette.danger)
                        .clickable { answer("allow") }
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                        .testTag("dialog_allow"),
                ) {
                    Text(
                        text = "Allow",
                        style = TextStyle(fontSize = 13.sp, color = Color.Black),
                    )
                }
            }
        },
        dismissButton = {
            Box(
                modifier = Modifier
                    .clickable {
                        answer(if (pending.options == null) "deny" else null)
                    }
                    .padding(horizontal = 12.dp, vertical = 8.dp)
                    .testTag("dialog_cancel"),
            ) {
                Text(
                    text = "Cancel",
                    style = TextStyle(fontSize = 13.sp, color = AppPalette.dim),
                )
            }
        },
    )
}
