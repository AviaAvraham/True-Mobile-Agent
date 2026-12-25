// Kotlin - agent/AgentLoopTest.kt - Phase 4b port of test/agent_loop_test.dart
//
// The loop is driven end-to-end through FakeLlmServer plus fake tool providers
// (screen tools, run_command, save_macro) and the real minimal tools
// (wait/remember/forget). 18 of the 24 Dart tests port 1:1; the 6 tool-level
// cases (drive_screen_control direct 3, self_test 3) belong to Phase 5's
// buildTools() and are tracked in docs/migration-inventory.md.
package com.mobileagent.agent

import com.mobileagent.llm.LlmClient
import com.mobileagent.model.Attachment
import com.mobileagent.model.ChatMessage
import com.mobileagent.model.Role
import com.mobileagent.model.Secrets
import com.mobileagent.model.Settings
import com.mobileagent.model.asArrayOrNull
import com.mobileagent.model.asObjectOrNull
import com.mobileagent.model.asStringOrNull
import com.mobileagent.storage.MemoryStore
import com.mobileagent.support.FakeLlmServer
import com.mobileagent.support.RecordedRequest
import com.mobileagent.support.ScriptedTurn
import com.mobileagent.support.scriptedToolCall
import com.mobileagent.tools.McpCatalogEntry
import com.mobileagent.tools.McpServerConfig
import com.mobileagent.tools.McpToolSchema
import com.mobileagent.tools.McpToolSource
import com.mobileagent.tools.ToolContext
import com.mobileagent.tools.ToolDef
import com.mobileagent.tools.ToolRegistry
import com.mobileagent.tools.ToolResult
import com.mobileagent.tools.minimalTools
import com.mobileagent.tools.schemaObj
import com.mobileagent.tools.schemaStr
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AgentLoopTest {

    private lateinit var server: FakeLlmServer
    private lateinit var tempRoot: File
    private lateinit var memory: MemoryStore
    private val calls = mutableListOf<String>()
    private val ranCommands = mutableListOf<String>()
    private var idSeq = 0

    private val originalSecrets: Secrets = Settings.secrets

    @Before
    fun setUp() {
        Settings.secrets = Secrets()
        server = FakeLlmServer()
        server.start()
        tempRoot = Files.createTempDirectory("agent_loop_test").toFile()
        memory = MemoryStore(File(tempRoot, "memory").apply { mkdirs() })
        calls.clear()
        ranCommands.clear()
        idSeq = 0
    }

    @After
    fun tearDown() {
        server.close()
        Settings.secrets = originalSecrets
        tempRoot.deleteRecursively()
    }

    // ---- fixtures ------------------------------------------------------------

    private fun userMsg(text: String): ChatMessage =
        ChatMessage(id = "id-${idSeq++}", role = Role.USER, text = text)

    private fun imageMsg(id: String, base64: String): ChatMessage = ChatMessage(
        id = id,
        role = Role.USER,
        text = "[image from view_image]",
        images = listOf(Attachment(base64 = base64)),
    )

    private fun call(id: String, name: String, arguments: String): JsonObject =
        scriptedToolCall(name, arguments, id)

    private fun settings(
        model: String = "primary-model",
        fallbacks: List<String> = emptyList(),
        stream: Boolean = false,
    ): Settings = Settings(
        baseUrl = server.baseUrl,
        apiKey = "test",
        model = model,
        fallbackModels = fallbacks,
        stream = stream,
        maxSteps = 25,
    )

    private fun fakeTools(): List<ToolDef> = listOf(
        ToolDef(
            name = "run_command",
            description = "fake run_command",
            parameters = schemaObj(emptyMap()),
            run = { args, ctx ->
                calls.add("run_command")
                val command = args["command"].asStringOrNull() ?: ""
                val title = args["title"].asStringOrNull() ?: "Run command"
                val ok = ctx.ask(title, command)
                if (!ok) {
                    ToolResult.ok("Cancelled by the user.")
                } else {
                    ranCommands.add(command)
                    ToolResult.ok("exit: 0\nstdout:\nok")
                }
            },
        ),
        ToolDef(
            name = "start_screen_control",
            description = "fake start_screen_control",
            parameters = schemaObj(emptyMap()),
            run = { _, ctx ->
                calls.add("start_screen_control")
                ctx.screenSession = true
                ToolResult.ok("Screen control started.")
            },
        ),
        ToolDef(
            name = "stop_screen_control",
            description = "fake stop_screen_control",
            parameters = schemaObj(emptyMap()),
            run = { _, ctx ->
                calls.add("stop_screen_control")
                ctx.screenSession = false
                ToolResult.ok("Screen control stopped.")
            },
        ),
        ToolDef(
            name = "ui_hash",
            description = "fake ui_hash",
            parameters = schemaObj(emptyMap()),
            run = { _, _ ->
                calls.add("ui_hash")
                ToolResult.ok("hash-value")
            },
        ),
        ToolDef(
            name = "ui_snapshot",
            description = "fake ui_snapshot",
            parameters = schemaObj(emptyMap()),
            run = { _, _ ->
                calls.add("ui_snapshot")
                ToolResult.ok("snapshot n1 Button \"Search\"")
            },
        ),
        ToolDef(
            name = "open_app",
            description = "fake open_app",
            parameters = schemaObj(emptyMap()),
            run = { _, _ ->
                calls.add("open_app")
                ToolResult.ok("Opened com.whatsapp")
            },
        ),
        ToolDef(
            name = "drive_screen_control",
            description = "fake drive_screen_control",
            parameters = schemaObj(emptyMap()),
            run = { _, _ ->
                calls.add("drive_screen_control")
                ToolResult.ok("drive completed")
            },
        ),
        ToolDef(
            name = "save_macro",
            description = "fake save_macro",
            parameters = schemaObj(emptyMap()),
            run = { _, ctx ->
                calls.add("save_macro")
                val steps = ctx.recordedSteps()
                if (steps.isEmpty()) {
                    ToolResult.error("Nothing recorded in this run.")
                } else {
                    ToolResult.ok("Saved macro with ${steps.size} step(s).")
                }
            },
        ),
    )

    private fun hooks(
        settingsValue: Settings,
        sink: MutableList<ChatMessage>,
        confirm: suspend (String, String) -> Boolean = { _, _ -> true },
        takeQueued: (() -> ChatMessage?)? = null,
    ): AgentHooks = AgentHooks(
        settings = { settingsValue },
        append = { sink.add(it) },
        update = { id, change ->
            val index = sink.indexOfFirst { it.id == id }
            if (index >= 0) sink[index] = change(sink[index])
        },
        setStatus = {},
        confirm = confirm,
        isCancelled = { false },
        onChanged = {},
        takeQueued = takeQueued,
    )

    private suspend fun runAgent(
        history: List<ChatMessage>,
        settingsValue: Settings,
        sink: MutableList<ChatMessage>,
        confirm: suspend (String, String) -> Boolean = { _, _ -> true },
        takeQueued: (() -> ChatMessage?)? = null,
        extraTools: List<ToolDef> = emptyList(),
        mcp: McpToolSource? = null,
    ) {
        val agent = Agent(
            hooks = hooks(settingsValue, sink, confirm, takeQueued),
            tools = ToolRegistry(minimalTools(memory) + fakeTools() + extraTools),
            mcp = mcp,
            memoryStore = memory,
            deviceInfo = { mapOf("storageRoot" to tempRoot.absolutePath) },
            llmFactory = { s, sid -> LlmClient(s, sessionId = sid) },
        )
        agent.run(history)
    }

    private fun messagesOf(request: RecordedRequest): List<JsonObject> =
        request.messages.mapNotNull { it.asObjectOrNull() }

    private fun contentOf(message: JsonObject): String =
        message["content"].asStringOrNull() ?: ""

    private fun systemContents(request: RecordedRequest): List<String> =
        messagesOf(request)
            .filter { it["role"].asStringOrNull() == "system" }
            .map { contentOf(it) }

    private fun userContents(request: RecordedRequest): List<String> =
        messagesOf(request)
            .filter { it["role"].asStringOrNull() == "user" }
            .map { contentOf(it) }

    private fun assistantError(appended: List<ChatMessage>): ChatMessage =
        appended.last { it.role == Role.ASSISTANT && it.isError }

    private fun compact(element: JsonElement): String =
        Json.encodeToString(JsonElement.serializer(), element)

    private fun jsonObject(raw: String): JsonObject =
        Json.parseToJsonElement(raw) as JsonObject

    private fun toolNamesOf(request: RecordedRequest): List<String> =
        (request.body["tools"].asArrayOrNull() ?: JsonArray(emptyList()))
            .mapNotNull { it.asObjectOrNull() }
            .mapNotNull { it["function"].asObjectOrNull()?.get("name").asStringOrNull() }

    // ---- no loop guard -------------------------------------------------------

    @Test
    fun repeatedIdenticalWaitCallsRunThroughToTheAnswer() = runBlocking {
        server.queue.addAll(
            (1..8).map { i ->
                ScriptedTurn(toolCalls = listOf(call("call_$i", "wait", "{\"seconds\":0.2}")))
            },
        )
        server.queue.add(ScriptedTurn(text = "done waiting"))
        val appended = mutableListOf<ChatMessage>()
        runAgent(listOf(userMsg("wait eight times")), settings(), appended)

        assertEquals(9, server.requests.size)
        assertTrue(appended.none { it.isError })
        assertEquals("done waiting", appended.last().text)
    }

    // ---- model fallback ------------------------------------------------------

    @Test
    fun a429FromThePrimarySendsTheNextModel() = runBlocking {
        server.queue.addAll(
            listOf(
                ScriptedTurn(status = 429, body = "{\"error\":{\"message\":\"rate limited\"}}"),
                ScriptedTurn(text = "recovered"),
            ),
        )
        val appended = mutableListOf<ChatMessage>()
        runAgent(
            listOf(userMsg("hello")),
            settings(fallbacks = listOf("backup-model")),
            appended,
        )

        assertEquals(2, server.requests.size)
        assertEquals("primary-model", server.requests[0].model)
        assertEquals("backup-model", server.requests[1].model)
        assertEquals(
            "recovered",
            appended.filter { it.role == Role.ASSISTANT }.last().text,
        )
    }

    @Test
    fun noFallbackOnceTokensWereStreamed() = runBlocking {
        server.queue.add(
            ScriptedTurn(
                sseChunks = listOf(
                    jsonObject(
                        "{\"choices\":[{\"index\":0,\"delta\":{\"content\":\"partial \"}}]}",
                    ),
                    jsonObject("{\"error\":{\"message\":\"stream blew up\"}}"),
                ),
            ),
        )
        val appended = mutableListOf<ChatMessage>()
        runAgent(
            listOf(userMsg("hello")),
            settings(stream = true, fallbacks = listOf("backup-model")),
            appended,
        )

        assertEquals(1, server.requests.size)
        assertEquals("primary-model", server.requests.single().model)
        val errorTurn = assistantError(appended)
        assertTrue(errorTurn.text.startsWith("partial"))
        assertTrue(errorTurn.text.contains("[stopped: stream blew up]"))
    }

    // ---- context trimming ----------------------------------------------------

    /**
     * Every message past the system prompt must be byte-identical to one built
     * from history (nothing rewritten or inserted), the matches run strictly
     * forward, and any skipped gapped history may only be image messages.
     */
    private fun expectOrderedSliceOf(sent: List<JsonElement>, history: List<ChatMessage>) {
        val encodings = history.map { compact(it.toWire()) }
        val sentEncodings = sent.map { compact(it) }
        var previous = -1
        var first = true
        for (encoding in sentEncodings) {
            var index = -1
            for (i in (previous + 1) until encodings.size) {
                if (encodings[i] == encoding) {
                    index = i
                    break
                }
            }
            assertTrue(
                "a sent message was rewritten, invented or reordered",
                index > previous,
            )
            if (!first) {
                for (i in (previous + 1) until index) {
                    assertTrue(
                        "a non-image message was silently dropped mid-history",
                        history[i].images.isNotEmpty(),
                    )
                }
            }
            first = false
            previous = index
        }
    }

    @Test
    fun dropsWholeOldestMessagesSurvivorsByteIdenticalBudgetKept() = runBlocking {
        server.queue.add(ScriptedTurn(text = "ok"))
        val huge = "A".repeat(720000)
        val kept1 = "B".repeat(400)
        val kept2 = "C".repeat(400)
        val history = mutableListOf<ChatMessage>()
        history.add(userMsg("first request"))
        for (i in 0 until 100) {
            history.add(userMsg("filler question $i"))
            history.add(ChatMessage(id = "fa-$i", role = Role.ASSISTANT, text = "filler answer $i"))
        }
        history.add(imageMsg("img-huge", huge))
        history.add(imageMsg("img-kept-1", kept1))
        history.add(imageMsg("img-kept-2", kept2))
        val appended = mutableListOf<ChatMessage>()
        runAgent(history, settings(), appended)

        assertEquals(1, server.requests.size)
        val request = server.requests.single()
        val messages = messagesOf(request)
        val body = request.rawBody

        assertEquals("system", messages.first()["role"].asStringOrNull())
        assertTrue(messages.size < 80)
        assertTrue(body.length < 700000)
        assertFalse(body.contains("[Earlier messages were trimmed"))
        assertFalse(
            messages.any {
                it["role"].asStringOrNull() == "user" &&
                    it["content"].asStringOrNull() == "first request"
            },
        )
        assertFalse(body.contains(huge))
        assertTrue(body.contains(kept1))
        assertTrue(body.contains(kept2))
        assertEquals("user", messages.last()["role"].asStringOrNull())
        assertEquals(compact(history.last().toWire()), compact(messages.last()))
        expectOrderedSliceOf(request.messages.drop(1), history)
    }

    @Test
    fun imagePruningDropsTheOldestImageMessagesWhole() = runBlocking {
        server.queue.add(ScriptedTurn(text = "ok"))
        fun image(id: String, label: String, base64: String): ChatMessage = ChatMessage(
            id = id,
            role = Role.USER,
            text = label,
            images = listOf(Attachment(base64 = base64)),
        )

        val history = listOf(
            userMsg("first request"),
            image("img-old-1", "old image 1", "A".repeat(720000)),
            image("img-old-2", "old image 2", "D".repeat(200)),
            image("img-new-1", "new image 1", "E".repeat(200)),
            image("img-new-2", "new image 2", "F".repeat(200)),
        )
        val appended = mutableListOf<ChatMessage>()
        runAgent(history, settings(), appended)

        assertEquals(1, server.requests.size)
        val request = server.requests.single()
        val messages = messagesOf(request)
        val body = request.rawBody

        assertEquals(4, messages.size)
        assertTrue(body.length < 400000)
        assertFalse(body.contains("old image 1"))
        assertFalse(body.contains("old image 2"))
        assertFalse(body.contains("A".repeat(720000)))
        assertFalse(body.contains("older image dropped"))
        assertTrue(
            messages.any {
                it["role"].asStringOrNull() == "user" &&
                    it["content"].asStringOrNull() == "first request"
            },
        )
        assertTrue(body.contains("new image 1"))
        assertTrue(body.contains("new image 2"))
        expectOrderedSliceOf(request.messages.drop(1), history)
    }

    @Test
    fun theHardBudgetStillKeepsTheLatestUserTurn() = runBlocking {
        server.queue.add(ScriptedTurn(text = "ok"))
        val hugeA = "X".repeat(380000)
        val hugeB = "Y".repeat(380000)
        val history = mutableListOf<ChatMessage>()
        history.add(userMsg("first request"))
        for (i in 0 until 100) {
            history.add(userMsg("filler question $i"))
            history.add(ChatMessage(id = "fa-$i", role = Role.ASSISTANT, text = "filler answer $i"))
        }
        history.add(imageMsg("img-a", hugeA))
        history.add(imageMsg("img-b", hugeB))
        val appended = mutableListOf<ChatMessage>()
        runAgent(history, settings(), appended)

        assertEquals(1, server.requests.size)
        val request = server.requests.single()
        val messages = messagesOf(request)
        val body = request.rawBody

        assertEquals(2, messages.size)
        assertTrue(body.length < 400000)
        assertEquals("system", messages.first()["role"].asStringOrNull())
        assertEquals("user", messages.last()["role"].asStringOrNull())
        assertFalse(body.contains(hugeA))
        assertTrue(body.contains(hugeB))
        assertFalse(body.contains("first request"))
        assertEquals(compact(history.last().toWire()), compact(messages.last()))
        expectOrderedSliceOf(request.messages.drop(1), history)
    }

    // ---- queue injection -----------------------------------------------------

    @Test
    fun theQueuedMessageRidesAfterTheToolResults() = runBlocking {
        server.queue.addAll(
            listOf(
                ScriptedTurn(toolCalls = listOf(call("c1", "wait", "{\"seconds\":0.2}"))),
                ScriptedTurn(text = "noted"),
            ),
        )
        var taken = false
        val appended = mutableListOf<ChatMessage>()
        runAgent(
            listOf(userMsg("do the thing")),
            settings(),
            appended,
            takeQueued = {
                if (taken) {
                    null
                } else {
                    taken = true
                    userMsg("queued note")
                }
            },
        )

        assertEquals(2, server.requests.size)
        val messages = messagesOf(server.requests[1])
        val toolIndex = messages.indexOfFirst {
            it["role"].asStringOrNull() == "tool" &&
                it["tool_call_id"].asStringOrNull() == "c1"
        }
        assertTrue(toolIndex > 0)
        assertEquals("user", messages[toolIndex + 1]["role"].asStringOrNull())
        assertEquals("queued note", messages[toolIndex + 1]["content"].asStringOrNull())
        assertEquals(messages.size - 1, toolIndex + 1)
    }

    // ---- confirm gate --------------------------------------------------------

    @Test
    fun aDeclinedRunCommandNeverReachesTheBridge() = runBlocking {
        server.queue.addAll(
            listOf(
                ScriptedTurn(
                    toolCalls = listOf(
                        call("c1", "run_command", "{\"command\":\"rm -rf /data\",\"title\":\"Wipe data\"}"),
                    ),
                ),
                ScriptedTurn(text = "understood"),
            ),
        )
        val asked = mutableListOf<String>()
        val appended = mutableListOf<ChatMessage>()
        runAgent(
            listOf(userMsg("clean up")),
            settings(),
            appended,
            confirm = { title, body ->
                asked.add("$title | $body")
                false
            },
        )

        assertEquals(2, server.requests.size)
        val row = appended.first { it.role == Role.TOOL && it.toolCallId == "c1" }
        assertEquals("Cancelled by the user.", row.text)
        assertTrue(asked.isNotEmpty())
        assertFalse(ranCommands.contains("rm -rf /data"))
        assertEquals(
            "understood",
            appended.filter { it.role == Role.ASSISTANT }.last().text,
        )
    }

    // ---- screen-control session ----------------------------------------------

    @Test
    fun uiToolsRefuseBeforeStartScreenControl() = runBlocking {
        server.queue.addAll(
            listOf(
                ScriptedTurn(toolCalls = listOf(call("c1", "ui_hash", "{}"))),
                ScriptedTurn(text = "blocked"),
            ),
        )
        val appended = mutableListOf<ChatMessage>()
        runAgent(listOf(userMsg("check the screen")), settings(), appended)

        val row = appended.first { it.role == Role.TOOL && it.toolCallId == "c1" }
        assertTrue(row.text.contains("start_screen_control"))
        assertFalse(calls.contains("ui_hash"))
    }

    @Test
    fun openAppRunsWithoutStartScreenControl() = runBlocking {
        server.queue.addAll(
            listOf(
                ScriptedTurn(toolCalls = listOf(call("c1", "open_app", "{\"query\": \"WhatsApp\"}"))),
                ScriptedTurn(text = "opened"),
            ),
        )
        val appended = mutableListOf<ChatMessage>()
        runAgent(listOf(userMsg("open WhatsApp")), settings(), appended)

        val row = appended.first { it.role == Role.TOOL && it.toolCallId == "c1" }
        assertFalse(row.isError)
        assertTrue(row.text.contains("com.whatsapp"))
        assertTrue(calls.contains("open_app"))
        assertFalse(calls.contains("start_screen_control"))
    }

    @Test
    fun afterStartScreenControlTheSameToolRuns() = runBlocking {
        server.queue.addAll(
            listOf(
                ScriptedTurn(toolCalls = listOf(call("c0", "start_screen_control", "{}"))),
                ScriptedTurn(toolCalls = listOf(call("c1", "ui_hash", "{}"))),
                ScriptedTurn(text = "done"),
            ),
        )
        val appended = mutableListOf<ChatMessage>()
        runAgent(listOf(userMsg("check the screen")), settings(), appended)

        assertEquals(1, calls.count { it == "ui_hash" })
        assertTrue(calls.contains("start_screen_control"))
    }

    @Test
    fun stopScreenControlEndsTheSessionForLaterCalls() = runBlocking {
        server.queue.addAll(
            listOf(
                ScriptedTurn(toolCalls = listOf(call("c0", "start_screen_control", "{}"))),
                ScriptedTurn(toolCalls = listOf(call("c1", "stop_screen_control", "{}"))),
                ScriptedTurn(toolCalls = listOf(call("c2", "ui_hash", "{}"))),
                ScriptedTurn(text = "done"),
            ),
        )
        val appended = mutableListOf<ChatMessage>()
        runAgent(listOf(userMsg("check the screen")), settings(), appended)

        val row = appended.first { it.role == Role.TOOL && it.toolCallId == "c2" }
        assertTrue(row.text.contains("start_screen_control"))
        assertFalse(calls.contains("ui_hash"))
        assertTrue(calls.contains("stop_screen_control"))
    }

    // ---- narration nudge -----------------------------------------------------

    @Test
    fun intentNarrationWithoutACallNudgesBackIntoAction() = runBlocking {
        server.queue.addAll(
            listOf(
                ScriptedTurn(text = "I'll tap the save button now."),
                ScriptedTurn(toolCalls = listOf(call("c1", "wait", "{\"seconds\":0}"))),
                ScriptedTurn(text = "Done."),
            ),
        )
        val appended = mutableListOf<ChatMessage>()
        runAgent(listOf(userMsg("tap save")), settings(), appended)

        assertEquals(3, server.requests.size)
        val second = messagesOf(server.requests[1])
        assertTrue(
            second.any {
                it["role"].asStringOrNull() == "user" &&
                    contentOf(it).contains("no tool call")
            },
        )
        assertEquals(
            "Done.",
            appended.filter { it.role == Role.ASSISTANT }.last().text,
        )
    }

    @Test
    fun progressResetsTheNudgeBudgetAcrossALongDrive() = runBlocking {
        server.queue.addAll(
            (0 until 3).flatMap { i ->
                listOf(
                    ScriptedTurn(text = "I'll check the next screen."),
                    ScriptedTurn(toolCalls = listOf(call("w$i", "wait", "{\"seconds\":0}"))),
                )
            } + ScriptedTurn(text = "Done."),
        )
        val appended = mutableListOf<ChatMessage>()
        runAgent(listOf(userMsg("drive a while")), settings(), appended)

        assertEquals(7, server.requests.size)
    }

    @Test
    fun consecutiveNarrationOnlyTurnsStillTerminateTheRun() = runBlocking {
        server.queue.addAll(
            listOf(
                ScriptedTurn(text = "I'll tap it."),
                ScriptedTurn(text = "I'll tap it now."),
                ScriptedTurn(text = "Tapping it."),
                ScriptedTurn(text = "Tapping it for real."),
            ),
        )
        val appended = mutableListOf<ChatMessage>()
        runAgent(listOf(userMsg("tap it")), settings(), appended)

        assertEquals(3, server.requests.size)
    }

    @Test
    fun threeSnapshotTurnsTriggerTheBatchingHint() = runBlocking {
        server.queue.addAll(
            (0 until 3).map { i ->
                ScriptedTurn(toolCalls = listOf(call("s$i", "ui_snapshot", "{}")))
            } + ScriptedTurn(text = "Done."),
        )
        val appended = mutableListOf<ChatMessage>()
        runAgent(listOf(userMsg("look around")), settings(), appended)

        assertEquals(4, server.requests.size)
        val fourth = messagesOf(server.requests[3])
        assertTrue(
            fourth.any {
                it["role"].asStringOrNull() == "user" &&
                    contentOf(it).contains("drive_screen_control")
            },
        )
    }

    // ---- macro recording -----------------------------------------------------

    @Test
    fun aRefusedStepIsNeverRecordedIntoAMacro() = runBlocking {
        server.queue.addAll(
            listOf(
                ScriptedTurn(
                    toolCalls = listOf(
                        call("c1", "run_command", "{\"command\":\"echo hi\",\"title\":\"Echo test\"}"),
                    ),
                ),
                ScriptedTurn(toolCalls = listOf(call("c2", "save_macro", "{\"name\":\"nope\"}"))),
                ScriptedTurn(text = "done"),
            ),
        )
        val appended = mutableListOf<ChatMessage>()
        runAgent(
            listOf(userMsg("echo then save it as a macro")),
            settings(),
            appended,
            confirm = { _, _ -> false },
        )

        val row = appended.first { it.role == Role.TOOL && it.toolCallId == "c2" }
        assertTrue(row.text.contains("Nothing recorded"))
    }

    // ---- drive_screen_control loop gate --------------------------------------

    @Test
    fun driveRefusesBeforeASessionIsStarted() = runBlocking {
        server.queue.addAll(
            listOf(
                ScriptedTurn(
                    toolCalls = listOf(
                        call("c1", "drive_screen_control", "{\"steps\":\"[{\\\"op\\\":\\\"sleep\\\",\\\"ms\\\":1}]\"}"),
                    ),
                ),
                ScriptedTurn(text = "blocked"),
            ),
        )
        val appended = mutableListOf<ChatMessage>()
        runAgent(listOf(userMsg("drive somewhere")), settings(), appended)

        val row = appended.first { it.role == Role.TOOL && it.toolCallId == "c1" }
        assertTrue(row.text.contains("start_screen_control"))
        assertFalse(calls.contains("drive_screen_control"))
    }

    // ---- extras: repairWire (core_test) + MCP activation ---------------------

    @Test
    fun repairWireFillsInMissingToolResults() {
        val wire = mutableListOf(
            jsonObject("{\"role\":\"user\",\"content\":\"hi\"}"),
            jsonObject(
                "{\"role\":\"assistant\",\"content\":null,\"tool_calls\":[" +
                    "{\"id\":\"a\",\"type\":\"function\",\"function\":{\"name\":\"list_dir\",\"arguments\":\"{}\"}}," +
                    "{\"id\":\"b\",\"type\":\"function\",\"function\":{\"name\":\"tap\",\"arguments\":\"{}\"}}]}",
            ),
            jsonObject("{\"role\":\"tool\",\"tool_call_id\":\"a\",\"content\":\"ok\"}"),
        )
        Agent.repairWire(wire)
        val toolIds = wire
            .filter { it["role"].asStringOrNull() == "tool" }
            .map { it["tool_call_id"].asStringOrNull() }
        assertEquals(listOf("a", "b"), toolIds)
        assertEquals(4, wire.size)
    }

    private class FakeMcpSource : McpToolSource {
        val calls = mutableListOf<String>()
        private val server = McpServerConfig(
            id = "srv-1",
            name = "Mail",
            endpoint = "https://mail.example/mcp",
            tools = listOf(
                McpToolSchema(
                    name = "search",
                    description = "Search mail",
                    inputSchema = schemaObj(emptyMap()),
                    readOnly = true,
                ),
            ),
        )

        override suspend fun loadServers(): List<McpServerConfig> = listOf(server)

        override fun catalog(servers: List<McpServerConfig>): List<McpCatalogEntry> =
            servers.flatMap { s ->
                s.tools.map { schema ->
                    McpCatalogEntry(s, schema, "mcp_${s.name.lowercase()}_${schema.name}")
                }
            }

        override fun toolDefs(servers: List<McpServerConfig>, only: Set<String>?): List<ToolDef> =
            catalog(servers)
                .filter { only == null || it.wire in only }
                .map { entry ->
                    ToolDef(
                        name = entry.wire,
                        description = entry.schema.description,
                        parameters = schemaObj(emptyMap()),
                        destructive = !entry.schema.readOnly,
                    ) { args, ctx ->
                        ToolResult.ok(callTool(entry.server, entry.schema.name, args, ctx))
                    }
                }

        override suspend fun callTool(
            server: McpServerConfig,
            tool: String,
            args: JsonObject,
            ctx: ToolContext,
        ): String {
            calls.add("${server.name}/$tool")
            return "mail results"
        }
    }

    @Test
    fun mcpToolsEnterOnlyAfterUseMcpActivationAndDispatchThroughTheSource() = runBlocking {
        val source = FakeMcpSource()
        val useMcp = ToolDef(
            name = "use_mcp",
            description = "fake use_mcp",
            parameters = schemaObj(mapOf("query" to schemaStr("query")), required = listOf("query")),
            run = { _, ctx ->
                // The real Phase 5 use_mcp discovers via McpToolSource.catalog
                // and activates the chosen wire names.
                ctx.activatedMcp.add("mcp_mail_search")
                ToolResult.ok("Activated mcp_mail_search")
            },
        )
        server.queue.addAll(
            listOf(
                ScriptedTurn(toolCalls = listOf(call("c1", "use_mcp", "{\"query\":\"search mail\"}"))),
                ScriptedTurn(
                    toolCalls = listOf(
                        call("c2", "mcp_mail_search", "{\"q\":\"invoice\"}"),
                    ),
                ),
                ScriptedTurn(text = "found it"),
            ),
        )
        val appended = mutableListOf<ChatMessage>()
        runAgent(
            listOf(userMsg("find my invoice")),
            settings(),
            appended,
            extraTools = listOf(useMcp),
            mcp = source,
        )

        assertEquals(3, server.requests.size)
        assertFalse(toolNamesOf(server.requests[0]).contains("mcp_mail_search"))
        assertTrue(toolNamesOf(server.requests[1]).contains("mcp_mail_search"))
        assertEquals(listOf("Mail/search"), source.calls)
        val row = appended.first { it.role == Role.TOOL && it.toolCallId == "c2" }
        assertEquals("mail results", row.text)
        assertEquals(
            "found it",
            appended.filter { it.role == Role.ASSISTANT }.last().text,
        )
        assertTrue(systemContents(server.requests[0]).isNotEmpty())
        assertTrue(userContents(server.requests[0]).contains("find my invoice"))
    }
}
