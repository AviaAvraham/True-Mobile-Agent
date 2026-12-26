// Kotlin - ui/UiBridge.kt - UI → platform callbacks (single seam for tests)
package com.mobileagent.ui

import androidx.compose.runtime.staticCompositionLocalOf

/** Platform actions the shared UI needs. Production wires this to the
 * Activity container ([com.mobileagent.app.AppContainer]); tests pass fakes. */
class UiBridge(
    val openExternalUrl: (String) -> Unit = {},
    val toast: (String) -> Unit = {},
    val requestAllFiles: () -> Unit = {},
    val openAccessibilitySettings: suspend () -> Unit = {},
    val requestAllFilesSuspend: suspend () -> Unit = {},
    val requestMedia: suspend () -> Unit = {},
    val requestNotifications: suspend () -> Unit = {},
    val requestCalendar: suspend () -> Unit = {},
    val pickImage: suspend (source: String) -> Map<String, Any?>? = { null },
    val pickFile: suspend () -> Map<String, Any?>? = { null },
    val encodeImage: suspend (path: String, maxPx: Int) -> Map<String, Any?> = { _, _ -> emptyMap() },
    val currentLocation: suspend () -> Map<String, Any?> = { emptyMap() },
    val speech: suspend () -> String = { throw IllegalStateException("Speech is unavailable.") },
    /** Screen-loop step runner (Settings About measurement). */
    val runSteps: suspend (String) -> String = { """{"steps":0,"totalMs":0}""" },
    /** Launch another app by package (Settings termux sheet). */
    val openApp: suspend (String) -> Map<String, Any?> = { emptyMap() },
)

val LocalUiBridge = staticCompositionLocalOf { UiBridge() }
