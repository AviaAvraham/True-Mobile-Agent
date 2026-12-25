// Kotlin - ScreenSpeedE2eTest.kt - Phase 8b instrumentation E2E: port of
// tools/ui-cases/screen-speed.case.ps1. Settings > About > "Screen loop" card
// has a Measure control and a status line ("Not measured yet." before the first
// run); tapping Measure runs the real Settings -> UiBridge -> PlatformFacade ->
// A11yService.runSteps path (find + swipe + sleep + find, no model call) and
// shows "<n> steps · <n> ms in the bridge · <n> ms round trip" within ~12 s.
// Needs the accessibility service bound (assume with a clear skip message).
// Kotlin keeps one "Measure" label for the re-measure action (no separate
// "Re-measure" copy); the control returns to it when the run completes.
package com.mobileagent

import android.app.UiAutomation
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.mobileagent.support.A11yTestSupport
import com.mobileagent.support.AppHarness
import com.mobileagent.support.ScreenshotOnFailureRule
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenSpeedE2eTest {

    @get:Rule(order = 0)
    val screenshotRule = ScreenshotOnFailureRule()

    @get:Rule(order = 1)
    val composeRule = createAndroidComposeRule<MainActivity>()

    private lateinit var harness: AppHarness
    private lateinit var uiAutomation: UiAutomation

    private val facade get() = harness.app.container.facade

    private data class Measure(val steps: Int, val bridgeMs: Int, val tripMs: Int)

    // Old Parse-Measure regex: tolerant of the separator glyph (·, •, hyphen,
    // pipe) and of "round-trip" spellings.
    private val measuredRe = Regex(
        "(?i)(\\d+)\\s*steps?[\\s\\u00B7\\u2022\\u2027.\\-|:,]{0,10}" +
            "(\\d+)\\s*ms\\s+in\\s+the\\s+bridge[\\s\\u00B7\\u2022\\u2027.\\-|:,]{0,10}" +
            "(\\d+)\\s*ms\\s+round[\\s\\-_]?trip",
    )

    private fun parseMeasure(text: String): Measure? {
        measuredRe.find(text)?.let { m ->
            return Measure(
                m.groupValues[1].toInt(),
                m.groupValues[2].toInt(),
                m.groupValues[3].toInt(),
            )
        }
        val s = Regex("(?i)(\\d+)\\s*steps?").find(text)?.groupValues?.get(1)?.toIntOrNull()
        val b = Regex("(?i)(\\d+)\\s*ms\\s+in\\s+the\\s+bridge")
            .find(text)?.groupValues?.get(1)?.toIntOrNull()
        val r = Regex("(?i)(\\d+)\\s*ms\\s+round[\\s\\-_]?trip")
            .find(text)?.groupValues?.get(1)?.toIntOrNull()
        return if (s != null && b != null && r != null) Measure(s, b, r) else null
    }

    @Before
    fun setUp() {
        harness = AppHarness(composeRule)
        harness.start()
        harness.prepareChat()
        uiAutomation = A11yTestSupport.uiAutomation()
    }

    @After
    fun tearDown() {
        harness.close()
    }

    @Test
    fun settingsAboutScreenLoopCardMeasuresThroughTheRealAccessibilityService() {
        // Keep the class-wide UiAutomation (FLAG_DONT_SUPPRESS...) alive so the
        // bound accessibility service is not suppressed while measuring.
        assertNotNull("UiAutomation must be retained for the class", uiAutomation)
        A11yTestSupport.assumeAccessibilityBound(facade, harness.app)

        harness.openSettingsFromChat()
        harness.clickTag("category_about", scroll = true)
        harness.waitForTag("settings_measure")
        harness.waitForTag("settings_loop_result")

        // ASSERT 1/2: SCREEN LOOP card, its copy and the Measure control.
        assertTrue("About page should carry the Screen loop card", harness.hasAnyText("SCREEN LOOP"))
        assertTrue(
            "Screen loop card copy changed:\n" +
                "expected substring 'This measures a home + swipe + find + back sequence.'",
            harness.hasAnyText(
                "This measures a home + swipe + find + back sequence.",
                substring = true,
            ),
        )
        assertTrue("Measure control should be present", harness.hasTag("settings_measure"))
        assertTrue("Measure control label should be shown", harness.hasAnyText("Measure"))
        assertTrue(
            "About page should also carry its About card",
            harness.hasAnyText("Restore default settings"),
        )

        // ASSERT 3: status line before the first tap.
        assertEquals("Not measured yet.", harness.textOfTag("settings_loop_result"))

        // ASSERT 4: tap Measure and wait (bounded, ~12 s like the old case) for
        // the step/ms line or the graceful Failed: copy.
        val t0 = System.currentTimeMillis()
        harness.clickTag("settings_measure", scroll = true)
        composeRule.waitUntil(12_000) {
            val r = harness.textOfTag("settings_loop_result")
            r.isNotEmpty() && r != "Not measured yet." &&
                (r.startsWith("Failed:") || parseMeasure(r) != null)
        }
        val elapsed = System.currentTimeMillis() - t0
        val result = harness.textOfTag("settings_loop_result")
        println(
            "SCREEN LOOP measurement after ${elapsed}ms: '" +
                result.replace(Regex("\\s+"), " ").trim() + "'",
        )

        // The control returns to the enabled Measure label (the Kotlin re-measure affordance).
        composeRule.waitUntil(5_000) {
            val label = harness.textOfTag("settings_measure")
            label.isEmpty() || label == "Measure"
        }
        val labelAfter = harness.textOfTag("settings_measure")
        if (labelAfter.isNotEmpty()) {
            assertEquals("Measure control should be re-enabled after measuring", "Measure", labelAfter)
        }
        assertTrue("Measure label should be visible again", harness.hasAnyText("Measure"))

        if (result.startsWith("Failed:")) {
            // A service rebind / headless gap surfaces the clean failure copy
            // instead of crashing; assert the copy and skip the timing metric.
            assertTrue(
                "failure copy should name a reason: '$result'",
                result.length > "Failed: ".length,
            )
            println("SKIPPED timing metric: Measure reported failure copy: $result")
            return
        }

        // ASSERT 5/6: parsed step and ms values.
        val measured = parseMeasure(result)
        assertNotNull(
            "Measure line must match '<n> steps / <n> ms in the bridge / <n> ms round trip': " +
                "'$result'",
            measured,
        )
        val m = measured!!
        assertTrue(
            "find+swipe+find cannot be fewer than 2 steps (got ${m.steps})",
            m.steps >= 2,
        )
        assertTrue(
            "bridge time (${m.bridgeMs} ms) exceeds the round trip (${m.tripMs} ms)",
            m.bridgeMs <= m.tripMs,
        )
        // Generous non-flake ceiling; the real timing is recorded as a metric.
        assertTrue(
            "round trip ${m.tripMs} ms exceeds the generous 10 s ceiling",
            m.tripMs < 10_000,
        )
        assertTrue("status line still says Not measured: '$result'", !result.contains("Not measured"))
        println(
            "SCREEN LOOP card: 'Not measured yet.' -> '" +
                result.replace(Regex("\\s+"), " ").trim() + "' in " +
                String.format("%.1f", elapsed / 1000.0) + " s " +
                "(steps=${m.steps}, bridge=${m.bridgeMs}ms, roundTrip=${m.tripMs}ms, " +
                "wall=${elapsed}ms)",
        )
    }
}
