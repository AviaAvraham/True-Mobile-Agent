// Kotlin - ComposerE2eTest.kt - instrumentation E2E: composer row order/labels,
// one stateful primary control (Send → Stop run → Queue → Stop → Send) and the
// attach chooser from "+".
package com.mobileagent

import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.mobileagent.support.AppHarness
import com.mobileagent.support.ScreenshotOnFailureRule
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ComposerE2eTest {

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
    fun idleComposerRowOrderAndLabelsMatchSpec() {
        assertTrue(harness.hasTag("composer_card"))
        assertTrue(harness.hasTag("audio_mode_button"))
        assertFalse(harness.hasTag("stop_button"))
        assertEquals("Audio mode", harness.contentDescriptionOfTag("audio_mode_button"))
        assertEquals(
            "Permission mode: Manual",
            harness.contentDescriptionOfTag("permission_chip"),
        )
        assertTrue(
            "model chip must be labelled Model:",
            harness.contentDescriptionOfTag("model_chip").startsWith("Model:"),
        )
        assertEquals("Attach", harness.contentDescriptionOfTag("attach_button"))
        assertEquals("Dictate", harness.contentDescriptionOfTag("mic_button"))

        val root = composeRule.onNodeWithTag("chat_root").fetchSemanticsNode().boundsInRoot
        val field = composeRule.onNodeWithTag("chat_input").fetchSemanticsNode().boundsInRoot
        assertTrue(
            "composer field should sit in the bottom band (bottom=${field.bottom}, root=${root.bottom})",
            field.bottom > root.top + root.height * 0.6f,
        )

        val attach = composeRule.onNodeWithTag("attach_button").fetchSemanticsNode().boundsInRoot
        val permission = composeRule.onNodeWithTag("permission_chip").fetchSemanticsNode().boundsInRoot
        val model = composeRule.onNodeWithTag("model_chip").fetchSemanticsNode().boundsInRoot
        val mic = composeRule.onNodeWithTag("mic_button").fetchSemanticsNode().boundsInRoot
        val primary = composeRule.onNodeWithTag("audio_mode_button").fetchSemanticsNode().boundsInRoot

        // Layout is always LTR: + | permission | model | mic | primary.
        val ordered =
            attach.left < permission.left &&
                permission.left < model.left &&
                model.left < mic.left &&
                mic.left < primary.left
        assertTrue(
            "row order must be + | permission | model | mic | primary " +
                "(x: ${attach.left}, ${permission.left}, ${model.left}, " +
                "${mic.left}, ${primary.left})",
            ordered,
        )
        val dp = composeRule.density.density
        val leadingGap = attach.left - root.left
        assertTrue(
            "+ should hug the leading edge (gap=${leadingGap}px, limit=${32f * dp}px)",
            leadingGap <= 32f * dp,
        )
    }

    @Test
    fun primaryControlTurnsIntoQueueThenStopAndReturnsToSend() {
        val release = harness.newHold()
        harness.queueTurn(
            text = "slow scripted reply",
            stream = true,
            holdBeforeHeaders = release,
        )
        harness.sendPrompt("hold the run")

        // Live run, empty field -> Stop run.
        harness.waitForTag("stop_button", 60_000)
        assertEquals("Stop run", harness.contentDescriptionOfTag("stop_button"))
        assertFalse(harness.hasTag("send_button"))

        // Typing during the run flips the same control to Queue message.
        harness.inputText("queued probe")
        harness.waitForTag("send_button", 60_000)
        assertEquals("Queue message", harness.contentDescriptionOfTag("send_button"))
        assertFalse(harness.hasTag("stop_button"))
        assertFalse("typing must not queue until the control is pressed", harness.hasTag("queued_chip_0"))

        // Clearing the field returns it to Stop run; pressing it ends the run.
        harness.replaceInput("")
        harness.waitForTag("stop_button", 60_000)
        assertEquals("Stop run", harness.contentDescriptionOfTag("stop_button"))
        harness.clickTag("stop_button")
        harness.waitForSendIdle(60_000)
        assertTrue(harness.hasTag("audio_mode_button"))
        assertEquals("Audio mode", harness.contentDescriptionOfTag("audio_mode_button"))
        assertFalse(harness.hasTag("stop_button"))
        assertFalse(harness.appState.running.value)
    }

    @Test
    fun attachButtonOpensFourSourceChooserAndBackDismissesIt() {
        harness.clickTag("attach_button")
        harness.waitForTag("attach_menu")
        for (tag in listOf("attach_camera", "attach_photos", "attach_files", "attach_location")) {
            assertTrue("attach chooser missing $tag", harness.hasTag(tag))
        }
        for (label in listOf("Camera", "Photos", "Files", "Location")) {
            assertTrue("attach source $label not offered", harness.hasAnyText(label))
        }
        assertEquals(
            "Close attach menu",
            harness.contentDescriptionOfTag("attach_button"),
        )
        // The close glyph is a child icon of the clickable attach button, so
        // it only exists in the unmerged semantics tree.
        assertTrue(harness.hasTag("attach_icon_close", unmerged = true))

        // The chooser offers exactly the four source rows.
        val itemCount = listOf("attach_camera", "attach_photos", "attach_files", "attach_location")
            .count { harness.hasTag(it) }
        assertEquals(4, itemCount)

        harness.pressBack()
        harness.waitForTagGone("attach_menu")
        assertEquals("Attach", harness.contentDescriptionOfTag("attach_button"))
        assertTrue(harness.hasTag("chat_input"))
        assertTrue(harness.hasTag("composer_card"))
        // Nothing was picked.
        assertEquals(0, harness.countTag("pending_attachment_0"))
    }
}
