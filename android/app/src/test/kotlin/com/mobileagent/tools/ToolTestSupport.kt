// Kotlin - tools/ToolTestSupport.kt - shared fakes/builders for Phase 5 tool tests
package com.mobileagent.tools

import com.mobileagent.agent.ClassifierCall
import com.mobileagent.agent.PermissionGate
import com.mobileagent.model.MacroStep
import com.mobileagent.model.PermissionMode
import com.mobileagent.model.Settings
import com.mobileagent.storage.MacroStore
import com.mobileagent.storage.MemoryStore
import com.mobileagent.storage.RoutineStore
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Records every platform call and lets tests script replies, mirroring the
 * Dart MethodChannel mock's `deviceCalls` + `deviceReply`. */
class FakeToolPlatform : ToolPlatform {
    data class Call(val method: String, val args: Map<String, Any?>)

    val calls = mutableListOf<Call>()

    /** Optional reply hook mirroring Dart's `deviceReply`: non-null wins,
     * null falls through to the fields/defaults below. */
    var respond: (suspend (String, Map<String, Any?>) -> Any?)? = null

    var allFiles: Boolean = true
    var mediaResult: List<Map<String, Any?>> = emptyList()
    var mediaError: Exception? = null
    var encodeResult: Map<String, Any?> = mapOf(
        "base64" to "aW1n",
        "width" to 100,
        "height" to 50,
        "scaledWidth" to 80,
        "scaledHeight" to 40,
    )
    var encodeError: Exception? = null
    var installResult: Map<String, Any?> = mapOf("ok" to true, "opened" to true)
    var installError: Exception? = null
    var scheduleResult: Boolean = true
    var scheduleError: Exception? = null
    var cancelError: Exception? = null
    var runResult: Map<String, Any?> =
        mapOf("ok" to true, "exit_code" to 0, "stdout" to "out", "stderr" to "")
    var runError: Exception? = null
    var runDelayMs: Long = 0
    var detachResult: Boolean = true
    var startSessionResult: Boolean = true
    var startSessionError: Exception? = null
    var stopSessionCalls: Int = 0
    val stopBringToFrontCalls = mutableListOf<Boolean>()

    // ---- phase 5b screen / app control defaults ---------------------------
    var accessibilityConnected: Boolean = true
    var uiResult: String = ""
    var uiError: Exception? = null
    var uiFindResult: String = "[]"
    var uiFindError: Exception? = null
    var tapUiTextResult: Map<String, Any?> = mapOf("ok" to true, "detail" to "tapped \"x\"")
    var tapUiTextError: Exception? = null
    var scrollToResult: String = "{\"found\":false}"
    var scrollToError: Exception? = null
    var waitForResult: String = "{\"found\":false}"
    var waitForError: Exception? = null
    var screenHashResult: String = "none"
    var screenHashError: Exception? = null
    var runStepsResult: String =
        "{\"ok\":true,\"steps\":1,\"totalMs\":9," +
            "\"trace\":[{\"ok\":true,\"step\":1,\"op\":\"press\",\"ms\":9,\"detail\":\"home\"}]}"
    var runStepsError: Exception? = null
    var captureUiResult: Map<String, Any?> = mapOf("ok" to false, "reason" to "no window")
    var captureUiError: Exception? = null
    var uiActResult: Map<String, Any?> = mapOf("ok" to true, "detail" to "tapped \"x\"")
    var uiActError: Exception? = null
    var tapResult: Boolean = true
    var tapError: Exception? = null
    var longPressResult: Boolean = true
    var longPressError: Exception? = null
    var swipeResult: Boolean = true
    var swipeError: Exception? = null
    var typeTextResult: Map<String, Any?> = mapOf("ok" to true, "submitted" to false)
    var typeTextError: Exception? = null
    var pressResult: Boolean = true
    var pressError: Exception? = null
    var openAppResult: Map<String, Any?> = mapOf("ok" to true, "package" to "com.whatsapp")
    var openAppError: Exception? = null
    var listAppsResult: List<Map<String, Any?>> = emptyList()
    var listAppsError: Exception? = null
    var screenshotResult: Map<String, Any?> =
        mapOf("ok" to true, "base64" to "aW1n", "width" to 100, "height" to 50)
    var screenshotError: Exception? = null
    var clipboardResult: Map<String, Any?> = mapOf("ok" to true, "text" to "")
    var clipboardError: Exception? = null
    var deviceInfoResult: Map<String, Any?> = emptyMap()
    var deviceInfoError: Exception? = null

    // ---- phase 5c calendar / web / links -----------------------------------
    var calendarAccessResult: Boolean = true
    var calendarAccessError: Exception? = null
    var calendarResult: List<Map<String, Any?>> = emptyList()
    var calendarError: Exception? = null
    var calendarsResult: List<Map<String, Any?>> = emptyList()
    var calendarsError: Exception? = null
    var calendarInsertResult: Map<String, Any?> =
        mapOf("ok" to true, "id" to "1", "calendar" to "")
    var calendarInsertError: Exception? = null
    var calendarDeleteResult: Map<String, Any?> = mapOf("ok" to true)
    var calendarDeleteError: Exception? = null
    var webOpenResult: Map<String, Any?> = mapOf("ok" to true, "url" to "")
    var webOpenError: Exception? = null
    var webSnapshotResult: Map<String, Any?> = mapOf("ok" to false, "error" to "No page open.")
    var webSnapshotError: Exception? = null
    var webClickResult: Map<String, Any?> = mapOf("ok" to true)
    var webClickError: Exception? = null
    var webTypeResult: Map<String, Any?> = mapOf("ok" to true)
    var webTypeError: Exception? = null
    var webEvalResult: Map<String, Any?> = mapOf("ok" to true, "value" to "")
    var webEvalError: Exception? = null
    var webCloseError: Exception? = null
    var openUrlError: Exception? = null

    fun methods(): List<String> = calls.map { it.method }

    private suspend fun scripted(method: String, args: Map<String, Any?>): Any? {
        calls.add(Call(method, args))
        return respond?.invoke(method, args)
    }

    override suspend fun allFiles(): Boolean {
        calls.add(Call("allFiles", emptyMap()))
        return allFiles
    }

    override suspend fun media(kind: String, limit: Int): List<Map<String, Any?>> {
        calls.add(Call("media", mapOf("kind" to kind, "limit" to limit)))
        mediaError?.let { throw it }
        return mediaResult
    }

    override suspend fun encodeImage(
        path: String,
        maxPx: Int,
        quality: Int,
    ): Map<String, Any?> {
        calls.add(
            Call("encodeImage", mapOf("path" to path, "maxPx" to maxPx, "quality" to quality)),
        )
        encodeError?.let { throw it }
        return encodeResult
    }

    override suspend fun installApk(path: String): Map<String, Any?> {
        calls.add(Call("installApk", mapOf("path" to path)))
        installError?.let { throw it }
        return installResult
    }

    override suspend fun scheduleRoutine(
        id: String,
        atMillis: Long,
        prompt: String,
        daily: Boolean,
        hour: Int,
        minute: Int,
    ): Boolean {
        calls.add(
            Call(
                "scheduleRoutine",
                mapOf(
                    "id" to id,
                    "atMillis" to atMillis,
                    "prompt" to prompt,
                    "daily" to daily,
                    "hour" to hour,
                    "minute" to minute,
                ),
            ),
        )
        scheduleError?.let { throw it }
        return scheduleResult
    }

    override suspend fun cancelRoutine(id: String) {
        calls.add(Call("cancelRoutine", mapOf("id" to id)))
        cancelError?.let { throw it }
    }

    override suspend fun runCommand(
        command: String,
        workdir: String?,
        timeoutSec: Int,
        stream: Boolean,
        title: String,
    ): Map<String, Any?> {
        val args = mapOf(
            "command" to command,
            "workdir" to workdir,
            "timeoutSec" to timeoutSec,
            "stream" to stream,
            "title" to title,
        )
        calls.add(Call("runCommand", args))
        val scripted = respond?.invoke("runCommand", args)
        if (scripted != null) {
            @Suppress("UNCHECKED_CAST")
            return scripted as Map<String, Any?>
        }
        if (runDelayMs > 0) delay(runDelayMs)
        runError?.let { throw it }
        return runResult
    }

    override suspend fun detachCommand(jobId: Int): Boolean {
        calls.add(Call("detachCommand", mapOf("jobId" to jobId)))
        return detachResult
    }

    override suspend fun startControlSession(): Boolean {
        val r = scripted("startControlSession", emptyMap())
        if (r != null) return r as Boolean
        startSessionError?.let { throw it }
        return startSessionResult
    }

    override suspend fun stopControlSession(bringToFront: Boolean) {
        scripted("stopControlSession", mapOf("bringToFront" to bringToFront))
        stopSessionCalls++
        stopBringToFrontCalls.add(bringToFront)
    }

    override suspend fun accessibilityStatus(): Map<String, Boolean> {
        val r = scripted("accessibilityStatus", emptyMap())
        if (r != null) {
            @Suppress("UNCHECKED_CAST")
            return r as Map<String, Boolean>
        }
        return mapOf("enabled" to true, "connected" to accessibilityConnected)
    }

    override suspend fun ui(maxNodes: Int): String {
        val r = scripted("ui", mapOf("maxNodes" to maxNodes))
        if (r != null) return r as String
        uiError?.let { throw it }
        return uiResult
    }

    override suspend fun findUi(query: String, max: Int): String {
        val r = scripted("uiFind", mapOf("query" to query, "max" to max))
        if (r != null) return r as String
        uiFindError?.let { throw it }
        return uiFindResult
    }

    override suspend fun scrollTo(text: String, maxSwipes: Int, forward: Boolean): String {
        val r = scripted(
            "uiScrollTo",
            mapOf("text" to text, "maxSwipes" to maxSwipes, "forward" to forward),
        )
        if (r != null) return r as String
        scrollToError?.let { throw it }
        return scrollToResult
    }

    override suspend fun waitFor(text: String, timeoutMs: Int): String {
        val r = scripted("uiWaitFor", mapOf("text" to text, "timeoutMs" to timeoutMs))
        if (r != null) return r as String
        waitForError?.let { throw it }
        return waitForResult
    }

    override suspend fun screenHash(): String {
        val r = scripted("uiHash", emptyMap())
        if (r != null) return r as String
        screenHashError?.let { throw it }
        return screenHashResult
    }

    override suspend fun runSteps(steps: String): String {
        val r = scripted("uiSteps", mapOf("steps" to steps))
        if (r != null) return r as String
        runStepsError?.let { throw it }
        return runStepsResult
    }

    override suspend fun captureUi(maxNodes: Int, changedFrom: String?): Map<String, Any?> {
        val r = scripted(
            "uiCapture",
            mapOf("maxNodes" to maxNodes, "changedFrom" to changedFrom),
        )
        if (r != null) {
            @Suppress("UNCHECKED_CAST")
            return r as Map<String, Any?>
        }
        captureUiError?.let { throw it }
        return captureUiResult
    }

    override suspend fun uiAct(
        action: String,
        captureId: Long,
        ref: Int,
        path: String,
        expected: String,
        text: String,
        clear: Boolean,
        forward: Boolean,
    ): Map<String, Any?> {
        val r = scripted(
            "uiAct",
            mapOf(
                "action" to action,
                "captureId" to captureId,
                "ref" to ref,
                "path" to path,
                "expected" to expected,
                "text" to text,
                "clear" to clear,
                "direction" to if (forward) "forward" else "backward",
            ),
        )
        if (r != null) {
            @Suppress("UNCHECKED_CAST")
            return r as Map<String, Any?>
        }
        uiActError?.let { throw it }
        return uiActResult
    }

    override suspend fun tapUiText(text: String, index: Int): Map<String, Any?> {
        val r = scripted("uiTapText", mapOf("text" to text, "index" to index))
        if (r != null) {
            @Suppress("UNCHECKED_CAST")
            return r as Map<String, Any?>
        }
        tapUiTextError?.let { throw it }
        return tapUiTextResult
    }

    override suspend fun tap(x: Double, y: Double): Boolean {
        val r = scripted("tap", mapOf("x" to x, "y" to y))
        if (r != null) return r as Boolean
        tapError?.let { throw it }
        return tapResult
    }

    override suspend fun longPress(x: Double, y: Double): Boolean {
        val r = scripted("longPress", mapOf("x" to x, "y" to y))
        if (r != null) return r as Boolean
        longPressError?.let { throw it }
        return longPressResult
    }

    override suspend fun swipe(
        x1: Double,
        y1: Double,
        x2: Double,
        y2: Double,
        durationMs: Int,
    ): Boolean {
        val r = scripted(
            "swipe",
            mapOf("x1" to x1, "y1" to y1, "x2" to x2, "y2" to y2, "durationMs" to durationMs),
        )
        if (r != null) return r as Boolean
        swipeError?.let { throw it }
        return swipeResult
    }

    override suspend fun typeText(text: String, submit: Boolean): Map<String, Any?> {
        val r = scripted("typeText", mapOf("text" to text, "submit" to submit))
        if (r != null) {
            @Suppress("UNCHECKED_CAST")
            return r as Map<String, Any?>
        }
        typeTextError?.let { throw it }
        return typeTextResult
    }

    override suspend fun press(key: String): Boolean {
        val r = scripted("press", mapOf("key" to key))
        if (r != null) return r as Boolean
        pressError?.let { throw it }
        return pressResult
    }

    override suspend fun openApp(query: String): Map<String, Any?> {
        val r = scripted("openApp", mapOf("query" to query))
        if (r != null) {
            @Suppress("UNCHECKED_CAST")
            return r as Map<String, Any?>
        }
        openAppError?.let { throw it }
        return openAppResult
    }

    override suspend fun listApps(query: String): List<Map<String, Any?>> {
        val r = scripted("listApps", mapOf("query" to query))
        if (r != null) {
            @Suppress("UNCHECKED_CAST")
            return r as List<Map<String, Any?>>
        }
        listAppsError?.let { throw it }
        return listAppsResult
    }

    override suspend fun screenshot(maxPx: Int, quality: Int): Map<String, Any?> {
        val r = scripted("screenshot", mapOf("maxPx" to maxPx, "quality" to quality))
        if (r != null) {
            @Suppress("UNCHECKED_CAST")
            return r as Map<String, Any?>
        }
        screenshotError?.let { throw it }
        return screenshotResult
    }

    override suspend fun clipboard(action: String, text: String): Map<String, Any?> {
        val r = scripted("clipboard", mapOf("action" to action, "text" to text))
        if (r != null) {
            @Suppress("UNCHECKED_CAST")
            return r as Map<String, Any?>
        }
        clipboardError?.let { throw it }
        return clipboardResult
    }

    override suspend fun deviceInfo(): Map<String, Any?> {
        val r = scripted("deviceInfo", emptyMap())
        if (r != null) {
            @Suppress("UNCHECKED_CAST")
            return r as Map<String, Any?>
        }
        deviceInfoError?.let { throw it }
        return deviceInfoResult
    }

    override suspend fun calendarAccess(): Boolean {
        val r = scripted("calendarAccess", emptyMap())
        if (r != null) return r as Boolean
        calendarAccessError?.let { throw it }
        return calendarAccessResult
    }

    override suspend fun calendar(
        query: String,
        days: Int,
        max: Int,
        calendarName: String,
    ): List<Map<String, Any?>> {
        val r = scripted(
            "calendar",
            mapOf(
                "query" to query,
                "days" to days,
                "max" to max,
                "calendarName" to calendarName,
            ),
        )
        if (r != null) {
            @Suppress("UNCHECKED_CAST")
            return r as List<Map<String, Any?>>
        }
        calendarError?.let { throw it }
        return calendarResult
    }

    override suspend fun calendars(): List<Map<String, Any?>> {
        val r = scripted("calendars", emptyMap())
        if (r != null) {
            @Suppress("UNCHECKED_CAST")
            return r as List<Map<String, Any?>>
        }
        calendarsError?.let { throw it }
        return calendarsResult
    }

    override suspend fun calendarInsert(
        title: String,
        description: String,
        location: String,
        startMs: Long,
        endMs: Long,
        allDay: Boolean,
        timeZoneId: String,
        calendarName: String,
    ): Map<String, Any?> {
        val r = scripted(
            "calendarInsert",
            mapOf(
                "title" to title,
                "description" to description,
                "location" to location,
                "startMillis" to startMs,
                "endMillis" to endMs,
                "allDay" to allDay,
                "timeZoneId" to timeZoneId,
                "calendarName" to calendarName,
            ),
        )
        if (r != null) {
            @Suppress("UNCHECKED_CAST")
            return r as Map<String, Any?>
        }
        calendarInsertError?.let { throw it }
        return calendarInsertResult
    }

    override suspend fun calendarDelete(
        eventId: String,
        calendarName: String,
    ): Map<String, Any?> {
        val r = scripted(
            "calendarDelete",
            mapOf("eventId" to eventId, "calendarName" to calendarName),
        )
        if (r != null) {
            @Suppress("UNCHECKED_CAST")
            return r as Map<String, Any?>
        }
        calendarDeleteError?.let { throw it }
        return calendarDeleteResult
    }

    override suspend fun webOpen(url: String): Map<String, Any?> {
        val r = scripted("webOpen", mapOf("url" to url))
        if (r != null) {
            @Suppress("UNCHECKED_CAST")
            return r as Map<String, Any?>
        }
        webOpenError?.let { throw it }
        return webOpenResult
    }

    override suspend fun webSnapshot(): Map<String, Any?> {
        val r = scripted("webSnapshot", emptyMap())
        if (r != null) {
            @Suppress("UNCHECKED_CAST")
            return r as Map<String, Any?>
        }
        webSnapshotError?.let { throw it }
        return webSnapshotResult
    }

    override suspend fun webClick(index: Int): Map<String, Any?> {
        val r = scripted("webClick", mapOf("index" to index))
        if (r != null) {
            @Suppress("UNCHECKED_CAST")
            return r as Map<String, Any?>
        }
        webClickError?.let { throw it }
        return webClickResult
    }

    override suspend fun webType(
        index: Int,
        text: String,
        submit: Boolean,
    ): Map<String, Any?> {
        val r = scripted(
            "webType",
            mapOf("index" to index, "text" to text, "submit" to submit),
        )
        if (r != null) {
            @Suppress("UNCHECKED_CAST")
            return r as Map<String, Any?>
        }
        webTypeError?.let { throw it }
        return webTypeResult
    }

    override suspend fun webEval(script: String): Map<String, Any?> {
        val r = scripted("webEval", mapOf("script" to script))
        if (r != null) {
            @Suppress("UNCHECKED_CAST")
            return r as Map<String, Any?>
        }
        webEvalError?.let { throw it }
        return webEvalResult
    }

    override suspend fun webClose() {
        scripted("webClose", emptyMap())
        webCloseError?.let { throw it }
    }

    override suspend fun openUrl(url: String, partial: Boolean) {
        scripted("openUrl", mapOf("url" to url, "partial" to partial))
        openUrlError?.let { throw it }
    }
}

internal fun tool(name: String): ToolDef = buildTools().first { it.name == name }

internal fun argsOf(vararg pairs: Pair<String, Any?>): JsonObject = buildJsonObject {
    for ((key, value) in pairs) {
        put(key, toJsonElement(value))
    }
}

private fun toJsonElement(value: Any?): JsonElement = when (value) {
    null -> JsonNull
    is JsonElement -> value
    is String -> JsonPrimitive(value)
    is Boolean -> JsonPrimitive(value)
    is Number -> JsonPrimitive(value)
    else -> JsonPrimitive(value.toString())
}

internal fun testCtx(
    storageRoot: String,
    settings: Settings = Settings(),
    confirm: suspend (String, String) -> Boolean = { _, _ -> true },
    platform: ToolPlatform? = null,
    memory: MemoryStore? = null,
    macros: MacroStore? = null,
    routines: RoutineStore? = null,
    runner: (suspend (String, JsonObject) -> ToolResult)? = null,
    recordedSteps: () -> List<MacroStep> = { emptyList() },
    isCancelled: () -> Boolean = { false },
    mcpServers: List<McpServerConfig> = emptyList(),
    mcpServersLoader: (suspend () -> List<McpServerConfig>)? = null,
    permissionGate: PermissionGate = PermissionGate(
        classifier = ClassifierCall { _, _ ->
            throw IllegalStateException("classifier must not be called in this test")
        },
    ),
): ToolContext = ToolContext(
    settings = settings,
    confirm = confirm,
    storageRoot = storageRoot,
    platform = platform,
    memory = memory,
    macros = macros,
    routines = routines,
    runner = runner,
    recordedSteps = recordedSteps,
    isCancelled = isCancelled,
    mcpServers = mcpServers,
    mcpServersLoader = mcpServersLoader,
    permissionGate = permissionGate,
)

internal fun testSettings(
    mode: PermissionMode = PermissionMode.MANUAL,
    confirmDestructive: Boolean = true,
    allowWrites: Boolean = true,
    vision: Boolean = true,
): Settings = Settings(
    baseUrl = "https://example.invalid/v1",
    apiKey = "test",
    permissionMode = mode,
    confirmDestructive = confirmDestructive,
    allowWrites = allowWrites,
    vision = vision,
)
