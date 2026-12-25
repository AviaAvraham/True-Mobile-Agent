// Kotlin - SetupOnboardingE2eTest.kt - instrumentation E2E: first-run setup gate,
// Settings round trip, Start/Skip onboarding and the handoff to chat.
package com.mobileagent

import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.mobileagent.support.AppHarness
import com.mobileagent.support.ScreenshotOnFailureRule
import com.mobileagent.support.UiAutomatorHelpers
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SetupOnboardingE2eTest {

    // Outer rule: lower order = outer, so it observes Activity launch failures too.
    @get:Rule(order = 0)
    val screenshotRule = ScreenshotOnFailureRule()

    @get:Rule(order = 1)
    val composeRule = createAndroidComposeRule<MainActivity>()

    private lateinit var harness: AppHarness

    @Before
    fun setUp() {
        harness = AppHarness(composeRule)
        harness.start()
        harness.awaitLoaded()
        harness.overrideEndpoint()
    }

    @After
    fun tearDown() {
        harness.close()
    }

    private fun showFreshSetup(apiKey: String = "") {
        harness.seedSettings { it.copyWith(onboarded = false, apiKey = apiKey) }
        harness.waitForTag("setup_screen")
        harness.waitForTagGone("chat_root")
    }

    @Test
    fun setupGateOffersSettingsRoundTripThenStartOpensChat() {
        showFreshSetup()

        assertFalse(harness.appState.settings.value.onboarded)
        harness.waitForText("Your phone, with an agent in it.")
        for (tag in listOf("setup_step_01", "setup_step_02", "setup_step_03", "setup_step_04")) {
            assertTrue("missing setup step $tag", harness.hasTag(tag))
        }
        for (tag in listOf(
            "setup_step_icon_01",
            "setup_step_icon_02",
            "setup_step_icon_03",
            "setup_step_icon_04",
        )) {
            assertTrue("missing setup status icon $tag", harness.hasTag(tag))
        }
        assertTrue(harness.hasTag("setup_start"))
        assertTrue(harness.hasTag("setup_skip"))
        assertTrue(harness.hasAnyText("Connect a model"))
        assertTrue(harness.hasAnyText("All files access"))
        assertTrue(harness.hasAnyText("Screen control"))
        assertTrue(harness.hasAnyText("Photos and notifications"))
        assertTrue(harness.hasAnyText("Open settings"))

        // Step 01 opens Settings; Back returns to setup without onboarding.
        harness.clickTag("setup_step_action_01", scroll = true)
        harness.waitForTag("settings_screen")
        assertTrue(harness.hasTag("category_model"))
        harness.clickContentDescription("Back")
        harness.waitForTag("setup_screen")
        assertTrue(harness.hasTag("setup_start"))
        assertFalse(harness.appState.settings.value.onboarded)

        // Start marks onboarded and shows the chat composer.
        harness.clickTag("setup_start", scroll = true)
        harness.waitForTag("chat_root")
        harness.waitForTagGone("setup_screen")
        composeRule.waitUntil(10_000) { harness.appState.settings.value.onboarded }
        UiAutomatorHelpers.waitAndDismissSystemPermissionDialog(timeoutMs = 1_500)
        assertTrue(harness.hasTag("composer_card"))
        assertTrue(harness.hasTag("chat_input"))
    }

    @Test
    fun configuredKeyShowsConfiguredEditAndSkipOpensChat() {
        showFreshSetup(apiKey = "fake-key")
        harness.waitForText("Configured · edit")

        harness.clickTag("setup_step_action_01", scroll = true)
        harness.waitForTag("settings_screen")
        harness.clickContentDescription("Back")
        harness.waitForTag("setup_screen")

        harness.clickTag("setup_skip", scroll = true)
        harness.waitForTag("chat_root")
        harness.waitForTagGone("setup_screen")
        composeRule.waitUntil(10_000) { harness.appState.settings.value.onboarded }
        UiAutomatorHelpers.waitAndDismissSystemPermissionDialog(timeoutMs = 1_500)
        assertTrue(harness.hasTag("chat_input"))
        assertFalse(
            composeRule.onAllNodesWithTag("setup_screen").fetchSemanticsNodes().isNotEmpty(),
        )
    }
}
