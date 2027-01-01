// Kotlin - tools/MemoryToolsTest.kt - Phase 5a port of tools_test.dart memory group
package com.mobileagent.tools

import com.mobileagent.model.Settings
import com.mobileagent.storage.MemoryStore
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class MemoryToolsTest {

    private lateinit var tempRoot: File
    private lateinit var root: String
    private lateinit var memory: MemoryStore

    @Before
    fun setUp() {
        tempRoot = Files.createTempDirectory("memory_tools_test").toFile()
        root = tempRoot.absolutePath.replace('\\', '/')
        memory = MemoryStore(tempRoot)
    }

    @After
    fun tearDown() {
        tempRoot.deleteRecursively()
    }

    private fun ctx(): ToolContext = testCtx(
        storageRoot = root,
        settings = Settings(),
        memory = memory,
    )

    private suspend fun run(name: String, args: kotlinx.serialization.json.JsonObject): ToolResult =
        tool(name).run(args, ctx())

    @Test
    fun appendThenReadRoundTrip() {
        val line = memory.append("likes tea")
        assertTrue(line.contains("— likes tea"))
        val stored = memory.read()
        assertTrue(stored.contains("likes tea"))
        // Today's date is part of the stored line (year-agnostic: the test
        // runs long after 2026).
        assertTrue(Regex("""- \d{4}-\d{2}-\d{2} \d{2}:\d{2}""").containsMatchIn(stored))
    }

    @Test
    fun removeDropsOnlyMatchingLinesCaseInsensitively() {
        memory.append("likes tea")
        memory.append("runs at dawn")
        assertEquals(1, memory.remove("TEA"))
        val stored = memory.read()
        assertTrue(stored.contains("dawn"))
        assertFalse(stored.contains("tea"))
        assertEquals(0, memory.remove("ghost"))
    }

    @Test
    fun rememberAndForgetToolsValidateAndRoundTrip() = runBlocking {
        val bad = run("remember", argsOf("note" to "   "))
        assertTrue(bad.isError)
        assertTrue(bad.content.contains("note is required"))

        val long = run("remember", argsOf("note" to "x".repeat(401)))
        assertTrue(long.isError)
        assertTrue(long.content.contains("under 400"))

        val ok = run("remember", argsOf("note" to "prefers dark mode"))
        assertFalse(ok.isError)
        assertTrue(ok.content.contains("Remembered for later"))

        val forgot = run("forget", argsOf("match" to "dark mode"))
        assertTrue(forgot.content.contains("Removed 1 line(s)"))
        assertFalse(memory.read().contains("dark mode"))

        val nothing = run("forget", argsOf("match" to "ghost"))
        assertTrue(nothing.content.contains("Nothing matched"))
    }
}
