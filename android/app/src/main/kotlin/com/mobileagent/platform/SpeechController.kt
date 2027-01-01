// Kotlin - platform/SpeechController.kt - cancellable one-shot SpeechRecognizer flow
package com.mobileagent.platform

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * One utterance through the system SpeechRecognizer. Every wait is a
 * cancellable suspension; recogniser/timeout callbacks stay on the main
 * looper. Cancelling the caller (or detaching the Activity) tears the
 * recogniser down with the old "cancelled" message.
 */
class SpeechController(
    private val appContext: Context,
    private val gateway: ActivityGateway,
    mainDispatcher: CoroutineDispatcher? = null,
) {
    private val mainOverride: CoroutineDispatcher? = mainDispatcher
    private val main: CoroutineDispatcher
        get() = mainOverride ?: Dispatchers.Main.immediate
    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }
    private val lock = Any()
    private var active: Session? = null

    private class Session(
        val activity: ComponentActivity,
        val timeoutMs: Int,
        val showToast: Boolean,
    ) {
        @Volatile var cancelled = false
        @Volatile var finished = false
        var continuation: CancellableContinuation<String>? = null
        var recognizer: SpeechRecognizer? = null
        var timeoutRunnable: Runnable? = null
    }

    /** Called when the Activity detaches: active speech ends with the old error. */
    fun cancelActive() {
        val session = synchronized(lock) { active } ?: return
        session.cancelled = true
        if (session.continuation != null) {
            postMain { finish(session, error = "Speech recognition was cancelled.") }
        }
    }

    suspend fun speech(timeoutMs: Int, showToast: Boolean = true): String {
        val activity = gateway.requireActivity("speech")
        val session = Session(activity, timeoutMs, showToast)
        synchronized(lock) {
            if (active != null) {
                throw IllegalStateException("The recogniser is busy. Try again.")
            }
            active = session
        }
        var success = false
        try {
            Log.d(SPEECH_TAG, "speech request timeoutMs=$timeoutMs")
            if (!recordGranted(activity)) {
                val granted = withTimeoutOrNull(AUDIO_WAIT_MS) {
                    gateway.requestPermissionResult(
                        arrayOf(Manifest.permission.RECORD_AUDIO),
                        ActivityGateway.REQUEST_AUDIO,
                    )
                } ?: false
                if (session.cancelled) {
                    throw IllegalStateException("Speech recognition was cancelled.")
                }
                if (!granted && !recordGranted(activity)) {
                    throw IllegalStateException("Microphone permission was not granted.")
                }
            }
            if (session.cancelled) {
                throw IllegalStateException("Speech recognition was cancelled.")
            }
            if (!recordGranted(activity)) {
                throw IllegalStateException("Microphone permission was not granted.")
            }
            val transcript = withContext(main) { awaitRecognition(session) }
            success = true
            return transcript
        } finally {
            if (!success) cleanup(session)
        }
    }

    private suspend fun awaitRecognition(session: Session): String =
        suspendCancellableCoroutine { cont ->
            session.continuation = cont
            cont.invokeOnCancellation {
                postMain { cleanup(session) }
            }
            startSpeech(session)
        }

    private fun startSpeech(session: Session) {
        if (session.finished || active !== session) return
        clearTimeout(session)
        val activity = session.activity
        if (!recordGranted(activity)) {
            finish(session, error = "Microphone permission was not granted.")
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(activity)) {
            finish(
                session,
                error = "No speech recognition service is installed. Add one in Settings > " +
                    "Apps > Default apps > Digital assistant, or install Google.",
            )
            return
        }
        val recognizer = try {
            SpeechRecognizer.createSpeechRecognizer(activity)
        } catch (t: Throwable) {
            finish(
                session,
                error = "Speech recognition is unavailable: " +
                    (t.message ?: t.javaClass.simpleName),
            )
            return
        }
        session.recognizer = recognizer
        recognizer.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                Log.d(SPEECH_TAG, "ready for speech")
            }

            override fun onBeginningOfSpeech() {
                Log.d(SPEECH_TAG, "speech began")
            }

            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}

            override fun onEndOfSpeech() {
                // Android delivers the final Bundle after this callback. Do
                // not complete here: doing so would race away the transcript.
                Log.d(SPEECH_TAG, "speech ended; awaiting results")
            }

            override fun onError(error: Int) {
                Log.w(SPEECH_TAG, "recogniser error=$error ${speechError(error)}")
                finish(session, error = speechError(error))
            }

            override fun onResults(results: Bundle?) {
                val text = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    ?.trim()
                    .orEmpty()
                Log.d(SPEECH_TAG, "recognition result length=${text.length}")
                if (text.isEmpty()) {
                    finish(session, error = "Nothing was recognised.")
                } else {
                    finish(session, transcript = text)
                }
            }

            override fun onPartialResults(partialResults: Bundle?) {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        armTimeout(
            session,
            session.timeoutMs.toLong().coerceIn(4_000L, 60_000L),
            "Speech recognition timed out. Nothing was heard.",
        )
        try {
            recognizer.startListening(
                Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(
                        RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                        RecognizerIntent.LANGUAGE_MODEL_FREE_FORM,
                    )
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                    putExtra(RecognizerIntent.EXTRA_PROMPT, "Listening…")
                },
            )
            if (session.showToast) {
                Toast.makeText(activity, "Listening…", Toast.LENGTH_SHORT).show()
            }
        } catch (t: Throwable) {
            finish(
                session,
                error = "Could not start the recogniser: " +
                    (t.message ?: t.javaClass.simpleName),
            )
        }
    }

    private fun armTimeout(session: Session, waitMs: Long, message: String) {
        clearTimeout(session)
        val runnable = Runnable {
            if (active === session && !session.finished) {
                Log.w(SPEECH_TAG, "timeout: $message")
                finish(session, error = message)
            }
        }
        session.timeoutRunnable = runnable
        mainHandler.postDelayed(runnable, waitMs)
    }

    private fun clearTimeout(session: Session) {
        session.timeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        session.timeoutRunnable = null
    }

    private fun finish(
        session: Session,
        transcript: String? = null,
        error: String? = null,
    ) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            postMain { finish(session, transcript, error) }
            return
        }
        val proceed = synchronized(lock) {
            if (active !== session || session.finished) false
            else {
                session.finished = true
                true
            }
        }
        if (!proceed) return
        clearTimeout(session)
        val recognizer = session.recognizer
        session.recognizer = null
        try {
            recognizer?.cancel()
        } catch (_: Throwable) {
        }
        try {
            recognizer?.destroy()
        } catch (_: Throwable) {
        }
        val cont = session.continuation
        session.continuation = null
        synchronized(lock) {
            if (active === session) active = null
        }
        if (cont != null && cont.isActive) {
            if (error != null) {
                cont.resumeWithException(IllegalStateException(error))
            } else {
                cont.resume(transcript.orEmpty())
            }
        }
    }

    private fun cleanup(session: Session) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            postMain { cleanup(session) }
            return
        }
        val proceed = synchronized(lock) {
            if (active !== session || session.finished) false
            else {
                session.finished = true
                true
            }
        }
        if (!proceed) return
        clearTimeout(session)
        val recognizer = session.recognizer
        session.recognizer = null
        try {
            recognizer?.cancel()
        } catch (_: Throwable) {
        }
        try {
            recognizer?.destroy()
        } catch (_: Throwable) {
        }
        session.continuation = null
        synchronized(lock) {
            if (active === session) active = null
        }
    }

    private fun postMain(block: () -> Unit) {
        try {
            mainHandler.post(block)
        } catch (_: Throwable) {
            block()
        }
    }

    private fun recordGranted(activity: ComponentActivity): Boolean =
        activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun speechError(code: Int): String = when (code) {
        SpeechRecognizer.ERROR_AUDIO -> "The microphone could not be read."
        SpeechRecognizer.ERROR_CLIENT -> "The recogniser was interrupted."
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ->
            "Microphone permission was refused."
        SpeechRecognizer.ERROR_NETWORK -> "Speech recognition needs a network right now."
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "The recognition service timed out."
        SpeechRecognizer.ERROR_NO_MATCH -> "Nothing was recognised."
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "The recogniser is busy. Try again."
        SpeechRecognizer.ERROR_SERVER -> "The recognition service refused the request."
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No speech was heard."
        else -> "Speech recognition failed (error $code)."
    }

    companion object {
        private const val AUDIO_WAIT_MS = 12_000L
        private const val SPEECH_TAG = "MobileAgentSpeech"
    }
}
