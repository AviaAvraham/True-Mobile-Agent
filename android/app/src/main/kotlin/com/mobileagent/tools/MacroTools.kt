// Kotlin - tools/MacroTools.kt - Phase 5a macro tools (tools.dart 2934-3029)
package com.mobileagent.tools

import com.mobileagent.model.asStringOrNull

internal fun saveMacroTool(): ToolDef = ToolDef(
    name = "save_macro",
    description = "Save the steps you just performed as a named macro that can be replayed " +
        "without thinking again. Use it when the user says \"remember how to do this\", " +
        "\"make that a macro\", or asks for a repeatable routine.",
    parameters = schemaObj(
        props = mapOf("name" to schemaStr("Short name, for example \"open-settings\"")),
        required = listOf("name"),
    ),
    run = save@{ args, ctx ->
        val name = (args["name"].asStringOrNull() ?: "").trim()
        if (name.isEmpty()) return@save ToolResult.error("name is required")
        val steps = ctx.recordedSteps().filter {
            it.tool != "save_macro" &&
                it.tool != "run_macro" &&
                // MCP steps have no replay runner (server-scoped tools):
                // recording them would abort a replay mid-flight, after
                // earlier side effects already ran.
                !it.tool.startsWith("mcp_")
        }
        if (steps.isEmpty()) {
            return@save ToolResult.error("Nothing recorded yet. Do the task once, then save it.")
        }
        val store = ctx.resolveMacros()
            ?: return@save ToolResult.error("Macro store is unavailable.")
        val macro = store.save(name, steps)
        ToolResult.ok(
            "Saved \"${macro.name}\" with ${macro.steps.size} steps. Replay with run_macro.",
        )
    },
)

internal fun runMacroTool(): ToolDef = ToolDef(
    name = "run_macro",
    description = "Replay a saved macro step by step, without the model deciding anything. " +
        "Each step is a tool call recorded earlier. Stops at the first failing step.",
    destructive = true,
    parameters = schemaObj(
        props = mapOf("name" to schemaStr("Macro name")),
        required = listOf("name"),
    ),
    run = run@{ args, ctx ->
        val name = (args["name"].asStringOrNull() ?: "").trim()
        val store = ctx.resolveMacros()
            ?: return@run ToolResult.error("Macro store is unavailable.")
        val macro = store.find(name)
            ?: return@run ToolResult.error("No macro named \"$name\".")
        if (macro.steps.isEmpty()) {
            return@run ToolResult.error("\"$name\" has no steps.")
        }
        val runner = ctx.runner
            ?: return@run ToolResult.error("Macro runner is not available.")
        val lines = mutableListOf<String>()
        var failed = false
        for (step in macro.steps) {
            if (ctx.isCancelled()) break
            val result = runner(step.tool, step.args)
            val firstLine = result.content.substringBefore('\n')
            lines.add("${step.tool}: $firstLine")
            // A refusal/cancel is a terminal outcome too: replay must not
            // continue past a step the user declined.
            val cancelled = firstLine.startsWith("Cancelled by the user") ||
                firstLine.startsWith("Run cancelled")
            if (result.isError || cancelled) {
                failed = true
                lines.add("stopped at ${step.tool}. Ask me to adapt it.")
                break
            }
        }
        val text = "\"${macro.name}\" (${macro.steps.size} steps):\n${lines.joinToString("\n")}"
        if (failed) ToolResult(text, isError = true) else ToolResult.ok(text)
    },
)

internal fun listMacrosTool(): ToolDef = ToolDef(
    name = "list_macros",
    description = "List saved macros with their step counts.",
    parameters = schemaObj(emptyMap()),
    run = list@{ _, ctx ->
        val store = ctx.resolveMacros()
            ?: return@list ToolResult.error("Macro store is unavailable.")
        val macros = store.list()
        if (macros.isEmpty()) return@list ToolResult.ok("No macros saved.")
        ToolResult.ok(
            macros.joinToString("\n") { "${it.name} — ${it.steps.size} steps" },
        )
    },
)

internal fun deleteMacroTool(): ToolDef = ToolDef(
    name = "delete_macro",
    description = "Remove a saved macro by name.",
    destructive = true,
    parameters = schemaObj(
        props = mapOf("name" to schemaStr("Macro name")),
        required = listOf("name"),
    ),
    run = del@{ args, ctx ->
        val name = (args["name"].asStringOrNull() ?: "").trim()
        val ok = ctx.ask("Delete macro?", "\"$name\" will be removed.")
        if (!ok) return@del ToolResult.ok("Cancelled by the user.")
        val store = ctx.resolveMacros()
            ?: return@del ToolResult.error("Macro store is unavailable.")
        val removed = store.delete(name)
        ToolResult.ok(if (removed) "Deleted \"$name\"." else "No macro named \"$name\".")
    },
)
