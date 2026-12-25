// Kotlin - agent/AppStateTest.kt - Phase 6 app-state behaviour tests
package com.mobileagent.agent

import com.mobileagent.app.AppEvent
import com.mobileagent.mcp.McpStore
import com.mobileagent.model.ChatMessage
import com.mobileagent.model.ChatThread
import com.mobileagent.model.ModelInfo
import com.mobileagent.model.PermissionMode
import com.mobileagent.model.Role
import com.mobileagent.model.Settings
import com.mobileagent.llm.LlmClient
import com.mobileagent.llm.LlmException
import com.mobileagent.support.FakeLlmServer
import com.mobileagent.tools.McpServerConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AppStateTest {

    // ---- boot / refresh ------------------------------------------------------

    @Test
    fun loadBootsSettingsThreadsMemoryRuntimeMcpPermissionsAndCatalog() = runTest {
        val settingsStorage = MemorySettingsStorage().apply {
            value = Settings(
                model = "stored-model",
                baseUrl = "https://stored.example/v1",
                apiKey = "k",
            ).toJsonString()
        }
        val platform = FakeAppStatePlatform().apply {
            allFilesResult = true
            accessibility = mapOf("enabled" to true, "connected" to true)
            deviceInfoResult = mapOf(
                "media" to true,
                "notifications" to true,
                "model" to "test",
            )
            calendarAccessResult = true
            promptResult = "run this from Tasker"
        }
        var modelCalls = 0
        val loadedModels = listOf(
            ModelInfo(id = "m1", name = "Model 1", responses = true),
            ModelInfo(id = "m2"),
        )
        val h = buildAppHarness(
            backgroundScope,
            settingsStorage = settingsStorage,
            platform = platform,
            modelsLoader = {
                modelCalls++
                loadedModels
            },
        )
        try {
            h.runtimeConfig.write(mapOf("maxSteps" to JsonPrimitive(9)))
            h.memory.write("remembered note")
            h.threads.save(
                ChatThread(
                    id = "t-saved",
                    title = "Saved",
                    messages = mutableListOf(
                        ChatMessage(id = "u1", role = Role.USER, text = "old"),
                    ),
                ),
            )
            val servers = listOf(
                McpServerConfig(id = "s1", name = "One", endpoint = "https://mcp.example", enabled = true),
            )
            h.mcpStore.save(servers)

            h.app.load()
            runCurrent()

            assertEquals("stored-model", h.app.settings.value.model)
            assertEquals("https://stored.example/v1", h.app.settings.value.baseUrl)
            assertTrue(h.app.threads.value.any { it.id == "t-saved" })
            assertEquals("t-saved", h.app.state.value.threadId)
            assertEquals("Saved", h.app.state.value.title)
            assertTrue(h.app.memory.value.contains("remembered note"))
            assertEquals(setOf("maxSteps"), h.app.runtimeOverrides.value.keys)
            assertTrue(h.app.loaded.value)

            assertTrue(h.app.allFiles.value)
            assertTrue(h.app.screenControl.value)
            assertTrue(h.app.mediaAccess.value)
            assertTrue(h.app.notificationsAllowed.value)
            assertTrue(h.app.calendarAccess.value)
            assertEquals("test", h.app.device.value["model"])
            assertTrue(h.app.capabilities.value["screenControl"] == true)
            assertTrue(h.app.capabilities.value["apps"] == true)
            assertTrue(h.app.capabilities.value["browser"] == true)

            assertEquals("run this from Tasker", h.app.pendingExternalPrompt.value)
            assertEquals(servers, h.app.mcpServers.value)

            assertEquals(listOf("m1", "m2"), h.app.catalog.value.map { it.id })
            assertEquals("", h.app.catalogError.value)
            assertFalse(h.app.catalogLoading.value)
            assertEquals(1, modelCalls)
            assertEquals(setOf("m1"), h.app.settings.value.responsesModels)
            assertEquals(setOf("m1"), h.settingsStore.load().responsesModels)

            // Idempotent boot: a second load does not re-warm the catalog.
            h.app.load()
            runCurrent()
            assertEquals(1, modelCalls)
        } finally {
            h.cleanup()
        }
    }

    @Test
    fun refreshReloadsThreadsMemoryAndPromptEvenWhenBridgeFails() = runTest {
        val h = buildAppHarness(backgroundScope)
        try {
            h.threads.save(
                ChatThread(
                    id = "t-r",
                    title = "Reloaded",
                    messages = mutableListOf(ChatMessage(id = "m", role = Role.USER, text = "hi")),
                ),
            )
            h.memory.write("fresh memory")
            h.platform.promptResult = "picker prompt"
            h.app.refresh()
            assertTrue(h.app.threads.value.any { it.id == "t-r" })
            assertEquals("fresh memory", h.app.memory.value)
            assertEquals("picker prompt", h.app.pendingExternalPrompt.value)
            assertTrue(h.app.allFiles.value)

            // Broken native bridge never blocks the retry refresh or wipes flags.
            h.platform.throwAll = true
            h.memory.write("memory two")
            h.app.refresh()
            assertEquals("memory two", h.app.memory.value)
            assertTrue(h.app.allFiles.value)
            assertEquals("picker prompt", h.app.pendingExternalPrompt.value)
        } finally {
            h.cleanup()
        }
    }

    // ---- MCP servers ---------------------------------------------------------

    @Test
    fun mcpServersLoadAndSaveRoundTrip() = runTest {
        val h = buildAppHarness(backgroundScope)
        try {
            val servers = listOf(
                McpServerConfig(id = "s1", name = "One", endpoint = "https://x", enabled = true),
            )
            h.app.saveMcpServers(servers)
            assertEquals(servers, h.app.mcpServers.value)
            assertEquals(servers, h.mcpStore.load())

            h.app.saveMcpServers(emptyList())
            assertEquals(emptyList<McpServerConfig>(), h.app.mcpServers.value)
            assertTrue(h.mcpStore.load().isEmpty())

            h.mcpStore.save(servers)
            h.app.loadMcpServers()
            assertEquals(servers, h.app.mcpServers.value)

            // Unreadable blob loads as empty without throwing.
            h.mcpStorage.value = "not json at all"
            h.app.loadMcpServers()
            assertTrue(h.app.mcpServers.value.isEmpty())
        } finally {
            h.cleanup()
        }
    }

    // ---- catalog -------------------------------------------------------------

    @Test
    fun loadCatalogDedupesWhileLoadingAndForceReloads() = runTest {
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<List<ModelInfo>>()
        var calls = 0
        val h = buildAppHarness(
            backgroundScope,
            modelsLoader = { _ ->
                calls++
                if (calls == 1) {
                    started.complete(Unit)
                    gate.await()
                } else {
                    listOf(ModelInfo(id = "r2", responses = true))
                }
            },
        )
        try {
            val app = h.app
            app.updateSettings(
                Settings(model = "m", baseUrl = "https://x/v1", apiKey = "k"),
            )
            val first = backgroundScope.async { app.loadCatalog() }
            runCurrent()
            assertTrue(started.isCompleted)
            assertTrue(app.catalogLoading.value)

            // Concurrent call while loading is ignored (dedupe).
            app.loadCatalog()
            assertEquals(1, calls)

            gate.complete(
                listOf(
                    ModelInfo(id = "r", name = "R", responses = true),
                    ModelInfo(id = "n"),
                ),
            )
            runCurrent()
            first.await()
            assertFalse(app.catalogLoading.value)
            assertEquals(listOf("r", "n"), app.catalog.value.map { it.id })
            assertEquals(setOf("r"), app.settings.value.responsesModels)
            assertEquals(setOf("r"), h.settingsStore.load().responsesModels)
            assertEquals("", app.catalogError.value)

            // Non-force with a populated catalog does not fetch.
            app.loadCatalog()
            assertEquals(1, calls)

            // Force ignores the cache.
            app.loadCatalog(force = true)
            assertEquals(2, calls)
            assertEquals(listOf("r2"), app.catalog.value.map { it.id })
            assertEquals(setOf("r2"), app.settings.value.responsesModels)
        } finally {
            h.cleanup()
        }
    }

    @Test
    fun loadCatalogKeepsPreviousListAndCopiesErrors() = runTest {
        var mode = "ok"
        val h = buildAppHarness(
            backgroundScope,
            modelsLoader = { _ ->
                when (mode) {
                    "ok" -> listOf(ModelInfo(id = "m"))
                    "empty" -> emptyList()
                    "llm" -> throw LlmException("boom")
                    "other" -> throw IllegalStateException("oops")
                    else -> emptyList()
                }
            },
        )
        try {
            val app = h.app
            app.loadCatalog()
            assertEquals(listOf("m"), app.catalog.value.map { it.id })
            assertEquals("", app.catalogError.value)

            mode = "llm"
            app.loadCatalog(force = true)
            assertEquals("boom", app.catalogError.value)
            assertEquals(listOf("m"), app.catalog.value.map { it.id })

            mode = "empty"
            app.loadCatalog(force = true)
            assertEquals("The provider returned no models.", app.catalogError.value)
            assertTrue(app.catalog.value.isEmpty())

            mode = "other"
            app.loadCatalog(force = true)
            assertTrue(app.catalogError.value.contains("oops"))
        } finally {
            h.cleanup()
        }
    }

    @Test
    fun loadCatalogReadsModelsFromFakeLlmServer() = runBlocking {
        val server = FakeLlmServer()
        server.start()
        server.modelsBody =
            """{"data":[{"id":"chat-a","name":"Chat A"},""" +
                """{"id":"resp-b","recommended_api":"responses"}]}"""
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val h = buildAppHarness(scope)
        try {
            h.app.updateSettings(
                Settings(baseUrl = server.baseUrl, apiKey = "test-key", model = "chat-a"),
            )
            withTimeout(10_000) { h.app.loadCatalog() }
            assertEquals(listOf("chat-a", "resp-b"), h.app.catalog.value.map { it.id })
            assertTrue(h.app.settings.value.responsesModels.contains("resp-b"))
            assertEquals(1, server.modelRequests.size)
            assertEquals(
                "Bearer test-key",
                server.modelRequests.single().headers["authorization"],
            )
        } finally {
            scope.cancel()
            h.cleanup()
            server.close()
            LlmClient.clearCatalogForTests()
        }
    }

    // ---- permissions ---------------------------------------------------------

    @Test
    fun refreshPermissionsReadsFlagsAndSurvivesBridgeErrors() = runTest {
        val platform = FakeAppStatePlatform().apply {
            allFilesResult = true
            accessibility = mapOf("enabled" to true, "connected" to false)
            deviceInfoResult = mapOf("media" to false, "notifications" to true)
            calendarAccessResult = false
        }
        val h = buildAppHarness(backgroundScope, platform = platform)
        try {
            h.app.refreshPermissions()
            assertTrue(h.app.allFiles.value)
            assertFalse(h.app.screenControl.value)
            assertFalse(h.app.mediaAccess.value)
            assertTrue(h.app.notificationsAllowed.value)
            assertFalse(h.app.calendarAccess.value)
            // Cheaper than refresh(): no capabilities probe.
            assertFalse(platform.calls.contains("capabilities"))

            platform.throwAll = true
            h.app.refreshPermissions()
            assertTrue(h.app.allFiles.value)
            assertTrue(h.app.notificationsAllowed.value)
        } finally {
            h.cleanup()
        }
    }

    @Test
    fun permissionHooksDialogOnceStateSurvivesAndEventsRoute() = runTest {
        val h = buildAppHarness(backgroundScope)
        try {
            var dialog: Boolean? = null
            h.app.permDialogHook = { dialog = it }
            h.app.permDialogAnswered(true)
            assertEquals(true, dialog)
            assertNull(h.app.permDialogHook)
            h.app.permDialogAnswered(false)
            assertEquals(true, dialog)

            var fires = 0
            h.app.permStateHook = { fires++ }
            h.app.permStateChanged()
            h.app.permStateChanged()
            assertEquals(2, fires)
            assertTrue(h.platform.calls.none { it == "allFiles" })

            // Without a hook the same call re-reads the flags.
            h.app.permStateHook = null
            h.app.permStateChanged()
            runCurrent()
            assertTrue(h.platform.calls.contains("allFiles"))
            assertTrue(h.app.allFiles.value)

            // AppEvents push both native callbacks through the same routing.
            h.app.permStateHook = { fires++ }
            h.events.emit(AppEvent.PermissionsChanged)
            runCurrent()
            assertEquals(3, fires)
            h.app.permDialogHook = { dialog = it }
            h.events.emit(AppEvent.PermissionResult(false))
            runCurrent()
            assertEquals(false, dialog)
        } finally {
            h.cleanup()
        }
    }

    @Test
    fun updateSettingsClearsClassifierCacheOnlyOnRelevantChanges() = runTest {
        var classifierCalls = 0
        val gate = PermissionGate(
            classifier = ClassifierCall { _, _ ->
                classifierCalls++
                "SAFE"
            },
        )
        val h = buildAppHarness(backgroundScope, permissionGate = gate)
        try {
            val app = h.app
            val base = Settings(
                permissionMode = PermissionMode.AUTO,
                provider = "opencode",
                baseUrl = "https://a/v1",
                apiKey = "key1",
                model = "m1",
            )
            app.updateSettings(base)
            assertFalse(gate.shouldAsk(base, "ls", flaggedByPattern = false))
            assertEquals(1, classifierCalls)
            assertEquals(1, gate.cachedCount)

            // Unrelated setting: cache survives.
            app.updateSettings(base.copyWith(showToolDetails = true))
            assertEquals(1, gate.cachedCount)

            // Base URL change clears the cache.
            app.updateSettings(base.copyWith(baseUrl = "https://b/v1"))
            assertEquals(0, gate.cachedCount)

            // API key change clears the cache.
            assertFalse(gate.shouldAsk(app.settings.value, "ls", flaggedByPattern = false))
            assertEquals(1, gate.cachedCount)
            app.updateSettings(app.settings.value.copyWith(apiKey = "key2"))
            assertEquals(0, gate.cachedCount)

            // Provider change clears the cache.
            assertFalse(gate.shouldAsk(app.settings.value, "ls", flaggedByPattern = false))
            assertEquals(1, gate.cachedCount)
            app.updateSettings(app.settings.value.copyWith(provider = "groq"))
            assertEquals(0, gate.cachedCount)

            // Model change (classifier model follows model) clears the cache.
            assertFalse(gate.shouldAsk(app.settings.value, "ls", flaggedByPattern = false))
            assertEquals(1, gate.cachedCount)
            app.updateSettings(app.settings.value.copyWith(model = "m2"))
            assertEquals(0, gate.cachedCount)

            // Explicit classifierModel change clears the cache.
            assertFalse(gate.shouldAsk(app.settings.value, "ls", flaggedByPattern = false))
            assertEquals(1, gate.cachedCount)
            app.updateSettings(app.settings.value.copyWith(classifierModel = "classifier-x"))
            assertEquals(0, gate.cachedCount)
        } finally {
            h.cleanup()
        }
    }

    // ---- screen-control repair ----------------------------------------------

    @Test
    fun refreshRepairsAccessibilityOnlyAfterSustainedDisconnectAndThrottles() = runTest {
        var now = 1_000_000L
        val platform = FakeAppStatePlatform().apply {
            accessibility = mapOf("enabled" to true, "connected" to false)
        }
        val h = buildAppHarness(backgroundScope, platform = platform, nowMs = { now })
        try {
            // First observation starts the grace window; never toggle on launch
            // while MIUI may still be binding the service.
            h.app.refresh()
            assertEquals(0, platform.fixCalls)
            assertFalse(h.app.screenControl.value)

            now += 19_999L
            h.app.refresh()
            assertEquals(0, platform.fixCalls)

            now += 1L
            h.app.refresh()
            assertEquals(1, platform.fixCalls)
            assertEquals(listOf(800L), platform.sleepCalls)

            now += 20_000L
            h.app.refresh()
            assertEquals(2, platform.fixCalls)
            assertEquals(listOf(800L, 800L), platform.sleepCalls)

            now += 1L
            h.app.refresh()
            assertEquals(2, platform.fixCalls)

            platform.accessibility = mapOf("enabled" to true, "connected" to true)
            h.app.refresh()
            assertTrue(h.app.screenControl.value)
            assertEquals(2, platform.fixCalls)
        } finally {
            h.cleanup()
        }
    }

    @Test
    fun refreshDoesNotRepairAccessibilityWhileRunIsLive() = runTest {
        var now = 1_000_000L
        val platform = FakeAppStatePlatform().apply {
            accessibility = mapOf("enabled" to true, "connected" to false)
        }
        val gate = CompletableDeferred<Unit>()
        val h = buildAppHarness(
            backgroundScope,
            engine = RunEngine { _, _ -> gate.await() },
            platform = platform,
            nowMs = { now },
        )
        try {
            h.controller.send("go")
            runCurrent()
            assertTrue(h.app.running.value)
            h.app.refresh()
            assertEquals(0, platform.fixCalls)

            h.app.stop()
            runCurrent()
            assertFalse(h.app.running.value)
            now += 20_000L
            h.app.refresh()
            assertEquals(1, platform.fixCalls)
        } finally {
            h.cleanup()
        }
    }

    @Test
    fun repairScreenControlRequiresSustainedDisconnectAndThrottlesFiveSeconds() = runTest {
        var now = 5_000_000L
        val platform = FakeAppStatePlatform().apply {
            accessibility = mapOf("enabled" to true, "connected" to false)
        }
        val h = buildAppHarness(backgroundScope, platform = platform, nowMs = { now })
        try {
            // First tap only starts the grace window (never toggle while binding).
            h.app.repairScreenControl()
            assertEquals(0, platform.fixCalls)

            now += 10_000L
            h.app.repairScreenControl()
            assertEquals(1, platform.fixCalls)
            assertEquals(listOf(900L), platform.sleepCalls)

            // A stuck banner must not turn taps into a toggle loop.
            h.app.repairScreenControl()
            assertEquals(1, platform.fixCalls)
            assertEquals(1, platform.sleepCalls.size)

            now += 5_000L
            h.app.repairScreenControl()
            assertEquals(1, platform.fixCalls)

            now += 10_000L
            h.app.repairScreenControl()
            assertEquals(2, platform.fixCalls)
            assertEquals(listOf(900L, 900L), platform.sleepCalls)
        } finally {
            h.cleanup()
        }
    }

    // ---- external prompt -----------------------------------------------------

    @Test
    fun externalPromptIsHeldDismissedAndRun() = runTest {
        val histories = mutableListOf<List<ChatMessage>>()
        val platform = FakeAppStatePlatform().apply { promptResult = "external prompt" }
        val h = buildAppHarness(
            backgroundScope,
            engine = RunEngine { _, history -> histories.add(history) },
            platform = platform,
        )
        try {
            h.app.refresh()
            assertEquals("external prompt", h.app.pendingExternalPrompt.value)
            h.app.dismissExternalPrompt()
            assertNull(h.app.pendingExternalPrompt.value)
            assertTrue(histories.isEmpty())

            platform.promptResult = "external prompt 2"
            h.app.refresh()
            assertEquals("external prompt 2", h.app.pendingExternalPrompt.value)
            h.app.runExternalPrompt()
            assertNull(h.app.pendingExternalPrompt.value)
            runCurrent()
            assertEquals(1, histories.size)
            assertTrue(
                h.app.state.value.messages.any {
                    it.role == Role.USER && it.text == "external prompt 2"
                },
            )
        } finally {
            h.cleanup()
        }
    }

    @Test
    fun externalPromptIsHeldWhileARunIsLive() = runTest {
        val gate = CompletableDeferred<Unit>()
        val histories = mutableListOf<List<ChatMessage>>()
        val platform = FakeAppStatePlatform()
        val h = buildAppHarness(
            backgroundScope,
            engine = RunEngine { _, history ->
                histories.add(history)
                gate.await()
            },
            platform = platform,
        )
        try {
            h.controller.send("busy")
            runCurrent()
            platform.promptResult = "held prompt"
            h.app.refresh()
            assertEquals("held prompt", h.app.pendingExternalPrompt.value)
            assertEquals(1, histories.size)
            assertTrue(h.app.running.value)
            h.app.dismissExternalPrompt()
            assertNull(h.app.pendingExternalPrompt.value)
        } finally {
            h.cleanup()
        }
    }

    // ---- edit / retry --------------------------------------------------------

    @Test
    fun editMessageRewritesTranscriptAndRunsAgain() = runTest {
        val histories = mutableListOf<List<ChatMessage>>()
        var counter = 0
        val h = buildAppHarness(
            backgroundScope,
            engine = RunEngine { hooks, history ->
                histories.add(history)
                counter++
                hooks.append(
                    ChatMessage(id = "a$counter", role = Role.ASSISTANT, text = "answer $counter"),
                )
            },
        )
        try {
            val app = h.app
            app.send("original")
            runCurrent()
            assertEquals(listOf("original", "answer 1"), app.state.value.messages.map { it.text })
            val userId = app.state.value.messages.first { it.role == Role.USER }.id

            // Blank edit is a no-op.
            app.editMessage(userId, "   ")
            runCurrent()
            assertEquals(1, histories.size)

            app.editMessage(userId, "  edited  ")
            runCurrent()
            val messages = app.state.value.messages
            assertEquals(listOf(Role.USER, Role.ASSISTANT), messages.map { it.role })
            assertTrue(messages[0].edited)
            assertEquals("edited", messages[0].text)
            assertEquals(userId, messages[0].id)
            assertEquals(2, histories.size)
            assertEquals(listOf("edited"), histories[1].map { it.text })
            assertEquals("answer 2", messages[1].text)
        } finally {
            h.cleanup()
        }
    }

    @Test
    fun editMessageWhileRunningQueuesInstead() = runTest {
        val histories = mutableListOf<List<ChatMessage>>()
        val gate = CompletableDeferred<Unit>()
        val h = buildAppHarness(
            backgroundScope,
            engine = RunEngine { _, history ->
                histories.add(history)
                if (histories.size == 1) gate.await()
            },
        )
        try {
            val app = h.app
            app.send("first")
            runCurrent()
            app.editMessage("whatever", "queued edit")
            runCurrent()
            assertEquals(listOf("queued edit"), app.queued.value.map { it.text })
            assertEquals(1, histories.size)

            gate.complete(Unit)
            runCurrent()
            assertEquals(2, histories.size)
            assertEquals("queued edit", histories[1].last().text)
            assertTrue(
                app.state.value.messages.any {
                    it.role == Role.USER && it.text == "queued edit"
                },
            )
        } finally {
            h.cleanup()
        }
    }

    @Test
    fun retryLastDropsTrailingNonUserMessagesAndReruns() = runTest {
        val histories = mutableListOf<List<ChatMessage>>()
        var counter = 0
        val h = buildAppHarness(
            backgroundScope,
            engine = RunEngine { hooks, history ->
                histories.add(history)
                counter++
                hooks.append(
                    ChatMessage(id = "a$counter", role = Role.ASSISTANT, text = "reply $counter"),
                )
            },
        )
        try {
            val app = h.app
            app.send("question")
            runCurrent()
            assertEquals(listOf("question", "reply 1"), app.state.value.messages.map { it.text })

            app.retryLast()
            runCurrent()
            assertEquals(2, histories.size)
            assertEquals(listOf(Role.USER), histories[1].map { it.role })
            assertEquals(listOf("question", "reply 2"), app.state.value.messages.map { it.text })
        } finally {
            h.cleanup()
        }
    }

    @Test
    fun retryLastIsIgnoredWhileRunning() = runTest {
        val histories = mutableListOf<List<ChatMessage>>()
        val gate = CompletableDeferred<Unit>()
        val h = buildAppHarness(
            backgroundScope,
            engine = RunEngine { _, history ->
                histories.add(history)
                gate.await()
            },
        )
        try {
            val app = h.app
            app.send("question")
            runCurrent()
            app.retryLast()
            runCurrent()
            assertEquals(1, histories.size)
            assertTrue(app.running.value)
        } finally {
            h.cleanup()
        }
    }

    // ---- thread deletion -----------------------------------------------------

    @Test
    fun deleteThreadRemovesFileQueueAndCancelsItsLiveRun() = runTest {
        val gate = CompletableDeferred<Unit>()
        val h = buildAppHarness(
            backgroundScope,
            engine = RunEngine { hooks, _ ->
                hooks.append(
                    ChatMessage(
                        id = "rowA",
                        role = Role.TOOL,
                        toolName = "run_command",
                        toolArgs = """{"command": "sleep 30"}""",
                        text = "running...",
                    ),
                )
                gate.await()
            },
        )
        try {
            val app = h.app
            app.send("run in A")
            runCurrent()
            val threadA = app.state.value.threadId
            assertTrue(h.threads.file(threadA).exists())
            app.queue("for the dying thread")
            runCurrent()

            app.newChat()
            runCurrent()
            val threadB = app.state.value.threadId
            app.queue("for this thread")
            runCurrent()

            app.deleteThread(threadA)
            runCurrent()

            assertEquals(listOf("for this thread"), app.queued.value.map { it.text })
            assertFalse(h.threads.file(threadA).exists())
            assertFalse(app.running.value)
            assertEquals(threadB, app.state.value.threadId)
            assertEquals(1, h.runService.stopCalls)

            // Deleting the current thread switches to a fresh one and clears
            // its own queued entries.
            app.deleteThread(threadB)
            runCurrent()
            assertTrue(app.state.value.threadId != threadB)
            assertTrue(app.queued.value.isEmpty())
        } finally {
            h.cleanup()
        }
    }
}
