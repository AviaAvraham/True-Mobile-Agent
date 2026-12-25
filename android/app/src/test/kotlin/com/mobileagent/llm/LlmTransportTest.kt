// Kotlin - llm/LlmTransportTest.kt - Phase 3 transport, watchdog, retry and error tests
package com.mobileagent.llm

import com.mobileagent.model.Secrets
import com.mobileagent.model.Settings
import com.mobileagent.support.FakeLlmServer
import com.mobileagent.support.Fixtures
import com.mobileagent.support.ScriptedTurn
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.net.ServerSocket
import java.time.Duration
import java.time.Instant

class LlmTransportTest {

    private lateinit var server: FakeLlmServer
    private lateinit var baseUrl: String
    private lateinit var originalSecrets: Secrets

    @Before
    fun setUp() {
        originalSecrets = Settings.secrets
        Settings.secrets = Secrets()
        LlmClient.clearCatalogForTests()
        server = FakeLlmServer()
        baseUrl = server.start()
    }

    @After
    fun tearDown() {
        server.close()
        LlmClient.clearCatalogForTests()
        Settings.secrets = originalSecrets
    }

    private fun obj(raw: String): JsonObject = Json.parseToJsonElement(raw) as JsonObject

    private fun userMessage(text: String): JsonObject = buildJsonObject {
        put("role", "user")
        put("content", text)
    }

    private fun base(): Settings = Settings(
        baseUrl = baseUrl,
        apiKey = "test",
        model = "model/a",
        maxSteps = 0,
    )

    private fun chatWhole(): ScriptedTurn = ScriptedTurn(body = Fixtures.text("llm/chat_whole.json"))

    private fun makeClient(
        settings: Settings = base(),
        stream: Boolean? = null,
        sessionId: String? = null,
        baseUrlOverride: String? = null,
        apiKeyOverride: String? = null,
        timeouts: LlmTimeouts = LlmTimeouts(),
        clock: () -> Instant = { Instant.now() },
        sleeper: suspend (Duration) -> Unit = { delay(it.toMillis()) },
    ): LlmClient {
        val effective = settings.copyWith(
            baseUrl = if (baseUrlOverride == null) baseUrl else settings.baseUrl,
            stream = stream,
        )
        return LlmClient(
            settings = effective,
            sessionId = sessionId,
            baseUrl = baseUrlOverride,
            apiKey = apiKeyOverride,
            timeouts = timeouts,
            clock = clock,
            sleeper = sleeper,
        )
    }

    private fun contentChunk(text: String): JsonObject = buildJsonObject {
        put("choices", buildJsonArray {
            add(buildJsonObject {
                put("index", 0)
                put("delta", buildJsonObject { put("content", text) })
            })
        })
    }

    @Test
    fun plainChatRequestBodyAndHeadersMatchDart() {
        runBlocking {
            server.queue.add(chatWhole())
            makeClient(stream = false).chat(listOf(userMessage("hi")), emptyList())
            val req = server.requests.single()
            assertEquals("POST", req.method)
            assertEquals("/v1/chat/completions", req.path)
            assertEquals(
                "{\"model\":\"model/a\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]," +
                    "\"stream\":false}",
                req.rawBody,
            )
            assertEquals("application/json", req.headers["content-type"])
            assertEquals("MobileAgent/1.0", req.headers["user-agent"])
            assertEquals("Bearer test", req.headers["authorization"])
            assertEquals("Mobile Agent", req.headers["x-title"])
            assertEquals("https://github.com/mobileagent", req.headers["http-referer"])
            assertFalse(req.headers.containsKey("x-opencode-session"))
        }
    }

    @Test
    fun streamingRequestBodyKeepsDartFieldOrderWithToolsTemperatureMaxTokensEffort() {
        runBlocking {
            server.queue.add(ScriptedTurn(rawSse = Fixtures.text("llm/chat_stream.sse")))
            val tools = listOf(obj(
                "{\"type\":\"function\",\"function\":{\"name\":\"read_file\"," +
                    "\"description\":\"read\",\"parameters\":{\"type\":\"object\"}}}",
            ))
            val settings = base().copyWith(
                temperature = 0.5,
                maxTokens = 256,
                effortByModel = mapOf("model/a" to "high"),
            )
            makeClient(settings = settings, stream = true)
                .chat(listOf(userMessage("hi")), tools)
            assertEquals(
                "{\"model\":\"model/a\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]," +
                    "\"tools\":[{\"type\":\"function\",\"function\":{\"name\":\"read_file\"," +
                    "\"description\":\"read\",\"parameters\":{\"type\":\"object\"}}}]," +
                    "\"tool_choice\":\"auto\",\"stream\":true," +
                    "\"stream_options\":{\"include_usage\":true},\"temperature\":0.5," +
                    "\"max_tokens\":256,\"reasoning_effort\":\"high\"}",
                server.requests.single().rawBody,
            )
        }
    }

    @Test
    fun sessionHeaderOnlyWithSessionIdAndApiKeyOverrideWins() {
        runBlocking {
            server.queue.add(chatWhole())
            server.queue.add(chatWhole())
            server.queue.add(chatWhole())
            makeClient(stream = false, sessionId = "sess-1")
                .chat(listOf(userMessage("hi")), emptyList())
            assertEquals("sess-1", server.requests[0].headers["x-opencode-session"])

            makeClient(stream = false).chat(listOf(userMessage("hi")), emptyList())
            assertFalse(server.requests[1].headers.containsKey("x-opencode-session"))

            makeClient(stream = false, apiKeyOverride = "override")
                .chat(listOf(userMessage("hi")), emptyList())
            assertEquals("Bearer override", server.requests[2].headers["authorization"])
        }
    }

    @Test
    fun authorizationHeaderOmittedWithoutApiKey() {
        runBlocking {
            server.queue.add(chatWhole())
            val settings = base().copyWith(
                provider = "custom",
                apiKey = "",
                keys = emptyMap(),
            )
            makeClient(settings = settings, stream = false)
                .chat(listOf(userMessage("hi")), emptyList())
            assertFalse(server.requests.single().headers.containsKey("authorization"))
            assertNull(settings.effectiveApiKey.takeIf { it.isNotEmpty() })
        }
    }

    @Test
    fun baseUrlNormalizesChatCompletionsSuffixAndTrailingSlash() {
        runBlocking {
            server.queue.add(chatWhole())
            server.queue.add(chatWhole())
            makeClient(
                stream = false,
                baseUrlOverride = "$baseUrl/chat/completions",
            ).chat(listOf(userMessage("hi")), emptyList())
            makeClient(
                stream = false,
                baseUrlOverride = "$baseUrl/",
            ).chat(listOf(userMessage("hi")), emptyList())
            assertEquals("/v1/chat/completions", server.requests[0].path)
            assertEquals("/v1/chat/completions", server.requests[1].path)
        }
    }

    @Test
    fun missingBaseUrlAndEmptyMessagesThrowDartCopy() {
        runBlocking {
            try {
                makeClient(stream = false, baseUrlOverride = "   ")
                    .chat(listOf(userMessage("hi")), emptyList())
                fail("expected LlmException")
            } catch (e: LlmException) {
                assertEquals("No provider base URL set. Open Settings.", e.message)
            }
            try {
                makeClient(stream = false).chat(emptyList(), emptyList())
                fail("expected LlmException")
            } catch (e: LlmException) {
                assertEquals("Nothing to send.", e.message)
            }
            assertTrue(server.requests.isEmpty())
        }
    }

    @Test
    fun streamIdleWatchdogStopsStalledStreamAfterFirstDelta() {
        runBlocking {
            server.queue.add(ScriptedTurn(
                sseChunks = listOf(contentChunk("partial")),
                delaysAfterFrames = mapOf(0 to 1000L),
                includeDone = true,
            ))
            val deltas = mutableListOf<String>()
            val started = System.nanoTime()
            try {
                makeClient(
                    stream = true,
                    timeouts = LlmTimeouts(streamIdle = Duration.ofMillis(150)),
                ).chat(
                    messages = listOf(userMessage("hi")),
                    tools = emptyList(),
                    onDelta = { deltas.add(it) },
                )
                fail("expected LlmException")
            } catch (e: LlmException) {
                assertEquals(
                    "The provider stopped responding. Try again, or turn streaming off in Settings.",
                    e.message,
                )
                assertNull(e.status)
            }
            val elapsedMs = (System.nanoTime() - started) / 1_000_000
            assertEquals(listOf("partial"), deltas)
            assertTrue("idle watchdog took ${elapsedMs}ms", elapsedMs < 800)
        }
    }

    @Test
    fun streamIdleWatchdogAlsoAppliesToResponsesStream() {
        runBlocking {
            val event = buildJsonObject {
                put("type", "response.output_text.delta")
                put("delta", "part")
            }
            server.queue.add(ScriptedTurn(
                sseChunks = listOf(event),
                delaysAfterFrames = mapOf(0 to 1000L),
            ))
            val deltas = mutableListOf<String>()
            val routed = base().copyWith(responsesModels = setOf("model/a"))
            try {
                makeClient(
                    settings = routed,
                    stream = true,
                    timeouts = LlmTimeouts(streamIdle = Duration.ofMillis(150)),
                ).chat(
                    messages = listOf(userMessage("hi")),
                    tools = emptyList(),
                    onDelta = { deltas.add(it) },
                )
                fail("expected LlmException")
            } catch (e: LlmException) {
                assertTrue(e.message.startsWith("The provider stopped responding."))
            }
            assertEquals(listOf("part"), deltas)
            assertEquals("/v1/responses", server.requests.single().path)
        }
    }

    @Test
    fun headerWatchdogStopsSlowResponseHeaders() {
        runBlocking {
            server.queue.add(ScriptedTurn(
                delayBeforeHeadersMs = 700,
                body = Fixtures.text("llm/chat_whole.json"),
            ))
            val started = System.nanoTime()
            try {
                makeClient(
                    stream = false,
                    timeouts = LlmTimeouts(header = Duration.ofMillis(120)),
                ).chat(listOf(userMessage("hi")), emptyList())
                fail("expected LlmException")
            } catch (e: LlmException) {
                assertEquals(
                    "The provider stopped responding. Try again, or turn streaming off in Settings.",
                    e.message,
                )
            }
            val elapsedMs = (System.nanoTime() - started) / 1_000_000
            assertTrue("header watchdog took ${elapsedMs}ms", elapsedMs < 600)
        }
    }

    @Test
    fun cancellingCoroutineCancelsInFlightStream() {
        runBlocking {
            server.queue.add(ScriptedTurn(
                sseChunks = listOf(contentChunk("hello")),
                delaysAfterFrames = mapOf(0 to 2000L),
                includeDone = true,
            ))
            val started = CompletableDeferred<Unit>()
            val job = launch {
                makeClient(stream = true).chat(
                    messages = listOf(userMessage("hi")),
                    tools = emptyList(),
                    onDelta = { started.complete(Unit) },
                )
            }
            withTimeout(2000) { started.await() }
            val startNs = System.nanoTime()
            withTimeout(2000) { job.cancelAndJoin() }
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000
            assertTrue(job.isCancelled)
            assertTrue("cancellation took ${elapsedMs}ms", elapsedMs < 1000)
            assertEquals(1, server.requests.size)
        }
    }

    @Test
    fun retry429WithShortRetryAfterRetriesOnceQuietly() {
        runBlocking {
            val waits = mutableListOf<Duration>()
            server.queue.add(ScriptedTurn(
                status = 429,
                body = "{\"error\":{\"message\":\"slow down\"}}",
                headers = mapOf("Retry-After" to "7"),
            ))
            server.queue.add(chatWhole())
            val turn = makeClient(
                stream = false,
                sleeper = { waits.add(it); Unit },
            ).chat(listOf(userMessage("hi")), emptyList())
            assertEquals("ok", turn.text)
            assertEquals(listOf(Duration.ofSeconds(7)), waits)
            assertEquals(2, server.requests.size)
            assertEquals(server.requests[0].rawBody, server.requests[1].rawBody)
        }
    }

    @Test
    fun retry429RespectsRetryAfterBoundsAndOnlyTriesOnce() {
        runBlocking {
            val waits = mutableListOf<Duration>()
            val client = makeClient(stream = false, sleeper = { waits.add(it); Unit })

            server.queue.add(ScriptedTurn(
                status = 429,
                body = "{\"error\":{\"message\":\"slow down\"}}",
                headers = mapOf("Retry-After" to "60"),
            ))
            try {
                client.chat(listOf(userMessage("hi")), emptyList())
                fail("expected LlmException")
            } catch (e: LlmException) {
                assertEquals(429, e.status)
                assertEquals(60, e.retryAfter)
                assertTrue(e.message.endsWith(" Try again in 60s."))
            }
            assertEquals(1, server.requests.size)

            server.queue.add(ScriptedTurn(
                status = 429,
                body = "{\"error\":{\"message\":\"slow down\"}}",
            ))
            try {
                client.chat(listOf(userMessage("hi")), emptyList())
                fail("expected LlmException")
            } catch (e: LlmException) {
                assertEquals(429, e.status)
                assertNull(e.retryAfter)
                assertTrue(e.message.endsWith("{\"error\":{\"message\":\"slow down\"}}"))
                assertFalse(e.message.contains("Retrying"))
            }
            assertEquals(2, server.requests.size)

            server.queue.add(ScriptedTurn(
                status = 429,
                body = "{\"error\":{\"message\":\"slow down\"}}",
                headers = mapOf("Retry-After" to "0"),
            ))
            try {
                client.chat(listOf(userMessage("hi")), emptyList())
                fail("expected LlmException")
            } catch (_: LlmException) {
            }
            assertEquals(3, server.requests.size)
            assertTrue(waits.isEmpty())

            server.queue.add(ScriptedTurn(
                status = 429,
                body = "{\"error\":{\"message\":\"slow down\"}}",
                headers = mapOf("Retry-After" to "1"),
            ))
            server.queue.add(ScriptedTurn(
                status = 429,
                body = "{\"error\":{\"message\":\"still slow\"}}",
                headers = mapOf("Retry-After" to "1"),
            ))
            try {
                client.chat(listOf(userMessage("hi")), emptyList())
                fail("expected LlmException")
            } catch (e: LlmException) {
                assertEquals(429, e.status)
                assertTrue(e.message.contains("still slow"))
            }
            assertEquals(5, server.requests.size)
            assertEquals(listOf(Duration.ofSeconds(1)), waits)
        }
    }

    @Test
    fun errorMappingUsesDartFriendlyCopyAndSnipsLongBodies() {
        runBlocking {
            val expected = listOf(
                401 to ("401 \u2014 the API key was rejected. Check the key in Settings " +
                    "or the build-time secrets. B"),
                402 to ("402 \u2014 the provider wants payment for this model. Go covers Go " +
                    "models; Console paid models need Console credits. B"),
                403 to "403 \u2014 this key is not allowed to use this model. B",
                404 to "404 \u2014 wrong base URL or model name. B",
                429 to "429 \u2014 rate limited or out of credits. B",
                500 to "HTTP 500 \u2014 B",
            )
            val client = makeClient(stream = false)
            for ((status, message) in expected) {
                server.queue.add(ScriptedTurn(status = status, body = "B"))
                try {
                    client.chat(listOf(userMessage("hi")), emptyList())
                    fail("expected LlmException for $status")
                } catch (e: LlmException) {
                    assertEquals(status, e.status)
                    assertEquals(message, e.message)
                }
            }
            val longBody = "x".repeat(450)
            server.queue.add(ScriptedTurn(status = 500, body = longBody))
            try {
                client.chat(listOf(userMessage("hi")), emptyList())
                fail("expected LlmException")
            } catch (e: LlmException) {
                assertEquals("HTTP 500 \u2014 " + "x".repeat(400) + "...", e.message)
            }
        }
    }

    @Test
    fun streamErrorEventEmptyStreamAndMalformedFrames() {
        runBlocking {
            val client = makeClient(stream = true)
            server.queue.add(ScriptedTurn(
                rawSse = "data: {\"error\":{\"message\":\"boom\"}}\n\ndata: [DONE]\n\n",
            ))
            try {
                client.chat(listOf(userMessage("hi")), emptyList())
                fail("expected LlmException")
            } catch (e: LlmException) {
                assertEquals("boom", e.message)
            }

            server.queue.add(ScriptedTurn(rawSse = "data: [DONE]\n\n"))
            try {
                client.chat(listOf(userMessage("hi")), emptyList())
                fail("expected LlmException")
            } catch (e: LlmException) {
                assertEquals(
                    "The provider streamed an empty response. Try turning streaming off in Settings.",
                    e.message,
                )
            }

            server.queue.add(ScriptedTurn(
                rawSse = "event: message\n\ndata: {not json}\n\ndata: \n\n" +
                    "data: {\"choices\":[{\"delta\":{\"content\":\"hello\"}}]}\n\n" +
                    "data: [DONE]\n\n",
            ))
            val turn = client.chat(listOf(userMessage("hi")), emptyList())
            assertEquals("hello", turn.text)
        }
    }

    @Test
    fun nonJsonWholeNoChoicesAndModelsErrors() {
        runBlocking {
            val client = makeClient(stream = false)
            server.queue.add(ScriptedTurn(body = "not json"))
            try {
                client.chat(listOf(userMessage("hi")), emptyList())
                fail("expected LlmException")
            } catch (e: LlmException) {
                assertEquals("Provider returned something that is not JSON: not json", e.message)
            }
            server.queue.add(ScriptedTurn(body = "{\"choices\":[]}"))
            try {
                client.chat(listOf(userMessage("hi")), emptyList())
                fail("expected LlmException")
            } catch (e: LlmException) {
                assertEquals("Provider returned no choices: {\"choices\":[]}", e.message)
            }

            server.modelsStatus = 500
            server.modelsBody = "oops"
            try {
                client.modelsDetailed()
                fail("expected LlmException")
            } catch (e: LlmException) {
                assertEquals(500, e.status)
                assertEquals("HTTP 500 \u2014 oops", e.message)
            }

            server.modelsStatus = 200
            server.modelsBody = "{\"nope\":1}"
            try {
                client.modelsDetailed()
                fail("expected LlmException")
            } catch (e: LlmException) {
                assertEquals(
                    "Unexpected /models response: {\"nope\":1}",
                    e.message,
                )
            }

            server.modelsBody = Fixtures.text("models/models_catalog.json")
            assertEquals(
                listOf(
                    "beam-contributor",
                    "glm-5.3-flash",
                    "jev-1.14",
                    "muse-ember-1.1-free",
                    "text-embedding-3-small",
                ),
                client.models(),
            )
            val modelsRequest = server.modelRequests.last()
            assertEquals("GET", modelsRequest.method)
            assertEquals("/v1/models", modelsRequest.path)
            assertEquals("Bearer test", modelsRequest.headers["authorization"])
            assertEquals(3, server.modelRequests.size)
        }
    }

    @Test
    fun responsesRetriesWithoutReasoningObjectOn400() {
        runBlocking {
            server.queue.add(ScriptedTurn(
                status = 400,
                body = "{\"error\":{\"message\":\"unknown parameter: reasoning\"}}",
            ))
            server.queue.add(ScriptedTurn(body = Fixtures.text("llm/responses_whole.json")))
            val routed = base().copyWith(responsesModels = setOf("model/a"))
            val turn = makeClient(settings = routed, stream = false)
                .chat(listOf(userMessage("hi")), emptyList())
            assertEquals("408", turn.text)
            assertEquals(2, server.requests.size)
            assertTrue(server.requests[0].body.containsKey("reasoning"))
            assertFalse(server.requests[1].body.containsKey("reasoning"))
            assertEquals("/v1/responses", server.requests[0].path)
            assertEquals("/v1/responses", server.requests[1].path)
        }
    }

    @Test
    fun responsesRouteRejectFallsBackToChatCompletions() {
        runBlocking {
            server.queue.add(ScriptedTurn(
                status = 404,
                body = "{\"error\":{\"message\":\"unknown endpoint\"}}",
            ))
            server.queue.add(chatWhole())
            val routed = base().copyWith(responsesModels = setOf("model/a"))
            val turn = makeClient(settings = routed, stream = false)
                .chat(listOf(userMessage("hi")), emptyList())
            assertEquals("ok", turn.text)
            assertEquals(
                listOf("/v1/responses", "/v1/chat/completions"),
                server.requests.map { it.path },
            )
        }
    }

    @Test
    fun responsesStreamErrorAfterOutputDoesNotFallBack() {
        runBlocking {
            server.queue.add(ScriptedTurn(
                rawSse = "data: {\"type\":\"response.output_text.delta\",\"delta\":\"partial\"}\n\n" +
                    "data: {\"type\":\"error\",\"error\":{\"message\":\"boom\"}}\n\n" +
                    "data: [DONE]\n\n",
            ))
            val deltas = mutableListOf<String>()
            val routed = base().copyWith(responsesModels = setOf("model/a"))
            try {
                makeClient(settings = routed, stream = false).chat(
                    messages = listOf(userMessage("hi")),
                    tools = emptyList(),
                    onDelta = { deltas.add(it) },
                )
                fail("expected LlmException")
            } catch (e: LlmException) {
                assertEquals("boom", e.message)
            }
            assertEquals(listOf("partial"), deltas)
            assertEquals(1, server.requests.size)
        }
    }

    @Test
    fun responsesWholeSupportsReasoningContentIncompleteAndFailedShapes() {
        runBlocking {
            val routed = base().copyWith(responsesModels = setOf("model/a"))
            val client = makeClient(settings = routed, stream = false)
            server.queue.add(ScriptedTurn(body =
                "{\"status\":\"incomplete\",\"output\":[" +
                    "{\"type\":\"reasoning\",\"content\":[{\"type\":\"reasoning_text\",\"text\":\"deep\"}]}," +
                    "{\"type\":\"message\",\"content\":[{\"type\":\"output_text\",\"text\":\"part\"}]}" +
                    "]}",
            ))
            val turn = client.chat(listOf(userMessage("hi")), emptyList())
            assertEquals("deep", turn.reasoning)
            assertEquals("part", turn.text)
            assertEquals("length", turn.finishReason)
            assertTrue(turn.toolCalls.isEmpty())
            assertNull(turn.usage)

            server.queue.add(ScriptedTurn(body =
                "{\"status\":\"failed\",\"error\":{\"message\":\"failed hard\"}}",
            ))
            try {
                client.chat(listOf(userMessage("hi")), emptyList())
                fail("expected LlmException")
            } catch (e: LlmException) {
                assertEquals("failed hard", e.message)
            }

            server.queue.add(ScriptedTurn(body = "{\"error\":{\"message\":\"api says no\"}}"))
            try {
                client.chat(listOf(userMessage("hi")), emptyList())
                fail("expected LlmException")
            } catch (e: LlmException) {
                assertEquals("api says no", e.message)
            }
        }
    }

    @Test
    fun responsesAccumulatorErrorEventsThrowAndIncompleteSetsLength() {
        val acc = ResponsesAccumulator()
        try {
            acc.feed(obj("{\"type\":\"response.failed\",\"response\":{\"error\":{\"message\":\"bad\"}}}"))
            fail("expected LlmException")
        } catch (e: LlmException) {
            assertEquals("bad", e.message)
        }
        try {
            acc.feed(obj("{\"type\":\"error\",\"error\":{\"message\":\"oops\"}}"))
            fail("expected LlmException")
        } catch (e: LlmException) {
            assertEquals("oops", e.message)
        }
        try {
            acc.feed(obj("{\"type\":\"error\",\"error\":\"plain\"}"))
            fail("expected LlmException")
        } catch (e: LlmException) {
            assertEquals("plain", e.message)
        }
        val incomplete = ResponsesAccumulator()
        incomplete.feed(obj("{\"type\":\"response.incomplete\",\"response\":{\"status\":\"incomplete\"}}"))
        assertEquals("length", incomplete.build().finishReason)
    }

    @Test
    fun streamFlowEmitsDeltasThenDoneAndPropagatesErrors() {
        runBlocking {
            server.queue.add(ScriptedTurn(rawSse = Fixtures.text("llm/chat_stream.sse")))
            val events = makeClient(stream = true)
                .stream(listOf(userMessage("hi")))
                .toList()
            assertEquals(3, events.size)
            assertEquals(LlmStreamEvent.TextDelta("Hel"), events[0])
            assertEquals(LlmStreamEvent.TextDelta("lo"), events[1])
            val done = events[2] as LlmStreamEvent.Done
            assertEquals("Hello", done.turn.text)

            server.queue.add(ScriptedTurn(
                status = 500,
                body = "{\"error\":{\"message\":\"server down\"}}",
            ))
            try {
                makeClient(stream = false).stream(listOf(userMessage("hi"))).toList()
                fail("expected LlmException")
            } catch (e: LlmException) {
                assertTrue(e.message.contains("server down"))
            }
        }
    }

    @Test
    fun modelCatalogFetchRoutesSubsequentChatToResponsesAndStampsClock() {
        runBlocking {
            val fixed = Instant.parse("2026-12-24T00:00:00Z")
            server.modelsBody = Fixtures.text("models/models_catalog.json")
            val settings = base().copyWith(
                provider = "custom",
                model = "muse-ember-1.1-free",
            )
            val client = makeClient(
                settings = settings,
                stream = false,
                clock = { fixed },
            )
            client.modelsDetailed()
            assertEquals(fixed, client.catalogFetchedAt)
            server.queue.add(ScriptedTurn(body = Fixtures.text("llm/responses_whole.json")))
            client.chat(listOf(userMessage("hi")), emptyList())
            val request = server.requests.single()
            assertEquals("/v1/responses", request.path)
            assertTrue(request.body.containsKey("input"))
            assertFalse(request.body.containsKey("messages"))
            assertNotNull(server.modelRequests.single())
        }
    }

    @Test
    fun networkErrorCopyOnRefusedConnection() {
        runBlocking {
            val port = ServerSocket(0).use { it.localPort }
            val client = makeClient(
                stream = false,
                baseUrlOverride = "http://127.0.0.1:$port/v1",
                timeouts = LlmTimeouts(connect = Duration.ofSeconds(2)),
            )
            try {
                client.chat(listOf(userMessage("hi")), emptyList())
                fail("expected LlmException")
            } catch (e: LlmException) {
                assertTrue(e.message.startsWith("Network error: "))
                assertTrue(e.message.endsWith(". Check the base URL and your connection."))
                assertNull(e.status)
            }
        }
    }
}
