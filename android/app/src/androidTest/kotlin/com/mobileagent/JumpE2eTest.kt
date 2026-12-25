// Kotlin - JumpE2eTest.kt - instrumentation E2E: JumpToBottom (port of
// tools/ui-cases/jump.case.ps1): the "latest" pill is absent at the bottom,
// appears after scrolling away, and returns the newest message when tapped.
package com.mobileagent

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.mobileagent.support.AppHarness
import com.mobileagent.support.ScreenshotOnFailureRule
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class JumpE2eTest {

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
    }

    @After
    fun tearDown() {
        harness.close()
    }

    private fun longReply(sentinel: String): String {
        val paragraphs = (1..16).joinToString("\n\n") {
            "Paragraph $it of the long scripted reply used to make the transcript scroll."
        }
        return "$paragraphs\n\n$sentinel"
    }

    private fun swipeOlder() {
        composeRule.onNodeWithTag("message_list").performTouchInput {
            swipe(
                start = Offset(width * 0.5f, height * 0.30f),
                end = Offset(width * 0.5f, height * 0.70f),
                durationMillis = 320,
            )
        }
        composeRule.waitForIdle()
    }

    @Test
    fun latestPillAbsentAtBottomAppearsWhenScrolledUpAndJumpsBack() {
        val sentinels = listOf(
            "alpha newest sentinel",
            "bravo newest sentinel",
            "charlie newest sentinel",
        )
        sentinels.forEachIndexed { index, sentinel ->
            harness.queueTurn(text = longReply(sentinel), stream = false)
            harness.sendPrompt("Jump prompt ${index + 1}")
            harness.waitForText(sentinel, timeoutMs = 30_000)
            harness.waitForSendIdle(30_000)
        }
        harness.waitForText(sentinels.last())

        // Settle at the bottom using the app's own pill if it is momentarily up.
        var settleTaps = 0
        while (harness.hasTag("jump_to_bottom") && settleTaps < 4) {
            harness.clickTag("jump_to_bottom")
            composeRule.waitForIdle()
            settleTaps++
        }
        assertFalse(
            "the latest control must be absent while the transcript is at the bottom",
            harness.hasTag("jump_to_bottom"),
        )
        composeRule.onNodeWithText(sentinels.last()).assertIsDisplayed()

        // Swipe toward older messages until the pill appears.
        var swipes = 0
        while (!harness.hasTag("jump_to_bottom") && swipes < 6) {
            swipeOlder()
            swipes++
        }
        harness.waitForTag("jump_to_bottom", 5_000)
        assertEquals(
            "Jump to latest",
            harness.contentDescriptionOfTag("jump_to_bottom"),
        )

        // Tapping it returns the newest message to view and hides the pill.
        harness.clickTag("jump_to_bottom")
        harness.waitForTagGone("jump_to_bottom", 10_000)
        composeRule.onNodeWithText(sentinels.last()).assertIsDisplayed()
        assertFalse(
            "the latest control should disappear after jumping to the newest message",
            harness.hasTag("jump_to_bottom"),
        )
        assertTrue(harness.hasTag("message_list"))
    }
}
