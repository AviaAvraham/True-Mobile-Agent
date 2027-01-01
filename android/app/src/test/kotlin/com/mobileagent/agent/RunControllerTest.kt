// Kotlin - agent/RunControllerTest.kt - Phase 4b run lifecycle, queue, stop,
// confirmation routing, app events, Termux rows and persisted thread
package com.mobileagent.agent

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.mobileagent.app.AppEvent
import com.mobileagent.app.AppEvents
import com.mobileagent.model.ChatMessage
import com.mobileagent.model.Role
import com.mobileagent.model.Settings
import com.mobileagent.model.backgroundedRowText
import com.mobileagent.model.runningRowText
import com.mobileagent.platform.ActivityGateway
import com.mobileagent.platform.ActivityLaunchers
import com.mobileagent.platform.FakeClipboardBackend
import com.mobileagent.platform.FakeCommandBackend
import com.mobileagent.platform.FakePickedFileStore
import com.mobileagent.platform.FakePlatformCipher
import com.mobileagent.platform.FakeRunServiceBackend
import com.mobileagent.platform.FakeTtsBackend
import com.mobileagent.platform.FakeUiBackend
import com.mobileagent.platform.FakeWebBackend
import com.mobileagent.platform.PlatformFacade
import com.mobileagent.storage.AtRestCipher
import com.mobileagent.storage.MemoryStore
import com.mobileagent.storage.RuntimeConfigStore
import com.mobileagent.storage.SettingsStorage
import com.mobileagent.storage.SettingsStore
import com.mobileagent.storage.ThreadStore
import com.mobileagent.support.FakeLlmServer
import com.mobileagent.support.ScriptedTurn
import com.mobileagent.tools.ToolRegistry
import com.mobileagent.tools.formatCommandResult
import com.mobileagent.tools.minimalTools
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class RunControllerTest {

    private val roots = mutableListOf<File>()

    @After
    fun tearDown() {
        for (root in roots) root.deleteRecursively()
        roots.clear()
    }

    private class IdentityCipher : AtRestCipher {
        override fun encrypt(plain: String): String = plain
        override fun decrypt(stored: String): String? = stored
    }

    private class MemorySettingsStorage : SettingsStorage {
        var value: String? = null
        override suspend fun read(): String? = value
        override suspend fun write(value: String) {
            this.value = value
        }
    }

    private object NoopLaunchers : ActivityLaunchers {
        override fun launchPickFile() {}
        override fun launchPermissions(permissions: Array<String>, requestCode: Int) {}
    }

    private class Harness(
        val root: File,
        val events: AppEvents,
        val gateway: ActivityGateway,
        val ui: FakeUiBackend,
        val runService: FakeRunServiceBackend,
        val tts: FakeTtsBackend,
        val commands: FakeCommandBackend,
        val threads: ThreadStore,
        val memory: MemoryStore,
        val settingsStorage: MemorySettingsStorage,
        val controller: RunController,
    )

    private fun harness(
        scope: CoroutineScope,
        engine: RunEngine? = null,
    ): Harness {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val root = Files.createTempDirectory("run_controller_test").toFile()
        roots.add(root)
        val files = File(root, "files").apply { mkdirs() }
        val events = AppEvents()
        val gateway = ActivityGateway(events, mainDispatcher = Dispatchers.Unconfined)
        val ui = FakeUiBackend()
        val web = FakeWebBackend()
        val commands = FakeCommandBackend()
        val runService = FakeRunServiceBackend()
        val tts = FakeTtsBackend()
        val facade = PlatformFacade(
            appContext = context,
            events = events,
            gateway = gateway,
            ui = ui,
            web = web,
            commands = commands,
            runService = runService,
            cipher = FakePlatformCipher(),
            clipboard = FakeClipboardBackend(),
            pickedFiles = FakePickedFileStore(),
            tts = tts,
            ioDispatcher = Dispatchers.Unconfined,
            mainDispatcher = Dispatchers.Unconfined,
        )
        val threads = ThreadStore.open(files)
        val memory = MemoryStore(files)
        val settingsStorage = MemorySettingsStorage()
        val settingsStore = SettingsStore(settingsStorage, IdentityCipher())
        val runtimeConfig = RuntimeConfigStore(files)
        val controller = RunController(
            events = events,
            facade = facade,
            threads = threads,
            settingsStore = settingsStore,
            runtimeConfig = runtimeConfig,
            memoryStore = memory,
            tools = ToolRegistry(minimalTools(memory)),
            capabilities = { mapOf("screenControl" to true) },
            deviceInfo = { mapOf("storageRoot" to root.absolutePath) },
            engine = engine,
            scope = scope,
            ioDispatcher = Dispatchers.Unconfined,
        )
        return Harness(
            root = root,
            events = events,
            gateway = gateway,
            ui = ui,
            runService = runService,
            tts = tts,
            commands = commands,
            threads = threads,
            memory = memory,
            settingsStorage = settingsStorage,
            controller = controller,
        )
    }

    private fun assistant(id: String, text: String) =
        ChatMessage(id = id, role = Role.ASSISTANT, text = text)

    // ---- stale-run token ----------------------------------------------------

    @Test
    fun staleTokenIgnoresDetachedHookEventsAndStopRewritesLiveRows() = runTest {
        val gate = CompletableDeferred<Unit>()
        var captured: AgentHooks? = null
        val engine = RunEngine { hooks, _ ->
            captured = hooks
            hooks.append(assistant("a1", "one"))
            hooks.append(
                ChatMessage(
                    id = "row-1",
                    role = Role.TOOL,
                    toolCallId = "c1",
                    toolName = "run_command",
                    text = runningRowText,
                ),
            )
            hooks.setStatus("thinking")
            gate.await()
        }
        val h = harness(backgroundScope, engine)
        runCurrent()
        assertTrue(h.controller.send("first"))
        runCurrent()

        assertTrue(h.controller.state.value.running)
        assertEquals("thinking", h.controller.state.value.status)
        assertTrue(h.controller.state.value.messages.any { it.id == "a1" })

        h.controller.stop()
        runCurrent()
        assertFalse(h.controller.state.value.running)
        assertNull(h.controller.state.value.status)
        assertEquals(
            "[stopped before this tool finished]",
            h.controller.state.value.messages.first { it.id == "row-1" }.text,
        )

        // Detached late callbacks must not touch the stopped run.
        captured!!.append(assistant("late", "late"))
        captured!!.update("a1") { it.copyWith(text = "mutated") }
        captured!!.setStatus("late status")
        runCurrent()
        assertFalse(h.controller.state.value.messages.any { it.id == "late" })
        assertEquals("one", h.controller.state.value.messages.first { it.id == "a1" }.text)
        assertNull(h.controller.state.value.status)
        assertTrue(captured!!.isCancelled())
        assertTrue(gate.isActive)
    }

    @Test
    fun staleRunCannotReleaseANewerRun() = runTest {
        val firstGate = CompletableDeferred<Unit>()
        val secondGate = CompletableDeferred<Unit>()
        val captured = mutableListOf<AgentHooks>()
        val engine = RunEngine { hooks, _ ->
            captured.add(hooks)
            val index = captured.size
            hooks.append(assistant("m$index", "run $index"))
            if (index == 1) firstGate.await() else secondGate.await()
        }
        val h = harness(backgroundScope, engine)
        runCurrent()
        h.controller.send("first")
        runCurrent()
        h.controller.stop()
        runCurrent()
        assertFalse(h.controller.state.value.running)

        h.controller.send("second")
        runCurrent()
        assertTrue(h.controller.state.value.running)
        val stopCallsAfterRestart = h.runService.stopCalls

        // The superseded run's hooks stay inert while the new run owns state.
        captured[0].append(assistant("ghost", "ghost"))
        captured[0].update("m2") { it.copyWith(text = "clobbered") }
        captured[0].setStatus("ghost status")
        runCurrent()
        assertTrue(captured[0].isCancelled())
        assertFalse(h.controller.state.value.messages.any { it.id == "ghost" })
        assertEquals("run 2", h.controller.state.value.messages.first { it.id == "m2" }.text)
        assertNull(h.controller.state.value.status)
        assertTrue(h.controller.state.value.running)
        assertEquals(stopCallsAfterRestart, h.runService.stopCalls)

        secondGate.complete(Unit)
        runCurrent()
        assertFalse(h.controller.state.value.running)
        assertEquals(stopCallsAfterRestart + 1, h.runService.stopCalls)
    }

    // ---- queue / steering ---------------------------------------------------

    @Test
    fun queueOrderingCancelAndTakeQueuedForRun() = runTest {
        val gate = CompletableDeferred<Unit>()
        val engine = RunEngine { _, _ -> gate.await() }
        val h = harness(backgroundScope, engine)
        runCurrent()
        h.controller.send("start")
        runCurrent()
        h.controller.send("first queued")
        h.controller.send("second queued")
        runCurrent()
        assertEquals(
            listOf("first queued", "second queued"),
            h.controller.state.value.queued.map { it.text },
        )
        h.controller.cancelQueued(0)
        runCurrent()
        assertEquals(listOf("second queued"), h.controller.state.value.queued.map { it.text })

        val taken = h.controller.takeQueuedForRun()
        assertNotNull(taken)
        assertEquals("second queued", taken!!.text)
        assertEquals(Role.USER, taken.role)
        assertTrue(h.controller.state.value.queued.isEmpty())
        // The steering bubble landed in the live run's transcript.
        assertTrue(h.controller.state.value.messages.any { it.text == "second queued" })
        assertNull(h.controller.takeQueuedForRun())
    }

    @Test
    fun queuedMessagesSteerTheirOwnThreadAndDrainOnlyForTheirThread() = runTest {
        val releaseFirst = CompletableDeferred<Unit>()
        var invocations = 0
        val takenTexts = mutableListOf<String>()
        val engine = RunEngine { hooks, _ ->
            invocations++
            if (invocations == 1) {
                releaseFirst.await()
                hooks.takeQueued?.invoke()?.let { takenTexts.add(it.text) }
            }
        }
        val h = harness(backgroundScope, engine)
        runCurrent()
        h.controller.send("run A")
        runCurrent()
        val threadA = h.controller.state.value.threadId

        h.controller.send("queued A")
        runCurrent()
        assertEquals(listOf("queued A"), h.controller.state.value.queued.map { it.text })

        h.controller.newChat()
        runCurrent()
        val threadB = h.controller.state.value.threadId
        assertTrue(threadA != threadB)
        h.controller.send("queued B")
        runCurrent()
        assertEquals(
            listOf("queued A", "queued B"),
            h.controller.state.value.queued.map { it.text },
        )
        assertEquals(threadB, h.controller.state.value.queued.last().threadId)

        releaseFirst.complete(Unit)
        runCurrent()
        // Run A took only its own queued message; run B then started from the
        // queue for the current thread.
        assertEquals(listOf("queued A"), takenTexts)
        assertEquals(2, invocations)
        assertFalse(h.controller.state.value.running)
        assertEquals(threadB, h.controller.state.value.threadId)
        assertTrue(h.controller.state.value.messages.any { it.text == "queued B" })

        val savedA = h.threads.load(threadA)
        assertNotNull(savedA)
        assertEquals(
            listOf("run A", "queued A"),
            savedA!!.messages.filter { it.role == Role.USER }.map { it.text },
        )
        val savedB = h.threads.load(threadB)
        assertNotNull(savedB)
        assertTrue(savedB!!.messages.any { it.text == "queued B" })
    }

    // ---- stop race ----------------------------------------------------------

    @Test
    fun stopRaceNewRunSurvivesOldRunCleanup() = runTest {
        val gates = mutableListOf<CompletableDeferred<Unit>>()
        val engine = RunEngine { hooks, _ ->
            val gate = CompletableDeferred<Unit>()
            gates.add(gate)
            hooks.append(assistant("m${gates.size}", "run ${gates.size}"))
            gate.await()
        }
        val h = harness(backgroundScope, engine)
        runCurrent()
        h.controller.send("first")
        runCurrent()
        assertTrue(h.controller.state.value.running)

        h.controller.stop()
        // A fresh send lands before the stopped job's finally can run.
        h.controller.send("second")
        assertTrue(h.controller.state.value.running)
        assertEquals("second", h.controller.state.value.messages.last { it.role == Role.USER }.text)
        runCurrent()

        // Old cleanup must not release or double-stop the new run.
        assertTrue(h.controller.state.value.running)
        assertEquals(1, h.runService.stopCalls)
        assertEquals(2, gates.size)
        assertEquals("run 2", h.controller.state.value.messages.last().text)

        gates[1].complete(Unit)
        runCurrent()
        assertFalse(h.controller.state.value.running)
        assertEquals(2, h.runService.stopCalls)
    }

    // ---- confirmation routing ------------------------------------------------

    @Test
    fun confirmationWhileBackgroundedRoutesThroughAppEvents() = runTest {
        val result = CompletableDeferred<Boolean>()
        val engine = RunEngine { hooks, _ ->
            result.complete(hooks.confirm("Wipe data?", "rm -rf /data"))
        }
        val h = harness(backgroundScope, engine)
        runCurrent()
        h.events.setForeground(false)
        h.controller.send("clean up")
        runCurrent()

        val pending = h.controller.state.value.pendingConfirm
        assertNotNull(pending)
        assertEquals("Wipe data?", pending!!.title)
        assertEquals("rm -rf /data", pending.body)

        h.events.emit(AppEvent.ConfirmAnswer(true))
        runCurrent()
        assertTrue(result.getCompleted())
        assertNull(h.controller.state.value.pendingConfirm)
        assertFalse(h.controller.state.value.running)
    }

    @Test
    fun foregroundAnswerAndElicitOptionMapping() = runTest {
        val answer = CompletableDeferred<String?>()
        val engine = RunEngine { hooks, _ ->
            answer.complete(
                hooks.elicit?.invoke(
                    "Pick one",
                    "Choose access",
                    listOf(
                        com.mobileagent.tools.ElicitOption("ALLOW_ONCE", "Allow once"),
                        com.mobileagent.tools.ElicitOption("DENY_ONCE", "Deny"),
                    ),
                ),
            )
        }
        val h = harness(backgroundScope, engine)
        runCurrent()
        h.controller.send("go")
        runCurrent()
        assertNotNull(h.controller.state.value.pendingConfirm)
        assertEquals(2, h.controller.state.value.pendingConfirm!!.options?.size)

        h.controller.answerConfirm(true)
        runCurrent()
        assertEquals("ALLOW_ONCE", answer.getCompleted())
        assertNull(h.controller.state.value.pendingConfirm)
        assertFalse(h.controller.state.value.running)
    }

    @Test
    fun confirmationTimesOutFailClosed() = runTest {
        val result = CompletableDeferred<Boolean>()
        val engine = RunEngine { hooks, _ ->
            result.complete(hooks.confirm("Danger", "body"))
        }
        val h = harness(backgroundScope, engine)
        runCurrent()
        h.controller.send("go")
        runCurrent()
        assertNotNull(h.controller.state.value.pendingConfirm)

        advanceTimeBy(120_001)
        runCurrent()
        assertFalse(result.getCompleted())
        assertNull(h.controller.state.value.pendingConfirm)
        assertFalse(h.controller.state.value.running)
    }

    @Test
    fun stopWithPendingConfirmationFailsClosedAndCancelsTheRun() = runTest {
        val h = harness(
            backgroundScope,
            RunEngine { hooks, _ -> hooks.confirm("Danger", "body") },
        )
        runCurrent()
        h.controller.send("go")
        runCurrent()
        assertNotNull(h.controller.state.value.pendingConfirm)
        h.controller.stop()
        runCurrent()
        assertNull(h.controller.state.value.pendingConfirm)
        assertFalse(h.controller.state.value.running)
    }

    // ---- activity/gateway detach + reattach ---------------------------------

    @Test
    fun runSurvivesGatewayDetachAndReattach() = runTest {
        val results = mutableListOf<Boolean>()
        val engine = RunEngine { hooks, _ ->
            results.add(hooks.confirm("first", "body"))
            results.add(hooks.confirm("second", "body"))
        }
        val h = harness(backgroundScope, engine)
        runCurrent()
        h.controller.send("go")
        runCurrent()
        assertNotNull(h.controller.state.value.pendingConfirm)

        // Activity gone: gateway detached, events still routable.
        h.gateway.detachForTest()
        h.events.emit(AppEvent.ConfirmAnswer(true))
        runCurrent()
        assertEquals(listOf(true), results)
        assertNotNull(h.controller.state.value.pendingConfirm)

        // Activity back: attach again and answer the second ask.
        h.gateway.attachLaunchersForTest(NoopLaunchers)
        h.events.emit(AppEvent.ConfirmAnswer(false))
        runCurrent()
        assertEquals(listOf(true, false), results)
        assertNull(h.controller.state.value.pendingConfirm)
        assertFalse(h.controller.state.value.running)
        assertTrue(h.controller.state.value.messages.any { it.role == Role.USER && it.text == "go" })
    }

    @Test
    fun controlStoppedWhileGatewayDetachedStillStopsTheRun() = runTest {
        val gate = CompletableDeferred<Unit>()
        val h = harness(backgroundScope, RunEngine { _, _ -> gate.await() })
        runCurrent()
        h.controller.send("go")
        runCurrent()
        assertTrue(h.controller.state.value.running)

        h.gateway.detachForTest()
        h.events.emit(AppEvent.ControlStopped)
        runCurrent()
        assertFalse(h.controller.state.value.running)
        assertEquals(1, h.runService.stopCalls)
        assertTrue(gate.isActive)
    }

    // ---- foreground service start/stop --------------------------------------

    @Test
    fun foregroundServiceStartsWithTheRunAndStopsOnCompletion() = runTest {
        val gate = CompletableDeferred<Unit>()
        val h = harness(backgroundScope, RunEngine { _, _ -> gate.await() })
        runCurrent()
        h.controller.send("go")
        runCurrent()

        assertTrue(h.runService.calls.contains("start:Agent is working on your phone"))
        assertEquals(true, h.runService.active)
        assertTrue(h.ui.calls.contains("setRunActive:true"))

        gate.complete(Unit)
        runCurrent()
        assertFalse(h.controller.state.value.running)
        assertEquals(1, h.runService.stopCalls)
        assertEquals(false, h.runService.active)
        assertTrue(h.ui.calls.contains("setRunActive:false"))
    }

    @Test
    fun stopCallsForegroundStopAndHidesIndicator() = runTest {
        val gate = CompletableDeferred<Unit>()
        val h = harness(backgroundScope, RunEngine { _, _ -> gate.await() })
        runCurrent()
        h.controller.send("go")
        runCurrent()
        h.controller.stop()
        runCurrent()
        assertFalse(h.controller.state.value.running)
        assertEquals(1, h.runService.stopCalls)
        assertEquals(false, h.runService.active)
    }

    // ---- persisted thread ---------------------------------------------------

    @Test
    fun threadIsPersistedOnSendAndCompletion() = runTest {
        val engine = RunEngine { hooks, _ ->
            hooks.append(assistant("a1", "reply"))
        }
        val h = harness(backgroundScope, engine)
        runCurrent()
        h.controller.send("hello")
        runCurrent()
        assertFalse(h.controller.state.value.running)
        val id = h.controller.state.value.threadId
        val saved = h.threads.load(id)
        assertNotNull(saved)
        assertEquals(listOf("hello", "reply"), saved!!.messages.map { it.text })
        assertEquals("hello", saved.title)
    }

    @Test
    fun runInAnotherThreadDoesNotPaintStatusInTheViewedThread() = runTest {
        val gate = CompletableDeferred<Unit>()
        val engine = RunEngine { hooks, _ ->
            hooks.setStatus("thinking")
            gate.await()
        }
        val h = harness(backgroundScope, engine)
        runCurrent()
        h.controller.send("run in A")
        runCurrent()
        val threadA = h.controller.state.value.threadId
        assertTrue(h.controller.state.value.viewingRun)
        assertEquals("thinking", h.controller.state.value.status)

        h.controller.newChat()
        runCurrent()
        assertTrue(h.controller.state.value.running)
        assertFalse(h.controller.state.value.viewingRun)
        assertTrue(h.controller.state.value.messages.isEmpty())

        h.controller.openThread(threadA)
        runCurrent()
        assertEquals(threadA, h.controller.state.value.threadId)
        assertTrue(h.controller.state.value.viewingRun)
        assertTrue(h.controller.state.value.messages.any { it.text == "run in A" })
        assertTrue(h.controller.state.value.running)

        h.controller.stop()
        runCurrent()
        assertFalse(h.controller.state.value.running)
    }

    // ---- streamed Termux command rows ---------------------------------------

    private fun commandEngine(
        slotReady: CompletableDeferred<CompletableDeferred<Int?>>,
    ): RunEngine = RunEngine { hooks, _ ->
        hooks.append(assistant("u1", "run it"))
        hooks.append(
            ChatMessage(
                id = "row-1",
                role = Role.TOOL,
                toolCallId = "c1",
                toolName = "run_command",
                text = runningRowText,
            ),
        )
        val slot = hooks.beginCommand!!.invoke("row-1")
        slotReady.complete(slot)
        val jobId = slot.await()
        hooks.update("row-1") { it.copyWith(text = "settled $jobId", toolJobId = jobId) }
    }

    @Test
    fun termuxStartedOutputAndDoneUpdateTheRow() = runTest {
        val slotReady = CompletableDeferred<CompletableDeferred<Int?>>()
        val h = harness(backgroundScope, commandEngine(slotReady))
        runCurrent()
        h.controller.send("echo hi")
        runCurrent()
        val slot = slotReady.getCompleted()

        // Unknown job ids and unbound output are ignored.
        h.events.emit(AppEvent.TermuxOutput(4242, "noise", mapOf("jobId" to 4242, "delta" to "noise")))
        h.events.emit(AppEvent.TermuxDone(4242, mapOf("ok" to true)))
        runCurrent()
        assertEquals(runningRowText, h.controller.state.value.messages.first { it.id == "row-1" }.text)

        h.events.emit(AppEvent.TermuxStarted(1001, mapOf("jobId" to 1001)))
        runCurrent()
        val startedRow = h.controller.state.value.messages.first { it.id == "row-1" }
        assertEquals(1001, startedRow.toolJobId)

        h.events.emit(AppEvent.TermuxOutput(1001, "hello\n", mapOf("jobId" to 1001, "delta" to "hello\n")))
        runCurrent()
        assertEquals(
            "$runningRowText\nhello\n",
            h.controller.state.value.messages.first { it.id == "row-1" }.text,
        )

        h.events.emit(
            AppEvent.TermuxDone(
                1001,
                mapOf("jobId" to 1001, "ok" to true, "exit_code" to 0, "stdout" to "hello\n", "title" to "echo"),
            ),
        )
        runCurrent()
        val doneRow = h.controller.state.value.messages.first { it.id == "row-1" }
        assertEquals(
            formatCommandResult(mapOf("ok" to true, "exit_code" to 0, "stdout" to "hello\n", "title" to "echo")),
            doneRow.text,
        )
        assertFalse(doneRow.isError)
        assertFalse(slot.isCompleted)
    }

    @Test
    fun lateTermuxEventsAfterStopAreIgnored() = runTest {
        val slotReady = CompletableDeferred<CompletableDeferred<Int?>>()
        val h = harness(backgroundScope, commandEngine(slotReady))
        runCurrent()
        h.controller.send("echo hi")
        runCurrent()
        h.events.emit(AppEvent.TermuxStarted(1001, mapOf("jobId" to 1001)))
        h.events.emit(AppEvent.TermuxOutput(1001, "partial", mapOf("jobId" to 1001, "delta" to "partial")))
        runCurrent()
        assertEquals(
            "$runningRowText\npartial",
            h.controller.state.value.messages.first { it.id == "row-1" }.text,
        )

        h.controller.stop()
        runCurrent()
        assertEquals(
            "[stopped before this tool finished]",
            h.controller.state.value.messages.first { it.id == "row-1" }.text,
        )

        h.events.emit(AppEvent.TermuxOutput(1001, "late", mapOf("jobId" to 1001, "delta" to "late")))
        h.events.emit(
            AppEvent.TermuxDone(
                1001,
                mapOf("jobId" to 1001, "ok" to true, "exit_code" to 0, "stdout" to "late"),
            ),
        )
        runCurrent()
        assertEquals(
            "[stopped before this tool finished]",
            h.controller.state.value.messages.first { it.id == "row-1" }.text,
        )
        assertEquals(1, h.controller.state.value.messages.count { it.role == Role.TOOL })
        assertTrue(h.controller.state.value.messages.none { it.text.contains("late") })
    }

    @Test
    fun backgroundCommandDetachesFlipsTheRowAndPostsTheCompletionNote() = runTest {
        val slotReady = CompletableDeferred<CompletableDeferred<Int?>>()
        val h = harness(backgroundScope, commandEngine(slotReady))
        runCurrent()
        h.controller.send("echo hi")
        runCurrent()
        val slot = slotReady.getCompleted()
        h.events.emit(AppEvent.TermuxStarted(1001, mapOf("jobId" to 1001)))
        h.events.emit(AppEvent.TermuxOutput(1001, "so far", mapOf("jobId" to 1001, "delta" to "so far")))
        runCurrent()

        h.controller.backgroundCommand(1001)
        runCurrent()
        assertTrue(h.commands.calls.contains("detach:1001"))
        assertTrue(slot.isCompleted)
        assertEquals(1001, slot.getCompleted())
        assertEquals(
            "$backgroundedRowText\nso far",
            h.controller.state.value.messages.first { it.id == "row-1" }.text,
        )

        // The engine settles with the job id, but the backgrounded marker wins
        // until the done event lands.
        assertFalse(h.controller.state.value.running)
        assertEquals(
            "$backgroundedRowText\nso far",
            h.controller.state.value.messages.first { it.id == "row-1" }.text,
        )

        h.events.emit(
            AppEvent.TermuxDone(
                1001,
                mapOf("jobId" to 1001, "ok" to true, "exit_code" to 0, "stdout" to "so far", "title" to "echo"),
            ),
        )
        runCurrent()
        val doneRow = h.controller.state.value.messages.first { it.id == "row-1" }
        assertTrue(doneRow.text.contains("stdout:"))
        assertTrue(
            h.controller.state.value.messages.any {
                it.role == Role.ASSISTANT && it.text == "[background command] echo finished, exit 0"
            },
        )
    }

    // ---- end-to-end through the real Agent + FakeLlmServer ------------------

    @Test
    fun realAgentStreamsThroughFakeLlmServerAndPersistsTheThread() = runBlocking {
        val server = FakeLlmServer()
        server.start()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            server.queue.add(ScriptedTurn(text = "Hello from fake", stream = true))
            val h = harness(scope)
            // Test-only endpoint seam: no settings persisted, fixed model/key.
            h.controller.overrideLlmEndpointForTests(server.baseUrl)
            h.controller.load()
            assertTrue(h.controller.send("hi"))
            withTimeout(10_000) {
                h.controller.state.first { state ->
                    !state.running &&
                        state.messages.any { it.role == Role.ASSISTANT && it.text == "Hello from fake" }
                }
            }

            assertEquals(1, server.requests.size)
            val request = server.requests.single()
            assertEquals("fake-model", request.model)
            assertEquals("Bearer fake-key", request.headers["authorization"])
            assertTrue(request.streamed)

            val state = h.controller.state.value
            assertEquals(listOf("hi", "Hello from fake"), state.messages.map { it.text })
            val saved = h.threads.load(state.threadId)
            assertEquals(listOf("hi", "Hello from fake"), saved!!.messages.map { it.text })
            assertEquals(1, h.runService.stopCalls)
            assertFalse(h.controller.state.value.running)
        } finally {
            scope.cancel()
            server.close()
        }
    }

    @Test
    fun realAgentHonoursStoredSettingsAndToolRoundTrip() = runBlocking {
        val server = FakeLlmServer()
        server.start()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            server.queue.add(
                ScriptedTurn(
                    toolCalls = listOf(
                        com.mobileagent.support.scriptedToolCall(
                            "remember",
                            "{\"note\":\"Likes short replies\"}",
                            "c1",
                        ),
                    ),
                ),
            )
            server.queue.add(ScriptedTurn(text = "Noted.", stream = true))
            val h = harness(scope)
            h.controller.updateSettings(
                Settings(
                    baseUrl = server.baseUrl,
                    apiKey = "test-key",
                    model = "scripted-model",
                    stream = true,
                    permissionMode = com.mobileagent.model.PermissionMode.UNRESTRICTED,
                ),
            )
            h.controller.load()
            h.controller.send("remember that I like short replies")
            withTimeout(10_000) {
                h.controller.state.first { state ->
                    !state.running &&
                        state.messages.any { it.role == Role.ASSISTANT && it.text == "Noted." }
                }
            }

            assertEquals(2, server.requests.size)
            assertTrue(h.memory.read().contains("Likes short replies"))
            val toolRow = h.controller.state.value.messages.first { it.role == Role.TOOL }
            assertTrue(toolRow.text.startsWith("Remembered for later:"))
            assertFalse(h.controller.state.value.messages.any { it.id == "c1" && it.isError })
            assertEquals("Noted.", h.controller.state.value.messages.last().text)
        } finally {
            scope.cancel()
            server.close()
        }
    }
}
