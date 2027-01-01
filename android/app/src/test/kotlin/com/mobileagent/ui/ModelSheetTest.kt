// Kotlin - ui/ModelSheetTest.kt - model sheet behaviour bound to AppState
// (loading/error/reload, sections, filter/search, selection, effort override).
package com.mobileagent.ui

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import com.mobileagent.agent.AppHarness
import com.mobileagent.agent.MemorySettingsStorage
import com.mobileagent.agent.buildAppHarness
import com.mobileagent.llm.LlmException
import com.mobileagent.model.ModelInfo
import com.mobileagent.model.Settings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w480dp-h800dp-mdpi")
class ModelSheetTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    }

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun settingsStorage(settings: Settings) = MemorySettingsStorage().apply {
        value = settings.toJsonString()
    }

    private fun loadHarness(
        settings: Settings = Settings(onboarded = true, apiKey = "k"),
        models: suspend (Settings) -> List<ModelInfo> = { emptyList() },
    ): AppHarness = buildAppHarness(
        scope = scope,
        settingsStorage = settingsStorage(settings),
        modelsLoader = models,
    ).also { harness ->
        runBlocking { harness.controller.load() }
    }

    private fun showSheet(harness: AppHarness, onDismiss: () -> Unit = {}) {
        composeRule.setContent {
            TestHarness {
                ModelSheet(appState = harness.app, onDismiss = onDismiss)
            }
        }
        composeRule.waitForIdle()
    }

    @Test
    fun loadingShowsSpinnerAndLoadsCatalogOnce() {
        val gate = CompletableDeferred<List<ModelInfo>>()
        var calls = 0
        val harness = buildAppHarness(
            scope = scope,
            settingsStorage = settingsStorage(Settings(onboarded = true)),
            modelsLoader = {
                calls++
                gate.await()
            },
        )
        try {
            runBlocking { harness.controller.load() }
            showSheet(harness)

            composeRule.onNodeWithText("Loading models…").assertExists()
            composeRule.onNodeWithTag("model_sheet_spinner").assertExists()
            assertEquals(1, calls)

            gate.complete(listOf(ModelInfo(id = "reasoner", name = "Reasoner")))
            composeRule.waitUntil(3_000) {
                composeRule.onAllNodesWithText("Reasoner").fetchSemanticsNodes().isNotEmpty()
            }
            composeRule.onNodeWithText("Reasoner").assertIsDisplayed()
            assertEquals(1, calls)
        } finally {
            harness.cleanup()
        }
    }

    @Test
    fun catalogErrorShowsReasonAndReloadForcesFetch() {
        var calls = 0
        var failure: Throwable? = LlmException("catalog down")
        val harness = buildAppHarness(
            scope = scope,
            settingsStorage = settingsStorage(Settings(onboarded = true)),
            modelsLoader = {
                calls++
                failure?.let { throw it }
                listOf(ModelInfo(id = "reasoner", name = "Reasoner"))
            },
        )
        try {
            runBlocking { harness.controller.load() }
            showSheet(harness)

            composeRule.waitUntil(3_000) {
                composeRule.onAllNodesWithText("catalog down").fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(1, calls)

            failure = null
            composeRule.onNodeWithTag("model_sheet_reload").performClick()
            composeRule.waitUntil(3_000) {
                composeRule.onAllNodesWithText("Reasoner").fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(2, calls)
        } finally {
            harness.cleanup()
        }
    }

    @Test
    fun rowsShowRecentAndProviderSectionsWithCountsAndSubtitle() {
        val settings = Settings(
            provider = "opencode",
            model = "reasoner",
            recentModels = listOf("reasoner"),
            effortByModel = mapOf("other" to "low"),
            onboarded = true,
        )
        val catalog = listOf(
            ModelInfo(id = "reasoner", name = "Reasoner", efforts = listOf("max", "high", "low")),
            ModelInfo(id = "other", name = "Other", free = true, efforts = listOf("low", "high")),
            ModelInfo(id = "embed", name = "Embed", kind = "embedding"),
        )
        val harness = loadHarness(settings, models = { catalog })
        try {
            runBlocking { harness.app.loadCatalog(force = true) }
            showSheet(harness)

            composeRule.onNodeWithText("Select model").assertIsDisplayed()
            composeRule.onNodeWithText("2 of 2 · 1 free · OpenCode Go").assertIsDisplayed()
            composeRule.onNodeWithText("Recent (1)").assertIsDisplayed()
            composeRule.onNodeWithText("OpenCode Go (1)").assertIsDisplayed()
            composeRule.onNodeWithText("Reasoner").assertIsDisplayed()
            composeRule.onNodeWithText("Other").assertIsDisplayed()
            // Non-chat models are filtered out; raw ids never render.
            composeRule.onAllNodesWithText("Embed").assertCountEquals(0)
            composeRule.onAllNodesWithText("reasoner").assertCountEquals(0)
            composeRule.onAllNodesWithText("other").assertCountEquals(0)
            // Only the selected row carries the provider subtitle.
            composeRule.onAllNodesWithText("OpenCode Go").assertCountEquals(1)
            composeRule.onNodeWithText("FREE").assertIsDisplayed()
            // Effort trailing text only for effort-capable rows.
            composeRule.onNodeWithText("Default").assertExists()
            composeRule.onNodeWithText("Low").assertExists()
        } finally {
            harness.cleanup()
        }
    }

    @Test
    fun freeFilterAndSearchNarrowTheRows() {
        val catalog = listOf(
            ModelInfo(id = "reasoner", name = "Reasoner", free = true),
            ModelInfo(id = "plain", name = "Plain"),
        )
        val harness = loadHarness(models = { catalog })
        try {
            runBlocking { harness.app.loadCatalog(force = true) }
            showSheet(harness)

            composeRule.onNodeWithTag("model_sheet_free_filter").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithText("1 of 2 · 1 free · OpenCode Go").assertIsDisplayed()
            composeRule.onNodeWithText("Free (1)").assertIsDisplayed()
            composeRule.onNodeWithText("Reasoner").assertIsDisplayed()
            composeRule.onAllNodesWithText("Plain").assertCountEquals(0)

            composeRule.onNodeWithTag("model_sheet_free_filter").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithText("Plain").assertIsDisplayed()

            composeRule.onNodeWithTag("model_sheet_search").performTextInput("plain")
            composeRule.waitForIdle()
            composeRule.onNodeWithText("Plain").assertIsDisplayed()
            composeRule.onAllNodesWithText("Reasoner").assertCountEquals(0)

            composeRule.onNodeWithTag("model_sheet_search").performTextClearance()
            composeRule.onNodeWithTag("model_sheet_search").performTextInput("zzz")
            composeRule.waitForIdle()
            composeRule.onNodeWithText("No models match.").assertIsDisplayed()
        } finally {
            harness.cleanup()
        }
    }

    @Test
    fun selectingModelUpdatesSettingsRecentListAndDismisses() {
        val settings = Settings(
            model = "old",
            recentModels = listOf("r1", "r2", "r3", "r4", "r5", "r6"),
            onboarded = true,
        )
        val catalog = listOf(ModelInfo(id = "reasoner", name = "Reasoner"))
        val harness = loadHarness(settings, models = { catalog })
        try {
            runBlocking { harness.app.loadCatalog(force = true) }
            var dismissed = 0
            composeRule.setContent {
                TestHarness {
                    ModelSheet(appState = harness.app, onDismiss = { dismissed++ })
                }
            }
            composeRule.waitForIdle()

            composeRule.onNodeWithText("Reasoner").performClick()
            composeRule.waitForIdle()

            val saved = harness.app.settings.value
            assertEquals("reasoner", saved.model)
            assertEquals(
                listOf("reasoner", "r1", "r2", "r3", "r4", "r5"),
                saved.recentModels,
            )
            assertEquals(1, dismissed)
        } finally {
            harness.cleanup()
        }
    }

    @Test
    fun effortOverrideRoundTripsThroughSettingsWithEffort() {
        val settings = Settings(
            model = "reasoner",
            effortByModel = mapOf("other" to "low"),
            onboarded = true,
        )
        val catalog = listOf(
            ModelInfo(id = "reasoner", name = "Reasoner", efforts = listOf("max", "high", "low")),
            ModelInfo(id = "other", name = "Other", efforts = listOf("low", "high")),
        )
        val harness = loadHarness(settings, models = { catalog })
        try {
            runBlocking { harness.app.loadCatalog(force = true) }
            showSheet(harness)

            // Default until a level is stored; another model's override is kept.
            composeRule.onNodeWithTag("model_effort_reasoner").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("effort_option_max").assertExists()
            composeRule.onNodeWithTag("effort_option_high").assertExists()
            composeRule.onNodeWithTag("effort_option_low").assertExists()
            composeRule.onNodeWithTag("effort_option_default").assertExists()
            composeRule.onAllNodesWithContentDescription("selected effort").assertCountEquals(1)
            composeRule.onNodeWithTag("effort_option_max").performClick()
            composeRule.waitForIdle()

            var saved = harness.app.settings.value
            assertEquals("max", saved.effortFor("reasoner"))
            assertEquals("low", saved.effortFor("other"))
            composeRule.onNodeWithTag("model_effort_reasoner").assertExists()
            composeRule.onNodeWithContentDescription("Effort: Max").assertExists()

            // Default clears only this model's override.
            composeRule.onNodeWithTag("model_effort_reasoner").performClick()
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("effort_option_default").performClick()
            composeRule.waitForIdle()

            saved = harness.app.settings.value
            assertNull(saved.effortFor("reasoner"))
            assertEquals("low", saved.effortFor("other"))
            composeRule.onNodeWithContentDescription("Effort: Default").assertExists()
            assertTrue(
                composeRule.onAllNodesWithTag("effort_menu").fetchSemanticsNodes().isEmpty(),
            )
        } finally {
            harness.cleanup()
        }
    }

    @Test
    fun largeCatalogComposesLazilyAndScrollsToBottomRow() {
        val catalog = (0 until 350).map { i ->
            val suffix = i.toString().padStart(3, '0')
            ModelInfo(id = "model-$suffix", name = "Model $suffix")
        }
        val settings = Settings(
            model = "model-000",
            recentModels = listOf("model-000"),
            onboarded = true,
        )
        val harness = loadHarness(settings, models = { catalog })
        try {
            runBlocking { harness.app.loadCatalog(force = true) }
            var dismissed = 0
            showSheet(harness, onDismiss = { dismissed++ })

            composeRule.onNodeWithTag("model_sheet_list").assertExists()
            composeRule.onNodeWithText("Recent (1)").assertIsDisplayed()
            composeRule.onNodeWithText("OpenCode Go (349)").assertIsDisplayed()
            // Off-screen tail row is not eagerly composed in a LazyColumn.
            composeRule.onAllNodesWithTag("model_row_model-349").assertCountEquals(0)

            composeRule.onNodeWithTag("model_sheet_list").performScrollToKey("provider:model-349")
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("model_row_model-349").assertIsDisplayed()
            composeRule.onNodeWithTag("model_row_model-349").performClick()
            composeRule.waitForIdle()

            assertEquals("model-349", harness.app.settings.value.model)
            assertEquals(1, dismissed)
        } finally {
            harness.cleanup()
        }
    }
}
