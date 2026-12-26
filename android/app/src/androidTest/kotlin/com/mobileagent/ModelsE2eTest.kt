// Kotlin - ModelsE2eTest.kt - instrumentation E2E: ModelSheet (port of
// tools/ui-cases/models.case.ps1 against the scripted /models catalog):
// chat-only rows, counts/Free filter, search, effort override, selection.
package com.mobileagent

import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.mobileagent.model.effortLabel
import com.mobileagent.support.AppHarness
import com.mobileagent.support.FAKE_MODELS_CATALOG_JSON
import com.mobileagent.support.ScreenshotOnFailureRule
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ModelsE2eTest {

    @get:Rule(order = 0)
    val screenshotRule = ScreenshotOnFailureRule()

    @get:Rule(order = 1)
    val composeRule = createAndroidComposeRule<MainActivity>()

    private lateinit var harness: AppHarness

    @Before
    fun setUp() {
        harness = AppHarness(composeRule)
        harness.start()
        harness.prepareChat()
        harness.forceLoadCatalog(FAKE_MODELS_CATALOG_JSON)
        composeRule.waitUntil(15_000) { harness.appState.catalog.value.isNotEmpty() }
        harness.seedSettings {
            it.copyWith(
                model = "glm-5.3-flash",
                recentModels = emptyList(),
                effortByModel = emptyMap(),
            )
        }
    }

    @After
    fun tearDown() {
        harness.close()
    }

    @Test
    fun sheetShowsChatCapableRowsCountsAndFreeFilter() {
        harness.openModelSheetFromChip()
        harness.waitForText("Select model")

        assertEquals(
            "3 of 3 · 2 free · OpenCode Go",
            harness.textOfTag("model_sheet_subtitle"),
        )
        for (id in listOf("glm-5.3-flash", "muse-ember-1.1-free", "beam-contributor")) {
            assertTrue("chat model row missing: $id", harness.hasTag("model_row_$id"))
        }
        assertFalse(harness.hasTag("model_row_text-embedding-3-small"))
        assertFalse(harness.hasTag("model_row_jev-1.14"))
        assertTrue(harness.hasAnyText("FREE"))
        assertTrue(harness.hasAnyText("TRAINS"))

        // Free filter shows only FREE-badged rows and reports the count.
        // beam-contributor costs 0, so it is FREE alongside muse-ember.
        harness.clickTag("model_sheet_free_filter")
        harness.waitForTagGone("model_row_glm-5.3-flash")
        assertTrue(harness.hasTag("model_row_muse-ember-1.1-free"))
        assertTrue(harness.hasTag("model_row_beam-contributor"))
        assertTrue(harness.hasAnyText("Free (2)"))
        assertEquals(
            "2 of 3 · 2 free · OpenCode Go",
            harness.textOfTag("model_sheet_subtitle"),
        )
        harness.clickTag("model_sheet_free_filter")
        harness.waitForTag("model_row_glm-5.3-flash")

        // Search narrows rows live.
        composeRule.onNodeWithTag("model_sheet_search").performTextInput("muse")
        harness.waitForTagGone("model_row_glm-5.3-flash")
        assertTrue(harness.hasTag("model_row_muse-ember-1.1-free"))
        assertEquals(
            "1 of 3 · 2 free · OpenCode Go",
            harness.textOfTag("model_sheet_subtitle"),
        )
        composeRule.onNodeWithTag("model_sheet_search").performTextReplacement("zzz")
        harness.waitForTag("model_sheet_empty")
        composeRule.onNodeWithTag("model_sheet_search").performTextReplacement("")
        harness.waitForTag("model_row_glm-5.3-flash")
    }

    @Test
    fun effortOverrideAndSelectionWriteSettingsAndUpdateChip() {
        harness.openModelSheetFromChip()
        harness.waitForText("Select model")

        // Effort chip lives on the effort-capable row.
        assertTrue(harness.hasTag("model_effort_glm-5.3-flash"))
        assertFalse(harness.hasTag("model_effort_muse-ember-1.1-free"))
        harness.clickTag("model_effort_glm-5.3-flash")
        harness.waitForTag("effort_menu")
        for (option in listOf("effort_option_max", "effort_option_high", "effort_option_low", "effort_option_default")) {
            assertTrue("effort menu missing $option", harness.hasTag(option))
        }
        harness.clickTag("effort_option_high")
        composeRule.waitUntil(10_000) {
            harness.appState.settings.value.effortByModel["glm-5.3-flash"] == "high"
        }
        composeRule.waitUntil(10_000) {
            harness.contentDescriptionOfTag("model_effort_glm-5.3-flash") ==
                "Effort: ${effortLabel("high")}"
        }
        assertEquals(
            "Effort: ${effortLabel("high")}",
            harness.contentDescriptionOfTag("model_effort_glm-5.3-flash"),
        )

        // Default clears the override.
        harness.clickTag("model_effort_glm-5.3-flash")
        harness.waitForTag("effort_menu")
        harness.clickTag("effort_option_default")
        composeRule.waitUntil(10_000) {
            harness.appState.settings.value.effortByModel["glm-5.3-flash"] == null
        }
        assertNull(harness.appState.settings.value.effortByModel["glm-5.3-flash"])

        // Picking a row updates settings, recents and the composer chip, then closes.
        harness.clickTag("model_row_muse-ember-1.1-free")
        harness.waitForTagGone("model_sheet")
        composeRule.waitUntil(10_000) {
            harness.appState.settings.value.model == "muse-ember-1.1-free"
        }
        assertEquals(
            "muse-ember-1.1-free",
            harness.appState.settings.value.recentModels.firstOrNull(),
        )
        composeRule.waitUntil(10_000) {
            harness.contentDescriptionOfTag("model_chip") == "Model: Muse Ember"
        }
    }
}
