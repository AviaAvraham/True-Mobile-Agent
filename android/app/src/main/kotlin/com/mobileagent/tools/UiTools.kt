// Kotlin - tools/UiTools.kt - Phase 5b screen-control tools (tools.dart 1565-2013)
//
// ui_find, ui_tap_text, ui_scroll_to, ui_wait_for, ui_hash, ui_do,
// start_screen_control, stop_screen_control, drive_screen_control, ui_snapshot.
package com.mobileagent.tools

import com.mobileagent.agent.ResolveFailure
import com.mobileagent.agent.ResolvedTarget
import com.mobileagent.agent.ScreenSnapshot
import com.mobileagent.agent.SnapshotCache
import com.mobileagent.agent.elementLine
import com.mobileagent.agent.formatSnapshot
import com.mobileagent.agent.resolveRef
import com.mobileagent.agent.snapshotFromCapture
import com.mobileagent.model.asArrayOrNull
import com.mobileagent.model.asBoolOrNull
import com.mobileagent.model.asDoubleOrNull
import com.mobileagent.model.asLongOrNull
import com.mobileagent.model.asObjectOrNull
import com.mobileagent.model.asStringOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// ---- JSON / map helpers -----------------------------------------------------

/** Dart string interpolation of a decoded JSON value (null prints "null"). */
internal fun dartText(element: JsonElement?): String = when (element) {
    null, is JsonNull -> "null"
    is JsonPrimitive -> element.content
    else -> element.toString()
}

/** Dart string interpolation of a platform map value. */
internal fun dartText(value: Any?): String = when (value) {
    null -> "null"
    is String -> value
    else -> value.toString()
}

internal fun isDartTrue(element: JsonElement?): Boolean {
    val p = element as? JsonPrimitive ?: return false
    if (p is JsonNull || p.isString) return false
    return p.content == "true"
}

private fun jsonObjectOf(raw: String): JsonObject? = try {
    Json.parseToJsonElement(raw).asObjectOrNull()
} catch (_: Exception) {
    null
}

private fun firstDetail(map: Map<String, Any?>?, primary: String, fallback: String): String =
    (map?.get(primary) ?: map?.get(fallback) ?: "").toString()

/** Dart's `??` skips explicit JSON nulls; Map.get returns a JsonNull object. */
private fun JsonObject.nonNull(name: String): JsonElement? {
    val value = this[name]
    return if (value == null || value is JsonNull) null else value
}

internal fun JsonObject.strOrNull(name: String): String? = this[name].asStringOrNull()

internal fun JsonObject.intOrNull(name: String): Int? = this[name].asLongOrNull()?.toInt()

// ---- trace renderers --------------------------------------------------------

/**
 * Renders a single find/scroll/wait result from the native screen loop. The
 * scroll miss tells the truth: "end" separates a list that refused to scroll
 * further from a swipe budget that ran out early.
 */
internal fun uiTrace(raw: String, miss: String): ToolResult {
    val map = jsonObjectOf(raw) ?: return ToolResult.ok(raw)
    if (!isDartTrue(map["found"])) {
        if (map.containsKey("end")) {
            val swipes = map["swipes"].asLongOrNull() ?: 0L
            return ToolResult.ok(
                if (isDartTrue(map["end"])) {
                    "Reached the end after $swipes swipe(s) and $miss"
                } else {
                    "Not found after $swipes swipe(s) and $miss " +
                        "The list can still scroll: raise max_swipes or find another route."
                },
            )
        }
        return ToolResult.ok(miss)
    }
    val match = map["match"].asObjectOrNull() ?: JsonObject(emptyMap())
    val rawBounds = match["bounds"].asArrayOrNull()
    val bounds = if (rawBounds != null && rawBounds.size >= 4) {
        (0 until 4).map { dartText(rawBounds[it]) }
    } else {
        listOf("0", "0", "0", "0")
    }
    val flags = listOfNotNull(
        if (isDartTrue(match["clickable"])) "tap" else null,
        if (isDartTrue(match["editable"])) "edit" else null,
    ).joinToString(" ")
    return ToolResult.ok(
        "${dartText(match["text"])} — ${dartText(match["class"])} " +
            "[${bounds[0]},${bounds[1]}][${bounds[2]},${bounds[3]}]" +
            (if (flags.isEmpty()) "" else " $flags") +
            " · ${map["swipes"].asLongOrNull() ?: 0L} swipe(s), " +
            "${map["elapsedMs"].asLongOrNull() ?: 0L}ms",
    )
}

/** Renders the trace of a native ui_do run. */
internal fun uiStepsTrace(raw: String): ToolResult = try {
    val map = Json.parseToJsonElement(raw).asObjectOrNull() ?: throw IllegalArgumentException("not an object")
    val trace = map["trace"].asArrayOrNull() ?: JsonArray(emptyList())
    val lines = trace.map { item ->
        val step = item.asObjectOrNull() ?: throw IllegalArgumentException("trace item is not an object")
        val icon = if (isDartTrue(step["ok"])) "ok  " else "FAIL"
        "$icon ${dartText(step["step"])}. ${dartText(step["op"])} " +
            "${dartText(step["ms"])}ms — ${dartText(step["detail"])}"
    }
    val ok = isDartTrue(map["ok"])
    val steps = map["steps"].asLongOrNull() ?: trace.size.toLong()
    val totalMs = map["totalMs"].asLongOrNull() ?: 0L
    val header = "$steps step(s) · ${totalMs}ms" +
        (if (ok) "" else " · stopped at the first failure")
    ToolResult("$header\n${lines.joinToString("\n")}", isError = !ok)
} catch (e: Exception) {
    ToolResult.error("Unreadable step result: $e")
}

private fun scrollDetail(raw: String): String {
    val map = jsonObjectOf(raw) ?: return raw
    if (isDartTrue(map["found"])) {
        val match = map["match"].asObjectOrNull()
        return "found \"${dartText(match?.get("text"))}\" after " +
            "${dartText(map["swipes"])} swipe(s)"
    }
    return if (isDartTrue(map["end"])) {
        "reached the end, not found"
    } else {
        "not found, the list can still scroll"
    }
}

private fun stepLine(
    index: Int,
    step: UiStep,
    ok: Boolean,
    startMs: Long,
    detail: String,
): String {
    val ms = System.currentTimeMillis() - startMs
    val icon = if (ok) "ok  " else "FAIL"
    return "$icon ${index + 1}. ${step.action}" +
        (if (step.needsSnapshot) " ${step.ref}" else "") +
        " ${ms}ms — $detail"
}

// ---- ui_do batch runner -----------------------------------------------------

private suspend fun runUiDoBatch(
    steps: List<UiStep>,
    snapshot: ScreenSnapshot?,
    ctx: ToolContext,
    platform: ToolPlatform,
): ToolResult {
    val started = System.currentTimeMillis()
    val lines = ArrayList<String>(steps.size + 1)
    var errorKind: String? = null
    var candidates: List<String>? = null
    var failedCapture: Map<String, Any?>? = null
    var lastHash: String? = null

    for (i in steps.indices) {
        if (ctx.isCancelled()) {
            lines.add("stop ${i + 1}. run cancelled")
            break
        }
        val step = steps[i]
        val stepStart = System.currentTimeMillis()
        var ok = true
        var detail = ""

        if (step.needsSnapshot) {
            var captured: Map<String, Any?> = emptyMap()
            var resolved: Any? = null
            var attempt = 0
            while (attempt < 8) {
                val cap = platform.captureUi(changedFrom = if (attempt == 0) lastHash else "")
                captured = cap
                if (cap["ok"] != true) break
                lastHash = cap["hash"] as? String
                val freshSnap = snapshotFromCapture(cap, SnapshotCache.nextId())
                resolved = resolveRef(
                    snapshot!!,
                    freshSnap,
                    step.ref ?: "",
                    requireEditable = step.action == "type",
                )
                if (resolved !is ResolveFailure) break
                // A screen-changing step can take seconds to render on a
                // stalled emulator: the live tree still describes the screen
                // the previous step left. Keep sampling while the same app
                // stays up; a different package can never match this ref.
                val basePkg = snapshot!!.pkg
                if (freshSnap.pkg.isNotEmpty() && basePkg.isNotEmpty() &&
                    freshSnap.pkg != basePkg
                ) {
                    break
                }
                attempt++
                if (attempt < 8) {
                    delay(250)
                }
            }
            if (captured["ok"] != true) {
                ok = false
                detail = captured["reason"] as? String ?: "no active window"
                lines.add(stepLine(i, step, ok, stepStart, detail))
                break
            }
            if (resolved is ResolveFailure) {
                errorKind = resolved.kind
                candidates = resolved.candidates
                failedCapture = captured
                lines.add(
                    stepLine(i, step, false, stepStart, "${resolved.kind}: ${resolved.message}"),
                )
                break
            }
            val target = (resolved as ResolvedTarget).element
            val acted = platform.uiAct(
                step.action,
                captureId = (captured["id"] as? Number)?.toLong() ?: 0L,
                ref = target.index,
                path = target.path.joinToString("/"),
                expected = target.label,
                text = step.params["text"].asStringOrNull() ?: "",
                clear = isDartTrue(step.params["clear"]),
                forward = (step.params["direction"].asStringOrNull() ?: "forward") != "backward",
            )
            ok = acted["ok"] == true
            detail = firstDetail(acted, "detail", "reason")
            if (!ok) {
                errorKind = errorKind ?: "ACTION_FAILED"
                candidates = listOf(elementLine(target))
                failedCapture = captured
                detail = "$detail — target was \"${target.label}\""
            }
            lines.add(stepLine(i, step, ok, stepStart, detail))
            if (!ok) break
            continue
        }

        // Non-ref steps: direct platform calls.
        // A screen-changing action takes a hash before it runs, so the next
        // ref capture waits for the new screen instead of accepting the stale
        // pre-action tree (MIUI's accessibility tree lags transitions).
        val screenChanging = step.action in
            setOf("press", "openApp", "tapText", "tap", "swipe", "scrollTo")
        val preHash = if (screenChanging) {
            try {
                platform.screenHash()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        } else {
            null
        }
        when (step.action) {
            "press" -> {
                val key = if (step.legacy) {
                    step.params["key"].asStringOrNull() ?: "back"
                } else {
                    step.ref ?: "back"
                }
                ok = platform.press(key)
                val shown = if (step.legacy) dartText(step.params["key"]) else dartText(step.ref)
                detail = "pressed $shown"
            }

            "openApp" -> {
                try {
                    val query = if (step.legacy) {
                        val raw = step.params.nonNull("query") ?: step.params.nonNull("app") ?:
                            step.params.nonNull("package") ?: step.params.nonNull("text")
                        raw.asStringOrNull() ?: ""
                    } else {
                        step.ref ?: ""
                    }
                    val result = platform.openApp(query)
                    ok = result["ok"] == true
                    val pkg = result["package"] ?: step.ref
                    detail = "opened ${dartText(pkg)}"
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    ok = false
                    detail = e.message ?: e.toString()
                }
            }

            "tapText" -> {
                val result = platform.tapUiText(
                    step.params["text"].asStringOrNull() ?: "",
                    index = (step.params.intOrNull("index") ?: 0).coerceIn(0, 19),
                )
                ok = result["ok"] == true
                detail = firstDetail(result, "detail", "reason")
            }

            "tap" -> {
                ok = platform.tap(
                    step.params["x"].asDoubleOrNull() ?: 0.0,
                    step.params["y"].asDoubleOrNull() ?: 0.0,
                )
                detail = if (ok) "tapped" else "tap refused"
            }

            "swipe" -> {
                ok = platform.swipe(
                    step.params["x1"].asDoubleOrNull() ?: 0.0,
                    step.params["y1"].asDoubleOrNull() ?: 0.0,
                    step.params["x2"].asDoubleOrNull() ?: 0.0,
                    step.params["y2"].asDoubleOrNull() ?: 0.0,
                    durationMs = step.params.intOrNull("durationMs") ?: 300,
                )
                detail = if (ok) "swiped" else "swipe refused"
            }

            "scrollTo" -> {
                val raw = platform.scrollTo(
                    step.params["text"].asStringOrNull() ?: "",
                    maxSwipes = (step.params.intOrNull("maxSwipes") ?: 6).coerceIn(1, 30),
                    forward = (step.params["direction"].asStringOrNull() ?: "forward") != "back",
                )
                ok = raw.contains("\"found\":true")
                detail = scrollDetail(raw)
            }

            "waitFor" -> {
                val raw = platform.waitFor(
                    step.params["text"].asStringOrNull() ?: "",
                    timeoutMs = step.params.intOrNull("timeoutMs") ?: 4000,
                )
                ok = raw.contains("\"found\":true")
                detail = if (ok) "appeared" else "never appeared within the timeout"
            }

            "type" -> {
                val result = platform.typeText(
                    step.params["text"].asStringOrNull() ?: "",
                    submit = isDartTrue(step.params["submit"]),
                )
                ok = result["ok"] == true
                detail = if (ok) {
                    "typed into the focused field"
                } else {
                    result["reason"] as? String ?: "type failed"
                }
            }

            "find" -> {
                val raw = platform.findUi(step.params["text"].asStringOrNull() ?: "", max = 10)
                ok = raw != "[]"
                detail = if (ok) raw else "not found"
            }

            "sleep" -> {
                val ms = (step.params.intOrNull("ms") ?: 500).coerceIn(0, 20000)
                delay(ms.toLong())
                detail = "slept ${ms}ms"
            }

            else -> {
                ok = false
                detail = "unhandled action \"${step.action}\""
            }
        }
        // The next ref capture uses the pre-action hash when the action can
        // change the screen, and the stability-only wait otherwise.
        lastHash = if (ok && preHash != null) preHash else null
        val optional = isDartTrue(step.params["optional"])
        lines.add(stepLine(i, step, ok, stepStart, detail))
        if (!ok && !optional) {
            errorKind = errorKind ?: "ACTION_FAILED"
            break
        }
    }

    // Fresh snapshot on every result so the next batch needs no extra read.
    val tailCapture: Map<String, Any?>? = failedCapture ?: try {
        platform.captureUi(changedFrom = lastHash)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
    var tail: ScreenSnapshot? = null
    if (tailCapture != null && tailCapture["ok"] == true) {
        tail = snapshotFromCapture(tailCapture, SnapshotCache.nextId())
        SnapshotCache.put(tail)
    }

    val totalMs = System.currentTimeMillis() - started
    val executed = lines.size
    val buffer = StringBuilder()
    buffer.append("$executed step(s) · ${totalMs}ms")
    if (errorKind != null) {
        buffer.append(" · stopped at step $executed ($errorKind)")
    }
    buffer.append('\n')
    buffer.append(lines.joinToString("\n"))
    if (candidates != null && candidates.isNotEmpty()) {
        buffer.append('\n')
        buffer.append("current candidates:\n")
        buffer.append(candidates.take(15).joinToString("\n"))
    } else if (candidates != null) {
        buffer.append('\n')
        buffer.append("no similar element is on screen now.\n")
    }
    if (tail != null) {
        buffer.append('\n')
        buffer.append("snapshot:\n")
        buffer.append(formatSnapshot(tail, byteBudget = 6500))
    }
    return ToolResult(buffer.toString(), isError = errorKind != null)
}

// ---- tools ------------------------------------------------------------------

internal fun uiFindTool(): ToolDef = ToolDef(
    name = "ui_find",
    description = "Find on-screen elements whose text or description contains a phrase. " +
        "Returns matches with exact bounds. Use this instead of screen_ui when you already " +
        "know what the label says: one call instead of a tree dump plus reasoning.",
    parameters = schemaObj(
        props = mapOf(
            "text" to schemaStr("Phrase to look for, case-insensitive"),
            "max" to schemaInt("Max matches, default 10", min = 1, max = 30),
        ),
        required = listOf("text"),
    ),
    run = find@{ args, ctx ->
        val text = args["text"].asStringOrNull() ?: ""
        val max = (args.intOrNull("max") ?: 10).coerceIn(1, 30)
        try {
            val platform = ctx.platform
                ?: return@find ToolResult.error("Screen control is unavailable.")
            val raw = platform.findUi(text, max)
            val list = Json.parseToJsonElement(raw).asArrayOrNull()
                ?: return@find ToolResult.error("Unreadable find result: $raw")
            if (list.isEmpty()) return@find ToolResult.ok("No match for \"$text\".")
            val lines = list.map { item ->
                val map = item.asObjectOrNull() ?: JsonObject(emptyMap())
                val bounds = map["bounds"].asArrayOrNull()
                val b = if (bounds != null && bounds.size >= 4) {
                    (0 until 4).map { dartText(bounds[it]) }
                } else {
                    listOf("0", "0", "0", "0")
                }
                val flags = listOfNotNull(
                    if (isDartTrue(map["clickable"])) "tap" else null,
                    if (isDartTrue(map["editable"])) "edit" else null,
                ).joinToString(" ")
                "${dartText(map["text"])} — ${dartText(map["class"])} " +
                    "[${b[0]},${b[1]}][${b[2]},${b[3]}]" +
                    (if (flags.isEmpty()) "" else " $flags")
            }
            ToolResult.ok(lines.joinToString("\n"))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolResult.error(e.message ?: e.toString())
        }
    },
)

internal fun uiTapTextTool(): ToolDef = ToolDef(
    name = "ui_tap_text",
    description = "Find an element by its text and tap it in one call — " +
        "semantically (the accessibility click action), not by injecting a " +
        "pixel tap, so it lands on the right thing even when the bounds " +
        "moved. Fails if nothing matches, so you see the miss instead of " +
        "tapping blind.",
    parameters = schemaObj(
        props = mapOf(
            "text" to schemaStr("Visible label to tap"),
            "index" to schemaInt("Which match, default 0", min = 0),
        ),
        required = listOf("text"),
    ),
    run = tapText@{ args, ctx ->
        val text = args["text"].asStringOrNull() ?: ""
        val index = (args.intOrNull("index") ?: 0).coerceIn(0, 19)
        try {
            val platform = ctx.platform
                ?: return@tapText ToolResult.error("Screen control is unavailable.")
            val result = platform.tapUiText(text, index)
            if (result["ok"] != true) {
                return@tapText ToolResult.error(
                    result["reason"] as? String ?: "Tap failed.",
                )
            }
            ToolResult.ok("Tapped via the click action (${dartText(result["detail"])}).")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolResult.error(e.message ?: e.toString())
        }
    },
)

internal fun uiScrollToTool(): ToolDef = ToolDef(
    name = "ui_scroll_to",
    description = "Scroll the current list until an element whose text matches appears, then " +
        "return it with bounds. The whole search runs on the phone: one call instead of " +
        "swipe + screen_ui per screen.",
    parameters = schemaObj(
        props = mapOf(
            "text" to schemaStr("Visible label to find"),
            "max_swipes" to schemaInt("Screens to try, default 6, max 30", min = 1, max = 30),
            "direction" to schemaEnum("forward or back", listOf("forward", "back")),
        ),
        required = listOf("text"),
    ),
    run = scroll@{ args, ctx ->
        val text = args["text"].asStringOrNull() ?: ""
        val maxSwipes = (args.intOrNull("max_swipes") ?: 6).coerceIn(1, 30)
        val forward = args["direction"].asStringOrNull() != "back"
        try {
            val platform = ctx.platform
                ?: return@scroll ToolResult.error("Screen control is unavailable.")
            val raw = platform.scrollTo(text, maxSwipes, forward)
            uiTrace(raw, miss = "nothing says \"$text\".")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolResult.error(e.message ?: e.toString())
        }
    },
)

internal fun uiWaitForTool(): ToolDef = ToolDef(
    name = "ui_wait_for",
    description = "Wait until an element with this text exists, polling the accessibility " +
        "tree. Cheaper and faster than wait + screen_ui: use it right after a tap that " +
        "should open a specific screen.",
    parameters = schemaObj(
        props = mapOf(
            "text" to schemaStr("Label that should appear"),
            "timeout_s" to schemaInt("Seconds to wait, default 5, max 30", min = 1, max = 30),
        ),
        required = listOf("text"),
    ),
    run = wait@{ args, ctx ->
        val text = args["text"].asStringOrNull() ?: ""
        val timeoutMs = (args.intOrNull("timeout_s") ?: 5).coerceIn(1, 30) * 1000
        try {
            val platform = ctx.platform
                ?: return@wait ToolResult.error("Screen control is unavailable.")
            val raw = platform.waitFor(text, timeoutMs)
            uiTrace(raw, miss = "\"$text\" never appeared within the timeout.")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolResult.error(e.message ?: e.toString())
        }
    },
)

internal fun uiHashTool(): ToolDef = ToolDef(
    name = "ui_hash",
    description = "A short revision hash of the visible screen text and bounds. " +
        "Compare two hashes to know whether anything changed without dumping the tree.",
    parameters = schemaObj(emptyMap()),
    run = hash@{ _, ctx ->
        try {
            val platform = ctx.platform
                ?: return@hash ToolResult.error("Screen control is unavailable.")
            ToolResult.ok(platform.screenHash())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolResult.error(e.message ?: e.toString())
        }
    },
)

internal fun uiDoTool(): ToolDef = ToolDef(
    name = "ui_do",
    description = "Run a whole sequence of screen actions in one call, then " +
        "report what happened. Use this for any screen task with two or more " +
        "steps: the whole sequence runs without a model turn between taps.\n" +
        "steps is a JSON array; each item is one action. Ref form (refs come " +
        "from ui_snapshot, pass its snapshot id):\n" +
        "  {\"tap\":\"n3\"}                        tap that element\n" +
        "  {\"type\":\"n7\",\"text\":\"hello\"}        replace the field's text " +
        "(add \"clear\":true to empty it first)\n" +
        "  {\"scroll\":\"n5\",\"direction\":\"forward\"}   or \"backward\"\n" +
        "  {\"toggle\":\"n9\"}                     flip a switch or checkbox\n" +
        "  {\"longPress\":\"n3\"}\n" +
        "  {\"openApp\":\"com.whatsapp\"}          package name or label\n" +
        "  {\"press\":\"back\"}                    back/home/recents/" +
        "notifications/enter/delete\n" +
        "Pixel/label form (no snapshot needed):\n" +
        "  {\"op\":\"tapText\",\"text\":\"Settings\"}  {\"op\":\"tap\",\"x\":540,\"y\":1200}\n" +
        "  {\"op\":\"scrollTo\",\"text\":\"About\"}  {\"op\":\"waitFor\",\"text\":\"Network\"}\n" +
        "  {\"op\":\"type\",\"text\":\"hi\"} (focused field)  {\"op\":\"swipe\",\"x1\":540," +
        "\"y1\":1700,\"x2\":540,\"y2\":700}  {\"op\":\"sleep\",\"ms\":600}\n" +
        "  {\"op\":\"find\",\"text\":\"Save\"}  {\"op\":\"openApp\",\"query\":\"Settings\"}\n" +
        "Every ref is resolved against the live screen right before it runs. " +
        "A stale or ambiguous ref stops the run immediately with " +
        "STALE_TARGET or AMBIGUOUS_TARGET plus the current candidates — " +
        "re-plan from the returned snapshot, never retry the same ref. " +
        "The result ends with a fresh snapshot, so the next batch needs no " +
        "extra read. Add \"optional\":true to a pixel/label step whose miss " +
        "should not stop the run.",
    parameters = schemaObj(
        props = mapOf(
            "steps" to schemaStr(
                "JSON array of steps, e.g. [{\"tap\":\"n3\"},{\"press\":\"back\"}]",
            ),
            "snapshotId" to schemaStr("The ui_snapshot id the refs (n3) belong to"),
        ),
        required = listOf("steps"),
    ),
    run = doSteps@{ args, ctx ->
        val rawSteps = jsonArrayArgText(args, "steps")
            ?: return@doSteps ToolResult.error("steps must be a JSON array")
        val steps: List<UiStep> = try {
            parseUiSteps(rawSteps)
        } catch (e: StepError) {
            return@doSteps ToolResult.error(e.toString())
        } catch (e: IllegalArgumentException) {
            return@doSteps ToolResult.error(e.message ?: e.toString())
        }
        if (ctx.isCancelled()) return@doSteps ToolResult.ok("Run cancelled.")
        val platform = ctx.platform
            ?: return@doSteps ToolResult.error("Screen control is unavailable.")

        // Pure pixel/label batches go to the native runner in one call;
        // anything with refs (or an app launch) runs through the resolver.
        val allLegacy = steps.all { it.legacy && it.action != "openApp" }
        if (allLegacy) {
            return@doSteps try {
                val params = JsonArray(steps.map { s -> s.params })
                uiStepsTrace(platform.runSteps(params.toString()))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ToolResult.error(e.message ?: e.toString())
            }
        }

        if (steps.any { it.needsSnapshot }) {
            val wantedId = args["snapshotId"].asStringOrNull()
            val cached = SnapshotCache.take(wantedId)
            if (cached == null) {
                val latest = SnapshotCache.last()
                return@doSteps ToolResult.error(
                    if (wantedId != null && latest != null) {
                        "Unknown snapshot id \"$wantedId\" — the live snapshot is " +
                            "${latest.id}. Take a fresh ui_snapshot and re-read the refs."
                    } else {
                        "No usable snapshot (none cached, or older than 60 s). " +
                            "Call ui_snapshot first, then pass its refs."
                    },
                )
            }
            return@doSteps runUiDoBatch(steps, cached, ctx, platform)
        }
        // No ref steps (compact press/openApp or a mixed batch): the snapshot
        // is never read, the resolver loop only touches it for refs.
        return@doSteps runUiDoBatch(steps, null, ctx, platform)
    },
)

internal fun startScreenControlTool(): ToolDef = ToolDef(
    name = "start_screen_control",
    description = "Start an explicit screen-control session: the bottom bar appears showing " +
        "your recent actions, with a Stop button for the user. Required before any " +
        "ui_*, tap, swipe, type, press or screenshot tool works. Call " +
        "stop_screen_control when the screen task is done.",
    parameters = schemaObj(emptyMap()),
    run = start@{ _, ctx ->
        if (ctx.screenSession) {
            return@start ToolResult.ok("Screen control is already started.")
        }
        val platform = ctx.platform
            ?: return@start ToolResult.error("Could not start screen control: Screen control is unavailable.")
        val started = try {
            platform.startControlSession()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return@start ToolResult.error("Could not start screen control: ${e.message}")
        }
        if (!started) {
            // No live accessibility instance right now (MIUI rebind gap). The
            // native side remembers the request and replays it on reconnect,
            // but gestures would fail until then — say so, and do NOT mark the
            // session started here, or a retry would be refused as a duplicate.
            return@start ToolResult.error(
                "Screen control service is reconnecting. Call start_screen_control again in a moment.",
            )
        }
        ctx.screenSession = true
        ctx.hadScreenSession = true
        ctx.stayedInApp = false
        val status = platform.accessibilityStatus()
        ToolResult.ok(
            "Screen control started (connected: ${status["connected"] == true}). " +
                "The user can Stop you from the bottom bar at any time; stopping brings this app to the front.",
        )
    },
)

internal fun stopScreenControlTool(): ToolDef = ToolDef(
    name = "stop_screen_control",
    description = "End the screen-control session and hide the bottom bar. Call this when " +
        "the screen task is finished. Set return_to_chat=false when the user wants to stay " +
        "in the app you just acted in (sent a message, navigated to a screen, toggled a setting), " +
        "or true when they asked a question or need to read your chat reply.",
    parameters = schemaObj(
        props = mapOf(
            "return_to_chat" to schemaBool(
                "Whether to bring Mobile Agent back to the foreground. Pass false after " +
                    "in-app actions where the user wants to stay in that app; pass true when " +
                    "returning an answer, summary, or follow-up question in chat.",
            ),
        ),
    ),
    run = stop@{ args, ctx ->
        val hint = args["return_to_chat"].asBoolOrNull()
        val bringToFront = ctx.settings.returnToChatMode.shouldBringToFront(agentHint = hint)
        val wasActive = ctx.screenSession
        ctx.screenSession = false
        ctx.stayedInApp = wasActive && !bringToFront
        ctx.platform?.stopControlSession(bringToFront = bringToFront)
        if (!bringToFront && wasActive) {
            ToolResult.ok(
                "Screen control stopped (staying in current app). Keep your final " +
                    "confirmation to one short sentence — it will also show as a brief toast.",
            )
        } else {
            ToolResult.ok("Screen control stopped.")
        }
    },
)

internal fun driveScreenControlTool(): ToolDef = ToolDef(
    name = "drive_screen_control",
    description = "Run a whole primitive sequence in ONE call, natively, with no model " +
        "round-trips between steps: tapText, waitFor, scrollTo, type, press, " +
        "swipe, tap, find, sleep, openApp. Stops at the first failed step " +
        "(mark a step \"optional\":true to continue past a miss) and returns the " +
        "trace plus a fresh snapshot. Prefer this for known flows (open the " +
        "drawer → Settings → Connections → tap add) over snapshot/step narration " +
        "across many turns. Requires start_screen_control first.",
    parameters = schemaObj(
        props = mapOf(
            "steps" to schemaStr(
                "JSON array like [{\"op\":\"tapText\",\"text\":\"Settings\"}," +
                    "{\"op\":\"waitFor\",\"text\":\"Connections\"}," +
                    "{\"op\":\"tapText\",\"text\":\"Connections\"}]",
            ),
        ),
        required = listOf("steps"),
    ),
    run = drive@{ args, ctx ->
        val raw = jsonArrayArgText(args, "steps")
            ?: return@drive ToolResult.error("steps must be a JSON array")
        val decoded: JsonElement = try {
            Json.parseToJsonElement(raw)
        } catch (_: Exception) {
            return@drive ToolResult.error("steps must be a JSON array")
        }
        val list = decoded.asArrayOrNull()
        if (list == null || list.isEmpty()) {
            return@drive ToolResult.error("steps must be a non-empty JSON array")
        }
        if (list.size > 30) {
            return@drive ToolResult.error("Too many steps (max 30 per drive). Split the flow.")
        }
        val platform = ctx.platform
            ?: return@drive ToolResult.error("Screen control is unavailable.")
        val trace = ArrayList<String>()
        var failed = false
        var chunk = ArrayList<JsonElement>()

        suspend fun flush(): Boolean {
            if (chunk.isEmpty()) return true
            val res = platform.runSteps(JsonArray(chunk).toString())
            chunk = ArrayList()
            val parsed = jsonObjectOf(res)
            if (parsed != null) {
                val steps = parsed["trace"].asArrayOrNull()
                if (steps != null) {
                    for (s in steps) {
                        if (s is JsonObject) {
                            val detailElement = s["detail"]
                            val detail = if (detailElement == null || detailElement is JsonNull) {
                                ""
                            } else {
                                dartText(detailElement)
                            }
                            trace.add("${dartText(s["op"])}: $detail")
                        }
                    }
                }
                return isDartTrue(parsed["ok"])
            }
            trace.add(res)
            return res.contains("\"ok\":true")
        }

        for (step in list) {
            if (ctx.isCancelled()) {
                trace.add("cancelled")
                failed = true
                break
            }
            if (step is JsonObject && step["op"].asStringOrNull() == "openApp") {
                if (!flush()) {
                    failed = true
                    break
                }
                val appElement = listOf("app", "query", "text", "package")
                    .map { key -> step[key] }
                    .firstOrNull { it != null && it !is JsonNull }
                val app = appElement?.let { dartText(it) } ?: ""
                val optional = isDartTrue(step["optional"])
                try {
                    val r = platform.openApp(app)
                    trace.add("openApp $app: opened=${r["ok"] == true}")
                    if (r["ok"] != true && !optional) {
                        failed = true
                        break
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    trace.add("openApp $app: ${e.message ?: e.toString()}")
                    if (!optional) {
                        failed = true
                        break
                    }
                }
                continue
            }
            chunk.add(step)
        }
        if (!failed && !flush()) failed = true

        val header = if (failed) {
            "drive stopped at step ${trace.size} of ${list.size}"
        } else {
            "drive completed ${list.size} step(s)"
        }
        var snapshotText = ""
        try {
            val cap = platform.captureUi()
            if (cap["ok"] == true) {
                val snap = snapshotFromCapture(cap, SnapshotCache.nextId())
                SnapshotCache.put(snap)
                snapshotText = "\n${formatSnapshot(snap)}"
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
        val body = "$header\n${trace.joinToString("\n")}$snapshotText"
        return@drive if (failed) ToolResult(body, isError = true) else ToolResult.ok(body)
    },
)

internal fun uiSnapshotTool(): ToolDef = ToolDef(
    name = "ui_snapshot",
    description = "Read the screen as short numbered lines: " +
        "`n3  Button   \"Search\"  id=search  enabled`. Every interactive or " +
        "labelled element gets a ref (n3) that ui_do acts on directly " +
        "({\"tap\":\"n3\"}). This is the primary way to read a screen — far " +
        "cheaper than a screenshot and precise about what is tappable.\n" +
        "The refs belong to the snapshot id in the header (screen n42 …) and " +
        "stay valid for 60 s. If the header says truncated=true, call again " +
        "with after=\"n<last ref>\" for the rest. Set bounds=true when you " +
        "need pixel coordinates for a pixel tap.",
    parameters = schemaObj(
        props = mapOf(
            "bounds" to schemaBool("Append [l,t][r,b] bounds to every line"),
            "after" to schemaStr("Continue a truncated snapshot after this ref, e.g. \"n12\""),
            "snapshot_id" to schemaStr("The snapshot id to continue (used with after)"),
        ),
    ),
    run = snap@{ args, ctx ->
        val after = args["after"].asStringOrNull()
        val wantedId = args["snapshot_id"].asStringOrNull()
        val bounds = isDartTrue(args["bounds"])
        val platform = ctx.platform
            ?: return@snap ToolResult.error("Screen control is unavailable.")
        if (after != null && after.isNotEmpty()) {
            val cached = SnapshotCache.take(wantedId)
            if (cached != null) {
                return@snap ToolResult.ok(formatSnapshot(cached, bounds = bounds, after = after))
            }
            // Expired or unknown: fall through to a fresh capture and say so.
            try {
                val cap = platform.captureUi()
                if (cap["ok"] != true) {
                    return@snap ToolResult.error(
                        cap["reason"] as? String ?: "No active window.",
                    )
                }
                val snap = snapshotFromCapture(cap, SnapshotCache.nextId())
                SnapshotCache.put(snap)
                return@snap ToolResult.ok(
                    "(the previous snapshot expired — this is a fresh capture)\n" +
                        formatSnapshot(snap, bounds = bounds),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return@snap ToolResult.error(e.message ?: e.toString())
            }
        }
        try {
            val cap = platform.captureUi()
            if (cap["ok"] != true) {
                return@snap ToolResult.error(cap["reason"] as? String ?: "No active window.")
            }
            val snap = snapshotFromCapture(cap, SnapshotCache.nextId())
            SnapshotCache.put(snap)
            ToolResult.ok(formatSnapshot(snap, bounds = bounds))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolResult.error(e.message ?: e.toString())
        }
    },
)
