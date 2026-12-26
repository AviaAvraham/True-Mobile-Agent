// Kotlin - storage/RuntimeConfigStore.kt - agent-config.json on disk
package com.mobileagent.storage

import com.mobileagent.model.RuntimeConfig
import com.mobileagent.model.prettyJson
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.io.File

class RuntimeConfigStore(private val dir: File) {
    fun file(): File = File(dir, RuntimeConfig.FILE_NAME)

    fun read(): JsonObject {
        return try {
            val target = file()
            if (!target.exists()) return JsonObject(emptyMap())
            val raw = target.readText()
            if (raw.trim().isEmpty()) return JsonObject(emptyMap())
            val decoded = Json.parseToJsonElement(raw)
            decoded as? JsonObject ?: JsonObject(emptyMap())
        } catch (_: Exception) {
            JsonObject(emptyMap())
        }
    }

    fun write(patch: Map<String, JsonElement>) {
        val merged = read().toMutableMap()
        merged.putAll(patch)
        val target = file()
        target.parentFile?.mkdirs()
        target.writeText(
            prettyJson.encodeToString(JsonObject.serializer(), JsonObject(merged)),
        )
    }

    fun clear() {
        try {
            val target = file()
            if (target.exists()) target.delete()
        } catch (_: Exception) {
            // nothing to clean up
        }
    }
}
