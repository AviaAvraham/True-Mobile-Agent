// Kotlin - platform/TtsController.kt - on-device TextToSpeech backend and shared sentence pipeline
package com.mobileagent.platform

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale

interface TtsListener {
    fun onUtteranceDone(utteranceId: String)
    fun onUtteranceError(utteranceId: String)
    fun onAudioFocusLost() {}
}

/** Injectable on-device TTS engine contract; production uses [AndroidTtsBackend], tests fake. */
interface TtsBackend {
    /** Ensures the on-device TTS engine is bound and configured for speech. */
    suspend fun ensureReady()

    /** Speaks [text] identified by [utteranceId]. [flush] clears prior queued audio first. */
    fun speak(text: String, utteranceId: String, flush: Boolean): Boolean

    /** Stops any active and queued speech immediately and releases transient audio focus. */
    fun stop()

    /** Releases transient audio focus once playback finishes naturally. */
    fun releaseFocus() {}

    /** Tears down engine resources. */
    fun shutdown() {}

    fun setListener(listener: TtsListener?)
}

class AndroidTtsBackend(
    private val appContext: Context,
    mainDispatcher: CoroutineDispatcher? = null,
) : TtsBackend {
    private val mainOverride: CoroutineDispatcher? = mainDispatcher
    private val main: CoroutineDispatcher
        get() = mainOverride ?: Dispatchers.Main.immediate

    private val initMutex = Mutex()
    @Volatile private var engine: TextToSpeech? = null
    @Volatile private var listener: TtsListener? = null
    private var focusRequest: AudioFocusRequest? = null
    private var hasFocus: Boolean = false

    private val audioAttributes: AudioAttributes by lazy {
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
    }

    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { change ->
        if (change == AudioManager.AUDIOFOCUS_LOSS ||
            change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
        ) {
            hasFocus = false
            listener?.onAudioFocusLost()
        }
    }

    override fun setListener(listener: TtsListener?) {
        this.listener = listener
    }

    override suspend fun ensureReady() {
        if (engine != null) return
        initMutex.withLock {
            if (engine != null) return
            val initialized = withContext(main) { createAndConfigureEngine() }
            engine = initialized
        }
    }

    private suspend fun createAndConfigureEngine(): TextToSpeech {
        val statusDeferred = CompletableDeferred<Int>()
        val tts = try {
            TextToSpeech(appContext) { status ->
                statusDeferred.complete(status)
            }
        } catch (t: Throwable) {
            throw IllegalStateException(
                "Text-to-speech is unavailable on this device: ${t.message ?: t.javaClass.simpleName}",
            )
        }

        val status = try {
            withTimeoutOrNull(TTS_INIT_TIMEOUT_MS) { statusDeferred.await() }
        } catch (t: Throwable) {
            safeShutdown(tts)
            throw t
        }

        if (status != TextToSpeech.SUCCESS) {
            safeShutdown(tts)
            throw IllegalStateException("Text-to-speech is unavailable on this device.")
        }

        val defaultLocale = Locale.getDefault()
        val candidates = buildList {
            if (defaultLocale.language.equals("en", ignoreCase = true)) add(defaultLocale)
            add(Locale.US)
            add(Locale.ENGLISH)
        }.distinct()

        var languageConfigured = false
        for (candidate in candidates) {
            val code = try {
                tts.setLanguage(candidate)
            } catch (_: Throwable) {
                TextToSpeech.LANG_NOT_SUPPORTED
            }
            if (code != TextToSpeech.LANG_MISSING_DATA && code != TextToSpeech.LANG_NOT_SUPPORTED) {
                languageConfigured = true
                break
            }
        }
        if (!languageConfigured) {
            safeShutdown(tts)
            throw IllegalStateException("No English text-to-speech voice is installed on this device.")
        }

        try {
            tts.setAudioAttributes(audioAttributes)
        } catch (_: Throwable) {
        }

        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}

            override fun onDone(utteranceId: String?) {
                if (utteranceId != null) listener?.onUtteranceDone(utteranceId)
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                if (utteranceId != null) listener?.onUtteranceError(utteranceId)
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                if (utteranceId != null) listener?.onUtteranceError(utteranceId)
            }

            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                if (utteranceId != null) listener?.onUtteranceDone(utteranceId)
            }
        })
        return tts
    }

    override fun speak(text: String, utteranceId: String, flush: Boolean): Boolean {
        val tts = engine ?: return false
        requestAudioFocus()
        val queueMode = if (flush) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
        return try {
            tts.speak(text, queueMode, null, utteranceId) == TextToSpeech.SUCCESS
        } catch (_: Throwable) {
            false
        }
    }

    override fun stop() {
        try {
            engine?.stop()
        } catch (_: Throwable) {
        }
        releaseFocus()
    }

    override fun releaseFocus() {
        val req = focusRequest
        if (hasFocus && req != null) {
            hasFocus = false
            try {
                val am = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                am?.abandonAudioFocusRequest(req)
            } catch (_: Throwable) {
            }
        }
    }

    override fun shutdown() {
        stop()
        val current = engine
        engine = null
        if (current != null) safeShutdown(current)
    }

    private fun requestAudioFocus() {
        if (hasFocus) return
        try {
            val am = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            val req = focusRequest ?: AudioFocusRequest.Builder(
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK,
            )
                .setAudioAttributes(audioAttributes)
                .setOnAudioFocusChangeListener(focusChangeListener)
                .build()
                .also { focusRequest = it }
            val res = am.requestAudioFocus(req)
            hasFocus = res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        } catch (_: Throwable) {
        }
    }

    private fun safeShutdown(tts: TextToSpeech) {
        try {
            tts.stop()
        } catch (_: Throwable) {
        }
        try {
            tts.shutdown()
        } catch (_: Throwable) {
        }
    }

    companion object {
        private const val TTS_INIT_TIMEOUT_MS = 8_000L
    }
}

/**
 * Shared application-scoped text-to-speech pipeline used by:
 * 1. The manual speaker button beside Copy on assistant replies (`speakMessage` / `toggleMessage`),
 * 2. Live streaming replies in Audio Mode (`beginStream` / `appendStreamDelta` / `endStream`).
 */
class TtsController(
    private val backend: TtsBackend,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val maxChunkChars: Int = 320,
) {
    private val lock = Any()
    private var activeSession: Long = 0L
    private var nextSeq: Int = 0
    private var engineReadyForSession: Boolean = false
    private var streamOpen: Boolean = false
    private var firstUtteranceInSession: Boolean = true
    private val chunker = SentenceChunker(maxChunkChars = maxChunkChars)
    private val pendingChunks = ArrayDeque<String>()
    private val pendingUtterances = LinkedHashSet<String>()

    private val _speakingMessageId = MutableStateFlow<String?>(null)
    val speakingMessageId: StateFlow<String?> = _speakingMessageId.asStateFlow()

    init {
        backend.setListener(object : TtsListener {
            override fun onUtteranceDone(utteranceId: String) {
                handleUtteranceFinished(utteranceId)
            }

            override fun onUtteranceError(utteranceId: String) {
                handleUtteranceFinished(utteranceId)
            }

            override fun onAudioFocusLost() {
                stop()
            }
        })
    }

    /**
     * Speaks a complete assistant message, replacing any in-flight speech.
     * Throws [IllegalStateException] if the device has no usable on-device TTS engine.
     */
    suspend fun speakMessage(messageId: String, markdownText: String) {
        val chunks = splitForSpeech(markdownText, maxChunkChars = maxChunkChars)
        if (chunks.isEmpty()) {
            stop()
            return
        }
        val session = synchronized(lock) {
            startNewSessionLocked(messageId, streaming = false)
                .also { pendingChunks.addAll(chunks) }
        }
        backend.stop()
        try {
            backend.ensureReady()
        } catch (t: Throwable) {
            synchronized(lock) {
                if (activeSession == session) {
                    clearSessionLocked()
                }
            }
            throw t
        }
        var releaseNow = false
        synchronized(lock) {
            if (activeSession != session) return
            engineReadyForSession = true
            drainPendingChunksLocked(session)
            if (!streamOpen && pendingUtterances.isEmpty() && pendingChunks.isEmpty()) {
                clearSessionLocked()
                releaseNow = true
            }
        }
        if (releaseNow) backend.releaseFocus()
    }

    /**
     * Toggles speech for [messageId]: stops if that message is currently playing,
     * otherwise stops any other message and speaks [markdownText].
     * Returns `true` if playback started, `false` if stopped or empty.
     */
    suspend fun toggleMessage(messageId: String, markdownText: String): Boolean {
        if (_speakingMessageId.value == messageId) {
            stop()
            return false
        }
        speakMessage(messageId, markdownText)
        return _speakingMessageId.value == messageId
    }

    /**
     * Opens a streaming TTS turn for [messageId] (Audio Mode). Streamed text
     * deltas arrive via [appendStreamDelta] and finish with [endStream].
     */
    fun beginStream(
        messageId: String,
        onError: ((Throwable) -> Unit)? = null,
    ) {
        val session = synchronized(lock) {
            startNewSessionLocked(messageId, streaming = true)
        }
        backend.stop()
        scope.launch {
            try {
                backend.ensureReady()
            } catch (t: Throwable) {
                var wasActive = false
                synchronized(lock) {
                    if (activeSession == session) {
                        clearSessionLocked()
                        wasActive = true
                    }
                }
                if (wasActive) onError?.invoke(t)
                return@launch
            }
            var releaseNow = false
            synchronized(lock) {
                if (activeSession != session) return@launch
                engineReadyForSession = true
                drainPendingChunksLocked(session)
                if (!streamOpen && pendingUtterances.isEmpty() && pendingChunks.isEmpty()) {
                    clearSessionLocked()
                    releaseNow = true
                }
            }
            if (releaseNow) backend.releaseFocus()
        }
    }

    /** Feeds user-facing streamed assistant text into the sentence chunker. */
    fun appendStreamDelta(messageId: String, delta: String) {
        if (delta.isEmpty()) return
        synchronized(lock) {
            if (_speakingMessageId.value != messageId || !streamOpen) return
            val readyChunks = chunker.push(delta)
            if (readyChunks.isEmpty()) return
            pendingChunks.addAll(readyChunks)
            if (engineReadyForSession) {
                drainPendingChunksLocked(activeSession)
            }
        }
    }

    /** Flushes any trailing sentence fragment at the end of a streamed assistant turn. */
    fun endStream(messageId: String) {
        var releaseNow = false
        synchronized(lock) {
            if (_speakingMessageId.value != messageId || !streamOpen) return
            streamOpen = false
            val tailChunks = chunker.flush()
            if (tailChunks.isNotEmpty()) {
                pendingChunks.addAll(tailChunks)
            }
            if (engineReadyForSession) {
                drainPendingChunksLocked(activeSession)
                if (pendingUtterances.isEmpty() && pendingChunks.isEmpty()) {
                    clearSessionLocked()
                    releaseNow = true
                }
            }
        }
        if (releaseNow) backend.releaseFocus()
    }

    /** Immediately halts active and queued speech. */
    fun stop() {
        val hadActive = synchronized(lock) {
            val active = _speakingMessageId.value != null ||
                pendingUtterances.isNotEmpty() ||
                pendingChunks.isNotEmpty() ||
                streamOpen
            activeSession++
            clearSessionLocked()
            active
        }
        if (hadActive) {
            backend.stop()
        }
    }

    fun shutdown() {
        synchronized(lock) {
            activeSession++
            clearSessionLocked()
        }
        backend.shutdown()
    }

    private fun startNewSessionLocked(messageId: String, streaming: Boolean): Long {
        activeSession++
        nextSeq = 0
        engineReadyForSession = false
        streamOpen = streaming
        firstUtteranceInSession = true
        chunker.reset()
        pendingChunks.clear()
        pendingUtterances.clear()
        _speakingMessageId.value = messageId
        return activeSession
    }

    private fun clearSessionLocked() {
        engineReadyForSession = false
        streamOpen = false
        firstUtteranceInSession = true
        chunker.reset()
        pendingChunks.clear()
        pendingUtterances.clear()
        _speakingMessageId.value = null
    }

    private fun drainPendingChunksLocked(session: Long) {
        while (pendingChunks.isNotEmpty() && activeSession == session) {
            val chunk = pendingChunks.removeFirst()
            val uttId = "tts_${session}_${nextSeq++}"
            val flush = firstUtteranceInSession
            firstUtteranceInSession = false
            pendingUtterances.add(uttId)
            val accepted = backend.speak(chunk, uttId, flush)
            if (!accepted) {
                pendingUtterances.remove(uttId)
            }
        }
    }

    private fun handleUtteranceFinished(utteranceId: String) {
        var releaseNow = false
        synchronized(lock) {
            val prefix = "tts_${activeSession}_"
            if (!utteranceId.startsWith(prefix)) return
            pendingUtterances.remove(utteranceId)
            if (!streamOpen && pendingUtterances.isEmpty() && pendingChunks.isEmpty()) {
                clearSessionLocked()
                releaseNow = true
            }
        }
        if (releaseNow) backend.releaseFocus()
    }
}
