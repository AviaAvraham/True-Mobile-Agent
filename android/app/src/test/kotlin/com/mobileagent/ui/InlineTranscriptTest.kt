// Kotlin - ui/InlineTranscriptTest.kt - ported from test/inline_transcript_test.dart
// (5 pure + 8 widget cases) plus activity-presentation style checks.
package com.mobileagent.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.mobileagent.model.ChatMessage
import com.mobileagent.model.Role as MsgRole
import com.mobileagent.model.formatElapsed
import com.mobileagent.ui.theme.AppPalette
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w480dp-h800dp-mdpi")
class InlineTranscriptTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Before
    fun setUp() {
        TurnPanelState.clearForTests()
    }

    private fun assistant(
        id: String = "a1",
        text: String = "",
        reasoning: String = "",
        streaming: Boolean = false,
    ) = ChatMessage(
        id = id,
        role = MsgRole.ASSISTANT,
        text = text,
        reasoning = reasoning,
        streaming = streaming,
    )

    private fun user(id: String, text: String) =
        ChatMessage(id = id, role = MsgRole.USER, text = text)

    private fun assistantTool(id: String) = toolRow(id, text = "RESULT-42")

    // ---- pure cases ---------------------------------------------------------

    @Test
    fun formatTokensCompactsUpTheMagnitudes() {
        assertEquals("0", formatTokens(0))
        assertEquals("999", formatTokens(999))
        assertEquals("1k", formatTokens(1000))
        assertEquals("4.2k", formatTokens(4200))
        assertEquals("12.5k", formatTokens(12500))
        assertEquals("1.3M", formatTokens(1300000))
        assertEquals("4M", formatTokens(4000000))
        assertEquals("12.3M", formatTokens(12345678))
    }

    @Test
    fun toolGroupLineCountsSingularsAndFailedSuffix() {
        assertEquals("5 commands", toolGroupLine(commands = 5))
        assertEquals("1 command, 1 tool", toolGroupLine(commands = 1, tools = 1))
        assertEquals("2 tools · 1 failed", toolGroupLine(tools = 2, failed = 1))
        assertEquals("1 tool", toolGroupLine(tools = 1))
        assertEquals("", toolGroupLine())
    }

    @Test
    fun splitTranscriptInterleavesEntriesInTranscriptOrder() {
        val messages = listOf(
            user("u1", "go"),
            assistant(id = "a1", reasoning = "r1", text = "first"),
            toolRow("t1"),
            toolRow("t2", name = "run_command", args = SHELL_ARGS),
            assistant(id = "a2", reasoning = "r2", text = "second"),
            user("u2", "again"),
            assistant(id = "a3", text = "done"),
            ChatMessage(id = "s1", role = MsgRole.SYSTEM, text = "ignored"),
        )
        val entries = splitTranscript(messages)
        assertEquals(
            listOf(
                TranscriptEntryKind.USER,
                TranscriptEntryKind.THINKING,
                TranscriptEntryKind.BODY,
                TranscriptEntryKind.TOOLS,
                TranscriptEntryKind.THINKING,
                TranscriptEntryKind.BODY,
                TranscriptEntryKind.USER,
                TranscriptEntryKind.BODY,
            ),
            entries.map { it.kind },
        )
        assertEquals("u1", entries[0].message?.id)
        assertEquals("a1", entries[1].message?.id)
        assertEquals(listOf("t1", "t2"), entries[3].tools.map { it.id })
        assertFalse(entries[2].isLastBodyOfTurn)
        assertTrue(entries[5].isLastBodyOfTurn)
        assertEquals("first\n\nsecond", entries[5].turnText)
        assertTrue(entries[7].isLastBodyOfTurn)
        assertEquals("done", entries[7].turnText)
    }

    @Test
    fun splitTranscriptKeepsLastBodyAndTurnTextWhenBackgroundNoteOrImageTrails() {
        val entries = splitTranscript(
            listOf(
                user("u1", "build"),
                assistant(id = "a1", text = "Starting build."),
                toolRow("t1"),
                assistant(id = "a2", text = "Build succeeded."),
                assistant(id = "bg1", text = "[background command] job 9 exited 0"),
                user("u2", "screenshot"),
                assistant(id = "a3", text = "Captured screen:"),
                ChatMessage(
                    id = "a4",
                    role = MsgRole.ASSISTANT,
                    text = "",
                    images = listOf(com.mobileagent.model.Attachment(base64 = "", label = "shot.png")),
                ),
            ),
        )
        val bodies = entries.filter { it.kind == TranscriptEntryKind.BODY }
        val byId = bodies.associateBy { it.id }

        assertFalse(byId.getValue("a1").isLastBodyOfTurn)
        assertTrue("a2 must keep last-body status despite trailing app note", byId.getValue("a2").isLastBodyOfTurn)
        assertEquals("Starting build.\n\nBuild succeeded.", byId.getValue("a2").turnText)
        assertFalse("background note must never steal last-body status", byId.getValue("bg1").isLastBodyOfTurn)

        assertFalse(byId.getValue("a3").isLastBodyOfTurn)
        assertTrue("trailing image bubble is the turn tail", byId.getValue("a4").isLastBodyOfTurn)
        assertEquals("Captured screen:", byId.getValue("a4").turnText)
    }

    @Test
    fun splitTranscriptGroupsOnlyConsecutiveCalls() {
        val entries = splitTranscript(
            listOf(
                user("u1", "go"),
                assistant(id = "a1"),
                toolRow("t1"),
                assistant(id = "a2", text = "middle"),
                toolRow("t2"),
                assistant(id = "a3", text = "end"),
            ),
        )
        val groups = entries.filter { it.kind == TranscriptEntryKind.TOOLS }
        assertEquals(2, groups.size)
        assertEquals(listOf("t1"), groups[0].tools.map { it.id })
        assertEquals(listOf("t2"), groups[1].tools.map { it.id })
    }

    @Test
    fun toolActivitiesPreviewsTruncateAtAFixedCharacterBudget() {
        val long = "x".repeat(100)
        val activities = toolActivities(
            listOf(toolRow("t", name = "run_command", args = """{"command": "$long"}""")),
        )
        assertEquals(65, activities.single().preview.length)
        assertTrue(activities.single().preview.endsWith("…"))
    }

    // ---- widget cases -------------------------------------------------------

    @Test
    fun toolRunCollapsesToOneMutedLineTapExpandsRows() {
        composeRule.setContent {
            TestHarness {
                ToolActivityGroup(
                    calls = listOf(
                        toolRow("ig-t1", name = "ui_do", args = """{"steps": []}"""),
                        toolRow("ig-t2", name = "run_command", args = SHELL_ARGS, text = "exit: 0"),
                    ),
                )
            }
        }
        composeRule.onNodeWithText("1 command, 1 tool").assertIsDisplayed()
        composeRule.onNodeWithTag("activity_icon_TOOL").assertDoesNotExist()
        composeRule.onAllNodesWithText("Tool").assertCountEquals(0)
        composeRule.onAllNodesWithText("Command").assertCountEquals(0)

        composeRule.onNodeWithText("1 command, 1 tool").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Tool").assertIsDisplayed()
        composeRule.onNodeWithText("Command").assertIsDisplayed()
        composeRule.onNodeWithTag("activity_icon_TOOL", useUnmergedTree = true).assertExists()
        composeRule.onNodeWithTag("activity_icon_COMMAND", useUnmergedTree = true).assertExists()
    }

    @Test
    fun liveToolRunShowsSpinnerAndStaysCollapsed() {
        composeRule.setContent {
            TestHarness {
                ToolActivityGroup(
                    calls = listOf(
                        toolRow("ig-live", text = "running…", args = """{"path": "/sd"}"""),
                    ),
                )
            }
        }
        composeRule.onNodeWithText("1 tool").assertIsDisplayed()
        composeRule.onAllNodes(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate))
            .fetchSemanticsNodes().let { assertTrue(it.isNotEmpty()) }
        composeRule.onAllNodesWithText("Tool").assertCountEquals(0)
        composeRule.onAllNodesWithText("running…").assertCountEquals(0)

        composeRule.onNodeWithText("1 tool").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Tool").assertIsDisplayed()
    }

    @Test
    fun expandedStatePersistsPerEntryIdAcrossRebuilds() {
        val show = mutableStateOf(true)
        val firstId = mutableStateOf("ig-p1")
        composeRule.setContent {
            TestHarness {
                if (show.value) {
                    ToolActivityGroup(calls = listOf(assistantTool(firstId.value)))
                } else {
                    Box(Modifier.size(1.dp))
                }
            }
        }
        composeRule.onAllNodesWithText("Tool").assertCountEquals(0)
        composeRule.onNodeWithText("1 tool").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Tool").assertIsDisplayed()

        composeRule.runOnUiThread { show.value = false }
        composeRule.waitForIdle()
        composeRule.runOnUiThread { show.value = true }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Tool").assertIsDisplayed()

        composeRule.runOnUiThread { firstId.value = "ig-p2" }
        composeRule.waitForIdle()
        composeRule.onAllNodesWithText("Tool").assertCountEquals(0)

        composeRule.runOnUiThread { firstId.value = "ig-p1" }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("1 tool").performClick()
        composeRule.waitForIdle()
        composeRule.onAllNodesWithText("Tool").assertCountEquals(0)
        composeRule.runOnUiThread { show.value = false }
        composeRule.waitForIdle()
        composeRule.runOnUiThread { show.value = true }
        composeRule.waitForIdle()
        composeRule.onAllNodesWithText("Tool").assertCountEquals(0)
    }

    @Test
    fun rowsNeverWrapAtNarrowWidth() {
        val longCommand =
            "flutter build apk --debug --target-platform android-arm64 && adb install -r dist/app.apk"
        composeRule.setContent {
            TestHarness {
                Box(Modifier.size(width = 220.dp, height = 400.dp)) {
                    ToolActivityGroup(
                        calls = listOf(
                            toolRow(
                                "ig-n1",
                                name = "run_command",
                                args = """{"command": "$longCommand"}""",
                                text = "exit: 0",
                            ),
                        ),
                    )
                }
            }
        }
        composeRule.onNodeWithText("1 command").performClick()
        composeRule.waitForIdle()
        val preview = composeRule.onNodeWithText(longCommand, useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot
        // One line: the command row keeps its single ellipsized preview line
        // (a wrapped preview would be two line heights taller).
        assertTrue("preview height=${preview.height}", preview.height < 45f)
    }

    @Test
    fun tappingRowExpandsFullOutputInPlace() {
        composeRule.setContent {
            TestHarness {
                ToolActivityGroup(
                    calls = listOf(
                        toolRow(
                            "ig-d1",
                            text = "first line\nRESULT-PAYLOAD-42",
                            args = """{"path": "/sdcard/x.txt"}""",
                        ),
                    ),
                )
            }
        }
        composeRule.onNodeWithText("1 tool").performClick()
        composeRule.waitForIdle()
        composeRule.onAllNodesWithText("RESULT-PAYLOAD-42", substring = true).assertCountEquals(0)
        composeRule.onNodeWithText("Tool").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("tool_output_block").assertExists()
        composeRule.onNodeWithText("args  {\"path\": \"/sdcard/x.txt\"}").assertIsDisplayed()
        composeRule.onNodeWithText("RESULT-PAYLOAD-42", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("Tool").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("tool_output_block").assertDoesNotExist()
    }

    @Test
    fun failedCallKeepsSuffixAndDangerStyling() {
        val calls = listOf(
            toolRow(
                "ig-f1",
                name = "run_command",
                args = """{"command": "rm -rf /"}""",
                text = "permission denied",
                error = true,
            ),
        )
        val presentation = activityPresentation(toolActivities(calls).single())
        assertEquals("Command failed", presentation.label)
        assertEquals(AppPalette.danger, presentation.headingColor)
        assertEquals(AppPalette.danger, presentation.iconColor)
        assertEquals(AppPalette.danger, presentation.outputColor)

        composeRule.setContent {
            TestHarness { ToolActivityGroup(calls = calls) }
        }
        composeRule.onNodeWithText("1 command · 1 failed").assertIsDisplayed()
        composeRule.onNodeWithText("1 command · 1 failed").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Command failed").assertIsDisplayed()
        composeRule.onNodeWithText("Command failed").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("permission denied", substring = true).assertIsDisplayed()
    }

    @Test
    fun thinkingRendersAsThoughtRowCollapsedUntilTapped() {
        val message = mutableStateOf(
            assistant(
                id = "ig-th1",
                reasoning = "first thought line\nmore reasoning depth here",
            ),
        )
        composeRule.setContent {
            TestHarness { ThinkingInline(message = message.value) }
        }
        composeRule.onNodeWithText("Thought").assertIsDisplayed()
        composeRule.onNodeWithText("first thought line").assertIsDisplayed()
        composeRule.onNodeWithTag("tool_output_block").assertDoesNotExist()
        composeRule.onAllNodesWithText("more reasoning depth", substring = true).assertCountEquals(0)

        composeRule.onNodeWithText("Thought").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("tool_output_block").assertExists()
        composeRule.onNodeWithText("more reasoning depth", substring = true).assertIsDisplayed()
        composeRule.onAllNodesWithText("args", substring = true).assertCountEquals(0)

        // Streaming: collapsed with a spinner; taps toggle expand/collapse.
        composeRule.runOnUiThread {
            message.value = assistant(
                id = "ig-th2",
                reasoning = "live reasoning",
                streaming = true,
            )
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Thought").assertIsDisplayed()
        composeRule.onAllNodes(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate))
            .fetchSemanticsNodes().let { assertTrue(it.isNotEmpty()) }
        composeRule.onNodeWithTag("tool_output_block").assertDoesNotExist()
        composeRule.onNodeWithText("Thought").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("tool_output_block").assertExists()
        composeRule.onNodeWithText("Thought").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("tool_output_block").assertDoesNotExist()
    }

    @Test
    fun liveCommandBadgeShowsElapsedAndBackgroundActionAfterTenSeconds() {
        val now = Instant.now()
        val started = now.minusSeconds(12)
        assertEquals("12s", formatElapsed(started, now))
        val live = ChatMessage(
            id = "ig-cmd1",
            role = MsgRole.TOOL,
            text = "running…\nline one",
            toolName = "run_command",
            toolArgs = """{"command": "sleep 20", "title": "Sleep"}""",
            toolJobId = 7,
            createdAt = started,
        )
        val captured = mutableListOf<Int>()
        val message = mutableStateOf(live)
        composeRule.setContent {
            TestHarness {
                ToolActivityGroup(
                    calls = listOf(message.value),
                    onBackgroundCommand = { captured.add(it) },
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Sleep · line one").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Move to background").performClick()
        assertEquals(listOf(7), captured)

        composeRule.runOnUiThread {
            message.value = live.copyWith(text = "running in background…\nline one")
        }
        composeRule.waitForIdle()
        composeRule.onAllNodesWithContentDescription("Move to background").assertCountEquals(0)
    }

    @Test
    fun groupLineAndRowsExposeButtonsWithSemanticsLabels() {
        composeRule.setContent {
            TestHarness {
                ToolActivityGroup(
                    calls = listOf(
                        toolRow("ig-s1", name = "run_command", args = SHELL_ARGS, text = "exit: 0"),
                    ),
                )
            }
        }
        composeRule.onNodeWithContentDescription("1 command, collapsed")
            .assertExists()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        composeRule.onNodeWithContentDescription("1 command, collapsed").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription("1 command, expanded").assertExists()
        composeRule.onNodeWithContentDescription("Command: adb install -r dist/app.apk")
            .assertExists()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
    }
}
