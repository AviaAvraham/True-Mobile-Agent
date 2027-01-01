// Kotlin - ui/ChatScreenTest.kt - Phase 4b Robolectric Compose chat binding
package com.mobileagent.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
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
        composeRule.onNodeWithTag("audio_mode_button").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Audio mode").assertIsDisplayed()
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
    fun speakActionTogglesActiveReplyAndSurfacesNoticeOnTtsError() {
        var activeId by mutableStateOf<String?>(null)
        var failNext = false
        composeRule.setContent {
            ChatContent(
                state = ChatState(
                    threadId = "t1",
                    messages = listOf(
                        user("u1", "hi"),
                        assistant("a1", "Hello back!", streaming = false),
                    ),
                ),
                speakingMessageId = activeId,
                onSend = { _, _ -> },
                onStop = {},
                onToggleSpeak = { msg ->
                    if (failNext) throw IllegalStateException("No TTS engine.")
                    activeId = if (activeId == msg.id) null else msg.id
                },
            )
        }
        composeRule.onNodeWithContentDescription("Speak").performClick()
        composeRule.waitForIdle()
        assertEquals("a1", activeId)
        composeRule.onNodeWithContentDescription("Stop speaking").assertIsDisplayed()

        composeRule.onNodeWithContentDescription("Stop speaking").performClick()
        composeRule.waitForIdle()
        assertNull(activeId)
        composeRule.onNodeWithContentDescription("Speak").assertIsDisplayed()

        failNext = true
        composeRule.onNodeWithContentDescription("Speak").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Could not speak: No TTS engine.").assertIsDisplayed()
    }

    @Test
    fun audioModeBarShowsPhaseAndExitsOnCloseTap() {
        var active by mutableStateOf(true)
        var phase by mutableStateOf(com.mobileagent.agent.AudioModePhase.LISTENING)
        composeRule.setContent {
            ChatContent(
                state = ChatState(threadId = "t1"),
                audioMode = active,
                audioPhase = phase,
                onSend = { _, _ -> },
                onStop = {},
                onToggleAudioMode = { active = !active },
                onExitAudioMode = { active = false },
            )
        }
        composeRule.onNodeWithTag("audio_mode_bar").assertIsDisplayed()
        val phaseNode = composeRule.onNodeWithText("Audio mode · Listening…")
        phaseNode.assertIsDisplayed()
        assertEquals(
            androidx.compose.ui.semantics.LiveRegionMode.Polite,
            phaseNode.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.LiveRegion],
        )
        val closeSize = composeRule.onNodeWithTag("audio_mode_close").fetchSemanticsNode().size
        org.junit.Assert.assertTrue("Close button must meet 48dp touch target: $closeSize", closeSize.width >= 48 && closeSize.height >= 48)
        composeRule.onNodeWithTag("mic_button").assertIsNotEnabled()

        phase = com.mobileagent.agent.AudioModePhase.SPEAKING
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Audio mode · Speaking…").assertIsDisplayed()

        composeRule.onNodeWithTag("audio_mode_close").performClick()
        composeRule.waitForIdle()
        composeRule.onAllNodesWithTag("audio_mode_bar").assertCountEquals(0)
        composeRule.onNodeWithTag("mic_button").assertIsEnabled()
    }
}
