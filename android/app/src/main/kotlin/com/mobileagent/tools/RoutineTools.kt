// Kotlin - tools/RoutineTools.kt - Phase 5a routine tools (tools.dart 2839-2933)
package com.mobileagent.tools

import com.mobileagent.model.Routine
import com.mobileagent.model.asBoolOrNull
import com.mobileagent.model.asStringOrNull
import com.mobileagent.model.nowMicrosString
import kotlinx.coroutines.CancellationException
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val routineTimeFormat: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.US)

internal fun addRoutineTool(): ToolDef = ToolDef(
    name = "add_routine",
    description = "Schedule a daily prompt, like \"every morning at 7 summarise my calendar\". " +
        "At the set time the phone posts a notification; tapping it runs the prompt. " +
        "Use 24h HH:MM.",
    parameters = schemaObj(
        props = mapOf(
            "name" to schemaStr("Short name, for example \"morning\""),
            "time" to schemaStr("Local time, HH:MM"),
            "prompt" to schemaStr("What to ask the agent at that time"),
            "daily" to schemaBool("Repeat every day (default true)"),
        ),
        required = listOf("name", "time", "prompt"),
    ),
    run = add@{ args, ctx ->
        val guard = writeGuard(ctx)
        if (guard != null) return@add guard
        val name = (args["name"].asStringOrNull() ?: "").trim()
        val time = (args["time"].asStringOrNull() ?: "").trim()
        val prompt = (args["prompt"].asStringOrNull() ?: "").trim()
        val parts = time.split(":")
        if (parts.size != 2) return@add ToolResult.error("time must be HH:MM")
        val hour = parts[0].toIntOrNull()
        val minute = parts[1].toIntOrNull()
        if (hour == null || minute == null || hour < 0 || hour > 23 || minute < 0 || minute > 59) {
            return@add ToolResult.error("time must be HH:MM in 24h")
        }
        if (prompt.isEmpty()) return@add ToolResult.error("prompt is required")
        val ok = ctx.ask(
            "Schedule routine?",
            "\"$name\" at $time\n$prompt",
            flagged = false,
        )
        if (!ok) return@add ToolResult.ok("Cancelled by the user.")
        val store = ctx.resolveRoutines()
            ?: return@add ToolResult.error("Routine store is unavailable.")
        val routine = Routine(
            id = nowMicrosString(),
            name = name,
            hour = hour,
            minute = minute,
            prompt = prompt,
            daily = args["daily"].asBoolOrNull() ?: true,
        )
        val at = routine.nextRun()
        val atMillis = at.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        try {
            val platform = ctx.platform
                ?: return@add ToolResult.error("Routines are unavailable.")
            // Re-defining a name must not leave the old alarm firing in parallel.
            val previous = store.find(name)
            if (previous != null) platform.cancelRoutine(previous.id)
            val scheduled = platform.scheduleRoutine(
                routine.id,
                atMillis,
                prompt,
                daily = routine.daily,
                hour = routine.hour,
                minute = routine.minute,
            )
            if (!scheduled) return@add ToolResult.error("The system refused to schedule it.")
            store.save(routine)
            ToolResult.ok("Scheduled \"$name\" for ${at.format(routineTimeFormat)}.")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolResult.error(e.message ?: e.toString())
        }
    },
)

internal fun listRoutinesTool(): ToolDef = ToolDef(
    name = "list_routines",
    description = "List scheduled routines with their times.",
    parameters = schemaObj(emptyMap()),
    run = list@{ _, ctx ->
        val store = ctx.resolveRoutines()
            ?: return@list ToolResult.error("Routine store is unavailable.")
        val routines = store.list()
        if (routines.isEmpty()) return@list ToolResult.ok("No routines scheduled.")
        ToolResult.ok(
            routines.joinToString("\n") { "${it.name} — ${it.label}: ${it.prompt}" },
        )
    },
)

internal fun removeRoutineTool(): ToolDef = ToolDef(
    name = "remove_routine",
    description = "Cancel a scheduled routine by name.",
    destructive = true,
    parameters = schemaObj(
        props = mapOf("name" to schemaStr("Routine name")),
        required = listOf("name"),
    ),
    run = remove@{ args, ctx ->
        val name = (args["name"].asStringOrNull() ?: "").trim()
        val store = ctx.resolveRoutines()
            ?: return@remove ToolResult.error("Routine store is unavailable.")
        val routine = store.find(name)
            ?: return@remove ToolResult.ok("No routine named \"$name\".")
        val ok = ctx.ask(
            "Remove routine?",
            "\"$name\" — ${routine.label}: ${routine.prompt}",
        )
        if (!ok) return@remove ToolResult.ok("Cancelled by the user.")
        try {
            val platform = ctx.platform
                ?: return@remove ToolResult.error("Routines are unavailable.")
            platform.cancelRoutine(routine.id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Keep the record: deleting it while the alarm lives orphans a
            // routine that can never be cancelled from here again.
            return@remove ToolResult.error("Could not cancel the alarm: ${e.message}")
        }
        store.delete(name)
        return@remove ToolResult.ok("Removed \"$name\".")
    },
)
