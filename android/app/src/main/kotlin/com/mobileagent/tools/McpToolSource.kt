// Kotlin - tools/McpToolSource.kt - MCP tool surface and config types (Phase 5d)
//
// Shapes ported from lib/core/mcp.dart (McpToolSchema, McpServerConfig,
// mcpSlug) and tools.dart's McpToolSource seam. The Phase 5d implementation
// lives in com.mobileagent.mcp (McpRepository); the agent loop reads the
// server list once, offers dynamic mcp_* tools only for wire names activated
// via use_mcp this run, and dispatches calls through this interface.
package com.mobileagent.tools

import com.mobileagent.model.asLongOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.Locale

/** Dart mcp.dart default input schema (`_obj`-like object with no props). */
val defaultMcpInputSchema: JsonObject = buildJsonObject {
    put("type", "object")
    put("properties", JsonObject(emptyMap()))
}

private fun flexString(element: JsonElement?): String = when (element) {
    null, JsonNull -> ""
    is JsonPrimitive -> element.content
    else -> element.toString()
}

data class McpToolSchema(
    val name: String,
    val description: String = "",
    val inputSchema: JsonObject = defaultMcpInputSchema,
    val annotations: JsonObject = JsonObject(emptyMap()),
) {
    /** Convenience constructor matching the Phase 4a shape (`readOnly`). */
    constructor(
        name: String,
        description: String = "",
        inputSchema: JsonObject = defaultMcpInputSchema,
        readOnly: Boolean,
    ) : this(
        name = name,
        description = description,
        inputSchema = inputSchema,
        annotations = if (readOnly) {
            buildJsonObject { put("readOnlyHint", true) }
        } else {
            JsonObject(emptyMap())
        },
    )

    /** `annotations['readOnlyHint'] == true` (strict boolean, like Dart). */
    val readOnly: Boolean
        get() {
            val hint = annotations["readOnlyHint"] as? JsonPrimitive ?: return false
            return !hint.isString && hint.booleanOrNull == true
        }

    fun toJson(): JsonObject = buildJsonObject {
        put("name", name)
        put("description", description)
        put("inputSchema", inputSchema)
        put("annotations", annotations)
    }

    companion object {
        fun fromJson(raw: JsonElement?): McpToolSchema? {
            val obj = raw as? JsonObject ?: return null
            val name = flexString(obj["name"]).trim()
            if (name.isEmpty()) return null
            val schema = obj["inputSchema"] as? JsonObject ?: defaultMcpInputSchema
            val ann = obj["annotations"] as? JsonObject ?: JsonObject(emptyMap())
            return McpToolSchema(
                name = name,
                description = flexString(obj["description"]),
                inputSchema = schema,
                annotations = ann,
            )
        }
    }
}

data class McpServerConfig(
    val id: String = "",
    val name: String = "",
    val endpoint: String = "",
    val token: String = "",
    val enabled: Boolean = true,
    val tools: List<McpToolSchema> = emptyList(),
    val lastError: String = "",
    val refreshToken: String = "",
    val clientId: String = "",
    val clientSecret: String = "",
    val accessExpiryMs: Long = 0L,
    val scopes: List<String> = emptyList(),
) {
    /**
     * Exact-host match: a look-alike endpoint (`googleapis.com.evil.example`,
     * a path containing the name) must not be treated as a Google baseline
     * and offered the OAuth sign-in flow.
     */
    val isGoogle: Boolean
        get() {
            val host = try {
                java.net.URI(endpoint).host?.lowercase(Locale.ROOT) ?: ""
            } catch (_: Exception) {
                ""
            }
            return host == "googleapis.com" || host.endsWith(".googleapis.com")
        }

    fun toJson(): JsonObject = buildJsonObject {
        put("id", id)
        put("name", name)
        put("endpoint", endpoint)
        put("token", token)
        put("enabled", enabled)
        put("tools", JsonArray(tools.map { it.toJson() }))
        put("lastError", lastError)
        put("refreshToken", refreshToken)
        put("clientId", clientId)
        put("clientSecret", clientSecret)
        put("accessExpiryMs", accessExpiryMs)
        put("scopes", JsonArray(scopes.map { JsonPrimitive(it) }))
    }

    companion object {
        fun fromJson(raw: JsonElement?): McpServerConfig? {
            val obj = raw as? JsonObject ?: return null
            val endpoint = flexString(obj["endpoint"]).trim()
            if (endpoint.isEmpty()) return null
            val tools = (obj["tools"] as? JsonArray)
                ?.mapNotNull { McpToolSchema.fromJson(it) }
                ?: emptyList()
            val rawId = flexString(obj["id"])
            val rawName = flexString(obj["name"])
            val enabledEl = obj["enabled"]
            val enabled = !(
                enabledEl is JsonPrimitive && !enabledEl.isString &&
                    enabledEl.content == "false"
                )
            return McpServerConfig(
                id = if (rawId.isNotEmpty()) rawId else endpoint,
                name = if (rawName.trim().isNotEmpty()) rawName else endpoint,
                endpoint = endpoint,
                token = flexString(obj["token"]),
                enabled = enabled,
                tools = tools,
                lastError = flexString(obj["lastError"]),
                refreshToken = flexString(obj["refreshToken"]),
                clientId = flexString(obj["clientId"]),
                clientSecret = flexString(obj["clientSecret"]),
                accessExpiryMs = obj["accessExpiryMs"].asLongOrNull() ?: 0L,
                scopes = (obj["scopes"] as? JsonArray)?.map { flexString(it) } ?: emptyList(),
            )
        }
    }
}

/** One enabled server tool with its deduplicated `mcp_<server>_<tool>` name. */
data class McpCatalogEntry(
    val server: McpServerConfig,
    val schema: McpToolSchema,
    val wire: String,
)

class McpException(message: String) : Exception(message)

/** Wire-name slug for a server or tool name: `mcp_<server>_<tool>`. */
fun mcpSlug(value: String): String = value
    .lowercase(Locale.ROOT)
    .replace(Regex("[^a-z0-9]+"), "_")
    .replace(Regex("^_+|_+$"), "")

interface McpToolSource {
    /** Load connected server configs (with cached discovered tool schemas). */
    suspend fun loadServers(): List<McpServerConfig>

    /** Every enabled server tool with its deduplicated wire name. Shared by
     * mcpToolDefs (dispatch) and use_mcp discovery so a shown name is callable. */
    fun catalog(servers: List<McpServerConfig>): List<McpCatalogEntry>

    /** ToolDefs for `mcp_*` calls; when [only] is given, just those wire names
     * (the agent passes ctx.activatedMcp so schemas enter the request only
     * after activation). */
    fun toolDefs(servers: List<McpServerConfig>, only: Set<String>? = null): List<ToolDef>

    /** Perform one MCP tools/call; returns the server's text or throws [McpException]. */
    suspend fun callTool(
        server: McpServerConfig,
        tool: String,
        args: JsonObject,
        ctx: ToolContext,
    ): String

    /** Record the wire names selected by use_mcp as active for this run. */
    fun activate(activated: MutableSet<String>, entries: List<McpCatalogEntry>) {
        for (entry in entries) activated.add(entry.wire)
    }
}
