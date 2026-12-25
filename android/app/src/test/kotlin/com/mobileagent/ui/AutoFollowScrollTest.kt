// Kotlin - ui/AutoFollowScrollTest.kt - ported from test/auto_follow_test.dart
package com.mobileagent.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w600dp-h900dp-mdpi")
class AutoFollowScrollTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val density: Float get() = composeRule.density.density

    @Composable
    private fun Transcript(
        listState: LazyListState,
        contentSize: Int,
        tailHeight: Dp,
        height: Dp,
    ) {
        TestHarness {
            Box(Modifier.size(width = 400.dp, height = height).testTag("af_root")) {
                AutoFollowScroll(
                    listState = listState,
                    conversationId = "thread",
                    contentSize = contentSize,
                ) {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize().testTag("af_list"),
                    ) {
                        items(30) { index ->
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .height(if (index == 29) tailHeight else 60.dp),
                            ) {
                                Text(if (index == 29) "streamed token" else "row $index")
                            }
                        }
                    }
                }
            }
        }
    }

    private fun settle(frames: Int = 4) {
        composeRule.waitForIdle()
        repeat(frames) {
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.waitForIdle()
        }
    }

    private fun scrollOffsetPx(state: LazyListState): Float {
        val first = state.layoutInfo.visibleItemsInfo.firstOrNull() ?: return 0f
        val itemStart = first.index * 60f * density
        return itemStart - first.offset
    }

    private fun maxExtentPx(tailDp: Float, heightDp: Float): Float =
        (29 * 60f + tailDp - heightDp) * density

    private fun dragList(dyDp: Float) {
        composeRule.onNodeWithTag("af_list").performTouchInput {
            val start = center
            swipe(
                start = start,
                end = start + Offset(0f, dyDp * density),
                durationMillis = 100,
            )
        }
        settle()
    }

    private fun assertClose(expected: Float, actual: Float, tolerancePx: Float = 1.5f) {
        assertTrue("expected $expected actual $actual", abs(expected - actual) <= tolerancePx)
    }

    @Test
    fun userDragUpStopsFollowAndAStreamedTokenKeepsTheOffset() {
        val listState = LazyListState()
        var contentSize by mutableStateOf(1)
        var tailHeight by mutableStateOf(60.dp)
        composeRule.setContent {
            Transcript(listState, contentSize, tailHeight, 400.dp)
        }
        settle()
        assertClose(maxExtentPx(60f, 400f), scrollOffsetPx(listState))

        dragList(160f)
        val maxBefore = maxExtentPx(60f, 400f)
        assertTrue(
            "offset=${scrollOffsetPx(listState)} max=$maxBefore",
            scrollOffsetPx(listState) < maxBefore - 32f * density,
        )
        val readingOffset = scrollOffsetPx(listState)

        composeRule.runOnUiThread {
            contentSize = 2
            tailHeight = 180.dp
        }
        settle()
        assertClose(readingOffset, scrollOffsetPx(listState), 0.5f)
    }

    @Test
    fun returningToTheEndReEnablesFollowForAppendedContent() {
        val listState = LazyListState()
        var contentSize by mutableStateOf(1)
        var tailHeight by mutableStateOf(60.dp)
        composeRule.setContent {
            Transcript(listState, contentSize, tailHeight, 400.dp)
        }
        settle()
        dragList(180f)
        assertTrue(
            scrollOffsetPx(listState) < maxExtentPx(60f, 400f) - 32f * density,
        )

        dragList(-500f)
        assertClose(maxExtentPx(60f, 400f), scrollOffsetPx(listState))

        composeRule.runOnUiThread {
            contentSize = 2
            tailHeight = 180.dp
        }
        settle()
        assertClose(maxExtentPx(180f, 400f), scrollOffsetPx(listState))
    }

    @Test
    fun expandedContentGrowthDoesNotSnapOnTheNextToolCall() {
        val listState = LazyListState()
        var contentSize by mutableStateOf(1)
        var tailHeight by mutableStateOf(60.dp)
        composeRule.setContent {
            Transcript(listState, contentSize, tailHeight, 400.dp)
        }
        settle()
        assertClose(maxExtentPx(60f, 400f), scrollOffsetPx(listState))

        // Expanding a tool group grows the list without changing contentSize.
        composeRule.runOnUiThread { tailHeight = 600.dp }
        settle()
        val readingOffset = scrollOffsetPx(listState)
        assertTrue(
            maxExtentPx(600f, 400f) - readingOffset > 32f * density,
        )

        // A new tool call arrives: growth must not yank the expanded view down.
        composeRule.runOnUiThread {
            contentSize = 2
            tailHeight = 660.dp
        }
        settle()
        assertClose(readingOffset, scrollOffsetPx(listState), 0.5f)
    }

    @Test
    fun nearTheEndButBeyond32PxDoesNotSnapOnNewContent() {
        val listState = LazyListState()
        var contentSize by mutableStateOf(1)
        var tailHeight by mutableStateOf(60.dp)
        composeRule.setContent {
            Transcript(listState, contentSize, tailHeight, 400.dp)
        }
        settle()
        dragList(75f)
        val readingOffset = scrollOffsetPx(listState)
        val distance = maxExtentPx(60f, 400f) - readingOffset
        assertTrue("distance=$distance", distance > 32f * density)
        assertTrue("distance=$distance", distance < 180f * density)

        composeRule.runOnUiThread {
            contentSize = 2
            tailHeight = 180.dp
        }
        settle()
        assertClose(readingOffset, scrollOffsetPx(listState), 0.5f)
    }

    @Test
    fun keyboardShrinkKeepsFollowForTheNextStreamedToken() {
        val listState = LazyListState()
        var contentSize by mutableStateOf(1)
        var tailHeight by mutableStateOf(60.dp)
        var height by mutableStateOf(400.dp)
        composeRule.setContent {
            Transcript(listState, contentSize, tailHeight, height)
        }
        settle()
        assertClose(maxExtentPx(60f, 400f), scrollOffsetPx(listState))

        composeRule.runOnUiThread { height = 250.dp }
        settle()

        composeRule.runOnUiThread {
            contentSize = 2
            tailHeight = 180.dp
        }
        settle()
        assertClose(maxExtentPx(180f, 250f), scrollOffsetPx(listState))
    }

    @Test
    fun jumpPillHiddenAtEndAndShownWhenScrolledBack() {
        val listState = LazyListState()
        composeRule.setContent {
            Transcript(listState, 1, 60.dp, 400.dp)
        }
        settle()
        assertTrue(!shouldShowJumpPill(listState, 32f * density, 240f * density))
        dragList(160f)
        assertTrue(shouldShowJumpPill(listState, 32f * density, 240f * density))
    }
}
