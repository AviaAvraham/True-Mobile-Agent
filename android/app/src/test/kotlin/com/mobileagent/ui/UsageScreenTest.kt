// Kotlin - ui/UsageScreenTest.kt - Phase 7d port of test/usage_test.dart
// widget cases (lines 257-456) + the deferred `usageFillColor` threshold case.
package com.mobileagent.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import com.mobileagent.model.DeviceUsage
import com.mobileagent.model.GoUsage
import com.mobileagent.model.GoUsageResult
import com.mobileagent.model.Settings
import com.mobileagent.model.UsageWindow
import com.mobileagent.ui.theme.AppPalette
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Duration
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w480dp-h800dp-mdpi")
class UsageScreenTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val fixedNow: Instant = Instant.parse("2026-12-03T13:00:00Z")

    @Before
    fun setUp() {
        AppPalette.resetAccent()
        appOrientation.setter = {}
    }

    private fun opencode(): Settings = Settings(
        provider = "opencode",
        baseUrl = "https://opencode.ai/inference/go/openai/v1",
        apiKey = "test-key",
        model = "qwen3.8-flash",
    )

    private fun sampleUsage(): GoUsage = GoUsage(
        rolling = UsageWindow(
            percent = 31,
            status = "ok",
            resetsAt = fixedNow.plus(Duration.ofHours(6).plusMinutes(5)),
        ),
        weekly = UsageWindow(
            percent = 71,
            status = "ok",
            resetsAt = fixedNow.plus(Duration.ofDays(3)),
        ),
        monthly = UsageWindow(
            percent = 38,
            status = "ok",
            resetsAt = fixedNow.plus(Duration.ofDays(19)),
        ),
        fetchedAt = fixedNow,
    )

    private fun setContent(content: @Composable () -> Unit) {
        composeRule.setContent { TestHarness { content() } }
    }

    private fun textMatching(regex: Regex): SemanticsMatcher =
        SemanticsMatcher("text matches ${regex.pattern}") { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.any { regex.matches(it.text) } == true
        }

    private fun fillOf(tag: String) =
        composeRule.onNodeWithTag(tag).fetchSemanticsNode().config[UsageFillColorKey]

    @Test
    fun thresholdColoursAccentUnder75DangerFrom75Up() {
        assertEquals(AppPalette.accent, usageFillColor(0))
        assertEquals(AppPalette.accent, usageFillColor(74))
        assertEquals(AppPalette.danger, usageFillColor(75))
        assertEquals(AppPalette.danger, usageFillColor(90))
        assertEquals(AppPalette.danger, usageFillColor(100))
    }

    @Test
    fun screenRendersTheThreeWindows() {
        setContent {
            UsageScreen(
                settings = opencode(),
                fetcher = { _, _ -> GoUsageResult.ok(sampleUsage()) },
                deviceUsage = { DeviceUsage() },
                now = { fixedNow },
            )
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Rolling").assertIsDisplayed()
        composeRule.onNodeWithText("Weekly").assertIsDisplayed()
        composeRule.onNodeWithText("Monthly").assertIsDisplayed()
        composeRule.onNodeWithText("31%").assertExists()
        composeRule.onNodeWithText("71%").assertExists()
        composeRule.onNodeWithText("38%").assertExists()
        composeRule.onNodeWithText("resets in 6h").assertExists()
        composeRule.onAllNodes(textMatching(Regex("^resets \\w{3} \\d{2} \\w{3}$")))
            .assertCountEquals(2)
        composeRule.onAllNodes(textMatching(Regex("^Updated \\d{2}:\\d{2}$")))
            .assertCountEquals(1)
        composeRule.onNodeWithTag("usage_pull_refresh").assertExists()
    }

    @Test
    fun barFillRecoloursAtThe75PercentThreshold() {
        val usage = GoUsage(
            rolling = UsageWindow(percent = 74, status = "ok", resetsAt = fixedNow),
            weekly = UsageWindow(percent = 75, status = "ok", resetsAt = fixedNow),
            monthly = UsageWindow(percent = 90, status = "ok", resetsAt = fixedNow),
            fetchedAt = fixedNow,
        )
        setContent {
            UsageScreen(
                settings = opencode(),
                fetcher = { _, _ -> GoUsageResult.ok(usage) },
                deviceUsage = { DeviceUsage() },
                now = { fixedNow },
            )
        }
        composeRule.waitForIdle()

        // The percent label and the bar fill share usageFillColor.
        assertEquals(AppPalette.accent, fillOf("usage_percent_Rolling"))
        assertEquals(AppPalette.danger, fillOf("usage_percent_Weekly"))
        assertEquals(AppPalette.danger, fillOf("usage_percent_Monthly"))
        assertEquals(AppPalette.accent, fillOf("usage_bar_Rolling"))
        assertEquals(AppPalette.danger, fillOf("usage_bar_Weekly"))
        assertEquals(AppPalette.danger, fillOf("usage_bar_Monthly"))
        composeRule.onNodeWithText("74%").assertExists()
        composeRule.onNodeWithText("75%").assertExists()
        composeRule.onNodeWithText("90%").assertExists()

        val barRanges = listOf("usage_bar_Rolling", "usage_bar_Weekly", "usage_bar_Monthly")
            .map { composeRule.onNodeWithTag(it).fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo] }
        assertTrue(barRanges.any { kotlin.math.abs(it.current - 0.74f) < 1e-4f })
        assertTrue(barRanges.any { kotlin.math.abs(it.current - 0.75f) < 1e-4f })
        assertTrue(barRanges.any { kotlin.math.abs(it.current - 0.90f) < 1e-4f })
    }

    @Test
    fun failingEndpointShowsUsageUnavailableAndNoBars() {
        setContent {
            UsageScreen(
                settings = opencode(),
                fetcher = { _, _ -> GoUsageResult.failed("HTTP 503") },
                deviceUsage = { DeviceUsage() },
                now = { fixedNow },
            )
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Usage unavailable").assertExists()
        composeRule.onAllNodes(textMatching(Regex("^HTTP 503$"))).assertCountEquals(1)
        composeRule.onNodeWithText("Rolling").assertDoesNotExist()
        composeRule.onAllNodes(SemanticsMatcher.keyIsDefined(UsageFillColorKey))
            .assertCountEquals(0)
    }

    @Test
    fun providerWithoutEndpointGetsOneLineAndNoBars() {
        val settings = Settings(
            provider = "groq",
            baseUrl = "https://api.groq.com/openai/v1",
            apiKey = "gsk_test",
        )
        setContent {
            UsageScreen(
                settings = settings,
                deviceUsage = { DeviceUsage() },
                now = { fixedNow },
            )
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Groq has no usage endpoint — only OpenCode Go reports quota.")
            .assertExists()
        composeRule.onNodeWithText("Rolling").assertDoesNotExist()
        composeRule.onAllNodes(SemanticsMatcher.keyIsDefined(UsageFillColorKey))
            .assertCountEquals(0)
    }

    @Test
    fun deviceCardSitsAboveTheThreeQuotaBars() {
        setContent {
            UsageScreen(
                settings = opencode(),
                fetcher = { _, _ -> GoUsageResult.ok(sampleUsage()) },
                deviceUsage = {
                    DeviceUsage(
                        turns = 12,
                        prompt = 214000,
                        completion = 12400,
                        cached = 198000,
                        listCost = 0.04307,
                    )
                },
                now = { fixedNow },
            )
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("This device").assertExists()
        composeRule.onNodeWithText("214k in · 198k cached (93%) · 12.4k out").assertExists()
        composeRule.onNodeWithText("list cost \$0.0431").assertExists()
        // Geometry, not tree order: the card precedes the Rolling row.
        val card = composeRule.onNodeWithText("This device").fetchSemanticsNode().boundsInRoot.top
        val rolling = composeRule.onNodeWithText("Rolling").fetchSemanticsNode().boundsInRoot.top
        assertTrue("card top $card should be above rolling top $rolling", card < rolling)
    }

    @Test
    fun deviceCardOmitsPercentAndCostLineWhenNothingCachedOrBilled() {
        val second = mutableStateOf(false)
        setContent {
            if (second.value) {
                UsageScreen(
                    settings = opencode(),
                    fetcher = { _, _ -> GoUsageResult.ok(sampleUsage()) },
                    deviceUsage = { DeviceUsage() },
                    now = { fixedNow },
                )
            } else {
                UsageScreen(
                    settings = opencode(),
                    fetcher = { _, _ -> GoUsageResult.ok(sampleUsage()) },
                    deviceUsage = { DeviceUsage(turns = 3, prompt = 500, completion = 50) },
                    now = { fixedNow },
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("This device").assertExists()
        composeRule.onNodeWithText("500 in · 0 cached · 50 out").assertExists()
        composeRule.onNodeWithText("list cost", substring = true).assertDoesNotExist()

        // No stored usage at all: no card. Unmount first so state cannot leak.
        second.value = true
        composeRule.waitForIdle()
        composeRule.onNodeWithText("This device").assertDoesNotExist()
    }

    @Test
    fun pullToRefreshForcesASecondFetch() {
        var calls = 0
        val forces = mutableListOf<Boolean>()
        setContent {
            UsageScreen(
                settings = opencode(),
                fetcher = { _, force ->
                    calls++
                    forces.add(force)
                    GoUsageResult.ok(sampleUsage())
                },
                deviceUsage = { DeviceUsage() },
                now = { fixedNow },
            )
        }
        composeRule.waitForIdle()
        assertEquals(1, calls)
        assertEquals(listOf(false), forces)

        composeRule.onNodeWithTag("usage_pull_refresh").performTouchInput { swipeDown() }
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(1_000)
        composeRule.waitForIdle()

        assertEquals(2, calls)
        assertEquals(listOf(false, true), forces)
        composeRule.onNodeWithText("31%").assertExists()
    }
}
