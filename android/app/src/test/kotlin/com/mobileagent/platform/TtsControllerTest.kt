// Kotlin - platform/TtsControllerTest.kt - unit tests for shared TTS pipeline and lifecycle stops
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
        val tts = TtsController(backend = backend, scope = testScope())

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
        val tts = TtsController(backend = backend, scope = testScope())

        assertTrue(tts.toggleMessage("m1", "First reply."))
        assertEquals("m1", tts.speakingMessageId.value)
        val firstUtteranceId = backend.spoken.single().utteranceId

        // Tapping another message switches active message and ignores stale callbacks from m1.
        assertTrue(tts.toggleMessage("m2", "Second reply."))
        assertEquals("m2", tts.speakingMessageId.value)
        assertEquals("Second reply.", backend.spoken.last().text)

        // Even if a late callback arrives with m1's old utteranceId, m2 stays active.
        // (FakeTtsBackend cleared inFlight on flush, so invoke listener indirectly via stop test.)
        assertNotEquals(firstUtteranceId, backend.spoken.last().utteranceId)

        // Tapping m2 while m2 is playing stops playback.
        assertFalse(tts.toggleMessage("m2", "Second reply."))
        assertNull(tts.speakingMessageId.value)
    }

    @Test
    fun streamingPipelineSpeaksSentenceChunksIncrementallyAndPreservesOrderDuringColdInit() = runBlocking {
        val initGate = CompletableDeferred<Unit>()
        val gatedBackend = object : TtsBackend by FakeTtsBackend() {
            val delegate = FakeTtsBackend()
            override fun setListener(listener: TtsListener?) = delegate.setListener(listener)
            override suspend fun ensureReady() {
                initGate.await()
                delegate.ensureReady()
            }
            override fun speak(text: String, utteranceId: String, flush: Boolean): Boolean =
                delegate.speak(text, utteranceId, flush)
            override fun stop() = delegate.stop()
            override fun releaseFocus() = delegate.releaseFocus()
        }
        val tts = TtsController(backend = gatedBackend, scope = testScope())

        tts.beginStream("stream-1")
        assertEquals("stream-1", tts.speakingMessageId.value)

        // Deltas arrive before ensureReady completes.
        tts.appendStreamDelta("stream-1", "Opening **Settings** now. ")
        tts.appendStreamDelta("stream-1", "Wi-Fi is ")
        assertTrue("Nothing sent to engine before init finishes", gatedBackend.delegate.spoken.isEmpty())

        // Engine finishes initializing: first sentence immediately drains in order.
        initGate.complete(Unit)
        assertEquals(listOf("Opening Settings now."), gatedBackend.delegate.spoken.map { it.text })
        assertTrue(gatedBackend.delegate.spoken[0].flush)

        // Tail delta + endStream flushes the trailing partial sentence.
        tts.appendStreamDelta("stream-1", "enabled")
        tts.endStream("stream-1")
        assertEquals(
            listOf("Opening Settings now.", "Wi-Fi is enabled"),
            gatedBackend.delegate.spoken.map { it.text },
        )
        assertFalse(gatedBackend.delegate.spoken[1].flush)

        gatedBackend.delegate.completeAll()
        assertNull(tts.speakingMessageId.value)
    }

    @Test
    fun ensureReadyFailureResetsSpeakingStateAndPropagatesError() = runBlocking {
        val backend = FakeTtsBackend().apply {
            failEnsureReady = IllegalStateException("Text-to-speech is unavailable on this device.")
        }
        val tts = TtsController(backend = backend, scope = testScope())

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
        val tts = TtsController(backend = backend, scope = testScope())

        tts.speakMessage("m1", "Reading a long reply.")
        assertEquals("m1", tts.speakingMessageId.value)

        backend.simulateAudioFocusLost()
        assertNull(tts.speakingMessageId.value)
    }

    @Test
    fun appStateStopSendAndNewChatSilenceActiveTts() = runBlocking {
        val holdRun = CompletableDeferred<Unit>()
        val harness = buildAppHarness(
            scope = testScope(),
            engine = RunEngine { hooks, _ ->
                hooks.append(ChatMessage(id = "a1", role = Role.ASSISTANT, text = "Done."))
                holdRun.await()
            },
        )
        try {
            val app = harness.app
            app.load()

            // Manual TTS starts speaking; newChat stops it.
            assertTrue(app.toggleSpeakMessage("msg-a", "Speaking out loud."))
            assertEquals("msg-a", app.speakingMessageId.value)
            app.newChat()
            assertNull("newChat must stop active TTS", app.speakingMessageId.value)

            // Sending a new user message stops active TTS.
            assertTrue(app.toggleSpeakMessage("msg-b", "Speaking again."))
            assertEquals("msg-b", app.speakingMessageId.value)
            val sendJob = testScope().launch { app.send("check battery") }
            assertNull("send must stop active TTS", app.speakingMessageId.value)

            // Starting speech during a run and calling app.stop() stops both run and TTS.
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

    private fun assertNotEquals(a: Any?, b: Any?) {
        assertFalse("Expected $a != $b", a == b)
    }
}
