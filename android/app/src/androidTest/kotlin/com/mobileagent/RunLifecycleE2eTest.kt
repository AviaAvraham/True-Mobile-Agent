// Kotlin - RunLifecycleE2eTest.kt - instrumentation E2E: run lifecycle (port of
// tools/ui-cases/run-lifecycle.case.ps1 against FakeLlmServer): streamed reply,
// stop mid-stream, queue-while-running → queued chip → user bubble, edit and
// retry, persisted thread reopen, activity recreation during a live run.
// Overlay/accessibility window assertions belong to Phase 8b.
package com.mobileagent

import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.mobileagent.support.AppHarness
import com.mobileagent.support.ScreenshotOnFailureRule
import com.mobileagent.support.scriptedToolCall
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class RunLifecycleE2eTest {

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

    @Test
    fun streamedReplyThenStopMidStreamReturnsToIdleComposer() {
        // A held scripted stream: Stop run is visible while the reply waits,
        // however slow the emulator's frames are.
        val first = harness.newHold()
        harness.queueTurn(text = "Complete streamed reply", stream = true, holdBeforeHeaders = first)
        harness.sendPrompt("stream a reply")
        harness.waitForTag("stop_button", 60_000)
        assertEquals("Stop run", harness.contentDescriptionOfTag("stop_button"))
        first.countDown()
        harness.waitForAssistantText("Complete streamed reply", timeoutMs = 60_000)
        harness.waitForSendIdle(60_000)
        harness.waitForUserMessageText("stream a reply")
        assertEquals("Audio mode", harness.contentDescriptionOfTag("audio_mode_button"))
        assertFalse(harness.hasTag("stop_button"))
        assertEquals(0, harness.countTag("status_text"))

        // Stop mid-stream: the first content chunk arrives, then the stream is
        // held open until the test has seen the partial text and pressed Stop.
        val midStream = harness.newHold()
        harness.queueTurn(
            text = "Partial stream visible",
            stream = true,
            holdAfterFirstFrame = midStream,
        )
        harness.sendPrompt("stream and stop")
        harness.waitForAssistantText("Partial stream visible", timeoutMs = 60_000)
        harness.waitForTag("stop_button", 60_000)
        harness.clickTag("stop_button")
        harness.waitForSendIdle(60_000)
        assertFalse(harness.appState.running.value)
        assertEquals("Audio mode", harness.contentDescriptionOfTag("audio_mode_button"))
        assertEquals(0, harness.countTag("stop_button"))
        harness.waitForTagGone("status_text", 60_000)
        // The stopped partial output stays in the transcript; nothing is stuck running.
        harness.waitForAssistantText("Partial stream visible")
    }

    @Test
    fun messageSentDuringRunQueuesAsChipThenDeliversAsUserBubble() {
        // The first turn is held before its tool call so the run stays live
        // until the queued message is on the chip, however slow the device.
        val release = harness.newHold()
        harness.queueTurn(
            text = null,
            holdBeforeHeaders = release,
            toolCalls = listOf(scriptedToolCall("wait", """{"seconds":1.0}""")),
        )
        harness.queueTurn(text = "after queued reply", stream = false)
        harness.sendPrompt("first prompt")
        harness.waitForTag("stop_button", 60_000)

        // Queue a second message while the run is still going.
        harness.inputText("QUEUED follow-up")
        harness.waitForTag("send_button", 60_000)
        assertEquals("Queue message", harness.contentDescriptionOfTag("send_button"))
        harness.clickTag("send_button")

        harness.waitForTag("queued_chip_0", 60_000)
        assertTrue(harness.hasAnyText("QUEUED follow-up"))
        assertEquals("the composer must be empty after queueing", "", harness.inputValue())
        assertFalse(
            "a queued message must not appear as a transcript bubble before delivery",
            harness.exists(
                hasText("QUEUED follow-up") and hasAnyAncestor(hasTestTag("message_user")),
            ),
        )
        release.countDown()

        // At the batch boundary the queued text arrives as a normal user bubble.
        harness.waitForUserMessageText("QUEUED follow-up", timeoutMs = 60_000)
        harness.waitForAssistantText("after queued reply", timeoutMs = 60_000)
        harness.waitForSendIdle(60_000)
        harness.waitForTagGone("queued_chip_0", 60_000)
    }

    @Test
    fun editResendsFromAnEarlierMessageAndRetryLastReruns() {
        harness.queueTurn(text = "first answer", stream = false)
        harness.sendPrompt("first prompt")
        harness.waitForAssistantText("first answer", timeoutMs = 30_000)
        harness.waitForSendIdle(30_000)

        // Pencil on the user message opens the edit banner and prefills the composer.
        val userEdit = hasContentDescription("Edit and resend") and
            hasAnyAncestor(hasTestTag("message_user"))
        harness.click(userEdit)
        harness.waitForTag("edit_banner")
        assertEquals("first prompt", harness.inputValue())

        harness.replaceInput("edited prompt")
        harness.queueTurn(text = "edited answer", stream = false)
        harness.sendCurrentInput()
        harness.waitForAssistantText("edited answer", timeoutMs = 30_000)
        harness.waitForSendIdle(30_000)
        harness.waitForTagGone("edit_banner")
        harness.waitForText("edited")
        assertTrue(
            harness.appState.state.value.messages.any { it.text == "edited prompt" && it.edited },
        )
        assertFalse(harness.appState.state.value.messages.any { it.text == "first answer" })

        // retryLast drops the trailing answer and reruns from the trailing user message.
        harness.queueTurn(text = "retried answer", stream = false)
        runBlocking { harness.appState.retryLast() }
        harness.waitForAssistantText("retried answer", timeoutMs = 30_000)
        harness.waitForSendIdle(30_000)
        assertTrue(
            harness.appState.state.value.messages.any { it.text == "retried answer" },
        )
        assertFalse(harness.appState.state.value.messages.any { it.text == "edited answer" })
        harness.waitForUserMessageText("edited prompt")
    }

    @Test
    fun persistedThreadIsReloadedFromDiskAfterNewChat() {
        val prompt = "persist ${System.currentTimeMillis() % 1_000_000}"
        val reply = "persisted reply"
        harness.queueTurn(text = reply, stream = false)
        harness.sendPrompt(prompt)
        harness.waitForAssistantText(reply, timeoutMs = 30_000)
        harness.waitForSendIdle(30_000)
        harness.waitForThreads { metas -> metas.any { it.title == prompt } }

        val threadId = harness.appState.state.value.threadId
        val file = File(harness.app.filesDir, "threads/$threadId.json")
        composeRule.waitUntil(10_000) { file.exists() }
        assertTrue("thread file should be persisted at ${file.absolutePath}", file.length() > 0)

        harness.appState.newChat()
        harness.waitForText("What should I do on your phone?")
        assertTrue(harness.appState.state.value.messages.isEmpty())

        harness.appState.openThread(threadId)
        harness.waitForAssistantText(reply, timeoutMs = 20_000)
        harness.waitForUserMessageText(prompt)
        assertEquals(threadId, harness.appState.state.value.threadId)
    }

    @Test
    fun activityRecreationDuringLiveRunKeepsRunAndDeliversReply() {
        val release = harness.newHold()
        harness.queueTurn(text = "survived recreation", stream = true, holdBeforeHeaders = release)
        harness.sendPrompt("recreate while running")
        harness.waitForTag("stop_button", 60_000)
        assertTrue(harness.appState.running.value)

        composeRule.activityRule.scenario.recreate()
        composeRule.waitForIdle()
        harness.waitForTag("chat_root", 60_000)
        harness.waitForTag("stop_button", 60_000)
        assertTrue(harness.appState.running.value)
        release.countDown()

        harness.waitForAssistantText("survived recreation", timeoutMs = 60_000)
        harness.waitForSendIdle(60_000)
        harness.waitForUserMessageText("recreate while running")
    }
}
