// Kotlin - ui/PermissionSheetTest.kt - permission mode sheet, the Settings
// permission status rows, and the chat permission chip wiring.
package com.mobileagent.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.mobileagent.agent.ChatState
import com.mobileagent.agent.PermKind
import com.mobileagent.model.PermissionMode
import com.mobileagent.model.Settings
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w480dp-h800dp-mdpi")
class PermissionSheetTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun modeRowsShowLabelsDetailsFootnoteAndReportPick() {
        var picked: PermissionMode? = null
        composeRule.setContent {
            TestHarness {
                PermissionModeSection(
                    current = PermissionMode.AUTO,
                    onPick = { picked = it },
                )
            }
        }

        composeRule.onNodeWithText("Permission mode").assertIsDisplayed()
        composeRule.onNodeWithText("Manual").assertIsDisplayed()
        composeRule.onNodeWithText("Ask before every shell command or write.").assertIsDisplayed()
        composeRule.onNodeWithText("Auto").assertIsDisplayed()
        composeRule.onNodeWithText("A small model classifies each command; risky ones ask.")
            .assertIsDisplayed()
        composeRule.onNodeWithText("Unrestricted").assertIsDisplayed()
        composeRule.onNodeWithText("Run everything without asking.").assertIsDisplayed()
        composeRule.onNodeWithText(
            "The agent cannot change this from inside a run. Writes stay " +
                "governed by the write switch in Settings.",
        ).assertIsDisplayed()
        composeRule.onAllNodesWithContentDescription("selected permission mode").assertCountEquals(1)

        composeRule.onNodeWithTag("permission_mode_manual").performClick()
        assertEquals(PermissionMode.MANUAL, picked)
        composeRule.onNodeWithTag("permission_mode_unrestricted").performClick()
        assertEquals(PermissionMode.UNRESTRICTED, picked)
    }

    @Test
    fun statusRowsUsePermRowLabelsDetailsAndActions() {
        val grants = mutableListOf<PermKind>()
        var refreshes = 0
        composeRule.setContent {
            TestHarness {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    PermissionsStatusSection(
                        allFiles = true,
                        screenControl = false,
                        mediaAccess = true,
                        calendarAccess = false,
                        notificationsAllowed = true,
                        onGrant = { grants.add(it) },
                        onRefresh = { refreshes++ },
                    )
                }
            }
        }

        composeRule.onNodeWithContentDescription("All files access: granted").assertExists()
        composeRule.onNodeWithContentDescription("Screen control: not granted").assertExists()
        composeRule.onNodeWithContentDescription("Photos and video: granted").assertExists()
        composeRule.onNodeWithContentDescription("Calendar (read-only): not granted").assertExists()
        composeRule.onNodeWithContentDescription("Notifications: granted").assertExists()
        composeRule.onNodeWithText("Read and write anywhere in shared storage").assertExists()
        composeRule.onNodeWithText("Read the screen, tap, swipe, type in other apps")
            .assertExists()
        composeRule.onNodeWithText("Used for list_media; file paths work without it")
            .assertExists()
        composeRule.onNodeWithText("calendar read/write; no OAuth").assertExists()
        composeRule.onNodeWithText("Keeps long runs alive and visible").assertExists()
        composeRule.onAllNodesWithText("granted").assertCountEquals(3)
        composeRule.onAllNodesWithText("grant").assertCountEquals(2)

        composeRule.onNodeWithTag("permission_refresh").performClick()
        assertEquals(1, refreshes)

        fun rowAction(rowTag: String, label: String) = composeRule.onNode(
            hasAnyAncestor(hasTestTag(rowTag)) and hasText(label),
        )

        rowAction("perm_row_screen_control", "grant").performScrollTo().performClick()
        rowAction("perm_row_all_files", "granted").performScrollTo().performClick()
        rowAction("perm_row_calendar", "grant").performScrollTo().performClick()
        assertEquals(
            listOf(PermKind.SCREEN_CONTROL, PermKind.ALL_FILES, PermKind.CALENDAR),
            grants,
        )
    }

    @Test
    fun sheetDialogAloneRespondsToClicks() {
        var picked: PermissionMode? = null
        composeRule.setContent {
            TestHarness {
                PermissionSheetDialog(
                    settings = Settings(permissionMode = PermissionMode.MANUAL),
                    onPickMode = { picked = it },
                    onDismiss = {},
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("permission_mode_auto").performClick()
        composeRule.waitForIdle()
        assertEquals(PermissionMode.AUTO, picked)
    }

    @Test
    fun chatPermissionChipOpensModeOnlySheetAndAppliesMode() {
        var picked: PermissionMode? = null
        composeRule.setContent {
            CompositionLocalProvider(LocalUiBridge provides UiBridge()) {
                TestHarness {
                    ChatContent(
                        state = ChatState(threadId = "t1"),
                        onSend = { _, _ -> },
                        onStop = {},
                        settings = Settings(permissionMode = PermissionMode.MANUAL),
                        onPermissionModeChange = { picked = it },
                    )
                }
            }
        }

        composeRule.onNodeWithContentDescription("Permission mode: Manual").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("permission_sheet").assertExists()
        composeRule.onNodeWithText("Permission mode").assertIsDisplayed()
        // The sheet is the mode picker only; status rows and Refresh live in
        // Settings and must not appear here.
        composeRule.onAllNodesWithTag("permission_refresh").assertCountEquals(0)
        composeRule.onAllNodesWithTag("perm_row_all_files").assertCountEquals(0)
        composeRule.onAllNodesWithText("Refresh").assertCountEquals(0)

        composeRule.onNodeWithTag("permission_mode_auto").performClick()
        composeRule.waitForIdle()
        assertEquals(PermissionMode.AUTO, picked)
        composeRule.onAllNodesWithTag("permission_sheet").assertCountEquals(0)
    }

    @Test
    fun tappingTheSheetSurfaceDoesNotDismissOnlyTheScrimDoes() {
        var dismissed = 0
        composeRule.setContent {
            TestHarness {
                PermissionSheetDialog(
                    settings = Settings(permissionMode = PermissionMode.MANUAL),
                    onPickMode = {},
                    onDismiss = { dismissed++ },
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Permission mode").performClick()
        composeRule.onNodeWithText(
            "The agent cannot change this from inside a run. Writes stay " +
                "governed by the write switch in Settings.",
        ).performClick()
        composeRule.waitForIdle()
        assertEquals(0, dismissed)
        composeRule.onNodeWithTag("sheet_scrim").performClick()
        composeRule.waitForIdle()
        assertEquals(1, dismissed)
    }
}
