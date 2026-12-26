// Kotlin - agent/PermFlowTest.kt - Phase 4a port of test/perm_flow_test.dart
package com.mobileagent.agent

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PermFlowTest {

    // ---- decideGrantPath ---------------------------------------------------

    @Test
    fun grantedPermissionNeverOpensAnything() {
        for (kind in PermKind.entries) {
            assertEquals(GrantPath.ALREADY_GRANTED, decideGrantPath(kind = kind, granted = true))
        }
    }

    @Test
    fun settingsPagesForAllFilesAndScreenControlRuntimeDialogForTheRest() {
        assertEquals(GrantPath.SETTINGS_PAGE, decideGrantPath(kind = PermKind.ALL_FILES, granted = false))
        assertEquals(GrantPath.SETTINGS_PAGE, decideGrantPath(kind = PermKind.SCREEN_CONTROL, granted = false))
        assertEquals(GrantPath.SYSTEM_DIALOG, decideGrantPath(kind = PermKind.MEDIA, granted = false))
        assertEquals(GrantPath.SYSTEM_DIALOG, decideGrantPath(kind = PermKind.NOTIFICATIONS, granted = false))
        assertEquals(GrantPath.SYSTEM_DIALOG, decideGrantPath(kind = PermKind.CALENDAR, granted = false))
    }

    // ---- attemptGrant ------------------------------------------------------

    @Test
    fun reReadsTheStateFirstAndTouchesNothingWhenGranted() = runBlocking {
        var reads = 0
        var opens = 0
        val result = attemptGrant(
            readGranted = {
                reads++
                true
            },
            openSystem = { opens++ },
        )
        assertEquals(GrantOutcome.ALREADY_GRANTED, result.outcome)
        assertEquals(1, reads)
        assertEquals(0, opens)
    }

    @Test
    fun handsOffToTheSystemWhenNotGranted() = runBlocking {
        val opened = mutableListOf<String>()
        val result = attemptGrant(
            readGranted = { false },
            openSystem = { opened.add("settings") },
        )
        assertEquals(GrantOutcome.SYSTEM_OPENED, result.outcome)
        assertEquals(listOf("settings"), opened)
    }

    // ---- verdictOnReturn ---------------------------------------------------

    @Test
    fun nothingPendingNothingToReport() {
        assertEquals(ReturnVerdict.NONE, verdictOnReturn(pending = null, nowGranted = true))
        assertEquals(ReturnVerdict.NONE, verdictOnReturn(pending = null, nowGranted = false))
    }

    @Test
    fun resumedGrantThatSucceededReportsSuccess() {
        assertEquals(ReturnVerdict.GRANTED, verdictOnReturn(pending = PermKind.ALL_FILES, nowGranted = true))
    }

    @Test
    fun resumedGrantThatDeadEndedGetsTheExplainSheet() {
        assertEquals(ReturnVerdict.STILL_MISSING, verdictOnReturn(pending = PermKind.ALL_FILES, nowGranted = false))
        assertEquals(
            ReturnVerdict.STILL_MISSING,
            verdictOnReturn(pending = PermKind.SCREEN_CONTROL, nowGranted = false),
        )
    }

    // ---- verdictOnDialogAnswer ---------------------------------------------

    @Test
    fun grantedStateWinsWhateverThePushSaid() {
        assertEquals(ReturnVerdict.GRANTED, verdictOnDialogAnswer(pushGranted = true, nowGranted = true))
        assertEquals(ReturnVerdict.GRANTED, verdictOnDialogAnswer(pushGranted = false, nowGranted = true))
    }

    @Test
    fun grantedPushWhoseStateHasNotLandedReportsNothing() {
        assertEquals(ReturnVerdict.NONE, verdictOnDialogAnswer(pushGranted = true, nowGranted = false))
    }

    @Test
    fun deniedPushWithStillMissingStateEndsInTheSheet() {
        assertEquals(ReturnVerdict.STILL_MISSING, verdictOnDialogAnswer(pushGranted = false, nowGranted = false))
    }

    // ---- explainFor --------------------------------------------------------

    @Test
    fun allFilesSaysTheMiuiPageIsBrokenAndClearsTheUidTrap() {
        val explain = explainFor(PermKind.ALL_FILES)
        assertEquals("All files access is still off", explain.title)
        assertTrue(explain.body.contains("deny"))
        assertTrue(
            explain.adb.contains(
                "adb shell appops set --uid com.mobileagent MANAGE_EXTERNAL_STORAGE default",
            ),
        )
        assertTrue(
            explain.adb.contains(
                "adb shell appops set com.mobileagent MANAGE_EXTERNAL_STORAGE allow",
            ),
        )
    }

    @Test
    fun screenControlTheDownloadedServicesPathAndSecureSettingsLines() {
        val explain = explainFor(PermKind.SCREEN_CONTROL)
        assertEquals("Screen control is still off", explain.title)
        assertTrue(explain.byHand.contains("Downloaded"))
        assertTrue(
            explain.adb.contains(
                "adb shell settings put secure enabled_accessibility_services " +
                    "com.mobileagent/com.mobileagent.A11yService",
            ),
        )
        assertTrue(explain.adb.contains("adb shell settings put secure accessibility_enabled 1"))
    }

    @Test
    fun runtimeRowsEachNameTheirExactAdbGrant() {
        assertEquals(
            "adb shell pm grant com.mobileagent android.permission.READ_MEDIA_IMAGES",
            explainFor(PermKind.MEDIA).adb,
        )
        assertEquals(
            "adb shell pm grant com.mobileagent android.permission.POST_NOTIFICATIONS",
            explainFor(PermKind.NOTIFICATIONS).adb,
        )
        assertEquals(
            "adb shell pm grant com.mobileagent android.permission.READ_CALENDAR",
            explainFor(PermKind.CALENDAR).adb,
        )
    }

    @Test
    fun refusedDialogIsExplainedForTheRuntimeRows() {
        for (kind in listOf(PermKind.MEDIA, PermKind.NOTIFICATIONS, PermKind.CALENDAR)) {
            assertTrue(explainFor(kind).body.contains("refused"))
            assertTrue(explainFor(kind).body.contains("re-ask"))
        }
    }

    @Test
    fun everyRowATitleNamingThePermissionAByHandPathAnAdbLine() {
        val titles = mapOf(
            PermKind.ALL_FILES to "All files access is still off",
            PermKind.SCREEN_CONTROL to "Screen control is still off",
            PermKind.MEDIA to "Photos and video is still off",
            PermKind.NOTIFICATIONS to "Notifications are still off",
            PermKind.CALENDAR to "Calendar is still off",
        )
        for (kind in PermKind.entries) {
            val explain = explainFor(kind)
            assertEquals(titles[kind], explain.title)
            assertTrue(explain.body.isNotEmpty())
            assertTrue(explain.byHand.isNotEmpty())
            assertTrue(explain.adb.startsWith("adb shell "))
        }
    }

    @Test
    fun copyFollowsANonDefaultPackage() {
        val explain = explainFor(PermKind.ALL_FILES, packageName = "com.other.app")
        assertTrue(explain.adb.contains("com.other.app"))
        assertTrue(
            explainFor(PermKind.SCREEN_CONTROL, packageName = "com.other.app").adb
                .contains("com.other.app/com.other.app.A11yService"),
        )
    }

    // ---- PermKind routing --------------------------------------------------

    @Test
    fun labelsMatchTheRowTitlesTheSettingsScreenRenders() {
        assertEquals("All files access", PermKind.ALL_FILES.label)
        assertEquals("Screen control", PermKind.SCREEN_CONTROL.label)
        assertEquals("Photos and video", PermKind.MEDIA.label)
        assertEquals("Notifications", PermKind.NOTIFICATIONS.label)
        assertEquals("Calendar (read-only)", PermKind.CALENDAR.label)
    }

    @Test
    fun onlyAllFilesAndScreenControlWalkToASettingsPage() {
        assertTrue(PermKind.ALL_FILES.opensSettingsPage)
        assertTrue(PermKind.SCREEN_CONTROL.opensSettingsPage)
        assertFalse(PermKind.MEDIA.opensSettingsPage)
        assertFalse(PermKind.NOTIFICATIONS.opensSettingsPage)
        assertFalse(PermKind.CALENDAR.opensSettingsPage)
    }
}

