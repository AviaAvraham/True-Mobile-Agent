// Kotlin - llm/LlmAccumulators.kt - chat-completions and responses stream accumulators
package com.mobileagent.llm

import com.mobileagent.model.AssistantTurn
import com.mobileagent.model.ToolCall
import com.mobileagent.model.Usage
import com.mobileagent.model.asArrayOrNull
import com.mobileagent.model.asIntOrNull
import com.mobileagent.model.asObjectOrNull
import com.mobileagent.model.asStringOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal val compactJson: Json = Json { encodeDefaults = true }

internal fun compactEncode(element: JsonElement): String =
    compactJson.encodeToString(JsonElement.serializer(), element)

internal fun parseJsonObjectOrNull(raw: String): JsonObject? = try {
    Json.parseToJsonElement(raw) as? JsonObject
} catch (_: Exception) {
    null
}

internal fun JsonElement?.isPresent(): Boolean = this != null && this !is JsonNull

internal fun JsonElement?.asLooseString(): String = when (this) {
    null -> "null"
    is JsonNull -> "null"
    is JsonPrimitive -> content
    else -> toString()
}

internal fun snip(text: String): String =
    if (text.length <= 400) text else text.substring(0, 400) + "..."

/** Deep-copies an object payload into a detached [JsonObject], returning null
 * when the value is missing, not an object, or empty. */
internal fun copyJsonMap(raw: JsonElement?): JsonObject? {
    val obj = raw as? JsonObject ?: return null
    if (obj.isEmpty()) return null
    return JsonObject(obj.mapValues { deepCopyJson(it.value) })
}

private fun deepCopyJson(value: JsonElement): JsonElement = when (value) {
    is JsonObject -> JsonObject(value.mapValues { deepCopyJson(it.value) })
    is JsonArray -> JsonArray(value.map { deepCopyJson(it) })
    else -> value
}

internal fun mergeExtraContent(base: JsonObject?, incoming: JsonObject): JsonObject {
    if (base == null) return incoming
    val merged = LinkedHashMap<String, JsonElement>(base)
    for ((key, value) in incoming) {
        val prev = merged[key]
        if (prev is JsonObject && value is JsonObject) {
            merged[key] = mergeExtraContent(prev, value)
        } else {
            merged[key] = value
        }
    }
    return JsonObject(merged)
}

internal fun isCompleteJson(text: String): Boolean {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return false
    return try {
        Json.parseToJsonElement(trimmed)
        true
    } catch (_: Exception) {
        false
    }
}

/** Reasoning text from one delta/message payload, across the shapes providers
 * send: `reasoning_content`, `reasoning`, `thinking`, and `reasoning_details`
 * text parts. String keys win; details are only read when no string key
 * carried anything, so a provider sending both does not double-count. */
internal fun reasoningTextOf(delta: JsonObject): String {
    val buf = StringBuilder()
    fun take(element: JsonElement?) {
        val value = element.asStringOrNull()
        if (!value.isNullOrEmpty()) buf.append(value)
    }
    take(delta["reasoning_content"])
    take(delta["reasoning"])
    take(delta["thinking"])
    if (buf.isNotEmpty()) return buf.toString()
    delta["reasoning_details"].asArrayOrNull()?.forEach { detail ->
        val obj = detail.asObjectOrNull() ?: return@forEach
        take(obj["text"])
        take(obj["summary"])
    }
    return buf.toString()
}

internal fun errorText(error: JsonElement?): String {
    if (error is JsonObject) {
        val message = error["message"].asStringOrNull()
        if (message != null) return message
        return compactEncode(error)
    }
    return when (error) {
        null -> "null"
        is JsonNull -> "null"
        is JsonPrimitive -> error.content
        else -> error.toString()
    }
}

private class CallBuilder {
    var id: String = ""
    val name: StringBuilder = StringBuilder()
    val arguments: StringBuilder = StringBuilder()
    var extraContent: JsonObject? = null
}

/** Accumulates an SSE stream (content deltas + partial tool calls) into one turn. */
class StreamAccumulator {
    private val text = StringBuilder()
    private val reasoning = StringBuilder()
    private val calls = LinkedHashMap<Int, CallBuilder>()
    var finishReason: String? = null
    var usage: Usage? = null

    /** Reasoning text from the chunk just fed, if any. */
    var lastReasoningDelta: String? = null

    fun feed(chunk: JsonObject): String? {
        lastReasoningDelta = null
        chunk["usage"].asObjectOrNull()?.let { usage = Usage.fromJsonObject(it) }
        val choices = chunk["choices"].asArrayOrNull()
        if (choices == null || choices.isEmpty()) return null
        val choice = choices.first().asObjectOrNull() ?: return null
        choice["finish_reason"].asStringOrNull()?.let { finishReason = it }
        val deltaElement = choice["delta"]
        val deltaSource = if (deltaElement == null || deltaElement is JsonNull) {
            choice["message"]
        } else {
            deltaElement
        }
        val delta = deltaSource.asObjectOrNull() ?: return null

        val reasoningChunk = reasoningTextOf(delta)
        if (reasoningChunk.isNotEmpty()) {
            reasoning.append(reasoningChunk)
            lastReasoningDelta = reasoningChunk
        }

        var appended = ""
        val content = delta["content"]
        if (content is JsonPrimitive && content.isString) {
            appended = content.content
        } else if (content is JsonArray) {
            val sb = StringBuilder()
            for (part in content) {
                val obj = part.asObjectOrNull() ?: continue
                val partText = obj["text"].asStringOrNull()
                if (partText != null) sb.append(partText)
            }
            appended = sb.toString()
        }
        if (appended.isNotEmpty()) text.append(appended)

        delta["tool_calls"].asArrayOrNull()?.let { toolCalls ->
            for (i in toolCalls.indices) {
                val raw = toolCalls[i].asObjectOrNull() ?: continue
                val index = raw["index"].asIntOrNull() ?: i
                val builder = calls.getOrPut(index) { CallBuilder() }
                raw["id"].asStringOrNull()?.takeIf { it.isNotEmpty() }?.let { builder.id = it }
                copyJsonMap(raw["extra_content"])?.let { extra ->
                    builder.extraContent = mergeExtraContent(builder.extraContent, extra)
                }
                val fn = raw["function"].asObjectOrNull() ?: continue
                val nameChunk = fn["name"].asStringOrNull()
                if (!nameChunk.isNullOrEmpty()) {
                    // Full restatement per chunk would yield "taptap"; replace instead.
                    if (builder.name.isEmpty()) {
                        builder.name.append(nameChunk)
                    } else if (nameChunk != builder.name.toString()) {
                        builder.name.clear()
                        builder.name.append(nameChunk)
                    }
                }
                val argsElement = fn["arguments"]
                val chunkArgs = when (argsElement) {
                    is JsonPrimitive -> if (argsElement.isString) argsElement.content else ""
                    is JsonObject -> compactEncode(argsElement)
                    else -> ""
                }
                if (chunkArgs.isNotEmpty()) {
                    // Some servers restate the whole call on every chunk; keep the
                    // newest complete object instead of concatenating duplicates.
                    val complete = isCompleteJson(builder.arguments.toString())
                    if (complete && chunkArgs.trimStart().startsWith("{")) {
                        builder.arguments.clear()
                    }
                    builder.arguments.append(chunkArgs)
                }
            }
        }
        return if (appended.isEmpty()) null else appended
    }

    fun build(): AssistantTurn {
        val indexes = calls.keys.sorted()
        val toolCalls = indexes.map { i ->
            val builder = calls.getValue(i)
            ToolCall(
                id = if (builder.id.isEmpty()) "call_$i" else builder.id,
                name = builder.name.toString(),
                arguments = if (builder.arguments.isEmpty()) "{}" else builder.arguments.toString(),
                extraContent = builder.extraContent,
            )
        }
        return AssistantTurn(
            text = text.toString(),
            toolCalls = toolCalls,
            reasoning = reasoning.toString(),
            finishReason = finishReason,
            usage = usage,
        )
    }
}

/** Accumulates an OpenAI Responses stream into one turn. */
class ResponsesAccumulator {
    private val text = StringBuilder()
    private val reasoning = StringBuilder()
    private val calls = LinkedHashMap<String, CallBuilder>()
    var finishReason: String? = null
    var usage: Usage? = null

    /** Reasoning text from the event just fed, if any. */
    var lastReasoningDelta: String? = null

    fun feed(chunk: JsonObject): String? {
        lastReasoningDelta = null
        when (chunk["type"].asStringOrNull() ?: "") {
            "response.reasoning_summary_text.delta", "response.reasoning_text.delta" -> {
                val delta = chunk["delta"].asStringOrNull() ?: ""
                if (delta.isNotEmpty()) {
                    reasoning.append(delta)
                    lastReasoningDelta = delta
                }
                return null
            }
            "response.output_text.delta" -> {
                val delta = chunk["delta"].asStringOrNull() ?: ""
                if (delta.isEmpty()) return null
                text.append(delta)
                return delta
            }
            "response.output_item.added" -> {
                seedFromItem(chunk["item"], replaceArgs = false)
                return null
            }
            "response.output_item.done" -> {
                val doneItem = chunk["item"]
                val doneObj = doneItem.asObjectOrNull()
                if (doneObj != null &&
                    doneObj["type"].asStringOrNull() == "reasoning" &&
                    reasoning.isEmpty()
                ) {
                    // Some gateways only attach the summary to the completed
                    // reasoning item instead of streaming deltas.
                    doneObj["summary"].asArrayOrNull()?.forEach { part ->
                        val obj = part.asObjectOrNull() ?: return@forEach
                        val partText = obj["text"].asStringOrNull()
                        if (!partText.isNullOrEmpty()) {
                            reasoning.append(partText)
                            lastReasoningDelta = partText
                        }
                    }
                    return null
                }
                seedFromItem(doneItem, replaceArgs = true)
                return null
            }
            "response.function_call_arguments.delta" -> {
                val builder = calls[elementId(chunk["item_id"])]
                val delta = chunk["delta"].asStringOrNull() ?: ""
                if (builder != null && delta.isNotEmpty()) builder.arguments.append(delta)
                return null
            }
            "response.completed", "response.incomplete" -> {
                val response = chunk["response"].asObjectOrNull()
                if (response != null) {
                    usage = responsesUsage(response["usage"])
                    if (response["status"].asStringOrNull() == "incomplete") finishReason = "length"
                }
                return null
            }
            "response.failed" -> {
                val response = chunk["response"].asObjectOrNull()
                val error = if (response != null) response["error"] else chunk["error"]
                throw LlmException(errorText(error))
            }
            "error" -> {
                val error = chunk["error"]?.takeUnless { it is JsonNull } ?: chunk
                throw LlmException(errorText(error))
            }
        }
        return null
    }

    private fun seedFromItem(raw: JsonElement?, replaceArgs: Boolean) {
        val obj = raw.asObjectOrNull() ?: return
        if (obj["type"].asStringOrNull() != "function_call") return
        val builder = calls.getOrPut(elementId(obj["id"])) { CallBuilder() }
        val callId = obj["call_id"].asStringOrNull()
        if (!callId.isNullOrEmpty()) builder.id = callId
        val name = obj["name"].asStringOrNull()
        if (!name.isNullOrEmpty()) {
            builder.name.clear()
            builder.name.append(name)
        }
        val args = obj["arguments"].asStringOrNull()
        if (!args.isNullOrEmpty() && (replaceArgs || builder.arguments.isEmpty())) {
            builder.arguments.clear()
            builder.arguments.append(args)
        }
    }

    fun build(): AssistantTurn {
        val toolCalls = calls.values.mapIndexed { index, builder ->
            ToolCall(
                id = if (builder.id.isEmpty()) "call_$index" else builder.id,
                name = builder.name.toString(),
                arguments = if (builder.arguments.isEmpty()) "{}" else builder.arguments.toString(),
            )
        }
        return AssistantTurn(
            text = text.toString(),
            toolCalls = toolCalls,
            reasoning = reasoning.toString(),
            finishReason = finishReason ?: if (toolCalls.isNotEmpty()) "tool_calls" else "stop",
            usage = usage,
        )
    }
}

private fun elementId(element: JsonElement?): String = when (element) {
    null -> ""
    is JsonNull -> ""
    is JsonPrimitive -> element.content
    else -> element.toString()
}

private fun isJsonNumber(element: JsonElement?): Boolean {
    val primitive = element as? JsonPrimitive ?: return false
    if (primitive is JsonNull || primitive.isString) return false
    return primitive.content.toDoubleOrNull() != null
}

/** Usage from a Responses payload (`input_tokens`/`output_tokens`), reshaped
 * into the chat-completions keys [Usage.fromJsonObject] reads. */
internal fun responsesUsage(raw: JsonElement?): Usage? {
    val obj = raw as? JsonObject ?: return null
    val mapped = buildJsonObject {
        obj["input_tokens"]?.let { put("prompt_tokens", it) }
        obj["output_tokens"]?.let { put("completion_tokens", it) }
        val cached = obj["input_tokens_details"].asObjectOrNull()?.get("cached_tokens")
        if (isJsonNumber(cached)) {
            put(
                "prompt_tokens_details",
                buildJsonObject { put("cached_tokens", cached!!) },
            )
        }
        val reasoningTokens = obj["output_tokens_details"].asObjectOrNull()?.get("reasoning_tokens")
        if (isJsonNumber(reasoningTokens)) {
            put(
                "completion_tokens_details",
                buildJsonObject { put("reasoning_tokens", reasoningTokens!!) },
            )
        }
    }
    return Usage.fromJsonObject(mapped)
}
