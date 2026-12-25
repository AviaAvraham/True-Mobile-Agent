// Kotlin - model/Routines.kt - scheduled prompt shape
package com.mobileagent.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.LocalDateTime

@Serializable(with = RoutineSerializer::class)
data class Routine(
    val id: String = "",
    val name: String = "routine",
    val hour: Int = 7,
    val minute: Int = 0,
    val prompt: String = "",
    val daily: Boolean = true,
) {
    val label: String
        get() = "${two(hour)}:${two(minute)}${if (daily) " daily" else ""}"

    /** Next occurrence, local time. */
    fun nextRun(now: LocalDateTime = LocalDateTime.now()): LocalDateTime {
        val midnight = now.toLocalDate().atStartOfDay()
        var at = midnight.plusHours(hour.toLong()).plusMinutes(minute.toLong())
        if (!at.isAfter(now)) at = at.plusDays(1)
        return at
    }

    fun toJsonObject(): JsonObject = buildJsonObject {
        put("id", id)
        put("name", name)
        put("hour", hour)
        put("minute", minute)
        put("prompt", prompt)
        put("daily", daily)
    }

    companion object {
        private fun two(value: Int): String = value.toString().padStart(2, '0')

        fun fromJsonObject(json: JsonObject): Routine = Routine(
            id = json["id"].asStringOrNull() ?: "",
            name = json["name"].asStringOrNull() ?: "routine",
            hour = json["hour"].asIntOrNull() ?: 7,
            minute = json["minute"].asIntOrNull() ?: 0,
            prompt = json["prompt"].asStringOrNull() ?: "",
            daily = json["daily"].asBoolOrNull() ?: true,
        )
    }
}

object RoutineSerializer : JsonElementSerializer<Routine>("Routine") {
    override fun toJson(value: Routine): JsonObject = value.toJsonObject()
    override fun fromJson(json: JsonObject): Routine = Routine.fromJsonObject(json)
}
