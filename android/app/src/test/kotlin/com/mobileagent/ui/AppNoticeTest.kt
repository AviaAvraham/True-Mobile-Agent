// Kotlin - ui/AppNoticeTest.kt - tap/swipe dismissal, replace-in-place,
// semantics/min-touch-target, nested provider reuse, and link-failure notices.
package com.mobileagent.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.unit.dp
import com.mobileagent.ui.theme.AppTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
    fun tapAnywhereDismissesNoticeAndExposesLiveRegionAndTouchTarget() {
        val notices = AppNoticeState()
        composeRule.setContent {
            TestHarness {
                ProvideAppNotice(state = notices) {}
            }
        }
        composeRule.runOnIdle { notices.show("Memory saved", tone = AppNoticeTone.SUCCESS) }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Memory saved").assertIsDisplayed()
        composeRule.onNodeWithTag("app_notice").assertHeightIsAtLeast(48.dp)
        assertEquals(
            LiveRegionMode.Polite,
            composeRule.onNodeWithTag("app_notice").fetchSemanticsNode()
                .config[SemanticsProperties.LiveRegion],
        )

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
    fun autoDismissRespectsToneDefaultsAndErrorUsesAssertiveLiveRegion() {
        val notices = AppNoticeState()
        composeRule.setContent {
            TestHarness {
                ProvideAppNotice(state = notices) {}
            }
        }

        // Error tone announces assertively, stays visible past 4s, and dismisses after 6s.
        composeRule.runOnIdle { notices.show("Grant failed: denied", tone = AppNoticeTone.ERROR) }
        composeRule.waitForIdle()
        assertEquals(
            LiveRegionMode.Assertive,
            composeRule.onNodeWithTag("app_notice").fetchSemanticsNode()
                .config[SemanticsProperties.LiveRegion],
        )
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
    fun nestedProvideAppNoticeReusesRootHostWithoutStackingHosts() {
        val rootNotices = AppNoticeState()
        composeRule.setContent {
            AppTheme {
                Box(Modifier.fillMaxSize()) {
                    ProvideAppNotice(state = rootNotices) {
                        ProvideAppNotice {
                            val nested = LocalAppNotice.current!!
                            LaunchedEffect(Unit) {
                                nested.show("From nested screen")
                            }
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()
        assertEquals("From nested screen", rootNotices.entry?.message)
        composeRule.onAllNodesWithTag("app_notice").assertCountEquals(1)
        composeRule.onNodeWithText("From nested screen").assertIsDisplayed()
    }

    @Test
    fun openExternalUrlSurfacesSpecificMessageFallbackAndIgnoresCancellation() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val notices = AppNoticeState()

        // Cancellation must not flash an error notice.
        launchOpenExternalUrl(scope, notices, "https://example.com") {
            throw CancellationException("disposed")
        }
        assertNull(notices.entry)

        // Specific facade error message is preserved.
        launchOpenExternalUrl(scope, notices, "https://example.com") {
            throw IllegalArgumentException("No browser can open that link.")
        }
        assertEquals("No browser can open that link.", notices.entry?.message)
        assertEquals(AppNoticeTone.ERROR, notices.entry?.tone)

        // Blank message falls back to generic copy, including via MarkdownView.
        composeRule.setContent {
            TestHarness {
                MarkdownView(
                    text = "[Open](https://example.com)",
                    onOpenLink = { throw IllegalStateException("") },
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Open").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Could not open that link").assertIsDisplayed()
    }
}
