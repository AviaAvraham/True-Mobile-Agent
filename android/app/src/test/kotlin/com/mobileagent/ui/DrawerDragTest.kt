// Kotlin - ui/DrawerDragTest.kt - ported from test/drawer_drag_test.dart
// Compose expression of the full-surface drawer drag with a pure state model.
package com.mobileagent.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.dp
import com.mobileagent.ui.theme.AppPalette
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w800dp-h600dp-mdpi")
class DrawerDragTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Composable
    private fun Harness(
        state: AppDrawerState,
        content: @Composable () -> Unit = {
            Box(Modifier.fillMaxSize().background(Color.Black))
        },
    ) {
        TestHarness {
            Box(Modifier.fillMaxSize().testTag("drawer_root")) {
                AppDrawerLayout(
                    state = state,
                    drawerContent = {
                        Box(
                            Modifier
                                .fillMaxSize()
                                .background(AppPalette.panel)
                                .testTag("drawer_content"),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text("Chats")
                        }
                    },
                    content = content,
                )
            }
        }
    }

    private fun swipeRoot(startX: Float, startY: Float, dx: Float, dy: Float, ms: Long = 100) {
        composeRule.onNodeWithTag("drawer_root").performTouchInput {
            swipe(
                start = Offset(startX, startY),
                end = Offset(startX + dx, startY + dy),
                durationMillis = ms,
            )
        }
        composeRule.waitForIdle()
    }

    @Test
    fun rightwardFlingStartedMidSurfaceOpensTheDrawer() {
        val state = AppDrawerState()
        composeRule.setContent { Harness(state) }
        swipeRoot(480f, 300f, 120f, 0f)
        assertTrue(state.isOpen)
        composeRule.onNodeWithTag("drawer_content").assertExists()
    }

    @Test
    fun rightwardFlingStartedAtLeftEdgeStillOpensIt() {
        val state = AppDrawerState()
        composeRule.setContent { Harness(state) }
        swipeRoot(8f, 400f, 120f, 0f)
        assertTrue(state.isOpen)
    }

    @Test
    fun rightwardSwipeOverVerticallyScrollableContentOpensTheDrawer() {
        val state = AppDrawerState()
        composeRule.setContent {
            Harness(state) {
                androidx.compose.foundation.layout.Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(androidx.compose.foundation.rememberScrollState()),
                ) {
                    Box(Modifier.fillMaxWidth().height(1200.dp))
                }
            }
        }
        swipeRoot(200f, 400f, 180f, 0f, ms = 120)
        assertTrue(state.isOpen)
    }

    @Test
    fun horizontalDragClaimedByChildDoesNotOpenDrawer() {
        val state = AppDrawerState()
        composeRule.setContent {
            Harness(state) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .testTag("child_consumer")
                        .pointerInput(Unit) {
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false)
                                while (true) {
                                    val event = awaitPointerEvent()
                                    val change = event.changes
                                        .firstOrNull { it.id == down.id } ?: break
                                    if (!change.pressed) break
                                    change.consume()
                                }
                            }
                        },
                )
            }
        }
        swipeRoot(200f, 400f, 180f, 0f, ms = 120)
        assertFalse(state.isOpen)
    }

    @Test
    fun leftwardFlingOnClosedSurfaceDoesNothing() {
        val state = AppDrawerState()
        composeRule.setContent { Harness(state) }
        swipeRoot(300f, 400f, -120f, 0f)
        assertFalse(state.isOpen)
        composeRule.onNodeWithTag("drawer_content").assertDoesNotExist()
    }

    @Test
    fun shorterSwipeOpensByDistanceOrModestFling() {
        val byDistance = AppDrawerState().apply {
            width = 304f
            onDragBy(100f)
            onDragEnd(0f)
        }
        assertTrue(byDistance.isOpen)

        val byFling = AppDrawerState().apply {
            width = 304f
            onDragBy(20f)
            onDragEnd(350f)
        }
        assertTrue(byFling.isOpen)

        val tooShort = AppDrawerState().apply {
            width = 304f
            onDragBy(80f)
            onDragEnd(0f)
        }
        assertFalse(tooShort.isOpen)
    }

    @Test
    fun slowShortDragFollowsFingerThenSnapsClosed() {
        // Finger-follow state: a 90px drag moves the sheet without opening it.
        val model = AppDrawerState()
        model.width = 304f
        model.onDragBy(30f)
        model.onDragBy(30f)
        model.onDragBy(30f)
        assertTrue(model.offset > 45f)
        assertTrue(model.offset < model.width)
        model.onDragEnd(0f)
        assertFalse(model.isOpen)

        val state = AppDrawerState()
        composeRule.setContent { Harness(state) }
        composeRule.onNodeWithTag("drawer_root").performTouchInput {
            down(Offset(200f, 400f))
            moveBy(Offset(30f, 0f), delayMillis = 16)
            moveBy(Offset(30f, 0f), delayMillis = 16)
            moveBy(Offset(30f, 0f), delayMillis = 16)
            advanceEventTime(400)
            up()
        }
        composeRule.waitForIdle()
        assertFalse(state.isOpen)
        composeRule.onNodeWithTag("drawer_content").assertDoesNotExist()
    }

    @Test
    fun slowDragPastHalfOpensByDistanceWithoutFling() {
        val state = AppDrawerState()
        composeRule.setContent { Harness(state) }
        composeRule.onNodeWithTag("drawer_root").performTouchInput {
            down(Offset(60f, 400f))
            moveBy(Offset(70f, 0f), delayMillis = 40)
            moveBy(Offset(70f, 0f), delayMillis = 40)
            moveBy(Offset(70f, 0f), delayMillis = 40)
            advanceEventTime(400)
            up()
        }
        composeRule.waitForIdle()
        assertTrue(state.isOpen)
        assertEquals(state.width, state.offset, 0.01f)
        composeRule.onNodeWithTag("drawer_content").assertExists()
    }

    @Test
    fun verticalFlingScrollsAndNeverOpensTheDrawer() {
        val state = AppDrawerState()
        val listState = LazyListState()
        composeRule.setContent {
            Harness(state) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize().testTag("drawer_scroll_list"),
                ) {
                    items(80) { index ->
                        Box(Modifier.fillMaxWidth().height(60.dp)) {
                            Text("row $index")
                        }
                    }
                }
            }
        }
        composeRule.onNodeWithTag("drawer_scroll_list").performTouchInput {
            swipe(start = Offset(200f, 400f), end = Offset(200f, 0f), durationMillis = 100)
        }
        composeRule.waitForIdle()
        assertFalse(state.isOpen)
        assertTrue(
            "firstVisible=${listState.firstVisibleItemIndex} offset=${listState.firstVisibleItemScrollOffset}",
            listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 0,
        )
    }

    @Test
    fun tapsOnMessageActionsInsideTheSurfaceAreNotSwallowed() {
        val state = AppDrawerState()
        var tapped = 0
        composeRule.setContent {
            Harness(state) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .clickable { tapped++ }
                        .testTag("surface_tap"),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("tap target")
                }
            }
        }
        composeRule.onNodeWithTag("surface_tap").performClick()
        composeRule.waitForIdle()
        assertEquals(1, tapped)
        assertFalse(state.isOpen)
    }

    @Test
    fun leftwardDragOnOpenDrawerClosesIt() {
        val state = AppDrawerState()
        composeRule.setContent { Harness(state) }
        composeRule.runOnIdle { state.open() }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("drawer_content").assertExists()
        assertTrue(state.isOpen)
        swipeRoot(180f, 300f, -120f, 0f)
        assertFalse(state.isOpen)
        composeRule.onNodeWithTag("drawer_content").assertDoesNotExist()
    }

    @Test
    fun stateModelSnapRulesUseDistanceAndVelocity() {
        val state = AppDrawerState()
        state.width = 304f
        state.onDragBy(90f)
        state.onDragEnd(0f)
        assertFalse(state.isOpen)
        state.onDragBy(210f)
        state.onDragEnd(0f)
        assertTrue(state.isOpen)
        state.onDragBy(-40f)
        state.onDragEnd(-900f)
        assertFalse(state.isOpen)
        state.onDragBy(0f)
        state.onDragEnd(900f)
        assertTrue(state.isOpen)
    }
}
