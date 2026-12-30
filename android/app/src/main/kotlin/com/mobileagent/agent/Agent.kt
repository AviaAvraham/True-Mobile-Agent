// Kotlin - agent/Agent.kt - Phase 4b port of lib/core/agent.dart (the tool loop)
//
// The engine is deliberately host-agnostic: LLM calls go through an injected
// [LlmClient] factory, tools through [ToolProvider] + [McpToolSource], memory
// through [MemoryStore], and every transcript/status/confirm side effect goes
// through [AgentHooks]. RunController owns the app-scoped lifecycle.
package com.mobileagent.agent

import android.app.Application
import com.mobileagent.llm.LlmClient
import com.mobileagent.llm.LlmException
import com.mobileagent.model.AssistantTurn
import com.mobileagent.model.ChatMessage
import com.mobileagent.model.MacroStep
import com.mobileagent.model.Role
import com.mobileagent.model.Settings
import com.mobileagent.model.asArrayOrNull
import com.mobileagent.model.asStringOrNull
import com.mobileagent.model.buildSystemPrompt
import com.mobileagent.model.isRunningText
import com.mobileagent.model.runningRowText
import com.mobileagent.platform.PlatformFacade
import com.mobileagent.storage.MacroStore
import com.mobileagent.storage.MemoryStore
import com.mobileagent.storage.RoutineStore
import com.mobileagent.storage.RuntimeConfigStore
import com.mobileagent.storage.SettingsStore
import com.mobileagent.tools.ElicitOption
import com.mobileagent.tools.McpToolSource
import com.mobileagent.tools.PlatformFacadeToolPlatform
import com.mobileagent.tools.ToolContext
import com.mobileagent.tools.ToolDef
import com.mobileagent.tools.ToolProvider
import com.mobileagent.tools.ToolRegistry
import com.mobileagent.tools.ToolResult
import com.mobileagent.tools.filterToolsForCapabilities
import com.mobileagent.tools.screenToolNames
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
/** Summary of how a run finished so the host can reconcile screen control. */
data class AgentRunOutcome(
    val hadScreenSession: Boolean = false,
    val stayedInApp: Boolean = false,
    val failed: Boolean = false,
)

/** Side effects the loop needs from its host (RunController in the app, a
 * fake sink in AgentLoopTest). Mirrors Dart's AgentHooks 1:1. */
class AgentHooks(
    val settings: suspend () -> Settings,
    val append: (ChatMessage) -> Unit,
    val update: (String, (ChatMessage) -> ChatMessage) -> Unit,
    val setStatus: (String?) -> Unit,
    val confirm: suspend (String, String) -> Boolean,
    /** Server-driven approval form (MCP elicitation); null = no host form. */
    val elicit: (suspend (String, String, List<ElicitOption>) -> String?)? = null,
    val isCancelled: () -> Boolean = { false },
    val onChanged: () -> Unit = {},
    val sessionId: String? = null,
    val capabilities: Map<String, Boolean> = mapOf("screenControl" to true),
    /** Pulls a message the user typed while this run was live. The host has
     * already added it to the transcript; the engine only feeds it to the model. */
    val takeQueued: (() -> ChatMessage?)? = null,
    /** Reserves a transcript row for a streamed run_command and returns the
     * completer the tool call races against. Null disables streaming. */
    val beginCommand: ((String) -> CompletableDeferred<Int?>)? = null,
    /** Reports final screen-session and failure flags when the run finishes. */
    val onOutcome: (AgentRunOutcome) -> Unit = {},
)

class Agent(
    private val hooks: AgentHooks,
    private val tools: ToolProvider = ToolRegistry(emptyList()),
    private val mcp: McpToolSource? = null,
    private val memoryStore: MemoryStore? = null,
    private val platform: PlatformFacade? = null,
    private val app: Application? = null,
    private val macros: MacroStore? = null,
    private val routines: RoutineStore? = null,
    private val runtimeConfig: RuntimeConfigStore? = null,
    private val settingsStore: SettingsStore? = null,
    private val permissionGate: PermissionGate = PermissionGate.shared,
    /** Device info for the system prompt (storageRoot, model, screen size...). */
    private val deviceInfo: suspend () -> Map<String, Any?> = { emptyMap() },
    /** Overlay status text while a screen tool runs (Device.showControlIndicator). */
    private val showIndicator: suspend (String) -> Unit = {},
    private val llmFactory: (Settings, String?) -> LlmClient = { s, sid ->
        LlmClient(s, sessionId = sid)
    },
    /** Tools do blocking file/network work; keep it off the UI thread (Dart
     * ran all tool I/O asynchronously). */
    private val toolDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val log: (String) -> Unit = {},
) {

    suspend fun run(history: List<ChatMessage>): AgentRunOutcome {
        var settings = hooks.settings()
        val mcpServers = try {
            mcp?.loadServers() ?: emptyList()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
        val device = fetchDeviceInfo()
        val memory = try {
            withContext(toolDispatcher) { memoryStore?.read() ?: "" }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            ""
        }

        val executed = mutableListOf<MacroStep>()
        val capabilities: Map<String, Any?> = hooks.capabilities
        val runtimeOverrides: Map<String, JsonElement> = try {
            withContext(toolDispatcher) { runtimeConfig?.read() ?: emptyMap() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyMap()
        }

        lateinit var ctx: ToolContext
        var baseByName: Map<String, ToolDef> = emptyMap()
        ctx = ToolContext(
            settings = settings,
            confirm = { title, body -> hooks.confirm(title, body) },
            storageRoot = (device["storageRoot"] as? String) ?: "/storage/emulated/0",
            elicit = hooks.elicit,
            isCancelled = hooks.isCancelled,
            recordedSteps = { executed.toList() },
            runner = { name, args ->
                if (name == "run_macro" || name == "save_macro") {
                    ToolResult.error("Macros cannot call other macros.")
                } else {
                    val tool = baseByName[name]
                    if (tool == null) {
                        ToolResult.error("Unknown tool: $name")
                    } else if (name in screenToolNames &&
                        name != "start_screen_control" &&
                        !ctx.screenSession
                    ) {
                        ToolResult.error(
                            "Screen control is not started. Call start_screen_control first.",
                        )
                    } else {
                        tools.call(name, args, ctx)
                    }
                }
            },
            mcpServers = mcpServers,
            app = app,
            platform = platform?.let { PlatformFacadeToolPlatform(it) },
            memory = memoryStore,
            macros = macros,
            routines = routines,
            runtimeConfig = runtimeConfig,
            settingsStore = settingsStore,
            mcpServersLoader = mcp?.let { source -> { source.loadServers() } },
            capabilities = capabilities,
            runtimeOverrides = runtimeOverrides,
            permissionGate = permissionGate,
        )
        baseByName = filterToolsForCapabilities(
            tools.filter(tools.defs(ctx), ctx),
            capabilities,
        ).associateBy { it.name }

        val wire = mutableListOf<JsonObject>()
        for (message in history) {
            if (message.role == Role.ASSISTANT && message.streaming) continue
            if (message.role == Role.ASSISTANT && message.isError) continue
            if (message.role == Role.TOOL &&
                (isRunningText(message.text) || message.text.isEmpty())
            ) {
                continue
            }
            if (message.role == Role.ASSISTANT &&
                message.text.isEmpty() &&
                message.toolCalls.isEmpty()
            ) {
                continue
            }
            wire.add(message.toWire())
        }
        repairWire(wire)
        wire.add(
            0,
            buildJsonObject {
                put("role", "system")
                put(
                    "content",
                    buildSystemPrompt(settings, device, hooks.capabilities, memory),
                )
            },
        )

        var failed = false
        var cancelled = false
        fun currentOutcome(): AgentRunOutcome = AgentRunOutcome(
            hadScreenSession = ctx.hadScreenSession,
            stayedInApp = ctx.stayedInApp,
            failed = failed,
        )

        try {
            // Run-wide counters for the intent nudge and the batching hint.
            var intentNudges = 0
            var lastToolError = false
            var snapshotTurns = 0
            var batchHintShown = false
            var byName = emptyMap<String, ToolDef>()
            var mcpNames = emptySet<String>()

            var step = 0
            while (settings.maxSteps <= 0 || step < settings.maxSteps) {
                if (hooks.isCancelled()) return currentOutcome()
                // Live settings per step: a mode/permission change made mid-run
                // applies from this batch.
                settings = hooks.settings()
                ctx.settings = settings
                if (snapshotTurns >= 3 && !batchHintShown) {
                    batchHintShown = true
                    wire.add(
                        jsonObject(
                            "role" to "user",
                            "content" to
                                "You have taken several single-step screen reads this run. If the " +
                                "next steps are predictable from the labels you already saw, use " +
                                "drive_screen_control with tapText/waitFor steps in ONE call " +
                                "instead of snapshot-per-step turns.",
                        ),
                    )
                }

                hooks.setStatus(if (step == 0) "thinking" else "thinking (step ${step + 1})")
                val messageId = newId()
                hooks.append(ChatMessage(id = messageId, role = Role.ASSISTANT, streaming = true))

                val turn: AssistantTurn = try {
                    val prepared = prepare(wire)
                    val baseDefs = filterToolsForCapabilities(
                        tools.filter(tools.defs(ctx), ctx),
                        capabilities,
                    )
                    val mcpDefs = try {
                        mcp?.toolDefs(mcpServers, ctx.activatedMcp) ?: emptyList()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        emptyList()
                    }
                    val activeTools = baseDefs + mcpDefs
                    byName = activeTools.associateBy { it.name }
                    mcpNames = mcpDefs.map { it.name }.toSet()
                    val toolSchemas = activeTools.map { it.schema }
                    askWithFallback(
                        settings = settings,
                        messages = prepared,
                        tools = toolSchemas,
                        onDelta = { delta ->
                            hooks.update(messageId) { message ->
                                message.copyWith(text = message.text + delta)
                            }
                        },
                        onReasoning = { delta ->
                            hooks.update(messageId) { message ->
                                message.copyWith(reasoning = message.reasoning + delta)
                            }
                        },
                    )
                } catch (e: LlmException) {
                    hooks.update(messageId) { message ->
                        message.copyWith(
                            text = if (message.text.isEmpty()) {
                                e.message
                            } else {
                                "${message.text}\n\n[stopped: ${e.message}]"
                            },
                            isError = true,
                            streaming = false,
                        )
                    }
                    hooks.setStatus(null)
                    failed = true
                    return currentOutcome()
                }

                if (turn.finishReason == "length" && turn.toolCalls.isEmpty()) {
                    hooks.update(messageId) { message ->
                        message.copyWith(
                            text = "${message.text}\n\n[the model hit its output limit mid-answer; " +
                                "ask for a shorter reply or ask it to continue]",
                            streaming = false,
                            isError = true,
                        )
                    }
                    hooks.setStatus(null)
                    failed = true
                    return currentOutcome()
                }

                val assistant = ChatMessage(
                    id = messageId,
                    role = Role.ASSISTANT,
                    text = turn.text,
                    reasoning = turn.reasoning,
                    toolCalls = turn.toolCalls,
                    usage = turn.usage,
                )
                hooks.update(messageId) { assistant }
                log(
                    "agent turn step=$step model=${settings.model} finish=${turn.finishReason} " +
                        "calls=${turn.toolCalls.size} textLen=${turn.text.length} " +
                        "reasoningLen=${turn.reasoning.length}",
                )
                wire.add(assistant.toWire())
                hooks.onChanged()

                if (turn.toolCalls.isNotEmpty()) {
                    // Progress forgives narration: the nudge cap bounds
                    // consecutive narration-only turns, not a long drive.
                    intentNudges = 0
                    if (turn.toolCalls.any { it.name == "ui_snapshot" }) {
                        snapshotTurns++
                    }
                }
                if (turn.toolCalls.isEmpty()) {
                    // Narration-only cutoff: models sometimes end a turn
                    // announcing the next action with no tool call. Nudge
                    // back instead — bounded, so a real answer ends the run.
                    if (intentNudges < 2 &&
                        (looksLikeIntent(turn.text) || lastToolError)
                    ) {
                        intentNudges++
                        wire.add(
                            jsonObject(
                                "role" to "user",
                                "content" to
                                    "You ended your turn with narration but no tool call, which stops the run. " +
                                    "If you intended to act, emit the tool call now. " +
                                    "Reply with plain text only when the task is actually finished " +
                                    "or you are asking the user a question.",
                            ),
                        )
                        step++
                        continue
                    }
                    hooks.setStatus(null)
                    return currentOutcome()
                }

                // Images must arrive after every tool result of this turn, or
                // providers reject a user message between tool responses.
                val imageMessages = mutableListOf<ChatMessage>()

                for (call in turn.toolCalls) {
                    if (hooks.isCancelled()) return currentOutcome()
                    val rowId = newId()
                    val tool = byName[call.name]
                    hooks.append(
                        ChatMessage(
                            id = rowId,
                            role = Role.TOOL,
                            toolCallId = call.id,
                            toolName = call.name,
                            toolArgs = call.arguments,
                            text = runningRowText,
                        ),
                    )
                    hooks.setStatus(call.name.replace('_', ' '))

                    var result: ToolResult
                    if (tool == null) {
                        result = ToolResult.error("Unknown tool: ${call.name}")
                    } else if (call.name in screenToolNames &&
                        call.name != "start_screen_control" &&
                        !ctx.screenSession
                    ) {
                        result = ToolResult.error(
                            "Screen control is not started. Call start_screen_control first.",
                        )
                    } else {
                        if (call.name in screenToolNames) {
                            try {
                                showIndicator(humanToolLabel(call.name))
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                // The indicator is best-effort; the tool run matters.
                            }
                        }
                        val args: JsonObject = try {
                            parseArguments(call.arguments)
                        } catch (e: Exception) {
                            if (e is CancellationException) throw e
                            val limitHit = turn.finishReason == "length"
                            result = ToolResult.error(
                                "Arguments were not valid JSON (" +
                                    (if (limitHit) {
                                        "the reply was cut off by the output limit; write smaller pieces"
                                    } else {
                                        e.toString()
                                    }) +
                                    ").",
                            )
                            hooks.update(rowId) { message ->
                                message.copyWith(text = result.content, isError = true)
                            }
                            wire.add(
                                ChatMessage(
                                    id = rowId,
                                    role = Role.TOOL,
                                    toolCallId = call.id,
                                    text = result.content,
                                ).toWire(),
                            )
                            continue
                        }
                        // run_command alone is detachable: the host reserves
                        // the row and hands back a slot the user's
                        // Move-to-background can complete.
                        var commandDetach: CompletableDeferred<Int?>? = null
                        if (call.name == "run_command") {
                            commandDetach = hooks.beginCommand?.invoke(rowId)
                            ctx.commandDetach = commandDetach
                        }
                        try {
                            result = withContext(toolDispatcher) {
                                if (call.name in mcpNames) {
                                    tool.run(args, ctx)
                                } else {
                                    tools.call(call.name, args, ctx)
                                }
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            result = ToolResult.error(e.message ?: e.toString())
                        } finally {
                            if (commandDetach != null) ctx.commandDetach = null
                        }
                        // Refused steps return ok('Cancelled…') — never record
                        // those: a replay would execute a declined action.
                        if (!result.isError &&
                            !result.content.startsWith("Cancelled by the user")
                        ) {
                            executed.add(MacroStep(tool = call.name, args = args))
                        }
                        lastToolError = result.isError
                    }

                    val text = if (result.content.length > 9000) {
                        "${result.content.substring(0, 9000)}\n[truncated]"
                    } else {
                        result.content
                    }
                    val isError = result.isError
                    hooks.update(rowId) { message ->
                        message.copyWith(text = text, isError = isError)
                    }
                    wire.add(
                        ChatMessage(
                            id = rowId,
                            role = Role.TOOL,
                            toolCallId = call.id,
                            text = text,
                        ).toWire(),
                    )

                    if (result.images.isNotEmpty()) {
                        val note = ChatMessage(
                            id = newId(),
                            role = Role.USER,
                            text = "[image from ${call.name}]",
                            images = result.images,
                        )
                        imageMessages.add(note)
                    }
                    hooks.onChanged()
                }

                for (note in imageMessages) {
                    hooks.append(note)
                    wire.add(note.toWire())
                }

                // A message typed during the run lands between tool batches.
                val injected = hooks.takeQueued?.invoke()
                if (injected != null) {
                    wire.add(injected.toWire())
                    hooks.onChanged()
                }

                if (hooks.isCancelled()) return currentOutcome()
                step++
            }

            if (settings.maxSteps > 0) {
                failed = true
                hooks.setStatus(null)
                hooks.append(
                    ChatMessage(
                        id = newId(),
                        role = Role.ASSISTANT,
                        text = "Step limit reached (${settings.maxSteps}). Say \"continue\" and I will keep going.",
                    ),
                )
            }
        } catch (e: CancellationException) {
            cancelled = true
            throw e
        } catch (e: Exception) {
            failed = true
            hooks.setStatus(null)
            hooks.append(
                ChatMessage(
                    id = newId(),
                    role = Role.ASSISTANT,
                    text = "Agent stopped: ${if (e is LlmException) e.message else e.toString()}",
                    isError = true,
                ),
            )
        } finally {
            if (!cancelled && !hooks.isCancelled()) {
                hooks.setStatus(null)
                hooks.onOutcome(currentOutcome())
            }
        }
        return currentOutcome()
    }

    /**
     * Tries the primary model, then each fallback, but only while nothing has
     * been streamed yet: switching models mid-answer would splice two replies.
     */
    private suspend fun askWithFallback(
        settings: Settings,
        messages: List<JsonObject>,
        tools: List<JsonObject>,
        onDelta: (String) -> Unit,
        onReasoning: (String) -> Unit,
    ): AssistantTurn {
        val chain = mutableListOf(settings.model)
        for (model in settings.fallbackModels) {
            if (model.isNotEmpty() && model != settings.model) chain.add(model)
        }
        var last: LlmException? = null
        for (i in chain.indices) {
            var emitted = false
            try {
                return llmFactory(settings.copyWith(model = chain[i]), hooks.sessionId).chat(
                    messages = messages,
                    tools = tools,
                    onDelta = { delta ->
                        emitted = true
                        onDelta(delta)
                    },
                    onReasoning = onReasoning,
                )
            } catch (e: LlmException) {
                last = e
                val status = e.status
                val retryable = status == 429 || (status ?: 0) >= 500
                if (!retryable || emitted || i == chain.size - 1) throw e
                hooks.setStatus("rate limited \u00b7 trying ${chain[i + 1]}")
            }
        }
        throw last ?: LlmException("No model answered.")
    }

    private suspend fun fetchDeviceInfo(): Map<String, Any?> = try {
        deviceInfo()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        emptyMap()
    }

    /**
     * Cheap size control, cache-first: drop the oldest image messages whole,
     * then drop whole messages from the oldest end. Every surviving message
     * keeps its exact bytes and nothing is ever prepended, so the provider's
     * cached prefix is still the prefix being sent.
     */
    private fun prepare(wire: MutableList<JsonObject>): List<JsonObject> {
        if (wire.size <= 2) return wire

        var chars = 0
        for (message in wire) chars += compact.encodeToString(JsonElement.serializer(), message).length
        if (chars < 700000 && wire.size < 200) return wire

        // Images are most of the weight: keep only the newest two image
        // messages, dropping the older ones whole.
        val imageIndexes = mutableListOf<Int>()
        for (i in 1 until wire.size) {
            if (wire[i]["role"].asStringOrNull() == "user" && wire[i]["content"] is JsonArray) {
                imageIndexes.add(i)
            }
        }
        var pruned: MutableList<JsonObject> = wire
        if (imageIndexes.size > 2) {
            val oldest = imageIndexes.take(imageIndexes.size - 2).toSet()
            pruned = wire.filterIndexed { index, _ -> index !in oldest }.toMutableList()
        }

        chars = 0
        for (message in pruned) chars += compact.encodeToString(JsonElement.serializer(), message).length
        if (chars < 400000 && pruned.size < 200) return pruned

        // Keep the recent tail; the cut only ever removes whole messages from
        // the oldest end, so survivors are byte-identical to a longer request.
        val system = wire.first()
        val kept: MutableList<JsonObject> = if (pruned.size <= 60) {
            pruned.drop(1).toMutableList()
        } else {
            pruned.takeLast(60).toMutableList()
        }
        repairWire(kept)
        dropLeadingTools(kept)

        chars = 0
        for (message in kept) chars += compact.encodeToString(JsonElement.serializer(), message).length
        if (chars < 700000) return listOf(system) + kept

        // Last resort: hard budget, newest messages win — but the latest user
        // turn and the newest tool result (with the assistant that called it)
        // always ride along, whatever they cost.
        var floor = kept.size
        for (i in kept.indices.reversed()) {
            if (kept[i]["role"].asStringOrNull() == "user") {
                floor = i
                break
            }
        }
        for (i in kept.indices.reversed()) {
            val message = kept[i]
            val calls = message["tool_calls"].asArrayOrNull()
            if (message["role"].asStringOrNull() == "assistant" &&
                calls != null &&
                calls.isNotEmpty()
            ) {
                floor = minOf(floor, i)
                break
            }
        }
        val small = mutableListOf<JsonObject>()
        var budget = 0
        for (i in kept.indices.reversed()) {
            val size = compact.encodeToString(JsonElement.serializer(), kept[i]).length
            if (i < floor && budget + size > 400000) break
            small.add(0, kept[i])
            budget += size
        }
        repairWire(small)
        dropLeadingTools(small)
        return listOf(system) + small
    }

    companion object {
        private const val NO_RESULT_TEXT =
            "[no result: the run was stopped before this tool finished]"
        private val compact = Json

        private fun newId(): String = MessageIds.next()

        private fun jsonObject(vararg pairs: Pair<String, String>): JsonObject =
            buildJsonObject {
                for ((key, value) in pairs) put(key, value)
            }

        private fun JsonObject.role(): String? = this["role"].asStringOrNull()

        private fun JsonObject.toolCallIdText(): String {
            val value = this["tool_call_id"]
            if (value == null || value is JsonNull) return ""
            return (value as? JsonPrimitive)?.content ?: value.toString()
        }

        private fun toolCallIdOf(call: JsonElement): String? {
            val obj = call as? JsonObject ?: return null
            val value = obj["id"] ?: return null
            if (value is JsonNull) return null
            return (value as? JsonPrimitive)?.content ?: value.toString()
        }

        /** Previous assistant turns keep their declared tool_calls, so any
         * missing result (stopped run, killed app) is filled in. */
        fun repairWire(wire: MutableList<JsonObject>) {
            var i = 0
            while (i < wire.size) {
                val message = wire[i]
                if (message.role() != "assistant") {
                    i++
                    continue
                }
                val calls = message["tool_calls"].asArrayOrNull()
                if (calls == null || calls.isEmpty()) {
                    i++
                    continue
                }
                val ids = mutableListOf<String>()
                for (call in calls) {
                    toolCallIdOf(call)?.let { ids.add(it) }
                }
                val answered = mutableSetOf<String>()
                var insertAt = i + 1
                while (insertAt < wire.size && wire[insertAt].role() == "tool") {
                    answered.add(wire[insertAt].toolCallIdText())
                    insertAt++
                }
                var shift = 0
                for (id in ids) {
                    if (id in answered) continue
                    wire.add(
                        insertAt + shift,
                        buildJsonObject {
                            put("role", "tool")
                            put("tool_call_id", id)
                            put("content", NO_RESULT_TEXT)
                        },
                    )
                    shift++
                }
                i = insertAt + shift
            }
        }

        /** Removes tool results whose assistant tool_calls message was cut off
         * at the head of a trimmed list; providers reject a leading orphan. */
        private fun dropLeadingTools(wire: MutableList<JsonObject>) {
            while (wire.isNotEmpty() && wire.first()["role"].asStringOrNull() == "tool") {
                wire.removeAt(0)
            }
        }

        private fun parseArguments(raw: String): JsonObject {
            if (raw.trim().isEmpty()) return JsonObject(emptyMap())
            val decoded = Json.parseToJsonElement(raw)
            return decoded as? JsonObject ?: JsonObject(emptyMap())
        }

        /** Overlay status text a watching user can parse, unlike raw tool names. */
        internal fun humanToolLabel(name: String): String = when (name) {
            "ui_snapshot" -> "Reading the screen"
            "screenshot" -> "Looking at the screen"
            "ui_do" -> "Working on the screen"
            "drive_screen_control" -> "Driving the screen"
            "ui_find" -> "Searching the screen"
            "ui_tap_text" -> "Tapping a button"
            "ui_scroll_to" -> "Scrolling to an item"
            "ui_wait_for" -> "Waiting for the screen"
            "ui_dump" -> "Inspecting the screen"
            "ui_hash" -> "Checking the screen"
            "tap" -> "Tapping"
            "tap_sequence" -> "Tapping in sequence"
            "long_press" -> "Long-pressing"
            "swipe" -> "Swiping"
            "type_text" -> "Typing"
            "press" -> "Pressing a button"
            "open_app" -> "Opening an app"
            "start_screen_control" -> "Starting screen control"
            "stop_screen_control" -> "Stopping screen control"
            else -> name.replace('_', ' ')
        }

        /** True when a text-only turn reads like announced intent ("I'll tap…"). */
        internal fun looksLikeIntent(text: String): Boolean {
            val t = text.lowercase()
            return t.contains("i'll") ||
                t.contains("i will") ||
                t.contains("let me") ||
                t.contains("i'm going to") ||
                t.contains("going to ") ||
                t.contains("tapping ") ||
                t.contains("opening ") ||
                t.contains("trying ") ||
                t.contains("checking ") ||
                t.contains("looking ") ||
                t.contains("working on") ||
                t.contains("now i")
        }
    }
}
