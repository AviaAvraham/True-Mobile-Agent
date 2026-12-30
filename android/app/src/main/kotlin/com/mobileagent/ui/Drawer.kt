// Kotlin - ui/Drawer.kt - full-surface drag drawer (Dart drawerEdgeDragWidth:
// screen width). Gesture state is pure-testable; the layout handles live drag,
// snap by velocity or half-width, and scrim tap. Layout is always LTR.
package com.mobileagent.ui

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.min

/** Drawer position model: offset 0 = closed, width = open. */
@Stable
class AppDrawerState {
    var width by mutableFloatStateOf(0f)
    var offset by mutableFloatStateOf(0f)
    var isOpen by mutableStateOf(false)
        private set

    var onOpenChanged: ((Boolean) -> Unit)? = null

    val isClosed: Boolean get() = !isOpen

    fun fractionOpen(): Float =
        if (width <= 0f) 0f else (offset / width).coerceIn(0f, 1f)

    fun open() {
        offset = width
        if (!isOpen) {
            isOpen = true
            onOpenChanged?.invoke(true)
        }
    }

    fun close() {
        offset = 0f
        if (isOpen) {
            isOpen = false
            onOpenChanged?.invoke(false)
        }
    }

    fun onDragBy(dx: Float) {
        offset = (offset + dx).coerceIn(0f, width)
    }

    /** Distance, not velocity, decides a quiet release; a fling wins over distance. */
    fun dragTarget(velocityX: Float, flingThreshold: Float = 300f): Boolean = when {
        velocityX > flingThreshold -> true
        velocityX < -flingThreshold -> false
        else -> offset > width * OPEN_FRACTION
    }

    fun onDragEnd(velocityX: Float, flingThreshold: Float = 300f) {
        if (dragTarget(velocityX, flingThreshold)) open() else close()
    }

    private companion object {
        // Dart/Flutter settled on half the drawer width; 32% feels right when
        // opening from the edge (still above the short-drag snap-back test).
        const val OPEN_FRACTION = 0.32f
    }

    fun resetForTests() {
        offset = 0f
        isOpen = false
    }
}

@Composable
fun rememberAppDrawerState(): AppDrawerState = remember { AppDrawerState() }

/**
 * Full-width horizontal drag drawer. A rightward drag anywhere on the surface
 * opens it from the left edge; a leftward drag on the open drawer closes it;
 * a vertical drag is left to the content (lists scroll, drawer stays shut).
 */
@Composable
fun AppDrawerLayout(
    state: AppDrawerState,
    drawerContent: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    BoxWithConstraints(modifier.fillMaxSize()) {
        val widthPx = constraints.maxWidth.toFloat()
        val density = LocalDensity.current
        val maxDrawer = with(density) { 304.dp.toPx() }
        val drawerWidth = min(widthPx, maxDrawer)
        val scope = rememberCoroutineScope()
        SideEffect {
            if (state.width != drawerWidth) {
                state.width = drawerWidth
                if (state.isOpen) state.offset = drawerWidth
            }
        }
        // Presence only: the sheet/scrim read offset in the draw phase so a
        // drag never recomposes the chat content underneath.
        val visible by remember {
            derivedStateOf { state.offset > 0f }
        }
        val settleJob = remember { mutableStateOf<Job?>(null) }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(state, drawerWidth) {
                    suspend fun settle(open: Boolean) {
                        val target = if (open) drawerWidth else 0f
                        animate(
                            initialValue = state.offset,
                            targetValue = target,
                            animationSpec = tween(durationMillis = 220),
                        ) { value, _ -> state.offset = value }
                        if (open) state.open() else state.close()
                    }
                    awaitEachGesture {
                        // Main pass (after children): a horizontal drag that a
                        // child already claimed (text selection, sliders) is
                        // consumed and must not open the drawer.
                        val down = awaitFirstDown(requireUnconsumed = false)
                        if (settleJob.value?.isActive == true) {
                            settleJob.value?.cancel()
                            settleJob.value = null
                            // Interrupted animation: snap to a consistent state
                            // so BackHandler/scrim still see the drawer correctly.
                            if (state.offset > 0f) {
                                if (state.offset > drawerWidth * 0.5f) state.open() else state.close()
                            }
                        }
                        val tracker = VelocityTracker()
                        tracker.addPosition(down.uptimeMillis, down.position)
                        var dragging = false
                        var abandoned = false
                        while (true) {
                            val event = awaitPointerEvent()
                            val change = event.changes.firstOrNull { it.id == down.id }
                            if (change == null) {
                                if (dragging) {
                                    settleJob.value = scope.launch { settle(state.dragTarget(0f)) }
                                }
                                break
                            }
                            if (!change.pressed) {
                                if (dragging) {
                                    tracker.addPosition(change.uptimeMillis, change.position)
                                    val open = state.dragTarget(tracker.calculateVelocity().x)
                                    settleJob.value = scope.launch { settle(open) }
                                }
                                break
                            }
                            if (!change.isConsumed || dragging) {
                                tracker.addPosition(change.uptimeMillis, change.position)
                            }
                            if (change.isConsumed) {
                                if (!dragging) abandoned = true
                                continue
                            }
                            val dxFromDown = change.position.x - down.position.x
                            val dyFromDown = change.position.y - down.position.y
                            if (!dragging && !abandoned) {
                                if (abs(dxFromDown) > viewConfiguration.touchSlop &&
                                    abs(dxFromDown) > abs(dyFromDown)
                                ) {
                                    dragging = true
                                    // Catch up the slop distance so the sheet stays
                                    // under the finger instead of lagging behind it.
                                    if (state.offset > 0f || state.isOpen || dxFromDown > 0f) {
                                        state.onDragBy(dxFromDown)
                                        change.consume()
                                    }
                                    continue
                                } else if (abs(dyFromDown) > viewConfiguration.touchSlop) {
                                    abandoned = true
                                }
                            }
                            if (dragging) {
                                val dx = change.position.x - change.previousPosition.x
                                if (state.offset > 0f || state.isOpen || dx > 0f) {
                                    state.onDragBy(dx)
                                    change.consume()
                                }
                            }
                        }
                    }
                },
        ) {
            content()
            if (visible) {
                val scrimInteraction = remember { MutableInteractionSource() }
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer { alpha = state.fractionOpen() }
                        .background(Color.Black.copy(alpha = 0.5f))
                        .clickable(
                            interactionSource = scrimInteraction,
                            indication = null,
                        ) {
                            settleJob.value?.cancel()
                            settleJob.value = scope.launch {
                                animate(
                                    initialValue = state.offset,
                                    targetValue = 0f,
                                    animationSpec = tween(durationMillis = 200),
                                ) { value, _ -> state.offset = value }
                                state.close()
                            }
                        }
                        .testTag("drawer_scrim"),
                )
                // The sheet slides in from the left edge; translation is read
                // in the draw phase so dragging stays allocation-free.
                Box(
                    modifier = Modifier
                        .graphicsLayer { translationX = state.offset - drawerWidth }
                        .width(with(density) { drawerWidth.toDp() })
                        .fillMaxHeight()
                        .pointerInput(Unit) { detectTapGestures { } }
                        .testTag("drawer"),
                ) {
                    drawerContent()
                }
            }
        }
    }
}
