// Kotlin - ScriptedChatE2eTest.kt - instrumentation E2E: scripted mock LLM → chat
//
// Runs on a device/emulator under `connectedDebugAndroidTest`. Starts the
// shared FakeLlmServer in-process on 127.0.0.1 and points the application-
// scoped RunController at it through the test-only endpoint seam.
package com.mobileagent

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import com.mobileagent.agent.AppState
import com.mobileagent.agent.RunController
import com.mobileagent.app.MobileAgentApp
import com.mobileagent.model.Settings
import com.mobileagent.support.FakeLlmServer
import com.mobileagent.support.ScriptedTurn
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test

class ScriptedChatE2eTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private lateinit var server: FakeLlmServer
    private var originalSettings: Settings? = null
    private var appState: AppState? = null
    private var controller: RunController? = null

    @Before
    fun setUp() {
        server = FakeLlmServer()
        server.start()
    }

    @After
    fun tearDown() {
        try {
            controller?.clearLlmEndpointOverrideForTests()
        } catch (_: Throwable) {
        }
        try {
            val saved = originalSettings
            val state = appState
            if (saved != null && state != null) {
                runBlocking { state.controller.updateSettings(saved) }
            }
        } catch (_: Throwable) {
        }
        server.close()
    }

    @Test
    fun scriptedStreamedReplyAppearsInTheTranscript() {
        val app = ApplicationProvider.getApplicationContext<MobileAgentApp>()
        val controller = app.container.runController
        val appState = app.container.appState
        this.controller = controller
        this.appState = appState
        val release = java.util.concurrent.CountDownLatch(1)
        server.queue.add(
            ScriptedTurn(
                text = "Hello from the scripted model.",
                stream = true,
                // Held open until the running Stop control has rendered, so a
                // slow emulator frame stall cannot race the reply.
                holdBeforeHeaders = release,
            ),
        )
        // Test-only seam (null in production): fixed model id + fake key.
        controller.overrideLlmEndpointForTests(server.baseUrl, "fake-model", "fake-key")
        composeRule.waitUntil(10_000) { controller.loaded.value }
        // Fresh installs open on the setup gate until onboarded.
        originalSettings = appState.settings.value
        runBlocking {
            appState.updateSettings(appState.settings.value.copyWith(onboarded = true))
        }
        appState.newChat()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("chat_input").performTextInput("hi")
        composeRule.onNodeWithContentDescription("Send message").performClick()

        // While the held scripted turn is pending, Stop replaces Send.
        composeRule.waitUntil(60_000) {
            composeRule.onAllNodesWithTag("stop_button").fetchSemanticsNodes().isNotEmpty()
        }
        release.countDown()
        composeRule.waitUntil(60_000) {
            composeRule.onAllNodesWithText("Hello from the scripted model.")
                .fetchSemanticsNodes().isNotEmpty()
        }
        // The top bar shows the thread title too (Dart parity: "hi"), so scope
        // the message assertion to the transcript list.
        composeRule.onNode(hasText("hi") and hasAnyAncestor(hasTestTag("message_list")))
            .assertIsDisplayed()
        composeRule.onNodeWithTag("message_list").assertIsDisplayed()
        composeRule.waitUntil(60_000) {
            composeRule.onAllNodesWithTag("audio_mode_button").fetchSemanticsNodes().isNotEmpty()
        }
    }
}
