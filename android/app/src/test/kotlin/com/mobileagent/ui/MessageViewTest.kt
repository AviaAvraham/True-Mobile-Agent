// Kotlin - ui/MessageViewTest.kt - ported from test/widgets_test.dart (17
// cases) + direct coverage for ToolOutputBlock, SectionCard, PermRow,
// AttachmentThumb, app notes, markdown blocks and copy behaviour.
package com.mobileagent.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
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
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import com.mobileagent.model.Attachment
import com.mobileagent.model.ChatMessage
import com.mobileagent.model.ModelInfo
import com.mobileagent.model.Role
import com.mobileagent.model.Settings
import com.mobileagent.model.Usage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w800dp-h600dp-mdpi")
class MessageViewTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun userMessageShowsPencilAndCopyIconsPencilLeftOfCopy() {
        val message = userMessage()
        var edited: ChatMessage? = null
        composeRule.setContent {
            TestHarness {
                MessageView(message = message, onEdit = { edited = it })
            }
        }
        composeRule.onNodeWithContentDescription("Edit and resend").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Copy").assertIsDisplayed()

        val edit = composeRule.onNodeWithContentDescription("Edit and resend")
            .fetchSemanticsNode().boundsInRoot
        val copy = composeRule.onNodeWithContentDescription("Copy")
            .fetchSemanticsNode().boundsInRoot
        assertTrue(edit.center.x < copy.center.x)

        composeRule.onNodeWithContentDescription("Edit and resend").performClick()
        assertSame(message, edited)
    }

    @Test
    fun tappingPencilCallsOnEditWithThatMessage() {
        val message = userMessage()
        var edited: ChatMessage? = null
        composeRule.setContent {
            TestHarness {
                MessageView(message = message, onEdit = { edited = it })
            }
        }
        composeRule.onNodeWithContentDescription("Edit and resend").performClick()
        assertSame(message, edited)
    }

    @Test
    fun copyIconPutsMessageTextOnTheClipboard() {
        val clipboard = FakeClipboard()
        composeRule.setContent {
            CompositionLocalProvider(LocalClipboardManager provides clipboard) {
                TestHarness { MessageView(message = userMessage()) }
            }
        }
        composeRule.onNodeWithContentDescription("Copy").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("hello phone"), clipboard.written)
    }

    @Test
    fun assistantReasoningIsNotRenderedByMessageView() {
        val message = assistantMessage(
            text = "## Answer title\nplain answer",
            reasoning = "hidden chain of thought",
        )
        composeRule.setContent {
            TestHarness { MessageView(message = message) }
        }
        composeRule.onAllNodesWithText("thinking").assertCountEquals(0)
        composeRule.onAllNodesWithText("thinking…").assertCountEquals(0)
        composeRule.onAllNodesWithText("hidden chain of thought").assertCountEquals(0)
        composeRule.onNodeWithText("Answer title").assertIsDisplayed()
        composeRule.onNodeWithText("plain answer").assertIsDisplayed()
    }

    @Test
    fun assistantReplyRendersCopyAndNoEditControl() {
        composeRule.setContent {
            TestHarness {
                MessageView(message = assistantMessage(), onEdit = {})
            }
        }
        composeRule.onAllNodesWithContentDescription("Edit and resend").assertCountEquals(0)
        composeRule.onNodeWithContentDescription("Copy").assertIsDisplayed()
    }

    @Test
    fun editedBadgeNeverAppearsOnAnAssistantReply() {
        composeRule.setContent {
            TestHarness {
                MessageView(message = assistantMessage(edited = true), onEdit = {})
            }
        }
        composeRule.onAllNodesWithText("edited").assertCountEquals(0)
        composeRule.onAllNodesWithContentDescription("Edit and resend").assertCountEquals(0)
    }

    @Test
    fun userMessageWithEditedTrueShowsTheEditedLabel() {
        composeRule.setContent {
            TestHarness { MessageView(message = userMessage(edited = true)) }
        }
        composeRule.onNodeWithText("edited").assertIsDisplayed()
    }

    @Test
    fun userMessageWithoutEditShowsNoEditedLabel() {
        composeRule.setContent {
            TestHarness { MessageView(message = userMessage()) }
        }
        composeRule.onAllNodesWithText("edited").assertCountEquals(0)
    }

    @Test
    fun userActionRowSitsBelowBubbleAlignedToTrailingEdge() {
        composeRule.setContent {
            TestHarness {
                MessageView(message = userMessage(), onEdit = {})
            }
        }
        val body = composeRule.onNodeWithText("hello phone").fetchSemanticsNode().boundsInRoot
        val copy = composeRule.onNodeWithContentDescription("Copy").fetchSemanticsNode().boundsInRoot
        val pencil = composeRule.onNodeWithContentDescription("Edit and resend")
            .fetchSemanticsNode().boundsInRoot
        assertTrue("copy=$copy body=$body", copy.center.y > body.center.y)
        assertTrue("pencil=$pencil body=$body", pencil.center.y > body.center.y)
        // Trailing alignment (Robolectric's legacy text metrics report a near
        // zero glyph width, so compare edges rather than centres).
        assertTrue("copy=$copy body=$body", copy.center.x > body.left)
        assertTrue("copy=$copy body=$body", copy.right > body.right)
        assertTrue("copy=$copy body=$body", copy.right >= body.right - 12f)
    }

    @Test
    fun assistantActionRowSitsBelowMarkdownBodyAndIsCopyOnly() {
        composeRule.setContent {
            TestHarness { MessageView(message = assistantMessage(text = "Answer body.")) }
        }
        val body = composeRule.onNodeWithText("Answer body.").fetchSemanticsNode().boundsInRoot
        val copy = composeRule.onNodeWithContentDescription("Copy").fetchSemanticsNode().boundsInRoot
        assertTrue(copy.center.y > body.center.y)
        composeRule.onAllNodesWithContentDescription("Edit and resend").assertCountEquals(0)
    }

    @Test
    fun imageOnlyUserMessageShowsNoActionRowAtAll() {
        val message = ChatMessage(
            id = "u2",
            role = Role.USER,
            text = "",
            images = listOf(Attachment(base64 = "", label = "photo.jpg")),
        )
        composeRule.setContent {
            TestHarness { MessageView(message = message) }
        }
        composeRule.onAllNodesWithContentDescription("Copy").assertCountEquals(0)
        composeRule.onAllNodesWithContentDescription("Edit and resend").assertCountEquals(0)
        composeRule.onAllNodesWithTag("attachment_thumb").assertCountEquals(1)
        composeRule.onNodeWithContentDescription("Image unavailable").assertIsDisplayed()
    }

    @Test
    fun perReplyUsageLineGainsTheCachedShare() {
        val cached = ChatMessage(
            id = "a-cached",
            role = Role.ASSISTANT,
            text = "Done.",
            usage = Usage(prompt = 3000, completion = 200, cached = 2400),
        )
        val uncached = ChatMessage(
            id = "a-uncached",
            role = Role.ASSISTANT,
            text = "Done.",
            usage = Usage(prompt = 3000, completion = 200),
        )
        val messageState = mutableStateOf(cached)
        composeRule.setContent {
            TestHarness { MessageView(message = messageState.value, showUsage = true) }
        }
        composeRule.onNodeWithText("3k in (2.4k cached) / 200 out").assertIsDisplayed()
        messageState.value = uncached
        composeRule.waitForIdle()
        composeRule.onNodeWithText("3k in / 200 out").assertIsDisplayed()
        composeRule.onAllNodesWithText("cached", substring = true).assertCountEquals(0)
    }

    @Test
    fun emptyHeroSuggestionsReportTheirExactText() {
        val received = mutableListOf<String>()
        composeRule.setContent {
            TestHarness { EmptyHero(onSuggestion = { received.add(it) }) }
        }
        for (suggestion in EMPTY_HERO_SUGGESTIONS) {
            composeRule.onAllNodesWithText(suggestion).assertCountEquals(1)
            composeRule.onNodeWithText(suggestion).performScrollTo().performClick()
            composeRule.waitForIdle()
            assertEquals(suggestion, received.last())
        }
        assertEquals(EMPTY_HERO_SUGGESTIONS, received)
    }

    @Test
    fun modelChipEllipsizesLongIdsAndCallsOnTap() {
        var tapped = 0
        val longId = "provider/org/some-very-long-model-name-that-exceeds-the-limit"
        val short = longId.split('/').last()
        val expected = short.substring(0, 21) + "…"
        assertEquals(expected, modelChipLabel(longId))
        composeRule.setContent {
            TestHarness { ModelChip(model = longId, onTap = { tapped++ }) }
        }
        composeRule.onAllNodesWithText(short).assertCountEquals(0)
        composeRule.onNodeWithText(expected).assertIsDisplayed()
        composeRule.onNodeWithText(expected).performClick()
        assertEquals(1, tapped)
    }

    @Test
    fun effortChipHiddenWhenModelHasNoEffortLevels() {
        composeRule.setContent {
            TestHarness {
                EffortChip(
                    settings = Settings(),
                    model = ModelInfo(id = "plain-model"),
                    onChanged = {},
                )
            }
        }
        composeRule.onAllNodesWithTag("effort_chip").assertCountEquals(0)
        composeRule.onAllNodesWithText("auto").assertCountEquals(0)
    }

    @Test
    fun effortChipCyclesDefaultLowHighMaxDefault() {
        val modelId = "reasoning-model"
        val captured = mutableListOf<String?>()
        val settingsState = mutableStateOf(Settings(effortByModel = emptyMap()))
        val model = ModelInfo(id = modelId, efforts = listOf("low", "high", "max"))
        composeRule.setContent {
            TestHarness {
                EffortChip(
                    settings = settingsState.value,
                    model = model,
                    onChanged = { level ->
                        captured.add(level)
                        val next = settingsState.value.effortByModel.toMutableMap()
                        if (level == null) next[modelId] = "" else next[modelId] = level
                        settingsState.value = settingsState.value.copyWith(effortByModel = next)
                    },
                )
            }
        }
        fun tapChip() {
            val shown = settingsState.value.effortByModel[modelId]
            val label = if (shown.isNullOrEmpty()) "auto" else shown
            composeRule.onNodeWithText(label).assertIsDisplayed()
            composeRule.onNodeWithTag("effort_chip").performClick()
            composeRule.waitForIdle()
        }
        tapChip()
        assertEquals(listOf("low"), captured)
        tapChip()
        assertEquals(listOf("low", "high"), captured)
        tapChip()
        assertEquals(listOf("low", "high", "max"), captured)
        tapChip()
        assertEquals(listOf("low", "high", "max", null), captured)
    }

    @Test
    fun tappingMarkdownLinkCallsTheOpener() {
        val opened = mutableListOf<String>()
        composeRule.setContent {
            TestHarness {
                MarkdownView(
                    text = "[example](https://example.com/docs)",
                    onOpenLink = { opened.add(it) },
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("example").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("https://example.com/docs"), opened)
    }

    @Test
    fun markdownRendersHeadingsInlineStylesAndCodeFences() {
        composeRule.setContent {
            TestHarness {
                MarkdownView(
                    text = "# Title\n\n**bold** and `code`\n\n```kotlin\nval x = 1\n```\n\n- first\n- second",
                )
            }
        }
        composeRule.onNodeWithText("Title").assertIsDisplayed()
        composeRule.onNodeWithText("bold and code").assertIsDisplayed()
        composeRule.onNodeWithText("val x = 1").assertIsDisplayed()
        composeRule.onNodeWithText("first").assertIsDisplayed()
        composeRule.onNodeWithText("second").assertIsDisplayed()
    }

    @Test
    fun nonHttpMarkdownLinksAreIgnored() {
        val opened = mutableListOf<String>()
        composeRule.setContent {
            TestHarness {
                MarkdownView(
                    text = "[file](file:///sdcard/x)",
                    onOpenLink = { opened.add(it) },
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("file").performClick()
        composeRule.waitForIdle()
        assertTrue(opened.isEmpty())
    }

    @Test
    fun toolOutputBlockShowsArgsThenOutputAndStripsLiveMarker() {
        val running = toolRow(
            "t1",
            name = "run_command",
            args = """{"command": "adb devices"}""",
            text = "running…\nline-a\nline-b",
        )
        composeRule.setContent {
            TestHarness { ToolOutputBlock(message = running) }
        }
        composeRule.onNodeWithText("args  {\"command\": \"adb devices\"}").assertIsDisplayed()
        composeRule.onNodeWithText("line-a\nline-b").assertIsDisplayed()
        composeRule.onAllNodesWithText("running…", substring = true).assertCountEquals(0)
    }

    @Test
    fun backgroundCommandNoteRendersAsCompactAppNote() {
        val note = ChatMessage(
            id = "note-1",
            role = Role.ASSISTANT,
            text = "[background command] build finished, exit 0",
        )
        composeRule.setContent {
            TestHarness { MessageView(message = note) }
        }
        composeRule.onNodeWithText("[background command] build finished, exit 0")
            .assertIsDisplayed()
    }

    @Test
    fun sectionCardUppercasesTitleAndShowsChildren() {
        composeRule.setContent {
            TestHarness {
                SectionCard(title = "tools") {
                    Text("inner row")
                }
            }
        }
        composeRule.onNodeWithText("TOOLS").assertIsDisplayed()
        composeRule.onNodeWithText("inner row").assertIsDisplayed()
    }

    @Test
    fun permRowExposesGrantStateAndRunsAction() {
        var ran = 0
        composeRule.setContent {
            TestHarness {
                PermRow(
                    label = "All files",
                    ok = false,
                    actionLabel = "Grant",
                    onAction = { ran++ },
                )
            }
        }
        composeRule.onNodeWithContentDescription("All files: not granted").assertExists()
        composeRule.onNodeWithText("Grant").performClick()
        assertEquals(1, ran)
    }

    @Test
    fun permRowGrantedStateHasSemanticsAndDetail() {
        composeRule.setContent {
            TestHarness {
                PermRow(
                    label = "Screen control",
                    ok = true,
                    detail = "Accessibility service connected",
                    actionLabel = "Granted",
                    onAction = {},
                )
            }
        }
        composeRule.onNodeWithContentDescription("Screen control: granted").assertExists()
        composeRule.onNodeWithText("Accessibility service connected").assertIsDisplayed()
    }

    @Test
    fun streamingAssistantDoesNotOfferCopyUntilFinished() {
        val state = mutableStateOf(assistantMessage(text = "partial", streaming = true))
        composeRule.setContent {
            TestHarness { MessageView(message = state.value) }
        }
        composeRule.onNodeWithText("partial").assertIsDisplayed()
        composeRule.onAllNodesWithContentDescription("Copy").assertCountEquals(0)
        composeRule.onAllNodesWithContentDescription("Speak").assertCountEquals(0)
        state.value = assistantMessage(text = "partial answer", streaming = false)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("partial answer").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Copy").assertIsDisplayed()
        composeRule.onNodeWithContentDescription("Speak").assertIsDisplayed()
    }

    @Test
    fun assistantSpeakButtonSitsLeftOfCopyAndTogglesToStopSpeaking() {
        val message = assistantMessage(text = "Spoken reply.")
        val speaking = mutableStateOf(false)
        val clicks = mutableListOf<String>()
        composeRule.setContent {
            TestHarness {
                MessageView(
                    message = message,
                    isSpeaking = speaking.value,
                    onSpeak = {
                        clicks.add(it.id)
                        speaking.value = !speaking.value
                    },
                )
            }
        }
        val speakBounds = composeRule.onNodeWithContentDescription("Speak")
            .fetchSemanticsNode().boundsInRoot
        val copyBounds = composeRule.onNodeWithContentDescription("Copy")
            .fetchSemanticsNode().boundsInRoot
        assertTrue("Speak should sit left of Copy", speakBounds.center.x < copyBounds.center.x)

        composeRule.onNodeWithContentDescription("Speak").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf(message.id), clicks)
        composeRule.onNodeWithContentDescription("Stop speaking").assertIsDisplayed()
        composeRule.onAllNodesWithContentDescription("Speak").assertCountEquals(0)

        composeRule.onNodeWithContentDescription("Stop speaking").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf(message.id, message.id), clicks)
        composeRule.onNodeWithContentDescription("Speak").assertIsDisplayed()
    }

    @Test
    fun backgroundCommandNoteDoesNotShowSpeakOrCopy() {
        val note = assistantMessage(text = "[background command] job 1 finished")
        composeRule.setContent {
            TestHarness { MessageView(message = note) }
        }
        composeRule.onAllNodesWithContentDescription("Speak").assertCountEquals(0)
        composeRule.onAllNodesWithContentDescription("Copy").assertCountEquals(0)
    }
}
