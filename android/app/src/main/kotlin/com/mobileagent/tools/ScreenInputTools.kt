// Kotlin - tools/ScreenInputTools.kt - Phase 5b input, screenshot and tree tools
// (tools.dart 1982-2195: tap_sequence, screenshot, screen_ui, ui_dump, tap,
// long_press, swipe, type_text, press)
package com.mobileagent.tools

import com.mobileagent.model.Attachment
import com.mobileagent.model.asArrayOrNull
import com.mobileagent.model.asDoubleOrNull
import com.mobileagent.model.asObjectOrNull
import com.mobileagent.model.asStringOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

internal fun tapSequenceTool(): ToolDef = ToolDef(
    name = "tap_sequence",
    description = "Tap several points in one call with a delay between them. " +
        "Use it for multi-step forms instead of one call per tap.",
    parameters = schemaObj(
        props = mapOf(
            "points" to schemaStr("JSON array like [{\"x\":100,\"y\":200},{\"x\":100,\"y\":400}]"),
            "delay_ms" to schemaInt("Delay between taps, default 350", min = 50, max = 3000),
        ),
        required = listOf("points"),
    ),
    run = seq@{ args, ctx ->
        val points: JsonArray = try {
            val raw = jsonArrayArgText(args, "points") ?: ""
            Json.parseToJsonElement(raw).asArrayOrNull()
                ?: throw IllegalArgumentException("not a list")
        } catch (e: Exception) {
            return@seq ToolResult.error("points must be a JSON array: $e")
        }
        val delayMs = (args.intOrNull("delay_ms") ?: 350).coerceIn(50, 3000)
        try {
            val platform = ctx.platform
                ?: return@seq ToolResult.error("Screen control is unavailable.")
            for (point in points) {
                if (ctx.isCancelled()) break
                val map: JsonObject = point.asObjectOrNull()
                    ?: throw IllegalArgumentException("point is not an object")
                val x = map["x"].asDoubleOrNull()
                    ?: throw IllegalArgumentException("each point needs numeric x and y")
                val y = map["y"].asDoubleOrNull()
                    ?: throw IllegalArgumentException("each point needs numeric x and y")
                platform.tap(x, y)
                delay(delayMs.toLong())
            }
            ToolResult.ok("Tapped ${points.size} points")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolResult.error(e.message ?: e.toString())
        }
    },
)

internal fun screenshotTool(): ToolDef = ToolDef(
    name = "screenshot",
    description = "Capture what is on screen right now as an image you can see. " +
        "Use it to check the result of taps or to read things the UI dump misses.",
    parameters = schemaObj(emptyMap()),
    run = shot@{ _, ctx ->
        if (!ctx.settings.vision) {
            return@shot ToolResult.error(
                "The selected model is marked as text-only, so screenshots are not sent. " +
                    "Use screen_ui, or switch to a vision model in Settings.",
            )
        }
        try {
            val platform = ctx.platform
                ?: return@shot ToolResult.error("Screenshots are unavailable.")
            val capture = platform.screenshot()
            val base64 = capture["base64"] as? String ?: ""
            if (base64.isEmpty()) {
                return@shot ToolResult.error("Screenshot came back empty.")
            }
            ToolResult(
                "Screenshot of the current screen " +
                    "(${dartText(capture["width"])}x${dartText(capture["height"])}).",
                images = listOf(Attachment(base64 = base64, label = "screenshot")),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolResult.error(e.message ?: e.toString())
        }
    },
)

internal fun screenUiTool(): ToolDef = ToolDef(
    name = "screen_ui",
    description = "Raw accessibility tree dump (class, text, id, bounds, actions) of " +
        "the screen in front. Debugging tool: when ui_snapshot lines do not " +
        "explain a weird layout, this shows everything, including decorative " +
        "nodes. For acting, prefer ui_snapshot + ui_do refs.",
    parameters = schemaObj(
        props = mapOf("max_nodes" to schemaInt("Default 200", min = 20, max = 600)),
    ),
    run = screenUi@{ args, ctx ->
        val maxNodes = (args.intOrNull("max_nodes") ?: 200).coerceIn(20, 600)
        try {
            val platform = ctx.platform
                ?: return@screenUi ToolResult.error("Screen control is unavailable.")
            ToolResult.ok(capText(platform.ui(maxNodes), 8000))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolResult.error(e.message ?: e.toString())
        }
    },
)

internal fun uiDumpTool(): ToolDef = ToolDef(
    name = "ui_dump",
    description = "Alias of screen_ui: the raw accessibility tree dump for debugging " +
        "what ui_snapshot shows too compactly. Not for acting — use " +
        "ui_snapshot refs with ui_do instead.",
    parameters = schemaObj(
        props = mapOf("max_nodes" to schemaInt("Default 200", min = 20, max = 600)),
    ),
    run = dump@{ args, ctx ->
        val maxNodes = (args.intOrNull("max_nodes") ?: 200).coerceIn(20, 600)
        try {
            val platform = ctx.platform
                ?: return@dump ToolResult.error("Screen control is unavailable.")
            ToolResult.ok(capText(platform.ui(maxNodes), 8000))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolResult.error(e.message ?: e.toString())
        }
    },
)

internal fun tapTool(): ToolDef = ToolDef(
    name = "tap",
    description = "Tap the screen at pixel coordinates taken from screen_ui bounds.",
    parameters = schemaObj(
        props = mapOf(
            "x" to schemaInt("X pixel"),
            "y" to schemaInt("Y pixel"),
        ),
        required = listOf("x", "y"),
    ),
    run = tap@{ args, ctx ->
        val x = args["x"].asDoubleOrNull()
            ?: return@tap ToolResult.error("x and y are required numbers.")
        val y = args["y"].asDoubleOrNull()
            ?: return@tap ToolResult.error("x and y are required numbers.")
        try {
            val platform = ctx.platform
                ?: return@tap ToolResult.error("Screen control is unavailable.")
            val ok = platform.tap(x, y)
            ToolResult.ok(
                if (ok) {
                    "Tapped ${x.toInt()},${y.toInt()}"
                } else {
                    "Tap was not accepted (screen off or locked?)."
                },
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolResult.error(e.message ?: e.toString())
        }
    },
)

internal fun longPressTool(): ToolDef = ToolDef(
    name = "long_press",
    description = "Press and hold at pixel coordinates.",
    parameters = schemaObj(
        props = mapOf("x" to schemaInt("X pixel"), "y" to schemaInt("Y pixel")),
        required = listOf("x", "y"),
    ),
    run = hold@{ args, ctx ->
        val x = args["x"].asDoubleOrNull()
            ?: return@hold ToolResult.error("x and y are required numbers.")
        val y = args["y"].asDoubleOrNull()
            ?: return@hold ToolResult.error("x and y are required numbers.")
        try {
            val platform = ctx.platform
                ?: return@hold ToolResult.error("Screen control is unavailable.")
            val ok = platform.longPress(x, y)
            ToolResult.ok(if (ok) "Held" else "Gesture was not accepted.")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolResult.error(e.message ?: e.toString())
        }
    },
)

internal fun swipeTool(): ToolDef = ToolDef(
    name = "swipe",
    description = "Swipe or scroll from one point to another. Swipe up to scroll down the page.",
    parameters = schemaObj(
        props = mapOf(
            "x1" to schemaInt("Start X"),
            "y1" to schemaInt("Start Y"),
            "x2" to schemaInt("End X"),
            "y2" to schemaInt("End Y"),
            "duration_ms" to schemaInt("Default 300", min = 80, max = 4000),
        ),
        required = listOf("x1", "y1", "x2", "y2"),
    ),
    run = swipe@{ args, ctx ->
        val x1 = args["x1"].asDoubleOrNull()
            ?: return@swipe ToolResult.error("x1, y1, x2 and y2 are required numbers.")
        val y1 = args["y1"].asDoubleOrNull()
            ?: return@swipe ToolResult.error("x1, y1, x2 and y2 are required numbers.")
        val x2 = args["x2"].asDoubleOrNull()
            ?: return@swipe ToolResult.error("x1, y1, x2 and y2 are required numbers.")
        val y2 = args["y2"].asDoubleOrNull()
            ?: return@swipe ToolResult.error("x1, y1, x2 and y2 are required numbers.")
        val durationMs = args.intOrNull("duration_ms") ?: 300
        try {
            val platform = ctx.platform
                ?: return@swipe ToolResult.error("Screen control is unavailable.")
            val ok = platform.swipe(x1, y1, x2, y2, durationMs)
            ToolResult.ok(if (ok) "Swiped" else "Gesture was not accepted.")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolResult.error(e.message ?: e.toString())
        }
    },
)

internal fun typeTextTool(): ToolDef = ToolDef(
    name = "type_text",
    description = "Replace the text of the focused input field only. Tap the field " +
        "first (ui_do {\"tap\":\"n7\"} from a ui_snapshot), or send {\"type\":\"n7\"," +
        "\"text\":\"...\"} in a ui_do batch to target it by ref.",
    parameters = schemaObj(
        props = mapOf(
            "text" to schemaStr("Text to put in the field"),
            "submit" to schemaBool("Press enter after typing"),
        ),
        required = listOf("text"),
    ),
    run = type@{ args, ctx ->
        val text = args["text"].asStringOrNull()
            ?: return@type ToolResult.error("text is required.")
        val submit = isDartTrue(args["submit"])
        try {
            val platform = ctx.platform
                ?: return@type ToolResult.error("Screen control is unavailable.")
            val result = platform.typeText(text, submit)
            if (result["ok"] != true) {
                return@type ToolResult.error(
                    result["reason"] as? String ?: "Could not type.",
                )
            }
            val submitted = if (result["submitted"] == true) ", submitted" else ""
            ToolResult.ok("Typed ${text.length} chars$submitted.")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolResult.error(e.message ?: e.toString())
        }
    },
)

internal fun pressTool(): ToolDef = ToolDef(
    name = "press",
    description = "System key: back, home, recents, notifications, enter, or delete " +
        "(one char backspace).",
    parameters = schemaObj(
        props = mapOf(
            "key" to schemaEnum(
                "Which key",
                listOf("back", "home", "recents", "notifications", "enter", "delete"),
            ),
        ),
        required = listOf("key"),
    ),
    run = press@{ args, ctx ->
        val key = args["key"].asStringOrNull() ?: ""
        try {
            val platform = ctx.platform
                ?: return@press ToolResult.error("Screen control is unavailable.")
            val ok = platform.press(key)
            ToolResult.ok(if (ok) "Pressed $key" else "Key was not accepted.")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolResult.error(e.message ?: e.toString())
        }
    },
)
