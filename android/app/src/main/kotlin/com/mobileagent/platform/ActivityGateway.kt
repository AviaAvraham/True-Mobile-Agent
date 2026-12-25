// Kotlin - platform/ActivityGateway.kt - activity-scoped calls behind cancellable suspension
package com.mobileagent.platform

import android.net.Uri
import androidx.activity.ComponentActivity
import com.mobileagent.app.AppEvent
import com.mobileagent.app.AppEvents
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean

/** Launchers registered by MainActivity and backed by ActivityResultLaunchers. */
interface ActivityLaunchers {
    fun launchPickFile()
    fun launchPickImage(source: String) {}
    fun launchPermissions(permissions: Array<String>, requestCode: Int)
}

/**
 * The only Activity-dependent surface. Holds a weak Activity reference and
 * MainActivity-registered launchers; every wait is a cancellable suspension
 * keyed by request code, so a main-thread callback can complete it without
 * any latch or blocked dispatcher.
 */
class ActivityGateway(
    private val events: AppEvents,
    mainDispatcher: CoroutineDispatcher? = null,
    private val pickTimeoutMs: Long = 5L * 60_000L,
) {
    private val mainOverride: CoroutineDispatcher? = mainDispatcher
    private val main: CoroutineDispatcher
        get() = mainOverride ?: Dispatchers.Main.immediate

    private val lock = Any()
    private var attached = false
    private var activityRef: WeakReference<ComponentActivity>? = null
    private var launchersRef: ActivityLaunchers? = null

    private val pickInFlight = AtomicBoolean(false)
    private var pickWaiter: CompletableDeferred<String?>? = null
    private val imagePickInFlight = AtomicBoolean(false)
    private var imagePickWaiter: CompletableDeferred<String?>? = null
    private val permissionWaiters = HashMap<Int, CompletableDeferred<Boolean>>()

    /** Facade hook run when the last Activity detaches (speech cancellation). */
    @Volatile
    var onDetach: (() -> Unit)? = null

    fun attach(activity: ComponentActivity, launchers: ActivityLaunchers) {
        synchronized(lock) {
            attached = true
            activityRef = WeakReference(activity)
            launchersRef = launchers
        }
    }

    fun detach(activity: ComponentActivity) {
        var detached = false
        synchronized(lock) {
            if (activityRef?.get() === activity) {
                attached = false
                activityRef = null
                launchersRef = null
                pickWaiter?.complete(null)
                pickWaiter = null
                imagePickWaiter?.complete(null)
                imagePickWaiter = null
                for (waiter in permissionWaiters.values) waiter.complete(false)
                permissionWaiters.clear()
                detached = true
            }
        }
        if (detached) {
            try {
                onDetach?.invoke()
            } catch (_: Throwable) {
            }
        }
    }

    /** Test hook: attaches launchers without constructing an Android Activity. */
    internal fun attachLaunchersForTest(launchers: ActivityLaunchers) {
        synchronized(lock) {
            attached = true
            launchersRef = launchers
        }
    }

    /** Test hook: mirrors detach() cleanup without an Android Activity handle. */
    internal fun detachForTest() {
        var cleared = false
        synchronized(lock) {
            if (attached) {
                attached = false
                activityRef = null
                launchersRef = null
                pickWaiter?.complete(null)
                pickWaiter = null
                imagePickWaiter?.complete(null)
                imagePickWaiter = null
                for (waiter in permissionWaiters.values) waiter.complete(false)
                permissionWaiters.clear()
                cleared = true
            }
        }
        if (cleared) {
            try {
                onDetach?.invoke()
            } catch (_: Throwable) {
            }
        }
    }

    fun activityOrNull(): ComponentActivity? {
        synchronized(lock) { return activityRef?.get() }
    }

    fun requireActivity(method: String): ComponentActivity {
        val activity = synchronized(lock) { activityRef?.get() }
        return activity ?: throw IllegalStateException(noActivityMessage(method))
    }

    private fun launchersFor(method: String): ActivityLaunchers {
        val launchers = synchronized(lock) {
            if (!attached) null else launchersRef
        }
        return launchers ?: throw IllegalStateException(noActivityMessage(method))
    }

    /** Waits for the document picker; null when cancelled, timed out, or a second call runs. */
    suspend fun pickFileUri(): String? {
        val launchers = launchersFor("pickFile")
        if (!pickInFlight.compareAndSet(false, true)) return null
        val deferred = CompletableDeferred<String?>()
        synchronized(lock) { pickWaiter = deferred }
        try {
            try {
                withContext(main) { launchers.launchPickFile() }
            } catch (t: Throwable) {
                onPickResultUri(null)
                if (t is kotlinx.coroutines.CancellationException) throw t
            }
            return withTimeoutOrNull(pickTimeoutMs) { deferred.await() }
        } finally {
            synchronized(lock) {
                if (pickWaiter === deferred) pickWaiter = null
            }
            pickInFlight.set(false)
        }
    }

    fun onPickResult(uri: Uri?) {
        onPickResultUri(uri?.toString())
    }

    internal fun onPickResultUri(uri: String?) {
        val waiter = synchronized(lock) {
            val current = pickWaiter
            pickWaiter = null
            current
        }
        waiter?.complete(uri)
    }

    /** Waits for the camera/gallery picker; null when cancelled, timed out, or a second call runs. */
    suspend fun pickImageUri(source: String): String? {
        val launchers = launchersFor("pickImage")
        if (!imagePickInFlight.compareAndSet(false, true)) return null
        val deferred = CompletableDeferred<String?>()
        synchronized(lock) { imagePickWaiter = deferred }
        try {
            try {
                withContext(main) { launchers.launchPickImage(source) }
            } catch (t: Throwable) {
                onPickImageResultUri(null)
                if (t is kotlinx.coroutines.CancellationException) throw t
            }
            return withTimeoutOrNull(pickTimeoutMs) { deferred.await() }
        } finally {
            synchronized(lock) {
                if (imagePickWaiter === deferred) imagePickWaiter = null
            }
            imagePickInFlight.set(false)
        }
    }

    fun onPickImageResult(uri: Uri?) {
        onPickImageResultUri(uri?.toString())
    }

    internal fun onPickImageResultUri(uri: String?) {
        val waiter = synchronized(lock) {
            val current = imagePickWaiter
            imagePickWaiter = null
            current
        }
        waiter?.complete(uri)
    }

    /** Fire-and-forget permission request; the result arrives as PermissionResult. */
    suspend fun requestPermissions(permissions: Array<String>, requestCode: Int) {
        val launchers = launchersFor("requestPermissions")
        withContext(main) { launchers.launchPermissions(permissions, requestCode) }
    }

    /** Permission request awaited by the caller (location, microphone). */
    suspend fun requestPermissionResult(
        permissions: Array<String>,
        requestCode: Int,
    ): Boolean {
        val launchers = launchersFor("requestPermissions")
        val deferred = CompletableDeferred<Boolean>()
        synchronized(lock) {
            permissionWaiters.put(requestCode, deferred)?.complete(false)
        }
        try {
            try {
                withContext(main) { launchers.launchPermissions(permissions, requestCode) }
            } catch (t: Throwable) {
                onPermissionResult(requestCode, emptyMap())
                if (t is kotlinx.coroutines.CancellationException) throw t
            }
            return deferred.await()
        } finally {
            synchronized(lock) {
                if (permissionWaiters[requestCode] === deferred) {
                    permissionWaiters.remove(requestCode)
                }
            }
        }
    }

    /**
     * MainActivity callback entry. Broadcast codes (notifications/media/calendar)
     * push a PermissionResult event like the old MainActivity did; awaited
     * codes (location/audio) resume only their own waiter.
     */
    fun onPermissionResult(requestCode: Int, grants: Map<String, Boolean>) {
        val granted = grants.values.any { it }
        val waiter = synchronized(lock) { permissionWaiters.remove(requestCode) }
        if (requestCode in BROADCAST_CODES) {
            events.emit(AppEvent.PermissionResult(granted))
        }
        waiter?.complete(granted)
    }

    fun onPermissionsChanged() {
        events.onPermissionsChanged()
    }

    companion object {
        const val REQUEST_NOTIFICATIONS = 1001
        const val REQUEST_MEDIA = 1002
        const val REQUEST_CALENDAR = 1003
        const val REQUEST_LOCATION = 1004
        const val REQUEST_AUDIO = 1005

        val BROADCAST_CODES = setOf(REQUEST_NOTIFICATIONS, REQUEST_MEDIA, REQUEST_CALENDAR)

        fun noActivityMessage(method: String): String =
            "No active activity for $method. Open Mobile Agent and try again."
    }
}
