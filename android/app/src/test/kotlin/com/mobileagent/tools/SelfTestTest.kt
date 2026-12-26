// Kotlin - tools/SelfTestTest.kt - connected self_test tool (tools.dart 3066-3235)
//
// Ports the three agent_loop_test.dart self_test cases (deferred in Phase 4b)
// with stub screen/web/device tools so the Group 1 self_test harness can run
// before Groups 2-3 land.
package com.mobileagent.tools

import com.mobileagent.model.Settings
import com.mobileagent.storage.MacroStore
import com.mobileagent.storage.MemoryStore
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SelfTestTest {

    private lateinit var tempRoot: File
    private lateinit var root: String
    private lateinit var platform: FakeToolPlatform
    private lateinit var memory: MemoryStore
    private lateinit var macros: MacroStore
    private var driveCalled = false
    private var webEvalCalls = 0

    @Before
    fun setUp() {
        tempRoot = Files.createTempDirectory("self_test_tool").toFile()
        root = tempRoot.absolutePath.replace('\\', '/')
        platform = FakeToolPlatform()
        memory = MemoryStore(tempRoot)
        macros = MacroStore(tempRoot)
        driveCalled = false
        webEvalCalls = 0
    }

    @After
    fun tearDown() {
        tempRoot.deleteRecursively()
    }

    private fun okTool(name: String, content: String, onRun: () -> Unit = {}): ToolDef = ToolDef(
        name = name,
        description = "stub $name",
        parameters = schemaObj(emptyMap()),
        run = { _, _ ->
            onRun()
            ToolResult.ok(content)
        },
    )

    private fun stubTools(): Map<String, ToolDef> {
        val base = buildTools().associateBy { it.name }
        val extra = listOf(
            okTool("ui_hash", "hash-value"),
            okTool("screen_ui", "tree"),
            okTool("ui_find", "[]"),
            okTool("ui_do", "1 step(s) · 9ms\ntrace"),
            okTool("drive_screen_control", "drive completed") { driveCalled = true },
            okTool("web_open", "opened"),
            okTool("web_eval", "1") { webEvalCalls++ },
            okTool("device_info", "android device"),
        ).associateBy { it.name }
        return base + extra
    }

    private fun selfCtx(started: Boolean = false): ToolContext {
        val tools = stubTools()
        lateinit var ctx: ToolContext
        ctx = testCtx(
            storageRoot = root,
            settings = Settings(),
            platform = platform,
            memory = memory,
            macros = macros,
            runner = { name, args ->
                val t = tools[name]
                when {
                    t == null -> ToolResult.error("Unknown tool: $name")
                    name in screenToolNames &&
                        name != "start_screen_control" &&
                        !ctx.screenSession ->
                        ToolResult.error(
                            "Screen control is not started. Call start_screen_control first.",
                        )
                    else -> t.run(args, ctx)
                }
            },
        )
        ctx.screenSession = started
        return ctx
    }

    private suspend fun runSelf(ctx: ToolContext, args: JsonObject = JsonObject(emptyMap())): ToolResult =
        tool("self_test").run(args, ctx)

    @Test
    fun startsASessionForItsScreenChecksAndRestoresState() = runBlocking {
        val ctx = selfCtx()
        val result = runSelf(ctx)
        assertTrue(result.content.contains("ok    session: gate refuses before start"))
        assertTrue(result.content.contains("paths: confinement"))
        assertTrue(result.content.contains("mcp: configured servers"))
        assertTrue(result.content.contains("ok    shell: termux echo"))
        assertTrue(result.content.contains("ok    web: read links"))
        assertFalse(result.content.contains("FAIL"))
        assertFalse(ctx.screenSession)
        assertEquals(1, platform.calls.count { it.method == "startControlSession" })
        assertEquals(1, platform.stopSessionCalls)
    }

    @Test
    fun driveBatchCheckPassesInsideTheSelfTestSession() = runBlocking {
        val ctx = selfCtx()
        val result = runSelf(ctx)
        assertTrue(result.content.contains("ok    drive: batch steps"))
        assertTrue(driveCalled)
        assertTrue(webEvalCalls >= 2)
    }

    @Test
    fun alreadyStartedSessionSkipsTheGateProbe() = runBlocking {
        val ctx = selfCtx(started = true)
        val result = runSelf(ctx)
        assertFalse(result.content.contains("gate refuses"))
        assertTrue(ctx.screenSession)
        assertEquals(0, platform.calls.count { it.method == "startControlSession" })
        assertEquals(0, platform.stopSessionCalls)
    }

    @Test
    fun selfTestWithoutRunnerReportsAnError() = runBlocking {
        val result = runSelf(testCtx(storageRoot = root, settings = Settings()))
        assertTrue(result.isError)
        assertEquals("Self test needs the tool runner.", result.content)
    }

    @Test
    fun selfTestReportsFailuresWhenChecksBreak() = runBlocking {
        platform.runResult = mapOf("ok" to false, "error" to "termux missing")
        val ctx = selfCtx()
        val result = runSelf(ctx)
        assertTrue(result.isError)
        assertTrue(result.content.contains("FAIL  shell: termux echo — termux missing"))
    }
}
