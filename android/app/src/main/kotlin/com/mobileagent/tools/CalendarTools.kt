// Kotlin - tools/CalendarTools.kt - Phase 5c calendar tool (tools.dart 2209-2261)
//
// One `calendar` tool covering upcoming/search/list/create/delete, with the
// Dart copies, ask bodies, write guard and all-day UTC-midnight convention.
package com.mobileagent.tools

import com.mobileagent.model.asLongOrNull
import com.mobileagent.model.asStringOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

internal fun calendarTool(): ToolDef = ToolDef(
    name = "calendar",
    description = "The phone calendar, one tool: action=upcoming lists the next " +
        "days (days/max), action=search finds events by title words " +
        "(query, days/max), action=list shows calendars to choose from, " +
        "action=create adds an event (title/start/end ISO 8601, optional " +
        "description/location/allDay/timeZone; calendar name required; asks first), " +
        "action=delete removes one event by id from search results " +
        "(asks first). Google calendars with guests/reminders: use_mcp.",
    parameters = schemaObj(
        props = mapOf(
            "action" to schemaEnum(
                "What to do",
                listOf("upcoming", "search", "list", "create", "delete"),
            ),
            "query" to schemaStr("search: words in the event title"),
            "days" to schemaInt("upcoming/search: days ahead", min = 1, max = 366),
            "max" to schemaInt("upcoming/search: max events", min = 1, max = 100),
            "title" to schemaStr("create: event title"),
            "start" to schemaStr(
                "create: start ISO 8601, e.g. 2026-12-12T09:00:00 (or a date when allDay)",
            ),
            "end" to schemaStr("create: end ISO 8601 (optional: +1 hour, or +1 day allDay)"),
            "description" to schemaStr("create: optional notes"),
            "location" to schemaStr("create: optional location"),
            "allDay" to schemaBool("create: all-day event; start/end are calendar dates"),
            "timeZone" to schemaStr("create: optional IANA timezone id, e.g. Asia/Jerusalem"),
            "calendar" to schemaStr(
                "Calendar display name from action=list. Required for upcoming/search/create/delete.",
            ),
            "eventId" to schemaStr("delete: event id from search results ([id N])"),
        ),
        required = listOf("action"),
    ),
    run = calendar@{ args, ctx ->
        val action = (args["action"].asStringOrNull() ?: "").trim()
        if (action in setOf("upcoming", "search", "create", "delete") &&
            (args["calendar"].asStringOrNull() ?: "").trim().isEmpty()
        ) {
            return@calendar ToolResult.error(
                "calendar is required for $action — call action=list to see calendar names",
            )
        }
        when (action) {
            "upcoming" -> calendarEvents(args, ctx, defaultDays = 7)
            "search" -> calendarEvents(args, ctx, defaultDays = 30)
            "list" -> listCalendars(ctx)
            "create" -> createCalendarEvent(args, ctx)
            "delete" -> deleteCalendarEvent(args, ctx)
            else -> ToolResult.error(
                "action must be one of: upcoming, search, list, create, delete",
            )
        }
    },
)

private suspend fun calendarEvents(
    args: JsonObject,
    ctx: ToolContext,
    defaultDays: Int,
): ToolResult {
    try {
        val platform = ctx.platform ?: return ToolResult.error("Calendar is unavailable.")
        if (!platform.calendarAccess()) {
            return ToolResult.error(
                "Calendar access is not granted. Ask the user to allow Calendar in " +
                    "Settings, then try again.",
            )
        }
        val query = (args["query"].asStringOrNull() ?: "").trim()
        val days = (args["days"].asLongOrNull()?.toInt() ?: defaultDays).coerceIn(1, 366)
        val max = (args["max"].asLongOrNull()?.toInt() ?: 20).coerceIn(1, 100)
        val events = platform.calendar(
            query = query,
            days = days,
            max = max,
            calendarName = (args["calendar"].asStringOrNull() ?: "").trim(),
        )
        if (events.isEmpty()) {
            return ToolResult.ok(
                if (query.isEmpty()) {
                    "No events in that window."
                } else {
                    "No events matching \"$query\" in that window."
                },
            )
        }
        val lines = events.joinToString("\n") { event ->
            val allDay = if (event["allDay"] == true) "  (all day)" else ""
            val location = (event["location"] as? String ?: "").trim()
            val calendar = (event["calendar"] as? String ?: "").trim()
            val eventId = event["eventId"]
            "- ${dartText(event["start"])}$allDay  ${dartText(event["title"])}" +
                (if (calendar.isEmpty()) "" else " — $calendar") +
                (if (location.isEmpty()) "" else " @ $location") +
                (if (eventId == null) "" else "  [id ${dartText(eventId)}]")
        }
        return ToolResult.ok("${events.size} event(s)\n$lines")
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        return ToolResult.error(e.message ?: e.toString())
    }
}

private suspend fun listCalendars(ctx: ToolContext): ToolResult {
    try {
        val platform = ctx.platform ?: return ToolResult.error("Calendar is unavailable.")
        if (!platform.calendarAccess()) {
            return ToolResult.error(
                "Calendar access is not granted. Ask the user to allow " +
                    "Calendar in Settings, then try again.",
            )
        }
        val calendars = platform.calendars()
        if (calendars.isEmpty()) return ToolResult.ok("No visible calendars.")
        val lines = calendars.joinToString("\n") { c ->
            val account = (c["account"] as? String ?: "").trim()
            val tags = buildList {
                if (c["primary"] == true) add("primary")
                add(if (c["writable"] == true) "writable" else "read-only")
            }.joinToString(" ")
            "- ${dartText(c["name"])}" +
                (if (account.isEmpty()) "" else " ($account)") +
                "  $tags  [id ${dartText(c["id"])}]"
        }
        return ToolResult.ok("${calendars.size} calendar(s)\n$lines")
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        return ToolResult.error(e.message ?: e.toString())
    }
}

private suspend fun createCalendarEvent(args: JsonObject, ctx: ToolContext): ToolResult {
    writeGuard(ctx)?.let { return it }
    val title = (args["title"].asStringOrNull() ?: "").trim()
    if (title.isEmpty()) return ToolResult.error("title is required")
    val allDay = isDartTrue(args["allDay"])
    val startRaw = (args["start"].asStringOrNull() ?: "").trim()
    val startParsed = parseIso8601(startRaw)
        ?: return ToolResult.error(
            "start must be ISO 8601 (e.g. 2026-12-12T09:00:00), got \"$startRaw\"",
        )
    val endRaw = (args["end"].asStringOrNull() ?: "").trim()
    val endParsed = if (endRaw.isEmpty()) null else parseIso8601(endRaw)
    if (endRaw.isNotEmpty() && endParsed == null) {
        return ToolResult.error(
            "end must be ISO 8601 (e.g. 2026-12-12T10:00:00), got \"$endRaw\"",
        )
    }
    val startMs: Long
    val endMs: Long
    if (allDay) {
        // All-day convention: UTC midnights, end exclusive.
        val startDate = startParsed.localDate()
        startMs = utcMidnight(startDate)
        val endDate = endParsed?.localDate() ?: startParsed.plusOneDayDate()
        endMs = utcMidnight(endDate)
        if (endMs <= startMs) return ToolResult.error("end must be after start")
    } else {
        startMs = startParsed.millis
        endMs = endParsed?.millis ?: (startParsed.millis + 60L * 60L * 1000L)
        if (endMs <= startMs) return ToolResult.error("end must be after start")
    }
    val location = (args["location"].asStringOrNull() ?: "").trim()
    val calendarName = (args["calendar"].asStringOrNull() ?: "").trim()
    val endLabel = if (endRaw.isEmpty()) {
        if (allDay) "one day" else "+1h"
    } else {
        endRaw
    }
    val ok = ctx.ask(
        "Create calendar event?",
        "$title\n$startRaw → $endLabel" +
            (if (location.isEmpty()) "" else "\n$location") +
            (if (calendarName.isEmpty()) "" else "\nCalendar: $calendarName"),
        flagged = true,
    )
    if (!ok) return ToolResult.ok("Cancelled by the user.")
    try {
        val platform = ctx.platform ?: return ToolResult.error("Calendar is unavailable.")
        val created = platform.calendarInsert(
            title = title,
            description = (args["description"].asStringOrNull() ?: "").trim(),
            location = location,
            startMs = startMs,
            endMs = endMs,
            allDay = allDay,
            timeZoneId = (args["timeZone"].asStringOrNull() ?: "").trim(),
            calendarName = calendarName,
        )
        return ToolResult.ok(
            "Created \"$title\" in calendar \"${dartText(created["calendar"])}\" " +
                "(id ${dartText(created["id"])}).",
        )
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        return ToolResult.error(e.message ?: e.toString())
    }
}

private suspend fun deleteCalendarEvent(args: JsonObject, ctx: ToolContext): ToolResult {
    writeGuard(ctx)?.let { return it }
    val rawId = (if (args["eventId"] == null || args["eventId"] is JsonNull) {
        ""
    } else {
        dartText(args["eventId"])
    }).trim()
    val id = rawId.toLongOrNull()
    if (id == null) {
        return ToolResult.error(
            "eventId must be numeric (from calendar search results), got \"$rawId\"",
        )
    }
    val calendarName = (args["calendar"].asStringOrNull() ?: "").trim()
    val ok = ctx.ask(
        "Delete calendar event?",
        "Event id $id on $calendarName will be permanently deleted.",
        flagged = true,
    )
    if (!ok) return ToolResult.ok("Cancelled by the user.")
    try {
        val platform = ctx.platform ?: return ToolResult.error("Calendar is unavailable.")
        platform.calendarDelete(id.toString(), calendarName = calendarName)
        return ToolResult.ok("Deleted event $id.")
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        return ToolResult.error(e.message ?: e.toString())
    }
}

// ---- ISO 8601 parsing (tolerant, Dart DateTime.tryParse subset) -------------

private class ParsedDateTime(
    val instant: Instant,
    val zone: ZoneId,
) {
    val millis: Long get() = instant.toEpochMilli()
    fun localDate(): LocalDate = instant.atZone(zone).toLocalDate()
    fun plusOneDayDate(): LocalDate =
        instant.plusSeconds(24L * 60L * 60L).atZone(zone).toLocalDate()
}

private val isoRe = Regex(
    """^([+-]?\d{4,6})-(\d{2})-(\d{2})""" +
        """(?:[T ](\d{2}):(\d{2})(?::(\d{2})(?:\.(\d+))?)?(Z|z|[+-]\d{2}:?\d{2})?)?$""",
)

private fun parseIso8601(raw: String): ParsedDateTime? {
    val m = isoRe.matchEntire(raw.trim()) ?: return null
    val g = m.groupValues
    val year = g[1].toIntOrNull() ?: return null
    val month = g[2].toIntOrNull() ?: return null
    val day = g[3].toIntOrNull() ?: return null
    val date = try {
        LocalDate.of(year, month, day)
    } catch (_: Exception) {
        return null
    }
    val hasTime = g[4].isNotEmpty()
    if (!hasTime) {
        val zone = ZoneId.systemDefault()
        return ParsedDateTime(date.atStartOfDay(zone).toInstant(), zone)
    }
    val hour = g[4].toIntOrNull() ?: return null
    val minute = g[5].toIntOrNull() ?: return null
    val second = if (g[6].isEmpty()) 0 else g[6].toIntOrNull() ?: return null
    val fraction = g[7]
    val nanos = if (fraction.isEmpty()) {
        0
    } else {
        val padded = (fraction + "000000000").substring(0, 9)
        padded.toIntOrNull() ?: return null
    }
    val local = try {
        LocalDateTime.of(date.year, date.monthValue, date.dayOfMonth, hour, minute, second, nanos)
    } catch (_: Exception) {
        return null
    }
    val zoneSpec = g[8]
    if (zoneSpec.isEmpty()) {
        val zone = ZoneId.systemDefault()
        return ParsedDateTime(local.atZone(zone).toInstant(), zone)
    }
    val offset = try {
        if (zoneSpec == "Z" || zoneSpec == "z") {
            ZoneOffset.UTC
        } else {
            val sign = zoneSpec[0]
            val digits = zoneSpec.substring(1).replace(":", "")
            val oh = digits.substring(0, 2).toInt()
            val om = if (digits.length >= 4) digits.substring(2, 4).toInt() else 0
            if (oh > 18 || om > 59) return null
            ZoneOffset.ofHoursMinutes(if (sign == '-') -oh else oh, if (sign == '-') -om else om)
        }
    } catch (_: Exception) {
        return null
    }
    // Dart returns a UTC DateTime whenever an explicit offset is present.
    return ParsedDateTime(local.toInstant(offset), ZoneOffset.UTC)
}

private fun utcMidnight(date: LocalDate): Long =
    date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
