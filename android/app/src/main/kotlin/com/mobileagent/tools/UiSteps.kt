// Kotlin - tools/UiSteps.kt - Phase 4a port of ui_do step parsing (tools.dart)
package com.mobileagent.tools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private val legacyOps = listOf(
    "tapText", "tap", "scrollTo", "waitFor", "type", "swipe", "press", "sleep",
    "find", "openApp",
)

private val compactActions = listOf(
    "tap", "type", "scroll", "toggle", "longPress", "openApp", "press",
)

private val snapshotActions = setOf("tap", "type", "scroll", "toggle", "longPress")

/**
 * One parsed ui_do step, in either form. Ref steps (tap/type/scroll/toggle/
 * longPress) carry a snapshot ref; press carries a key; openApp a query.
 */
data class UiStep(
    val action: String,
    val legacy: Boolean,
    /** nX ref for compact ref actions; the key for compact press. */
    val ref: String?,
    val params: JsonObject,
) {
    val needsSnapshot: Boolean
        get() = !legacy && action in snapshotActions
}

/**
 * Parses and validates the whole step list before anything runs. Throws
 * [IllegalArgumentException] for a bad array and [StepError] for a bad step
 * (the message already names the 1-based step number).
 */
class StepError(val index: Int, override val message: String) : Exception(message) {
    override fun toString(): String = message
}

private fun encode(element: JsonElement): String =
    Json.encodeToString(JsonElement.serializer(), element)

private fun stringValue(element: JsonElement?): String? =
    (element as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun isJsonNull(element: JsonElement?): Boolean = element == null || element is JsonNull

private fun isJsonNumber(element: JsonElement?): Boolean {
    val p = element as? JsonPrimitive ?: return false
    if (p is JsonNull || p.isString) return false
    return p.content.toDoubleOrNull() != null
}

/**
 * Argument validation for one legacy `{"op": ...}` step; throws [StepError]
 * naming the 1-based step. Mirrors what the runners actually require:
 * label steps need non-empty text, coordinate steps need numbers, openApp
 * needs one of query/app/package/text.
 */
private fun validateLegacyStep(n: Int, op: String, step: JsonObject) {
    fun bad(what: String): StepError = StepError(n, "Bad step $n: $what")

    fun needText() {
        val text = stringValue(step["text"])
        if (text == null || text.trim().isEmpty()) {
            throw bad("\"$op\" needs a non-empty \"text\".")
        }
    }

    fun needNum(key: String) {
        if (!isJsonNumber(step[key])) throw bad("\"$op\" needs a numeric \"$key\".")
    }

    when (op) {
        "tapText", "scrollTo", "waitFor", "find" -> needText()
        "type" -> if (stringValue(step["text"]) == null) {
            throw bad("\"type\" needs a \"text\" string.")
        }

        "tap" -> {
            needNum("x")
            needNum("y")
        }

        "swipe" -> {
            needNum("x1")
            needNum("y1")
            needNum("x2")
            needNum("y2")
        }

        "openApp" -> {
            val any = listOf("query", "app", "package", "text").any { key ->
                val s = stringValue(step[key])
                s != null && s.trim().isNotEmpty()
            }
            if (!any) {
                throw bad("\"openApp\" needs \"query\" (a package name or app label).")
            }
        }

        "press" -> {
            val key = step["key"]
            if (!isJsonNull(key)) {
                val s = stringValue(key)
                if (s == null || s.trim().isEmpty()) {
                    throw bad("\"press\" needs a non-empty string \"key\".")
                }
            }
        }

        "sleep" -> {
            val ms = step["ms"]
            if (!isJsonNull(ms) && !isJsonNumber(ms)) {
                throw bad("\"sleep\" needs a numeric \"ms\".")
            }
        }
    }
}

fun parseUiSteps(raw: String): List<UiStep> {
    val decoded: JsonElement = try {
        Json.parseToJsonElement(raw)
    } catch (e: Exception) {
        throw IllegalArgumentException("steps must be a JSON array: $e")
    }
    if (decoded !is JsonArray) {
        throw IllegalArgumentException("steps must be a JSON array")
    }
    if (decoded.isEmpty()) throw IllegalArgumentException("steps is empty.")
    val out = ArrayList<UiStep>(decoded.size)
    for (i in decoded.indices) {
        val rawStep = decoded[i]
        if (rawStep !is JsonObject) {
            throw StepError(i + 1, "Bad step ${i + 1}: ${encode(rawStep)}")
        }
        val stepOp = rawStep["op"]
        if (rawStep.containsKey("op")) {
            val op = stringValue(stepOp)?.trim() ?: ""
            if (op !in legacyOps) {
                throw StepError(
                    i + 1,
                    "Bad step ${i + 1}: unknown op \"$op\". Allowed ops: " +
                        "${legacyOps.joinToString(", ")}.",
                )
            }
            // Validate every op's arguments up front: a batch must fail before the
            // first step runs, never mid-flight after earlier steps took effect.
            validateLegacyStep(i + 1, op, rawStep)
            out.add(UiStep(op, legacy = true, ref = null, params = rawStep))
            continue
        }
        val actionKeys = rawStep.keys.filter { it in compactActions }
        if (actionKeys.isEmpty()) {
            throw StepError(
                i + 1,
                "Bad step ${i + 1}: ${encode(rawStep)}. Each step needs \"op\" or one " +
                    "of: ${compactActions.joinToString(", ")}.",
            )
        }
        if (actionKeys.size > 1) {
            throw StepError(
                i + 1,
                "Bad step ${i + 1}: pick exactly one action, got ${actionKeys.joinToString(", ")}.",
            )
        }
        val action = actionKeys.single()
        val value = stringValue(rawStep[action])
        if (value == null || value.trim().isEmpty()) {
            throw StepError(i + 1, "Bad step ${i + 1}: \"$action\" needs a string value.")
        }
        if (action == "type" && stringValue(rawStep["text"]) == null) {
            throw StepError(i + 1, "Bad step ${i + 1}: type needs \"text\".")
        }
        if (action == "scroll") {
            val direction = stringValue(rawStep["direction"]) ?: "forward"
            if (direction != "forward" && direction != "backward") {
                throw StepError(i + 1, "Bad step ${i + 1}: direction must be forward or backward.")
            }
        }
        out.add(UiStep(action, legacy = false, ref = value.trim(), params = rawStep))
    }
    return out
}
