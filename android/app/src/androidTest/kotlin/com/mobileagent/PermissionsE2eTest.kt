// Kotlin - PermissionsE2eTest.kt - instrumentation E2E: Permissions:
// composer chip reflects the active mode, opens the sheet offering
// Manual/Auto/Unrestricted with explanations, and mode changes persist across
// sheet reopens.
package com.mobileagent

import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.mobileagent.model.PermissionMode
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
class PermissionsE2eTest {

    @get:Rule(order = 0)
    val screenshotRule = ScreenshotOnFailureRule()

    @get:Rule(order = 1)
    val composeRule = createAndroidComposeRule<MainActivity>()

    private lateinit var harness: AppHarness

    @Before
    fun setUp() {
        harness = AppHarness(composeRule)
        harness.start()
        harness.prepareChat(permissionMode = PermissionMode.MANUAL)
    }

    @After
    fun tearDown() {
        harness.close()
    }

    private fun assertSheetContent() {
        harness.waitForTag("permission_sheet")
        assertTrue(harness.hasTag("permission_mode_section"))
        for (mode in PermissionMode.entries) {
            assertTrue("missing mode row ${mode.label}", harness.hasTag("permission_mode_${mode.wire}"))
            assertTrue("missing mode label ${mode.label}", harness.hasAnyText(mode.label))
            assertTrue("missing mode explanation for ${mode.label}", harness.hasAnyText(mode.detail))
        }
        for (tag in listOf(
            "perm_row_all_files",
            "perm_row_screen_control",
            "perm_row_media",
            "perm_row_calendar",
            "perm_row_notifications",
            "permission_refresh",
        )) {
            assertTrue("permission sheet should not contain $tag", !harness.hasTag(tag))
        }
        assertTrue(
            "the selected mode row should carry a check marker",
            harness.exists(hasContentDescription("selected permission mode")),
        )
    }

    @Test
    fun permissionChipCyclesAutoAndManualAndPersistsAcrossReopens() {
        assertFalse(harness.exists(hasContentDescription("More")))
        assertEquals(
            "Permission mode: Manual",
            harness.contentDescriptionOfTag("permission_chip"),
        )

        harness.openPermissionSheetFromChip()
        assertSheetContent()

        // Choosing Auto closes the sheet, updates the chip and persists.
        harness.clickTag("permission_mode_auto")
        harness.waitForTagGone("permission_sheet")
        composeRule.waitUntil(10_000) {
            harness.appState.settings.value.permissionMode == PermissionMode.AUTO
        }
        assertEquals(
            "Permission mode: Auto",
            harness.contentDescriptionOfTag("permission_chip"),
        )

        // Reopen and dismiss with Back, then switch back to Manual.
        harness.openPermissionSheetFromChip()
        harness.pressBack()
        harness.waitForTagGone("permission_sheet")

        harness.openPermissionSheetFromChip()
        assertSheetContent()
        harness.clickTag("permission_mode_manual")
        harness.waitForTagGone("permission_sheet")
        composeRule.waitUntil(10_000) {
            harness.appState.settings.value.permissionMode == PermissionMode.MANUAL
        }
        assertEquals(
            "Permission mode: Manual",
            harness.contentDescriptionOfTag("permission_chip"),
        )
    }

    @Test
    fun composerChipSwitchesUnrestrictedAndPersists() {
        harness.openPermissionSheetFromChip()
        assertSheetContent()

        harness.clickTag("permission_mode_unrestricted")
        harness.waitForTagGone("permission_sheet")
        composeRule.waitUntil(10_000) {
            harness.appState.settings.value.permissionMode == PermissionMode.UNRESTRICTED
        }
        assertEquals(
            "Permission mode: Unrestricted",
            harness.contentDescriptionOfTag("permission_chip"),
        )

        // Leave the app in Manual for any following test/class.
        harness.openPermissionSheetFromChip()
        harness.clickTag("permission_mode_manual")
        harness.waitForTagGone("permission_sheet")
        composeRule.waitUntil(10_000) {
            harness.appState.settings.value.permissionMode == PermissionMode.MANUAL
        }
    }
}
