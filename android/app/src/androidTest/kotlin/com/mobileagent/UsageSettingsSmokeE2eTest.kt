// Kotlin - UsageSettingsSmokeE2eTest.kt - instrumentation E2E smoke: Settings
// categories/About and the Usage route's static provider note (no live quota
// network request; the fake endpoint only serves /models and chat).
package com.mobileagent

import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.mobileagent.support.AppHarness
import com.mobileagent.support.ScreenshotOnFailureRule
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class UsageSettingsSmokeE2eTest {

    @get:Rule(order = 0)
    val screenshotRule = ScreenshotOnFailureRule()

    @get:Rule(order = 1)
    val composeRule = createAndroidComposeRule<MainActivity>()

    private lateinit var harness: AppHarness

    @Before
    fun setUp() {
        harness = AppHarness(composeRule)
        harness.start()
        // "custom" has no quota endpoint, so the Usage screen never calls out.
        harness.prepareChat(provider = "custom")
    }

    @After
    fun tearDown() {
        harness.close()
    }

    @Test
    fun settingsOpensWithFiveCategoriesModelPageAndAbout() {
        harness.openSettingsFromChat()
        harness.waitForTag("settings_screen")
        for (tag in listOf(
            "category_model",
            "category_behaviour",
            "category_phone_access",
            "category_connections",
            "category_about",
        )) {
            assertTrue("settings missing $tag", harness.hasTag(tag))
        }
        for (label in listOf("Model", "Behaviour", "Phone access", "Connections", "About")) {
            assertTrue("settings missing category $label", harness.hasAnyText(label))
        }

        harness.clickTag("category_model")
        harness.waitForTag("settings_base_url")
        assertTrue(harness.hasTag("settings_usage_button"))
        assertTrue(harness.hasTag("provider_opencode"))
        assertTrue(harness.hasTag("provider_custom"))
        harness.clickContentDescription("Back")
        harness.waitForTag("category_behaviour")

        harness.clickTag("category_about")
        harness.waitForTag("settings_tools_line")
        assertTrue(harness.hasTag("settings_overrides_line"))
        assertTrue(harness.hasTag("settings_restore_defaults"))
        harness.clickContentDescription("Back")
        harness.waitForTag("category_model")
        harness.clickContentDescription("Back")
        harness.waitForTag("chat_root")
    }

    @Test
    fun usageRouteShowsProviderNoteFromMenuAndFromSettings() {
        val note = "Custom has no usage endpoint — only OpenCode Go reports quota."

        harness.openMoreMenu()
        harness.clickText("Usage")
        harness.waitForTag("usage_screen")
        harness.waitForText(note)
        assertFalse(
            "unsupported provider must not render quota bars/windows",
            harness.hasAnyText("Rolling"),
        )
        assertFalse(harness.hasTag("usage_pull_refresh"))
        harness.clickContentDescription("Back")
        harness.waitForTag("chat_root")

        harness.openSettingsFromChat()
        harness.clickTag("category_model")
        harness.waitForTag("settings_usage_button")
        harness.clickTag("settings_usage_button")
        harness.waitForTag("usage_screen")
        harness.waitForText(note)
        harness.clickContentDescription("Back")
        harness.waitForTag("settings_screen")
        harness.waitForTagGone("usage_screen")
        harness.pressBack()
        harness.waitForTag("chat_root")
    }
}
