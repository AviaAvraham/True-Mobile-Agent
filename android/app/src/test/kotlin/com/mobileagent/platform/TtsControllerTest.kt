// Kotlin - platform/TtsControllerTest.kt - unit tests for on-device TTS playback and lifecycle stops
package com.mobileagent.platform

import com.mobileagent.agent.RunEngine
import com.mobileagent.agent.buildAppHarness
import com.mobileagent.model.ChatMessage
import com.mobileagent.model.Role
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TtsControllerTest {

    private fun testScope() = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @Test
    fun speakMessageCleansAndQueuesSentenceChunksAndClearsWhenDone() = runBlocking {
        val backend = FakeTtsBackend()
        val tts = TtsController(backend = backend)

        tts.speakMessage("m1", "Hello **world**! Here is step two.")

        assertEquals("m1", tts.speakingMessageId.value)
        assertEquals(1, backend.ensureReadyCalls)
        assertEquals(2, backend.spoken.size)
        assertEquals("Hello world!", backend.spoken[0].text)
        assertTrue("first chunk flushes", backend.spoken[0].flush)
        assertEquals("Here is step two.", backend.spoken[1].text)
        assertFalse("subsequent chunks append", backend.spoken[1].flush)

        assertTrue(backend.completeNext())
        assertEquals("Still speaking until second sentence finishes", "m1", tts.speakingMessageId.value)

        assertTrue(backend.completeNext())
        assertNull("Clears speakingMessageId after last chunk finishes", tts.speakingMessageId.value)
        assertEquals(1, backend.releaseFocusCalls)
    }

    @Test
    fun toggleMessageStopsWhenSameMessageTappedAndSwitchesWhenDifferentMessageTapped() = runBlocking {
        val backend = FakeTtsBackend()
        val tts = TtsController(backend = backend)

        assertTrue(tts.toggleMessage("m1", "First reply."))
        assertEquals("m1", tts.speakingMessageId.value)
        val firstUtteranceId = backend.spoken.single().utteranceId

        assertTrue(tts.toggleMessage("m2", "Second reply."))
        assertEquals("m2", tts.speakingMessageId.value)
        assertEquals("Second reply.", backend.spoken.last().text)
        assertFalse(firstUtteranceId == backend.spoken.last().utteranceId)

        assertFalse(tts.toggleMessage("m2", "Second reply."))
        assertNull(tts.speakingMessageId.value)
    }

    @Test
    fun ensureReadyFailureResetsSpeakingStateAndPropagatesError() = runBlocking {
        val backend = FakeTtsBackend().apply {
            failEnsureReady = IllegalStateException("Text-to-speech is unavailable on this device.")
        }
        val tts = TtsController(backend = backend)

        var thrown: Throwable? = null
        try {
            tts.speakMessage("m1", "Hello there.")
        } catch (t: Throwable) {
            thrown = t
        }

        assertTrue(thrown is IllegalStateException)
        assertNull(tts.speakingMessageId.value)
    }

    @Test
    fun audioFocusLossStopsActiveSpeechImmediately() = runBlocking {
        val backend = FakeTtsBackend()
        val tts = TtsController(backend = backend)

        tts.speakMessage("m1", "Reading a long reply.")
        assertEquals("m1", tts.speakingMessageId.value)

        backend.simulateAudioFocusLost()
        assertNull(tts.speakingMessageId.value)
    }

    @Test
    fun appStateStopSendAndNewChatSilenceActiveTts() = runBlocking {
        val holdRun = CompletableDeferred<Unit>()
        val scope = testScope()
        val harness = buildAppHarness(
            scope = scope,
            engine = RunEngine { hooks, _ ->
                hooks.append(ChatMessage(id = "a1", role = Role.ASSISTANT, text = "Done."))
                holdRun.await()
            },
        )
        try {
            val app = harness.app
            app.load()

            assertTrue(app.toggleSpeakMessage("msg-a", "Speaking out loud."))
            assertEquals("msg-a", app.speakingMessageId.value)
            app.newChat()
            assertNull("newChat must stop active TTS", app.speakingMessageId.value)

            assertTrue(app.toggleSpeakMessage("msg-b", "Speaking again."))
            assertEquals("msg-b", app.speakingMessageId.value)
            val sendJob = scope.launch { app.send("check battery") }
            assertNull("send must stop active TTS", app.speakingMessageId.value)

            assertTrue(app.toggleSpeakMessage("msg-c", "Reading mid-run."))
            assertEquals("msg-c", app.speakingMessageId.value)
            app.stop()
            assertNull("stop must stop active TTS", app.speakingMessageId.value)

            holdRun.complete(Unit)
            sendJob.cancel()
        } finally {
            harness.cleanup()
        }
    }

    @Test
    fun onStreamingTextSpeaksCompletedSentencesIncrementallyAndSuppressesOpenFences() = runBlocking {
        val backend = FakeTtsBackend()
        val tts = TtsController(backend = backend, scope = testScope())

        // First partial sentence has no second sentence after it yet -> waits.
        tts.onStreamingText("m1", "Opening **Settings**", streaming = true)
        assertTrue(backend.spoken.isEmpty())

        // Second sentence begins -> first sentence is guaranteed complete and speaks immediately.
        tts.onStreamingText("m1", "Opening **Settings**. Checking Wi-Fi", streaming = true)
        assertEquals(listOf("Opening Settings."), backend.spoken.map { it.text })
        assertTrue(backend.spoken[0].flush)

        // Open code fence mid-stream -> Checking Wi-Fi speaks, code lines stay hidden.
        tts.onStreamingText(
            "m1",
            "Opening **Settings**. Checking Wi-Fi.\n```kotlin\nval secret = 42",
            streaming = true,
        )
        assertEquals(
            listOf("Opening Settings.", "Checking Wi-Fi."),
            backend.spoken.map { it.text },
        )
        assertFalse(backend.spoken[1].flush)

        // Turn completes with closed fence and final sentence.
        tts.onStreamingText(
            "m1",
            "Opening **Settings**. Checking Wi-Fi.\n```kotlin\nval secret = 42\n```\nAll done!",
            streaming = false,
        )
        assertEquals(
            listOf("Opening Settings.", "Checking Wi-Fi.", "Code block.", "All done!"),
            backend.spoken.map { it.text },
        )
        assertEquals("m1", tts.speakingMessageId.value)

        backend.completeAll()
        assertNull("Clears speakingMessageId immediately when burst finishes", tts.speakingMessageId.value)
        assertEquals(1, backend.releaseFocusCalls)

        // Subsequent message in the same run speaks cleanly after silent tool work.
        tts.onStreamingText("m2", "Wi-Fi is off.", streaming = false)
        assertEquals("m2", tts.speakingMessageId.value)
        assertEquals("Wi-Fi is off.", backend.spoken.last().text)
        backend.completeAll()
        assertNull(tts.speakingMessageId.value)
    }

    @Test
    fun audioModeLoopsListenSendSpeakAndExitsOnVoiceExitPhrase() = runBlocking {
        val scope = testScope()
        var sawAudioModeFlag = false
        val harness = buildAppHarness(
            scope = scope,
            engine = RunEngine { hooks, history ->
                sawAudioModeFlag = hooks.audioMode
                val lastUser = history.last { it.role == Role.USER }.text
                val msgId = "reply-${history.size}"
                hooks.append(ChatMessage(id = msgId, role = Role.ASSISTANT, streaming = true))
                hooks.update(msgId) {
                    it.copyWith(text = "Done with $lastUser. Anything else?", streaming = false)
                }
            },
        )
        try {
            harness.tts.autoComplete = true
            harness.platform.speechQueue.addLast(Result.success("open Wi-Fi"))
            harness.platform.speechQueue.addLast(Result.success("that's all"))

            val app = harness.app
            app.load()
            app.startAudioMode()

            assertTrue("AgentHooks should receive audioMode = true", sawAudioModeFlag)
            val userMessages = app.state.value.messages.filter { it.role == Role.USER }
            assertEquals(listOf("open Wi-Fi"), userMessages.map { it.text })
            assertEquals(
                listOf("Done with open Wi-Fi.", "Anything else?"),
                harness.tts.spoken.map { it.text },
            )
            assertFalse("Voice exit phrase 'that's all' must end Audio Mode", app.audioMode.value)
        } finally {
            harness.cleanup()
        }
    }

    @Test
    fun audioModeRetriesOnceOnSilenceThenExitsAfterSecondSilentPass() = runBlocking {
        val scope = testScope()
        val harness = buildAppHarness(scope = scope)
        try {
            harness.platform.speechQueue.addLast(
                Result.failure(IllegalStateException("Nothing was recognised.")),
            )
            harness.platform.speechQueue.addLast(
                Result.failure(IllegalStateException("No speech was heard.")),
            )

            val app = harness.app
            app.load()
            app.startAudioMode()

            val listenCalls = harness.platform.calls.count { it == "listenForSpeech" }
            assertEquals("Should retry once on silence and stop after 2nd pass", 2, listenCalls)
            assertFalse(app.audioMode.value)
        } finally {
            harness.cleanup()
        }
    }
}
