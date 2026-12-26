// Kotlin - llm/LlmWireTest.kt - Phase 3 port of test/llm_wire_test.dart
package com.mobileagent.llm

import com.mobileagent.model.ChatMessage
import com.mobileagent.model.ProviderPreset
import com.mobileagent.model.Role
import com.mobileagent.model.Secrets
import com.mobileagent.model.Settings
import com.mobileagent.model.ToolCall
import com.mobileagent.model.asStringOrNull
import com.mobileagent.support.FakeLlmServer
import com.mobileagent.support.Fixtures
import com.mobileagent.support.ScriptedTurn
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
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

class LlmWireTest {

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

    private fun client(settings: Settings): LlmClient =
        LlmClient(settings.copyWith(baseUrl = baseUrl, stream = false))

    private fun streamingClient(
        settings: Settings,
        timeouts: LlmTimeouts = LlmTimeouts(),
    ): LlmClient = LlmClient(
        settings = settings.copyWith(baseUrl = baseUrl, stream = true),
        timeouts = timeouts,
    )

    private fun contentChunk(text: String): JsonObject = buildJsonObject {
        put("choices", buildJsonArray {
            add(buildJsonObject {
                put("index", 0)
                put("delta", buildJsonObject { put("content", text) })
            })
        })
    }

    // ---- ported from test/llm_wire_test.dart -------------------------------

    @Test
    fun reasoningEffortIsSentOnlyForAModelThatHasOne() {
        runBlocking {
            server.queue.add(chatWhole())
            client(base().copyWith(effortByModel = mapOf("model/a" to "high")))
                .chat(listOf(userMessage("hi")), emptyList())
            assertEquals("high", server.requests.single().body["reasoning_effort"].asStringOrNull())

            server.queue.add(chatWhole())
            client(base()).chat(listOf(userMessage("hi")), emptyList())
            assertFalse(server.requests.last().body.containsKey("reasoning_effort"))
        }
    }

    @Test
    fun aProviderThatRejectsReasoningEffortGetsOneRetryWithoutIt() {
        runBlocking {
            server.queue.add(ScriptedTurn(
                status = 400,
                body = "{\"error\":{\"message\":\"unknown parameter: reasoning_effort\"}}",
            ))
            server.queue.add(chatWhole())
            val turn = client(base().copyWith(effortByModel = mapOf("model/a" to "max")))
                .chat(listOf(userMessage("hi")), emptyList())
            assertEquals("ok", turn.text)
            assertEquals(2, server.requests.size)
            assertEquals("max", server.requests.first().body["reasoning_effort"].asStringOrNull())
            assertFalse(server.requests.last().body.containsKey("reasoning_effort"))
        }
    }

    @Test
    fun error402ExplainsCreditsInsteadOfDumpingRawHttp() {
        runBlocking {
            server.queue.add(ScriptedTurn(
                status = 402,
                body = Fixtures.text("llm/chat_error.json"),
            ))
            try {
                client(base()).chat(listOf(userMessage("hi")), emptyList())
                fail("expected LlmException")
            } catch (e: LlmException) {
                assertEquals(402, e.status)
                assertTrue(e.message.contains("Console credits"))
            }
        }
    }

    @Test
    fun modelsDetailedParsesChatFreeTrainingAndEffortLevels() {
        runBlocking {
            server.modelsBody = Fixtures.text("models/models_catalog.json")
            val models = client(base()).modelsDetailed()
            val ids = models.map { it.id }
            assertTrue(ids.containsAll(listOf("glm-5.3-flash", "beam-contributor")))

            val glm = models.first { it.id == "glm-5.3-flash" }
            assertEquals(listOf("low", "high", "max"), glm.efforts)
            assertTrue(glm.vision)
            assertFalse(glm.free)
            assertTrue(glm.chat)

            val beam = models.first { it.id == "beam-contributor" }
            assertTrue(beam.free)
            assertTrue(beam.training)

            assertFalse(models.first { it.id == "text-embedding-3-small" }.chat)
            assertFalse(models.first { it.id == "jev-1.14" }.chat)

            val muse = models.first { it.id == "muse-ember-1.1-free" }
            assertTrue(muse.responses)
            assertFalse(glm.responses)
        }
    }

    @Test
    fun aResponsesRoutedModelPostsToResponsesWithSummaryReasoning() {
        runBlocking {
            server.queue.add(ScriptedTurn(body = Fixtures.text("llm/responses_whole.json")))
            val routed = base().copyWith(responsesModels = setOf("model/a"))
            val tools = listOf(obj(
                "{\"type\":\"function\",\"function\":{\"name\":\"read_file\"," +
                    "\"description\":\"read\",\"parameters\":{\"type\":\"object\"}}}",
            ))
            val turn = client(routed).chat(
                messages = listOf(
                    obj("{\"role\":\"system\",\"content\":\"be brief\"}"),
                    userMessage("hi"),
                ),
                tools = tools,
            )
            assertEquals("seventeen times twenty-four", turn.reasoning)
            assertEquals("408", turn.text)
            assertEquals("read_file", turn.toolCalls.single().name)
            assertEquals("call_9", turn.toolCalls.single().id)
            assertEquals(100, turn.usage?.prompt)
            assertEquals(40, turn.usage?.cached)
            assertEquals(15, turn.usage?.reasoning)

            val sent = server.requests.single()
            assertFalse(sent.body.containsKey("messages"))
            assertEquals("be brief", sent.body["instructions"].asStringOrNull())
            assertEquals("[{\"role\":\"user\",\"content\":\"hi\"}]", sent.body["input"].toString())
            assertEquals("{\"effort\":\"medium\",\"summary\":\"auto\"}", sent.body["reasoning"].toString())
            assertEquals("false", sent.body["store"].toString())
            assertEquals("[\"reasoning.encrypted_content\"]", sent.body["include"].toString())
            assertEquals(
                "read_file",
                (sent.body["tools"] as JsonArray)[0].jsonObject["name"].asStringOrNull(),
            )
            assertEquals(
                "{\"model\":\"model/a\",\"instructions\":\"be brief\"," +
                    "\"input\":[{\"role\":\"user\",\"content\":\"hi\"}]," +
                    "\"tools\":[{\"type\":\"function\",\"name\":\"read_file\"," +
                    "\"description\":\"read\",\"parameters\":{\"type\":\"object\"}}]," +
                    "\"tool_choice\":\"auto\",\"stream\":true,\"store\":false," +
                    "\"include\":[\"reasoning.encrypted_content\"]," +
                    "\"reasoning\":{\"effort\":\"medium\",\"summary\":\"auto\"}}",
                sent.rawBody,
            )
            assertEquals("/v1/responses", sent.path)

            // Routing follows the catalog id, not the provider preset: a custom
            // provider carrying the same model id still takes /responses.
            server.queue.add(ScriptedTurn(body = Fixtures.text("llm/responses_whole.json")))
            client(routed.copyWith(provider = "custom")).chat(
                messages = listOf(userMessage("hi")),
                tools = emptyList(),
            )
            assertTrue(server.requests.last().body.containsKey("input"))
            assertFalse(server.requests.last().body.containsKey("messages"))
            assertEquals("/v1/responses", server.requests.last().path)
        }
    }

    @Test
    fun responsesAccumulatorFoldsSummaryTextAndCallDeltas() {
        val acc = ResponsesAccumulator()
        acc.feed(obj("{\"type\":\"response.reasoning_summary_text.delta\",\"delta\":\"thinking \"}"))
        assertEquals("thinking ", acc.lastReasoningDelta)
        acc.feed(obj(
            "{\"type\":\"response.output_item.added\",\"item\":{\"id\":\"fc_1\"," +
                "\"type\":\"function_call\",\"call_id\":\"call_9\",\"name\":\"read_file\"," +
                "\"arguments\":\"\"}}",
        ))
        acc.feed(obj(
            "{\"type\":\"response.function_call_arguments.delta\",\"item_id\":\"fc_1\"," +
                "\"delta\":\"{\\\"path\\\":\"}",
        ))
        acc.feed(obj(
            "{\"type\":\"response.function_call_arguments.delta\",\"item_id\":\"fc_1\"," +
                "\"delta\":\"\\\"/sd\\\"}\"}",
        ))
        val textDelta = acc.feed(obj(
            "{\"type\":\"response.output_text.delta\",\"delta\":\"done\"}",
        ))
        assertEquals("done", textDelta)
        acc.feed(obj(
            "{\"type\":\"response.completed\",\"response\":{\"status\":\"completed\"," +
                "\"usage\":{\"input_tokens\":100,\"output_tokens\":20," +
                "\"input_tokens_details\":{\"cached_tokens\":40}," +
                "\"output_tokens_details\":{\"reasoning_tokens\":15}}}}",
        ))
        val turn = acc.build()
        assertEquals("thinking ", turn.reasoning)
        assertEquals("done", turn.text)
        assertEquals("call_9", turn.toolCalls.single().id)
        assertEquals("{\"path\":\"/sd\"}", turn.toolCalls.single().arguments)
        assertEquals(100, turn.usage?.prompt)
        assertEquals(40, turn.usage?.cached)
        assertEquals(15, turn.usage?.reasoning)
    }

    @Test
    fun responsesAccumulatorReadsSummaryFromTheDoneReasoningItem() {
        val acc = ResponsesAccumulator()
        acc.feed(obj(
            "{\"type\":\"response.output_item.done\",\"item\":{\"type\":\"reasoning\"," +
                "\"summary\":[{\"type\":\"summary_text\",\"text\":\"only on done\"}]," +
                "\"encrypted_content\":\"opaque\"}}",
        ))
        acc.feed(obj("{\"type\":\"response.output_text.delta\",\"delta\":\"answer\"}"))
        val turn = acc.build()
        assertEquals("only on done", turn.reasoning)
        assertEquals("answer", turn.text)
    }

    @Test
    fun streamKeepsReasoningContentOnItsOwnChannel() {
        val acc = StreamAccumulator()
        acc.feed(obj("{\"choices\":[{\"delta\":{\"reasoning_content\":\"because \"}}]}"))
        assertEquals("because ", acc.lastReasoningDelta)
        acc.feed(obj(
            "{\"choices\":[{\"delta\":{\"reasoning_content\":\"of the rules\"," +
                "\"content\":\"answer\"}}]}",
        ))
        val turn = acc.build()
        assertEquals("because of the rules", turn.reasoning)
        assertEquals("answer", turn.text)
    }

    @Test
    fun streamAlsoReadsReasoningThinkingReasoningDetailsShapes() {
        val acc = StreamAccumulator()
        acc.feed(obj("{\"choices\":[{\"delta\":{\"reasoning\":\"openrouter style \"}}]}"))
        assertEquals("openrouter style ", acc.lastReasoningDelta)
        acc.feed(obj("{\"choices\":[{\"delta\":{\"thinking\":\"thinking key \"}}]}"))
        assertEquals("thinking key ", acc.lastReasoningDelta)
        acc.feed(obj(
            "{\"choices\":[{\"delta\":{\"reasoning_details\":[" +
                "{\"type\":\"reasoning.text\",\"text\":\"details text\"}," +
                "{\"type\":\"reasoning.summary\",\"summary\":\" + summary\"}]}}]}",
        ))
        assertEquals("details text + summary", acc.lastReasoningDelta)
        acc.feed(obj("{\"choices\":[{\"delta\":{\"content\":\"answer\"}}]}"))
        val turn = acc.build()
        assertEquals("openrouter style thinking key details text + summary", turn.reasoning)
        assertEquals("answer", turn.text)
    }

    @Test
    fun reasoningDetailsDoNotDoubleCountAlongsideStringKeys() {
        val acc = StreamAccumulator()
        acc.feed(obj(
            "{\"choices\":[{\"delta\":{\"reasoning_content\":\"counted once\"," +
                "\"reasoning_details\":[{\"text\":\"counted once\"}]}}]}",
        ))
        assertEquals("counted once", acc.build().reasoning)
    }

    @Test
    fun wireWithNoToolCallsAndEmptyTextIsStillAValidDelta() {
        val acc = StreamAccumulator()
        val delta = acc.feed(obj("{\"choices\":[{\"delta\":{\"role\":\"assistant\"}}]}"))
        assertNull(delta)
        assertTrue(acc.build().toolCalls.isEmpty())
    }

    @Test
    fun streamAccumulatorPreservesGeminiExtraContentAndChatMessageToWireEchoesItBack() {
        val acc = StreamAccumulator()
        acc.feed(obj(
            "{\"choices\":[{\"delta\":{\"role\":\"assistant\",\"tool_calls\":[{\"index\":0," +
                "\"id\":\"call_gem_1\",\"type\":\"function\",\"function\":{\"name\":\"list_dir\"," +
                "\"arguments\":\"{\\\"path\\\":\"},\"extra_content\":{\"google\":" +
                "{\"thought_signature\":\"sig_abc123\"}}}]}}]}",
        ))
        acc.feed(obj(
            "{\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":" +
                "{\"arguments\":\"\\\"~\\\"}\"}}]},\"finish_reason\":\"tool_calls\"}]}",
        ))
        val expectedExtra = obj("{\"google\":{\"thought_signature\":\"sig_abc123\"}}")
        val turn = acc.build()
        assertEquals(1, turn.toolCalls.size)
        val call = turn.toolCalls.single()
        assertEquals("call_gem_1", call.id)
        assertEquals("list_dir", call.name)
        assertEquals("{\"path\":\"~\"}", call.arguments)
        assertEquals(expectedExtra.toString(), call.extraContent.toString())

        // Round-trip through thread JSON persistence and wire output.
        val message = ChatMessage(
            id = "m1",
            role = Role.ASSISTANT,
            toolCalls = turn.toolCalls,
        )
        val restored = ChatMessage.fromJsonObject(message.toJsonObject())
        val wire = restored.toWire()
        val wireCall = (wire["tool_calls"] as JsonArray).single().jsonObject
        assertEquals(expectedExtra.toString(), wireCall["extra_content"].toString())

        // Calls without extra_content omit the key so other providers stay untouched.
        val plain = ChatMessage(
            id = "m2",
            role = Role.ASSISTANT,
            toolCalls = listOf(ToolCall(id = "c2", name = "tap", arguments = "{}")),
        ).toWire()
        val plainCall = (plain["tool_calls"] as JsonArray).single().jsonObject
        assertFalse(plainCall.containsKey("extra_content"))
    }

    @Test
    fun nonStreamChatPreservesGeminiExtraContentOnToolCalls() {
        runBlocking {
            server.queue.add(ScriptedTurn(body = Fixtures.text("llm/chat_extra_content_whole.json")))
            val turn = client(base().copyWith(provider = "gemini")).chat(
                messages = listOf(userMessage("info")),
                tools = emptyList(),
            )
            assertEquals(
                obj("{\"google\":{\"thought_signature\":\"sig_whole_999\"}}").toString(),
                turn.toolCalls.single().extraContent.toString(),
            )
        }
    }

    @Test
    fun modelsDetailedStripsGeminiModelsPrefixFiltersNonChatAndMarksVision() {
        runBlocking {
            server.modelsBody = """
                {"data":[
                  {"id":"models/gemini-3.8-flash","owned_by":"google"},
                  {"id":"models/gemini-3.5-flash-lite","owned_by":"google"},
                  {"id":"models/gemini-3.5-transcribe","owned_by":"google"},
                  {"id":"models/gemini-decision-1","owned_by":"google"},
                  {"id":"models/gemini-decision-2","owned_by":"google"},
                  {"id":"models/gemini-2.0-flash-001","owned_by":"google"},
                  {"id":"models/gemini-2.5-flash-image","owned_by":"google"},
                  {"id":"models/gemini-2.5-flash-preview-tts","owned_by":"google"},
                  {"id":"models/gemma-3-27b-it","owned_by":"google"},
                  {"id":"models/deep-research-pro-preview","owned_by":"google"},
                  {"id":"models/text-embedding-004","owned_by":"google"},
                  {"id":"models/imagen-3.0-generate-002","owned_by":"google"},
                  {"id":"models/veo-2.0-generate-001","owned_by":"google"},
                  {"id":"models/aqa","owned_by":"google"}
                ]}
            """.trimIndent()
            val models = client(base().copyWith(provider = "gemini")).modelsDetailed()
            val chatIds = models.filter { it.chat }.map { it.id }
            assertEquals(listOf("gemini-3.5-flash-lite", "gemini-3.8-flash"), chatIds)
            for (model in models.filter { it.chat }) {
                assertTrue(model.vision)
            }
            assertFalse(models.first { it.id == "text-embedding-004" }.chat)
            assertFalse(models.first { it.id == "imagen-3.0-generate-002" }.chat)
            assertFalse(models.first { it.id == "gemini-3.5-transcribe" }.chat)
            assertFalse(models.first { it.id == "gemini-decision-1" }.chat)
            assertFalse(models.first { it.id == "gemini-decision-2" }.chat)
        }
    }

    @Test
    fun nonGeminiAggregatorsKeepOwnedByGoogleModelsInThePicker() {
        runBlocking {
            server.modelsBody = """
                {"data":[
                  {"id":"google/gemini-2.5-pro","owned_by":"google"},
                  {"id":"gemma2-9b-it","owned_by":"google"}
                ]}
            """.trimIndent()
            val models = client(base().copyWith(provider = "openrouter")).modelsDetailed()
            assertEquals(
                listOf("gemma2-9b-it", "google/gemini-2.5-pro"),
                models.filter { it.chat }.map { it.id },
            )
        }
    }

    @Test
    fun providerPresetsSupplyDefaultModelsAndClassifierRouting() {
        assertNotNull(ProviderPreset.gemini.model)
        assertNotNull(ProviderPreset.openai.model)
        assertNotNull(ProviderPreset.groq.model)

        // Empty classifierModel uses the active regular model on every provider.
        assertEquals(
            "qwen3.8-flash",
            Settings(provider = "opencode", model = "qwen3.8-flash").effectiveClassifierModel,
        )
        assertEquals(
            "gemini-3.8-flash",
            Settings(provider = "gemini", model = "gemini-3.8-flash").effectiveClassifierModel,
        )
        assertEquals(
            "gpt-4o-mini",
            Settings(provider = "openai", model = "gpt-4o-mini").effectiveClassifierModel,
        )
        // No legacy guard: a classifier id is honored on every provider.
        assertEquals(
            "glm-5.3-flash",
            Settings(
                provider = "gemini",
                model = "gemini-3.8-flash",
                classifierModel = "glm-5.3-flash",
            ).effectiveClassifierModel,
        )
        // An explicit custom classifierModel is respected on any provider.
        assertEquals(
            "gemini-3.5-flash-lite",
            Settings(
                provider = "gemini",
                model = "gemini-3.8-flash",
                classifierModel = "gemini-3.5-flash-lite",
            ).effectiveClassifierModel,
        )
        // Settings.fromJson without a classifierModel key defaults to '' and uses
        // the active regular model.
        val parsed = Settings.fromJsonObject(buildJsonObject {
            put("provider", "gemini")
            put("model", "gemini-3.5-flash-lite")
        })
        assertEquals("", parsed.classifierModel)
        assertEquals("gemini-3.5-flash-lite", parsed.effectiveClassifierModel)
    }

    // test('AppState.updateSettings clears PermissionGate cooldown when ...')
    // is deferred to Phase 4/6: PermissionGate and AppState do not exist yet.

    // ---- StreamAccumulator cases deferred from test/core_test.dart ----------

    @Test
    fun streamAccumulatorJoinsContentDeltas() {
        val acc = StreamAccumulator()
        acc.feed(obj("{\"choices\":[{\"delta\":{\"content\":\"Hel\"}}]}"))
        acc.feed(obj("{\"choices\":[{\"delta\":{\"content\":\"lo\"}}]}"))
        val turn = acc.build()
        assertEquals("Hello", turn.text)
        assertTrue(turn.toolCalls.isEmpty())
    }

    @Test
    fun streamAccumulatorAssemblesPartialToolCallsByIndex() {
        val acc = StreamAccumulator()
        acc.feed(obj(
            "{\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_a\"," +
                "\"function\":{\"name\":\"list_dir\",\"arguments\":\"{\\\"path\\\"\"}}]}}]}",
        ))
        acc.feed(obj(
            "{\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":" +
                "{\"arguments\":\":\\\"~/DCIM\\\"}\"}}]}}]}",
        ))
        val turn = acc.build()
        assertEquals(1, turn.toolCalls.size)
        assertEquals("call_a", turn.toolCalls.first().id)
        assertEquals("list_dir", turn.toolCalls.first().name)
        val parsed = Json.parseToJsonElement(turn.toolCalls.first().arguments)
        assertEquals("~/DCIM", parsed.jsonObject["path"].asStringOrNull())
    }

    @Test
    fun streamAccumulatorCapturesUsageAndFinishReason() {
        val acc = StreamAccumulator()
        acc.feed(obj(
            "{\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]," +
                "\"usage\":{\"prompt_tokens\":12,\"completion_tokens\":7}}",
        ))
        val turn = acc.build()
        assertEquals("stop", turn.finishReason)
        assertEquals(12, turn.usage?.prompt)
        assertEquals(19, turn.usage?.total)
    }

    // ---- fixture-backed stream / whole tests --------------------------------

    @Test
    fun chatStreamFixtureStreamsDeltasUsageAndFinishReason() {
        runBlocking {
            server.queue.add(ScriptedTurn(rawSse = Fixtures.text("llm/chat_stream.sse")))
            val deltas = mutableListOf<String>()
            val turn = streamingClient(base()).chat(
                messages = listOf(userMessage("hi")),
                tools = emptyList(),
                onDelta = { deltas.add(it) },
            )
            assertEquals(listOf("Hel", "lo"), deltas)
            assertEquals("Hello", turn.text)
            assertEquals("stop", turn.finishReason)
            assertEquals(12, turn.usage?.prompt)
            assertEquals(7, turn.usage?.completion)
            assertEquals("/v1/chat/completions", server.requests.single().path)
        }
    }

    @Test
    fun chatStreamPartialToolCallsFixtureAssemblesArguments() {
        runBlocking {
            server.queue.add(ScriptedTurn(
                rawSse = Fixtures.text("llm/chat_stream_partial_tool_calls.sse"),
            ))
            val turn = streamingClient(base()).chat(
                messages = listOf(userMessage("hi")),
                tools = emptyList(),
            )
            assertEquals(1, turn.toolCalls.size)
            assertEquals("call_a", turn.toolCalls.single().id)
            assertEquals("list_dir", turn.toolCalls.single().name)
            assertEquals("{\"path\":\"~/DCIM\"}", turn.toolCalls.single().arguments)
            assertEquals("tool_calls", turn.finishReason)
        }
    }

    @Test
    fun reasoningStreamFixtureReadsEveryShape() {
        runBlocking {
            server.queue.add(ScriptedTurn(rawSse = Fixtures.text("llm/reasoning_stream.sse")))
            val reasoningDeltas = mutableListOf<String>()
            val turn = streamingClient(base()).chat(
                messages = listOf(userMessage("hi")),
                tools = emptyList(),
                onReasoning = { reasoningDeltas.add(it) },
            )
            assertEquals(
                "because of the rulesopenrouter style thinking key details text + summarycounted once",
                turn.reasoning,
            )
            assertEquals(
                listOf(
                    "because ",
                    "of the rules",
                    "openrouter style ",
                    "thinking key ",
                    "details text + summary",
                    "counted once",
                ),
                reasoningDeltas,
            )
            assertEquals("answer", turn.text)
        }
    }

    @Test
    fun geminiExtraContentStreamFixtureRoundTripsThoughtSignature() {
        runBlocking {
            server.queue.add(ScriptedTurn(rawSse = Fixtures.text("llm/gemini_extra_content.sse")))
            val turn = streamingClient(base()).chat(
                messages = listOf(userMessage("hi")),
                tools = emptyList(),
            )
            val call = turn.toolCalls.single()
            assertEquals("call_gem_1", call.id)
            assertEquals("list_dir", call.name)
            assertEquals("{\"path\":\"~\"}", call.arguments)
            assertEquals(
                obj("{\"google\":{\"thought_signature\":\"sig_abc123\"}}").toString(),
                call.extraContent.toString(),
            )
        }
    }

    @Test
    fun responsesStreamFixtureFoldsSummaryTextAndCallDeltas() {
        runBlocking {
            server.queue.add(ScriptedTurn(rawSse = Fixtures.text("llm/responses_stream.sse")))
            val deltas = mutableListOf<String>()
            val reasoning = mutableListOf<String>()
            val routed = base().copyWith(responsesModels = setOf("model/a"))
            // Settings say stream=false; Responses always inspects the content type.
            val turn = client(routed).chat(
                messages = listOf(userMessage("hi")),
                tools = emptyList(),
                onDelta = { deltas.add(it) },
                onReasoning = { reasoning.add(it) },
            )
            assertEquals(listOf("thinking "), reasoning)
            assertEquals(listOf("done"), deltas)
            assertEquals("thinking ", turn.reasoning)
            assertEquals("done", turn.text)
            assertEquals("call_9", turn.toolCalls.single().id)
            assertEquals("read_file", turn.toolCalls.single().name)
            assertEquals("{\"path\":\"/sd\"}", turn.toolCalls.single().arguments)
            assertEquals(100, turn.usage?.prompt)
            assertEquals(40, turn.usage?.cached)
            assertEquals(15, turn.usage?.reasoning)
            assertEquals("/v1/responses", server.requests.single().path)
            assertEquals("true", server.requests.single().body["stream"].toString())
        }
    }

    @Test
    fun chatToolCallsWholeFixtureParsesToolCalls() {
        runBlocking {
            server.queue.add(ScriptedTurn(body = Fixtures.text("llm/chat_tool_calls.json")))
            val turn = client(base()).chat(
                messages = listOf(userMessage("hi")),
                tools = emptyList(),
            )
            assertEquals("tool_calls", turn.finishReason)
            val call = turn.toolCalls.single()
            assertEquals("call_1", call.id)
            assertEquals("list_dir", call.name)
            assertEquals("{\"path\":\"~/DCIM\"}", call.arguments)
            assertNull(call.extraContent)
        }
    }
}
