// Kotlin - AttachE2eTest.kt - instrumentation E2E: AttachPicker (port of
// tools/ui-cases/attach.case.ps1 against the Compose composer).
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
class AttachE2eTest {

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
    fun plusSitsAtLeadingEdgeAndOpensExactlyFourSources() {
        val root = composeRule.onNodeWithTag("chat_root").fetchSemanticsNode().boundsInRoot
        val attach = composeRule.onNodeWithTag("attach_button").fetchSemanticsNode().boundsInRoot
        val permission = composeRule.onNodeWithTag("permission_chip").fetchSemanticsNode().boundsInRoot
        val dp = composeRule.density.density
        val leadingGap = attach.left - root.left
        val leadsPermission = attach.left < permission.left
        assertTrue(
            "+ sits at the leading edge and precedes the permission chip " +
                "(gap=${leadingGap}px, limit=${32f * dp}px)",
            leadingGap <= 32f * dp && leadsPermission,
        )
        assertEquals("Attach", harness.contentDescriptionOfTag("attach_button"))

        harness.clickTag("attach_button")
        harness.waitForTag("attach_menu")

        val order = listOf("attach_camera", "attach_photos", "attach_files", "attach_location")
        for (tag in order) {
            assertTrue("chooser missing $tag", harness.hasTag(tag))
        }
        val labels = listOf("Camera", "Photos", "Files", "Location")
        for (label in labels) {
            assertTrue("chooser missing source $label", harness.hasAnyText(label))
        }
        val tops = order.map { composeRule.onNodeWithTag(it).fetchSemanticsNode().boundsInRoot.top }
        for (i in 1 until tops.size) {
            assertTrue(
                "sources should be listed Camera, Photos, Files, Location top to bottom ($tops)",
                tops[i] > tops[i - 1],
            )
        }
        assertEquals(
            "Close attach menu",
            harness.contentDescriptionOfTag("attach_button"),
        )
    }

    @Test
    fun backDismissesChooserAndReturnsToTheComposer() {
        harness.clickTag("attach_button")
        harness.waitForTag("attach_menu")
        harness.waitForText("Camera")

        harness.pressBack()
        harness.waitForTagGone("attach_menu")

        assertEquals("Attach", harness.contentDescriptionOfTag("attach_button"))
        assertTrue(harness.hasTag("chat_input"))
        assertTrue(harness.hasTag("composer_card"))
        assertFalse(harness.hasTag("pending_attachment_0"))
        assertEquals("", harness.inputValue())
    }
}
