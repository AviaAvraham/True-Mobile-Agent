// Kotlin - model/JsonSupport.kt - tolerant JSON config and parsing helpers
package com.mobileagent.model

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject

/** Tolerant config for stored JSON blobs. Unknown keys are ignored and
 * lenient parsing accepts the loose shapes older builds wrote. */
@OptIn(ExperimentalSerializationApi::class)
val tolerantJson: Json = Json {
    ignoreUnknownKeys = true
    isLenient = true
    encodeDefaults = true
    explicitNulls = false
}

/** Indented JSON for human-editable files (agent-config.json). */
val prettyJson: Json = Json {
    prettyPrint = true
}

fun JsonElement?.asObjectOrNull(): JsonObject? = this as? JsonObject

fun JsonElement?.asArrayOrNull(): JsonArray? = this as? JsonArray

fun JsonElement?.asStringOrNull(): String? =
    (this as? JsonPrimitive)?.takeIf { it.isString }?.content

fun JsonElement?.asIntOrNull(): Int? {
    val p = this as? JsonPrimitive ?: return null
    if (p is JsonNull) return null
    if (p.isString) {
        val text = p.content.trim()
        return text.toIntOrNull() ?: text.toDoubleOrNull()?.toInt()
    }
    return p.content.toIntOrNull() ?: p.content.toDoubleOrNull()?.toInt()
}

fun JsonElement?.asLongOrNull(): Long? {
    val p = this as? JsonPrimitive ?: return null
    if (p is JsonNull) return null
    if (p.isString) {
        val text = p.content.trim()
        return text.toLongOrNull() ?: text.toDoubleOrNull()?.toLong()
    }
    return p.content.toLongOrNull() ?: p.content.toDoubleOrNull()?.toLong()
}

fun JsonElement?.asDoubleOrNull(): Double? {
    val p = this as? JsonPrimitive ?: return null
    if (p is JsonNull) return null
    return p.content.trim().toDoubleOrNull()
}

/** Strict bool plus the loose string spellings agent-config.json may carry
 * ("true"/"yes"/"1" and their negatives). */
fun JsonElement?.asBoolOrNull(): Boolean? {
    val p = this as? JsonPrimitive ?: return null
    if (p is JsonNull) return null
    if (p.isString) {
        return when (p.content.trim().lowercase()) {
            "true", "yes", "1" -> true
            "false", "no", "0" -> false
            else -> null
        }
    }
    return p.booleanOrNull
}

fun nowMicrosString(): String {
    val now = java.time.Instant.now()
    return (now.epochSecond * 1_000_000L + now.nano / 1000L).toString()
}

/** Base for model classes whose JSON representation is hand-shaped to match
 * the Dart wire/persistence format field for field. */
abstract class JsonElementSerializer<T : Any>(
    private val serialName: String,
) : KSerializer<T> {
    override val descriptor: SerialDescriptor = buildClassSerialDescriptor(serialName)

    protected abstract fun toJson(value: T): JsonObject

    protected abstract fun fromJson(json: JsonObject): T

    override fun serialize(encoder: Encoder, value: T) {
        val jsonEncoder = encoder as? JsonEncoder
            ?: throw SerializationException("$serialName is JSON only")
        jsonEncoder.encodeJsonElement(toJson(value))
    }

    override fun deserialize(decoder: Decoder): T {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw SerializationException("$serialName is JSON only")
        val element = jsonDecoder.decodeJsonElement()
        val obj = element as? JsonObject
            ?: throw SerializationException("$serialName expects a JSON object")
        return fromJson(obj)
    }
}
