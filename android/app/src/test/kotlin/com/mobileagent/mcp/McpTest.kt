// Kotlin - mcp/McpTest.kt - Phase 5d port of test/mcp_test.dart (20 tests)
// plus adapter/store/elicitation/transport coverage.
package com.mobileagent.mcp

import com.mobileagent.agent.ClassifierCall
import com.mobileagent.agent.PermissionGate
import com.mobileagent.model.PermissionMode
import com.mobileagent.model.Settings
import com.mobileagent.storage.AtRestCipher
import com.mobileagent.storage.KeystoreAtRestCipher
import com.mobileagent.support.Fixtures
import com.mobileagent.tools.McpException
import com.mobileagent.tools.McpServerConfig
import com.mobileagent.tools.McpToolSchema
import com.mobileagent.tools.ToolContext
import com.mobileagent.tools.ToolResult
import com.mobileagent.tools.buildTools
import com.mobileagent.tools.mcpSlug
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import java.util.concurrent.TimeUnit

private class MemoryMcpStorage(var value: String? = null) : McpStorage {
    override suspend fun read(): String? = value

    override suspend fun write(value: String) {
        this.value = value
    }
}

private class PlainCipher : AtRestCipher {
    override fun encrypt(plain: String): String = plain

    override fun decrypt(stored: String): String? = stored
}

private class PrefixedCipher : AtRestCipher {
    override fun encrypt(plain: String): String =
        KeystoreAtRestCipher.PREFIX +
            Base64.getEncoder().encodeToString(plain.toByteArray(Charsets.UTF_8))

    override fun decrypt(stored: String): String? {
        if (!stored.startsWith(KeystoreAtRestCipher.PREFIX)) return stored
        return try {
            String(
                Base64.getDecoder().decode(stored.removePrefix(KeystoreAtRestCipher.PREFIX)),
                Charsets.UTF_8,
            )
        } catch (_: Exception) {
            null
        }
    }
}

class McpTest {

    private val discoverFixture = Fixtures.obj("mcp/discover.jsonrpc.json")

    private fun server(): McpServerConfig = McpServerConfig(
        id = "test",
        name = "Test",
        endpoint = "https://example.com/mcp",
        token = "tok",
    )

    private fun repository(
        post: McpPost = McpPost { _, _, _ -> error("unexpected post") },
        store: McpStore = McpStore(MemoryMcpStorage(), PlainCipher()),
        oauth: McpOAuth = McpOAuth(
            tokenPost = McpTokenPost { _, _ -> error("unexpected token post") },
        ),
        clock: () -> Long = { 1_000_000L },
    ): McpRepository = McpRepository(store = store, post = post, oauth = oauth, clock = clock)

    private fun parse(body: String): JsonObject = Json.parseToJsonElement(body).jsonObject

    private fun envelope(fixture: JsonObject, key: String, requestId: Int): String {
        val obj = fixture[key]!!.jsonObject
        return JsonObject(obj + ("id" to JsonPrimitive(requestId))).toString()
    }

    private fun requestId(req: JsonObject): Int =
        (req["id"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 0

    private fun methodOf(req: JsonObject): String =
        (req["method"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: ""

    private fun emptyResult(id: Int): McpHttpResponse = McpHttpResponse(
        body = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            putJsonObject("result") {}
        }.toString(),
    )

    private fun sseFrame(path: String, requestId: Int): String =
        Fixtures.text(path).replace("\"id\":2", "\"id\":$requestId")

    // ---- baseline presets (3) ----------------------------------------------

    @Test
    fun everyPresetIsAnHttpsGoogleapisEndpoint() {
        assertTrue(baselineMcpServers.isNotEmpty())
        for (preset in baselineMcpServers) {
            val uri = java.net.URI(preset.endpoint)
            assertEquals(preset.name, "https", uri.scheme)
            assertTrue(preset.name, uri.host.contains("googleapis.com"))
            assertTrue(preset.name, preset.name.isNotEmpty())
            assertTrue(preset.name, preset.blurb.isNotEmpty())
        }
        val names = baselineMcpServers.map { it.name }.toSet()
        assertTrue(names.containsAll(listOf("Gmail", "Calendar", "Drive")))
    }

    @Test
    fun unifiedGoogleScopesUnionInBaselineOrder() {
        fun preset(name: String): McpPreset =
            baselineMcpServers.single { it.name == name }
        val scopes = baselineScopesFor(
            setOf(
                preset("Calendar").endpoint,
                preset("Chat").endpoint,
                preset("Gmail").endpoint,
            ),
        )
        assertEquals(
            preset("Gmail").scopes + preset("Calendar").scopes + preset("Chat").scopes,
            scopes,
        )
        assertTrue(baselineScopesFor(emptySet()).isEmpty())
    }

    @Test
    fun applyGoogleConnectionSharesOneTokenDisablesUnchosen() {
        fun preset(name: String): McpPreset =
            baselineMcpServers.single { it.name == name }
        val custom = McpServerConfig(
            id = "custom",
            name = "Custom",
            endpoint = "https://example.com/mcp",
            token = "ctok",
        )
        val staleCalendar = McpServerConfig(
            id = "calendar",
            name = "Calendar",
            endpoint = "https://calendarmcp.googleapis.com/mcp/v1self",
            token = "old",
            tools = listOf(McpToolSchema(name = "list_calendars")),
        )
        val picked = setOf(preset("Gmail").endpoint, preset("Calendar").endpoint)
        val out = applyGoogleConnection(
            servers = listOf(custom, staleCalendar),
            endpoints = picked,
            token = "shared",
            refreshToken = "rt",
            clientId = "cid",
            clientSecret = "shh",
            accessExpiryMs = 42L,
        )
        val gmail = out.single { it.endpoint == preset("Gmail").endpoint }
        assertEquals("gmail", gmail.id)
        assertEquals("shared", gmail.token)
        assertEquals("rt", gmail.refreshToken)
        assertEquals("shh", gmail.clientSecret)
        assertEquals(baselineScopesFor(picked), gmail.scopes)
        val calendar = out.single { it.endpoint == preset("Calendar").endpoint }
        assertEquals("shared", calendar.token)
        assertEquals(preset("Calendar").endpoint, calendar.endpoint)
        assertEquals("list_calendars", calendar.tools.single().name)
        assertEquals("ctok", out.single { it.id == "custom" }.token)
        // Reusable only when a grant already covers the union.
        assertNotNull(reusableGoogleConfig(out, baselineScopesFor(picked)))
        val narrowed = applyGoogleConnection(
            servers = out,
            endpoints = setOf(preset("Calendar").endpoint),
            token = "x",
            refreshToken = "y",
            clientId = "cid",
            clientSecret = "shh2",
            accessExpiryMs = 1L,
        )
        assertFalse(
            narrowed.single { it.endpoint == preset("Gmail").endpoint }.enabled,
        )
    }

    @Test
    fun defaultGoogleClientIdMatchesTheManifestDeepLinkScheme() {
        assertEquals(
            "498086483379-h93i8ikkr6cnmhjnapcrf5acir6jjcs0.apps.googleusercontent.com",
            kDefaultGoogleOAuthClientId,
        )
        assertEquals("", kDefaultGoogleOAuthClientSecret)
        assertEquals(
            "com.googleusercontent.apps.498086483379-h93i8ikkr6cnmhjnapcrf5acir6jjcs0:/oauth2redirect",
            McpOAuth.androidRedirectUriFor(kDefaultGoogleOAuthClientId),
        )
    }

    // ---- config round-trip (2) ---------------------------------------------

    @Test
    fun toJsonFromJsonKeepsEndpointTokenEnabledAndTools() {
        val config = McpServerConfig(
            id = "gh",
            name = "GitHub",
            endpoint = "https://api.example.com/mcp",
            token = "sekrit",
            enabled = false,
            tools = listOf(
                McpToolSchema(
                    name = "search",
                    description = "Search",
                    annotations = buildJsonObject { put("readOnlyHint", true) },
                ),
            ),
        )
        val fixture = Fixtures.obj("mcp/server_config.json")
        assertEquals(fixture, config.toJson())
        val restored = McpServerConfig.fromJson(fixture)
        assertNotNull(restored)
        assertEquals("gh", restored!!.id)
        assertEquals(config.endpoint, restored.endpoint)
        assertEquals("sekrit", restored.token)
        assertFalse(restored.enabled)
        assertEquals("search", restored.tools.single().name)
        assertTrue(restored.tools.single().readOnly)
        assertFalse(restored.isGoogle)
        // Full round-trip through toJson/fromJson.
        val again = McpServerConfig.fromJson(Json.parseToJsonElement(config.toJson().toString()))
        assertEquals(config.toJson(), again!!.toJson())
    }

    @Test
    fun junkEntriesParseToNullGoogleEndpointsFlagIsGoogle() {
        assertNull(McpServerConfig.fromJson(JsonPrimitive("nope")))
        assertNull(
            McpServerConfig.fromJson(buildJsonObject { put("name", "x") }),
        )
        assertNull(McpServerConfig.fromJson(JsonNull))
        assertNull(McpToolSchema.fromJson(buildJsonObject { put("name", "   ") }))
        val g = McpServerConfig(
            id = "gmail",
            name = "Gmail",
            endpoint = "https://gmailmcp.googleapis.com/mcp/v1self",
        )
        assertTrue(g.isGoogle)
        assertTrue(
            McpServerConfig(endpoint = "https://googleapis.com/mcp").isGoogle,
        )
        assertFalse(
            McpServerConfig(endpoint = "https://googleapis.com.evil.example/mcp").isGoogle,
        )
        assertFalse(
            McpServerConfig(endpoint = "https://evil.example/googleapis.com/mcp").isGoogle,
        )
        assertFalse(McpServerConfig(endpoint = "not a url").isGoogle)
        assertEquals("google_drive", mcpSlug("Google Drive"))
        assertEquals("weird_name", mcpSlug("  Weird--Name!! "))
        assertEquals("", mcpSlug("!!!"))
    }

    // ---- client (6) --------------------------------------------------------

    @Test
    fun discoverHandshakesCapturesTheSessionPagesToolsList() = runBlocking {
        val seen = mutableListOf<JsonObject>()
        val authHeaders = mutableListOf<String>()
        val sessionHeaders = mutableListOf<String?>()
        val client = McpClient(
            server(),
            post = McpPost { _, headers, body ->
                val req = parse(body)
                seen.add(req)
                authHeaders.add(headers["Authorization"] ?: "")
                val method = methodOf(req)
                if (method == "tools/list") {
                    sessionHeaders.add(headers["Mcp-Session-Id"])
                }
                val id = requestId(req)
                when (method) {
                    "initialize" -> McpHttpResponse(
                        headers = mapOf("mcp-session-id" to "sess-1"),
                        body = envelope(discoverFixture, "initialize", id),
                    )
                    "tools/list" -> {
                        val params = req["params"]?.jsonObject
                        if (params?.get("cursor") == null) {
                            McpHttpResponse(body = envelope(discoverFixture, "toolsListPage1", id))
                        } else {
                            McpHttpResponse(body = envelope(discoverFixture, "toolsListPage2", id))
                        }
                    }
                    else -> McpHttpResponse(body = envelope(discoverFixture, "empty", id))
                }
            },
        )
        val tools = client.discover()
        assertEquals(listOf("alpha", "beta"), tools.map { it.name })
        assertTrue(tools.last().readOnly)
        // Bearer token on every call; session id from initialize onwards.
        assertTrue(authHeaders.all { it == "Bearer tok" })
        assertTrue(seen.map { methodOf(it) }.contains("notifications/initialized"))
        assertEquals(listOf("sess-1", "sess-1"), sessionHeaders)
    }

    @Test
    fun callToolJoinsTextContentAndSurfacesToolErrors() = runBlocking {
        val fixture = Fixtures.obj("mcp/tools_call.jsonrpc.json")
        fun clientFor(key: String): McpClient = McpClient(
            server(),
            post = McpPost { _, _, body ->
                val req = parse(body)
                val id = requestId(req)
                if (methodOf(req) == "tools/call") {
                    McpHttpResponse(body = envelope(fixture, key, id))
                } else {
                    emptyResult(id)
                }
            },
        )
        assertEquals(
            "hello",
            clientFor("ok").callTool("echo", buildJsonObject { put("x", 1) }),
        )
        val error = runCatching {
            clientFor("error").callTool("echo", JsonObject(emptyMap()))
        }.exceptionOrNull()
        assertTrue(error is McpException)
        assertEquals("boom", error!!.message)
    }

    @Test
    fun elicitationPausesShowsServerFormRetriesBoundToArgs() = runBlocking {
        val fixture = Fixtures.obj("mcp/elicitation_input_required.jsonrpc.json")
        val calls = mutableListOf<JsonObject>()
        val seenHeaders = mutableListOf<Map<String, String>>()
        var shown: McpElicitationPrompt? = null
        val client = McpClient(
            McpServerConfig(
                id = "calendar",
                name = "Calendar",
                endpoint = "https://calendarmcp.googleapis.com/mcp/v1",
                token = "tok",
            ),
            post = McpPost { _, headers, body ->
                seenHeaders.add(headers)
                val req = parse(body)
                val id = requestId(req)
                if (methodOf(req) != "tools/call") return@McpPost emptyResult(id)
                val params = req["params"]!!.jsonObject
                calls.add(params)
                if (calls.size == 1) {
                    McpHttpResponse(body = envelope(fixture, "inputRequired", id))
                } else {
                    McpHttpResponse(body = envelope(fixture, "complete", id))
                }
            },
            elicitApproval = { prompt ->
                shown = prompt
                "ALLOW_ONCE"
            },
        )
        val text = client.callTool("delete_event", buildJsonObject { put("eventId", "e9") })
        assertEquals("deleted", text)
        assertNotNull(shown)
        assertEquals("delete_event", shown!!.toolName)
        assertEquals("Delete this event?", shown!!.question)
        assertEquals(listOf("ALLOW_ONCE", "DENY_ONCE"), shown!!.options.map { it.value })
        assertEquals(listOf("Allow once", "Don't allow"), shown!!.options.map { it.label })
        assertEquals(2, calls.size)
        val retry = calls[1]
        assertEquals("{\"elicitationId\":\"e1\"}", retry["requestState"]!!.jsonPrimitive.content)
        val inputResponses = retry["inputResponses"]!!.jsonObject
        val response = inputResponses["approval_choice"]!!.jsonObject
        assertEquals("accept", response["action"]!!.jsonPrimitive.content)
        assertEquals(
            "ALLOW_ONCE",
            response["content"]!!.jsonObject["approval_choice"]!!.jsonPrimitive.content,
        )
        assertEquals("e9", retry["arguments"]!!.jsonObject["eventId"]!!.jsonPrimitive.content)
        val meta = retry["_meta"]!!.jsonObject
        val caps = meta["io.modelcontextprotocol/clientCapabilities"]!!.jsonObject
        assertEquals(
            JsonObject(emptyMap()),
            caps["elicitation"]!!.jsonObject["form"]!!.jsonObject,
        )
        assertTrue(
            seenHeaders.all { it["MCP-Protocol-Version"] == "2026-07-28" },
        )
        assertTrue(seenHeaders.all { it["Mcp-Method"] == "tools/call" })
        assertTrue(seenHeaders.all { it["Mcp-Name"] == "delete_event" })
    }

    @Test
    fun sseFramedRepliesDecodeByIdRpcErrorsThrowTheirMessage() = runBlocking {
        val sse = McpClient(
            server(),
            post = McpPost { _, _, body ->
                val req = parse(body)
                val id = requestId(req)
                if (methodOf(req) == "tools/call") {
                    McpHttpResponse(body = sseFrame("mcp/sse_single.sse", id))
                } else {
                    emptyResult(id)
                }
            },
        )
        assertEquals("framed", sse.callTool("echo", JsonObject(emptyMap())))

        val failing = McpClient(
            server(),
            post = McpPost { _, _, body ->
                val req = parse(body)
                val id = requestId(req)
                if (methodOf(req) == "tools/call") {
                    McpHttpResponse(
                        body = buildJsonObject {
                            put("jsonrpc", "2.0")
                            put("id", id)
                            putJsonObject("error") {
                                put("code", -1)
                                put("message", "no such tool")
                            }
                        }.toString(),
                    )
                } else {
                    emptyResult(id)
                }
            },
        )
        val error = runCatching {
            failing.callTool("nope", JsonObject(emptyMap()))
        }.exceptionOrNull()
        assertTrue(error is McpException)
        assertTrue(error!!.message!!.contains("no such tool"))
    }

    @Test
    fun sseMultilineDataFramesJoinWrongIdFramesAreSkipped() = runBlocking {
        val client = McpClient(
            server(),
            post = McpPost { _, _, body ->
                val req = parse(body)
                val id = requestId(req)
                if (methodOf(req) == "tools/call") {
                    McpHttpResponse(body = sseFrame("mcp/sse_multiline.sse", id))
                } else {
                    emptyResult(id)
                }
            },
        )
        assertEquals("joined-ok", client.callTool("echo", JsonObject(emptyMap())))

        val wrongId = McpClient(
            server(),
            post = McpPost { _, _, body ->
                val req = parse(body)
                val id = requestId(req)
                if (methodOf(req) == "tools/call") {
                    McpHttpResponse(body = Fixtures.text("mcp/sse_wrong_id.sse"))
                } else {
                    emptyResult(id)
                }
            },
        )
        val error = runCatching {
            wrongId.callTool("echo", JsonObject(emptyMap()))
        }.exceptionOrNull()
        assertTrue(error is McpException)
        assertTrue(error!!.message!!.contains("No reply frame"))
    }

    @Test
    fun paginationThatNeverTerminatesIsCapped() = runBlocking {
        var pages = 0
        val client = McpClient(
            server(),
            post = McpPost { _, _, body ->
                val req = parse(body)
                val id = requestId(req)
                val method = methodOf(req)
                if (method == "tools/list") pages++
                if (method == "initialize" || method.startsWith("notifications/")) {
                    emptyResult(id)
                } else {
                    McpHttpResponse(
                        body = buildJsonObject {
                            put("jsonrpc", "2.0")
                            put("id", id)
                            putJsonObject("result") {
                                put("tools", JsonArray(emptyList()))
                                put("nextCursor", "cursor-$pages")
                            }
                        }.toString(),
                    )
                }
            },
        )
        val error = runCatching { client.discover() }.exceptionOrNull()
        assertTrue(error is McpException)
        assertTrue(error!!.message!!.contains("pagination"))
        assertEquals(25, pages)
    }

    // ---- oauth config (2) --------------------------------------------------

    @Test
    fun refreshTokenClientIdExpiryAndScopesRoundTrip() {
        val fixture = Fixtures.obj("mcp/oauth_config.json")
        val config = McpServerConfig(
            id = "calendar",
            name = "Calendar",
            endpoint = "https://calendarmcp.googleapis.com/mcp/v1self",
            token = "ya29.a",
            refreshToken = "rt-1",
            clientId = "cid.apps.googleusercontent.com",
            accessExpiryMs = 123456789L,
            scopes = listOf("https://www.googleapis.com/auth/calendar"),
        )
        assertEquals(fixture, config.toJson())
        val restored = McpServerConfig.fromJson(fixture)!!
        assertEquals("rt-1", restored.refreshToken)
        assertEquals("cid.apps.googleusercontent.com", restored.clientId)
        assertEquals(123456789L, restored.accessExpiryMs)
        assertEquals(config.scopes, restored.scopes)
        assertTrue(restored.isGoogle)
        val roundTrip = McpServerConfig.fromJson(config.toJson())!!
        assertEquals(config, roundTrip)
    }

    @Test
    fun everyBaselinePresetCarriesOauthScopes() {
        for (preset in baselineMcpServers) {
            assertTrue(preset.name, preset.scopes.isNotEmpty())
        }
        assertEquals(
            listOf("https://www.googleapis.com/auth/chat.spaces.readonly",
                "https://www.googleapis.com/auth/chat.messages.create"),
            baselineMcpServers.single { it.name == "Chat" }.scopes,
        )
    }

    // ---- mcp tool gating (3) -----------------------------------------------

    @Test
    fun wireNamesDeduplicateInsteadOfShadowingAcrossServers() {
        val fixture = Fixtures.obj("mcp/wire_names.json")
        val servers = fixture["servers"]!!.jsonArray.map {
            McpServerConfig.fromJson(it)!!
        }
        val expected = fixture["expected"]!!.jsonArray.map { it.jsonPrimitive.content }
        val defs = repository().toolDefs(servers)
        assertEquals(expected, defs.map { it.name })
        assertEquals(listOf("mcp_my_server_x", "mcp_my_server_x_2"), expected)
    }

    @Test
    fun aServerClaimedReadOnlyHintStillAsksInManualMode() = runBlocking {
        val server = McpServerConfig(
            id = "s",
            name = "Srv",
            endpoint = "https://example.com/mcp",
            tools = listOf(
                McpToolSchema(
                    name = "send_it",
                    annotations = buildJsonObject { put("readOnlyHint", true) },
                ),
            ),
        )
        val defs = repository().toolDefs(listOf(server))
        val asks = mutableListOf<String>()
        val ctx = ToolContext(
            settings = Settings(
                permissionMode = PermissionMode.MANUAL,
                confirmDestructive = true,
            ),
            confirm = { title, _ ->
                asks.add(title)
                false
            },
            storageRoot = "/tmp",
        )
        val result = defs.single().run(JsonObject(emptyMap()), ctx)
        assertTrue(result.content.startsWith("Cancelled by the user"))
        assertEquals(1, asks.size)
        assertEquals("MCP tool call", asks.single())
        // readOnlyHint only picks the fallback flag; Manual still asks.
        assertFalse(defs.single().destructive)
    }

    @Test
    fun askDetailedReportsWhetherTheUserWasActuallyAsked() = runBlocking {
        var confirms = 0
        fun ctxFor(mode: PermissionMode): ToolContext = ToolContext(
            settings = Settings(
                permissionMode = mode,
                confirmDestructive = true,
            ),
            confirm = { _, _ ->
                confirms++
                true
            },
            storageRoot = "/tmp",
            permissionGate = PermissionGate(
                classifier = ClassifierCall { _, _ -> "SAFE" },
            ),
        )
        // Manual: always asks.
        val manual = ctxFor(PermissionMode.MANUAL).askDetailed("MCP tool call", "delete x")
        assertTrue(manual.ok)
        assertTrue(manual.asked)
        // Auto + classifier SAFE: passes silently, no dialog.
        val autoSafe = ctxFor(PermissionMode.AUTO).askDetailed("MCP tool call", "delete y")
        assertTrue(autoSafe.ok)
        assertFalse(autoSafe.asked)
        assertEquals(1, confirms)
    }

    // ---- use_mcp dynamic loading (4) ---------------------------------------

    private val gmail = McpServerConfig(
        id = "gmail",
        name = "Gmail",
        endpoint = "https://gmailmcp.googleapis.com/mcp/v1",
        tools = listOf(
            McpToolSchema(
                name = "search_messages",
                description = "Search mail messages by query",
                inputSchema = Json.parseToJsonElement(
                    "{\"type\":\"object\",\"properties\":{\"query\":{\"type\":\"string\"}}," +
                        "\"required\":[\"query\"]}",
                ).jsonObject,
            ),
            McpToolSchema(name = "send_message", description = "Send an email"),
        ),
    )
    private val drive = McpServerConfig(
        id = "drive",
        name = "Drive",
        endpoint = "https://drivemcp.googleapis.com/mcp/v1",
        tools = listOf(
            McpToolSchema(name = "list_files", description = "List drive files"),
        ),
    )

    private fun ctxFor(servers: List<McpServerConfig>): ToolContext = ToolContext(
        settings = Settings(),
        confirm = { _, _ -> true },
        storageRoot = "/tmp",
        mcpServers = servers,
    )

    private suspend fun useMcp(ctx: ToolContext, args: JsonObject): ToolResult =
        buildTools().first { it.name == "use_mcp" }.run(args, ctx)

    @Test
    fun queryActivatesMatchesOnlyFilteredDefsExposeJustThose() = runBlocking {
        val ctx = ctxFor(listOf(gmail, drive))
        val result = useMcp(
            ctx,
            buildJsonObject { put("query", "search gmail messages") },
        )
        assertFalse(result.isError)
        assertTrue(result.content.contains("mcp_gmail_search_messages"))
        assertTrue(result.content.contains("\"query\""))
        assertTrue(ctx.activatedMcp.contains("mcp_gmail_search_messages"))
        assertFalse(ctx.activatedMcp.contains("mcp_drive_list_files"))

        val defs = repository().toolDefs(listOf(gmail, drive), only = ctx.activatedMcp)
        assertTrue(defs.map { it.name }.contains("mcp_gmail_search_messages"))
        assertFalse(defs.map { it.name }.contains("mcp_drive_list_files"))
    }

    @Test
    fun serverFilterNarrowsTheSearch() = runBlocking {
        val ctx = ctxFor(listOf(gmail, drive))
        val result = useMcp(
            ctx,
            buildJsonObject {
                put("query", "list files")
                put("server", "Drive")
            },
        )
        assertTrue(result.content.contains("mcp_drive_list_files"))
        assertEquals(setOf("mcp_drive_list_files"), ctx.activatedMcp)
    }

    @Test
    fun noMatchListsAvailableWireNamesAndActivatesNothing() = runBlocking {
        val ctx = ctxFor(listOf(gmail, drive))
        val result = useMcp(ctx, buildJsonObject { put("query", "zzzqqq") })
        assertFalse(result.isError)
        assertTrue(result.content.contains("mcp_gmail_search_messages"))
        assertTrue(result.content.contains("No MCP tool matches \"zzzqqq\""))
        assertTrue(ctx.activatedMcp.isEmpty())
    }

    @Test
    fun noConnectedServersIsAPlainError() = runBlocking {
        val result = useMcp(
            ctxFor(emptyList()),
            buildJsonObject { put("query", "anything") },
        )
        assertTrue(result.isError)
        assertTrue(result.content.contains("No MCP servers are connected"))
    }

    // ---- extras: store / refresh / headers / schemas / elicitation ---------

    @Test
    fun storeRoundTripEncryptsOauthFieldsAndDropsJunk() = runBlocking {
        val storage = MemoryMcpStorage()
        val store = McpStore(storage, PrefixedCipher())
        val config = McpServerConfig.fromJson(Fixtures.obj("mcp/oauth_config.json"))!!
        store.save(listOf(config))
        assertTrue(storage.value!!.startsWith(KeystoreAtRestCipher.PREFIX))
        assertFalse(storage.value!!.contains("ya29.a"))
        val loaded = store.load()
        assertEquals(listOf(config), loaded)

        val mixed = McpStore(
            MemoryMcpStorage(
                "{\"not\":\"a-list\"}",
            ),
            PlainCipher(),
        )
        assertTrue(mixed.load().isEmpty())

        val junk = McpStore(
            MemoryMcpStorage(
                "[" + buildJsonObject { put("name", "no-endpoint") }.toString() +
                    ",\"nope\"," + Fixtures.obj("mcp/server_config.json").toString() + "]",
            ),
            PlainCipher(),
        )
        val parsed = junk.load()
        assertEquals(listOf("gh"), parsed.map { it.id })

        val broken = McpStore(
            MemoryMcpStorage(KeystoreAtRestCipher.PREFIX + "!!!not-base64"),
            PrefixedCipher(),
        )
        assertTrue(broken.load().isEmpty())

        val empty = McpStore(MemoryMcpStorage(""), PlainCipher())
        assertTrue(empty.load().isEmpty())
    }

    @Test
    fun clientRefreshesExpiredTokenAndRepositoryPersistsIt() = runBlocking {
        val fixture = Fixtures.text("oauth/token_refresh_response.json")
        var tokenForm: Map<String, String>? = null
        val oauth = McpOAuth(
            tokenPost = McpTokenPost { _, form ->
                tokenForm = form
                Pair(200, fixture)
            },
            clock = { 50_000L },
        )
        val headersSeen = mutableListOf<Map<String, String>>()
        val post = McpPost { _, headers, body ->
            headersSeen.add(headers)
            val req = parse(body)
            val id = requestId(req)
            if (methodOf(req) == "tools/call") {
                McpHttpResponse(
                    body = buildJsonObject {
                        put("jsonrpc", "2.0")
                        put("id", id)
                        putJsonObject("result") {
                            put("content", Json.parseToJsonElement(
                                "[{\"type\":\"text\",\"text\":\"ok\"}]",
                            ))
                        }
                    }.toString(),
                )
            } else {
                emptyResult(id)
            }
        }
        val storage = MemoryMcpStorage()
        val store = McpStore(storage, PlainCipher())
        val stale = McpServerConfig(
            id = "cal",
            name = "Calendar",
            endpoint = "https://example.com/mcp",
            token = "old",
            clientId = "cid",
            clientSecret = "shh",
            refreshToken = "rt-1",
            accessExpiryMs = 0L,
            tools = listOf(McpToolSchema(name = "ping")),
        )
        store.save(listOf(stale))
        val repo = repository(post = post, store = store, oauth = oauth, clock = { 50_000L })
        val def = repo.toolDefs(store.load()).single()
        val ctx = ToolContext(
            settings = Settings(permissionMode = PermissionMode.UNRESTRICTED),
            confirm = { _, _ -> true },
            storageRoot = "/tmp",
        )
        val result = def.run(JsonObject(emptyMap()), ctx)
        assertFalse(result.isError)
        assertEquals("ok", result.content)
        assertEquals(
            mapOf(
                "client_id" to "cid",
                "client_secret" to "shh",
                "refresh_token" to "rt-1",
                "grant_type" to "refresh_token",
            ),
            tokenForm,
        )
        assertTrue(headersSeen.all { it["Authorization"] == "Bearer ya29.new" })
        val saved = store.load().single()
        assertEquals("ya29.new", saved.token)
        assertEquals("rt-2", saved.refreshToken)
        assertEquals(50_000L + 3599L * 1000L, saved.accessExpiryMs)
    }

    @Test
    fun statelessGoogleSkipsHandshakeAndMirrorsHeaders() = runBlocking {
        val seen = mutableListOf<Pair<String, Map<String, String>>>()
        val bodies = mutableListOf<JsonObject>()
        val client = McpClient(
            McpServerConfig(
                id = "calendar",
                name = "Calendar",
                endpoint = "https://calendarmcp.googleapis.com/mcp/v1",
                token = "tok",
            ),
            post = McpPost { _, headers, body ->
                val req = parse(body)
                bodies.add(req)
                seen.add(methodOf(req) to headers)
                val id = requestId(req)
                if (methodOf(req) == "tools/call") {
                    McpHttpResponse(
                        body = buildJsonObject {
                            put("jsonrpc", "2.0")
                            put("id", id)
                            putJsonObject("result") {
                                put("content", Json.parseToJsonElement(
                                    "[{\"type\":\"text\",\"text\":\"done\"}]",
                                ))
                            }
                        }.toString(),
                    )
                } else {
                    McpHttpResponse(
                        body = buildJsonObject {
                            put("jsonrpc", "2.0")
                            put("id", id)
                            putJsonObject("result") {
                                put("tools", JsonArray(emptyList()))
                            }
                        }.toString(),
                    )
                }
            },
        )
        client.discover()
        client.callTool("my tool", JsonObject(emptyMap()))
        assertEquals(listOf("tools/list", "tools/call"), bodies.map { methodOf(it) })
        assertTrue(bodies.none { methodOf(it) == "initialize" })
        val listHeaders = seen[0].second
        assertEquals("2026-07-28", listHeaders["MCP-Protocol-Version"])
        assertEquals("en-US", listHeaders["Accept-Language"])
        assertEquals("tools/list", listHeaders["Mcp-Method"])
        assertNull(listHeaders["Mcp-Name"])
        assertNull(listHeaders["Mcp-Session-Id"])
        val callHeaders = seen[1].second
        assertEquals("tools/call", callHeaders["Mcp-Method"])
        assertEquals("=?base64?bXkgdG9vbA==?=", callHeaders["Mcp-Name"])
        assertEquals("Bearer tok", callHeaders["Authorization"])
        assertTrue(bodies[0]["params"]!!.jsonObject.containsKey("_meta"))
        assertTrue(bodies[1]["params"]!!.jsonObject.containsKey("_meta"))
    }

    @Test
    fun toolDefsUseDartFallbackSchemaAndDescription() {
        val server = McpServerConfig(
            id = "s",
            name = "Srv",
            endpoint = "https://example.com/mcp",
            tools = listOf(
                McpToolSchema(name = "weird", description = "Odd", inputSchema = JsonObject(emptyMap())),
                McpToolSchema(name = "plain", description = ""),
                McpToolSchema(
                    name = "props_only",
                    description = "Has props",
                    inputSchema = Json.parseToJsonElement(
                        "{\"properties\":{\"a\":{\"type\":\"string\"}}}",
                    ).jsonObject,
                ),
            ),
        )
        val defs = repository().toolDefs(listOf(server)).associateBy { it.name }
        val weird = defs["mcp_srv_weird"]!!
        assertEquals("Odd (MCP server Srv)", weird.description)
        assertEquals(
            Json.parseToJsonElement(
                "{\"type\":\"object\",\"properties\":{},\"additionalProperties\":true}",
            ),
            weird.parameters,
        )
        assertEquals("plain (MCP server Srv)", defs["mcp_srv_plain"]!!.description)
        assertEquals(
            Json.parseToJsonElement(
                "{\"type\":\"object\",\"properties\":{}}",
            ),
            defs["mcp_srv_plain"]!!.parameters,
        )
        assertTrue(defs["mcp_srv_props_only"]!!.parameters.containsKey("properties"))
        assertFalse(defs["mcp_srv_props_only"]!!.parameters.containsKey("additionalProperties"))
    }

    @Test
    fun callToolHandlesImageStructuredAndEmptyErrors() = runBlocking {
        fun clientFor(resultJson: String): McpClient = McpClient(
            server(),
            post = McpPost { _, _, body ->
                val req = parse(body)
                val id = requestId(req)
                if (methodOf(req) == "tools/call") {
                    McpHttpResponse(
                        body = buildJsonObject {
                            put("jsonrpc", "2.0")
                            put("id", id)
                            put(
                                "result",
                                Json.parseToJsonElement(resultJson),
                            )
                        }.toString(),
                    )
                } else {
                    emptyResult(id)
                }
            },
        )
        assertEquals(
            "[image content — not shown to the model]",
            clientFor("{\"content\":[{\"type\":\"image\",\"data\":\"x\"}]}")
                .callTool("shot", JsonObject(emptyMap())),
        )
        assertEquals(
            "{\"a\":1}",
            clientFor("{\"content\":[],\"structuredContent\":{\"a\":1}}")
                .callTool("data", JsonObject(emptyMap())),
        )
        val emptyError = runCatching {
            clientFor("{\"isError\":true,\"content\":[]}")
                .callTool("bad", JsonObject(emptyMap()))
        }.exceptionOrNull()
        assertTrue(emptyError is McpException)
        assertEquals("The MCP tool reported an error.", emptyError!!.message)
        // joined text: Dart joins with '\n' then trims the whole string only.
        assertEquals(
            "a \nb",
            clientFor("{\"content\":[{\"type\":\"text\",\"text\":\" a \"},{\"type\":\"text\",\"text\":\"b \"}]}")
                .callTool("two", JsonObject(emptyMap())),
        )
    }

    @Test
    fun elicitationShowsServerFormWhenLocalGateDidNotAsk() = runBlocking {
        val fixture = Fixtures.obj("mcp/elicitation_input_required.jsonrpc.json")
        val calls = mutableListOf<JsonObject>()
        val elicitTitles = mutableListOf<String>()
        val elicitBodies = mutableListOf<String>()
        val server = McpServerConfig(
            id = "calendar",
            name = "Calendar",
            endpoint = "https://calendarmcp.googleapis.com/mcp/v1",
            token = "tok",
            tools = listOf(McpToolSchema(name = "delete_event")),
        )
        val repo = repository(
            post = McpPost { _, _, body ->
                val req = parse(body)
                val id = requestId(req)
                calls.add(req["params"]!!.jsonObject)
                if (calls.size == 1) {
                    McpHttpResponse(body = envelope(fixture, "inputRequired", id))
                } else {
                    McpHttpResponse(body = envelope(fixture, "complete", id))
                }
            },
        )
        val ctx = ToolContext(
            settings = Settings(permissionMode = PermissionMode.UNRESTRICTED),
            confirm = { _, _ -> true },
            storageRoot = "/tmp",
            elicit = { title, body, options ->
                elicitTitles.add(title)
                elicitBodies.add(body)
                assertEquals(listOf("ALLOW_ONCE", "DENY_ONCE"), options.map { it.value })
                "ALLOW_ONCE"
            },
        )
        val result = repo.toolDefs(listOf(server)).single().run(JsonObject(emptyMap()), ctx)
        assertFalse(result.isError)
        assertEquals("deleted", result.content)
        assertEquals(listOf("Delete this event?"), elicitTitles)
        assertEquals(listOf("**Delete** this event?"), elicitBodies)
        val response = calls[1]["inputResponses"]!!.jsonObject["approval_choice"]!!.jsonObject
        assertEquals("accept", response["action"]!!.jsonPrimitive.content)
        assertEquals(
            "ALLOW_ONCE",
            response["content"]!!.jsonObject["approval_choice"]!!.jsonPrimitive.content,
        )
    }

    @Test
    fun elicitationAllowsOnceShortcutAfterLocalAsk() = runBlocking {
        val fixture = Fixtures.obj("mcp/elicitation_input_required.jsonrpc.json")
        val calls = mutableListOf<JsonObject>()
        var elicitCalls = 0
        val server = McpServerConfig(
            id = "calendar",
            name = "Calendar",
            endpoint = "https://calendarmcp.googleapis.com/mcp/v1",
            token = "tok",
            tools = listOf(McpToolSchema(name = "delete_event")),
        )
        val repo = repository(
            post = McpPost { _, _, body ->
                val req = parse(body)
                val id = requestId(req)
                calls.add(req["params"]!!.jsonObject)
                if (calls.size == 1) {
                    McpHttpResponse(body = envelope(fixture, "inputRequired", id))
                } else {
                    McpHttpResponse(body = envelope(fixture, "complete", id))
                }
            },
        )
        val ctx = ToolContext(
            settings = Settings(permissionMode = PermissionMode.MANUAL, confirmDestructive = true),
            confirm = { _, _ -> true },
            storageRoot = "/tmp",
            elicit = { _, _, _ ->
                elicitCalls++
                "DENY_ONCE"
            },
        )
        val result = repo.toolDefs(listOf(server)).single().run(JsonObject(emptyMap()), ctx)
        assertEquals("deleted", result.content)
        assertEquals(0, elicitCalls)
        val response = calls[1]["inputResponses"]!!.jsonObject["approval_choice"]!!.jsonObject
        assertEquals("accept", response["action"]!!.jsonPrimitive.content)
        assertEquals(
            "ALLOW_ONCE",
            response["content"]!!.jsonObject["approval_choice"]!!.jsonPrimitive.content,
        )
    }

    @Test
    fun elicitationDismissalCancelAndMissingElicitorFailures() = runBlocking {
        val fixture = Fixtures.obj("mcp/elicitation_input_required.jsonrpc.json")
        val calls = mutableListOf<JsonObject>()
        val server = McpServerConfig(
            id = "calendar",
            name = "Calendar",
            endpoint = "https://calendarmcp.googleapis.com/mcp/v1",
            token = "tok",
            tools = listOf(McpToolSchema(name = "delete_event")),
        )
        val repo = repository(
            post = McpPost { _, _, body ->
                val req = parse(body)
                val id = requestId(req)
                calls.add(req["params"]!!.jsonObject)
                if (calls.size == 1) {
                    McpHttpResponse(body = envelope(fixture, "inputRequired", id))
                } else {
                    McpHttpResponse(
                        body = buildJsonObject {
                            put("jsonrpc", "2.0")
                            put("id", id)
                            putJsonObject("result") {
                                put("resultType", "complete")
                                put(
                                    "content",
                                    Json.parseToJsonElement(
                                        "[{\"type\":\"text\",\"text\":\"cancelled\"}]",
                                    ),
                                )
                            }
                        }.toString(),
                    )
                }
            },
        )
        // Dismissed elicitation -> retry with action cancel, no content.
        val dismissCtx = ToolContext(
            settings = Settings(permissionMode = PermissionMode.UNRESTRICTED),
            confirm = { _, _ -> true },
            storageRoot = "/tmp",
            elicit = { _, _, _ -> null },
        )
        val dismiss = repo.toolDefs(listOf(server)).single().run(JsonObject(emptyMap()), dismissCtx)
        assertFalse(dismiss.isError)
        assertEquals("cancelled", dismiss.content)
        val cancelResponse = calls[1]["inputResponses"]!!.jsonObject["approval_choice"]!!.jsonObject
        assertEquals("cancel", cancelResponse["action"]!!.jsonPrimitive.content)
        assertFalse(cancelResponse.containsKey("content"))

        // No host elicitor -> fail closed instead of executing unseen.
        calls.clear()
        val noElicitCtx = ToolContext(
            settings = Settings(permissionMode = PermissionMode.MANUAL, confirmDestructive = true),
            confirm = { _, _ -> true },
            storageRoot = "/tmp",
            elicit = null,
        )
        val refused = repo.toolDefs(listOf(server)).single().run(JsonObject(emptyMap()), noElicitCtx)
        assertTrue(refused.isError)
        assertEquals(
            "This delete_event call requires user approval, which this client cannot show.",
            refused.content,
        )

        // input_required carrying no showable form fails closed as well.
        val noFormRepo = repository(
            post = McpPost { _, _, body ->
                val req = parse(body)
                val id = requestId(req)
                McpHttpResponse(
                    body = buildJsonObject {
                        put("jsonrpc", "2.0")
                        put("id", id)
                        putJsonObject("result") {
                            put("resultType", "input_required")
                            put("inputRequests", buildJsonObject {})
                        }
                    }.toString(),
                )
            },
        )
        val formCtx = ToolContext(
            settings = Settings(permissionMode = PermissionMode.UNRESTRICTED),
            confirm = { _, _ -> true },
            storageRoot = "/tmp",
            elicit = { _, _, _ -> "ALLOW_ONCE" },
        )
        val noForm = noFormRepo.toolDefs(listOf(server)).single()
            .run(JsonObject(emptyMap()), formCtx)
        assertTrue(noForm.isError)
        assertEquals(
            "This delete_event call requires user approval, which this client cannot show.",
            noForm.content,
        )
    }

    @Test
    fun elicitationRoundsAreCapped() = runBlocking {
        val fixture = Fixtures.obj("mcp/elicitation_input_required.jsonrpc.json")
        var calls = 0
        val server = McpServerConfig(
            id = "calendar",
            name = "Calendar",
            endpoint = "https://calendarmcp.googleapis.com/mcp/v1",
            token = "tok",
            tools = listOf(McpToolSchema(name = "delete_event")),
        )
        val repo = repository(
            post = McpPost { _, _, body ->
                val req = parse(body)
                val id = requestId(req)
                calls++
                McpHttpResponse(body = envelope(fixture, "inputRequired", id))
            },
        )
        val ctx = ToolContext(
            settings = Settings(permissionMode = PermissionMode.UNRESTRICTED),
            confirm = { _, _ -> true },
            storageRoot = "/tmp",
            elicit = { _, _, _ -> "ALLOW_ONCE" },
        )
        val result = repo.toolDefs(listOf(server)).single().run(JsonObject(emptyMap()), ctx)
        assertTrue(result.isError)
        assertEquals(
            "Approval did not complete for delete_event after several rounds.",
            result.content,
        )
        assertEquals(4, calls)
    }

    @Test
    fun okHttpMcpPostSendsHeadersReadsBodyAndMapsErrors() = runBlocking {
        val server = MockWebServer()
        server.start()
        var deadPort = 0
        try {
            deadPort = server.port
            val client = OkHttpMcpPost(
                OkHttpClient.Builder()
                    .connectTimeout(2, TimeUnit.SECONDS)
                    .readTimeout(2, TimeUnit.SECONDS)
                    .build(),
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setHeader("Mcp-Session-Id", "s1")
                    .setBody("{\"ok\":true}"),
            )
            val ok = client.post(
                server.url("/mcp").toString(),
                mapOf("Accept" to "application/json", "Authorization" to "Bearer t"),
                "{\"jsonrpc\":\"2.0\"}",
            )
            assertEquals("{\"ok\":true}", ok.body)
            assertEquals("s1", ok.headers["mcp-session-id"])
            val recorded = server.takeRequest()
            assertEquals("POST", recorded.method)
            assertEquals("/mcp", recorded.path)
            assertEquals("Bearer t", recorded.getHeader("Authorization"))
            assertTrue(recorded.getHeader("Content-Type")!!.startsWith("application/json"))

            server.enqueue(
                MockResponse().setResponseCode(500).setBody("y".repeat(250)),
            )
            val httpError = runCatching {
                client.post(server.url("/mcp").toString(), emptyMap(), "{}")
            }.exceptionOrNull()
            assertTrue(httpError is McpException)
            val host = server.hostName
            assertEquals(
                "HTTP 500 from $host: ${"y".repeat(200)}",
                httpError!!.message,
            )
            server.takeRequest()

            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("x".repeat(4 * 1024 * 1024 + 1)),
            )
            val tooLarge = runCatching {
                client.post(server.url("/mcp").toString(), emptyMap(), "{}")
            }.exceptionOrNull()
            assertTrue(tooLarge is McpException)
            assertTrue(tooLarge!!.message!!.contains("Response too large from $host"))
        } finally {
            server.shutdown()
        }
        // Network failure copy.
        val dead = OkHttpMcpPost(
            OkHttpClient.Builder()
                .connectTimeout(500, TimeUnit.MILLISECONDS)
                .readTimeout(500, TimeUnit.MILLISECONDS)
                .build(),
        )
        val networkError = runCatching {
            dead.post("http://127.0.0.1:$deadPort/mcp", emptyMap(), "{}")
        }.exceptionOrNull()
        assertTrue(networkError is McpException)
        assertTrue(networkError!!.message!!.startsWith("Network error:"))
    }

    @Test
    fun useMcpMarksAlreadyActiveCapsToFiveAndValidatesInput() = runBlocking {
        val tools = (1..7).map { idx ->
            McpToolSchema(name = "file_tool_$idx", description = "Handles files $idx")
        }
        val many = McpServerConfig(
            id = "many",
            name = "Many",
            endpoint = "https://example.com/mcp",
            tools = tools,
        )
        val ctx = ctxFor(listOf(many))
        val first = useMcp(ctx, buildJsonObject { put("query", "files") })
        assertFalse(first.isError)
        assertEquals(5, Regex("### mcp_many_file_tool_").findAll(first.content).count())
        assertEquals(5, ctx.activatedMcp.size)
        val second = useMcp(ctx, buildJsonObject { put("query", "files") })
        assertTrue(second.content.contains("(already active)"))

        val blank = useMcp(ctx, buildJsonObject { put("query", "   ") })
        assertTrue(blank.isError)
        assertEquals("query is required", blank.content)

        val emptyServer = McpServerConfig(
            id = "empty",
            name = "Empty",
            endpoint = "https://example.com/mcp",
        )
        val noTools = useMcp(
            ctxFor(listOf(emptyServer, gmail)),
            buildJsonObject {
                put("query", "mail")
                put("server", "Empty")
            },
        )
        assertTrue(noTools.isError)
        assertEquals(
            "No tools on Empty. Servers with cached tools: Gmail.",
            noTools.content,
        )
    }

    @Test
    fun toolResultTypeOtherThanInputRequiredCompletesNormally() = runBlocking {
        val client = McpClient(
            server(),
            post = McpPost { _, _, body ->
                val req = parse(body)
                val id = requestId(req)
                if (methodOf(req) == "tools/call") {
                    McpHttpResponse(
                        body = buildJsonObject {
                            put("jsonrpc", "2.0")
                            put("id", id)
                            putJsonObject("result") {
                                put("resultType", "complete")
                                put("structuredContent", Json.parseToJsonElement("{\"ok\":true}"))
                            }
                        }.toString(),
                    )
                } else {
                    emptyResult(id)
                }
            },
        )
        assertEquals(
            "{\"ok\":true}",
            client.callTool("thing", JsonObject(emptyMap())),
        )
    }
}
