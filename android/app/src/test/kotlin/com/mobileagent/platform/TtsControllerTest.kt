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
}
