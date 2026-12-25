// Kotlin - ui/AutoFollowScroll.kt - transcript auto-follow (Dart
// AutoFollowScroll + jump-to-bottom pill logic)
package com.mobileagent.ui

import android.annotation.SuppressLint
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlin.math.abs

/** Pixel distance from the current scroll position to the transcript end;
 * 0 when the last item is not yet visible (so at-end tests can short-circuit
 * with canScrollForward). */
fun distanceToEndPx(listState: LazyListState): Float {
    val info = listState.layoutInfo
    if (info.totalItemsCount == 0) return 0f
    val last = info.visibleItemsInfo.lastOrNull() ?: return Float.MAX_VALUE
    if (last.index != info.totalItemsCount - 1) return Float.MAX_VALUE
    val contentEnd = last.offset + last.size + info.afterContentPadding
    return (contentEnd - info.viewportEndOffset).coerceAtLeast(0).toFloat()
}

fun isAtEnd(listState: LazyListState, thresholdPx: Float): Boolean {
    val info = listState.layoutInfo
    if (info.totalItemsCount == 0) return true
    val last = info.visibleItemsInfo.lastOrNull() ?: return true
    if (last.index != info.totalItemsCount - 1) return false
    val contentEnd = last.offset + last.size + info.afterContentPadding
    return contentEnd <= info.viewportEndOffset + thresholdPx
}

/** Pill visibility: away from the bottom, and the transcript is long enough to
 * scroll (Dart: maxScrollExtent > 240). */
fun shouldShowJumpPill(listState: LazyListState, thresholdPx: Float, minRangePx: Float): Boolean {
    if (isAtEnd(listState, thresholdPx)) return false
    val info = listState.layoutInfo
    if (info.totalItemsCount == 0) return false
    val last = info.visibleItemsInfo.lastOrNull()
    val maxExtent = if (last != null && last.index == info.totalItemsCount - 1) {
        val scroll = info.visibleItemsInfo.firstOrNull()?.let { first ->
            first.offset.toFloat()
        } ?: 0f
        val contentEnd = last.offset + last.size + info.afterContentPadding
        val fromStart = -scroll + (contentEnd - info.viewportEndOffset)
        fromStart
    } else {
        // The end is not visible, so there is at least a viewport of content
        // left; treat as long when the viewport is meaningful.
        Float.MAX_VALUE
    }
    return maxExtent > minRangePx
}

/**
 * Keeps a transcript pinned only while the user is at its end. Content changes
 * schedule a post-frame jump; rebuilding by itself never scrolls. A downward
 * user drag drops follow immediately; returning within 32 px arms it again.
 */
@SuppressLint("FrequentlyChangedStateReadInComposition")
@Composable
fun AutoFollowScroll(
    listState: LazyListState,
    conversationId: Any,
    contentSize: Int,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val density = LocalDensity.current
    val endThreshold = with(density) { 32.dp.toPx() }
    val follow = remember { mutableStateOf(true) }
    var lastContentSize by remember { mutableIntStateOf(contentSize) }
    var lastConversation by remember { mutableStateOf(conversationId) }
    var initialized by remember { mutableStateOf(false) }
    var jumpTrigger by remember { mutableIntStateOf(0) }

    // Pre-growth layout read: this reflects the scroll position before the
    // new content is measured. (Reading layoutInfo here is deliberate; the
    // value is only consumed by the contentSize effect below.)
    val atEndBeforeGrowth = isAtEnd(listState, endThreshold)
    val viewportHeight = listState.layoutInfo.viewportSize.height
    var lastViewport by remember { mutableIntStateOf(viewportHeight) }

    suspend fun jumpToEnd() {
        withFrameNanos { }
        // The count read right after one frame can still predate rows that
        // were appended in the same frame; scrollToItem clamps or misses the
        // true last row then, which would leave follow disarmed on the next
        // growth. Re-read after the scroll until the tail really is at end.
        var guard = 0
        while (guard++ < 4) {
            val total = listState.layoutInfo.totalItemsCount
            if (total <= 0) {
                withFrameNanos { }
                continue
            }
            if (isAtEnd(listState, endThreshold)) return
            listState.scrollToItem(total - 1, Int.MAX_VALUE)
            withFrameNanos { }
            if (listState.layoutInfo.totalItemsCount == total &&
                isAtEnd(listState, endThreshold)
            ) {
                return
            }
        }
    }

    LaunchedEffect(contentSize, conversationId) {
        val changedConversation = conversationId != lastConversation
        val grew = contentSize > lastContentSize
        lastConversation = conversationId
        lastContentSize = contentSize
        if (!initialized) {
            initialized = true
            if (follow.value) jumpTrigger++
            return@LaunchedEffect
        }
        if (changedConversation) {
            follow.value = true
            jumpTrigger++
            return@LaunchedEffect
        }
        if (!grew) return@LaunchedEffect
        if (!follow.value) return@LaunchedEffect
        if (!atEndBeforeGrowth) {
            follow.value = false
            return@LaunchedEffect
        }
        jumpTrigger++
    }

    LaunchedEffect(jumpTrigger) {
        if (jumpTrigger > 0) jumpToEnd()
    }

    // Viewport resize (keyboard): an armed transcript stays pinned.
    LaunchedEffect(viewportHeight) {
        if (viewportHeight != lastViewport) {
            val previous = lastViewport
            lastViewport = viewportHeight
            if (previous > 0 && viewportHeight > 0 && follow.value) jumpTrigger++
        }
    }

    // Scroll stop at the end re-arms follow (flings, keyboard, wheel . . .).
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress to isAtEnd(listState, endThreshold) }
            .distinctUntilChanged()
            .collect { (scrolling, end) ->
                if (!scrolling && end) follow.value = true
            }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .pointerInput(listState, endThreshold) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    var lastY = down.position.y
                    var dragging = false
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) break
                        val dy = change.position.y - lastY
                        lastY = change.position.y
                        if (!dragging && abs(change.position.y - down.position.y) >
                            viewConfiguration.touchSlop
                        ) {
                            dragging = true
                        }
                        if (dragging && abs(dy) > 0.01f) {
                            if (dy > 0f) {
                                // Finger down: content moves toward the start.
                                follow.value = false
                            } else if (isAtEnd(listState, endThreshold)) {
                                follow.value = true
                            }
                        }
                    }
                    if (dragging) {
                        if (isAtEnd(listState, endThreshold)) follow.value = true
                    }
                }
            },
    ) {
        content()
    }
}
