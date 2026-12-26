// Kotlin - app/AppEvents.kt - application-scoped native-to-UI event bus and shell state
package com.mobileagent.app

import com.mobileagent.ConfirmReceiver
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/** Events pushed from native services/receivers to the Compose layer. */
sealed interface AppEvent {
    data object ControlStopped : AppEvent
    data class ConfirmAnswer(val allow: Boolean) : AppEvent
    data class OAuthRedirect(val uri: String) : AppEvent
    data object PermissionsChanged : AppEvent
    data class PermissionResult(val granted: Boolean) : AppEvent
    data class TermuxStarted(val jobId: Int, val args: Map<String, Any?>) : AppEvent
    data class TermuxOutput(val jobId: Int, val delta: String, val args: Map<String, Any?>) : AppEvent
    data class TermuxDone(val jobId: Int, val args: Map<String, Any?>) : AppEvent
}

/**
 * Application-scoped replacement for the old Flutter MethodChannel pushes and
 * MainActivity statics. Lives in AppContainer for the process lifetime, so
 * background runs keep their events when the Activity is destroyed.
 */
class AppEvents {
    private val _events = MutableSharedFlow<AppEvent>(
        replay = 0,
        extraBufferCapacity = 128,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val events: SharedFlow<AppEvent> = _events.asSharedFlow()

    private val _resumes = MutableSharedFlow<Unit>(
        replay = 0,
        extraBufferCapacity = 8,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /** Emits when the host Activity resumes (MCP OAuth resume watcher). */
    val resumes: SharedFlow<Unit> = _resumes.asSharedFlow()

    /** True while the host Activity is resumed (confirm dialog visible). */
    @Volatile
    var isInForeground: Boolean = false
        private set

    @Volatile
    private var pendingOAuthRedirect: String? = null

    fun emit(event: AppEvent) {
        _events.tryEmit(event)
    }

    fun setForeground(value: Boolean) {
        val was = isInForeground
        isInForeground = value
        if (value && !was) _resumes.tryEmit(Unit)
    }

    /** OAuth deep link captured before a listener attached; consumed once. */
    fun storeOAuthRedirect(uri: String) {
        pendingOAuthRedirect = uri
    }

    fun takeOAuthRedirect(): String? {
        val uri = pendingOAuthRedirect
        pendingOAuthRedirect = null
        return uri
    }

    /**
     * Cold (onCreate) and warm (onNewIntent) OAuth redirects share this path:
     * store for takeOAuthRedirect and push the live event. Only the Google
     * redirect scheme the manifest declares is accepted.
     */
    fun onOAuthUri(uri: String?) {
        if (uri == null || !uri.startsWith("com.googleusercontent.apps.")) return
        storeOAuthRedirect(uri)
        emit(AppEvent.OAuthRedirect(uri))
    }

    /** Routes the app-scoped stop/confirm broadcast (was MainActivity.stopReceiver). */
    fun onStopBroadcast(action: String?, allow: Boolean) {
        when (action) {
            ConfirmReceiver.ACTION_CONFIRM -> emit(AppEvent.ConfirmAnswer(allow))
            else -> emit(AppEvent.ControlStopped)
        }
    }

    fun onConfirmBroadcast(allow: Boolean) {
        emit(AppEvent.ConfirmAnswer(allow))
    }

    fun onStopRequested() {
        emit(AppEvent.ControlStopped)
    }

    fun onPermissionsChanged() {
        emit(AppEvent.PermissionsChanged)
    }

    /** Maps TermuxBridge's (method, args) pushes onto typed events. */
    fun onTermuxEvent(method: String, args: Map<String, Any?>) {
        val jobId = (args["jobId"] as? Number)?.toInt() ?: return
        val payload = args.toMap()
        when (method) {
            "termuxStarted" -> emit(AppEvent.TermuxStarted(jobId, payload))
            "termuxOutput" -> {
                val delta = payload["delta"] as? String ?: ""
                if (delta.isNotEmpty()) emit(AppEvent.TermuxOutput(jobId, delta, payload))
            }
            "termuxDone" -> emit(AppEvent.TermuxDone(jobId, payload))
        }
    }
}
