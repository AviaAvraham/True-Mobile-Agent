// Kotlin - ui/OrientationLock.kt - portrait lock with route exemptions
// Ported from lib/ui/orientation_lock.dart (SystemChrome → Activity
// requestedOrientation).
package com.mobileagent.ui

import android.app.Activity
import android.content.pm.ActivityInfo
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import java.lang.ref.WeakReference

enum class AppDeviceOrientation { PORTRAIT_UP, LANDSCAPE_LEFT, LANDSCAPE_RIGHT }

/** Default orientations everywhere outside the internal browser. */
val kPortraitOrientations: List<AppDeviceOrientation> =
    listOf(AppDeviceOrientation.PORTRAIT_UP)

/** Orientations allowed while a rotation-exempt screen (Browser) is active.
 * Three explicit values map to Android's SCREEN_ORIENTATION_USER, which
 * overrides the manifest portrait lock while respecting auto-rotate. */
val kBrowserOrientations: List<AppDeviceOrientation> = listOf(
    AppDeviceOrientation.PORTRAIT_UP,
    AppDeviceOrientation.LANDSCAPE_LEFT,
    AppDeviceOrientation.LANDSCAPE_RIGHT,
)

/** Single source of truth for the app's preferred orientation policy. */
class OrientationLock(
    setter: ((List<AppDeviceOrientation>) -> Unit)? = null,
) {
    var setter: ((List<AppDeviceOrientation>) -> Unit)? = setter
    private val unlockTokens = linkedSetOf<Any>()

    val isRotationAllowed: Boolean get() = unlockTokens.isNotEmpty()

    val activeOrientations: List<AppDeviceOrientation>
        get() = if (isRotationAllowed) kBrowserOrientations else kPortraitOrientations

    /** Applies the currently active orientation policy unconditionally. */
    fun apply() {
        try {
            setter?.invoke(activeOrientations)
        } catch (_: Throwable) {
        }
    }

    /** Allows rotation while [token] is active. Idempotent per token. */
    fun unlock(token: Any) {
        val wasAllowed = isRotationAllowed
        unlockTokens.add(token)
        if (wasAllowed != isRotationAllowed) apply()
    }

    /** Releases [token] and restores portrait lock once no tokens remain. */
    fun lock(token: Any) {
        val wasAllowed = isRotationAllowed
        unlockTokens.remove(token)
        if (wasAllowed != isRotationAllowed) apply()
    }

    fun reset() {
        unlockTokens.clear()
    }

    /** Routes the setter to an Android Activity (portrait / SCREEN_ORIENTATION_USER). */
    fun bindActivity(activity: Activity) {
        val ref = WeakReference(activity)
        setter = { orientations ->
            val target = ref.get()
            if (target != null) {
                val value = if (orientations.size > 1) {
                    ActivityInfo.SCREEN_ORIENTATION_USER
                } else {
                    ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                }
                if (target.requestedOrientation != value) target.requestedOrientation = value
            }
        }
    }

    fun clearActivity() {
        setter = null
    }
}

/** App-wide orientation policy controller. */
val appOrientation = OrientationLock()

/**
 * Compose equivalent of Dart's AllowRotation route hook: unlocks rotation while
 * this subtree is composed (the active route) and restores portrait lock when
 * it is covered, popped, replaced or disposed.
 */
@Composable
fun AllowRotation(content: @Composable () -> Unit) {
    val token = remember { Any() }
    DisposableEffect(token) {
        appOrientation.unlock(token)
        onDispose { appOrientation.lock(token) }
    }
    content()
}
