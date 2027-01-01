// Kotlin - platform/TtsController.kt - on-device TextToSpeech backend and playback controller
package com.mobileagent.platform

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
    suspend fun ensureReady()
    fun speak(text: String, utteranceId: String, flush: Boolean): Boolean
    fun stop()
    fun releaseFocus() {}
    fun shutdown() {}
    fun setListener(listener: TtsListener?)
}

class AndroidTtsBackend(
    private val appContext: Context,
    mainDispatcher: CoroutineDispatcher? = null,
) : TtsBackend {
    private val main: CoroutineDispatcher = mainDispatcher ?: Dispatchers.Main.immediate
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
            engine = withContext(main) { createAndConfigureEngine() }
        }
    }

    private suspend fun createAndConfigureEngine(): TextToSpeech {
        val statusDeferred = CompletableDeferred<Int>()
        val tts = try {
            TextToSpeech(appContext) { status -> statusDeferred.complete(status) }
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

        val languageConfigured = candidates.any { candidate ->
            val code = try {
                tts.setLanguage(candidate)
            } catch (_: Throwable) {
                TextToSpeech.LANG_NOT_SUPPORTED
            }
            code != TextToSpeech.LANG_MISSING_DATA && code != TextToSpeech.LANG_NOT_SUPPORTED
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
        val mode = if (flush) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
        return try {
            tts.speak(text, mode, null, utteranceId) == TextToSpeech.SUCCESS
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
        engine?.let(::safeShutdown)
        engine = null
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
            hasFocus = am.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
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

/** Application-scoped on-device TTS playback controller. */
class TtsController(
    private val backend: TtsBackend,
    private val maxChunkChars: Int = 320,
) {
    private val lock = Any()
    private var activeSession: Long = 0L
    private val pendingUtterances = LinkedHashSet<String>()

    private val _speakingMessageId = MutableStateFlow<String?>(null)
    val speakingMessageId: StateFlow<String?> = _speakingMessageId.asStateFlow()

    init {
        backend.setListener(object : TtsListener {
            override fun onUtteranceDone(utteranceId: String) = onUtteranceFinished(utteranceId)
            override fun onUtteranceError(utteranceId: String) = onUtteranceFinished(utteranceId)
            override fun onAudioFocusLost() = stop()
        })
    }

    suspend fun speakMessage(messageId: String, markdownText: String) {
        val chunks = splitForSpeech(markdownText, maxChunkChars = maxChunkChars)
        if (chunks.isEmpty()) {
            stop()
            return
        }
        val session = synchronized(lock) {
            activeSession++
            pendingUtterances.clear()
            _speakingMessageId.value = messageId
            activeSession
        }
        backend.stop()
        try {
            backend.ensureReady()
        } catch (t: Throwable) {
            synchronized(lock) {
                if (activeSession == session) _speakingMessageId.value = null
            }
            throw t
        }
        var releaseNow = false
        synchronized(lock) {
            if (activeSession != session) return
            chunks.forEachIndexed { index, chunk ->
                val uttId = "tts_${session}_$index"
                pendingUtterances.add(uttId)
                if (!backend.speak(chunk, uttId, flush = index == 0)) {
                    pendingUtterances.remove(uttId)
                }
            }
            if (pendingUtterances.isEmpty()) {
                _speakingMessageId.value = null
                releaseNow = true
            }
        }
        if (releaseNow) backend.releaseFocus()
    }

    suspend fun toggleMessage(messageId: String, markdownText: String): Boolean {
        if (_speakingMessageId.value == messageId) {
            stop()
            return false
        }
        speakMessage(messageId, markdownText)
        return _speakingMessageId.value == messageId
    }

    fun stop() {
        val hadActive = synchronized(lock) {
            val active = _speakingMessageId.value != null || pendingUtterances.isNotEmpty()
            activeSession++
            pendingUtterances.clear()
            _speakingMessageId.value = null
            active
        }
        if (hadActive) backend.stop()
    }

    fun shutdown() {
        synchronized(lock) {
            activeSession++
            pendingUtterances.clear()
            _speakingMessageId.value = null
        }
        backend.shutdown()
    }

    private fun onUtteranceFinished(utteranceId: String) {
        var releaseNow = false
        synchronized(lock) {
            if (!utteranceId.startsWith("tts_${activeSession}_")) return
            pendingUtterances.remove(utteranceId)
            if (pendingUtterances.isEmpty()) {
                _speakingMessageId.value = null
                releaseNow = true
            }
        }
        if (releaseNow) backend.releaseFocus()
    }
}
