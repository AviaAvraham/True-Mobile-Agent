// Kotlin - PermissionsE2eTest.kt - instrumentation E2E: Permissions (port of
// tools/ui-cases/permissions.case.ps1): overflow menu names the mode, the
// sheet offers Manual/Auto/Unrestricted with explanations, mode changes
// persist across menu reopens, and the composer chip opens the same sheet.
package com.mobileagent

import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.mobileagent.model.PermissionMode
import com.mobileagent.support.AppHarness
import com.mobileagent.support.ScreenshotOnFailureRule
import org.junit.After
import org.junit.Assert.assertEquals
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
            assertTrue("permission sheet missing $tag", harness.hasTag(tag))
        }
        assertTrue(
            "the selected mode row should carry a check marker",
            harness.exists(hasContentDescription("selected permission mode")),
        )
    }

    @Test
    fun overflowMenuCarriesModeAndAutoAndManualPersistAcrossReopens() {
        assertEquals(
            "Permission mode: Manual",
            harness.contentDescriptionOfTag("permission_chip"),
        )

        // A: the overflow menu carries the permission mode.
        harness.openMoreMenu()
        harness.waitForText("Permissions: Manual")
        harness.clickText("Permissions: Manual")
        assertSheetContent()

        // C: choosing Auto closes the sheet, updates the chip and persists.
        harness.clickTag("permission_mode_auto")
        harness.waitForTagGone("permission_sheet")
        composeRule.waitUntil(10_000) {
            harness.appState.settings.value.permissionMode == PermissionMode.AUTO
        }
        assertEquals(
            "Permission mode: Auto",
            harness.contentDescriptionOfTag("permission_chip"),
        )
        harness.openMoreMenu()
        harness.waitForText("Permissions: Auto")
        harness.pressBack()
        harness.waitForTextGone("Permissions: Auto")

        // D: switch back to Manual; it persists and the app is left in Manual.
        harness.openMoreMenu()
        harness.clickText("Permissions: Auto")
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
        harness.openMoreMenu()
        harness.waitForText("Permissions: Manual")
        harness.pressBack()
        harness.waitForTextGone("Permissions: Manual")
    }

    @Test
    fun composerChipOpensSameSheetAndUnrestrictedPersists() {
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
