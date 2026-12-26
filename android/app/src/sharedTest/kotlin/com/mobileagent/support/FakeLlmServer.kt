// Kotlin - support/FakeLlmServer.kt - in-process OpenAI-compatible fake server
// Shared by JVM unit tests and instrumented tests (plain ServerSocket, no JVM-only server API).
package com.mobileagent.support

import com.mobileagent.model.asArrayOrNull
import com.mobileagent.model.asBoolOrNull
import com.mobileagent.model.asObjectOrNull
import com.mobileagent.model.asStringOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * One scripted model turn.
 *
 * [status]/[body] short-circuit with an HTTP error (429/5xx fallback tests).
 * [sseChunks] overrides the generated SSE framing; otherwise a [stream] turn
 * is framed from [text]/[toolCalls]/[finishReason]. A `body` on a 200 turn is
 * returned verbatim as whole JSON. A raw SSE body can be supplied with
 * [rawSse].
 */
data class ScriptedTurn(
    val text: String? = null,
    val toolCalls: List<JsonObject> = emptyList(),
    val finishReason: String? = null,
    val status: Int = 200,
    val body: String? = null,
    val stream: Boolean = false,
    val sseChunks: List<JsonObject>? = null,
    val rawSse: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val delayBeforeHeadersMs: Long = 0,
    val delayPerChunkMs: Long = 0,
    val delaysAfterFrames: Map<Int, Long> = emptyMap(),
    val includeDone: Boolean = true,
    /** Optional gates for tests that hold a run open while they act. */
    val holdBeforeHeaders: CountDownLatch? = null,
    val holdAfterFirstFrame: CountDownLatch? = null,
)

fun scriptedToolCall(name: String, arguments: String = "{}", id: String? = null): JsonObject =
    buildJsonObject {
        if (id != null) put("id", id)
        put("name", name)
        put("arguments", arguments)
    }

class RecordedRequest(
    val method: String,
    val path: String,
    val headers: Map<String, String>,
    val rawBody: String,
    val body: JsonObject,
) {
    val model: String? get() = body["model"].asStringOrNull()
    val messages: JsonArray get() = body["messages"].asArrayOrNull() ?: JsonArray(emptyList())
    val streamed: Boolean get() = body["stream"].asBoolOrNull() == true
}

/**
 * Binds 127.0.0.1 on an ephemeral port and serves the scripted queue on
 * POST /v1/chat/completions and POST /v1/responses (plus GET /v1/models).
 * When the queue runs dry it answers with a plain text turn so an over-running
 * loop ends instead of hanging; tests' request-count assertions catch that.
 */
class FakeLlmServer {
    val queue: MutableList<ScriptedTurn> = Collections.synchronizedList(mutableListOf())
    val requests: MutableList<RecordedRequest> = Collections.synchronizedList(mutableListOf())
    val modelRequests: MutableList<RecordedRequest> = Collections.synchronizedList(mutableListOf())

    @Volatile
    var modelsBody: String? = null

    @Volatile
    var modelsStatus: Int = 200

    @Volatile
    var modelsHeaders: Map<String, String> = emptyMap()

    private var server: ServerSocket? = null
    private val callSeq = AtomicInteger(0)

    val port: Int get() = server?.localPort ?: error("FakeLlmServer is not started")
    val baseUrl: String get() = "http://127.0.0.1:$port/v1"

    fun start(): String {
        val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        server = socket
        val acceptThread = Thread({ acceptLoop(socket) }, "fake-llm-server")
        acceptThread.isDaemon = true
        acceptThread.start()
        return baseUrl
    }

    fun close() {
        try {
            server?.close()
        } catch (_: Exception) {
        }
        server = null
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (!socket.isClosed) {
            val client = try {
                socket.accept()
            } catch (_: Exception) {
                break
            }
            val worker = Thread({ handleClient(client) }, "fake-llm-worker")
            worker.isDaemon = true
            worker.start()
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            try {
                s.soTimeout = 30_000
                val input = BufferedInputStream(s.getInputStream())
                val output = BufferedOutputStream(s.getOutputStream())
                val requestLine = readLine(input) ?: return
                val parts = requestLine.split(' ')
                val method = parts.getOrElse(0) { "" }
                val path = parts.getOrElse(1) { "" }
                val headers = mutableMapOf<String, String>()
                while (true) {
                    val line = readLine(input) ?: break
                    if (line.isEmpty()) break
                    val idx = line.indexOf(':')
                    if (idx > 0) {
                        headers[line.substring(0, idx).trim().lowercase()] =
                            line.substring(idx + 1).trim()
                    }
                }
                val rawBody = String(readBodyBytes(input, headers), Charsets.UTF_8)
                val bodyObj = try {
                    Json.parseToJsonElement(rawBody) as? JsonObject ?: JsonObject(emptyMap())
                } catch (_: Exception) {
                    JsonObject(emptyMap())
                }
                val recorded = RecordedRequest(method, path, headers, rawBody, bodyObj)
                val pathOnly = path.substringBefore('?')

                if (method == "GET" && pathOnly.endsWith("/models")) {
                    modelRequests.add(recorded)
                    if (modelsStatus != 200) {
                        writeResponse(
                            output,
                            modelsStatus,
                            "application/json",
                            (modelsBody ?: "").toByteArray(Charsets.UTF_8),
                            modelsHeaders,
                        )
                    } else {
                        writeResponse(
                            output,
                            200,
                            "application/json",
                            (modelsBody ?: "{\"data\":[]}").toByteArray(Charsets.UTF_8),
                            modelsHeaders,
                        )
                    }
                    return
                }

                val isChat = pathOnly.endsWith("/chat/completions")
                val isResponses = pathOnly.endsWith("/responses")
                if (method != "POST" || !(isChat || isResponses)) {
                    writeResponse(
                        output,
                        404,
                        "text/plain",
                        "not found".toByteArray(Charsets.UTF_8),
                        emptyMap(),
                    )
                    return
                }
                requests.add(recorded)

                val turn = synchronized(queue) {
                    if (queue.isNotEmpty()) queue.removeAt(0) else null
                } ?: ScriptedTurn(text = "<fake: scripted queue is empty>")

                if (turn.delayBeforeHeadersMs > 0) {
                    Thread.sleep(turn.delayBeforeHeadersMs)
                }
                turn.holdBeforeHeaders?.let { gate ->
                    try {
                        gate.await(120, TimeUnit.SECONDS)
                    } catch (_: InterruptedException) {
                    }
                }

                if (turn.status != 200) {
                    val bodyText = turn.body ?: "{\"error\":{\"message\":\"fake error\"}}"
                    writeResponse(
                        output,
                        turn.status,
                        "application/json",
                        bodyText.toByteArray(Charsets.UTF_8),
                        turn.headers,
                    )
                    return
                }

                if (turn.rawSse != null) {
                    writeResponse(
                        output,
                        200,
                        "text/event-stream",
                        turn.rawSse.toByteArray(Charsets.UTF_8),
                        turn.headers,
                    )
                    return
                }

                if (turn.stream || turn.sseChunks != null) {
                    val chunks = turn.sseChunks ?: defaultChunks(turn, isResponses)
                    writeSse(output, chunks, turn)
                    return
                }

                if (turn.body != null) {
                    writeResponse(
                        output,
                        200,
                        "application/json",
                        turn.body.toByteArray(Charsets.UTF_8),
                        turn.headers,
                    )
                    return
                }

                val whole = wholeBody(turn, isResponses)
                writeResponse(
                    output,
                    200,
                    "application/json",
                    compact(whole).toByteArray(Charsets.UTF_8),
                    turn.headers,
                )
            } catch (_: Exception) {
                // A cancellation test closes the client mid-stream; ignore.
            }
        }
    }

    private fun defaultChunks(turn: ScriptedTurn, responses: Boolean): List<JsonObject> {
        val chunks = mutableListOf<JsonObject>()
        val text = turn.text ?: ""
        if (responses) {
            if (text.isNotEmpty()) {
                chunks.add(buildJsonObject {
                    put("type", "response.output_text.delta")
                    put("delta", text)
                })
            }
            turn.toolCalls.forEachIndexed { i, call ->
                val itemId = "fc_$i"
                val callId = call["id"].asStringOrNull() ?: "call_${callSeq.getAndIncrement()}"
                val name = call["name"].asStringOrNull() ?: ""
                val arguments = call["arguments"].asStringOrNull() ?: "{}"
                chunks.add(buildJsonObject {
                    put("type", "response.output_item.added")
                    put("item", buildJsonObject {
                        put("id", itemId)
                        put("type", "function_call")
                        put("call_id", callId)
                        put("name", name)
                        put("arguments", "")
                    })
                })
                chunks.add(buildJsonObject {
                    put("type", "response.function_call_arguments.delta")
                    put("item_id", itemId)
                    put("delta", arguments)
                })
            }
            chunks.add(buildJsonObject {
                put("type", "response.completed")
                put("response", buildJsonObject {
                    put("status", "completed")
                })
            })
            return chunks
        }
        if (text.isNotEmpty()) {
            chunks.add(buildJsonObject {
                put("choices", buildJsonArray {
                    add(buildJsonObject {
                        put("index", 0)
                        put("delta", buildJsonObject { put("content", text) })
                    })
                })
            })
        }
        turn.toolCalls.forEachIndexed { i, call ->
            val callId = call["id"].asStringOrNull() ?: "call_${callSeq.getAndIncrement()}"
            val name = call["name"].asStringOrNull() ?: ""
            val arguments = call["arguments"].asStringOrNull() ?: "{}"
            chunks.add(buildJsonObject {
                put("choices", buildJsonArray {
                    add(buildJsonObject {
                        put("index", 0)
                        put("delta", buildJsonObject {
                            put("tool_calls", buildJsonArray {
                                add(buildJsonObject {
                                    put("index", i)
                                    put("id", callId)
                                    put("type", "function")
                                    put("function", buildJsonObject {
                                        put("name", name)
                                        put("arguments", arguments)
                                    })
                                })
                            })
                        })
                    })
                })
            })
        }
        chunks.add(buildJsonObject {
            put("choices", buildJsonArray {
                add(buildJsonObject {
                    put("index", 0)
                    put("delta", buildJsonObject { })
                    put(
                        "finish_reason",
                        turn.finishReason ?: if (turn.toolCalls.isEmpty()) "stop" else "tool_calls",
                    )
                })
            })
        })
        return chunks
    }

    private fun wholeBody(turn: ScriptedTurn, responses: Boolean): JsonObject {
        if (responses) {
            val output = mutableListOf<JsonObject>()
            val text = turn.text ?: ""
            if (text.isNotEmpty()) {
                output.add(buildJsonObject {
                    put("type", "message")
                    put("content", buildJsonArray {
                        add(buildJsonObject {
                            put("type", "output_text")
                            put("text", text)
                        })
                    })
                })
            }
            turn.toolCalls.forEach { call ->
                val callId = call["id"].asStringOrNull() ?: "call_${callSeq.getAndIncrement()}"
                output.add(buildJsonObject {
                    put("type", "function_call")
                    put("call_id", callId)
                    put("name", call["name"].asStringOrNull() ?: "")
                    put("arguments", call["arguments"].asStringOrNull() ?: "{}")
                })
            }
            return buildJsonObject {
                put("status", "completed")
                put("output", JsonArray(output))
            }
        }
        val calls = buildJsonArray {
            turn.toolCalls.forEach { call ->
                val callId = call["id"].asStringOrNull() ?: "call_${callSeq.getAndIncrement()}"
                add(buildJsonObject {
                    put("id", callId)
                    put("type", "function")
                    put("function", buildJsonObject {
                        put("name", call["name"].asStringOrNull() ?: "")
                        put("arguments", call["arguments"].asStringOrNull() ?: "{}")
                    })
                })
            }
        }
        val finishReason = turn.finishReason
            ?: if (turn.toolCalls.isEmpty()) "stop" else "tool_calls"
        return buildJsonObject {
            put("id", "chatcmpl-fake")
            put("object", "chat.completion")
            put("choices", buildJsonArray {
                add(buildJsonObject {
                    put("index", 0)
                    put("message", buildJsonObject {
                        put("role", "assistant")
                        val text = turn.text
                        if (text == null || text.isEmpty()) {
                            put("content", JsonNull)
                        } else {
                            put("content", text)
                        }
                        if (calls.isNotEmpty()) put("tool_calls", calls)
                    })
                    put("finish_reason", finishReason)
                })
            })
        }
    }

    private fun writeSse(output: BufferedOutputStream, chunks: List<JsonObject>, turn: ScriptedTurn) {
        val header = StringBuilder()
        header.append("HTTP/1.1 200 OK\r\n")
        val contentTypeHeader = turn.headers.entries
            .firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }
        header.append("Content-Type: ")
            .append(contentTypeHeader?.value ?: "text/event-stream")
            .append("\r\n")
        turn.headers.forEach { (name, value) ->
            if (!name.equals("Content-Type", ignoreCase = true)) {
                header.append(name).append(": ").append(value).append("\r\n")
            }
        }
        header.append("Transfer-Encoding: chunked\r\nConnection: close\r\n\r\n")
        output.write(header.toString().toByteArray(Charsets.UTF_8))
        output.flush()

        val frames = mutableListOf<String>()
        for (chunk in chunks) frames.add("data: " + compact(chunk) + "\n\n")
        if (turn.includeDone) frames.add("data: [DONE]\n\n")
        for ((index, frame) in frames.withIndex()) {
            val bytes = frame.toByteArray(Charsets.UTF_8)
            output.write((bytes.size.toString(16) + "\r\n").toByteArray(Charsets.UTF_8))
            output.write(bytes)
            output.write("\r\n".toByteArray(Charsets.UTF_8))
            output.flush()
            if (index == 0 && turn.holdAfterFirstFrame != null) {
                try {
                    turn.holdAfterFirstFrame.await(120, TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                }
            }
            val delay = turn.delaysAfterFrames[index] ?: turn.delayPerChunkMs
            if (delay > 0) Thread.sleep(delay)
        }
        output.write("0\r\n\r\n".toByteArray(Charsets.UTF_8))
        output.flush()
    }

    private fun writeResponse(
        output: BufferedOutputStream,
        status: Int,
        contentType: String,
        body: ByteArray,
        headers: Map<String, String>,
    ) {
        val header = StringBuilder()
        header.append("HTTP/1.1 ").append(status).append(' ')
            .append(reasonPhrase(status)).append("\r\n")
        val contentTypeHeader = headers.entries
            .firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }
        header.append("Content-Type: ")
            .append(contentTypeHeader?.value ?: contentType)
            .append("\r\n")
        headers.forEach { (name, value) ->
            if (!name.equals("Content-Type", ignoreCase = true)) {
                header.append(name).append(": ").append(value).append("\r\n")
            }
        }
        header.append("Content-Length: ").append(body.size).append("\r\n")
        header.append("Connection: close\r\n\r\n")
        output.write(header.toString().toByteArray(Charsets.UTF_8))
        output.write(body)
        output.flush()
    }

    private fun reasonPhrase(status: Int): String = when (status) {
        200 -> "OK"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        402 -> "Payment Required"
        403 -> "Forbidden"
        404 -> "Not Found"
        422 -> "Unprocessable Entity"
        429 -> "Too Many Requests"
        else -> "Status"
    }

    private fun compact(element: JsonElement): String =
        Json.encodeToString(JsonElement.serializer(), element)

    private fun readBodyBytes(input: InputStream, headers: Map<String, String>): ByteArray {
        val transferEncoding = headers["transfer-encoding"]?.lowercase() ?: ""
        if (transferEncoding.contains("chunked")) {
            val out = ByteArrayOutputStream()
            while (true) {
                val sizeLine = readLine(input) ?: break
                val size = sizeLine.trim().substringBefore(';').toIntOrNull(16) ?: break
                if (size == 0) {
                    readLine(input)
                    break
                }
                val buf = ByteArray(size)
                readFully(input, buf)
                out.write(buf)
                readLine(input)
            }
            return out.toByteArray()
        }
        val length = headers["content-length"]?.trim()?.toIntOrNull() ?: 0
        val buf = ByteArray(length)
        readFully(input, buf)
        return buf
    }

    private fun readFully(input: InputStream, buf: ByteArray) {
        var offset = 0
        while (offset < buf.size) {
            val read = input.read(buf, offset, buf.size - offset)
            if (read < 0) break
            offset += read
        }
    }

    private fun readLine(input: InputStream): String? {
        val out = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (out.size() == 0) null else String(out.toByteArray(), Charsets.UTF_8)
            }
            if (b == '\n'.code) {
                val bytes = out.toByteArray()
                val end = if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) {
                    bytes.size - 1
                } else {
                    bytes.size
                }
                return String(bytes, 0, end, Charsets.UTF_8)
            }
            out.write(b)
        }
    }
}
