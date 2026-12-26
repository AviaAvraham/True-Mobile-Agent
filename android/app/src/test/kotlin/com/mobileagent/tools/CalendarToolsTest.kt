// Kotlin - tools/CalendarToolsTest.kt - Phase 5c calendar tool (tools.dart 2209-2261)
//
// Ports the 12 deferred tools_test.dart calendar cases 1:1 (create action 5,
// choice and delete 7) plus all-day/timezone edges and read/list copies.
package com.mobileagent.tools

import com.mobileagent.model.PermissionMode
import com.mobileagent.model.Settings
import com.mobileagent.support.Fixtures
import com.mobileagent.support.toPlain
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

class CalendarToolsTest {

    private lateinit var platform: FakeToolPlatform
    private val confirms = mutableListOf<Pair<String, String>>()
    private var confirmAnswer = true

    private val listFixture = Fixtures.obj("tools/calendar_list.json")
    private val crudFixture = Fixtures.obj("tools/calendar_create_delete.json")

    @Suppress("UNCHECKED_CAST")
    private fun maps(element: JsonElement): List<Map<String, Any?>> =
        (element as JsonArray).map { it.toPlain() as Map<String, Any?> }

    @Suppress("UNCHECKED_CAST")
    private fun asMap(element: JsonElement): Map<String, Any?> =
        element.toPlain() as Map<String, Any?>

    @Before
    fun setUp() {
        platform = FakeToolPlatform()
        platform.calendarsResult = maps(listFixture["calendars"]!!)
        platform.calendarResult = maps(listFixture["events"]!!)
        platform.calendarInsertResult = asMap(crudFixture["inserted"]!!)
        platform.calendarDeleteResult = asMap(crudFixture["deleted"]!!)
        confirms.clear()
        confirmAnswer = true
    }

    private fun ctx(settings: Settings = Settings()): ToolContext = testCtx(
        storageRoot = "/tmp",
        settings = settings,
        platform = platform,
        confirm = { title, body ->
            confirms.add(title to body)
            confirmAnswer
        },
    )

    private suspend fun run(
        args: JsonObject,
        settings: Settings = Settings(),
    ): ToolResult = tool("calendar").run(args, ctx(settings))

    private fun localMillis(iso: String): Long =
        LocalDateTime.parse(iso).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

    private fun utcMillis(year: Int, month: Int, day: Int): Long =
        LocalDate.of(year, month, day).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()

    private fun insertCall() = platform.calls.lastOrNull { it.method == "calendarInsert" }
    private fun deleteCall() = platform.calls.lastOrNull { it.method == "calendarDelete" }

    // ---- calendar create action (tools_test.dart 348-430) -------------------

    @Test
    fun asksFirstCancelNeverReachesTheBridge() = runBlocking {
        confirmAnswer = false
        val refused = run(
            argsOf(
                "action" to "create",
                "calendar" to "Personal",
                "title" to "Dentist",
                "start" to "2026-12-12T09:00:00",
                "end" to "2026-12-12T10:00:00",
            ),
        )
        assertTrue(refused.content.contains("Cancelled by the user."))
        assertEquals(1, confirms.size)
        assertNull(insertCall())
    }

    @Test
    fun timedEventForwardsEpochMillisAndReportsCalendarId() = runBlocking {
        platform.calendarInsertResult = asMap(crudFixture["created"]!!)
        val created = run(
            argsOf(
                "action" to "create",
                "calendar" to "Personal",
                "title" to "Dentist",
                "start" to "2026-12-12T09:00:00",
                "end" to "2026-12-12T10:00:00",
                "location" to "Clinic",
            ),
        )
        assertFalse(created.isError)
        assertTrue(created.content.contains("Created \"Dentist\""))
        assertTrue(created.content.contains("Personal"))
        val call = insertCall()!!
        assertEquals(localMillis("2026-12-12T09:00:00"), call.args["startMillis"])
        assertEquals(localMillis("2026-12-12T10:00:00"), call.args["endMillis"])
        assertEquals(false, call.args["allDay"])
        assertEquals("Clinic", call.args["location"])
        assertEquals("Create calendar event?", confirms.single().first)
        assertEquals(
            "Dentist\n2026-12-12T09:00:00 → 2026-12-12T10:00:00" +
                "\nClinic\nCalendar: Personal",
            confirms.single().second,
        )
    }

    @Test
    fun allDayDateOnlyBecomesUtcMidnightsOneDayByDefault() = runBlocking {
        val created = run(
            argsOf(
                "action" to "create",
                "calendar" to "Personal",
                "title" to "Holiday",
                "start" to "2026-12-25",
                "allDay" to true,
            ),
        )
        assertFalse(created.isError)
        val call = insertCall()!!
        assertEquals(utcMillis(2026, 12, 25), call.args["startMillis"])
        assertEquals(
            (24L * 60L * 60L * 1000L),
            (call.args["endMillis"] as Long) - (call.args["startMillis"] as Long),
        )
        assertEquals(true, call.args["allDay"])
        assertTrue(confirms.single().second.contains("2026-12-25 → one day"))
    }

    @Test
    fun badTimesFailBeforeAnyAskOrBridgeCall() = runBlocking {
        val bad = run(
            argsOf(
                "action" to "create",
                "calendar" to "Personal",
                "title" to "X",
                "start" to "nope",
            ),
        )
        assertTrue(bad.isError)
        assertTrue(bad.content.contains("start must be ISO 8601"))
        assertTrue(confirms.isEmpty())
        assertNull(insertCall())

        val badEnd = run(
            argsOf(
                "action" to "create",
                "calendar" to "Personal",
                "title" to "X",
                "start" to "2026-12-12T09:00:00",
                "end" to "nope",
            ),
        )
        assertTrue(badEnd.isError)
        assertTrue(badEnd.content.contains("end must be ISO 8601 (e.g. 2026-12-12T10:00:00)"))
        assertTrue(confirms.isEmpty())
    }

    @Test
    fun writesOffBlocksCreation() = runBlocking {
        val refused = run(
            argsOf(
                "action" to "create",
                "calendar" to "Personal",
                "title" to "X",
                "start" to "2026-12-12T09:00:00",
            ),
            settings = Settings(allowWrites = false),
        )
        assertTrue(refused.content.contains("Writes are disabled"))
        assertNull(insertCall())
    }

    // ---- calendar choice and delete (tools_test.dart 432-544) ---------------

    @Test
    fun listCalendarsShowsPrimaryAndWritability() = runBlocking {
        val r = run(argsOf("action" to "list"))
        assertFalse(r.isError)
        assertTrue(r.content.contains("Personal (a@gmail.com)"))
        assertTrue(r.content.contains("primary writable"))
        assertTrue(r.content.contains("Work (w@corp.example)"))
        assertTrue(r.content.contains("read-only"))
        assertEquals(
            "2 calendar(s)\n" +
                "- Personal (a@gmail.com)  primary writable  [id 1]\n" +
                "- Work (w@corp.example)  read-only  [id 2]",
            r.content,
        )
    }

    @Test
    fun searchResultsCarryTheEventId() = runBlocking {
        val r = run(
            argsOf("action" to "search", "calendar" to "Personal", "query" to "dentist"),
        )
        assertTrue(r.content.contains("[id 77]"))
        assertEquals(
            "1 event(s)\n- 2026-12-12 09:00  Dentist — Personal @ Clinic  [id 77]",
            r.content,
        )
        val call = platform.calls.last { it.method == "calendar" }
        assertEquals("dentist", call.args["query"])
        assertEquals(30, call.args["days"])
        assertEquals(20, call.args["max"])
        assertEquals("Personal", call.args["calendarName"])
    }

    @Test
    fun upcomingSearchCreateRequireACalendar() = runBlocking {
        for (action in listOf("upcoming", "search", "create", "delete")) {
            val r = run(
                argsOf(
                    "action" to action,
                    "title" to "X",
                    "start" to "2026-12-12T09:00:00",
                ),
            )
            assertTrue(action, r.isError)
            assertTrue(action, r.content.contains("calendar is required"))
        }
        assertTrue(confirms.isEmpty())
    }

    @Test
    fun createForwardsTheChosenCalendarName() = runBlocking {
        val created = run(
            argsOf(
                "action" to "create",
                "title" to "Standup",
                "start" to "2026-12-12T09:00:00",
                "calendar" to "Work",
            ),
        )
        assertFalse(created.isError)
        assertEquals("Work", insertCall()!!.args["calendarName"])
    }

    @Test
    fun deleteAsksFirstCancelNeverReachesTheBridge() = runBlocking {
        confirmAnswer = false
        val refused = run(
            argsOf("action" to "delete", "calendar" to "Personal", "eventId" to "77"),
        )
        assertTrue(refused.content.contains("Cancelled by the user."))
        assertNull(deleteCall())
    }

    @Test
    fun deleteForwardsTheId() = runBlocking {
        val deleted = run(
            argsOf("action" to "delete", "calendar" to "Personal", "eventId" to "77"),
        )
        assertTrue(deleted.content.contains("Deleted event 77."))
        val call = deleteCall()!!
        assertEquals("77", call.args["eventId"])
        assertEquals("Personal", call.args["calendarName"])
        assertEquals(
            "Delete calendar event?" to
                "Event id 77 on Personal will be permanently deleted.",
            confirms.single(),
        )
    }

    @Test
    fun deleteRejectsANonNumericIdBeforeAsking() = runBlocking {
        val bad = run(
            argsOf("action" to "delete", "calendar" to "Personal", "eventId" to "abc"),
        )
        assertTrue(bad.isError)
        assertTrue(bad.content.contains("eventId must be numeric"))
        assertTrue(confirms.isEmpty())
        assertNull(deleteCall())
    }

    // ---- extra Group 3 calendar coverage ------------------------------------

    @Test
    fun calendarAccessDeniedReturnsDartCopiesWithoutBridgeReads() = runBlocking {
        platform.calendarAccessResult = false
        val upcoming = run(argsOf("action" to "upcoming", "calendar" to "Personal"))
        assertTrue(upcoming.isError)
        assertEquals(
            "Calendar access is not granted. Ask the user to allow Calendar in " +
                "Settings, then try again.",
            upcoming.content,
        )
        val list = run(argsOf("action" to "list"))
        assertTrue(list.isError)
        assertEquals(
            "Calendar access is not granted. Ask the user to allow " +
                "Calendar in Settings, then try again.",
            list.content,
        )
        assertTrue(platform.calls.none { it.method == "calendar" || it.method == "calendars" })
    }

    @Test
    fun allDayWithExplicitEndUsesUtcMidnightsAndRejectsBadRange() = runBlocking {
        val created = run(
            argsOf(
                "action" to "create",
                "calendar" to "Personal",
                "title" to "Trip",
                "start" to "2026-12-25",
                "end" to "2026-12-28",
                "allDay" to true,
                "timeZone" to "Asia/Jerusalem",
                "description" to "pack",
            ),
        )
        assertFalse(created.isError)
        val call = insertCall()!!
        assertEquals(utcMillis(2026, 12, 25), call.args["startMillis"])
        assertEquals(utcMillis(2026, 12, 28), call.args["endMillis"])
        assertEquals("Asia/Jerusalem", call.args["timeZoneId"])
        assertEquals("pack", call.args["description"])

        val reversed = run(
            argsOf(
                "action" to "create",
                "calendar" to "Personal",
                "title" to "Trip",
                "start" to "2026-12-25",
                "end" to "2026-12-25",
                "allDay" to true,
            ),
        )
        assertTrue(reversed.isError)
        assertEquals("end must be after start", reversed.content)
    }

    @Test
    fun timedDefaultEndIsOneHourAfterStartAndBadRangeFails() = runBlocking {
        val created = run(
            argsOf(
                "action" to "create",
                "calendar" to "Personal",
                "title" to "Call",
                "start" to "2026-12-12T09:00:00",
            ),
        )
        assertFalse(created.isError)
        val call = insertCall()!!
        assertEquals(
            (60L * 60L * 1000L),
            (call.args["endMillis"] as Long) - (call.args["startMillis"] as Long),
        )
        assertTrue(confirms.single().second.contains("→ +1h"))

        val reversed = run(
            argsOf(
                "action" to "create",
                "calendar" to "Personal",
                "title" to "Call",
                "start" to "2026-12-12T10:00:00",
                "end" to "2026-12-12T09:00:00",
            ),
        )
        assertTrue(reversed.isError)
        assertEquals("end must be after start", reversed.content)
    }

    @Test
    fun upcomingDefaultsToSevenDaysAndClampsArguments() = runBlocking {
        val result = run(argsOf("action" to "upcoming", "calendar" to "Work"))
        assertFalse(result.isError)
        val defaultCall = platform.calls.last { it.method == "calendar" }
        assertEquals(7, defaultCall.args["days"])
        assertEquals(20, defaultCall.args["max"])

        val clamped = run(
            argsOf(
                "action" to "upcoming",
                "calendar" to "Personal",
                "days" to 999,
                "max" to 0,
            ),
        )
        assertFalse(clamped.isError)
        val call = platform.calls.last { it.method == "calendar" }
        assertEquals(366, call.args["days"])
        assertEquals(1, call.args["max"])
    }

    @Test
    fun emptyWindowAndEmptyCalendarListCopies() = runBlocking {
        platform.calendarResult = emptyList()
        assertEquals(
            "No events in that window.",
            run(argsOf("action" to "upcoming", "calendar" to "Personal")).content,
        )
        assertEquals(
            "No events matching \"dentist\" in that window.",
            run(
                argsOf("action" to "search", "calendar" to "Personal", "query" to "dentist"),
            ).content,
        )
        platform.calendarsResult = emptyList()
        assertEquals(
            "No visible calendars.",
            run(argsOf("action" to "list")).content,
        )
    }

    @Test
    fun unknownActionAndMissingTitleCopy() = runBlocking {
        val unknown = run(argsOf("action" to "sync"))
        assertTrue(unknown.isError)
        assertEquals(
            "action must be one of: upcoming, search, list, create, delete",
            unknown.content,
        )
        val noTitle = run(
            argsOf(
                "action" to "create",
                "calendar" to "Personal",
                "start" to "2026-12-12T09:00:00",
            ),
        )
        assertTrue(noTitle.isError)
        assertEquals("title is required", noTitle.content)
    }

    @Test
    fun platformErrorSurfacesAsToolError() = runBlocking {
        platform.calendarInsertError = IllegalStateException("No writable calendar on this phone.")
        val failed = run(
            argsOf(
                "action" to "create",
                "calendar" to "Personal",
                "title" to "Dentist",
                "start" to "2026-12-12T09:00:00",
            ),
        )
        assertTrue(failed.isError)
        assertEquals("No writable calendar on this phone.", failed.content)
    }

    @Test
    fun calendarSchemaAndDescriptionMatchDart() {
        val def = tool("calendar")
        assertEquals(
            "The phone calendar, one tool: action=upcoming lists the next " +
                "days (days/max), action=search finds events by title words " +
                "(query, days/max), action=list shows calendars to choose from, " +
                "action=create adds an event (title/start/end ISO 8601, optional " +
                "description/location/allDay/timeZone; calendar name required; asks first), " +
                "action=delete removes one event by id from search results " +
                "(asks first). Google calendars with guests/reminders: use_mcp.",
            def.description,
        )
        val params = def.parameters
        assertFalse(def.destructive)
        assertEquals(
            listOf("action"),
            params["required"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        val props = params["properties"]!!.jsonObject
        assertEquals(
            listOf("upcoming", "search", "list", "create", "delete"),
            props["action"]!!.jsonObject["enum"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals(1, props["days"]!!.jsonObject["minimum"]!!.jsonPrimitive.content.toInt())
        assertEquals(366, props["days"]!!.jsonObject["maximum"]!!.jsonPrimitive.content.toInt())
        assertEquals("boolean", props["allDay"]!!.jsonObject["type"]!!.jsonPrimitive.content)
    }

    @Test
    fun writeGuardAlsoBlocksDelete() = runBlocking {
        val refused = run(
            argsOf("action" to "delete", "calendar" to "Personal", "eventId" to "77"),
            settings = Settings(allowWrites = false, permissionMode = PermissionMode.MANUAL),
        )
        assertTrue(refused.isError)
        assertTrue(refused.content.contains("Writes are disabled"))
        assertTrue(confirms.isEmpty())
    }
}
