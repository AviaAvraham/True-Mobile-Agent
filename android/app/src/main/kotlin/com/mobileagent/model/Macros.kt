// Kotlin - model/Macros.kt - recorded tool-sequence shapes
package com.mobileagent.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant

@Serializable(with = MacroStepSerializer::class)
data class MacroStep(
    val tool: String = "",
    val args: JsonObject = JsonObject(emptyMap()),
) {
    fun toJsonObject(): JsonObject = buildJsonObject {
        put("tool", tool)
        put("args", args)
    }

    companion object {
        fun fromJsonObject(json: JsonObject): MacroStep = MacroStep(
            tool = json["tool"].asStringOrNull() ?: "",
            args = json["args"].asObjectOrNull() ?: JsonObject(emptyMap()),
        )
    }
}

object MacroStepSerializer : JsonElementSerializer<MacroStep>("MacroStep") {
    override fun toJson(value: MacroStep): JsonObject = value.toJsonObject()
    override fun fromJson(json: JsonObject): MacroStep = MacroStep.fromJsonObject(json)
}

@Serializable(with = MacroSerializer::class)
data class Macro(
    val id: String = "",
    val name: String = "macro",
    val createdAt: Instant = Instant.EPOCH,
    val steps: List<MacroStep> = emptyList(),
) {
    fun toJsonObject(): JsonObject = buildJsonObject {
        put("id", id)
        put("name", name)
        put("createdAt", createdAt.toEpochMilli())
        put("steps", buildJsonArray { steps.forEach { add(it.toJsonObject()) } })
    }

    companion object {
        fun fromJsonObject(json: JsonObject): Macro = Macro(
            id = json["id"].asStringOrNull() ?: "",
            name = json["name"].asStringOrNull() ?: "macro",
            createdAt = Instant.ofEpochMilli(json["createdAt"].asLongOrNull() ?: 0L),
            steps = json["steps"].asArrayOrNull()?.mapNotNull { element ->
                element.asObjectOrNull()?.let(MacroStep::fromJsonObject)
            } ?: emptyList(),
        )
    }
}

object MacroSerializer : JsonElementSerializer<Macro>("Macro") {
    override fun toJson(value: Macro): JsonObject = value.toJsonObject()
    override fun fromJson(json: JsonObject): Macro = Macro.fromJsonObject(json)
}
