// Kotlin - storage/RoutineStore.kt - scheduled prompts on disk
package com.mobileagent.storage

import com.mobileagent.model.Routine
import com.mobileagent.model.asObjectOrNull
import com.mobileagent.model.tolerantJson
import kotlinx.serialization.json.JsonArray
import java.io.File

class RoutineStore(private val dir: File) {
    fun file(): File = File(dir, "routines.json")

    fun list(): List<Routine> {
        return try {
            val target = file()
            if (!target.exists()) return emptyList()
            val raw = tolerantJson.parseToJsonElement(target.readText())
            val array = raw as? JsonArray ?: return emptyList()
            array.mapNotNull { element ->
                element.asObjectOrNull()?.let { obj ->
                    try {
                        Routine.fromJsonObject(obj)
                    } catch (_: Exception) {
                        null
                    }
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun writeAll(routines: List<Routine>) {
        val target = file()
        target.parentFile?.mkdirs()
        target.writeText(
            tolerantJson.encodeToString(
                JsonArray.serializer(),
                JsonArray(routines.map { it.toJsonObject() }),
            ),
        )
    }

    fun save(routine: Routine): Routine {
        val routines = list().toMutableList()
        val index = routines.indexOfFirst {
            it.name.lowercase() == routine.name.lowercase()
        }
        if (index >= 0) {
            routines[index] = routine
        } else {
            routines.add(routine)
        }
        writeAll(routines)
        return routine
    }

    fun delete(name: String): Boolean {
        val routines = list().toMutableList()
        val before = routines.size
        routines.removeAll { it.name.lowercase() == name.lowercase() }
        if (routines.size == before) return false
        writeAll(routines)
        return true
    }

    fun find(name: String): Routine? =
        list().firstOrNull { it.name.lowercase() == name.lowercase() }
}
