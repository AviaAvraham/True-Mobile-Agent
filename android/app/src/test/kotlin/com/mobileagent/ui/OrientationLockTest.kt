// Kotlin - ui/OrientationLockTest.kt - ported from test/orientation_lock_test.dart
// (2 pure + 4 widget cases) plus the Android requestedOrientation mapping.
package com.mobileagent.ui

import android.content.pm.ActivityInfo
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.mobileagent.agent.MemorySettingsStorage
import com.mobileagent.agent.buildAppHarness
import com.mobileagent.model.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w480dp-h800dp-mdpi")
class OrientationLockTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val recorded = mutableListOf<List<AppDeviceOrientation>>()

    @Before
    fun setUp() {
        appOrientation.reset()
        AppRouteObserver.resetForTests()
        recorded.clear()
        appOrientation.setter = { recorded.add(it) }
    }

    @After
    fun tearDown() {
        appOrientation.setter = null
        appOrientation.reset()
        AppRouteObserver.resetForTests()
    }

    // ---- pure policy cases --------------------------------------------------

    @Test
    fun defaultsToPortraitAppliesIdempotentlyAndIgnoresSetterErrors() {
        var shouldThrow = false
        val calls = mutableListOf<List<AppDeviceOrientation>>()
        val lock = OrientationLock { list ->
            calls.add(list)
            if (shouldThrow) throw IllegalStateException("test")
        }
        assertFalse(lock.isRotationAllowed)
        assertEquals(kPortraitOrientations, lock.activeOrientations)

        lock.apply()
        assertEquals(listOf(kPortraitOrientations), calls)

        val token = Any()
        lock.unlock(token)
        lock.unlock(token) // idempotent
        assertTrue(lock.isRotationAllowed)
        assertEquals(
            listOf(kPortraitOrientations, kBrowserOrientations),
            calls,
        )

        shouldThrow = true
        lock.lock(token)
        lock.lock(token) // idempotent
        assertFalse(lock.isRotationAllowed)
        assertEquals(
            listOf(kPortraitOrientations, kBrowserOrientations, kPortraitOrientations),
            calls,
        )
    }

    @Test
    fun overlappingTokensKeepRotationUnlockedUntilLastReleases() {
        val calls = mutableListOf<List<AppDeviceOrientation>>()
        val lock = OrientationLock { calls.add(it) }
        val first = Any()
        val second = Any()

        lock.unlock(first)
        lock.unlock(second)
        assertEquals(listOf(kBrowserOrientations), calls)

        lock.lock(first)
        assertTrue(lock.isRotationAllowed)
        assertEquals(listOf(kBrowserOrientations), calls)

        lock.lock(second)
        assertFalse(lock.isRotationAllowed)
        assertEquals(listOf(kBrowserOrientations, kPortraitOrientations), calls)
    }

    @Test
    fun bindActivityMapsPortraitAndBrowserToRequestedOrientation() {
        val activity = Robolectric.buildActivity(android.app.Activity::class.java).create().get()
        val lock = OrientationLock()
        lock.bindActivity(activity)

        lock.apply()
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, activity.requestedOrientation)

        val token = Any()
        lock.unlock(token)
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_USER, activity.requestedOrientation)

        lock.lock(token)
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, activity.requestedOrientation)
    }

    // ---- Compose navigation-equivalent cases --------------------------------

    @Test
    fun pushingAllowRotationUnlocksAndPoppingRestoresPortraitImmediately() {
        composeRule.setContent {
            TestHarness {
                val stack = rememberStack("home")
                Box(Modifier.fillMaxSize()) {
                    when (stack.last()) {
                        "home" -> Text(
                            "Open",
                            modifier = Modifier
                                .clickable { stack.add("allow") }
                                .testTag("nav_open"),
                        )
                        "allow" -> AllowRotation {
                            Text(
                                "Close",
                                modifier = Modifier
                                    .clickable { stack.removeAt(stack.lastIndex) }
                                    .testTag("nav_close"),
                            )
                        }
                    }
                }
            }
        }
        composeRule.onNodeWithTag("nav_open").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf(kBrowserOrientations), recorded)
        assertTrue(appOrientation.isRotationAllowed)

        composeRule.onNodeWithTag("nav_close").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf(kBrowserOrientations, kPortraitOrientations), recorded)
        assertFalse(appOrientation.isRotationAllowed)
    }

    @Test
    fun coveringAllowRotationReLocksPortraitAndChangesWhileCoveredDoNotReUnlock() {
        val tick = mutableStateOf(0)
        composeRule.setContent {
            TestHarness {
                val stack = rememberStack("home")
                val currentTick = tick.value
                Box(Modifier.fillMaxSize()) {
                    when (stack.last()) {
                        "home" -> Text(
                            "Open",
                            modifier = Modifier
                                .clickable { stack.add("allow") }
                                .testTag("nav_open"),
                        )
                        "allow" -> AllowRotation {
                            Column {
                                Text(
                                    "Top",
                                    modifier = Modifier
                                        .clickable { stack.add("top") }
                                        .testTag("nav_top"),
                                )
                                Text(
                                    "Close",
                                    modifier = Modifier
                                        .clickable { stack.removeAt(stack.lastIndex) }
                                        .testTag("nav_close"),
                                )
                            }
                        }
                        "top" -> Text(
                            "Top screen $currentTick",
                            modifier = Modifier
                                .clickable { stack.removeAt(stack.lastIndex) }
                                .testTag("nav_pop"),
                        )
                    }
                }
            }
        }
        composeRule.onNodeWithTag("nav_open").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf(kBrowserOrientations), recorded)

        composeRule.onNodeWithTag("nav_top").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf(kBrowserOrientations, kPortraitOrientations), recorded)
        assertFalse(appOrientation.isRotationAllowed)

        // Recomposition / configuration change while covered must not re-unlock.
        composeRule.runOnUiThread { tick.value = 1 }
        composeRule.waitForIdle()
        assertEquals(listOf(kBrowserOrientations, kPortraitOrientations), recorded)
        assertFalse(appOrientation.isRotationAllowed)

        composeRule.onNodeWithTag("nav_pop").performClick()
        composeRule.waitForIdle()
        assertEquals(
            listOf(kBrowserOrientations, kPortraitOrientations, kBrowserOrientations),
            recorded,
        )
        assertTrue(appOrientation.isRotationAllowed)

        // Pop the AllowRotation route itself: restores portrait.
        composeRule.onNodeWithTag("nav_close").performClick()
        composeRule.waitForIdle()
        assertEquals(
            listOf(
                kBrowserOrientations,
                kPortraitOrientations,
                kBrowserOrientations,
                kPortraitOrientations,
            ),
            recorded,
        )
        assertFalse(appOrientation.isRotationAllowed)
    }

    @Test
    fun replacingAllowRotationRestoresPortraitViaDispose() {
        composeRule.setContent {
            TestHarness {
                val stack = rememberStack("home")
                Box(Modifier.fillMaxSize()) {
                    when (stack.last()) {
                        "home" -> Text(
                            "Open",
                            modifier = Modifier
                                .clickable { stack.add("allow") }
                                .testTag("nav_open"),
                        )
                        "allow" -> AllowRotation {
                            Text(
                                "Replace",
                                modifier = Modifier
                                    .clickable { stack[stack.lastIndex] = "replaced" }
                                    .testTag("nav_replace"),
                            )
                        }
                        "replaced" -> Text("Replaced", modifier = Modifier.testTag("nav_replaced"))
                    }
                }
            }
        }
        composeRule.onNodeWithTag("nav_open").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf(kBrowserOrientations), recorded)

        composeRule.onNodeWithTag("nav_replace").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf(kBrowserOrientations, kPortraitOrientations), recorded)
        assertFalse(appOrientation.isRotationAllowed)
        composeRule.onNodeWithTag("nav_replaced").assertExists()
    }

    @Test
    fun rootViewEnforcesPortraitOnMountAndReappliesActivePolicyOnResume() {
        val owner = TestLifecycleOwner()
        val storage = MemorySettingsStorage().apply {
            value = Settings(onboarded = true).toJsonString()
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val harness = buildAppHarness(
            scope = scope,
            settingsStorage = storage,
            modelsLoader = { emptyList() },
        )
        try {
            runBlocking { harness.app.load() }
            composeRule.setContent {
                CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                    TestHarness { RootView(appState = harness.app) }
                }
            }
            composeRule.waitForIdle()
            assertEquals(listOf(kPortraitOrientations), recorded)

            // Resume while on ChatScreen: re-asserts portrait.
            composeRule.runOnUiThread {
                owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
            }
            composeRule.waitForIdle()
            assertEquals(listOf(kPortraitOrientations, kPortraitOrientations), recorded)

            // Navigate to the browser route: AllowRotation unlocks.
            composeRule.onNodeWithContentDescription("More").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithText("Browser").performClick()
            composeRule.waitForIdle()
            assertEquals(kBrowserOrientations, recorded.last())
            assertEquals(AppRoute.BROWSER, AppRouteObserver.route.value)

            val beforeResume = recorded.size
            composeRule.runOnUiThread {
                owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
                owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
            }
            composeRule.waitForIdle()
            assertEquals(beforeResume + 1, recorded.size)
            assertEquals(kBrowserOrientations, recorded.last())

            // Back to chat (Hand to agent pops the route) and resume: re-asserts portrait.
            composeRule.onNodeWithTag("browser_hand_to_agent").performClick()
            composeRule.waitForIdle()
            assertEquals(kPortraitOrientations, recorded.last())
            val afterPop = recorded.size
            composeRule.runOnUiThread {
                owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
                owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
            }
            composeRule.waitForIdle()
            assertEquals(afterPop + 1, recorded.size)
            assertEquals(kPortraitOrientations, recorded.last())
        } finally {
            scope.cancel()
            harness.cleanup()
        }
    }
}

@Composable
private fun rememberStack(initial: String) =
    remember { mutableStateListOf(initial) }

private class TestLifecycleOwner : LifecycleOwner {
    val registry: LifecycleRegistry = LifecycleRegistry(this).apply {
        currentState = Lifecycle.State.CREATED
    }
    override val lifecycle: Lifecycle get() = registry
}
