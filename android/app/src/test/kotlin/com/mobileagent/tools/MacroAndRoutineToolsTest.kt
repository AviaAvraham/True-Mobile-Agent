// Kotlin - tools/MacroAndRoutineToolsTest.kt - Phase 5a port of tools_test.dart
// macros/routines groups + deferred safety_test.dart add_routine write guard
package com.mobileagent.tools

import com.mobileagent.model.MacroStep
import com.mobileagent.model.Settings
import com.mobileagent.storage.MacroStore
import com.mobileagent.storage.RoutineStore
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class MacroAndRoutineToolsTest {

    private lateinit var tempRoot: File
    private lateinit var root: String
    private lateinit var macros: MacroStore
    private lateinit var routines: RoutineStore
    private lateinit var platform: FakeToolPlatform
    private val recorded = mutableListOf<MacroStep>()

    @Before
    fun setUp() {
        tempRoot = Files.createTempDirectory("macro_routine_tools_test").toFile()
        root = tempRoot.absolutePath.replace('\\', '/')
        macros = MacroStore(tempRoot)
        routines = RoutineStore(tempRoot)
        platform = FakeToolPlatform()
        recorded.clear()
    }

    @After
    fun tearDown() {
        tempRoot.deleteRecursively()
    }

    private fun ctx(
        settings: Settings = Settings(),
        runner: (suspend (String, JsonObject) -> ToolResult)? = null,
        steps: (() -> List<MacroStep>)? = null,
    ): ToolContext = testCtx(
        storageRoot = root,
        settings = settings,
        platform = platform,
        macros = macros,
        routines = routines,
        runner = runner,
        recordedSteps = steps ?: { recorded.toList() },
    )

    private suspend fun run(
        name: String,
        args: JsonObject,
        settings: Settings = Settings(),
        runner: (suspend (String, JsonObject) -> ToolResult)? = null,
        ctxOverride: ToolContext? = null,
    ): ToolResult = tool(name).run(
        args,
        ctxOverride ?: ctx(settings = settings, runner = runner),
    )

    // ---- macros (tools_test.dart group 'macros') ----------------------------

    @Test
    fun saveMacroRefusesWhenNothingWasRecorded() = runBlocking {
        val result = run("save_macro", argsOf("name" to "saver"))
        assertTrue(result.isError)
        assertTrue(result.content.contains("Nothing recorded yet"))
    }

    @Test
    fun saveMacroRequiresAName() = runBlocking {
        recorded.add(MacroStep("list_dir", JsonObject(emptyMap())))
        val result = run("save_macro", argsOf("name" to "   "))
        assertTrue(result.isError)
        assertTrue(result.content.contains("name is required"))
    }

    @Test
    fun aMacroCannotCallAMacroNestedSaveRunStepsAreFiltered() = runBlocking {
        recorded.addAll(
            listOf(
                MacroStep("list_dir", argsOf("path" to "~")),
                MacroStep("save_macro", argsOf("name" to "inner")),
                MacroStep("run_macro", argsOf("name" to "inner")),
                MacroStep("mcp_mail_search", argsOf("q" to "x")),
            ),
        )
        val result = run("save_macro", argsOf("name" to "dolist"))
        assertFalse(result.isError)
        assertTrue(result.content.contains("Saved \"dolist\" with 1 step"))
        val macro = macros.find("dolist")
        assertNotNull(macro)
        assertEquals(1, macro!!.steps.size)
        assertEquals("list_dir", macro.steps.single().tool)
    }

    @Test
    fun savingUnderAnExistingNameReplacesIt() = runBlocking {
        recorded.add(MacroStep("list_dir", argsOf("path" to "~")))
        run("save_macro", argsOf("name" to "same"))
        recorded.clear()
        recorded.add(MacroStep("stat_path", argsOf("path" to "~")))
        run("save_macro", argsOf("name" to "same"))
        val list = macros.list()
        assertEquals(1, list.size)
        assertEquals("stat_path", list.single().steps.single().tool)
    }

    @Test
    fun runMacroReplaysEveryStepThroughTheRunner() = runBlocking {
        macros.save(
            "replay",
            listOf(
                MacroStep("tool_a", argsOf("x" to 1)),
                MacroStep("tool_b", JsonObject(emptyMap())),
            ),
        )
        val calls = mutableListOf<String>()
        val result = run(
            "run_macro",
            argsOf("name" to "replay"),
            runner = { tool, _ ->
                calls.add(tool)
                ToolResult.ok("did $tool")
            },
        )
        assertFalse(result.isError)
        assertEquals(listOf("tool_a", "tool_b"), calls)
        assertTrue(result.content.contains("\"replay\" (2 steps)"))
        assertTrue(result.content.contains("tool_a: did tool_a"))
        assertTrue(result.content.contains("tool_b: did tool_b"))
    }

    @Test
    fun runMacroStopsAtTheFirstFailingStep() = runBlocking {
        macros.save(
            "breaks",
            listOf(MacroStep("tool_a", JsonObject(emptyMap())), MacroStep("tool_b", JsonObject(emptyMap()))),
        )
        val result = run(
            "run_macro",
            argsOf("name" to "breaks"),
            runner = { tool, _ ->
                if (tool == "tool_a") ToolResult.ok("fine") else ToolResult.error("blew up")
            },
        )
        assertTrue(result.isError)
        assertTrue(result.content.contains("tool_a: fine"))
        assertTrue(result.content.contains("stopped at tool_b"))
    }

    @Test
    fun runMacroReportsAMissingMacroEmptyMacroAndNoRunner() = runBlocking {
        val missing = run(
            "run_macro",
            argsOf("name" to "ghost"),
            runner = { _, _ -> ToolResult.ok("") },
        )
        assertTrue(missing.isError)
        assertTrue(missing.content.contains("No macro named \"ghost\""))

        macros.save("empty", emptyList())
        val empty = run(
            "run_macro",
            argsOf("name" to "empty"),
            runner = { _, _ -> ToolResult.ok("") },
        )
        assertTrue(empty.isError)
        assertTrue(empty.content.contains("\"empty\" has no steps."))

        macros.save("steps", listOf(MacroStep("a", JsonObject(emptyMap()))))
        val noRunner = tool("run_macro").run(
            argsOf("name" to "steps"),
            ctx(runner = null),
        )
        assertTrue(noRunner.content.contains("Macro runner is not available"))
    }

    @Test
    fun listMacrosAndDeleteMacroKeepTheStoreSane() = runBlocking {
        macros.save(
            "one",
            listOf(MacroStep("a", JsonObject(emptyMap())), MacroStep("b", JsonObject(emptyMap()))),
        )
        macros.save("two", listOf(MacroStep("c", JsonObject(emptyMap()))))

        val list = run("list_macros", argsOf())
        assertTrue(list.content.contains("one — 2 steps"))
        assertTrue(list.content.contains("two — 1 steps"))

        val deleted = run("delete_macro", argsOf("name" to "one"))
        assertTrue(deleted.content.contains("Deleted \"one\""))
        assertEquals(listOf("two"), macros.list().map { it.name })

        val gone = run("delete_macro", argsOf("name" to "ghost"))
        assertTrue(gone.content.contains("No macro named \"ghost\""))
    }

    // ---- routines (tools_test.dart group 'routines') -----------------------

    @Test
    fun addRoutineValidatesTimeAndPrompt() = runBlocking {
        assertTrue(
            run("add_routine", argsOf("name" to "x", "time" to "25:00", "prompt" to "p"))
                .content.contains("time must be HH:MM"),
        )
        assertTrue(
            run("add_routine", argsOf("name" to "x", "time" to "noon", "prompt" to "p"))
                .content.contains("time must be HH:MM"),
        )
        assertTrue(
            run("add_routine", argsOf("name" to "x", "time" to "7:30", "prompt" to "   "))
                .isError,
        )
        assertTrue(platform.calls.none { it.method == "scheduleRoutine" })
    }

    @Test
    fun addRoutineSchedulesOnTheBridgeAndStoresTheRoutine() = runBlocking {
        val result = run(
            "add_routine",
            argsOf("name" to "morning", "time" to "07:30", "prompt" to "summarise"),
        )
        assertFalse(result.isError)
        assertTrue(result.content.contains("Scheduled \"morning\""))
        val sent = platform.calls.single { it.method == "scheduleRoutine" }
        assertEquals(7, sent.args["hour"])
        assertEquals(30, sent.args["minute"])
        assertEquals(true, sent.args["daily"])
        assertEquals("summarise", sent.args["prompt"])
        val saved = routines.find("morning")
        assertNotNull(saved)
        assertEquals(7, saved!!.hour)
        assertEquals(30, saved.minute)

        val list = run("list_routines", argsOf())
        assertTrue(list.content.contains("morning — 07:30 daily: summarise"))
    }

    @Test
    fun aNonDailyRoutineIsStoredAsOneShot() = runBlocking {
        run(
            "add_routine",
            argsOf("name" to "once", "time" to "22:00", "prompt" to "backup", "daily" to false),
        )
        val saved = routines.find("once")
        assertNotNull(saved)
        assertFalse(saved!!.daily)
        assertTrue(run("list_routines", argsOf()).content.contains("22:00"))
    }

    @Test
    fun redefiningARoutineReplacesItAndCancelsTheOldAlarm() = runBlocking {
        run("add_routine", argsOf("name" to "morning", "time" to "07:30", "prompt" to "a"))
        run("add_routine", argsOf("name" to "morning", "time" to "09:15", "prompt" to "b"))
        val all = routines.list()
        assertEquals(1, all.size)
        assertEquals(15, all.single().minute)
        assertEquals(1, platform.calls.count { it.method == "cancelRoutine" })
    }

    @Test
    fun removeRoutineDeletesByNameAndReportsUnknownNames() = runBlocking {
        run("add_routine", argsOf("name" to "tea", "time" to "17:00", "prompt" to "remind"))
        val removed = run("remove_routine", argsOf("name" to "tea"))
        assertTrue(removed.content.contains("Removed \"tea\""))
        assertTrue(routines.list().isEmpty())
        assertEquals(1, platform.calls.count { it.method == "cancelRoutine" })

        val again = run("remove_routine", argsOf("name" to "tea"))
        assertTrue(again.content.contains("No routine named \"tea\""))
    }

    @Test
    fun addRoutineReportsARefusedScheduleAndStoresNothing() = runBlocking {
        platform.scheduleResult = false
        val result = run(
            "add_routine",
            argsOf("name" to "x", "time" to "07:30", "prompt" to "p"),
        )
        assertTrue(result.isError)
        assertTrue(result.content.contains("refused to schedule"))
        assertTrue(routines.list().isEmpty())
    }

    @Test
    fun listRoutinesIsEmptyBeforeAnythingIsScheduled() = runBlocking {
        val result = run("list_routines", argsOf())
        assertTrue(result.content.contains("No routines scheduled."))
    }

    // ---- deferred safety_test.dart add_routine write guard ------------------

    @Test
    fun addRoutineIsBlockedWhenWritesAreOff() = runBlocking {
        val result = run(
            "add_routine",
            argsOf("name" to "morning", "time" to "07:00", "prompt" to "brief me"),
            settings = testSettings(allowWrites = false),
        )
        assertTrue(result.isError)
        assertTrue(result.content.contains("Writes are disabled"))
    }
}
