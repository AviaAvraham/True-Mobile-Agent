// Kotlin - model/Models.kt - chat, tool and thread models
package com.mobileagent.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Duration
import java.time.Instant

enum class Role(val wire: String) {
    SYSTEM("system"),
    USER("user"),
    ASSISTANT("assistant"),
    TOOL("tool");

    companion object {
        fun fromWire(value: String?): Role = entries.firstOrNull { it.wire == value } ?: USER
    }
}

/** An image handed to the model, already base64 and already small enough. */
data class Attachment(
    val base64: String,
    val mime: String = "image/jpeg",
    val label: String? = null,
) {
    val dataUrl: String get() = "data:$mime;base64,$base64"

    @Suppress("unused")
    fun toJsonObject(): JsonObject = buildJsonObject {
        put("base64", base64)
        put("mime", mime)
        if (label != null) put("label", label)
    }

    companion object {
        fun fromJsonObject(json: JsonObject): Attachment = Attachment(
            base64 = json["base64"].asStringOrNull() ?: "",
            mime = json["mime"].asStringOrNull() ?: "image/jpeg",
            label = json["label"].asStringOrNull(),
        )
    }
}

data class Usage(
    val prompt: Int = 0,
    val completion: Int = 0,
    val cached: Int = 0,
    val reasoning: Int = 0,
    val listCost: Double = 0.0,
    val allowance: Double = 0.0,
) {
    val total: Int get() = prompt + completion

    val cachePercent: Int get() = cachePercentOf(cached, prompt)

    fun toJsonObject(): JsonObject = buildJsonObject {
        put("prompt", prompt)
        put("completion", completion)
        if (cached > 0) put("cached", cached)
        if (reasoning > 0) put("reasoning", reasoning)
        if (listCost > 0) put("listCost", listCost)
        if (allowance > 0) put("allowance", allowance)
    }

    companion object {
        fun fromJsonObject(json: JsonObject): Usage {
            val promptDetails = json["prompt_tokens_details"].asObjectOrNull()
            val completionDetails = json["completion_tokens_details"].asObjectOrNull()
            val opencode = json["opencode"].asObjectOrNull()
            return Usage(
                prompt = json["prompt_tokens"].asIntOrNull()
                    ?: json["prompt"].asIntOrNull() ?: 0,
                completion = json["completion_tokens"].asIntOrNull()
                    ?: json["completion"].asIntOrNull() ?: 0,
                cached = promptDetails?.get("cached_tokens").asIntOrNull()
                    ?: json["cached"].asIntOrNull() ?: 0,
                reasoning = completionDetails?.get("reasoning_tokens").asIntOrNull()
                    ?: json["reasoning"].asIntOrNull() ?: 0,
                listCost = opencode?.get("list_cost").asDoubleOrNull()
                    ?: json["listCost"].asDoubleOrNull() ?: 0.0,
                allowance = opencode?.get("allowance").asDoubleOrNull()
                    ?: json["allowance"].asDoubleOrNull() ?: 0.0,
            )
        }
    }
}

/** Whole-percent cache hit share of a [prompt]-token request: 0 when
 * nothing was cached or the prompt is empty, capped at 100. */
fun cachePercentOf(cached: Int, prompt: Int): Int {
    if (prompt <= 0 || cached <= 0) return 0
    val percent = Math.round(cached.toLong() * 100.0 / prompt).toInt()
    return if (percent > 100) 100 else percent
}

data class ToolCall(
    val id: String,
    val name: String,
    val arguments: String,
    val extraContent: JsonObject? = null,
) {
    fun toJsonObject(): JsonObject = buildJsonObject {
        put("id", id)
        put("name", name)
        put("arguments", arguments)
        if (extraContent != null && extraContent.isNotEmpty()) {
            put("extraContent", extraContent)
        }
    }

    companion object {
        fun fromJsonObject(json: JsonObject): ToolCall = ToolCall(
            id = json["id"].asStringOrNull() ?: "",
            name = json["name"].asStringOrNull() ?: "",
            arguments = json["arguments"].asStringOrNull() ?: "{}",
            extraContent = (json["extraContent"] ?: json["extra_content"])
                .asObjectOrNull()?.takeIf { it.isNotEmpty() },
        )
    }
}

@Serializable(with = ChatMessageSerializer::class)
data class ChatMessage(
    val id: String,
    val role: Role,
    val text: String = "",
    val reasoning: String = "",
    val images: List<Attachment> = emptyList(),
    val toolCalls: List<ToolCall> = emptyList(),
    val toolCallId: String? = null,
    val toolName: String? = null,
    val toolArgs: String? = null,
    val toolJobId: Int? = null,
    val isError: Boolean = false,
    val usage: Usage? = null,
    @kotlinx.serialization.Transient val streaming: Boolean = false,
    val edited: Boolean = false,
    val createdAt: Instant = Instant.now(),
) {
    fun copyWith(
        text: String? = null,
        reasoning: String? = null,
        images: List<Attachment>? = null,
        toolCalls: List<ToolCall>? = null,
        isError: Boolean? = null,
        usage: Usage? = null,
        streaming: Boolean? = null,
        edited: Boolean? = null,
        toolName: String? = null,
        toolArgs: String? = null,
        toolJobId: Int? = null,
    ): ChatMessage = ChatMessage(
        id = id,
        role = role,
        text = text ?: this.text,
        reasoning = reasoning ?: this.reasoning,
        images = images ?: this.images,
        toolCalls = toolCalls ?: this.toolCalls,
        toolCallId = toolCallId,
        toolName = toolName ?: this.toolName,
        toolArgs = toolArgs ?: this.toolArgs,
        toolJobId = toolJobId ?: this.toolJobId,
        isError = isError ?: this.isError,
        usage = usage ?: this.usage,
        streaming = streaming ?: this.streaming,
        edited = edited ?: this.edited,
        createdAt = createdAt,
    )

    /** OpenAI-compatible wire shape. */
    fun toWire(): JsonObject = when (role) {
        Role.TOOL -> buildJsonObject {
            put("role", "tool")
            put("tool_call_id", toolCallId ?: "")
            put("content", if (text.isEmpty()) "(empty)" else text)
        }
        Role.ASSISTANT -> buildJsonObject {
            put("role", "assistant")
            if (text.isEmpty()) put("content", JsonNull) else put("content", text)
            if (toolCalls.isNotEmpty()) {
                put("tool_calls", buildJsonArray {
                    for (call in toolCalls) {
                        add(buildJsonObject {
                            put("id", call.id)
                            put("type", "function")
                            put("function", buildJsonObject {
                                put("name", call.name)
                                put(
                                    "arguments",
                                    if (call.arguments.trim().isEmpty()) "{}" else call.arguments,
                                )
                            })
                            val extra = call.extraContent
                            if (extra != null && extra.isNotEmpty()) {
                                put("extra_content", extra)
                            }
                        })
                    }
                })
            }
        }
        Role.SYSTEM, Role.USER -> if (images.isEmpty()) {
            buildJsonObject {
                put("role", role.wire)
                put("content", text)
            }
        } else {
            buildJsonObject {
                put("role", role.wire)
                put("content", buildJsonArray {
                    if (text.trim().isNotEmpty()) {
                        add(buildJsonObject {
                            put("type", "text")
                            put("text", text)
                        })
                    }
                    for (image in images) {
                        add(buildJsonObject {
                            put("type", "image_url")
                            put("image_url", buildJsonObject { put("url", image.dataUrl) })
                        })
                    }
                })
            }
        }
    }

    fun toJsonObject(): JsonObject = buildJsonObject {
        put("id", id)
        put("role", role.wire)
        put("text", text)
        if (reasoning.isNotEmpty()) put("reasoning", reasoning)
        put("createdAt", createdAt.toEpochMilli())
        if (images.isNotEmpty()) {
            put("images", buildJsonArray { images.forEach { add(it.toJsonObject()) } })
        }
        if (toolCalls.isNotEmpty()) {
            put("toolCalls", buildJsonArray { toolCalls.forEach { add(it.toJsonObject()) } })
        }
        toolCallId?.let { put("toolCallId", it) }
        toolName?.let { put("toolName", it) }
        toolArgs?.let { put("toolArgs", it) }
        toolJobId?.let { put("toolJobId", it) }
        if (isError) put("isError", true)
        if (edited) put("edited", true)
        usage?.let { put("usage", it.toJsonObject()) }
    }

    companion object {
        fun fromJsonObject(json: JsonObject): ChatMessage {
            val images = json["images"].asArrayOrNull()?.mapNotNull { element ->
                element.asObjectOrNull()?.let(Attachment::fromJsonObject)
            } ?: emptyList()
            val toolCalls = json["toolCalls"].asArrayOrNull()?.mapNotNull { element ->
                element.asObjectOrNull()?.let(ToolCall::fromJsonObject)
            } ?: emptyList()
            return ChatMessage(
                id = json["id"].asStringOrNull() ?: nowMicrosString(),
                role = Role.fromWire(json["role"].asStringOrNull() ?: "user"),
                text = json["text"].asStringOrNull() ?: "",
                reasoning = json["reasoning"].asStringOrNull() ?: "",
                images = images,
                toolCalls = toolCalls,
                toolCallId = json["toolCallId"].asStringOrNull(),
                toolName = json["toolName"].asStringOrNull(),
                toolArgs = json["toolArgs"].asStringOrNull(),
                toolJobId = json["toolJobId"].asIntOrNull(),
                isError = json["isError"].asBoolOrNull() ?: false,
                usage = json["usage"].asObjectOrNull()?.let(Usage::fromJsonObject),
                edited = json["edited"].asBoolOrNull() ?: false,
                createdAt = Instant.ofEpochMilli(
                    json["createdAt"].asLongOrNull() ?: System.currentTimeMillis(),
                ),
            )
        }

        fun fromJsonString(raw: String): ChatMessage =
            tolerantJson.decodeFromString(ChatMessageSerializer, raw)
    }
}

object ChatMessageSerializer : JsonElementSerializer<ChatMessage>("ChatMessage") {
    override fun toJson(value: ChatMessage): JsonObject = value.toJsonObject()
    override fun fromJson(json: JsonObject): ChatMessage = ChatMessage.fromJsonObject(json)
}

/** Marker a tool row shows while its command is in flight. */
const val runningRowText = "running\u2026"

/** Same, after the user moved the command to the background. */
const val backgroundedRowText = "running in background\u2026"

fun isRunningText(text: String): Boolean {
    val first = text.split('\n').first().trim()
    return first == runningRowText || first == backgroundedRowText
}

fun isBackgroundedText(text: String): Boolean =
    text.split('\n').first().trim() == backgroundedRowText

/** Visible preview of a live streamed command: tail with marker stripped. */
fun commandPreviewLines(text: String, maxLines: Int = 3): List<String> {
    val lines = text.split('\n').toMutableList()
    val first = lines.first().trim()
    val kept = if (first == runningRowText || first == backgroundedRowText) {
        lines.drop(1).toMutableList()
    } else {
        lines
    }
    while (kept.isNotEmpty() && kept.last().trim().isEmpty()) {
        kept.removeAt(kept.size - 1)
    }
    return if (kept.size > maxLines) kept.takeLast(maxLines) else kept
}

/** Short label a run_command call carried in its arguments, or null. */
fun commandTitleFromArgs(args: String?): String? {
    if (args == null || args.trim().isEmpty()) return null
    return try {
        val decoded = Json.parseToJsonElement(args)
        val obj = decoded as? JsonObject ?: return null
        val title = obj["title"].asStringOrNull()
        if (title != null && title.trim().isNotEmpty()) title.trim() else null
    } catch (_: Exception) {
        null
    }
}

/** Elapsed label for a live row: `12s`, `1m05s`, `2h07m`. */
fun formatElapsed(from: Instant, now: Instant? = null): String {
    var seconds = Duration.between(from, now ?: Instant.now()).seconds
    if (seconds < 0) seconds = 0
    if (seconds < 60) return "${seconds}s"
    val minutes = seconds / 60
    if (minutes < 60) {
        return "${minutes}m${(seconds % 60).toString().padStart(2, '0')}s"
    }
    return "${minutes / 60}h${(minutes % 60).toString().padStart(2, '0')}m"
}

/** A running streamed command can be moved to the background after this long. */
val backgroundOfferAfter: Duration = Duration.ofSeconds(10)

fun canMoveToBackground(message: ChatMessage, now: Instant): Boolean {
    if (message.toolJobId == null) return false
    if (!isRunningText(message.text) || isBackgroundedText(message.text)) return false
    return Duration.between(message.createdAt, now) >= backgroundOfferAfter
}

/** One entry from a provider's /models list. */
data class ModelInfo(
    val id: String,
    val name: String? = null,
    val free: Boolean = false,
    val note: String? = null,
    val efforts: List<String> = emptyList(),
    val tools: Boolean = true,
    val vision: Boolean = false,
    val kind: String = "chat",
    val training: Boolean = false,
    val responses: Boolean = false,
) {
    val reasoning: Boolean get() = efforts.isNotEmpty()
    val chat: Boolean get() = kind == "chat" && tools
    val label: String get() = if (name.isNullOrEmpty()) id else name

    override fun toString(): String = id
}

fun modelDisplayName(catalog: List<ModelInfo>, id: String): String {
    for (model in catalog) {
        if (model.id == id) return model.label
    }
    return id
}

data class AssistantTurn(
    val text: String,
    val toolCalls: List<ToolCall>,
    val reasoning: String = "",
    val finishReason: String? = null,
    val usage: Usage? = null,
)

@Serializable(with = ThreadMetaSerializer::class)
data class ThreadMeta(
    val id: String,
    val title: String,
    val updatedAt: Instant,
    val count: Int,
) {
    fun toJsonObject(): JsonObject = buildJsonObject {
        put("id", id)
        put("title", title)
        put("updatedAt", updatedAt.toEpochMilli())
        put("count", count)
    }

    companion object {
        fun fromJsonObject(json: JsonObject): ThreadMeta = ThreadMeta(
            id = json["id"].asStringOrNull()
                ?: throw IllegalArgumentException("meta id missing"),
            title = json["title"].asStringOrNull() ?: "Chat",
            updatedAt = Instant.ofEpochMilli(json["updatedAt"].asLongOrNull() ?: 0L),
            count = json["count"].asIntOrNull() ?: 0,
        )
    }
}

object ThreadMetaSerializer : JsonElementSerializer<ThreadMeta>("ThreadMeta") {
    override fun toJson(value: ThreadMeta): JsonObject = value.toJsonObject()
    override fun fromJson(json: JsonObject): ThreadMeta = ThreadMeta.fromJsonObject(json)
}

@Serializable(with = ChatThreadSerializer::class)
class ChatThread(
    val id: String,
    var title: String = "New chat",
    val messages: MutableList<ChatMessage> = mutableListOf(),
    var updatedAt: Instant = Instant.now(),
) {
    fun toJsonObject(): JsonObject = buildJsonObject {
        put("id", id)
        put("title", title)
        put("updatedAt", updatedAt.toEpochMilli())
        put("messages", buildJsonArray { messages.forEach { add(it.toJsonObject()) } })
    }

    fun toJsonString(): String = tolerantJson.encodeToString(ChatThreadSerializer, this)

    companion object {
        fun fromJsonObject(json: JsonObject): ChatThread = ChatThread(
            id = json["id"].asStringOrNull()
                ?: throw IllegalArgumentException("thread id missing"),
            title = json["title"].asStringOrNull() ?: "New chat",
            updatedAt = Instant.ofEpochMilli(json["updatedAt"].asLongOrNull() ?: 0L),
            messages = (json["messages"].asArrayOrNull()?.mapNotNull { element ->
                element.asObjectOrNull()?.let(ChatMessage::fromJsonObject)
            } ?: emptyList()).toMutableList(),
        )

        fun fromJsonString(raw: String): ChatThread =
            tolerantJson.decodeFromString(ChatThreadSerializer, raw)
    }
}

object ChatThreadSerializer : JsonElementSerializer<ChatThread>("ChatThread") {
    override fun toJson(value: ChatThread): JsonObject = value.toJsonObject()
    override fun fromJson(json: JsonObject): ChatThread = ChatThread.fromJsonObject(json)
}
