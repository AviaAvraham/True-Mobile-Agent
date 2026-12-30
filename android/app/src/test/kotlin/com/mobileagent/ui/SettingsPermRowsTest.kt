// Kotlin - ui/SettingsPermRowsTest.kt - port of test/settings_perm_rows_test.dart
// All 18 testWidgets adapted 1:1 to Compose/Robolectric semantics:
// permission rows flip from the platform's own events (appop watch, dialog
// answer, resume, being shown/focused again), plus provider chips, permission
// mode, MCP dialog validation, categories/about, classifier model + picker,
// restore defaults.
package com.mobileagent.ui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.printToString
import androidx.lifecycle.Lifecycle
import com.mobileagent.agent.FakeAppStatePlatform
import com.mobileagent.model.ModelInfo
import com.mobileagent.model.PermissionMode
import com.mobileagent.model.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w480dp-h1600dp-mdpi")
class SettingsPermRowsTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    }

    @After
    fun tearDown() {
        scope.cancel()
        AppRouteObserver.resetForTests()
    }

    private fun assertRowGranted(label: String) {
        composeRule.onNodeWithContentDescription("$label: granted").assertExists()
    }

    private fun assertRowNotGranted(label: String) {
        composeRule.onNodeWithContentDescription("$label: not granted").assertExists()
    }

    private fun grantButtons() = composeRule.onAllNodesWithText("grant")

    // 1
    @Test
    fun appopWatchFlipsGrantedRowWithNoDialogPushAndNoResume() {
        val platform = settingsPlatform()
        val calls = mutableListOf<String>()
        val bridge = UiBridge(
            requestMedia = { calls.add("requestMedia") },
            requestNotifications = { calls.add("requestNotifications") },
            requestCalendar = { calls.add("requestCalendar") },
            requestAllFilesSuspend = { calls.add("requestAllFiles") },
            openAccessibilitySettings = { calls.add("openAccessibilitySettings") },
        )
        val h = settingsHarness(scope, platform = platform)
        try {
            composeRule.showSettings(h.app, bridge)
            composeRule.openCategory("category_phone_access")

            composeRule.tapRowAction("perm_row_media", "grant")
            composeRule.waitUntil(3_000) { calls.contains("requestMedia") }
            platform.deviceInfoResult = platform.deviceInfoResult + ("media" to true)
            h.app.permStateChanged()

            composeRule.waitUntil(3_000) {
                composeRule.onAllNodesWithContentDescription("Photos and video: granted")
                    .fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.waitForText("Photos and video granted")
            assertRowGranted("Photos and video")
            assertTrue(calls.contains("requestMedia"))
            grantButtons().assertCountEquals(4)
        } finally {
            h.cleanup()
        }
    }

    // 2
    @Test
    fun grantedDialogPushWithStateLandedFlipsRowImmediately() {
        val platform = settingsPlatform()
        val h = settingsHarness(scope, platform = platform)
        try {
            composeRule.showSettings(h.app)
            composeRule.openCategory("category_phone_access")

            composeRule.tapRowAction("perm_row_notifications", "grant")
            platform.deviceInfoResult = platform.deviceInfoResult + ("notifications" to true)
            h.app.permDialogAnswered(true)

            composeRule.waitUntil(3_000) {
                composeRule.onAllNodesWithContentDescription("Notifications: granted")
                    .fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.waitForText("Notifications granted")
            assertRowGranted("Notifications")
            composeRule.onAllNodesWithText("Notifications are still off").assertCountEquals(0)
        } finally {
            h.cleanup()
        }
    }

    // 3
    @Test
    fun grantedPushWithStateNotLandedKeepsWaitingUntilAppopWatch() {
        val platform = settingsPlatform()
        val calls = mutableListOf<String>()
        val bridge = UiBridge(requestMedia = { calls.add("requestMedia") })
        val h = settingsHarness(scope, platform = platform)
        try {
            composeRule.showSettings(h.app, bridge)
            composeRule.openCategory("category_phone_access")

            composeRule.tapRowAction("perm_row_media", "grant")
            composeRule.waitUntil(3_000) { calls.contains("requestMedia") }
            h.app.permDialogAnswered(true)
            composeRule.waitForIdle()
            composeRule.mainClock.advanceTimeBy(150)
            composeRule.waitForIdle()

            composeRule.onAllNodesWithText("Photos and video is still off").assertCountEquals(0)
            grantButtons().assertCountEquals(5)

            platform.deviceInfoResult = platform.deviceInfoResult + ("media" to true)
            h.app.permStateChanged()
            composeRule.waitUntil(3_000) {
                composeRule.onAllNodesWithContentDescription("Photos and video: granted")
                    .fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.waitForText("Photos and video granted")
        } finally {
            h.cleanup()
        }
    }

    // 4
    @Test
    fun statePushStillMissingIsNotADeadEndAndDeniedDialogEndsInExplainSheet() {
        val platform = settingsPlatform()
        val calls = mutableListOf<String>()
        val bridge = UiBridge(requestNotifications = { calls.add("requestNotifications") })
        val h = settingsHarness(scope, platform = platform)
        try {
            composeRule.showSettings(h.app, bridge)
            composeRule.openCategory("category_phone_access")

            composeRule.tapRowAction("perm_row_notifications", "grant")
            composeRule.waitUntil(3_000) { calls.contains("requestNotifications") }
            h.app.permStateChanged()
            composeRule.waitForIdle()
            composeRule.mainClock.advanceTimeBy(150)
            composeRule.waitForIdle()
            composeRule.onAllNodesWithText("Notifications are still off").assertCountEquals(0)
            grantButtons().assertCountEquals(5)

            h.app.permDialogAnswered(false)
            composeRule.waitForText("Notifications are still off")
            composeRule.onNodeWithText(
                "adb shell pm grant com.mobileagent android.permission.POST_NOTIFICATIONS",
            ).assertExists()
            composeRule.onAllNodesWithText("Notifications granted").assertCountEquals(0)
        } finally {
            h.cleanup()
        }
    }

    // 5
    @Test
    fun returningFromSystemSettingsPageFlipsRowOnResume() {
        val platform = settingsPlatform()
        val calls = mutableListOf<String>()
        val bridge = UiBridge(requestAllFilesSuspend = { calls.add("requestAllFiles") })
        val owner = SettingsTestLifecycleOwner()
        val h = settingsHarness(scope, platform = platform)
        try {
            composeRule.showSettings(h.app, bridge, lifecycleOwner = owner)
            composeRule.openCategory("category_phone_access")

            composeRule.tapRowAction("perm_row_all_files", "grant")
            composeRule.waitUntil(3_000) { calls.contains("requestAllFiles") }
            platform.allFilesResult = true
            composeRule.runOnUiThread {
                owner.registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
            }
            composeRule.waitUntil(3_000) {
                composeRule.onAllNodesWithContentDescription("All files access: granted")
                    .fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.waitForText("All files access granted")
        } finally {
            h.cleanup()
        }
    }

    // 6
    @Test
    fun shownReReadsRealStateSoGrantLandedOutsideIsOnRowsAtFirstPaint() {
        val platform = settingsPlatform(media = true)
        val h = settingsHarness(scope, platform = platform)
        try {
            composeRule.showSettings(h.app)
            composeRule.openCategory("category_phone_access")
            composeRule.waitUntil(3_000) {
                composeRule.onAllNodesWithContentDescription("Photos and video: granted")
                    .fetchSemanticsNodes().isNotEmpty()
            }
            assertRowGranted("Photos and video")
            composeRule.onAllNodesWithText("Photos and video granted").assertCountEquals(0)
            grantButtons().assertCountEquals(4)
        } finally {
            h.cleanup()
        }
    }

    // 7
    @Test
    fun focusedAgainAfterRouteAbovePoppedReReadsPermissionState() {
        val platform = settingsPlatform()
        val h = settingsHarness(
            scope,
            settings = Settings(onboarded = true),
            platform = platform,
        )
        try {
            composeRule.setContent {
                CompositionLocalProvider(LocalUiBridge provides UiBridge()) {
                    TestHarness { RootView(appState = h.app, initialRoute = AppRoute.SETTINGS) }
                }
            }
            composeRule.waitForIdle()
            composeRule.openCategory("category_phone_access")
            assertRowNotGranted("Notifications")

            // Navigate to a route above Settings (Usage), grant lands while
            // Settings is covered, then pop back.
            composeRule.tapBackArrow()
            composeRule.onNodeWithTag("category_model").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("settings_usage_button").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("usage_screen").assertExists()

            platform.deviceInfoResult = platform.deviceInfoResult + ("notifications" to true)
            composeRule.onNodeWithContentDescription("Back").performClick()
            composeRule.waitForIdle()
            composeRule.waitUntil(3_000) { h.app.notificationsAllowed.value }
            // Settings stayed mounted (Dart parity): still on the Model page.
            composeRule.tapBackArrow()
            composeRule.waitForIdle()
            composeRule.openCategory("category_phone_access")
            assertRowGranted("Notifications")
        } finally {
            h.cleanup()
        }
    }

    // 8
    @Test
    fun systemBackOnCategoryPageReturnsToCategoryListNotOutOfSettings() {
        val h = settingsHarness(scope)
        try {
            composeRule.showSettings(h.app)
            composeRule.openCategory("category_phone_access")
            composeRule.onNodeWithText("All files access").assertExists()

            composeRule.runOnUiThread {
                composeRule.activity.onBackPressedDispatcher.onBackPressed()
            }
            composeRule.waitForIdle()

            composeRule.onNodeWithTag("category_model").assertExists()
            composeRule.onAllNodesWithText("All files access").assertCountEquals(0)
        } finally {
            h.cleanup()
        }
    }

    // 9
    @Test
    fun reTappingSelectedProviderChipKeepsTypedFields() {
        val h = settingsHarness(scope)
        try {
            composeRule.showSettings(h.app)
            composeRule.openCategory("category_model")
            composeRule.replaceText("settings_api_key", "typed-secret")
            composeRule.onNodeWithContentDescription("Show API key").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithText("OpenCode Go").performClick()
            composeRule.waitForIdle()
            assertEquals("typed-secret", composeRule.fieldText("settings_api_key"))
        } finally {
            h.cleanup()
        }
    }

    // 10
    @Test
    fun permissionModeChipAppliesInstantlyWithoutSave() {
        val h = settingsHarness(scope)
        try {
            composeRule.showSettings(h.app)
            composeRule.openCategory("category_behaviour")
            composeRule.onNodeWithText("Unrestricted").performClick()
            composeRule.waitUntil(3_000) {
                h.app.settings.value.permissionMode == PermissionMode.UNRESTRICTED
            }
            assertEquals(PermissionMode.UNRESTRICTED, h.app.settings.value.permissionMode)
        } finally {
            h.cleanup()
        }
    }

    // 11
    @Test
    fun mcpDialogStaysOpenOnInvalidEndpoint() {
        val h = settingsHarness(scope)
        try {
            composeRule.showSettings(h.app)
            composeRule.openCategory("category_connections")
            composeRule.onNodeWithText("Add custom").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithText("Add MCP server").assertExists()

            composeRule.replaceText("mcp_endpoint", "ftp://example.com/mcp")
            composeRule.onNodeWithText("Save & connect").performClick()
            composeRule.waitForIdle()

            composeRule.onNodeWithText("Add MCP server").assertExists()
            composeRule.onNodeWithTag("mcp_dialog_error")
                .assertTextEquals("Use an https endpoint (http only for loopback/LAN)")
            assertTrue(h.app.mcpServers.value.isEmpty())

            composeRule.onNodeWithText("Cancel").performClick()
            composeRule.waitForIdle()
            composeRule.onAllNodesWithText("Add MCP server").assertCountEquals(0)
        } finally {
            h.cleanup()
        }
    }

    // 12
    @Test
    fun aboutCategoryRendersItsCards() {
        val h = settingsHarness(scope)
        try {
            composeRule.showSettings(h.app)
            composeRule.openCategory("category_about")
            composeRule.onNodeWithText("SCREEN LOOP").assertExists()
            composeRule.onNodeWithText("ABOUT").assertExists()
        } finally {
            h.cleanup()
        }
    }

    // 13
    @Test
    fun categoryListShowsAllFiveCategoriesWithStatus() {
        val h = settingsHarness(scope)
        try {
            composeRule.showSettings(h.app)
            for (title in listOf(
                "Model",
                "Behaviour",
                "Phone access",
                "Connections",
                "About",
            )) {
                composeRule.onNodeWithText(title).assertExists()
            }
            composeRule.onNodeWithText("0/5 granted").assertExists()
            composeRule.onNodeWithText("none").assertExists()
        } finally {
            h.cleanup()
        }
    }

    // 14
    @Test
    fun classifierModelOnModelTabPersistsClearsToRegularAndResetsOnProviderSwitch() {
        val h = settingsHarness(scope)
        try {
            composeRule.showSettings(h.app)
            composeRule.openCategory("category_model")

            composeRule.onNodeWithTag("settings_classifier_model").performScrollTo()
            assertEquals("", composeRule.fieldText("settings_classifier_model"))
            composeRule.onNodeWithTag("settings_classifier_helper").assertTextEquals(
                "Auto mode · uses chat model when empty",
            )
            composeRule.onAllNodesWithContentDescription("Use chat model").assertCountEquals(0)


            // Whitespace-only input keeps classifierModel empty and hides clear icon.
            composeRule.typeText("settings_classifier_model", "   ")
            composeRule.mainClock.advanceTimeBy(700)
            composeRule.waitForIdle()
            assertEquals("", h.app.settings.value.classifierModel)
            composeRule.onAllNodesWithContentDescription("Use chat model").assertCountEquals(0)

            // Typing a custom classifier model autosaves and updates effective model.
            composeRule.replaceText("settings_classifier_model", "fast-classifier")
            composeRule.mainClock.advanceTimeBy(700)
            composeRule.waitUntil(4_000) {
                h.app.settings.value.classifierModel == "fast-classifier"
            }
            assertEquals("fast-classifier", h.app.settings.value.effectiveClassifierModel)
            composeRule.onNodeWithTag("settings_classifier_helper")
                .assertTextEquals("Used by Auto mode")

            // Tapping clear within 600ms of typing cancels the pending debounce
            // timer so it cannot overwrite the cleared value.
            composeRule.replaceText("settings_classifier_model", "pending-before-clear")
            composeRule.mainClock.advanceTimeBy(100)
            composeRule.onNodeWithContentDescription("Use chat model").performClick()
            composeRule.mainClock.advanceTimeBy(700)
            composeRule.waitUntil(4_000) { h.app.settings.value.classifierModel == "" }
            assertEquals(
                h.app.settings.value.model,
                h.app.settings.value.effectiveClassifierModel,
            )

            // Switching provider chips within 600ms of typing cancels the
            // debounce timer and clears the previous classifier override.
            composeRule.replaceText("settings_classifier_model", "opencode-only-classifier")
            composeRule.mainClock.advanceTimeBy(100)
            composeRule.onNodeWithText("Google Gemini").performClick()
            composeRule.waitForIdle()
            composeRule.mainClock.advanceTimeBy(700)
            composeRule.waitUntil(4_000) { h.app.settings.value.provider == "gemini" }
            assertEquals("gemini", h.app.settings.value.provider)
            assertEquals("", h.app.settings.value.classifierModel)
            assertEquals("", composeRule.fieldText("settings_classifier_model"))
            assertEquals(
                h.app.settings.value.model,
                h.app.settings.value.effectiveClassifierModel,
            )
        } finally {
            h.cleanup()
        }
    }

    // 15
    @Test
    fun classifierValueShowsAndPersistsTheSameOnAnyProvider() {
        val settings = Settings(
            provider = "gemini",
            model = "gemini-3.5-flash-lite",
            classifierModel = "glm-5.3-flash",
        )
        val h = settingsHarness(scope, settings = settings)
        try {
            composeRule.showSettings(h.app)
            composeRule.openCategory("category_model")
            composeRule.onNodeWithTag("settings_classifier_model").performScrollTo()
            assertEquals("glm-5.3-flash", composeRule.fieldText("settings_classifier_model"))
            composeRule.onNodeWithContentDescription("Use chat model").assertExists()
            composeRule.onNodeWithTag("settings_classifier_helper")
                .assertTextEquals("Used by Auto mode")
            assertEquals("glm-5.3-flash", h.app.settings.value.effectiveClassifierModel)
        } finally {
            h.cleanup()
        }
    }

    // 16
    @Test
    fun leavingModelSubpageFlushesClassifierAutosaveAndRestoreDefaultsClearsIt() {
        val h = settingsHarness(scope)
        try {
            composeRule.showSettings(h.app)
            composeRule.openCategory("category_model")

            composeRule.replaceText("settings_classifier_model", "flushed-on-back")
            composeRule.mainClock.advanceTimeBy(100)
            composeRule.tapBackArrow()
            assertEquals("flushed-on-back", h.app.settings.value.classifierModel)

            composeRule.openCategory("category_about")
            composeRule.onNodeWithTag("settings_restore_defaults").performScrollTo().performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithText("Restore default settings?").assertExists()
            composeRule.onNodeWithText("Restore defaults").performClick()
            composeRule.waitUntil(4_000) {
                h.app.settings.value.classifierModel == "" &&
                    h.app.settings.value.provider == Settings().provider
            }
            assertEquals("", h.app.settings.value.classifierModel)
            assertEquals(
                h.app.settings.value.model,
                h.app.settings.value.effectiveClassifierModel,
            )
            composeRule.waitForText("Settings restored to defaults")

            composeRule.tapBackArrow()
            composeRule.onNodeWithTag("category_model").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("settings_classifier_model").performScrollTo()
            assertEquals("", composeRule.fieldText("settings_classifier_model"))
        } finally {
            h.cleanup()
        }
    }

    // 17
    @Test
    @Config(qualifiers = "w360dp-h800dp-mdpi")
    fun modelTabRendersCleanlyOnNarrow360dpViewport() {
        val settings = Settings(
            provider = "openrouter",
            model = "anthropic/claude-sonnet-4.5",
            classifierModel = "google/gemini-3.5-flash-lite",
        )
        val h = settingsHarness(scope, settings = settings)
        try {
            composeRule.showSettings(h.app)
            composeRule.openCategory("category_model")

            val classifier = composeRule.onNodeWithTag("settings_classifier_model")
            classifier.performScrollTo()
            classifier.assertExists()
            composeRule.onNodeWithContentDescription("Use chat model").assertExists()
            composeRule.onNodeWithContentDescription("Pick classifier model from provider")
                .assertExists()
            val bounds = classifier.fetchSemanticsNode().boundsInRoot
            assertTrue("classifier field fits 360dp", bounds.right <= 360f + 0.5f)
            assertTrue("classifier field starts on screen", bounds.left >= -0.5f)
            composeRule.waitForIdle()
        } finally {
            h.cleanup()
        }
    }

    // 18
    @Test
    fun classifierPickerSheetPopulatesFieldAndPersistsSelection() {
        val settings = Settings(
            provider = "gemini",
            model = "gemini-3.8-flash",
            classifierModel = "",
        )
        val loader: suspend (Settings) -> List<ModelInfo> = {
            listOf(
                ModelInfo(id = "gemini-3.5-flash-lite", name = "Gemini 3.5 Flash Lite", vision = true),
                ModelInfo(id = "gemini-3.8-flash", name = "Gemini 3.8 Flash", vision = true),
            )
        }
        val h = settingsHarness(scope, settings = settings, modelsLoader = loader)
        try {
            composeRule.showSettings(h.app)
            composeRule.openCategory("category_model")

            composeRule.onNodeWithContentDescription("Pick classifier model from provider")
                .performScrollTo()
                .performClick()
            composeRule.waitUntil(3_000) {
                composeRule.onAllNodesWithText("Gemini 3.5 Flash Lite")
                    .fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithTag("model_sheet_title").assertTextEquals("Classifier model")
            composeRule.onNodeWithText("Gemini 3.5 Flash Lite").performClick()
            composeRule.waitForIdle()
            composeRule.onAllNodesWithTag("model_sheet").assertCountEquals(0)
            composeRule.onNodeWithTag("settings_classifier_model").performScrollTo()
            assertEquals(
                "gemini-3.5-flash-lite",
                composeRule.fieldText("settings_classifier_model"),
            )
            composeRule.waitUntil(4_000) {
                h.app.settings.value.classifierModel == "gemini-3.5-flash-lite"
            }
            assertEquals("gemini-3.5-flash-lite", h.app.settings.value.classifierModel)
            assertEquals(
                "gemini-3.5-flash-lite",
                h.app.settings.value.effectiveClassifierModel,
            )
            assertEquals("gemini-3.8-flash", h.app.settings.value.model)
        } finally {
            h.cleanup()
        }
    }

    @Test
    fun settingsPageAndUnsavedMemorySurviveUsageRoundTrip() {
        val h = settingsHarness(scope, settings = Settings(onboarded = true))
        try {
            composeRule.setContent {
                CompositionLocalProvider(LocalUiBridge provides UiBridge()) {
                    TestHarness { RootView(appState = h.app, initialRoute = AppRoute.SETTINGS) }
                }
            }
            composeRule.waitForIdle()
            composeRule.openCategory("category_behaviour")
            composeRule.replaceText("settings_memory", "unsaved memory draft")
            composeRule.waitForIdle()
            composeRule.tapBackArrow()
            composeRule.waitForIdle()
            composeRule.openCategory("category_model")
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("settings_usage_button").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("usage_screen").assertExists()
            composeRule.onNodeWithContentDescription("Back").performClick()
            composeRule.waitForIdle()
            // Settings was never torn down: still on the Model page.
            composeRule.onNodeWithTag("settings_screen").assertExists()
            composeRule.onNodeWithTag("settings_usage_button").assertExists()
            composeRule.tapBackArrow()
            composeRule.waitForIdle()
            composeRule.openCategory("category_behaviour")
            composeRule.onNodeWithTag("settings_memory").performScrollTo()
            assertEquals("unsaved memory draft", composeRule.fieldText("settings_memory"))
        } finally {
            h.cleanup()
        }
    }
}
