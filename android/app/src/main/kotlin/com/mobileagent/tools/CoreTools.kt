// Kotlin - tools/CoreTools.kt - wait + memory built-ins
//
// wait landed with the Phase 4b vertical slice; remember/forget were upgraded
// to their full Dart behaviour in Phase 5a (ctx.memory resolver fallback).
package com.mobileagent.tools

import com.mobileagent.model.asDoubleOrNull
import com.mobileagent.model.asStringOrNull
import com.mobileagent.storage.MemoryStore
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonObject
import java.util.Locale
import kotlin.math.roundToLong

fun minimalTools(memory: MemoryStore? = null): List<ToolDef> = listOf(
    waitTool(),
    rememberTool(memory),
    forgetTool(memory),
)

internal fun waitTool(): ToolDef = ToolDef(
    name = "wait",
    description = "Wait for the UI to settle before the next action.",
    parameters = schemaObj(
        props = mapOf("seconds" to schemaNum("Seconds, max 10")),
        required = listOf("seconds"),
    ),
    run = { args, _ ->
        val seconds = (args["seconds"].asDoubleOrNull() ?: 1.0).coerceIn(0.2, 10.0)
        delay((seconds * 1000).roundToLong())
        ToolResult.ok("Waited ${String.format(Locale.US, "%.1f", seconds)}s")
    },
)

internal fun rememberTool(memory: MemoryStore? = null): ToolDef = ToolDef(
    name = "remember",
    description = "Save one durable fact about the user (a preference, a routine, a path they " +
        "always use). It is injected into every future session and visible in Settings. " +
        "Takes effect from the next message.",
    parameters = schemaObj(
        props = mapOf("note" to schemaStr("One short line, no secrets")),
        required = listOf("note"),
    ),
    run = remember@{ args, ctx ->
        val note = (args["note"].asStringOrNull() ?: "").trim()
        if (note.isEmpty()) return@remember ToolResult.error("note is required")
        if (note.length > 400) return@remember ToolResult.error("Keep it under 400 characters.")
        val ok = ctx.ask("Remember this?", note, flagged = false)
        if (!ok) return@remember ToolResult.ok("Cancelled by the user.")
        val store = ctx.resolveMemory(memory)
            ?: return@remember ToolResult.error("Memory is unavailable.")
        val line = store.append(note)
        ToolResult.ok("Remembered for later: $line")
    },
)

internal fun forgetTool(memory: MemoryStore? = null): ToolDef = ToolDef(
    name = "forget",
    description = "Drop remembered lines that contain a phrase. Use it when a fact is wrong " +
        "or the user asks you to forget something.",
    destructive = true,
    parameters = schemaObj(
        props = mapOf("match" to schemaStr("Phrase to remove")),
        required = listOf("match"),
    ),
    run = forget@{ args: JsonObject, ctx ->
        val match = (args["match"].asStringOrNull() ?: "").trim()
        if (match.isEmpty()) return@forget ToolResult.error("match is required")
        val ok = ctx.ask("Forget memory lines?", match)
        if (!ok) return@forget ToolResult.ok("Cancelled by the user.")
        val store = ctx.resolveMemory(memory)
            ?: return@forget ToolResult.error("Memory is unavailable.")
        val removed = store.remove(match)
        ToolResult.ok(
            if (removed == 0) "Nothing matched." else "Removed $removed line(s).",
        )
    },
)
