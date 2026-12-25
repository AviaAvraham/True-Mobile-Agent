// Kotlin - support/TestSupport.kt - fixture loader for JVM unit tests
package com.mobileagent.support

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

object Fixtures {
    fun text(path: String): String {
        val stream = Fixtures::class.java.getResourceAsStream("/fixtures/$path")
            ?: error("missing fixture: $path")
        return stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
    }

    fun json(path: String): JsonElement = Json.parseToJsonElement(text(path))

    fun obj(path: String): JsonObject = json(path) as JsonObject
}

/** JSON fixture element as the plain Map/List/String/Number/Boolean shapes
 * that snapshot capture parsing and PlatformFacade return. */
fun JsonElement.toPlain(): Any? = when (this) {
    is JsonNull -> null
    is JsonObject -> entries.associate { it.key to it.value.toPlain() }
    is JsonArray -> map { it.toPlain() }
    is JsonPrimitive -> when {
        isString -> content
        content == "true" -> true
        content == "false" -> false
        else -> content.toLongOrNull() ?: content.toDoubleOrNull() ?: content
    }
}
