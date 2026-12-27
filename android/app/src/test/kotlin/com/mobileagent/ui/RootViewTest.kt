// Kotlin - ui/RootViewTest.kt - root shell: setup gate, confirmation host,
// routes (Settings/Usage/Browser), back navigation, deep-link initial route,
// notification request, resume refresh and browser -> chat composer return.
package com.mobileagent.ui

import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.mobileagent.agent.MemorySettingsStorage
import com.mobileagent.agent.buildAppHarness
import com.mobileagent.model.DeviceUsage
import com.mobileagent.model.GoUsage
import com.mobileagent.model.GoUsageResult
import com.mobileagent.model.Settings
import com.mobileagent.model.UsageWindow
import com.mobileagent.tools.ElicitOption
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Duration
import java.time.Instant

private class FakeRootBrowserEngine(private val callbacks: BrowserCallbacks) : BrowserEngine {
    val loaded = mutableListOf<String>()
    var flushes = 0

    override val view: View? = null

    override fun loadUrl(url: String) {
        loaded.add(url)
    }

    override fun reload() {}

    override fun goBack() {}

    override fun goForward() {}

    override fun canGoBack(): Boolean = false

    override fun canGoForward(): Boolean = false

    override fun flushCookies() {
        flushes++
    }

    override fun destroy() {}

    fun pageFinished(url: String) = callbacks.onPageFinished(url)
}

private class RootTestLifecycleOwner : LifecycleOwner {
    val registry = LifecycleRegistry(this)
    override val lifecycle: Lifecycle get() = registry
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w480dp-h800dp-mdpi")
class RootViewTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private lateinit var scope: CoroutineScope
    private var browser: FakeRootBrowserEngine? = null
    private val browserFactory = BrowserEngineFactory { _, callbacks ->
        FakeRootBrowserEngine(callbacks).also { browser = it }
    }

    @Before
    fun setUp() {
        AppRouteObserver.resetForTests()
        appOrientation.setter = {}
        browser = null
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    }

    @After
    fun tearDown() {
        scope.cancel()
        appOrientation.setter = null
        appOrientation.reset()
        AppRouteObserver.resetForTests()
    }

    private fun onboardedStorage() = MemorySettingsStorage().apply {
        value = Settings(onboarded = true).toJsonString()
    }

    private fun sampleUsage(): GoUsage {
        val now = Instant.now()
        return GoUsage(
            rolling = UsageWindow(percent = 31, status = "ok", resetsAt = now.plus(Duration.ofHours(6))),
            weekly = UsageWindow(percent = 71, status = "ok", resetsAt = now.plus(Duration.ofDays(3))),
            monthly = UsageWindow(percent = 38, status = "ok", resetsAt = now.plus(Duration.ofDays(19))),
            fetchedAt = now,
        )
    }

    private val usageFetcher: UsageFetcher = { _, _ -> GoUsageResult.ok(sampleUsage()) }
    private val emptyDeviceUsage: DeviceUsageSource = { DeviceUsage() }

    @Test
    fun setupGateShowsSetupUntilOnboarded() {
        val harness = buildAppHarness(scope = scope, modelsLoader = { emptyList() })
        try {
            composeRule.setContent {
                CompositionLocalProvider(LocalUiBridge provides UiBridge()) {
                    TestHarness { RootView(appState = harness.app) }
                }
            }
            composeRule.onNodeWithTag("setup_screen").assertExists()
            composeRule.onNodeWithText("Your phone, with an agent in it.").assertExists()
            composeRule.onAllNodesWithTag("chat_root").assertCountEquals(0)

            composeRule.onNodeWithTag("setup_start").performScrollTo().performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("chat_root").assertExists()
            composeRule.onAllNodesWithTag("setup_screen").assertCountEquals(0)
        } finally {
            harness.cleanup()
        }
    }

    @Test
    fun confirmDialogAnswerRoutesToAnswerPending() {
        val harness = buildAppHarness(
            scope = scope,
            settingsStorage = onboardedStorage(),
            modelsLoader = { emptyList() },
        )
        try {
            runBlocking { harness.app.load() }
            val result = CompletableDeferred<Boolean>()
            scope.launch {
                result.complete(harness.app.requestConfirm("Run shell command?", "rm -rf /sdcard/tmp"))
            }
            composeRule.setContent {
                CompositionLocalProvider(LocalUiBridge provides UiBridge()) {
                    TestHarness { RootView(appState = harness.app) }
                }
            }
            composeRule.waitForIdle()
            composeRule.onNodeWithText("Run shell command?").assertExists()
            composeRule.onNodeWithText("rm -rf /sdcard/tmp").assertExists()
            composeRule.onNodeWithTag("dialog_allow").performClick()
            composeRule.waitForIdle()
            assertEquals(true, runBlocking { result.await() })
            assertNull(harness.app.pendingConfirm.value)
            composeRule.onAllNodesWithTag("dialog_allow").assertCountEquals(0)
        } finally {
            harness.cleanup()
        }
    }

    @Test
    fun elicitOptionsDialogReturnsChosenValue() {
        val harness = buildAppHarness(
            scope = scope,
            settingsStorage = onboardedStorage(),
            modelsLoader = { emptyList() },
        )
        try {
            runBlocking { harness.app.load() }
            val result = CompletableDeferred<String?>()
            scope.launch {
                result.complete(
                    harness.app.requestElicit(
                        "Approve MCP call",
                        "**server**: calendar",
                        listOf(
                            ElicitOption("ALLOW_ONCE", "Allow once"),
                            ElicitOption("DENY_ONCE", "Deny once"),
                        ),
                    ),
                )
            }
            composeRule.setContent {
                CompositionLocalProvider(LocalUiBridge provides UiBridge()) {
                    TestHarness { RootView(appState = harness.app) }
                }
            }
            composeRule.waitForIdle()
            composeRule.onNodeWithText("Approve MCP call").assertExists()
            composeRule.onNodeWithTag("dialog_option_ALLOW_ONCE").performClick()
            composeRule.waitForIdle()
            assertEquals("ALLOW_ONCE", runBlocking { result.await() })
            assertFalse(harness.app.pendingConfirm.value != null)
            composeRule.onAllNodesWithTag("dialog_option_ALLOW_ONCE").assertCountEquals(0)
        } finally {
            harness.cleanup()
        }
    }

    @Test
    fun drawerNavigatesToSettingsAndTopRightMoreMenuIsGone() {
        val harness = buildAppHarness(
            scope = scope,
            settingsStorage = onboardedStorage(),
            modelsLoader = { emptyList() },
        )
        try {
            runBlocking { harness.app.load() }
            composeRule.setContent {
                CompositionLocalProvider(LocalUiBridge provides UiBridge()) {
                    TestHarness {
                        RootView(
                            appState = harness.app,
                            usageFetcher = usageFetcher,
                            deviceUsage = emptyDeviceUsage,
                            browserEngineFactory = browserFactory,
                        )
                    }
                }
            }
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("chat_root").assertExists()
            composeRule.onNodeWithContentDescription("More").assertDoesNotExist()

            composeRule.onNodeWithContentDescription("Open navigation menu").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithText("Settings").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("settings_screen").assertExists()
            composeRule.onNodeWithContentDescription("Back").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("chat_root").assertExists()
        } finally {
            harness.cleanup()
        }
    }

    @Test
    fun browserRouteSystemBackReturnsToChatWhenPageCannotGoBack() {
        val harness = buildAppHarness(
            scope = scope,
            settingsStorage = onboardedStorage(),
            modelsLoader = { emptyList() },
        )
        try {
            runBlocking { harness.app.load() }
            composeRule.setContent {
                CompositionLocalProvider(LocalUiBridge provides UiBridge()) {
                    TestHarness {
                        RootView(
                            appState = harness.app,
                            initialBackStack = listOf(AppRoute.CHAT, AppRoute.BROWSER),
                            browserEngineFactory = browserFactory,
                        )
                    }
                }
            }
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("browser_screen").assertExists()
            assertEquals(listOf("https://www.google.com"), browser?.loaded)
            composeRule.runOnUiThread { composeRule.activity.onBackPressedDispatcher.onBackPressed() }
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("chat_root").assertExists()
        } finally {
            harness.cleanup()
        }
    }

    @Test
    fun settingsUsageRowOpensUsage() {
        val harness = buildAppHarness(
            scope = scope,
            settingsStorage = onboardedStorage(),
            modelsLoader = { emptyList() },
        )
        try {
            runBlocking { harness.app.load() }
            composeRule.setContent {
                CompositionLocalProvider(LocalUiBridge provides UiBridge()) {
                    TestHarness {
                        RootView(
                            appState = harness.app,
                            initialRoute = AppRoute.SETTINGS,
                            usageFetcher = usageFetcher,
                            deviceUsage = emptyDeviceUsage,
                        )
                    }
                }
            }
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("settings_screen").assertExists()
            composeRule.onNodeWithTag("category_model").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("settings_usage_button").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("usage_screen").assertExists()
            composeRule.onNodeWithContentDescription("Back").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("settings_screen").assertExists()
        } finally {
            harness.cleanup()
        }
    }

    @Test
    fun initialRouteActsAsDeepLinkReplacementAndReportsToRouteObserver() {
        val harness = buildAppHarness(
            scope = scope,
            settingsStorage = onboardedStorage(),
            modelsLoader = { emptyList() },
        )
        try {
            runBlocking { harness.app.load() }
            composeRule.setContent {
                CompositionLocalProvider(LocalUiBridge provides UiBridge()) {
                    TestHarness {
                        RootView(appState = harness.app, initialRoute = AppRoute.SETTINGS)
                    }
                }
            }
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("settings_screen").assertExists()
            assertEquals(AppRoute.SETTINGS, AppRouteObserver.route.value)
        } finally {
            harness.cleanup()
        }
    }

    @Test
    fun notificationPermissionRequestedOnceWhenOnboarded() {
        val harness = buildAppHarness(
            scope = scope,
            modelsLoader = { emptyList() },
        )
        try {
            runBlocking { harness.app.load() }
            var requests = 0
            val bridge = UiBridge(requestNotifications = { requests++ })
            composeRule.setContent {
                CompositionLocalProvider(LocalUiBridge provides bridge) {
                    TestHarness { RootView(appState = harness.app) }
                }
            }
            composeRule.waitForIdle()
            assertEquals(0, requests)

            // Onboarding completes -> asked once, post-frame.
            runBlocking {
                harness.app.updateSettings(harness.app.settings.value.copyWith(onboarded = true))
            }
            composeRule.waitForIdle()
            assertEquals(1, requests)

            // Later settings writes do not ask again.
            runBlocking {
                harness.app.updateSettings(harness.app.settings.value.copyWith(showToolDetails = true))
            }
            composeRule.waitForIdle()
            assertEquals(1, requests)
            composeRule.onNodeWithTag("chat_root").assertExists()
        } finally {
            harness.cleanup()
        }
    }

    @Test
    fun resumeAfterBackgroundRefreshesAppState() {
        val harness = buildAppHarness(
            scope = scope,
            settingsStorage = onboardedStorage(),
            modelsLoader = { emptyList() },
        )
        try {
            runBlocking { harness.app.load() }
            val owner = RootTestLifecycleOwner()
            composeRule.setContent {
                CompositionLocalProvider(
                    LocalUiBridge provides UiBridge(),
                    LocalLifecycleOwner provides owner,
                ) {
                    TestHarness { RootView(appState = harness.app) }
                }
            }
            composeRule.runOnUiThread { owner.registry.currentState = Lifecycle.State.RESUMED }
            composeRule.waitForIdle()
            val base = harness.platform.calls.count { it == "capabilities" }

            // Background then foreground: AppState.refresh runs again.
            composeRule.runOnUiThread { owner.registry.currentState = Lifecycle.State.CREATED }
            composeRule.runOnUiThread { owner.registry.currentState = Lifecycle.State.RESUMED }
            composeRule.waitForIdle()
            val after = harness.platform.calls.count { it == "capabilities" }
            assertTrue("expected a refresh on resume ($base -> $after)", after > base)
        } finally {
            harness.cleanup()
        }
    }

    @Test
    fun browserReturnedUrlPrefillsChatComposer() {
        val harness = buildAppHarness(
            scope = scope,
            settingsStorage = onboardedStorage(),
            modelsLoader = { emptyList() },
        )
        try {
            runBlocking { harness.app.load() }
            composeRule.setContent {
                CompositionLocalProvider(LocalUiBridge provides UiBridge()) {
                    TestHarness {
                        RootView(
                            appState = harness.app,
                            initialBackStack = listOf(AppRoute.CHAT, AppRoute.BROWSER),
                            browserEngineFactory = browserFactory,
                        )
                    }
                }
            }
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("browser_screen").assertExists()

            browser!!.pageFinished("https://news.example/story")
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("browser_hand_to_agent").performClick()
            composeRule.waitForIdle()

            composeRule.onNodeWithTag("chat_root").assertExists()
            val text = composeRule.onNodeWithTag("chat_input")
                .fetchSemanticsNode().config[SemanticsProperties.EditableText].text
            assertEquals(
                "Using your own browser, open https://news.example/story and tell me what matters on it.",
                text,
            )
        } finally {
            harness.cleanup()
        }
    }
}
