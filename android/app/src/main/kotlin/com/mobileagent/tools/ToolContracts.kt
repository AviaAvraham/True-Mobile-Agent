// Kotlin - tools/ToolContracts.kt - tool result/context/def/provider contracts
//
// Phase 4a defines the interfaces the agent loop (4b) and the built-in tool
// implementations (Phase 5) target. Dart's ToolContext reached out to static
// singletons (Device, stores, Device.captureUi); here every dependency is
// injected so tools stay testable without Android.
package com.mobileagent.tools

import android.app.Application
import com.mobileagent.agent.PermissionGate
import com.mobileagent.model.Attachment
import com.mobileagent.model.MacroStep
import com.mobileagent.model.Settings
import com.mobileagent.storage.MacroStore
import com.mobileagent.storage.MemoryStore
import com.mobileagent.storage.RoutineStore
import com.mobileagent.storage.RuntimeConfigStore
import com.mobileagent.storage.SettingsStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.isActive
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

class ToolResult(
    val content: String,
    val images: List<Attachment> = emptyList(),
    val isError: Boolean = false,
) {
    companion object {
        fun error(message: String): ToolResult = ToolResult(message, isError = true)
        fun ok(message: String): ToolResult = ToolResult(message)
    }
}

/** One option of an MCP elicitation approval form. */
data class ElicitOption(val value: String, val label: String)

/** Result of [ToolContext.askDetailed]: whether the action may run and whether
 * the user was actually shown a confirmation. */
data class AskResult(val ok: Boolean, val asked: Boolean)

class ToolContext(
    /** Mutable on purpose: the agent loop re-reads live settings every step,
     * so a permission-mode change made mid-run applies from the next batch. */
    var settings: Settings,
    val confirm: suspend (title: String, body: String) -> Boolean,
    val storageRoot: String,
    /** Server-driven approval form (MCP elicitation): shows [title]/[body]
     * with the server's exact [options], returns the chosen value or null. */
    val elicit: (suspend (title: String, body: String, options: List<ElicitOption>) -> String?)? = null,
    val cancelScope: CoroutineScope? = null,
    val isCancelled: () -> Boolean = { cancelScope?.isActive == false },
    /** Tool calls that already succeeded in this run; used by save_macro. */
    val recordedSteps: () -> List<MacroStep> = { emptyList() },
    /** Executes a tool by name; wired by the engine so run_macro can replay steps. */
    val runner: (suspend (tool: String, args: JsonObject) -> ToolResult)? = null,
    /** Connected MCP servers for this run (use_mcp discovery reads their
     * cached catalogs); empty when none are connected. */
    val mcpServers: List<McpServerConfig> = emptyList(),
    /** Wire names of MCP tools activated via use_mcp this run. Their schemas
     * enter the request only after activation — never upfront. */
    val activatedMcp: MutableSet<String> = mutableSetOf(),
    val app: Application? = null,
    val platform: ToolPlatform? = null,
    val memory: MemoryStore? = null,
    val macros: MacroStore? = null,
    val routines: RoutineStore? = null,
    val runtimeConfig: RuntimeConfigStore? = null,
    val settingsStore: SettingsStore? = null,
    /** Loads configured MCP servers for self_test; defaults to [mcpServers]. */
    val mcpServersLoader: (suspend () -> List<McpServerConfig>)? = null,
    /** Platform capabilities (see PlatformFacade.capabilities). */
    val capabilities: Map<String, Any?> = emptyMap(),
    /** Applied agent-config.json overrides for this run, if any. */
    val runtimeOverrides: Map<String, JsonElement> = emptyMap(),
    val permissionGate: PermissionGate = PermissionGate.shared,
) {
    /** True between start_screen_control and stop_screen_control in this run.
     * Screen tools refuse to run without it — control is explicit, not implied
     * by the run merely existing. */
    var screenSession: Boolean = false

    /** True if start_screen_control succeeded at least once during this run. */
    var hadScreenSession: Boolean = false

    /** True when the most recent stop_screen_control left the target app on screen. */
    var stayedInApp: Boolean = false

    /** Detach slot for the run_command currently in flight. The agent loop runs
     * one tool call at a time, so a single slot is safe; completing it with a
     * native job id ends the tool call early while the command keeps running. */
    var commandDetach: CompletableDeferred<Int?>? = null

    val canWrite: Boolean get() = settings.allowWrites

    fun hasCapability(name: String): Boolean = capabilities[name] == true

    /**
     * Router for every confirmation: manual asks, auto classifies, unrestricted
     * acts. Destructive file work passes [flagged] so a classifier failure
     * still falls back to asking. Cancellation is re-checked after the gate
     * and after the user's answer, so a Stop pressed mid-ask cannot execute.
     */
    suspend fun askDetailed(
        title: String,
        body: String,
        flagged: Boolean = true,
        hardFlagged: Boolean = false,
        cacheKey: String? = null,
    ): AskResult {
        if (isCancelled()) return AskResult(ok = false, asked = false)
        val mustAsk = permissionGate.shouldAsk(
            settings,
            "$title $body",
            flaggedByPattern = flagged,
            hardFlagged = hardFlagged,
            cacheKey = cacheKey,
            isCancelled = isCancelled,
        )
        if (isCancelled()) return AskResult(ok = false, asked = false)
        if (!mustAsk) return AskResult(ok = true, asked = false)
        val ok = confirm(title, body)
        return AskResult(ok = ok && !isCancelled(), asked = true)
    }

    suspend fun ask(
        title: String,
        body: String,
        flagged: Boolean = true,
        hardFlagged: Boolean = false,
        cacheKey: String? = null,
    ): Boolean = askDetailed(
        title,
        body,
        flagged = flagged,
        hardFlagged = hardFlagged,
        cacheKey = cacheKey,
    ).ok
}

class ToolDef(
    val name: String,
    val description: String,
    val parameters: JsonObject,
    val destructive: Boolean = false,
    val run: suspend (JsonObject, ToolContext) -> ToolResult,
) {
    val schema: JsonObject
        get() = buildJsonObject {
            put("type", "function")
            putJsonObject("function") {
                put("name", name)
                put("description", description)
                put("parameters", parameters)
            }
        }
}

/** Tools that need the accessibility service. Hidden on platforms without it. */
val screenToolNames: Set<String> = setOf(
    "start_screen_control",
    "stop_screen_control",
    "drive_screen_control",
    "screenshot",
    "screen_ui",
    "ui_snapshot",
    "ui_dump",
    "ui_find",
    "ui_tap_text",
    "ui_scroll_to",
    "ui_wait_for",
    "ui_do",
    "ui_hash",
    "tap",
    "tap_sequence",
    "long_press",
    "swipe",
    "type_text",
    "press",
)

fun isScreenTool(name: String): Boolean = name in screenToolNames

/**
 * Capability filtering from `buildTools()`: screen tools need screenControl,
 * open_app needs apps, screenshot needs screenshots, web_* need browser.
 */
fun filterToolsForCapabilities(
    defs: List<ToolDef>,
    capabilities: Map<String, Any?>,
): List<ToolDef> {
    var tools = defs
    if (capabilities["screenControl"] != true) {
        tools = tools.filterNot { it.name in screenToolNames }
    }
    if (capabilities["apps"] == false) {
        tools = tools.filterNot { it.name == "open_app" }
    }
    if (capabilities["screenshots"] == false) {
        tools = tools.filterNot { it.name == "screenshot" }
    }
    if (capabilities["browser"] == false) {
        tools = tools.filterNot { it.name.startsWith("web_") }
    }
    return tools
}

/**
 * Source of tools for the agent loop: list definitions, call by name, and
 * apply optional gating/filtering hooks (capabilities, screen session).
 */
interface ToolProvider {
    fun defs(ctx: ToolContext): List<ToolDef>

    /** Optional hook: filter the defs offered to the model for this context. */
    fun filter(defs: List<ToolDef>, ctx: ToolContext): List<ToolDef> = defs

    suspend fun call(name: String, args: JsonObject, ctx: ToolContext): ToolResult
}

/**
 * Default [ToolProvider] over a static list. [gate] runs before the tool and
 * may short-circuit with an error/refusal result; the agent loop uses it for
 * the screen-session gate.
 */
class ToolRegistry(
    private val tools: List<ToolDef>,
    private val gate: (ToolDef, ToolContext) -> ToolResult? = { _, _ -> null },
) : ToolProvider {
    private val byName: Map<String, ToolDef> = tools.associateBy { it.name }

    override fun defs(ctx: ToolContext): List<ToolDef> = filter(tools, ctx)

    override suspend fun call(name: String, args: JsonObject, ctx: ToolContext): ToolResult {
        val tool = byName[name] ?: return ToolResult.error("Unknown tool: $name")
        gate(tool, ctx)?.let { return it }
        return tool.run(args, ctx)
    }
}

// ---- schema helpers (names after tools.dart _obj/_str/... ) -----------------

fun schemaObj(
    props: Map<String, JsonElement>,
    required: List<String> = emptyList(),
): JsonObject = buildJsonObject {
    put("type", "object")
    put("properties", JsonObject(props))
    put("required", buildJsonArray { required.forEach { add(JsonPrimitive(it)) } })
    put("additionalProperties", false)
}

fun schemaStr(description: String): JsonObject = buildJsonObject {
    put("type", "string")
    put("description", description)
}

fun schemaInt(description: String, min: Int? = null, max: Int? = null): JsonObject =
    buildJsonObject {
        put("type", "integer")
        put("description", description)
        if (min != null) put("minimum", min)
        if (max != null) put("maximum", max)
    }

fun schemaNum(description: String): JsonObject = buildJsonObject {
    put("type", "number")
    put("description", description)
}

fun schemaBool(description: String): JsonObject = buildJsonObject {
    put("type", "boolean")
    put("description", description)
}

fun schemaEnum(description: String, values: List<String>): JsonObject = buildJsonObject {
    put("type", "string")
    put("description", description)
    put("enum", JsonArray(values.map { JsonPrimitive(it) }))
}

/**
 * Reads a tool argument that describes a JSON array. The schema declares it as
 * a stringified JSON array (steps, points), but models sometimes send the array
 * directly; accept both and return the JSON text for the caller to parse.
 */
fun jsonArrayArgText(args: JsonObject, name: String): String? =
    when (val value = args[name]) {
        is JsonArray -> value.toString()
        is JsonPrimitive -> if (value.isString) value.content.trim().ifEmpty { null } else null
        else -> null
    }
