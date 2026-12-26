// Kotlin - mcp/McpJson.kt - tolerant JSON helpers shared inside the mcp package
package com.mobileagent.mcp

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/** Dart `(x ?? '').toString()` for a decoded JSON element. */
internal fun mcpFlexString(element: JsonElement?): String = when (element) {
    null, JsonNull -> ""
    is JsonPrimitive -> element.content
    else -> element.toString()
}

/** Dart `x == true` against a decoded JSON element (strict bool). */
internal fun mcpIsTrue(element: JsonElement?): Boolean {
    val p = element as? JsonPrimitive ?: return false
    return !p.isString && p.booleanOrNull == true
}
