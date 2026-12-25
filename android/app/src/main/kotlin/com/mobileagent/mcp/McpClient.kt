// Kotlin - mcp/McpClient.kt - Phase 5d port of lib/core/mcp.dart McpClient
//
// Streamable HTTP JSON-RPC over OkHttp: initialize + session capture (or
// stateless Google endpoints), paginated tools/list (25-page cap, cursor
// cycle guard), tools/call with text join / image marker / structured
// fallback, form elicitation retry loop (3-round cap), SSE-framed replies
// decoded by id, RPC errors surfaced as McpException, 4 MB body cap.
package com.mobileagent.mcp

import com.mobileagent.model.tolerantJson
import com.mobileagent.tools.ElicitOption
import com.mobileagent.tools.McpException
import com.mobileagent.tools.McpServerConfig
import com.mobileagent.tools.McpToolSchema
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.Base64
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class McpHttpResponse(
    /** Header names lower-cased. */
    val headers: Map<String, String> = emptyMap(),
    val body: String,
)

fun interface McpPost {
    suspend fun post(
        url: String,
        headers: Map<String, String>,
        body: String,
    ): McpHttpResponse
}

/**
 * A server-driven approval form (MCP form elicitation): the server's
 * Markdown [message], its confirmation [question], and the exact choices it
 * offered — rendered verbatim, never invented client-side.
 */
data class McpElicitationPrompt(
    val serverName: String,
    val toolName: String,
    val message: String,
    val question: String,
    val options: List<ElicitOption>,
)

/** Production transport: OkHttp POST with the 4 MB bounded body read. */
class OkHttpMcpPost(
    private val client: OkHttpClient = defaultClient(),
) : McpPost {
    override suspend fun post(
        url: String,
        headers: Map<String, String>,
        body: String,
    ): McpHttpResponse {
        val builder = Request.Builder().url(url)
        for ((key, value) in headers) builder.header(key, value)
        builder.post(body.toRequestBody(JSON_MEDIA_TYPE))
        val call = client.newCall(builder.build())
        return suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation {
                try {
                    call.cancel()
                } catch (_: Throwable) {
                }
            }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (!cont.isActive) return
                        val mapped = when {
                            e is SocketTimeoutException || e is InterruptedIOException ->
                                McpException("Timed out talking to the MCP server.")
                            else -> McpException("Network error: ${e.message}")
                        }
                        cont.resumeWithException(mapped)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        try {
                            val result = readResponse(response, url)
                            if (cont.isActive) cont.resume(result)
                        } catch (t: Throwable) {
                            if (cont.isActive) cont.resumeWithException(t)
                        }
                    }
                },
            )
        }
    }

    private fun readResponse(response: Response, url: String): McpHttpResponse {
        response.use { resp ->
            val maxBodyBytes = 4 * 1024 * 1024
            val body = resp.body
            val declared = body?.contentLength() ?: -1L
            if (declared > maxBodyBytes) {
                throw McpException(
                    "Response too large from ${McpClient.configName(url)} ($declared bytes).",
                )
            }
            val buffer = ByteArrayOutputStream()
            if (body != null) {
                body.byteStream().use { input ->
                    val chunk = ByteArray(8192)
                    while (true) {
                        val n = input.read(chunk)
                        if (n < 0) break
                        if (buffer.size() + n > maxBodyBytes) {
                            throw McpException(
                                "Response too large from ${McpClient.configName(url)} " +
                                    "(over $maxBodyBytes bytes).",
                            )
                        }
                        buffer.write(chunk, 0, n)
                    }
                }
            }
            val text = String(buffer.toByteArray(), Charsets.UTF_8)
            if (resp.code < 200 || resp.code >= 300) {
                val snippet = if (text.length > 200) text.substring(0, 200) else text
                throw McpException(
                    "HTTP ${resp.code} from ${McpClient.configName(url)}: $snippet",
                )
            }
            val hdrs = LinkedHashMap<String, String>()
            for (name in resp.headers.names()) {
                val first = resp.headers.values(name).firstOrNull() ?: continue
                hdrs[name.lowercase(Locale.ROOT)] = first
            }
            return McpHttpResponse(headers = hdrs, body = text)
        }
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json".toMediaType()

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(60, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .callTimeout(60, TimeUnit.SECONDS)
            .build()
    }
}

class McpClient(
    private val config: McpServerConfig,
    private val post: McpPost = OkHttpMcpPost(),
    /** Called with the renewed config when a refresh mints a new access token. */
    private val onTokenRefreshed: (suspend (McpServerConfig) -> Unit)? = null,
    /** Renders a server approval form; null = this host cannot elicit. */
    private val elicitApproval: (suspend (McpElicitationPrompt) -> String?)? = null,
    private val oauth: McpOAuth = McpOAuth(),
    private val now: () -> Long = { System.currentTimeMillis() },
) {
    private var active: McpServerConfig? = null
    private val cfg: McpServerConfig
        get() = active ?: config
    private var nextId = 1
    private var sessionId: String? = null

    /**
     * Renew an expired access token from the refresh token, if we have one.
     * On failure the stale token goes out and the server's 401 is the signal.
     */
    private suspend fun freshConfig(): McpServerConfig {
        var c = config
        val current = now()
        val stale = c.accessExpiryMs == 0L || current > c.accessExpiryMs - 60_000L
        if (stale && c.clientId.isNotEmpty() && c.refreshToken.isNotEmpty()) {
            try {
                val t = oauth.refresh(
                    c.clientId,
                    c.refreshToken,
                    clientSecret = c.clientSecret,
                )
                c = c.copy(
                    token = t.accessToken,
                    accessExpiryMs = t.expiryMs,
                    refreshToken = if (t.refreshToken.isNotEmpty()) t.refreshToken else c.refreshToken,
                )
                onTokenRefreshed?.invoke(c)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
        return c
    }

    /**
     * Google's primary endpoints are stateless (2026-07-28): no initialize
     * handshake, no session header, protocol header on every request.
     * Everything else keeps the legacy initialize + session flow.
     */
    private val statelessGoogle: Boolean
        get() = cfg.isGoogle && endpointPath(cfg.endpoint) == "/mcp/v1"

    private fun endpointPath(endpoint: String): String? = try {
        java.net.URI(endpoint).path
    } catch (_: Exception) {
        null
    }

    /**
     * Stateless servers mirror body fields into headers and reject any
     * mismatch (-32020): method always, tool name on tools/call.
     */
    private fun headerNameValue(name: String): String {
        val safe = Regex("^[A-Za-z0-9._-]+$").matches(name)
        if (safe) return name
        val encoded = Base64.getEncoder()
            .encodeToString(name.toByteArray(Charsets.UTF_8))
        return "=?base64?$encoded?="
    }

    private fun headers(method: String, toolName: String?): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        out["Accept"] = "application/json, text/event-stream"
        out["Content-Type"] = "application/json"
        if (statelessGoogle) {
            out["MCP-Protocol-Version"] = "2026-07-28"
            out["Accept-Language"] = "en-US"
            out["Mcp-Method"] = method
            if (method == "tools/call" && !toolName.isNullOrEmpty()) {
                out["Mcp-Name"] = headerNameValue(toolName)
            }
        }
        val token = cfg.token.trim()
        if (token.isNotEmpty()) out["Authorization"] = "Bearer $token"
        val session = sessionId
        if (!statelessGoogle && session != null) out["Mcp-Session-Id"] = session
        return out
    }

    /** Per-request capability declaration for stateless servers. */
    private val elicitationMeta: JsonObject = buildJsonObject {
        put("io.modelcontextprotocol/protocolVersion", "2026-07-28")
        putJsonObject("io.modelcontextprotocol/clientInfo") {
            put("name", "Mobile Agent")
            put("version", "1")
        }
        putJsonObject("io.modelcontextprotocol/clientCapabilities") {
            putJsonObject("elicitation") {
                putJsonObject("form") {}
            }
        }
    }

    private suspend fun rpc(method: String, params: JsonObject): JsonObject {
        val id = nextId++
        val payload = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", method)
            put("params", params)
        }.toString()
        val response = post.post(
            cfg.endpoint,
            headers(method, (params["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content),
            payload,
        )
        val session = response.headers["mcp-session-id"]
        if (!statelessGoogle && !session.isNullOrEmpty()) {
            sessionId = session
        }
        val decoded = decode(response.body, id)
        val error = decoded["error"]
        if (error != null && error !is JsonNull) {
            val message = when (error) {
                is JsonObject -> {
                    val element = error["message"]
                    if (element == null || element is JsonNull) "MCP error" else mcpFlexString(element)
                }
                else -> mcpFlexString(error)
            }
            throw McpException(message)
        }
        val result = decoded["result"]
        if (result is JsonObject) return result
        return buildJsonObject { put("value", result ?: JsonNull) }
    }

    private suspend fun notify(method: String) {
        try {
            post.post(
                cfg.endpoint,
                headers(method, null),
                buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("method", method)
                }.toString(),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // A server that rejects the notification still answered initialize.
        }
    }

    /**
     * JSON body, or SSE: return only the event answering this id. Events are
     * blank-line separated and an event's `data:` lines join (spec framing);
     * a notification or progress frame is never mistaken for the reply.
     */
    private fun decode(body: String, id: Int): JsonObject {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) throw McpException("Empty reply from the MCP server.")
        if (!trimmed.startsWith("data:") && !trimmed.contains("\ndata:")) {
            val decoded: JsonElement? = try {
                tolerantJson.parseToJsonElement(trimmed)
            } catch (_: Exception) {
                throw McpException("Unexpected reply from the MCP server.")
            }
            return decoded as? JsonObject
                ?: throw McpException("Unexpected reply from the MCP server.")
        }
        for (event in trimmed.split(Regex("\\r?\\n\\r?\\n"))) {
            val dataLines = mutableListOf<String>()
            for (line in event.split('\n')) {
                val text = line.trim()
                if (text.startsWith("data:")) {
                    dataLines.add(text.substring(5).trim())
                }
            }
            val payload = dataLines.joinToString("\n").trim()
            if (payload.isEmpty() || payload == "[DONE]") continue
            val decoded: JsonElement? = try {
                tolerantJson.parseToJsonElement(payload)
            } catch (_: Exception) {
                continue
            }
            if (decoded is JsonObject) {
                val frameId = (decoded["id"] as? JsonPrimitive)?.content
                if (frameId == id.toString()) return decoded
            }
        }
        throw McpException("No reply frame for request $id in the server response.")
    }

    /**
     * Legacy session handshake; stateless Google endpoints skip it (they
     * reject the initialize + protocol-header combination outright).
     */
    private suspend fun handshake() {
        if (statelessGoogle) return
        rpc(
            "initialize",
            buildJsonObject {
                put("protocolVersion", "2025-03-26")
                putJsonObject("capabilities") {
                    putJsonObject("elicitation") {
                        putJsonObject("form") {}
                    }
                }
                putJsonObject("clientInfo") {
                    put("name", "mobile-agent")
                    put("version", "1")
                }
            },
        )
        notify("notifications/initialized")
    }

    /** Handshake + paginated tool discovery. Returns the server's tools. */
    suspend fun discover(): List<McpToolSchema> {
        active = freshConfig()
        handshake()
        val tools = mutableListOf<McpToolSchema>()
        val seenCursors = mutableSetOf<String>()
        var cursor: String? = null
        var pages = 0
        do {
            pages++
            if (pages > 25) {
                throw McpException("Tool list pagination did not terminate.")
            }
            val currentCursor = cursor
            val params = buildJsonObject {
                if (!currentCursor.isNullOrEmpty()) put("cursor", currentCursor)
                if (statelessGoogle) put("_meta", elicitationMeta)
            }
            val page = rpc("tools/list", params)
            val list = page["tools"] as? JsonArray
            if (list != null) {
                for (entry in list) {
                    McpToolSchema.fromJson(entry)?.let { tools.add(it) }
                }
            }
            val next = page["nextCursor"]
            cursor = (next as? JsonPrimitive)?.takeIf { it.isString }?.content
            val nextCursor = cursor
            if (!nextCursor.isNullOrEmpty() && !seenCursors.add(nextCursor)) {
                break
            }
        } while (!cursor.isNullOrEmpty())
        return tools
    }

    /**
     * Calls one tool; returns its text content joined. Tool-level errors
     * surface as [McpException] with the server's own text.
     */
    suspend fun callTool(name: String, args: JsonObject): String {
        active = freshConfig()
        // A fresh client per call needs the handshake first (legacy servers);
        // stateless endpoints go straight to tools/call.
        handshake()
        val params = buildJsonObject {
            put("name", name)
            put("arguments", args)
            if (statelessGoogle) put("_meta", elicitationMeta)
        }
        var result = rpc("tools/call", params)
        // Server-driven approval (form elicitation): the server pauses with
        // input_required; show its form verbatim, then retry the identical
        // call with the user's choice bound to the original arguments.
        var rounds = 0
        while ((result["resultType"] as? JsonPrimitive)?.takeIf { it.isString }?.content == "input_required") {
            rounds++
            if (rounds > 3) {
                throw McpException(
                    "Approval did not complete for $name after several rounds.",
                )
            }
            val prompt = parseElicitation(
                result,
                toolName = name,
                serverName = cfg.name,
            )
            val elicit = elicitApproval
            if (prompt == null || elicit == null) {
                throw McpException(
                    "This $name call requires user approval, which this client cannot show.",
                )
            }
            val choice = elicit(prompt)
            val response = if (choice == null) {
                buildJsonObject { put("action", "cancel") }
            } else {
                buildJsonObject {
                    put("action", "accept")
                    putJsonObject("content") {
                        put("approval_choice", choice)
                    }
                }
            }
            val requestState = result["requestState"]
            val retryParams = buildJsonObject {
                for ((key, value) in params) put(key, value)
                if (requestState != null && requestState !is JsonNull) {
                    put("requestState", requestState)
                }
                putJsonObject("inputResponses") {
                    put("approval_choice", response)
                }
            }
            result = rpc("tools/call", retryParams)
        }
        val parts = mutableListOf<String>()
        val content = result["content"] as? JsonArray
        if (content != null) {
            for (block in content) {
                val obj = block as? JsonObject ?: continue
                when ((obj["type"] as? JsonPrimitive)?.takeIf { it.isString }?.content) {
                    "text" -> parts.add(mcpFlexString(obj["text"]))
                    "image" -> parts.add("[image content — not shown to the model]")
                }
            }
        }
        val structured = result["structuredContent"]
        if (parts.isEmpty() && structured != null && structured !is JsonNull) {
            parts.add(structured.toString())
        }
        val text = parts.joinToString("\n").trim()
        if (mcpIsTrue(result["isError"])) {
            throw McpException(
                if (text.isEmpty()) "The MCP tool reported an error." else text,
            )
        }
        return text
    }

    companion object {
        fun configName(url: String): String = try {
            java.net.URI(url).host ?: url
        } catch (_: Exception) {
            url
        }

        /**
         * Parse an `input_required` result into a renderable prompt, or null
         * when it carries no form elicitation request we can show.
         */
        fun parseElicitation(
            result: JsonObject,
            toolName: String,
            serverName: String,
        ): McpElicitationPrompt? {
            val requests = result["inputRequests"] as? JsonObject ?: return null
            for ((_, value) in requests) {
                val req = value as? JsonObject ?: continue
                if ((req["method"] as? JsonPrimitive)?.takeIf { it.isString }?.content != "elicitation/create") {
                    continue
                }
                val params = req["params"] as? JsonObject ?: continue
                val schema = params["requestedSchema"] as? JsonObject
                val props = schema?.get("properties") as? JsonObject
                val field = props?.get("approval_choice") as? JsonObject ?: continue
                val values = field["enum"] as? JsonArray
                if (values == null || values.isEmpty()) continue
                val names = field["enumNames"] as? JsonArray
                val options = values.mapIndexed { index, item ->
                    val optionValue = mcpFlexString(item)
                    val label = if (names != null && index < names.size) {
                        mcpFlexString(names[index])
                    } else {
                        optionValue
                    }
                    ElicitOption(optionValue, label)
                }
                val title = field["title"]
                return McpElicitationPrompt(
                    serverName = serverName,
                    toolName = toolName,
                    message = mcpFlexString(params["message"]),
                    question = if (title == null || title is JsonNull) {
                        "Approve this action?"
                    } else {
                        mcpFlexString(title)
                    },
                    options = options,
                )
            }
            return null
        }
    }
}
