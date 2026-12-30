// Kotlin - ui/CommandRowUiTest.kt - ported from test/command_jobs_test.dart
// (the 7 testWidgets cases: live/backgrounded/finished command rows, titles,
// expanded output and the app-side background-command note).
package com.mobileagent.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mobileagent.model.ChatMessage
import com.mobileagent.model.Role
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w480dp-h800dp-mdpi")
class CommandRowUiTest {

    @get:Rule
    val composeRule = createComposeRule()

    private fun commandMessage(
        id: String,
        text: String,
        args: String = """{"command": "sleep 30", "title": "Install packaging"}""",
        jobId: Int? = 1001,
        createdAt: Instant = Instant.now(),
    ) = ChatMessage(
        id = id,
        role = Role.TOOL,
        toolName = "run_command",
        toolArgs = args,
        toolJobId = jobId,
        text = text,
        createdAt = createdAt,
    )

    private fun SemanticsNodeInteraction.textLayout(): TextLayoutResult {
        val node = fetchSemanticsNode()
        val results = mutableListOf<TextLayoutResult>()
        val action = node.config[SemanticsActions.GetTextLayoutResult].action
            ?: error("no text layout result action")
        action.invoke(results)
        return results.first()
    }

    @Test
    fun collapsedLiveCommandIsOneHeaderLineWithNoBlock() {
        var backgrounded = 0
        val message = commandMessage(
            id = "live-1",
            text = "running…\nbuilding step 2\nbuilding step 3\nalmost done\n",
            createdAt = Instant.now().minusSeconds(30),
        )
        composeRule.setContent {
            TestHarness {
                ToolActivityGroup(
                    calls = listOf(message),
                    onBackgroundCommand = { backgrounded++ },
                )
            }
        }
        composeRule.waitForIdle()

        // One collapsed header line: title + NEWEST output line, not the counts.
        composeRule.onNodeWithText("Install packaging · almost done", substring = true)
            .assertIsDisplayed()
        composeRule.onAllNodesWithText("1 command").assertCountEquals(0)
        // No preview block under it: no earlier output line shows anywhere.
        composeRule.onAllNodesWithText("building step 2").assertCountEquals(0)
        composeRule.onAllNodesWithText("building step 3").assertCountEquals(0)
        composeRule.onAllNodesWithText("running", substring = true).assertCountEquals(0)
        composeRule.onAllNodesWithText("args", substring = true).assertCountEquals(0)
        // Elapsed rides the header's trailing edge.
        composeRule.onNodeWithText("30s").assertIsDisplayed()

        // Backgrounding works straight from the collapsed header.
        val button = composeRule.onNodeWithContentDescription("Move to background")
        button.assertExists()
        button.performClick()
        assertEquals(1, backgrounded)
    }

    @Test
    fun backgroundedCommandKeepsSingleHeaderLineAndNoButton() {
        val message = commandMessage(
            id = "bg-1",
            text = "running in background…\nstill working\n",
            args = """{"command": "sleep 30", "title": "Long loop"}""",
            createdAt = Instant.now().minusSeconds(60),
        )
        composeRule.setContent {
            TestHarness {
                ToolActivityGroup(
                    calls = listOf(message),
                    onBackgroundCommand = { error("already backgrounded") },
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithText("Long loop · still working", substring = true)
            .assertIsDisplayed()
        composeRule.onAllNodesWithText("running", substring = true).assertCountEquals(0)
        composeRule.onAllNodesWithContentDescription("Move to background").assertCountEquals(0)
        composeRule.onNodeWithText("1m00s").assertIsDisplayed()
    }

    @Test
    fun finishedCommandShowsNoPreviewBlock() {
        val message = commandMessage(
            id = "fin-1",
            text = "exit: 0\nstdout:\nhi",
            args = """{"command": "echo hi"}""",
            jobId = null,
        )
        composeRule.setContent {
            TestHarness {
                ToolActivityGroup(calls = listOf(message), onBackgroundCommand = {})
            }
        }
        composeRule.waitForIdle()

        // Collapsed group line only: no preview, no elapsed, no badge.
        composeRule.onNodeWithText("1 command").assertIsDisplayed()
        composeRule.onAllNodesWithText("hi", substring = true).assertCountEquals(0)
        composeRule.onAllNodesWithContentDescription("Move to background").assertCountEquals(0)
    }

    @Test
    fun titleHeadsTheCollapsedHeaderAndTheExpandedRow() {
        val message = commandMessage(
            id = "title-1",
            text = "running…\ndownloading\n",
            args = """{"command": "sleep 30", "title": "Install packaging"}""",
            createdAt = Instant.now().minusSeconds(30),
        )
        composeRule.setContent {
            TestHarness {
                ToolActivityGroup(calls = listOf(message), onBackgroundCommand = {})
            }
        }
        composeRule.waitForIdle()

        // Collapsed: one header line, title joined with the newest output.
        composeRule.onNodeWithText("Install packaging · downloading", substring = true)
            .assertIsDisplayed()
        composeRule.onAllNodesWithText("Install packaging").assertCountEquals(0)

        // Expanded: the title becomes the row heading, not the generic word.
        composeRule.onNodeWithText("Install packaging · downloading", substring = true)
            .performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Install packaging").assertIsDisplayed()
        composeRule.onAllNodesWithText("Command").assertCountEquals(0)
        // The command itself shows here, and only here.
        composeRule.onNodeWithText("sleep 30", substring = true).assertIsDisplayed()
    }

    @Test
    fun expandedCommandRowKeepsFullTitleAboveAOneLineCommand() {
        val longTitle = "Run the long packaging pipeline end to end"
        val message = commandMessage(
            id = "caps-1",
            text = "exit: 0",
            args = """{"command": "echo one\necho two\necho three", "title": "$longTitle"}""",
            jobId = null,
        )
        composeRule.setContent {
            TestHarness {
                Box(modifier = Modifier.width(220.dp)) {
                    ToolActivityGroup(calls = listOf(message), onBackgroundCommand = {})
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("1 command").performClick()
        composeRule.waitForIdle()

        // The title is read in full: no maxLines/ellipsis, it wraps as needed.
        val titleNode = composeRule.onNodeWithTag("command_row_title", useUnmergedTree = true)
        titleNode.assertExists()
        val titleLayout = titleNode.textLayout()
        assertEquals(Int.MAX_VALUE, titleLayout.layoutInput.maxLines)
        assertEquals(TextOverflow.Clip, titleLayout.layoutInput.overflow)

        // The actual command sits on the line below, whitespace-collapsed and
        // clipped to one ellipsized line.
        val commandNode = composeRule.onNodeWithTag("command_row_command", useUnmergedTree = true)
        commandNode.assertExists()
        val commandLayout = commandNode.textLayout()
        assertEquals("echo one echo two echo three", commandLayout.layoutInput.text.text)
        assertEquals(1, commandLayout.layoutInput.maxLines)
        assertEquals(TextOverflow.Ellipsis, commandLayout.layoutInput.overflow)
        assertFalse(commandLayout.layoutInput.softWrap)
    }

    @Test
    fun openedCommandRowShowsOutputWithoutAnArgsLine() {
        val message = commandMessage(
            id = "open-1",
            text = "exit: 0\nstdout:\nhi",
            args = """{"command": "echo hi", "title": "Echo test"}""",
            jobId = null,
        )
        composeRule.setContent {
            TestHarness {
                ToolActivityGroup(calls = listOf(message), onBackgroundCommand = {})
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("1 command").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Echo test").performClick()
        composeRule.waitForIdle()

        composeRule.onAllNodesWithTag("tool_output_block").assertCountEquals(1)
        composeRule.onNodeWithText("stdout:", substring = true).assertIsDisplayed()
        // No args JSON line for commands — the output is the block.
        composeRule.onAllNodesWithText("args", substring = true).assertCountEquals(0)
    }

    @Test
    fun backgroundCommandNoteRendersAsAnAppSideRow() {
        val note = ChatMessage(
            id = "note-1",
            role = Role.ASSISTANT,
            text = "[background command] Tick loop finished, exit 0",
        )
        val reply = ChatMessage(
            id = "reply-1",
            role = Role.ASSISTANT,
            text = "The loop finished cleanly.",
        )
        composeRule.setContent {
            TestHarness {
                Column {
                    MessageView(message = note)
                    MessageView(message = reply)
                }
            }
        }
        composeRule.waitForIdle()

        // The app note: bell icon, dim mono text, no bubble dressing. Exactly
        // one icon in the tree — the model reply renders with none.
        composeRule.onAllNodesWithTag("app_note").assertCountEquals(1)
        composeRule.onAllNodesWithTag("app_note_icon").assertCountEquals(1)
        composeRule.onNodeWithText("[background command] Tick loop finished, exit 0")
            .assertIsDisplayed()
        composeRule.onNodeWithText("The loop finished cleanly.").assertIsDisplayed()
    }

    @Test
    fun liveCommandTickerAdvancesWhileOutputKeepsChanging() {
        var clockMs = 0L
        val state = mutableStateOf(
            commandMessage(
                id = "chatty-1",
                text = "running…\nline 0",
                createdAt = Instant.ofEpochMilli(0),
            ),
        )
        composeRule.setContent {
            TestHarness {
                ToolActivityGroup(
                    calls = listOf(state.value),
                    onBackgroundCommand = {},
                    clock = { Instant.ofEpochMilli(clockMs) },
                )
            }
        }
        composeRule.waitForIdle()

        // A command that prints every 400ms must not reset the 1s ticker:
        // after 10.8s of chatty output, elapsed time has advanced and the
        // Move-to-background affordance appears.
        repeat(27) { i ->
            clockMs += 400
            state.value = state.value.copyWith(text = "running…\nline ${i + 1}")
            composeRule.mainClock.advanceTimeBy(400)
            composeRule.waitForIdle()
        }
        composeRule.onNodeWithContentDescription("Move to background").assertIsDisplayed()
        composeRule.onAllNodesWithText("0s").assertCountEquals(0)
    }
}
