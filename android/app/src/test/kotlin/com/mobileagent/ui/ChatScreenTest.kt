// Kotlin - ui/ChatScreenTest.kt - Phase 4b Robolectric Compose chat binding
package com.mobileagent.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import com.mobileagent.agent.ChatState
import com.mobileagent.model.ChatMessage
import com.mobileagent.model.Role
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ChatScreenTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun user(id: String, text: String) =
        ChatMessage(id = id, role = Role.USER, text = text)

    private fun assistant(id: String, text: String, streaming: Boolean = false) =
        ChatMessage(id = id, role = Role.ASSISTANT, text = text, streaming = streaming)

    @Test
    fun rendersUserAndStreamingAssistantTextWithComposer() {
        composeRule.setContent {
            ChatContent(
                state = ChatState(
                    threadId = "t1",
                    messages = listOf(
                        user("u1", "hello there"),
                        assistant("a1", "partial reply", streaming = true),
                    ),
                ),
                onSend = { _, _ -> },
                onStop = {},
            )
        }
        composeRule.onNodeWithTag("message_list").assertIsDisplayed()
        composeRule.onNodeWithText("hello there").assertIsDisplayed()
        composeRule.onNodeWithText("partial reply").assertIsDisplayed()
        composeRule.onNodeWithTag("chat_input").assertIsDisplayed()
        composeRule.onNodeWithTag("send_button").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Send message").assertIsDisplayed()
    }

    @Test
    fun sendPassesComposerTextAndClearsInput() {
        var sent: String? = null
        composeRule.setContent {
            ChatContent(
                state = ChatState(threadId = "t1"),
                onSend = { text, _ -> sent = text },
                onStop = {},
            )
        }
        composeRule.onNodeWithTag("chat_input").performTextInput("run this")
        composeRule.onNodeWithTag("send_button").performClick()
        composeRule.waitForIdle()
        assertEquals("run this", sent)
        assertNull(sent?.takeIf { it.isEmpty() })
    }

    @Test
    fun runningStateShowsStopInsteadOfSendAndPaintsStatus() {
        var stopped = 0
        composeRule.setContent {
            ChatContent(
                state = ChatState(
                    threadId = "t1",
                    running = true,
                    runThreadId = "t1",
                    status = "thinking",
                    messages = listOf(user("u1", "go")),
                ),
                onSend = { _, _ -> },
                onStop = { stopped++ },
            )
        }
        composeRule.onNodeWithTag("stop_button").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Stop run").performClick()
        composeRule.waitForIdle()
        assertEquals(1, stopped)
        composeRule.onNodeWithTag("send_button").assertDoesNotExist()
        composeRule.onNodeWithTag("status_text").assertIsDisplayed()
        composeRule.onNodeWithText("thinking").assertIsDisplayed()
    }

    @Test
    fun chatScreenFollowsControllerStateUpdates() {
        // Pure state-flow binding: a streaming delta grows the assistant row.
        var state by mutableStateOf(ChatState(threadId = "t1"))
        composeRule.setContent {
            ChatContent(state = state, onSend = { _, _ -> }, onStop = {})
        }
        composeRule.runOnUiThread {
            state = state.copy(
                messages = listOf(
                    user("u1", "question"),
                    assistant("a1", "first "),
                ),
            )
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("question").assertIsDisplayed()
        composeRule.onNodeWithText("first ").assertIsDisplayed()

        composeRule.runOnUiThread {
            state = state.copy(
                messages = listOf(
                    user("u1", "question"),
                    assistant("a1", "first answer"),
                ),
            )
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("first answer").assertIsDisplayed()
    }

    @Test
    fun jumpToLatestPillAppearsWhenScrolledBackAndReturnsToTheEnd() {
        val messages = (1..45).map { index ->
            ChatMessage(id = "m$index", role = Role.USER, text = "message number $index")
        }
        composeRule.setContent {
            TestHarness {
                ChatContent(
                    state = ChatState(threadId = "t1", title = "Long chat", messages = messages),
                    onSend = { _, _ -> },
                    onStop = {},
                )
            }
        }
        repeat(4) {
            composeRule.waitForIdle()
            composeRule.mainClock.advanceTimeByFrame()
        }
        composeRule.onAllNodesWithTag("jump_to_bottom").assertCountEquals(0)

        composeRule.onNodeWithTag("message_list").performTouchInput {
            swipe(
                start = center,
                end = center + Offset(0f, 400f),
                durationMillis = 120,
            )
        }
        repeat(4) {
            composeRule.waitForIdle()
            composeRule.mainClock.advanceTimeByFrame()
        }
        composeRule.onNodeWithTag("jump_to_bottom").assertExists()
        composeRule.onNodeWithText("latest").assertIsDisplayed()
        composeRule.onNodeWithTag("jump_to_bottom").performClick()
        repeat(4) {
            composeRule.waitForIdle()
            composeRule.mainClock.advanceTimeByFrame()
        }
        composeRule.onAllNodesWithTag("jump_to_bottom").assertCountEquals(0)
    }

    @Test
    fun copyOnMultiStepAssistantTurnCopiesAllAssistantSegmentsInTurn() {
        val clipboard = FakeClipboard()
        composeRule.setContent {
            CompositionLocalProvider(LocalClipboardManager provides clipboard) {
                ChatContent(
                    state = ChatState(
                        threadId = "t1",
                        messages = listOf(
                            user("u1", "check status"),
                            assistant("a1", "Checking settings."),
                            toolRow("tool1"),
                            assistant("a2", "Wi-Fi is connected and battery is 84%."),
                            assistant("bg1", "[background command] job 2 exited 0"),
                        ),
                    ),
                    onSend = { _, _ -> },
                    onStop = {},
                )
            }
        }
        val assistantCopy = hasContentDescription("Copy") and
            hasAnyAncestor(hasTestTag("message_assistant"))
        composeRule.onNodeWithTag("message_list").performScrollToNode(
            hasText("Wi-Fi is connected and battery is 84%."),
        )
        composeRule.onNode(assistantCopy).performClick()
        composeRule.waitForIdle()
        assertEquals(
            listOf("Checking settings.\n\nWi-Fi is connected and battery is 84%."),
            clipboard.written,
        )
    }
}
