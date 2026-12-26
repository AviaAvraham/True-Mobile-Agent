// Kotlin - ui/ReturnToChatTest.kt - return-to-chat modes, tool hints, post-run
// reconciliation, background toast formatting/suppression, and Behaviour UI.
package com.mobileagent.ui

import android.os.Looper
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.mobileagent.agent.AppHarness
import com.mobileagent.agent.RunController
import com.mobileagent.agent.RunEngine
import com.mobileagent.agent.buildAppHarness
import com.mobileagent.agent.formatBackgroundToast
import com.mobileagent.app.AppEvent
import com.mobileagent.model.ReturnToChatMode
import com.mobileagent.model.RuntimeConfig
import com.mobileagent.model.Secrets
import com.mobileagent.model.Settings
import com.mobileagent.support.FakeLlmServer
import com.mobileagent.support.ScriptedTurn
import com.mobileagent.support.scriptedToolCall
import com.mobileagent.tools.FakeToolPlatform
import com.mobileagent.tools.ToolRegistry
import com.mobileagent.tools.argsOf
import com.mobileagent.tools.buildTools
import com.mobileagent.tools.testCtx
import com.mobileagent.tools.tool
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w480dp-h1600dp-mdpi")
class ReturnToChatTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private lateinit var scope: CoroutineScope
    private lateinit var server: FakeLlmServer
    private val harnesses = mutableListOf<AppHarness>()
    private val originalSecrets: Secrets = Settings.secrets

    @Before
    fun setUp() {
        Settings.secrets = Secrets()
        ShadowToast.reset()
        appOrientation.setter = {}
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        server = FakeLlmServer().also { it.start() }
    }

    @After
    fun tearDown() {
        server.close()
        scope.cancel()
        Settings.secrets = originalSecrets
        ShadowToast.reset()
        appOrientation.setter = null
        appOrientation.reset()
        AppRouteObserver.resetForTests()
        harnesses.forEach { it.cleanup() }
        harnesses.clear()
    }

    @Test
    fun returnToChatModeResolvesHintsAndFailures() {
        assertTrue(ReturnToChatMode.AUTO.shouldBringToFront())
        assertTrue(ReturnToChatMode.AUTO.shouldBringToFront(agentHint = true))
        assertFalse(ReturnToChatMode.AUTO.shouldBringToFront(agentHint = false))
        assertTrue(ReturnToChatMode.ALWAYS.shouldBringToFront(agentHint = false))
        assertFalse(ReturnToChatMode.NEVER.shouldBringToFront(agentHint = true))
        assertTrue(ReturnToChatMode.AUTO.shouldBringToFront(agentHint = false, failed = true))
        assertTrue(ReturnToChatMode.NEVER.shouldBringToFront(agentHint = false, failed = true))
    }

    @Test
    fun settingsRoundTripAndRuntimeConfigPreservesUserChoice() {
        assertEquals(ReturnToChatMode.AUTO, Settings().returnToChatMode)
        assertEquals(ReturnToChatMode.AUTO, ReturnToChatMode.fromWire(null))
        assertEquals(ReturnToChatMode.AUTO, ReturnToChatMode.fromWire("bogus"))

        val saved = Settings(returnToChatMode = ReturnToChatMode.NEVER)
        val roundTripped = Settings.fromJsonString(saved.toJsonString())
        assertEquals(ReturnToChatMode.NEVER, roundTripped.returnToChatMode)
        assertEquals(
            ReturnToChatMode.ALWAYS,
            roundTripped.copyWith(returnToChatMode = ReturnToChatMode.ALWAYS).returnToChatMode,
        )

        val applied = RuntimeConfig.apply(
            saved,
            mapOf("returnToChatMode" to JsonPrimitive("always"), "stream" to JsonPrimitive(false)),
        )
        assertEquals(ReturnToChatMode.NEVER, applied.returnToChatMode)
        assertFalse(applied.stream)
    }

    @Test
    fun formatBackgroundToastStripsMarkdownAndCapsLength() {
        val raw = "## Done\n- **Sent** message to [Alice](https://example.com) with `__init__` and `a * b`!\n```\nignored\n```"
        assertEquals("Done Sent message to Alice with __init__ and a * b!", formatBackgroundToast(raw))

        val capped = formatBackgroundToast("a".repeat(200), maxChars = 40)
        assertEquals(40, capped.length)
        assertTrue(capped.endsWith("…"))
    }

    @Test
    fun stopScreenControlRespectsModeAndActiveSessionState() = runBlocking {
        val startTool = tool("start_screen_control")
        val stopTool = tool("stop_screen_control")
        val platform = FakeToolPlatform()
        val ctx = testCtx(
            storageRoot = "/tmp",
            settings = Settings(returnToChatMode = ReturnToChatMode.AUTO),
            platform = platform,
        )

        // Calling stop without an active session must not mark stayedInApp.
        assertEquals("Screen control stopped.", stopTool.run(argsOf("return_to_chat" to false), ctx).content)
        assertFalse(ctx.stayedInApp)

        // Active session + AUTO + return_to_chat=false stays in app and nudges short reply.
        startTool.run(argsOf(), ctx)
        assertTrue(ctx.hadScreenSession)
        assertTrue(stopTool.run(argsOf("return_to_chat" to false), ctx).content.contains("staying in current app"))
        assertTrue(ctx.stayedInApp)

        // Starting another session resets stayedInApp; ALWAYS overrides return_to_chat=false.
        ctx.settings = ctx.settings.copyWith(returnToChatMode = ReturnToChatMode.ALWAYS)
        startTool.run(argsOf(), ctx)
        assertFalse(ctx.stayedInApp)
        assertEquals("Screen control stopped.", stopTool.run(argsOf("return_to_chat" to false), ctx).content)
        assertFalse(ctx.stayedInApp)

        // NEVER overrides return_to_chat=true.
        ctx.settings = ctx.settings.copyWith(returnToChatMode = ReturnToChatMode.NEVER)
        startTool.run(argsOf(), ctx)
        stopTool.run(argsOf("return_to_chat" to true), ctx)
        assertTrue(ctx.stayedInApp)
        assertEquals(listOf(false, false, true, false), platform.stopBringToFrontCalls)
    }

    @Test
    fun toastRespectsOnlyIfBackgroundAndLongDuration() = runBlocking {
        val h = harness()
        h.events.setForeground(true)
        h.facade.toast("Suppressed", long = true, onlyIfBackground = true)
        assertNull(ShadowToast.getLatestToast())

        h.events.setForeground(false)
        h.facade.toast("Shown in background", long = true, onlyIfBackground = true)
        assertEquals("Shown in background", ShadowToast.getTextOfLatestToast())
        assertEquals(Toast.LENGTH_LONG, ShadowToast.getLatestToast().duration)
    }

    @Test
    fun stayingInTargetAppShowsFormattedBackgroundToastOnlyWhenBackgrounded() = runBlocking {
        val h = harness(inForeground = false)
        enqueueCall("start_screen_control")
        enqueueCall("stop_screen_control", """{"return_to_chat":false}""")
        server.queue.add(ScriptedTurn(text = "**Sent** the WhatsApp reply."))

        assertTrue(h.controller.send("Reply ok to Dan"))
        awaitIdle(h.controller)

        assertEquals(listOf(false, false), h.ui.stopBringToFrontCalls)
        assertFalse(h.ui.calls.contains("bringToFront"))
        assertEquals("Sent the WhatsApp reply.", ShadowToast.getTextOfLatestToast())

        // Same flow while already in foreground suppresses the redundant toast.
        ShadowToast.reset()
        h.events.setForeground(true)
        enqueueCall("start_screen_control")
        enqueueCall("stop_screen_control", """{"return_to_chat":false}""")
        server.queue.add(ScriptedTurn(text = "Toggled Wi-Fi."))

        assertTrue(h.controller.send("Toggle Wi-Fi"))
        awaitIdle(h.controller)
        assertNull(ShadowToast.getLatestToast())
    }

    @Test
    fun chatOnlyRunInNeverModeDoesNotShowBackgroundToast() = runBlocking {
        val h = harness(mode = ReturnToChatMode.NEVER, inForeground = false)
        server.queue.add(ScriptedTurn(text = "2 + 2 is 4."))

        assertTrue(h.controller.send("What is 2 + 2?"))
        awaitIdle(h.controller)
        assertNull(ShadowToast.getLatestToast())
    }

    @Test
    fun unclosedSessionReconcilesAccordingToMode() = runBlocking {
        val h = harness(mode = ReturnToChatMode.NEVER, inForeground = false)
        enqueueCall("start_screen_control")
        server.queue.add(ScriptedTurn(text = "Opened Spotify."))

        assertTrue(h.controller.send("Open Spotify"))
        awaitIdle(h.controller)
        assertEquals(listOf(false), h.ui.stopBringToFrontCalls)
        assertEquals("Opened Spotify.", ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun postStopLlmFailureForcesReturnToChatAndSuppressesToast() = runBlocking {
        val h = harness(inForeground = false)
        enqueueCall("start_screen_control")
        enqueueCall("stop_screen_control", """{"return_to_chat":false}""")
        server.queue.add(ScriptedTurn(status = 500, body = """{"error":"boom"}"""))

        assertTrue(h.controller.send("Send message"))
        awaitIdle(h.controller)
        assertEquals(listOf(false, true), h.ui.stopBringToFrontCalls)
        assertTrue(h.ui.calls.contains("bringToFront"))
        assertNull(ShadowToast.getLatestToast())
    }

    @Test
    fun stepLimitAndUserStopForceReturnToChatWithoutToast() = runBlocking {
        val h = harness(mode = ReturnToChatMode.NEVER, maxSteps = 1, inForeground = false)
        enqueueCall("start_screen_control")
        assertTrue(h.controller.send("Do long screen task"))
        awaitIdle(h.controller)
        assertEquals(listOf(true), h.ui.stopBringToFrontCalls)
        assertNull(ShadowToast.getLatestToast())

        val gate = CompletableDeferred<Unit>()
        val stoppable = harness(engine = RunEngine { _, _ -> gate.await() })
        assertTrue(stoppable.controller.send("Hold"))
        stoppable.events.emit(AppEvent.ControlStopped)
        awaitIdle(stoppable.controller)
        assertTrue(stoppable.ui.stopBringToFrontCalls.contains(true))
        assertTrue(stoppable.ui.calls.contains("bringToFront"))
    }

    @Test
    fun emptyFinalReplyDoesNotToastStalePriorMessageAndQueuedFollowUpIsSurfaced() = runBlocking {
        val h = harness(inForeground = false)
        // Earlier conversation turn with a non-empty reply.
        server.queue.add(ScriptedTurn(text = "Old reply from five minutes ago."))
        assertTrue(h.controller.send("Hi"))
        awaitIdle(h.controller)
        ShadowToast.reset()

        // Screen run ends with an empty final message: must NOT toast the old reply.
        enqueueCall("start_screen_control")
        enqueueCall("stop_screen_control", """{"return_to_chat":false}""")
        server.queue.add(ScriptedTurn(text = ""))
        assertTrue(h.controller.send("Toggle Wi-Fi"))
        awaitIdle(h.controller)
        assertNull(ShadowToast.getLatestToast())

        // Queued chat-only follow-up drained right after staying in target app surfaces its reply:
        // in NEVER mode via background toast, in AUTO mode by bringing chat forward.
        h.controller.updateSettings(Settings(returnToChatMode = ReturnToChatMode.NEVER))
        val before = server.requests.size
        val holdFinal = java.util.concurrent.CountDownLatch(1)
        enqueueCall("start_screen_control")
        enqueueCall("stop_screen_control", """{"return_to_chat":false}""")
        server.queue.add(ScriptedTurn(text = "Action done.", holdBeforeHeaders = holdFinal))
        server.queue.add(ScriptedTurn(text = "Queued answer."))
        assertTrue(h.controller.send("First"))
        // Queue a follow-up once the final turn starts (after the tool batch) so drainQueue runs it next.
        withTimeout(5_000) {
            while (server.requests.size < before + 3) {
                shadowOf(Looper.getMainLooper()).idle()
                delay(5)
            }
        }
        h.controller.queue("Second")
        holdFinal.countDown()
        awaitIdle(h.controller)
        assertEquals("Queued answer.", ShadowToast.getTextOfLatestToast())
    }

    @Test
    fun settingsBehaviourSelectsAndRestoresReturnToChatMode() {
        val h = settingsHarness(scope, settings = Settings(onboarded = true)).also(harnesses::add)
        composeRule.showSettings(h.app)
        composeRule.openCategory("category_behaviour")

        composeRule.onNodeWithText("Return to chat").assertIsDisplayed()
        assertEquals(ReturnToChatMode.AUTO.detail, composeRule.nodeText("settings_return_to_chat_detail"))

        composeRule.onNodeWithTag("return_chip_never").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.waitUntil(3_000) { h.app.settings.value.returnToChatMode == ReturnToChatMode.NEVER }
        assertEquals(ReturnToChatMode.NEVER.detail, composeRule.nodeText("settings_return_to_chat_detail"))

        composeRule.onNodeWithContentDescription("Back").performClick()
        composeRule.waitForIdle()
        composeRule.openCategory("category_about")
        composeRule.onNodeWithTag("settings_restore_defaults").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("restore_confirm").performClick()
        composeRule.waitForIdle()
        composeRule.waitUntil(3_000) { h.app.settings.value.returnToChatMode == ReturnToChatMode.AUTO }
    }

    private suspend fun harness(
        mode: ReturnToChatMode = ReturnToChatMode.AUTO,
        maxSteps: Int = 0,
        inForeground: Boolean = true,
        engine: RunEngine? = null,
    ): AppHarness = buildAppHarness(
        scope = scope,
        engine = engine,
        tools = ToolRegistry(buildTools()),
        mainDispatcher = Dispatchers.Main.immediate,
    ).also { h ->
        harnesses.add(h)
        h.controller.overrideLlmEndpointForTests(server.baseUrl)
        h.controller.updateSettings(Settings(returnToChatMode = mode, maxSteps = maxSteps))
        h.events.setForeground(inForeground)
    }

    private fun enqueueCall(name: String, args: String = "{}") {
        server.queue.add(ScriptedTurn(toolCalls = listOf(scriptedToolCall(name = name, arguments = args))))
    }

    private suspend fun awaitIdle(controller: RunController) {
        val mainLooper = shadowOf(Looper.getMainLooper())
        withTimeout(5_000) {
            while (controller.running.value) {
                mainLooper.idle()
                delay(10)
            }
            mainLooper.idle()
        }
    }
}
