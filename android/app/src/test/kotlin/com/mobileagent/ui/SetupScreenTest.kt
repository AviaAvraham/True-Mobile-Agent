// Kotlin - ui/SetupScreenTest.kt - first-run setup flow, statuses, grants,
// completion gate and the setup → settings → back loop.
package com.mobileagent.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.mobileagent.agent.AppHarness
import com.mobileagent.agent.FakeAppStatePlatform
import com.mobileagent.agent.MemorySettingsStorage
import com.mobileagent.agent.buildAppHarness
import com.mobileagent.model.Secrets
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
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w480dp-h800dp-mdpi")
class SetupScreenTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var scope: CoroutineScope
    private lateinit var originalSecrets: Secrets

    @Before
    fun setUp() {
        AppRouteObserver.resetForTests()
        appOrientation.setter = {}
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        // Tests must not depend on a local android/secrets.properties build.
        originalSecrets = Settings.secrets
        Settings.secrets = Secrets()
    }

    @After
    fun tearDown() {
        Settings.secrets = originalSecrets
        scope.cancel()
        appOrientation.setter = null
        appOrientation.reset()
        AppRouteObserver.resetForTests()
    }

    private fun harness(
        settings: Settings,
        allFiles: Boolean = false,
        screenControl: Boolean = false,
        media: Boolean = false,
        notifications: Boolean = false,
        load: Boolean = true,
    ): AppHarness {
        val platform = FakeAppStatePlatform().apply {
            allFilesResult = allFiles
            accessibility = mapOf("enabled" to screenControl, "connected" to screenControl)
            deviceInfoResult = mapOf(
                "media" to media,
                "notifications" to notifications,
                "model" to "test",
            )
        }
        val harness = buildAppHarness(
            scope = scope,
            platform = platform,
            settingsStorage = MemorySettingsStorage().apply { value = settings.toJsonString() },
            modelsLoader = { emptyList() },
        )
        if (load) {
            runBlocking {
                harness.controller.load()
                harness.app.refresh()
            }
        }
        return harness
    }

    @Test
    fun setupShowsExactCopyAndCompletedStatuses() {
        val harness = harness(
            settings = Settings(apiKey = "key", onboarded = false),
            allFiles = true,
            screenControl = true,
            media = true,
            notifications = true,
        )
        try {
            var opened = 0
            composeRule.setContent {
                TestHarness {
                    SetupScreen(appState = harness.app, onOpenSettings = { opened++ })
                }
            }
            composeRule.waitForIdle()

            composeRule.onNodeWithTag("setup_screen").assertExists()
            composeRule.onNodeWithText("Your phone, with an agent in it.").assertIsDisplayed()
            composeRule.onNodeWithText(
                "It reads and writes files, looks at photos, and drives the screen. " +
                    "Bring your own model key. Nothing is proxied through a server.",
            ).assertIsDisplayed()
            composeRule.onNodeWithText("Connect a model").assertExists()
            composeRule.onNodeWithText(
                "Any OpenAI-compatible endpoint: OpenRouter, OpenAI, Groq, Together, " +
                    "a local server. Paste the base URL and the key.",
            ).assertExists()
            composeRule.onNodeWithText("All files access").assertExists()
            composeRule.onNodeWithText(
                "Lets the agent browse, read, edit and delete anything you can see in a file manager.",
            ).assertExists()
            composeRule.onNodeWithText("Screen control").assertExists()
            composeRule.onNodeWithText(
                "Accessibility permission. Reads the UI tree, taps, swipes and types in other apps.",
            ).assertExists()
            composeRule.onNodeWithText("Photos and notifications").assertExists()
            composeRule.onNodeWithText(
                "Optional. Photos makes the gallery listing complete; notifications keep long runs visible.",
            ).assertExists()

            composeRule.onNodeWithText("Configured · edit").assertExists()
            composeRule.onAllNodesWithText("Granted").assertCountEquals(3)
            composeRule.onAllNodesWithContentDescription("Completed").assertCountEquals(4)
            composeRule.onNodeWithTag("setup_start").assertExists()
            composeRule.onNodeWithTag("setup_skip").assertExists()

            composeRule.onNodeWithTag("setup_step_action_01").performScrollTo().performClick()
            assertEquals(1, opened)
        } finally {
            harness.cleanup()
        }
    }

    @Test
    fun grantActionsCallPlatformAndShowFailureSnackbar() {
        val harness = harness(
            settings = Settings(onboarded = false),
            load = false,
        )
        val calls = mutableListOf<String>()
        var failAllFiles = false
        val bridge = UiBridge(
            requestAllFilesSuspend = {
                calls.add("allFiles")
                if (failAllFiles) throw IllegalStateException("denied")
            },
            openAccessibilitySettings = { calls.add("a11y") },
            requestMedia = { calls.add("media") },
            requestNotifications = { calls.add("notifications") },
        )
        try {
            var opened = 0
            composeRule.setContent {
                CompositionLocalProvider(LocalUiBridge provides bridge) {
                    TestHarness {
                        SetupScreen(appState = harness.app, onOpenSettings = { opened++ })
                    }
                }
            }
            composeRule.waitForIdle()

            composeRule.onNodeWithText("Open settings").assertExists()
            composeRule.onAllNodesWithContentDescription("Not completed").assertCountEquals(4)

            composeRule.onNodeWithTag("setup_step_action_01").performScrollTo().performClick()
            assertEquals(1, opened)

            composeRule.onNodeWithTag("setup_step_action_02").performScrollTo().performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("setup_step_action_03").performScrollTo().performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("setup_step_action_04").performScrollTo().performClick()
            composeRule.waitForIdle()
            assertEquals(listOf("allFiles", "a11y", "media", "notifications"), calls)

            failAllFiles = true
            composeRule.onNodeWithTag("setup_step_action_02").performScrollTo().performClick()
            composeRule.waitUntil(3_000) {
                composeRule.onAllNodesWithText("Grant failed: denied")
                    .fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithText("Grant failed: denied").assertIsDisplayed()
        } finally {
            harness.cleanup()
        }
    }

    @Test
    fun startMarksOnboardedThroughUpdateSettings() {
        val harness = harness(settings = Settings(onboarded = false), load = false)
        try {
            composeRule.setContent {
                TestHarness { SetupScreen(appState = harness.app) }
            }
            composeRule.waitForIdle()
            assertFalse(harness.app.settings.value.onboarded)

            composeRule.onNodeWithTag("setup_start").performScrollTo().performClick()
            composeRule.waitForIdle()
            assertTrue(harness.app.settings.value.onboarded)
        } finally {
            harness.cleanup()
        }
    }

    @Test
    fun skipSetupMarksOnboardedThroughUpdateSettings() {
        val harness = harness(settings = Settings(onboarded = false), load = false)
        try {
            composeRule.setContent {
                TestHarness { SetupScreen(appState = harness.app) }
            }
            composeRule.waitForIdle()

            composeRule.onNodeWithTag("setup_skip").performScrollTo().performClick()
            composeRule.waitForIdle()
            assertTrue(harness.app.settings.value.onboarded)
        } finally {
            harness.cleanup()
        }
    }

    @Test
    fun rootSetupStepOneOpensSettingsAndBackReturnsToSetup() {
        val harness = harness(settings = Settings(onboarded = false), load = false)
        try {
            composeRule.setContent {
                CompositionLocalProvider(LocalUiBridge provides UiBridge()) {
                    TestHarness { RootView(appState = harness.app) }
                }
            }
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("setup_screen").assertExists()

            composeRule.onNodeWithTag("setup_step_action_01").performScrollTo().performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("settings_screen").assertExists()

            composeRule.onNodeWithContentDescription("Back").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("setup_screen").assertExists()
            assertFalse(harness.app.settings.value.onboarded)
        } finally {
            harness.cleanup()
        }
    }
}
