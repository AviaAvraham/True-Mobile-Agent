// Kotlin - mcp/McpRepository.kt - Phase 5d production McpToolSource
//
// Implements tools.McpToolSource over [McpStore] + [McpClient]: server list,
// catalog, dynamic mcp_* ToolDefs (Dart tools.dart mcpToolDefs 3478–3562),
// per-call permission gating (readOnlyHint still asks in Manual; askDetailed
// before the HTTP call), server-form elicitation (ALLOW_ONCE shortcut only
// when the local gate already asked), token refresh persistence, and the
// Settings helpers discover()/signIn() for Phase 6/7.
package com.mobileagent.mcp

import com.mobileagent.tools.McpCatalogEntry
import com.mobileagent.tools.McpException
import com.mobileagent.tools.McpServerConfig
import com.mobileagent.tools.McpToolSchema
import com.mobileagent.tools.McpToolSource
import com.mobileagent.tools.ToolContext
import com.mobileagent.tools.ToolDef
import com.mobileagent.tools.ToolResult
import com.mobileagent.tools.mcpCatalog
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.security.MessageDigest

class McpRepository(
    private val store: McpStore,
    private val post: McpPost = OkHttpMcpPost(),
    private val oauth: McpOAuth = McpOAuth(),
    private val clock: () -> Long = { System.currentTimeMillis() },
) : McpToolSource {

    override suspend fun loadServers(): List<McpServerConfig> = store.load()

    override fun catalog(servers: List<McpServerConfig>): List<McpCatalogEntry> =
        mcpCatalog(servers)

    override fun toolDefs(servers: List<McpServerConfig>, only: Set<String>?): List<ToolDef> =
        mcpCatalog(servers)
            .filter { only == null || it.wire in only }
            .map { entry -> toolDef(entry) }

    /**
     * Low-level single tools/call for callers that already handled gating and
     * have a [ToolContext] (elicitation still routes through `ctx.elicit`).
     */
    override suspend fun callTool(
        server: McpServerConfig,
        tool: String,
        args: JsonObject,
        ctx: ToolContext,
    ): String {
        val schema = server.tools.firstOrNull { it.name == tool } ?: McpToolSchema(name = tool)
        return clientFor(server, elicitApprovalFor(server, schema, ctx, gateAsked = false))
            .callTool(tool, args)
    }

    /** OAuth sign-in for Settings (Phase 7); [open] opens the consent URL. */
    suspend fun signIn(
        clientId: String,
        clientSecret: String = "",
        scopes: List<String>,
        open: suspend (String) -> Unit,
        androidRedirect: Boolean = false,
        timeoutMs: Long = 5L * 60_000L,
    ): McpOAuthTokens = oauth.signIn(
        clientId = clientId,
        clientSecret = clientSecret,
        scopes = scopes,
        open = open,
        androidRedirect = androidRedirect,
        timeoutMs = timeoutMs,
    )

    /** Handshake + paginated tool discovery for one server (Settings connect). */
    suspend fun discover(server: McpServerConfig): List<McpToolSchema> =
        clientFor(server, elicitApproval = null).discover()

    /** Persists a refreshed access token back into the store. */
    suspend fun saveRefreshed(refreshed: McpServerConfig) {
        val servers = store.load()
        store.save(servers.map { if (it.id == refreshed.id) refreshed else it })
    }

    private fun clientFor(
        server: McpServerConfig,
        elicitApproval: (suspend (McpElicitationPrompt) -> String?)?,
    ): McpClient = McpClient(
        config = server,
        post = post,
        onTokenRefreshed = { refreshed -> saveRefreshed(refreshed) },
        elicitApproval = elicitApproval,
        oauth = oauth,
        now = clock,
    )

    private fun toolDef(entry: McpCatalogEntry): ToolDef {
        val server = entry.server
        val schema = entry.schema
        val wire = entry.wire
        val readOnly = schema.readOnly
        val rawParams = schema.inputSchema
        val hasObjectType = (rawParams["type"] as? JsonPrimitive)
            ?.let { it.isString && it.content == "object" } == true
        val params = if (
            hasObjectType || rawParams.containsKey("properties") || rawParams.containsKey("required")
        ) {
            rawParams
        } else {
            buildJsonObject {
                put("type", "object")
                putJsonObject("properties") {}
                put("additionalProperties", true)
            }
        }
        return ToolDef(
            name = wire,
            description = "${if (schema.description.isEmpty()) schema.name else schema.description} " +
                "(MCP server ${server.name})",
            parameters = params,
            destructive = !readOnly,
        ) { args, ctx ->
            // Never trust the server's readOnlyHint for gating: it only picks
            // the fallback flag. Manual still asks; Auto classifies the actual
            // action text; Unrestricted passes.
            val shown = args.toString()
            val argsHash = sha256Hex(args.toString())
            val local = ctx.askDetailed(
                title = "MCP tool call",
                body = "${server.name} · ${schema.name}\n" +
                    (if (shown.length > 300) shown.substring(0, 300) + "…" else shown),
                flagged = !readOnly,
                cacheKey = "mcp|${server.id}|${schema.name}|$argsHash",
            )
            if (!local.ok) {
                ToolResult.ok("Cancelled by the user.")
            } else {
                try {
                    val text = clientFor(
                        server,
                        elicitApprovalFor(server, schema, ctx, gateAsked = local.asked),
                    ).callTool(schema.name, args)
                    ToolResult.ok(if (text.isEmpty()) "(no output)" else text)
                } catch (e: McpException) {
                    ToolResult.error(e.message ?: "")
                }
            }
        }
    }

    private fun elicitApprovalFor(
        server: McpServerConfig,
        schema: McpToolSchema,
        ctx: ToolContext,
        gateAsked: Boolean,
    ): (suspend (McpElicitationPrompt) -> String?)? {
        val elicit = ctx.elicit ?: return null
        return { prompt ->
            when {
                ctx.isCancelled() -> null
                gateAsked && prompt.options.any { it.value == "ALLOW_ONCE" } -> "ALLOW_ONCE"
                else -> {
                    val choice = elicit(
                        prompt.question.ifEmpty { "Approve this action?" },
                        prompt.message.ifEmpty { "${server.name} · ${schema.name}" },
                        prompt.options,
                    )
                    if (ctx.isCancelled()) null else choice
                }
            }
        }
    }

    private fun sha256Hex(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
