// Kotlin - ui/RunScopeWidgetTest.kt - ported from test/run_scope_test.dart
// A run in another thread paints no status row or Stop button on the idle chat.
package com.mobileagent.ui

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import com.mobileagent.agent.RunEngine
import com.mobileagent.agent.buildAppHarness
import com.mobileagent.model.ChatMessage
import com.mobileagent.model.ChatThread
import com.mobileagent.model.Role
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w480dp-h800dp-mdpi")
class RunScopeWidgetTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun aRunInAnotherThreadPaintsNoStatusOrStopButton() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val gate = CompletableDeferred<Unit>()
        val harness = buildAppHarness(
            scope = scope,
            engine = RunEngine { hooks, _ ->
                hooks.setStatus("thinking")
                gate.await()
            },
            modelsLoader = { emptyList() },
        )
        try {
            runBlocking {
                harness.threads.save(
                    ChatThread(
                        id = "idle-thread",
                        title = "Idle chat",
                        messages = mutableListOf(
                            ChatMessage(id = "idle-m1", role = Role.USER, text = "idle history"),
                        ),
                    ),
                )
            }
            runBlocking { harness.app.send("hello from thread A") }
            assertTrue(harness.app.running.value)
            assertTrue(harness.app.state.value.viewingRun)

            composeRule.setContent {
                CompositionLocalProvider(LocalUiBridge provides UiBridge()) {
                    TestHarness { ChatScreen(appState = harness.app) }
                }
            }
            composeRule.waitForIdle()

            // Viewing the owning thread: live status row and Stop button show.
            composeRule.onNodeWithText("thinking").assertIsDisplayed()
            composeRule.onNodeWithTag("stop_button").assertExists()
            composeRule.onAllNodesWithTag("message_user").assertCountEquals(1)

            // Switch to the idle chat while the run keeps going in thread A.
            harness.app.openThread("idle-thread")
            composeRule.waitForIdle()

            composeRule.onNodeWithText("idle history").assertIsDisplayed()
            composeRule.onAllNodesWithText("thinking").assertCountEquals(0)
            composeRule.onAllNodesWithTag("stop_button").assertCountEquals(0)
            composeRule.onNodeWithTag("audio_mode_button").assertExists()
            assertTrue(harness.app.running.value)
            assertFalse(harness.app.state.value.viewingRun)
            assertEquals("idle-thread", harness.app.state.value.threadId)

            harness.app.stop()
            gate.complete(Unit)
            composeRule.waitForIdle()
        } finally {
            scope.cancel()
            harness.cleanup()
        }
    }
}
