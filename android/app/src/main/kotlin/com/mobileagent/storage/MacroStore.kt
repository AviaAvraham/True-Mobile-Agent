// Kotlin - storage/MacroStore.kt - replayable tool sequences on disk
package com.mobileagent.storage

import com.mobileagent.model.Macro
import com.mobileagent.model.MacroStep
import com.mobileagent.model.asObjectOrNull
import com.mobileagent.model.nowMicrosString
import com.mobileagent.model.tolerantJson
import kotlinx.serialization.json.JsonArray
import java.io.File
import java.time.Instant

class MacroStore(private val dir: File) {
    fun file(): File = File(dir, "macros.json")

    fun list(): List<Macro> {
        return try {
            val target = file()
            if (!target.exists()) return emptyList()
            val raw = tolerantJson.parseToJsonElement(target.readText())
            val array = raw as? JsonArray ?: return emptyList()
            array.mapNotNull { element ->
                element.asObjectOrNull()?.let { obj ->
                    try {
                        Macro.fromJsonObject(obj)
                    } catch (_: Exception) {
                        null
                    }
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun writeAll(macros: List<Macro>) {
        val target = file()
        target.parentFile?.mkdirs()
        target.writeText(
            tolerantJson.encodeToString(
                JsonArray.serializer(),
                JsonArray(macros.map { it.toJsonObject() }),
            ),
        )
    }

    fun save(name: String, steps: List<MacroStep>): Macro {
        val macros = list().toMutableList()
        val trimmed = steps.take(MAX_STEPS)
        val existing = macros.indexOfFirst {
            it.name.lowercase() == name.lowercase()
        }
        val macro = Macro(
            id = if (existing >= 0) macros[existing].id else nowMicrosString(),
            name = name,
            steps = trimmed,
            createdAt = Instant.now(),
        )
        if (existing >= 0) {
            macros[existing] = macro
        } else {
            macros.add(macro)
        }
        while (macros.size > MAX_MACROS) {
            macros.removeAt(0)
        }
        writeAll(macros)
        return macro
    }

    fun delete(name: String): Boolean {
        val macros = list().toMutableList()
        val before = macros.size
        macros.removeAll { it.name.lowercase() == name.lowercase() }
        if (macros.size == before) return false
        writeAll(macros)
        return true
    }

    fun find(name: String): Macro? =
        list().firstOrNull { it.name.lowercase() == name.lowercase() }

    companion object {
        const val MAX_MACROS = 20
        const val MAX_STEPS = 40
    }
}
