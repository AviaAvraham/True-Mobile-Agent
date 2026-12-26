// Kotlin - TermuxBackgroundE2eTest.kt - Phase 8b instrumentation E2E: real
// Termux RUN_COMMAND bridge through the app's streamed `run_command` tool.
//   1. A streamed sleeping command detaches (AppState.backgroundCommand = the
//      UI's Move to background): the run continues to its reply at once and
//      the "[background command] <title> finished, exit 0" note lands later
//      from Termux's completion broadcast.
//   2. Late TermuxOutput/TermuxDone events after Stop do not resurrect the
//      stopped command row or add a completion note.
// Skips cleanly when Termux is not installed, RUN_COMMAND is not granted, or
// the Termux probe command does not answer (allow-external-apps not set).
package com.mobileagent

import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.mobileagent.app.AppEvent
import com.mobileagent.model.Role
import com.mobileagent.model.isBackgroundedText
import com.mobileagent.support.A11yTestSupport
import com.mobileagent.support.AppHarness
import com.mobileagent.support.ScreenshotOnFailureRule
import com.mobileagent.support.scriptedToolCall
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TermuxBackgroundE2eTest {

    @get:Rule(order = 0)
    val screenshotRule = ScreenshotOnFailureRule()

    @get:Rule(order = 1)
    val composeRule = createAndroidComposeRule<MainActivity>()

    private lateinit var harness: AppHarness

    private val app get() = harness.app
    private val appState get() = harness.appState
    private val facade get() = harness.app.container.facade

    @Before
    fun setUp() {
        harness = AppHarness(composeRule)
        harness.start()
        harness.prepareChat()

        Assume.assumeTrue(
            "SKIPPED: com.termux is not installed (TermuxBackgroundE2eTest needs Termux " +
                "with allow-external-apps=true)",
            A11yTestSupport.packageInstalled(app, "com.termux"),
        )
        Assume.assumeTrue(
            "SKIPPED: com.termux.permission.RUN_COMMAND is not granted to ${app.packageName}",
            A11yTestSupport.permissionGranted(app, "com.termux.permission.RUN_COMMAND"),
        )
        val probe = runBlocking { facade.runCommand("echo mobile-agent-e2e-probe", timeoutSec = 5) }
        if (probe["ok"] != true) {
            val err = probe["error"]?.toString() ?: probe.toString()
            println("Termux RUN_COMMAND probe failed: $err")
            Assume.assumeTrue("SKIPPED: Termux RUN_COMMAND not ready ($err)", false)
        }
    }

    @After
    fun tearDown() {
        harness.close()
    }

    @Test
    fun streamedRunCommandDetachesAndCompletionNoteLandsLater() {
        val title = "Background sleep test"
        val command = "echo TERMUX_START; sleep 8; echo TERMUX_END"
        harness.queueTurn(
            text = null,
            toolCalls = listOf(
                scriptedToolCall(
                    "run_command",
                    buildJsonObject {
                        put("command", command)
                        put("title", title)
                        put("timeout_s", 60)
                    }.toString(),
                ),
            ),
        )
        harness.queueTurn(text = "Command is running in the background.", stream = false)
        harness.sendPrompt("run a slow command in Termux")
        // run_command in MANUAL mode asks: approve the in-app confirmation.
        harness.waitForTag("dialog_allow", 20_000)
        harness.clickTag("dialog_allow")

        composeRule.waitUntil(30_000) { appState.commandJobs.value.any { it.jobId != null } }
        val row = appState.commandJobs.value.first { it.jobId != null }
        val jobId = row.jobId!!
        println("Termux streamed job $jobId started (row=${row.rowId}, title=${row.title})")

        // Move to background: RunController.backgroundCommand completes the
        // detach slot and calls facade.detachCommand(jobId).
        appState.backgroundCommand(jobId)

        // The moved-to-background state lands on the command row at once; the
        // tool's ack text is then replaced by the live output tail as chunks
        // arrive, so the row must show the backgrounded marker.
        composeRule.waitUntil(10_000) {
            appState.state.value.messages.any {
                it.role == Role.TOOL && isBackgroundedText(it.text)
            }
        }
        harness.waitForAssistantText("Command is running in the background.", timeoutMs = 30_000)
        harness.waitForSendIdle(30_000)

        // Termux's completion broadcast later lands as the background note.
        val note = "[background command] $title finished, exit 0"
        composeRule.waitUntil(45_000) {
            appState.state.value.messages.any {
                it.role == Role.ASSISTANT && it.text.contains(note)
            }
        }
        composeRule.waitUntil(10_000) {
            appState.commandJobs.value.none { it.jobId == jobId }
        }
        println("detached job $jobId finished; '$note' landed in the transcript")
    }

    @Test
    fun lateTermuxEventsAfterStopDoNotResurrectTheCommandRow() {
        val title = "Late event test"
        harness.queueTurn(
            text = null,
            toolCalls = listOf(
                scriptedToolCall(
                    "run_command",
                    buildJsonObject {
                        put("command", "echo LATE_START; sleep 15")
                        put("title", title)
                        put("timeout_s", 60)
                    }.toString(),
                ),
            ),
        )
        harness.sendPrompt("start a long command then stop")
        harness.waitForTag("dialog_allow", 20_000)
        harness.clickTag("dialog_allow")

        composeRule.waitUntil(30_000) { appState.commandJobs.value.any { it.jobId != null } }
        val jobId = appState.commandJobs.value.first { it.jobId != null }.jobId!!
        harness.waitForTag("stop_button", 10_000)
        harness.stopRun(20_000)
        composeRule.waitUntil(10_000) {
            appState.commandJobs.value.any { it.jobId == jobId && it.stopped }
        }
        val idsBefore = appState.state.value.messages.map { it.id }

        // Late pushes for the stopped job (what TermuxBridge's poller/deliver
        // would emit): neither may change the transcript or re-add the row.
        val events = app.container.events
        events.emit(AppEvent.TermuxOutput(jobId, "late output\n", mapOf("jobId" to jobId)))
        events.emit(
            AppEvent.TermuxDone(
                jobId,
                mapOf("jobId" to jobId, "ok" to true, "exit_code" to 0, "title" to title),
            ),
        )
        // onTermuxDone removes the slot even for a stopped job: wait for that
        // (the publish happens in the same synchronized block as the ignore).
        composeRule.waitUntil(10_000) {
            appState.commandJobs.value.none { it.jobId == jobId }
        }
        assertEquals(
            "late Termux events must not add or change transcript rows",
            idsBefore,
            appState.state.value.messages.map { it.id },
        )
        assertTrue(
            "no background completion note for a stopped job",
            appState.state.value.messages.none { it.text.contains("[background command]") },
        )
        println("late TermuxOutput/TermuxDone for stopped job $jobId ignored")
    }
}
