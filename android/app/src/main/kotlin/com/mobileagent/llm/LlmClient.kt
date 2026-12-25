// Kotlin - llm/LlmClient.kt - OpenAI-compatible chat client with tool calling
package com.mobileagent.llm

import com.mobileagent.model.AssistantTurn
import com.mobileagent.model.ModelInfo
import com.mobileagent.model.Settings
import com.mobileagent.model.ToolCall
import com.mobileagent.model.Usage
import com.mobileagent.model.asArrayOrNull
import com.mobileagent.model.asObjectOrNull
import com.mobileagent.model.asStringOrNull
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSource
import java.io.IOException
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class LlmException(
    override val message: String,
    val status: Int? = null,
    val retryAfter: Int? = null,
) : Exception(message) {
    override fun toString(): String = message
}

/** Wire timeout settings, matching the Dart client's connect/header/stream-idle
 * and whole-body semantics. The stream idle timeout is enforced per line by an
 * explicit watchdog, never by an overall read timeout. */
data class LlmTimeouts(
    val connect: Duration = Duration.ofSeconds(30),
    val header: Duration = Duration.ofSeconds(90),
    val streamIdle: Duration = Duration.ofSeconds(120),
    val whole: Duration = Duration.ofSeconds(120),
    val modelsConnect: Duration = Duration.ofSeconds(20),
)

/** Incremental events emitted by [LlmClient.stream]. */
sealed interface LlmStreamEvent {
    data class TextDelta(val delta: String) : LlmStreamEvent
    data class ReasoningDelta(val delta: String) : LlmStreamEvent
    data class Done(val turn: AssistantTurn) : LlmStreamEvent
}

private class ProviderHttpError(
    val status: Int,
    val body: String,
    val retryAfter: Int?,
) : Exception()

private const val STOPPED_RESPONDING =
    "The provider stopped responding. Try again, or turn streaming off in Settings."
private const val EMPTY_STREAM =
    "The provider streamed an empty response. Try turning streaming off in Settings."

class LlmClient(
    private val settings: Settings,
    private val sessionId: String? = null,
    private val httpClient: OkHttpClient = OkHttpClient(),
    baseUrl: String? = null,
    apiKey: String? = null,
    private val timeouts: LlmTimeouts = LlmTimeouts(),
    private val clock: () -> Instant = { Instant.now() },
    private val sleeper: suspend (Duration) -> Unit = { delay(it.toMillis()) },
) {
    private val baseUrlOverride: String? = baseUrl
    private val apiKeyOverride: String? = apiKey

    /** When the last `/models` fetch changed the Responses routing catalog. */
    var catalogFetchedAt: Instant? = null
        private set

    private fun effectiveBaseUrl(): String = (baseUrlOverride ?: settings.baseUrl).trim()

    private fun effectiveApiKey(): String = (apiKeyOverride ?: settings.effectiveApiKey).trim()

    /** OpenCode Go routes some models over the Responses API; routing follows
     * the catalog's `recommended_api` per model id, whatever preset carries it. */
    private fun useResponses(): Boolean =
        settings.responsesModels.contains(settings.model) ||
            synchronized(catalogResponsesIds) { catalogResponsesIds.contains(settings.model) }

    private fun uri(path: String): HttpUrl {
        var base = effectiveBaseUrl()
        if (base.isEmpty()) throw LlmException("No provider base URL set. Open Settings.")
        val suffix = "/chat/completions"
        if (base.endsWith(suffix)) base = base.substring(0, base.length - suffix.length)
        while (base.endsWith("/")) base = base.substring(0, base.length - 1)
        return (base + path).toHttpUrlOrNull()
            ?: throw LlmException("Invalid base URL: ${effectiveBaseUrl()}")
    }

    private fun headers(): Map<String, String> {
        val key = effectiveApiKey()
        val out = LinkedHashMap<String, String>()
        out["content-type"] = "application/json"
        out["user-agent"] = "MobileAgent/1.0"
        if (key.isNotEmpty()) out["authorization"] = "Bearer $key"
        // OpenCode Go uses this to keep one conversation on one route.
        if (sessionId != null) out["x-opencode-session"] = sessionId
        out["x-title"] = "Mobile Agent"
        out["http-referer"] = "https://github.com/mobileagent"
        return out
    }

    private fun buildRequest(url: HttpUrl, method: String, body: String?): Request {
        val builder = Request.Builder().url(url)
        for ((name, value) in headers()) builder.header(name, value)
        if (method == "GET") {
            builder.get()
        } else {
            builder.post(body.orEmpty().toByteArray(Charsets.UTF_8).toRequestBody(null))
        }
        return builder.build()
    }

    /** One turn over the chat wire. Deltas arrive through the callbacks; the
     * caller decides whether a failed attempt may fall back to another model. */
    suspend fun chat(
        messages: List<JsonObject>,
        tools: List<JsonObject> = emptyList(),
        onDelta: ((String) -> Unit)? = null,
        onReasoning: ((String) -> Unit)? = null,
    ): AssistantTurn {
        var emitted = false
        try {
            return chatOnce(messages, tools, { delta ->
                emitted = true
                onDelta?.invoke(delta)
            }, onReasoning)
        } catch (e: LlmException) {
            // Free tiers answer 429 with a short retry-after. One quiet retry beats
            // making the user paste the same message again.
            val wait = e.retryAfter
            if (e.status == 429 && !emitted && wait != null && wait > 0 && wait <= 45) {
                sleeper(Duration.ofSeconds(wait.toLong()))
                return chatOnce(messages, tools, onDelta, onReasoning)
            }
            throw e
        }
    }

    /** [chat] as a Flow of text/reasoning deltas followed by [LlmStreamEvent.Done]. */
    fun stream(
        messages: List<JsonObject>,
        tools: List<JsonObject> = emptyList(),
    ): Flow<LlmStreamEvent> = flow {
        val events = Channel<LlmStreamEvent>(Channel.UNLIMITED)
        coroutineScope {
            val job = launch {
                try {
                    val turn = chat(
                        messages = messages,
                        tools = tools,
                        onDelta = { events.trySend(LlmStreamEvent.TextDelta(it)) },
                        onReasoning = { events.trySend(LlmStreamEvent.ReasoningDelta(it)) },
                    )
                    events.trySend(LlmStreamEvent.Done(turn))
                    events.close()
                } catch (e: Throwable) {
                    events.close(e)
                }
            }
            try {
                for (event in events) emit(event)
            } finally {
                job.cancel()
            }
        }
    }

    private suspend fun chatOnce(
        messages: List<JsonObject>,
        tools: List<JsonObject>,
        onDelta: ((String) -> Unit)?,
        onReasoning: ((String) -> Unit)?,
        withEffort: Boolean = true,
        retryWithoutEffort: Boolean = true,
    ): AssistantTurn {
        if (messages.isEmpty()) throw LlmException("Nothing to send.")
        val maxTokens = settings.maxTokens ?: Settings.secrets.maxTokens.takeIf { it > 0 }
        val effort = settings.effortFor(settings.model)
        if (useResponses()) {
            var emittedAny = false
            try {
                return chatViaResponses(
                    messages = messages,
                    tools = tools,
                    onDelta = { delta ->
                        emittedAny = true
                        onDelta?.invoke(delta)
                    },
                    onReasoning = { reasoning ->
                        emittedAny = true
                        onReasoning?.invoke(reasoning)
                    },
                    withEffort = withEffort,
                    effort = effort,
                    maxTokens = maxTokens,
                )
            } catch (e: LlmException) {
                // A route-level reject before anything streamed falls through to
                // chat completions; a mid-stream failure stays an error.
                val routeRejected = e.status == 400 || e.status == 404 || e.status == 422
                if (!routeRejected || emittedAny) throw e
            }
        }

        val body = buildJsonObject {
            put("model", settings.model)
            put("messages", JsonArray(messages))
            if (tools.isNotEmpty()) put("tools", JsonArray(tools))
            if (tools.isNotEmpty()) put("tool_choice", "auto")
            put("stream", settings.stream)
            if (settings.stream) {
                put("stream_options", buildJsonObject { put("include_usage", true) })
            }
            settings.temperature?.let { put("temperature", it) }
            maxTokens?.let { put("max_tokens", it) }
            if (withEffort && !effort.isNullOrEmpty()) put("reasoning_effort", effort)
        }
        val request = buildRequest(uri("/chat/completions"), "POST", compactEncode(body))
        return try {
            runHttp(request, timeouts.connect, timeouts.header) { response, call ->
                if (response.code !in 200..299) {
                    val text = readWholeBody(response, call, timeouts.whole)
                    val retryAfter = response.header("Retry-After")?.trim()?.toIntOrNull()
                    throw ProviderHttpError(response.code, text, retryAfter)
                }
                val mime = mimeTypeOf(response)
                if (settings.stream && mime.contains("event-stream")) {
                    readChatStream(response, call, onDelta, onReasoning)
                } else {
                    parseWhole(readWholeBody(response, call, timeouts.whole))
                }
            }
        } catch (e: ProviderHttpError) {
            if (e.status == 400 &&
                retryWithoutEffort &&
                withEffort &&
                !effort.isNullOrEmpty() &&
                e.body.lowercase().contains("effort")
            ) {
                // Not every provider knows reasoning_effort. One retry without it
                // beats failing the whole message.
                return chatOnce(
                    messages = messages,
                    tools = tools,
                    onDelta = onDelta,
                    onReasoning = onReasoning,
                    withEffort = false,
                    retryWithoutEffort = false,
                )
            }
            val retryAfter = e.retryAfter
            val wait = when {
                retryAfter == null || retryAfter <= 0 -> ""
                retryAfter <= 45 -> " Retrying in ${retryAfter}s\u2026"
                else -> " Try again in ${retryAfter}s."
            }
            throw LlmException(
                friendlyError(e.status, e.body) + wait,
                status = e.status,
                retryAfter = retryAfter,
            )
        }
    }

    private fun readChatStream(
        response: Response,
        call: Call,
        onDelta: ((String) -> Unit)?,
        onReasoning: ((String) -> Unit)?,
    ): AssistantTurn {
        val source = response.body?.source() ?: throw LlmException(EMPTY_STREAM)
        val acc = StreamAccumulator()
        val watch = IdleWatchdog(timeouts.streamIdle.toMillis()) { call.cancel() }
        try {
            while (true) {
                watch.reset()
                val line = readStreamLine(source, watch) ?: break
                if (!line.startsWith("data:")) continue
                val payload = line.substring(5).trim()
                if (payload.isEmpty()) continue
                if (payload == "[DONE]") break
                val chunk = parseJsonObjectOrNull(payload) ?: continue
                val error = chunk["error"]
                if (error.isPresent()) throw LlmException(errorText(error))
                val delta = acc.feed(chunk)
                val reasoning = acc.lastReasoningDelta
                if (!reasoning.isNullOrEmpty()) onReasoning?.invoke(reasoning)
                if (delta != null) onDelta?.invoke(delta)
            }
            if (watch.didTimeOut()) throw LlmException(STOPPED_RESPONDING)
        } finally {
            watch.stop()
        }
        val turn = acc.build()
        if (turn.text.isEmpty() && turn.toolCalls.isEmpty()) throw LlmException(EMPTY_STREAM)
        return turn
    }

    /** One turn over the OpenAI Responses API (`/responses`). */
    private suspend fun chatViaResponses(
        messages: List<JsonObject>,
        tools: List<JsonObject>,
        onDelta: ((String) -> Unit)?,
        onReasoning: ((String) -> Unit)?,
        withEffort: Boolean,
        effort: String?,
        maxTokens: Int?,
    ): AssistantTurn {
        var emitted = false
        val deltaSink: (String) -> Unit = { delta ->
            emitted = true
            onDelta?.invoke(delta)
        }
        val reasoningSink: (String) -> Unit = { reasoning ->
            emitted = true
            onReasoning?.invoke(reasoning)
        }
        try {
            return responsesAttempt(
                messages = messages,
                tools = tools,
                withEffort = withEffort,
                effort = effort,
                maxTokens = maxTokens,
                includeReasoning = true,
                onDelta = deltaSink,
                onReasoning = reasoningSink,
            )
        } catch (e: LlmException) {
            // A model/gateway that rejects the reasoning object gets one retry
            // without it: the summary text is lost, the turn is not.
            val lower = e.message.lowercase()
            val mentionsReasoning = lower.contains("reasoning") || lower.contains("effort")
            if (!emitted && e.status == 400 && mentionsReasoning) {
                return responsesAttempt(
                    messages = messages,
                    tools = tools,
                    withEffort = withEffort,
                    effort = effort,
                    maxTokens = maxTokens,
                    includeReasoning = false,
                    onDelta = deltaSink,
                    onReasoning = reasoningSink,
                )
            }
            throw e
        }
    }

    private suspend fun responsesAttempt(
        messages: List<JsonObject>,
        tools: List<JsonObject>,
        withEffort: Boolean,
        effort: String?,
        maxTokens: Int?,
        includeReasoning: Boolean,
        onDelta: ((String) -> Unit)?,
        onReasoning: ((String) -> Unit)?,
    ): AssistantTurn {
        val body = responsesRequestBody(
            messages = messages,
            tools = tools,
            effort = if (withEffort) effort else null,
            maxTokens = maxTokens,
            includeReasoning = includeReasoning,
        )
        val request = buildRequest(uri("/responses"), "POST", compactEncode(body))
        return runHttp(request, timeouts.connect, timeouts.header) { response, call ->
            if (response.code !in 200..299) {
                val text = readWholeBody(response, call, timeouts.whole)
                val retryAfter = response.header("Retry-After")?.trim()?.toIntOrNull()
                throw LlmException(
                    friendlyError(response.code, text),
                    status = response.code,
                    retryAfter = retryAfter,
                )
            }
            val mime = mimeTypeOf(response)
            if (mime.contains("event-stream")) {
                readResponsesStream(response, call, onDelta, onReasoning)
            } else {
                parseResponsesWhole(readWholeBody(response, call, timeouts.whole))
            }
        }
    }

    private fun readResponsesStream(
        response: Response,
        call: Call,
        onDelta: ((String) -> Unit)?,
        onReasoning: ((String) -> Unit)?,
    ): AssistantTurn {
        val source = response.body?.source() ?: throw LlmException(EMPTY_STREAM)
        val acc = ResponsesAccumulator()
        val watch = IdleWatchdog(timeouts.streamIdle.toMillis()) { call.cancel() }
        try {
            while (true) {
                watch.reset()
                val line = readStreamLine(source, watch) ?: break
                if (!line.startsWith("data:")) continue
                val payload = line.substring(5).trim()
                if (payload.isEmpty() || payload == "[DONE]") continue
                val chunk = parseJsonObjectOrNull(payload) ?: continue
                val delta = acc.feed(chunk)
                val reasoning = acc.lastReasoningDelta
                if (!reasoning.isNullOrEmpty()) onReasoning?.invoke(reasoning)
                if (delta != null) onDelta?.invoke(delta)
            }
            if (watch.didTimeOut()) throw LlmException(STOPPED_RESPONDING)
        } finally {
            watch.stop()
        }
        val turn = acc.build()
        if (turn.text.isEmpty() && turn.toolCalls.isEmpty()) throw LlmException(EMPTY_STREAM)
        return turn
    }

    private fun parseResponsesWhole(raw: String): AssistantTurn {
        val json = parseJsonObjectOrNull(raw)
            ?: throw LlmException("Provider returned something that is not JSON: ${snip(raw)}")
        if (json["status"].asStringOrNull() == "failed") {
            throw LlmException(errorText(json["error"]))
        }
        val error = json["error"]
        if (error.isPresent()) throw LlmException(errorText(error))
        val reasoning = StringBuilder()
        val text = StringBuilder()
        val calls = mutableListOf<ToolCall>()
        json["output"].asArrayOrNull()?.forEach { itemElement ->
            val item = itemElement.asObjectOrNull() ?: return@forEach
            when (item["type"].asStringOrNull()) {
                "reasoning" -> {
                    for (key in listOf("summary", "content")) {
                        item[key].asArrayOrNull()?.forEach { partElement ->
                            val part = partElement.asObjectOrNull() ?: return@forEach
                            val partText = part["text"].asStringOrNull()
                            if (partText != null) reasoning.append(partText)
                        }
                    }
                }
                "message" -> {
                    item["content"].asArrayOrNull()?.forEach { partElement ->
                        val part = partElement.asObjectOrNull() ?: return@forEach
                        val partText = part["text"].asStringOrNull()
                        if (partText != null) text.append(partText)
                    }
                }
                "function_call" -> {
                    val callId = item["call_id"].asStringOrNull() ?: "call_${calls.size}"
                    val name = item["name"].asStringOrNull() ?: ""
                    val args = item["arguments"].asStringOrNull() ?: "{}"
                    calls.add(ToolCall(id = callId, name = name, arguments = args))
                }
            }
        }
        return AssistantTurn(
            text = text.toString(),
            toolCalls = calls,
            reasoning = reasoning.toString(),
            finishReason = when {
                json["status"].asStringOrNull() == "incomplete" -> "length"
                calls.isNotEmpty() -> "tool_calls"
                else -> "stop"
            },
            usage = responsesUsage(json["usage"]),
        )
    }

    private fun responsesRequestBody(
        messages: List<JsonObject>,
        tools: List<JsonObject>,
        effort: String?,
        maxTokens: Int?,
        includeReasoning: Boolean,
    ): JsonObject {
        fun textOf(content: JsonElement?): String {
            if (content is JsonPrimitive && content.isString) return content.content
            if (content is JsonArray) {
                val buf = StringBuilder()
                for (part in content) {
                    val obj = part.asObjectOrNull() ?: continue
                    val partText = obj["text"].asStringOrNull()
                    if (partText != null) buf.append(partText)
                }
                return buf.toString()
            }
            return ""
        }

        val instructions = StringBuilder()
        val input = mutableListOf<JsonObject>()
        for (message in messages) {
            val role = message["role"].asStringOrNull() ?: "user"
            when (role) {
                "system" -> {
                    val text = textOf(message["content"]).trim()
                    if (text.isNotEmpty()) {
                        if (instructions.isNotEmpty()) instructions.append("\n\n")
                        instructions.append(text)
                    }
                }
                "tool" -> {
                    input.add(buildJsonObject {
                        put("type", "function_call_output")
                        put("call_id", message.valueOrEmpty("tool_call_id"))
                        put("output", textOf(message["content"]))
                    })
                }
                "assistant" -> {
                    val text = textOf(message["content"])
                    if (text.isNotEmpty()) {
                        input.add(buildJsonObject {
                            put("role", "assistant")
                            put("content", text)
                        })
                    }
                    message["tool_calls"].asArrayOrNull()?.forEach { callElement ->
                        val call = callElement.asObjectOrNull() ?: return@forEach
                        val fn = call["function"].asObjectOrNull()
                        input.add(buildJsonObject {
                            put("type", "function_call")
                            put("call_id", call.valueOrEmpty("id"))
                            put("name", fn.valueOrEmpty("name"))
                            put("arguments", fn.valueOrDefault("arguments", "{}"))
                        })
                    }
                }
                else -> {
                    val content = message["content"]
                    if (content is JsonArray) {
                        input.add(buildJsonObject {
                            put("role", "user")
                            put("content", buildJsonArray {
                                for (partElement in content) {
                                    val part = partElement.asObjectOrNull() ?: continue
                                    if (part["type"].asStringOrNull() == "image_url") {
                                        add(buildJsonObject {
                                            put("type", "input_image")
                                            put(
                                                "image_url",
                                                part["image_url"].asObjectOrNull()
                                                    .valueOrEmpty("url"),
                                            )
                                        })
                                    } else {
                                        add(buildJsonObject {
                                            put("type", "input_text")
                                            put("text", part.valueOrEmpty("text"))
                                        })
                                    }
                                }
                            })
                        })
                    } else {
                        input.add(buildJsonObject {
                            put("role", "user")
                            put("content", textOf(content))
                        })
                    }
                }
            }
        }
        return buildJsonObject {
            put("model", settings.model)
            if (instructions.isNotEmpty()) put("instructions", instructions.toString())
            put("input", JsonArray(input))
            if (tools.isNotEmpty()) {
                put("tools", buildJsonArray {
                    for (tool in tools) {
                        val fn = tool["function"].asObjectOrNull()
                        add(buildJsonObject {
                            put("type", "function")
                            put("name", fn.valueOrEmpty("name"))
                            put("description", fn.valueOrEmpty("description"))
                            put(
                                "parameters",
                                fn?.get("parameters")?.takeUnless { it is JsonNull }
                                    ?: buildJsonObject { put("type", "object") },
                            )
                        })
                    }
                })
                put("tool_choice", "auto")
            }
            // Always stream on this transport: the gateway only materializes
            // reasoning summary text in streamed responses.
            put("stream", true)
            settings.temperature?.let { put("temperature", it) }
            maxTokens?.let { put("max_output_tokens", it) }
            put("store", false)
            put("include", buildJsonArray { add("reasoning.encrypted_content") })
            if (includeReasoning) {
                put("reasoning", buildJsonObject {
                    put("effort", if (!effort.isNullOrEmpty()) effort else "medium")
                    put("summary", "auto")
                })
            }
        }
    }

    private fun parseWhole(raw: String): AssistantTurn {
        val json = parseJsonObjectOrNull(raw)
            ?: throw LlmException("Provider returned something that is not JSON: ${snip(raw)}")
        val error = json["error"]
        if (error.isPresent()) throw LlmException(errorText(error))
        val choices = json["choices"].asArrayOrNull()
        if (choices == null || choices.isEmpty()) {
            throw LlmException("Provider returned no choices: ${snip(raw)}")
        }
        val choice = choices.first().asObjectOrNull() ?: JsonObject(emptyMap())
        val message = choice["message"].asObjectOrNull() ?: JsonObject(emptyMap())
        val content = message["content"]
        var text = ""
        if (content is JsonPrimitive && content.isString) {
            text = content.content
        } else if (content is JsonArray) {
            val sb = StringBuilder()
            for (part in content) {
                val obj = part.asObjectOrNull() ?: continue
                val partText = obj["text"].asStringOrNull()
                if (partText != null) sb.append(partText)
            }
            text = sb.toString()
        }
        val calls = mutableListOf<ToolCall>()
        message["tool_calls"].asArrayOrNull()?.forEachIndexed { i, callElement ->
            val call = callElement.asObjectOrNull() ?: return@forEachIndexed
            val fn = call["function"].asObjectOrNull() ?: JsonObject(emptyMap())
            val argsElement = fn["arguments"]
            val arguments = when {
                argsElement is JsonPrimitive && argsElement.isString -> argsElement.content
                argsElement == null || argsElement is JsonNull -> "{}"
                else -> compactEncode(argsElement)
            }
            calls.add(ToolCall(
                id = call["id"].asStringOrNull() ?: "call_$i",
                name = fn["name"].asStringOrNull() ?: "",
                arguments = arguments,
                extraContent = copyJsonMap(call["extra_content"]),
            ))
        }
        val usage = json["usage"].asObjectOrNull()?.let { Usage.fromJsonObject(it) }
        return AssistantTurn(
            text = text,
            toolCalls = calls,
            reasoning = reasoningTextOf(message),
            finishReason = choice["finish_reason"].asStringOrNull(),
            usage = usage,
        )
    }

    suspend fun models(): List<String> = modelsDetailed().map { it.id }

    /** Same call, but keeps the price signal so the picker can mark free models. */
    suspend fun modelsDetailed(cacheResponses: Boolean = true): List<ModelInfo> {
        val request = buildRequest(uri("/models"), "GET", null)
        val body = runHttp(request, timeouts.modelsConnect, timeouts.header) { response, call ->
            val text = readWholeBody(response, call, timeouts.whole)
            if (response.code !in 200..299) {
                throw LlmException(friendlyError(response.code, text), status = response.code)
            }
            text
        }
        val json = parseJsonObjectOrNull(body)
            ?: throw LlmException("Provider returned something that is not JSON: ${snip(body)}")
        val data = json["data"].asArrayOrNull()
            ?: throw LlmException("Unexpected /models response: ${snip(body)}")
        val models = mutableListOf<ModelInfo>()
        val isGeminiEndpoint = settings.provider == "gemini" ||
            effectiveBaseUrl().contains("generativelanguage.googleapis.com")
        for (itemElement in data) {
            val item = itemElement.asObjectOrNull() ?: continue
            val rawId = item["id"].asStringOrNull() ?: continue
            if (rawId.trim().isEmpty()) continue
            val id = if (isGeminiEndpoint && rawId.startsWith("models/")) {
                rawId.substring("models/".length)
            } else {
                rawId
            }
            val name = item["name"].asStringOrNull()?.trim()?.takeIf { it.isNotEmpty() }
            val capabilities = item["capabilities"].asObjectOrNull() ?: JsonObject(emptyMap())
            val reasoning = capabilities["reasoning"].asObjectOrNull() ?: JsonObject(emptyMap())
            val efforts = mutableListOf<String>()
            reasoning["effort"].asArrayOrNull()?.forEach { value ->
                val effort = value.asStringOrNull()?.trim()
                if (!effort.isNullOrEmpty()) efforts.add(effort)
            }
            val modalities = item["modalities"].asObjectOrNull() ?: JsonObject(emptyMap())
            val inputs = modalities["input"].asArrayOrNull() ?: JsonArray(emptyList())
            val rawKind = item["type"].asStringOrNull()?.lowercase()
            val kind = rawKind ?: if (isGeminiEndpoint) inferGoogleModelKind(id) else "chat"
            val vision = if (inputs.isNotEmpty()) {
                inputs.any { value -> value.asLooseString().startsWith("image/") }
            } else {
                isGeminiEndpoint && kind == "chat" && id.lowercase().contains("gemini")
            }
            val supported = capabilities["tools"].asObjectOrNull()?.get("supported")
            val tools = !isJsonFalse(supported)
            val training = isJsonTrue(item["go"].asObjectOrNull()?.get("training"))
            models.add(ModelInfo(
                id = id,
                name = name,
                free = isFreeModel(item, id),
                efforts = efforts,
                tools = tools,
                vision = vision,
                kind = kind,
                training = training,
                responses = item["recommended_api"].asStringOrNull() == "responses",
            ))
        }
        models.sortWith(compareBy { it.id })
        if (cacheResponses) {
            setResponsesCache(models.filter { it.responses }.map { it.id })
        }
        catalogFetchedAt = clock()
        return models
    }

    /** Google's OpenAI-compat `/models` omits `type`; keep only tool-capable
     * Gemini chat models in the picker. */
    private fun inferGoogleModelKind(id: String): String {
        val lower = id.lowercase()
        if (lower.contains("embedding") || lower.contains("gecko")) return "embedding"
        if (!lower.startsWith("gemini-")) return "other"
        val nonAgent = listOf(
            "tts", "audio", "image", "live", "robotics",
            "computer-use", "transcribe", "decision",
        )
        for (token in nonAgent) {
            if (lower.contains(token)) return "other"
        }
        if (Regex("-\\d{3}$").containsMatchIn(lower)) return "other"
        return "chat"
    }

    /** Providers disagree on how to say "zero cost". */
    private fun isFreeModel(item: JsonObject, id: String): Boolean {
        val lower = id.lowercase()
        if (lower.contains("free") || lower.endsWith(":free")) return true

        val pricing = item["pricing"].asObjectOrNull()
        if (pricing != null) {
            val prompt = pricing["prompt"]
            val completion = pricing["completion"]
            if (isZero(prompt) && isZero(completion)) return true
        }

        val cost = item["cost"].asObjectOrNull()
        if (cost != null) {
            val text = cost["text"].asObjectOrNull()
            if (text != null) {
                val input = text["input"]
                val output = text["output"]
                val inPrice = if (input is JsonObject) input["price"] else input
                val outPrice = if (output is JsonObject) output["price"] else output
                if (isZero(inPrice) && isZero(outPrice)) return true
            }
        }

        val tags = item["tags"].asArrayOrNull()
        if (tags != null && tags.any { tag -> tag.asLooseString().lowercase() == "free" }) {
            return true
        }
        return false
    }

    private fun isZero(value: JsonElement?): Boolean {
        if (value == null || value is JsonNull) return false
        if (value is JsonPrimitive && !value.isString) {
            return value.content.toDoubleOrNull() == 0.0
        }
        val text = if (value is JsonPrimitive) value.content else value.toString()
        return text.toDoubleOrNull() == 0.0
    }

    private fun friendlyError(status: Int, body: String): String {
        val detail = snip(body)
        return when (status) {
            401 -> "401 \u2014 the API key was rejected. Check the key in Settings or the build-time secrets. $detail"
            402 -> "402 \u2014 the provider wants payment for this model. Go covers Go models; Console " +
                "paid models need Console credits. $detail"
            403 -> "403 \u2014 this key is not allowed to use this model. $detail"
            404 -> "404 \u2014 wrong base URL or model name. $detail"
            429 -> "429 \u2014 rate limited or out of credits. $detail"
            else -> "HTTP $status \u2014 $detail"
        }
    }

    private fun mimeTypeOf(response: Response): String {
        val raw = response.header("Content-Type") ?: return ""
        return raw.substringBefore(';').trim().lowercase()
    }

    private fun readStreamLine(source: BufferedSource, watch: IdleWatchdog): String? {
        return try {
            source.readUtf8Line()
        } catch (e: IOException) {
            if (watch.didTimeOut()) throw LlmException(STOPPED_RESPONDING)
            throw e
        }
    }

    private fun readWholeBody(response: Response, call: Call, timeout: Duration): String {
        val source = response.body?.source() ?: return ""
        val timedOut = AtomicBoolean(false)
        val watch = IdleWatchdog(timeout.toMillis()) {
            timedOut.set(true)
            call.cancel()
        }
        watch.reset()
        try {
            val text = source.readUtf8()
            if (timedOut.get()) throw LlmException(STOPPED_RESPONDING)
            return text
        } catch (e: LlmException) {
            throw e
        } catch (e: IOException) {
            if (timedOut.get()) throw LlmException(STOPPED_RESPONDING)
            throw e
        } finally {
            watch.stop()
        }
    }

    private suspend fun <T> runHttp(
        request: Request,
        connectTimeout: Duration,
        headerTimeout: Duration,
        block: (Response, Call) -> T,
    ): T {
        val call = httpClient.newBuilder()
            .connectTimeout(connectTimeout.toMillis(), TimeUnit.MILLISECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .writeTimeout(connectTimeout.toMillis(), TimeUnit.MILLISECONDS)
            .build()
            .newCall(request)
        return ioCancellable(onCancel = { call.cancel() }) {
            val headerTimedOut = AtomicBoolean(false)
            val watch = IdleWatchdog(headerTimeout.toMillis()) {
                headerTimedOut.set(true)
                call.cancel()
            }
            watch.reset()
            try {
                val response = try {
                    call.execute()
                } catch (e: IOException) {
                    if (headerTimedOut.get()) throw LlmException(STOPPED_RESPONDING)
                    throw mapIo(e)
                }
                watch.stop()
                response.use { resp ->
                    try {
                        block(resp, call)
                    } catch (e: IOException) {
                        if (headerTimedOut.get()) throw LlmException(STOPPED_RESPONDING)
                        throw mapIo(e)
                    }
                }
            } catch (e: LlmException) {
                throw e
            } catch (e: IOException) {
                if (headerTimedOut.get()) throw LlmException(STOPPED_RESPONDING)
                throw mapIo(e)
            } finally {
                watch.stop()
            }
        }
    }

    private fun mapIo(e: IOException): LlmException {
        if (e is javax.net.ssl.SSLException) return LlmException("TLS error: ${e.message}")
        return LlmException(
            "Network error: ${e.message}. Check the base URL and your connection.",
        )
    }

    private suspend fun <T> ioCancellable(onCancel: () -> Unit, block: () -> T): T =
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { onCancel() }
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    val result = block()
                    if (continuation.isActive) {
                        continuation.resumeWith(Result.success(result))
                    }
                } catch (e: Throwable) {
                    if (continuation.isActive) {
                        continuation.resumeWith(Result.failure(e))
                    }
                }
            }
        }

    companion object {
        private val catalogResponsesIds: MutableSet<String> = mutableSetOf()

        /** Clears process-wide Responses API routing ids learned from a previous
         * provider's `/models` catalog. */
        fun clearResponsesCache() {
            synchronized(catalogResponsesIds) { catalogResponsesIds.clear() }
        }

        /** Replaces process-wide Responses API routing ids from a validated
         * catalog generation so stale in-flight `/models` fetches cannot clobber it. */
        fun setResponsesCache(ids: Iterable<String>) {
            synchronized(catalogResponsesIds) {
                catalogResponsesIds.clear()
                catalogResponsesIds.addAll(ids)
            }
        }

        /** Test hook: drop catalog-derived Responses routing ids. */
        fun clearCatalogForTests() = clearResponsesCache()
    }
}

private fun isJsonTrue(element: JsonElement?): Boolean =
    element is JsonPrimitive && element !is JsonNull && !element.isString && element.booleanOrNull == true

private fun isJsonFalse(element: JsonElement?): Boolean =
    element is JsonPrimitive && element !is JsonNull && !element.isString && element.booleanOrNull == false

private fun JsonObject?.valueOrEmpty(key: String): JsonElement {
    val value = this?.get(key)
    return if (value == null || value is JsonNull) JsonPrimitive("") else value
}

private fun JsonObject?.valueOrDefault(key: String, default: String): JsonElement {
    val value = this?.get(key)
    return if (value == null || value is JsonNull) JsonPrimitive(default) else value
}

private class IdleWatchdog(
    private val timeoutMs: Long,
    private val onTimeout: () -> Unit,
) {
    private val timedOut = AtomicBoolean(false)
    private var task: ScheduledFuture<*>? = null
    private var generation = 0L

    @Synchronized
    fun reset() {
        task?.cancel(false)
        val current = ++generation
        if (timeoutMs > 0) {
            task = scheduler.schedule({
                val stillCurrent = synchronized(this) { current == generation }
                if (stillCurrent && timedOut.compareAndSet(false, true)) onTimeout()
            }, timeoutMs, TimeUnit.MILLISECONDS)
        }
    }

    @Synchronized
    fun stop() {
        ++generation
        task?.cancel(false)
        task = null
    }

    fun didTimeOut(): Boolean = timedOut.get()

    companion object {
        private val scheduler: ScheduledExecutorService =
            Executors.newSingleThreadScheduledExecutor { runnable ->
                Thread(runnable, "llm-idle-watchdog").apply { isDaemon = true }
            }
    }
}
