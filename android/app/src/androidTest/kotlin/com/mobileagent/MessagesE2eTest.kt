// Kotlin - MessagesE2eTest.kt - instrumentation E2E: MessageActions (user
// pencil+copy, copy to clipboard + Copied notice, edit prefill + hint,
// assistant has no pencil) and markdown/tool-row rendering.
package com.mobileagent

import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.mobileagent.support.AppHarness
import com.mobileagent.support.ScreenshotOnFailureRule
import com.mobileagent.support.scriptedToolCall
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MessagesE2eTest {

    @get:Rule(order = 0)
    val screenshotRule = ScreenshotOnFailureRule()

    @get:Rule(order = 1)
    val composeRule = createAndroidComposeRule<MainActivity>()

    private lateinit var harness: AppHarness

    @Before
    fun setUp() {
        harness = AppHarness(composeRule)
        harness.start()
        harness.prepareChat()
    }

    @After
    fun tearDown() {
        harness.close()
    }

    @Test
    fun userMessageCarriesEditAndCopyWhileAssistantCarriesNoEdit() {
        val prompt = "Add 19 and 23. Reply with only the number and nothing else."
        harness.queueTurn(text = "42", stream = true)
        harness.sendPrompt(prompt)
        harness.waitForAssistantText("42")
        harness.waitForSendIdle()

        assertTrue(harness.hasTag("message_list"))
        assertTrue(harness.hasTag("message_user"))
        assertTrue(harness.hasTag("message_assistant"))
        harness.waitForUserMessageText(prompt)
        harness.waitForAssistantText("42")

        val userEdit = hasContentDescription("Edit and resend") and
            hasAnyAncestor(hasTestTag("message_user"))
        val userCopy = hasContentDescription("Copy") and
            hasAnyAncestor(hasTestTag("message_user"))
        val userSpeak = hasContentDescription("Speak") and
            hasAnyAncestor(hasTestTag("message_user"))
        val assistantEdit = hasContentDescription("Edit and resend") and
            hasAnyAncestor(hasTestTag("message_assistant"))
        val assistantSpeak = hasContentDescription("Speak") and
            hasAnyAncestor(hasTestTag("message_assistant"))
        val assistantCopy = hasContentDescription("Copy") and
            hasAnyAncestor(hasTestTag("message_assistant"))

        assertTrue("user message should carry an edit (pencil) action", harness.exists(userEdit))
        assertTrue("user message should carry a copy action", harness.exists(userCopy))
        assertFalse("user message must not carry a speak action", harness.exists(userSpeak))
        assertFalse("assistant reply must not carry an edit action", harness.exists(assistantEdit))
        assertTrue("assistant reply should carry a speak action", harness.exists(assistantSpeak))
        assertTrue("assistant reply should carry a copy action", harness.exists(assistantCopy))

        // Copy puts the prompt on the clipboard and shows the Copied notice.
        composeRule.onNode(userCopy).performClick()
        harness.waitForText("Copied")
        assertEquals(prompt, harness.readClipboardText())

        // The pencil prefills the composer with the message and shows the edit hint.
        harness.waitForSendIdle()
        composeRule.onNode(userEdit).performClick()
        harness.waitForTag("edit_banner")
        assertEquals(prompt, harness.inputValue())
        assertTrue(harness.hasAnyText("Editing an earlier message", substring = true))

        harness.clickContentDescription("Cancel edit")
        harness.waitForTagGone("edit_banner")
        assertEquals("", harness.inputValue())
    }

    @Test
    fun markdownReplyAndToolActivityRowRender() {
        harness.queueTurn(
            text = null,
            toolCalls = listOf(scriptedToolCall("wait", """{"seconds":0.2}""")),
        )
        harness.queueTurn(text = "**Bold answer**\n\n- item one\n- item two", stream = true)
        harness.sendPrompt("run the wait tool")

        harness.waitForTag("tool_group_header", 20_000)
        harness.waitForText("Bold answer", timeoutMs = 30_000)
        harness.waitForSendIdle(30_000)

        assertEquals("1 tool, collapsed", harness.contentDescriptionOfTag("tool_group_header"))
        // Markdown parses the list items (raw asterisks are gone: the bold text matched).
        harness.waitForText("item one", substring = true)
        harness.waitForText("item two", substring = true)
        assertFalse(harness.hasAnyText("**Bold answer**"))

        // Expanding the tool group reveals the wait call row.
        harness.clickTag("tool_group_header")
        composeRule.waitUntil(10_000) {
            harness.contentDescriptionOfTag("tool_group_header").contains("expanded")
        }
        assertTrue(
            "expanded tool group should show the wait row",
            harness.exists(hasContentDescription("Tool: wait", substring = true)),
        )
        assertTrue(harness.hasAnyText("Tool"))
        // The tool finished cleanly (no failed suffix).
        assertFalse(harness.contentDescriptionOfTag("tool_group_header").contains("failed"))
    }
}
