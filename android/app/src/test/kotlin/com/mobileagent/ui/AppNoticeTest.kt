// Kotlin - ui/AppNoticeTest.kt - tap/swipe dismissal, replace-in-place, and
// tone-based auto-dismiss durations for floating bottom notices.
package com.mobileagent.ui

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w480dp-h1000dp-mdpi")
class AppNoticeTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun tapAnywhereDismissesNoticeImmediately() {
        val notices = AppNoticeState()
        composeRule.setContent {
            TestHarness {
                ProvideAppNotice(state = notices) {}
            }
        }
        composeRule.runOnIdle { notices.show("Memory saved", tone = AppNoticeTone.SUCCESS) }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Memory saved").assertIsDisplayed()

        composeRule.onNodeWithTag("app_notice").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Memory saved").assertDoesNotExist()
    }

    @Test
    fun swipeDownDismissesNotice() {
        val notices = AppNoticeState()
        composeRule.setContent {
            TestHarness {
                ProvideAppNotice(state = notices) {}
            }
        }
        composeRule.runOnIdle { notices.show("Settings restored to defaults") }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Settings restored to defaults").assertIsDisplayed()

        composeRule.onNodeWithTag("app_notice").performTouchInput { swipeDown() }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Settings restored to defaults").assertDoesNotExist()
    }

    @Test
    fun newNoticeReplacesCurrentWithoutStackingAndResetsTimer() {
        val notices = AppNoticeState()
        composeRule.setContent {
            TestHarness {
                ProvideAppNotice(state = notices) {}
            }
        }
        composeRule.runOnIdle { notices.show("First notice") }
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(3_000)

        composeRule.runOnIdle { notices.show("Second notice") }
        composeRule.waitForIdle()
        composeRule.onAllNodesWithTag("app_notice").assertCountEquals(1)
        composeRule.onNodeWithText("First notice").assertDoesNotExist()
        composeRule.onNodeWithText("Second notice").assertIsDisplayed()

        // First notice's remaining 1s would have expired here, but timer reset for Second.
        composeRule.mainClock.advanceTimeBy(2_000)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Second notice").assertIsDisplayed()

        composeRule.mainClock.advanceTimeBy(2_500)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Second notice").assertDoesNotExist()
    }

    @Test
    fun autoDismissRespectsToneDefaultsAndCustomCopyDuration() {
        val notices = AppNoticeState()
        composeRule.setContent {
            TestHarness {
                ProvideAppNotice(state = notices) {}
            }
        }

        // Error tone stays visible past 4s and auto-dismisses after 6s.
        composeRule.runOnIdle { notices.show("Grant failed: denied", tone = AppNoticeTone.ERROR) }
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(4_500)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Grant failed: denied").assertIsDisplayed()

        composeRule.mainClock.advanceTimeBy(2_000)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Grant failed: denied").assertDoesNotExist()

        // Copy override dismisses after 900 ms.
        composeRule.runOnIdle {
            notices.show("Copied", durationMs = APP_NOTICE_COPY_DURATION_MS)
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Copied").assertIsDisplayed()
        composeRule.mainClock.advanceTimeBy(1_200)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Copied").assertDoesNotExist()
    }

    @Test
    fun markdownBrokenLinkShowsErrorNotice() {
        composeRule.setContent {
            TestHarness {
                MarkdownView(
                    text = "[Open](https://example.com)",
                    onOpenLink = { throw IllegalStateException("no browser") },
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Open").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Could not open that link").assertIsDisplayed()
    }
}
