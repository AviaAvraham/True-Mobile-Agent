// Kotlin - tools/McpTools.kt - Phase 5d: MCP catalog, wire names and use_mcp
//
// Ported 1:1 from lib/core/tools.dart: `_mcpCatalog` (3444–3468) and the
// `use_mcp` tool (3317–3417). Schemas/copy are exact; matching wraps the same
// query and server filters, token scoring (name +3, server +2, description
// +1, wire +1, exact name +10), top-5 activation into `ctx.activatedMcp`, and
// cap limits (8000 names, 16000 confirmation output).
package com.mobileagent.tools

import com.mobileagent.model.asStringOrNull
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.Locale

/**
 * Every enabled server tool with its wire name, deduplicated. Shared by
 * mcpToolDefs (dispatch) and the use_mcp discovery tool so a name the model is
 * shown is always the name it can call. `mcp_<slug(server)>_<slug(tool)>`,
 * capped at 64 chars; collisions get a `_2`, `_3`, ... suffix instead of
 * shadowing the earlier entry.
 */
fun mcpCatalog(servers: List<McpServerConfig>): List<McpCatalogEntry> {
    val entries = mutableListOf<McpCatalogEntry>()
    val usedWireNames = mutableSetOf<String>()
    for (server in servers) {
        if (!server.enabled) continue
        for (schema in server.tools) {
            val toolSlug = mcpSlug(schema.name)
            if (toolSlug.isEmpty()) continue
            var wire = "mcp_${mcpSlug(server.name)}_$toolSlug"
            if (wire.length > 64) wire = wire.substring(0, 64)
            var unique = wire
            var suffix = 2
            while (!usedWireNames.add(unique)) {
                unique = "${wire}_$suffix"
                suffix++
            }
            entries.add(McpCatalogEntry(server, schema, unique))
        }
    }
    return entries
}

/** Dart tools.dart 3317–3417 `use_mcp` (59th built-in; never capability-gated). */
fun useMcpTool(): ToolDef = ToolDef(
    name = "use_mcp",
    description = "Load tools from connected MCP servers on demand. MCP schemas are " +
        "deliberately NOT in your tool list upfront (they are huge); call " +
        "this first whenever a task needs a connected service (mail, " +
        "drive, calendar, ...). It searches the connected catalogs, " +
        "returns the matching tools' full schemas, and adds them to your " +
        "tools for the rest of this run — then call them by their mcp_... " +
        "names. Query with what you want to do (\"search gmail messages\") " +
        "or an exact tool name.",
    parameters = schemaObj(
        props = mapOf(
            "query" to schemaStr("What you want to do, or a tool name"),
            "server" to schemaStr("Only search this connected server, by name (optional)"),
        ),
        required = listOf("query"),
    ),
) { args, ctx -> runUseMcp(args, ctx) }

private fun runUseMcp(args: JsonObject, ctx: ToolContext): ToolResult {
    if (ctx.mcpServers.isEmpty()) {
        return ToolResult.error(
            "No MCP servers are connected. The user connects them in Settings → MCP servers.",
        )
    }
    val query = (args["query"].asStringOrNull() ?: "").trim()
    if (query.isEmpty()) return ToolResult.error("query is required")
    val onlyServer = (args["server"].asStringOrNull() ?: "").trim().lowercase(Locale.ROOT)
    val catalog = mcpCatalog(ctx.mcpServers).filter { e ->
        onlyServer.isEmpty() ||
            e.server.name.lowercase(Locale.ROOT).contains(onlyServer) ||
            mcpSlug(e.server.name) == mcpSlug(onlyServer)
    }
    if (catalog.isEmpty()) {
        val rawServer = when (val el = args["server"]) {
            null, is JsonNull -> "null"
            is JsonPrimitive -> el.content
            else -> el.toString()
        }
        val cachedServers = ctx.mcpServers
            .filter { it.enabled && it.tools.isNotEmpty() }
            .joinToString(", ") { it.name }
        return ToolResult.error(
            "No tools on $rawServer. Servers with cached tools: $cachedServers.",
        )
    }
    val queryLower = query.lowercase(Locale.ROOT)
    val tokens = queryLower
        .split(Regex("[^a-z0-9]+"))
        .filter { it.isNotEmpty() }
        .toSet()
    fun tokensOf(text: String): Set<String> = text
        .split(Regex("[^a-z0-9]+"))
        .filter { it.isNotEmpty() }
        .toSet()
    val camel = Regex("([a-z])([A-Z])")
    fun scoreOf(e: McpCatalogEntry): Int {
        var score = 0
        val nameTokens = tokensOf(
            e.schema.name.replace(camel) { m -> "${m.groupValues[1]} ${m.groupValues[2]}" }
                .lowercase(Locale.ROOT),
        )
        val serverTokens = tokensOf(e.server.name.lowercase(Locale.ROOT))
        val desc = e.schema.description.lowercase(Locale.ROOT)
        for (t in tokens) {
            if (t in nameTokens) score += 3
            if (t in serverTokens) score += 2
            if (desc.contains(t)) score += 1
            if (e.wire.contains(t)) score += 1
        }
        if (e.schema.name.lowercase(Locale.ROOT) == queryLower) score += 10
        return score
    }
    val scored = catalog
        .map { entry -> entry to scoreOf(entry) }
        .filter { it.second > 0 }
        .sortedByDescending { it.second }
    if (scored.isEmpty()) {
        val names = catalog.joinToString(", ") { it.wire }
        return ToolResult.ok(
            "No MCP tool matches \"$query\". Available tools (call use_mcp " +
                "with one of these names or words from its job):\n" +
                capText(names, 8000),
        )
    }
    val picked = scored.take(5).map { it.first }
    val buffer = StringBuilder()
    buffer.append(
        "Activated ${picked.size} MCP tool(s). They are in your tool " +
            "list from the next step — call them by these exact names:\n",
    )
    for (e in picked) {
        val already = ctx.activatedMcp.contains(e.wire)
        ctx.activatedMcp.add(e.wire)
        buffer.append("\n")
        buffer.append("### ${e.wire}${if (already) " (already active)" else ""}\n")
        buffer.append(
            (if (e.schema.description.isEmpty()) e.schema.name else e.schema.description) + "\n",
        )
        buffer.append("parameters: ${e.schema.inputSchema}\n")
    }
    return ToolResult.ok(capText(buffer.toString(), 16000))
}
