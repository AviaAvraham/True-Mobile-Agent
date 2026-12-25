// Kotlin - CalendarE2eTest.kt - Phase 8b instrumentation E2E: port of
// tools/ui-cases/calendar.case.ps1 against the real CalendarContract provider
// (no live model).
//   1. Settings > Phone access lists the "Calendar (read-only)" row with its
//      real grant state (always runs).
//   2. With READ_CALENDAR granted, the real `calendar` tool -> PlatformFacade
//      -> CalendarContract.Instances read path runs directly and through a
//      scripted FakeLlmServer turn; an inserted deterministic event is read
//      back and its title lands in the transcript's tool output. Skips cleanly
//      when the provider has no calendars and none can be created locally.
//      The not-granted copy is unit-tested (CalendarToolsTest,
//      PlatformFacadeTest) because provisioned devices/emulators always have
//      calendar permissions granted.
package com.mobileagent

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.net.Uri
import android.provider.CalendarContract
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.mobileagent.app.MobileAgentApp
import com.mobileagent.support.A11yTestSupport
import com.mobileagent.support.AppHarness
import com.mobileagent.support.ScreenshotOnFailureRule
import com.mobileagent.support.scriptedToolCall
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CalendarE2eTest {

    @get:Rule(order = 0)
    val screenshotRule = ScreenshotOnFailureRule()

    @get:Rule(order = 1)
    val composeRule = createAndroidComposeRule<MainActivity>()

    private lateinit var harness: AppHarness

    private val facade get() = harness.app.container.facade
    private val app get() = harness.app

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
    fun settingsPhoneAccessListsCalendarReadOnlyRowWithGrantState() {
        harness.openSettingsFromChat()
        harness.clickTag("category_phone_access", scroll = true)
        harness.waitForTag("perm_row_calendar")

        val readGranted = A11yTestSupport.permissionGranted(
            app, Manifest.permission.READ_CALENDAR,
        )
        val expected = "Calendar (read-only): ${if (readGranted) "granted" else "not granted"}"
        composeRule.waitUntil(10_000) {
            harness.contentDescriptionOfTag("perm_row_calendar") == expected
        }
        assertEquals(expected, harness.contentDescriptionOfTag("perm_row_calendar"))
        assertTrue(harness.hasAnyText("Calendar (read-only)"))
        assertTrue(
            "reviewed copy under the row should stay verbatim",
            harness.hasAnyText("calendar read/write; no OAuth"),
        )

        harness.clickContentDescription("Back")
        harness.waitForTag("category_about")
        harness.clickContentDescription("Back")
        harness.waitForTag("chat_root")
    }

    @Test
    fun calendarToolReadsRealProviderEventThroughScriptedTurn() {
        val readGranted = A11yTestSupport.permissionGranted(
            app, Manifest.permission.READ_CALENDAR,
        )
        Assume.assumeTrue(
            "SKIPPED: READ_CALENDAR is not granted. Grant it (tools/ci/prepare-emulator.sh " +
                "or Settings > Phone access) and retry.",
            readGranted,
        )
        val writeGranted = A11yTestSupport.permissionGranted(
            app, Manifest.permission.WRITE_CALENDAR,
        )

        // Probe the real provider: no provider at all is a clean skip.
        var providerError: Throwable? = null
        var calendars = try {
            runBlocking { facade.calendars() }
        } catch (t: Throwable) {
            providerError = t
            emptyList()
        }
        if (providerError != null) {
            println("SKIPPED: calendar provider unavailable: ${providerError!!.message}")
            Assume.assumeTrue("calendar provider unavailable", false)
        }

        // No writable calendar: try to create a local one (sync-adapter path).
        var createdCalendarUri: Uri? = null
        if (calendars.none { it["writable"] == true } && writeGranted) {
            createdCalendarUri = tryCreateLocalCalendar(app)
            if (createdCalendarUri != null) {
                calendars = try {
                    runBlocking { facade.calendars() }
                } catch (t: Throwable) {
                    println("calendar list after local creation failed: $t")
                    calendars
                }
            }
        }

        val chosen = calendars.firstOrNull { it["writable"] == true } ?: calendars.firstOrNull()
        val calName = (chosen?.get("name") as? String)?.trim().orEmpty()
        if (chosen == null || calName.isEmpty()) {
            println("SKIPPED: no visible named calendar on this device (provider empty)")
            Assume.assumeTrue("no visible calendar on this device", false)
            return
        }
        val canWrite = chosen["writable"] == true && writeGranted

        val stamp = System.currentTimeMillis() % 1_000_000
        val title = "MA E2E $stamp"
        var insertedId: String? = null
        try {
            if (canWrite) {
                val start = System.currentTimeMillis() + 10 * 60_000L
                val end = start + 60 * 60_000L
                try {
                    val created = runBlocking {
                        facade.calendarInsert(
                            title = title,
                            description = "created by CalendarE2eTest",
                            location = "E2E room",
                            startMs = start,
                            endMs = end,
                            allDay = false,
                            timeZoneId = "",
                            calendarName = calName,
                        )
                    }
                    insertedId = created["id"] as? String
                    println("inserted test event $title id=$insertedId in calendar '$calName'")
                } catch (t: Throwable) {
                    println("could not insert a test event (continuing with the read path): $t")
                }
            } else {
                println("calendar '$calName' is not writable or WRITE_CALENDAR is missing; read-only run")
            }

            // Direct facade read through the real provider.
            val events = runBlocking {
                facade.calendar(
                    query = if (insertedId != null) title else "",
                    days = 7,
                    max = 20,
                    calendarName = calName,
                )
            }
            if (insertedId != null) {
                assertTrue(
                    "provider read should include the inserted event '$title': $events",
                    events.any { it["title"] == title },
                )
            }

            // Direct tool call through buildTools() + PlatformFacadeToolPlatform.
            val ctx = A11yTestSupport.toolContext(app)
            val tools = A11yTestSupport.toolsByName()
            val args = buildJsonObject {
                put("action", "upcoming")
                put("days", 7)
                put("calendar", calName)
            }
            val direct = runBlocking {
                A11yTestSupport.callTool(tools, "calendar", args, ctx)
            }
            assertFalse("calendar tool must not error: ${direct.content}", direct.isError)
            if (insertedId != null) {
                assertTrue(
                    "tool result should mention the inserted event '$title':\n${direct.content}",
                    direct.content.contains(title),
                )
            } else {
                assertTrue(
                    "tool result should be an events list or the empty-window copy:\n${direct.content}",
                    direct.content.contains("event(s)") ||
                        direct.content.contains("No events in that window."),
                )
            }

            // Scripted model turn: the fake model asks the calendar tool, the
            // real tool -> native provider path runs, the reply is scripted.
            val reply = "Done reading the calendar."
            harness.queueTurn(
                text = null,
                toolCalls = listOf(scriptedToolCall("calendar", args.toString())),
            )
            harness.queueTurn(text = reply, stream = false)
            harness.sendPrompt(
                "What is on my calendar in the next 7 days? Use the calendar tool. One short line.",
            )
            harness.waitForUserMessageText(
                "What is on my calendar in the next 7 days?",
                substring = true,
            )
            harness.waitForTag("tool_group_header", 30_000)
            harness.waitForAssistantText(reply, timeoutMs = 30_000)
            harness.waitForSendIdle(30_000)

            val header = harness.contentDescriptionOfTag("tool_group_header")
            assertTrue("one calendar tool call should be grouped into one row: $header", header.contains("1 tool"))
            assertFalse("the calendar row must not be marked failed: $header", header.contains("failed"))

            // Expand the group, then the calendar row: its tool result text
            // (from the real provider) is now in the transcript.
            harness.clickTag("tool_group_header")
            composeRule.waitUntil(10_000) {
                harness.contentDescriptionOfTag("tool_group_header").contains("expanded")
            }
            val rowMatcher = hasContentDescription("Tool: calendar", substring = true)
            assertTrue("expanded tool group should show the calendar row", harness.exists(rowMatcher))
            harness.click(rowMatcher)
            harness.waitForTag("tool_output_block", 10_000)
            if (insertedId != null) {
                composeRule.waitUntil(10_000) { harness.hasAnyText(title, substring = true) }
                assertTrue(
                    "the tool output block should carry the provider's event title '$title'",
                    harness.hasAnyText(title, substring = true),
                )
            } else {
                composeRule.waitUntil(10_000) {
                    harness.hasAnyText("No events in that window.", substring = true) ||
                        harness.hasAnyText("event(s)", substring = true)
                }
            }
            println(
                "calendar transcript verified: tool row + provider result " +
                    "(inserted event: ${insertedId != null}, calendar: '$calName')",
            )
        } finally {
            if (insertedId != null && canWrite) {
                try {
                    runBlocking { facade.calendarDelete(insertedId!!, calendarName = calName) }
                } catch (t: Throwable) {
                    println("cleanup: calendarDelete($insertedId) failed: $t")
                }
            }
            if (createdCalendarUri != null) {
                try {
                    app.contentResolver.delete(createdCalendarUri!!, null, null)
                } catch (t: Throwable) {
                    println("cleanup: local E2E calendar delete failed: $t")
                }
            }
        }
    }

    /** Local calendar via the sync-adapter URI (API allows it on providers that exist). */
    private fun tryCreateLocalCalendar(target: MobileAgentApp): Uri? {
        return try {
            val resolver = target.contentResolver
            val account = "MobileAgentE2E"
            val base = CalendarContract.Calendars.CONTENT_URI.buildUpon()
                .appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
                .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_NAME, account)
                .appendQueryParameter(
                    CalendarContract.Calendars.ACCOUNT_TYPE,
                    CalendarContract.ACCOUNT_TYPE_LOCAL,
                )
                .build()
            val values = ContentValues().apply {
                put(CalendarContract.Calendars.ACCOUNT_NAME, account)
                put(CalendarContract.Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL)
                put(CalendarContract.Calendars.NAME, account)
                put(CalendarContract.Calendars.CALENDAR_DISPLAY_NAME, "MobileAgent E2E")
                put(CalendarContract.Calendars.CALENDAR_COLOR, 0xFF4ADE80.toInt())
                put(
                    CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL,
                    CalendarContract.Calendars.CAL_ACCESS_OWNER,
                )
                put(CalendarContract.Calendars.OWNER_ACCOUNT, account)
                put(CalendarContract.Calendars.VISIBLE, 1)
                put(CalendarContract.Calendars.SYNC_EVENTS, 1)
            }
            val uri = resolver.insert(base, values)
            println("local E2E calendar: $uri")
            uri?.let { ContentUris.withAppendedId(base, ContentUris.parseId(it)) }
        } catch (t: Throwable) {
            println("could not create a local E2E calendar: ${t.message ?: t}")
            null
        }
    }
}
