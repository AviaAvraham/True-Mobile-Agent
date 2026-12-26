// Kotlin - tools/MinimalToolsTest.kt - Phase 4b vertical-slice tools
package com.mobileagent.tools

import com.mobileagent.model.PermissionMode
import com.mobileagent.model.Settings
import com.mobileagent.model.asArrayOrNull
import com.mobileagent.model.asObjectOrNull
import com.mobileagent.model.asStringOrNull
import com.mobileagent.storage.MemoryStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class MinimalToolsTest {

    private lateinit var tempRoot: File
    private lateinit var memory: MemoryStore

    @Before
    fun setUp() {
        tempRoot = Files.createTempDirectory("minimal_tools_test").toFile()
        memory = MemoryStore(tempRoot)
    }

    @org.junit.After
    fun tearDown() {
        tempRoot.deleteRecursively()
    }

    private fun tool(name: String): ToolDef =
        minimalTools(memory).first { it.name == name }

    private fun ctx(
        confirm: suspend (String, String) -> Boolean = { _, _ -> true },
        mode: PermissionMode = PermissionMode.MANUAL,
    ): ToolContext = ToolContext(
        settings = Settings(
            baseUrl = "https://example.invalid/v1",
            apiKey = "test",
            permissionMode = mode,
        ),
        confirm = confirm,
        storageRoot = tempRoot.absolutePath,
        memory = memory,
    )

    @Test
    fun waitClampsSecondsAndFormatsOneDecimal() = runBlocking {
        val result = tool("wait").run(buildJsonObject { put("seconds", 0) }, ctx())
        assertFalse(result.isError)
        assertEquals("Waited 0.2s", result.content)

        val missing = tool("wait").run(JsonObject(emptyMap()), ctx())
        // Default 1 s would make the test slow; assert the schema instead and
        // only run the fast clamp here.
        assertEquals("Waited 1.0s", missing.content)
    }

    @Test
    fun waitIsCancellable() = runBlocking {
        val started = CompletableDeferred<Unit>()
        var completed = false
        val job = launch {
            started.complete(Unit)
            tool("wait").run(buildJsonObject { put("seconds", 10) }, ctx())
            completed = true
        }
        started.await()
        delay(30)
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        assertFalse(completed)
    }

    @Test
    fun rememberAsksThenAppendsToMemory() = runBlocking {
        val asked = mutableListOf<String>()
        val result = tool("remember").run(
            buildJsonObject { put("note", "Prefers dark mode") },
            ctx(confirm = { title, body -> asked.add("$title|$body"); true }),
        )
        assertFalse(result.isError)
        assertTrue(result.content.startsWith("Remembered for later: - "))
        assertTrue(result.content.contains("Prefers dark mode"))
        assertEquals(listOf("Remember this?|Prefers dark mode"), asked)
        assertTrue(memory.read().contains("Prefers dark mode"))
    }

    @Test
    fun rememberDeclinedLeavesMemoryUntouched() = runBlocking {
        val result = tool("remember").run(
            buildJsonObject { put("note", "Secret fact") },
            ctx(confirm = { _, _ -> false }),
        )
        assertEquals("Cancelled by the user.", result.content)
        assertFalse(result.isError)
        assertEquals("", memory.read())
    }

    @Test
    fun rememberValidatesTheNoteLength() = runBlocking {
        val empty = tool("remember").run(buildJsonObject { put("note", "   ") }, ctx())
        assertTrue(empty.isError)
        assertEquals("note is required", empty.content)

        val huge = tool("remember").run(
            buildJsonObject { put("note", "x".repeat(401)) },
            ctx(),
        )
        assertTrue(huge.isError)
        assertEquals("Keep it under 400 characters.", huge.content)
    }

    @Test
    fun forgetAsksAndRemovesMatchingLines() = runBlocking {
        memory.append("Likes green tea")
        memory.append("Uses Termux")
        assertTrue(tool("forget").destructive)

        val declined = tool("forget").run(
            buildJsonObject { put("match", "green tea") },
            ctx(confirm = { _, _ -> false }),
        )
        assertEquals("Cancelled by the user.", declined.content)
        assertTrue(memory.read().contains("Likes green tea"))

        val removed = tool("forget").run(
            buildJsonObject { put("match", "green tea") },
            ctx(confirm = { _, _ -> true }),
        )
        assertEquals("Removed 1 line(s).", removed.content)
        assertFalse(memory.read().contains("green tea"))
        assertTrue(memory.read().contains("Uses Termux"))

        val nothing = tool("forget").run(
            buildJsonObject { put("match", "green tea") },
            ctx(confirm = { _, _ -> true }),
        )
        assertEquals("Nothing matched.", nothing.content)

        val empty = tool("forget").run(buildJsonObject { put("match", "") }, ctx())
        assertTrue(empty.isError)
        assertEquals("match is required", empty.content)
    }

    @Test
    fun rememberAndForgetSkipAskingWhenUnrestricted() = runBlocking {
        var asked = 0
        val context = ctx(
            confirm = { _, _ ->
                asked++
                true
            },
            mode = PermissionMode.UNRESTRICTED,
        )
        val remembered = tool("remember").run(
            buildJsonObject { put("note", "Quiet mode") },
            context,
        )
        assertFalse(remembered.isError)
        val forgotten = tool("forget").run(
            buildJsonObject { put("match", "Quiet") },
            context,
        )
        assertEquals("Removed 1 line(s).", forgotten.content)
        assertEquals(0, asked)
    }

    @Test
    fun schemasMatchTheDartCopies() {
        val wait = tool("wait")
        assertEquals("Wait for the UI to settle before the next action.", wait.description)
        val waitParams = wait.parameters
        assertEquals(
            listOf("seconds"),
            waitParams["required"]!!.asArrayOrNull()!!.map { it.asStringOrNull() },
        )
        val waitProps = waitParams["properties"]!!.asObjectOrNull()!!
        assertEquals("number", waitProps["seconds"]!!.asObjectOrNull()!!["type"].asStringOrNull())
        assertEquals(
            "Seconds, max 10",
            waitProps["seconds"]!!.asObjectOrNull()!!["description"].asStringOrNull(),
        )

        val remember = tool("remember")
        assertTrue(remember.description.startsWith("Save one durable fact about the user"))
        assertEquals(
            listOf("note"),
            remember.parameters["required"]!!.asArrayOrNull()!!.map { it.asStringOrNull() },
        )

        val forget = tool("forget")
        assertTrue(forget.destructive)
        assertEquals(
            listOf("match"),
            forget.parameters["required"]!!.asArrayOrNull()!!.map { it.asStringOrNull() },
        )
    }
}
