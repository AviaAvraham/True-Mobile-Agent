// Kotlin - tools/ToolPlatform.kt - platform operations used by the built-in tools
//
// Dart's tools.dart reached static `Device` bridge methods directly. Here the
// tools take a narrow interface so JVM tests can fake the device; production
// wires [PlatformFacadeToolPlatform] over PlatformFacade.
package com.mobileagent.tools

import com.mobileagent.platform.PlatformFacade

interface ToolPlatform {
    suspend fun allFiles(): Boolean
    suspend fun media(kind: String, limit: Int): List<Map<String, Any?>>
    suspend fun encodeImage(path: String, maxPx: Int = 1400, quality: Int = 82): Map<String, Any?>
    suspend fun installApk(path: String): Map<String, Any?>
    suspend fun scheduleRoutine(
        id: String,
        atMillis: Long,
        prompt: String,
        daily: Boolean = true,
        hour: Int = 7,
        minute: Int = 0,
    ): Boolean
    suspend fun cancelRoutine(id: String)
    suspend fun runCommand(
        command: String,
        workdir: String? = null,
        timeoutSec: Int = 120,
        stream: Boolean = false,
        title: String = "",
    ): Map<String, Any?>
    suspend fun detachCommand(jobId: Int): Boolean
    suspend fun startControlSession(): Boolean
    suspend fun stopControlSession(bringToFront: Boolean = true)

    // ---- phase 5b: screen & app control ------------------------------------
    suspend fun accessibilityStatus(): Map<String, Boolean>
    suspend fun ui(maxNodes: Int = 260): String
    suspend fun findUi(query: String, max: Int = 10): String
    suspend fun scrollTo(text: String, maxSwipes: Int = 6, forward: Boolean = true): String
    suspend fun waitFor(text: String, timeoutMs: Int = 4000): String
    suspend fun screenHash(): String
    suspend fun runSteps(steps: String): String
    suspend fun captureUi(maxNodes: Int = 600, changedFrom: String? = null): Map<String, Any?>
    suspend fun uiAct(
        action: String,
        captureId: Long,
        ref: Int,
        path: String,
        expected: String,
        text: String = "",
        clear: Boolean = false,
        forward: Boolean = true,
    ): Map<String, Any?>
    suspend fun tapUiText(text: String, index: Int = 0): Map<String, Any?>
    suspend fun tap(x: Double, y: Double): Boolean
    suspend fun longPress(x: Double, y: Double): Boolean
    suspend fun swipe(
        x1: Double,
        y1: Double,
        x2: Double,
        y2: Double,
        durationMs: Int = 300,
    ): Boolean
    suspend fun typeText(text: String, submit: Boolean = false): Map<String, Any?>
    suspend fun press(key: String): Boolean
    suspend fun openApp(query: String): Map<String, Any?>
    suspend fun listApps(query: String = ""): List<Map<String, Any?>>
    suspend fun screenshot(maxPx: Int = 1400, quality: Int = 82): Map<String, Any?>
    suspend fun clipboard(action: String = "get", text: String = ""): Map<String, Any?>
    suspend fun deviceInfo(): Map<String, Any?>

    // ---- phase 5c: calendar, web & links -----------------------------------
    suspend fun calendarAccess(): Boolean
    suspend fun calendar(
        query: String = "",
        days: Int = 7,
        max: Int = 20,
        calendarName: String = "",
    ): List<Map<String, Any?>>
    suspend fun calendars(): List<Map<String, Any?>>
    suspend fun calendarInsert(
        title: String,
        description: String = "",
        location: String = "",
        startMs: Long,
        endMs: Long,
        allDay: Boolean = false,
        timeZoneId: String = "",
        calendarName: String = "",
    ): Map<String, Any?>
    suspend fun calendarDelete(eventId: String, calendarName: String = ""): Map<String, Any?>
    suspend fun webOpen(url: String): Map<String, Any?>
    suspend fun webSnapshot(): Map<String, Any?>
    suspend fun webClick(index: Int): Map<String, Any?>
    suspend fun webType(index: Int, text: String, submit: Boolean = false): Map<String, Any?>
    suspend fun webEval(script: String): Map<String, Any?>
    suspend fun webClose()
    suspend fun openUrl(url: String, partial: Boolean = true)
}

class PlatformFacadeToolPlatform(private val facade: PlatformFacade) : ToolPlatform {
    override suspend fun allFiles(): Boolean = facade.allFiles()

    override suspend fun media(kind: String, limit: Int): List<Map<String, Any?>> =
        facade.media(kind, limit)

    override suspend fun encodeImage(path: String, maxPx: Int, quality: Int): Map<String, Any?> =
        facade.encodeImage(path, maxPx, quality)

    override suspend fun installApk(path: String): Map<String, Any?> = facade.installApk(path)

    override suspend fun scheduleRoutine(
        id: String,
        atMillis: Long,
        prompt: String,
        daily: Boolean,
        hour: Int,
        minute: Int,
    ): Boolean = facade.scheduleRoutine(id, atMillis, prompt, daily, hour, minute)

    override suspend fun cancelRoutine(id: String) {
        facade.cancelRoutine(id)
    }

    override suspend fun runCommand(
        command: String,
        workdir: String?,
        timeoutSec: Int,
        stream: Boolean,
        title: String,
    ): Map<String, Any?> = facade.runCommand(command, workdir, timeoutSec, stream, title)

    override suspend fun detachCommand(jobId: Int): Boolean = facade.detachCommand(jobId)

    override suspend fun startControlSession(): Boolean = facade.startControlSession()

    override suspend fun stopControlSession(bringToFront: Boolean) {
        facade.stopControlSession(bringToFront = bringToFront)
    }

    override suspend fun accessibilityStatus(): Map<String, Boolean> =
        facade.accessibilityStatus()

    override suspend fun ui(maxNodes: Int): String = facade.ui(maxNodes)

    override suspend fun findUi(query: String, max: Int): String = facade.findUi(query, max)

    override suspend fun scrollTo(text: String, maxSwipes: Int, forward: Boolean): String =
        facade.scrollTo(text, maxSwipes, forward)

    override suspend fun waitFor(text: String, timeoutMs: Int): String =
        facade.waitFor(text, timeoutMs)

    override suspend fun screenHash(): String = facade.screenHash()

    override suspend fun runSteps(steps: String): String = facade.runSteps(steps)

    override suspend fun captureUi(maxNodes: Int, changedFrom: String?): Map<String, Any?> =
        facade.captureUi(maxNodes, changedFrom)

    override suspend fun uiAct(
        action: String,
        captureId: Long,
        ref: Int,
        path: String,
        expected: String,
        text: String,
        clear: Boolean,
        forward: Boolean,
    ): Map<String, Any?> = facade.uiAct(
        action, captureId, ref, path, expected, text, clear, forward,
    )

    override suspend fun tapUiText(text: String, index: Int): Map<String, Any?> =
        facade.tapUiText(text, index)

    override suspend fun tap(x: Double, y: Double): Boolean = facade.tap(x, y)

    override suspend fun longPress(x: Double, y: Double): Boolean = facade.longPress(x, y)

    override suspend fun swipe(
        x1: Double,
        y1: Double,
        x2: Double,
        y2: Double,
        durationMs: Int,
    ): Boolean = facade.swipe(x1, y1, x2, y2, durationMs)

    override suspend fun typeText(text: String, submit: Boolean): Map<String, Any?> =
        facade.typeText(text, submit)

    override suspend fun press(key: String): Boolean = facade.press(key)

    override suspend fun openApp(query: String): Map<String, Any?> = facade.openApp(query)

    override suspend fun listApps(query: String): List<Map<String, Any?>> =
        facade.listApps(query)

    override suspend fun screenshot(maxPx: Int, quality: Int): Map<String, Any?> =
        facade.screenshot(maxPx, quality)

    override suspend fun clipboard(action: String, text: String): Map<String, Any?> =
        facade.clipboard(action, text)

    override suspend fun deviceInfo(): Map<String, Any?> = facade.deviceInfo()

    override suspend fun calendarAccess(): Boolean = facade.calendarAccess()

    override suspend fun calendar(
        query: String,
        days: Int,
        max: Int,
        calendarName: String,
    ): List<Map<String, Any?>> =
        facade.calendar(query, days, max, calendarName = calendarName)

    override suspend fun calendars(): List<Map<String, Any?>> = facade.calendars()

    override suspend fun calendarInsert(
        title: String,
        description: String,
        location: String,
        startMs: Long,
        endMs: Long,
        allDay: Boolean,
        timeZoneId: String,
        calendarName: String,
    ): Map<String, Any?> = facade.calendarInsert(
        title, description, location, startMs, endMs, allDay, timeZoneId, calendarName,
    )

    override suspend fun calendarDelete(eventId: String, calendarName: String): Map<String, Any?> =
        facade.calendarDelete(eventId, calendarName)

    override suspend fun webOpen(url: String): Map<String, Any?> = facade.webOpen(url)

    override suspend fun webSnapshot(): Map<String, Any?> = facade.webSnapshot()

    override suspend fun webClick(index: Int): Map<String, Any?> = facade.webClick(index)

    override suspend fun webType(index: Int, text: String, submit: Boolean): Map<String, Any?> =
        facade.webType(index, text, submit)

    override suspend fun webEval(script: String): Map<String, Any?> = facade.webEval(script)

    override suspend fun webClose() {
        facade.webClose()
    }

    override suspend fun openUrl(url: String, partial: Boolean) {
        facade.openUrl(url, partial)
    }
}
