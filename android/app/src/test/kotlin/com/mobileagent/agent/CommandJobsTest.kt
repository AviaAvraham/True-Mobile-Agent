// Kotlin - agent/CommandJobsTest.kt - Phase 6 port of test/command_jobs_test.dart
//
// All 32 unit `test(` cases ported 1:1: toolJobId persistence (3), live row
// helpers (4), formatCommandResult (2), run_command detach race (3), AppState
// job lifecycle (10), commandPreviewLines (4), run_command title (3) and
// streamed timeout backgrounding (3). The 7 widget cases stay for Phase 7
// (CommandRowUiTest.kt).
package com.mobileagent.agent

import com.mobileagent.model.ChatMessage
import com.mobileagent.model.PermissionMode
import com.mobileagent.model.Role
import com.mobileagent.model.Settings
import com.mobileagent.model.backgroundOfferAfter
import com.mobileagent.model.backgroundedRowText
import com.mobileagent.model.canMoveToBackground
import com.mobileagent.model.commandPreviewLines
import com.mobileagent.model.commandTitleFromArgs
import com.mobileagent.model.formatElapsed
import com.mobileagent.model.isBackgroundedText
import com.mobileagent.model.isRunningText
import com.mobileagent.model.runningRowText
import com.mobileagent.tools.FakeToolPlatform
import com.mobileagent.tools.ToolContext
import com.mobileagent.tools.ToolResult
import com.mobileagent.tools.argsOf
import com.mobileagent.tools.commandToolResult
import com.mobileagent.tools.formatCommandResult
import com.mobileagent.tools.testCtx
import com.mobileagent.tools.tool
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Duration
import java.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class CommandJobsTest {

    // ---- tool harness ---------------------------------------------------------

    private fun ctx(
        platform: FakeToolPlatform,
        detach: CompletableDeferred<Int?>? = null,
        settings: Settings = Settings(),
        permissionGate: PermissionGate = PermissionGate(
            classifier = ClassifierCall { _, _ ->
                throw IllegalStateException("classifier must not be called in this test")
            },
        ),
    ): ToolContext = testCtx(
        storageRoot = System.getProperty("java.io.tmpdir") ?: "/tmp",
        settings = settings,
        platform = platform,
        permissionGate = permissionGate,
    ).also { it.commandDetach = detach }

    private suspend fun runCommand(
        platform: FakeToolPlatform,
        args: JsonObject,
        detach: CompletableDeferred<Int?>? = null,
        settings: Settings = Settings(),
        permissionGate: PermissionGate = PermissionGate(
            classifier = ClassifierCall { _, _ ->
                throw IllegalStateException("classifier must not be called in this test")
            },
        ),
    ): ToolResult = tool("run_command").run(
        args,
        ctx(platform, detach, settings, permissionGate),
    )

    private fun runCommandArgs(platform: FakeToolPlatform): Map<String, Any?> =
        platform.calls.single { it.method == "runCommand" }.args

    // ---- toolJobId persistence ------------------------------------------------

    @Test
    fun toolJobIdRoundTripsThroughJsonAndBack() {
        val message = ChatMessage(
            id = "r1",
            role = Role.TOOL,
            text = "exit: 0",
            toolJobId = 1042,
        )
        val restored = ChatMessage.fromJsonString(message.toJsonObject().toString())
        assertEquals(1042, restored.toolJobId)
    }

    @Test
    fun toolJobIdStaysNullWhenTheBlobPredatesTheField() {
        val restored = ChatMessage.fromJsonObject(
            buildJsonObject {
                put("id", "r1")
                put("role", "tool")
                put("text", "exit: 0")
            },
        )
        assertNull(restored.toolJobId)
    }

    @Test
    fun toolJobIdCopyWithKeepsItUnlessReplaced() {
        val message = ChatMessage(id = "r1", role = Role.TOOL, toolJobId = 7)
        assertEquals(7, message.copyWith(text = "done").toolJobId)
        assertEquals(9, message.copyWith(toolJobId = 9).toolJobId)
    }

    // ---- live row helpers -----------------------------------------------------

    @Test
    fun isRunningTextMatchesBothMarkersWithOrWithoutATail() {
        assertTrue(isRunningText(runningRowText))
        assertTrue(isRunningText("$runningRowText\nsome output\n"))
        assertTrue(isRunningText(backgroundedRowText))
        assertTrue(isRunningText("$backgroundedRowText\ntail"))
        // Ordinary tool output never counts, even when it mentions running.
        assertFalse(isRunningText("exit: 0\nstdout:\nok"))
        assertFalse(isRunningText("running the app now"))
        assertFalse(isRunningText(""))
    }

    @Test
    fun isBackgroundedTextOnlyMatchesTheBackgroundFlavour() {
        assertTrue(isBackgroundedText("$backgroundedRowText\ntail"))
        assertFalse(isBackgroundedText("$runningRowText\ntail"))
        assertFalse(isBackgroundedText("exit: 0"))
    }

    @Test
    fun formatElapsedRendersSecondsMinutesAndHours() {
        val from = Instant.parse("2026-12-14T10:00:00Z")
        assertEquals("12s", formatElapsed(from, from.plusSeconds(12)))
        assertEquals("1m05s", formatElapsed(from, from.plusSeconds(65)))
        assertEquals("9m59s", formatElapsed(from, from.plusSeconds(599)))
        assertEquals(
            "2h07m",
            formatElapsed(from, from.plus(Duration.ofHours(2).plusMinutes(7))),
        )
        // Never negative, even if clocks skew.
        assertEquals("0s", formatElapsed(from, from.minusSeconds(5)))
    }

    @Test
    fun canMoveToBackgroundAppearsAt10sOnALiveStreamedRow() {
        val base = Instant.parse("2026-12-14T10:00:00Z")
        fun row(
            text: String,
            jobId: Int? = null,
            age: Duration = Duration.ZERO,
        ): ChatMessage = ChatMessage(
            id = "r",
            role = Role.TOOL,
            text = text,
            toolJobId = jobId,
            createdAt = base.minus(age),
        )

        // No native job bound yet: no offer, no matter the age.
        assertFalse(canMoveToBackground(row(runningRowText, age = Duration.ofSeconds(30)), base))
        // Under 10s: not yet.
        assertFalse(canMoveToBackground(row("$runningRowText\ntail", jobId = 1001), base))
        // At 10s, live and streamed: offered.
        assertTrue(
            canMoveToBackground(
                row("$runningRowText\ntail", jobId = 1001, age = backgroundOfferAfter),
                base,
            ),
        )
        // Already moved: never again.
        assertFalse(
            canMoveToBackground(
                row("$backgroundedRowText\ntail", jobId = 1001, age = Duration.ofMinutes(5)),
                base,
            ),
        )
        // A settled row: never.
        assertFalse(
            canMoveToBackground(
                row("exit: 0", jobId = 1001, age = Duration.ofMinutes(5)),
                base,
            ),
        )
    }

    // ---- formatCommandResult --------------------------------------------------

    @Test
    fun formatCommandResultRendersExitErrorStdoutStderrAndTruncation() {
        val text = formatCommandResult(
            mapOf(
                "ok" to false,
                "exit_code" to 2,
                "error" to "boom",
                "stdout" to "half the story",
                "stderr" to "other half",
                "truncated" to true,
            ),
        )
        assertTrue(text.contains("exit: 2"))
        assertTrue(text.contains("error:\nboom"))
        assertTrue(text.contains("stdout:\nhalf the story"))
        assertTrue(text.contains("stderr:\nother half"))
        assertTrue(text.contains("[output truncated by Termux]"))
    }

    @Test
    fun commandToolResultMirrorsTheOkFlagIntoIsError() {
        assertFalse(commandToolResult(mapOf("ok" to true, "exit_code" to 0, "stdout" to "fine")).isError)
        assertTrue(commandToolResult(mapOf("ok" to false, "exit_code" to 1, "stdout" to "")).isError)
    }

    // ---- run_command detach race ---------------------------------------------

    @Test
    fun completingTheSlotReturnsTheBackgroundedAckAtOnce() = runBlocking {
        val platform = FakeToolPlatform()
        val bridge = CompletableDeferred<Map<String, Any?>>()
        val started = CompletableDeferred<Unit>()
        platform.respond = { method, _ ->
            if (method == "runCommand") {
                started.complete(Unit)
                bridge.await()
            } else {
                null
            }
        }
        val detach = CompletableDeferred<Int?>()
        val pending = async {
            runCommand(
                platform,
                argsOf("command" to "sleep 60", "title" to "Long sleep probe"),
                detach = detach,
            )
        }
        withTimeout(5_000) { started.await() }
        detach.complete(1001)
        val result = pending.await()
        assertFalse(result.isError)
        assertTrue(result.content.startsWith("Command moved to background (job 1001)"))
        assertTrue(result.content.contains("do not re-run this command"))
        assertEquals(true, runCommandArgs(platform)["stream"])

        // The bridge is still pending; settling it later changes nothing.
        bridge.complete(mapOf("ok" to true, "exit_code" to 0, "stdout" to "late"))
        Unit
    }

    @Test
    fun bridgeSettlingFirstCompletesTheSlotWithNull() = runBlocking {
        val platform = FakeToolPlatform()
        platform.respond = { method, _ ->
            if (method == "runCommand") {
                mapOf("ok" to true, "exit_code" to 0, "stdout" to "out")
            } else {
                null
            }
        }
        val detach = CompletableDeferred<Int?>()
        val result = runCommand(
            platform,
            argsOf("command" to "echo hi", "title" to "Echo test"),
            detach = detach,
        )
        assertFalse(result.isError)
        assertTrue(result.content.contains("exit: 0"))
        assertTrue(result.content.contains("stdout:\nout"))
        assertTrue(detach.isCompleted)
        assertNull(detach.await())
        // The streamed protocol was requested.
        assertEquals(true, runCommandArgs(platform)["stream"])
    }

    @Test
    fun withoutASlotThePlainPreStreamingCallIsKept() = runBlocking {
        val platform = FakeToolPlatform()
        platform.runResult = mapOf("ok" to true, "exit_code" to 0, "stdout" to "out")
        val result = runCommand(platform, argsOf("command" to "echo hi", "title" to "Echo test"))
        assertFalse(result.isError)
        assertTrue(result.content.contains("exit: 0"))
        // FakeToolPlatform records the default false; the wire shape omits stream.
        assertFalse(runCommandArgs(platform)["stream"] as Boolean)
    }

    // ---- AppState job lifecycle ----------------------------------------------

    private class JobHarness(
        val h: AppHarness,
        val slots: MutableList<CompletableDeferred<Int?>>,
        val gates: MutableList<CompletableDeferred<Unit>>,
    ) {
        val app: AppState get() = h.app

        fun releaseRun(index: Int) {
            gates[index].complete(Unit)
        }
    }

    private fun jobHarness(
        scope: CoroutineScope,
        rows: List<Pair<String, String>>,
    ): JobHarness {
        val pending = ArrayDeque(rows)
        val slots = mutableListOf<CompletableDeferred<Int?>>()
        val gates = mutableListOf<CompletableDeferred<Unit>>()
        val engine = RunEngine { hooks, _ ->
            val row = pending.removeFirstOrNull()
            if (row != null) {
                hooks.append(
                    ChatMessage(
                        id = row.first,
                        role = Role.TOOL,
                        toolCallId = "call-${row.first}",
                        toolName = "run_command",
                        toolArgs = row.second,
                        text = runningRowText,
                    ),
                )
                val slot = hooks.beginCommand!!.invoke(row.first)
                slots.add(slot)
            }
            val gate = CompletableDeferred<Unit>()
            gates.add(gate)
            gate.await()
        }
        return JobHarness(buildAppHarness(scope, engine = engine), slots, gates)
    }

    private fun toolRows(h: JobHarness): List<ChatMessage> =
        h.app.state.value.messages.filter { it.role == Role.TOOL }

    private fun assistantRows(h: JobHarness): List<ChatMessage> =
        h.app.state.value.messages.filter { it.role == Role.ASSISTANT }

    private val sleep30Args = """{"command": "sleep 30"}"""

    @Test
    fun startedBindsTheRowOutputStreamsBackgroundDetachesDoneFinishes() = runTest {
        val h = jobHarness(
            backgroundScope,
            listOf("row1" to """{"command": "sleep 30", "title": "Long sleep"}"""),
        )
        try {
            assertTrue(h.app.send("go"))
            runCurrent()
            val slot = h.slots.single()

            h.app.onTermuxStarted(1001)
            runCurrent()
            assertEquals(1001, toolRows(h).single().toolJobId)
            val startedJob = h.app.commandJobs.value.single()
            assertEquals(1001, startedJob.jobId)
            assertEquals("sleep 30", startedJob.command)
            assertEquals("Long sleep", startedJob.title)

            h.app.onTermuxOutput(1001, "line one\n")
            runCurrent()
            assertEquals("$runningRowText\nline one\n", toolRows(h).single().text)
            assertEquals("line one\n", h.app.commandJobs.value.single().tail)

            h.app.backgroundCommand(1001)
            runCurrent()
            assertEquals(1001, slot.await())
            assertTrue(toolRows(h).single().text.startsWith(backgroundedRowText))
            assertTrue(h.app.commandJobs.value.single().detached)
            assertEquals("detach:1001", h.h.commands.calls.single { it.startsWith("detach:") })

            h.app.onTermuxDone(1001, mapOf("ok" to true, "exit_code" to 0, "stdout" to "done"))
            runCurrent()
            // The row shows the final formatted result, not a marker.
            val row = toolRows(h).single()
            assertTrue(row.text.contains("exit: 0"))
            assertFalse(isRunningText(row.text))
            assertTrue(h.app.commandJobs.value.isEmpty())
            // The backgrounded finish note is visible in the thread — a pure
            // wake-up marker: no output body (the row holds the full result).
            assertEquals(1, assistantRows(h).size)
            assertEquals("[background command] finished, exit 0", assistantRows(h).single().text)
            assertFalse(assistantRows(h).single().text.contains("line one"))
        } finally {
            h.h.cleanup()
        }
    }

    @Test
    fun aNonDetachedDoneRewritesTheRowWithoutANote() = runTest {
        val h = jobHarness(backgroundScope, listOf("row2" to sleep30Args))
        try {
            h.app.send("go")
            runCurrent()
            h.app.onTermuxStarted(1002)
            runCurrent()
            h.app.onTermuxDone(1002, mapOf("ok" to false, "exit_code" to 3, "stdout" to ""))
            runCurrent()
            assertEquals(1, toolRows(h).size)
            val row = toolRows(h).single()
            assertTrue(row.text.contains("exit: 3"))
            assertTrue(row.isError)
            assertTrue(assistantRows(h).isEmpty())
        } finally {
            h.h.cleanup()
        }
    }

    @Test
    fun stopClosesTheRowAndLateEventsCannotResurrectIt() = runTest {
        val h = jobHarness(backgroundScope, listOf("row3" to sleep30Args))
        try {
            h.app.send("go")
            runCurrent()
            h.app.onTermuxStarted(1003)
            runCurrent()

            h.app.stop()
            runCurrent()
            assertEquals("[stopped before this tool finished]", toolRows(h).single().text)
            assertFalse(h.app.running.value)

            // Late Termux events for the stopped job are dropped.
            h.app.onTermuxOutput(1003, "late output\n")
            h.app.onTermuxDone(1003, mapOf("ok" to true, "exit_code" to 0, "stdout" to "x"))
            runCurrent()
            assertEquals("[stopped before this tool finished]", toolRows(h).single().text)
            assertEquals(1, toolRows(h).size)
            assertTrue(assistantRows(h).isEmpty())
        } finally {
            h.h.cleanup()
        }
    }

    @Test
    fun backgroundingTwiceIsANoOpTheSecondTime() = runTest {
        val h = jobHarness(backgroundScope, listOf("row4" to sleep30Args))
        try {
            h.app.send("go")
            runCurrent()
            val slot = h.slots.single()
            h.app.onTermuxStarted(1004)
            // No output before backgrounding.
            h.app.backgroundCommand(1004)
            runCurrent()
            // The second tap on the already-backgrounded row changes nothing.
            h.app.backgroundCommand(1004)
            runCurrent()
            h.app.onTermuxDone(1004, mapOf("ok" to true, "exit_code" to 0, "stdout" to ""))
            runCurrent()
            assertEquals(1004, slot.await())
            assertTrue(toolRows(h).single().text.contains("exit: 0"))
            assertEquals(1, assistantRows(h).size)
            // Exactly one detach reached the bridge.
            assertEquals(1, h.h.commands.calls.count { it == "detach:1004" })
        } finally {
            h.h.cleanup()
        }
    }

    @Test
    fun theBackgroundedDoneNoteNamesTheCommand() = runTest {
        val h = jobHarness(
            backgroundScope,
            listOf("row5" to sleep30Args, "row6" to sleep30Args),
        )
        try {
            h.app.send("go")
            runCurrent()
            h.app.onTermuxStarted(1005)
            h.app.backgroundCommand(1005)
            runCurrent()
            h.app.onTermuxDone(
                1005,
                mapOf(
                    "ok" to true,
                    "exit_code" to 0,
                    "stdout" to "done",
                    "title" to "Install packaging",
                ),
            )
            runCurrent()
            assertEquals(
                "[background command] Install packaging finished, exit 0",
                assistantRows(h).last().text,
            )

            // Let the first run's cleanup settle before starting the second.
            h.releaseRun(0)
            runCurrent()
            assertFalse(h.app.running.value)

            // A title-less payload keeps today's wording.
            h.app.send("go again")
            runCurrent()
            h.app.onTermuxStarted(1006)
            h.app.backgroundCommand(1006)
            runCurrent()
            h.app.onTermuxDone(1006, mapOf("ok" to true, "exit_code" to 1, "stdout" to ""))
            runCurrent()
            assertEquals(
                "[background command] finished, exit 1",
                h.app.state.value.messages.last().text,
            )
        } finally {
            h.h.cleanup()
        }
    }

    @Test
    fun theDoneNoteStaysAMarkerNoOutputBodyRowKeepsTheRest() = runTest {
        val h = jobHarness(backgroundScope, listOf("row7" to sleep30Args))
        try {
            h.app.send("go")
            runCurrent()
            h.app.onTermuxStarted(1007)
            for (i in 1..60) {
                h.app.onTermuxOutput(1007, "tick $i\n")
            }
            runCurrent()
            h.app.backgroundCommand(1007)
            runCurrent()
            h.app.onTermuxDone(
                1007,
                mapOf(
                    "ok" to true,
                    "exit_code" to 0,
                    "stdout" to "loop ended after sixty ticks",
                    "title" to "Tick loop",
                ),
            )
            runCurrent()
            // The note is exactly the wake-up line, even after sixty output
            // events: no tail for the model to echo back in its final reply.
            assertEquals(
                "[background command] Tick loop finished, exit 0",
                assistantRows(h).last().text,
            )
            assertFalse(assistantRows(h).last().text.contains("tick"))
            // The row keeps the full formatted result.
            val row = toolRows(h).single()
            assertTrue(row.text.contains("loop ended after sixty ticks"))
            assertFalse(isRunningText(row.text))
        } finally {
            h.h.cleanup()
        }
    }

    @Test
    fun aTimeoutDetachedJobLandsTheBackgroundedRowAndNote() = runTest {
        val h = jobHarness(backgroundScope, listOf("row8" to sleep30Args))
        try {
            h.app.send("go")
            runCurrent()
            val slot = h.slots.single()
            h.app.onTermuxStarted(1008)
            runCurrent()

            // tools.dart reports the streamed timeout by completing the slot
            // with the native job id; the app routes that to backgroundCommand.
            slot.complete(1008)
            runCurrent()

            assertTrue(toolRows(h).single().text.startsWith(backgroundedRowText))
            assertTrue(
                h.h.commands.calls.any { it == "detach:1008" },
            )

            h.app.onTermuxDone(
                1008,
                mapOf(
                    "ok" to true,
                    "exit_code" to 0,
                    "stdout" to "done",
                    "title" to "Tick loop",
                ),
            )
            runCurrent()
            assertEquals(1, assistantRows(h).size)
            assertEquals(
                "[background command] Tick loop finished, exit 0",
                assistantRows(h).single().text,
            )
        } finally {
            h.h.cleanup()
        }
    }

    @Test
    fun stopIsCtrlCTheQueueSurvivesAndTheOldestEntryDrains() = runTest {
        val h = jobHarness(backgroundScope, listOf("row9" to sleep30Args))
        try {
            h.app.send("run")
            runCurrent()
            h.app.queue("drain me first")
            h.app.queue("keep me queued")
            h.app.stop()
            runCurrent()

            // Exactly the oldest entry for this thread drained: its user bubble
            // was appended and the send claimed the run synchronously. The rest
            // of the queue stays put — stop aborted the run, not the backlog.
            assertEquals(listOf("keep me queued"), h.app.queued.value.map { it.text })
            assertTrue(
                h.app.state.value.messages
                    .filter { it.role == Role.USER }
                    .map { it.text }
                    .contains("drain me first"),
            )
            assertTrue(h.app.running.value)
            // Let the drained run's bookkeeping settle before the test ends.
            runCurrent()
        } finally {
            h.h.cleanup()
        }
    }

    @Test
    fun stopDoesNotDrainQueueEntriesBoundToAnotherThread() = runTest {
        val h = jobHarness(backgroundScope, listOf("row10" to sleep30Args))
        try {
            h.app.send("run in A")
            runCurrent()
            h.app.queue("belongs elsewhere")
            runCurrent()
            // Switch chats while the run stays live in A: the queued message
            // is pinned to A, and stop's drain looks at the current thread.
            h.app.newChat()
            runCurrent()
            h.app.stop()
            runCurrent()
            assertEquals(listOf("belongs elsewhere"), h.app.queued.value.map { it.text })
            assertTrue(h.app.state.value.messages.none { it.role == Role.USER })
            assertFalse(h.app.running.value)
        } finally {
            h.h.cleanup()
        }
    }

    @Test
    fun deletingAThreadDropsOnlyItsOwnQueuedEntries() = runTest {
        val h = jobHarness(backgroundScope, listOf("row11" to sleep30Args))
        try {
            h.app.send("run in A")
            runCurrent()
            val threadA = h.app.state.value.threadId
            h.app.queue("for the dying thread")
            runCurrent()
            h.app.newChat()
            runCurrent()
            h.app.queue("for this thread")
            runCurrent()
            h.app.deleteThread(threadA)
            runCurrent()
            assertEquals(listOf("for this thread"), h.app.queued.value.map { it.text })
        } finally {
            h.h.cleanup()
        }
    }

    // ---- commandPreviewLines ---------------------------------------------------

    @Test
    fun commandPreviewLinesStripEitherMarkerAndKeepNewestLines() {
        assertEquals(
            listOf("line2", "line3", "line4"),
            commandPreviewLines("$runningRowText\nline1\nline2\nline3\nline4\n"),
        )
        assertEquals(
            listOf("step 1", "step 2"),
            commandPreviewLines("$backgroundedRowText\nstep 1\nstep 2"),
        )
        assertEquals(
            listOf("c", "d"),
            commandPreviewLines("$runningRowText\na\nb\nc\nd\n", 2),
        )
    }

    @Test
    fun commandPreviewLinesFewerThanThreeLinesKeepsThemAll() {
        assertEquals(listOf("only"), commandPreviewLines("$runningRowText\nonly\n"))
        assertEquals(
            listOf("two", "lines"),
            commandPreviewLines("$runningRowText\ntwo\nlines"),
        )
    }

    @Test
    fun commandPreviewLinesBareMarkerOrEmptyTextHasNoPreview() {
        assertEquals(emptyList<String>(), commandPreviewLines(runningRowText))
        assertEquals(emptyList<String>(), commandPreviewLines(backgroundedRowText))
        assertEquals(emptyList<String>(), commandPreviewLines("$runningRowText\n\n\n"))
        assertEquals(emptyList<String>(), commandPreviewLines(""))
        assertEquals(emptyList<String>(), commandPreviewLines("   \n  \n"))
    }

    @Test
    fun commandPreviewLinesNeverStripsOrdinaryOutputOnlyFirstLineMarker() {
        // No marker: every line is output, capped to the newest three.
        assertEquals(
            listOf("exit: 0", "stdout:", "ok"),
            commandPreviewLines("exit: 0\nstdout:\nok\n"),
        )
        // The word "running" mid-text is just output.
        assertEquals(
            listOf("running the app", "still running"),
            commandPreviewLines("running the app\nstill running\n"),
        )
        // With a marker, only the marker line goes.
        assertEquals(
            listOf("running the app"),
            commandPreviewLines("$runningRowText\nrunning the app\n"),
        )
    }

    // ---- run_command title -----------------------------------------------------

    @Test
    fun runCommandMissingOrBlankTitleErrorsBeforeTheBridge() = runBlocking {
        val platform = FakeToolPlatform()
        val missing = runCommand(platform, argsOf("command" to "echo hi"))
        assertTrue(missing.isError)
        assertTrue(missing.content.contains("title is required"))
        val blank = runCommand(platform, argsOf("command" to "echo hi", "title" to "   "))
        assertTrue(blank.isError)
        assertTrue(blank.content.contains("title is required"))
        assertTrue(platform.calls.none { it.method == "runCommand" })
    }

    @Test
    fun runCommandTitleReachesClassifierActionAndBridge() = runBlocking {
        val platform = FakeToolPlatform()
        var classified: String? = null
        val gate = PermissionGate(
            classifier = ClassifierCall { _, action ->
                classified = action
                "SAFE"
            },
        )
        val result = runCommand(
            platform,
            argsOf("command" to "ls -la", "title" to "List build files"),
            settings = Settings(permissionMode = PermissionMode.AUTO),
            permissionGate = gate,
        )
        assertFalse(result.isError)
        assertEquals("Termux shell command: List build files: ls -la", classified)
        assertEquals("List build files", runCommandArgs(platform)["title"])
    }

    @Test
    fun commandTitleFromArgsRoundTripsWithAMissingKeyFallback() {
        assertEquals(
            "Install packaging",
            commandTitleFromArgs("""{"command":"x","title":"Install packaging"}"""),
        )
        assertNull(commandTitleFromArgs("""{"command":"x"}"""))
        assertNull(commandTitleFromArgs("""{"command":"x","title":"   "}"""))
        assertNull(commandTitleFromArgs(null))
        assertNull(commandTitleFromArgs("not json"))
    }

    // ---- streamed timeout backgrounding ---------------------------------------

    private val timeoutMap: Map<String, Any?> = mapOf(
        "ok" to false,
        "error" to "Timed out after 90s. The command may still be running in Termux.",
    )

    @Test
    fun aStreamedTimeoutReturnsTheBackgroundedAckNotAnError() = runBlocking {
        val platform = FakeToolPlatform()
        val bridge = CompletableDeferred<Map<String, Any?>>()
        val started = CompletableDeferred<Unit>()
        platform.respond = { method, _ ->
            if (method == "runCommand") {
                started.complete(Unit)
                bridge.await()
            } else {
                null
            }
        }
        val detach = CompletableDeferred<Int?>()
        val pending = async {
            runCommand(
                platform,
                argsOf("command" to "sleep 900", "timeout_s" to 90, "title" to "Tick loop"),
                detach = detach,
            )
        }
        withTimeout(5_000) { started.await() }
        bridge.complete(timeoutMap + ("jobId" to 1001))
        val result = pending.await()

        assertFalse(result.isError)
        assertEquals(
            "Command 'Tick loop' is still running in the background " +
                "(job 1001) after 90s. It was not killed. You will be shown a " +
                "[background command] finished note (title and exit code) when " +
                "it finishes; the full output appears in the command's transcript " +
                "row. Do not poll its log file, do not check ps for it, and do not " +
                "re-run it; end your turn or continue other work.",
            result.content,
        )
        assertEquals(true, runCommandArgs(platform)["stream"])
        // The slot completed with the job id: the app flips the row to the
        // backgrounded marker and the completion note lands.
        assertEquals(1001, detach.await())
    }

    @Test
    fun aStreamedTimeoutWithoutAJobIdStaysTheGenericError() = runBlocking {
        val platform = FakeToolPlatform()
        val bridge = CompletableDeferred<Map<String, Any?>>()
        val started = CompletableDeferred<Unit>()
        platform.respond = { method, _ ->
            if (method == "runCommand") {
                started.complete(Unit)
                bridge.await()
            } else {
                null
            }
        }
        val detach = CompletableDeferred<Int?>()
        val pending = async {
            runCommand(
                platform,
                argsOf("command" to "sleep 900", "title" to "Tick loop"),
                detach = detach,
            )
        }
        withTimeout(5_000) { started.await() }
        bridge.complete(timeoutMap)
        val result = pending.await()

        assertTrue(result.isError)
        assertTrue(result.content.contains("Timed out after 90s"))
        assertNull(detach.await())
    }

    @Test
    fun aNonStreamedTimeoutIsStillAnErrorResult() = runBlocking {
        val platform = FakeToolPlatform()
        val bridge = CompletableDeferred<Map<String, Any?>>()
        val started = CompletableDeferred<Unit>()
        platform.respond = { method, _ ->
            if (method == "runCommand") {
                started.complete(Unit)
                bridge.await()
            } else {
                null
            }
        }
        val pending = async {
            runCommand(
                platform,
                argsOf("command" to "sleep 900", "title" to "Tick loop"),
            )
        }
        withTimeout(5_000) { started.await() }
        bridge.complete(timeoutMap)
        val result = pending.await()

        assertTrue(result.isError)
        assertTrue(result.content.contains("Timed out after 90s"))
        assertFalse(runCommandArgs(platform)["stream"] as Boolean)
    }
}
