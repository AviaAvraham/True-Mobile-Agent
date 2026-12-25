// Kotlin - tools/ToolContractsTest.kt - Phase 4a tool interface contracts
package com.mobileagent.tools

import com.mobileagent.model.Settings
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ToolContractsTest {

    private fun ctx(): ToolContext = ToolContext(
        settings = Settings(baseUrl = "https://example.invalid/v1", apiKey = "test-key"),
        confirm = { _, _ -> true },
        storageRoot = "/sgt/w",
    )

    private fun tool(name: String): ToolDef = ToolDef(
        name = name,
        description = "desc $name",
        parameters = schemaObj(emptyMap()),
    ) { _, _ -> ToolResult.ok("ok $name") }

    @Test
    fun toolDefSchemaMatchesTheDartShape() {
        val def = ToolDef(
            name = "read_file",
            description = "Read a text file.",
            parameters = schemaObj(
                props = mapOf(
                    "path" to schemaStr("File path"),
                    "limit" to schemaInt("How many lines", min = 1, max = 2000),
                ),
                required = listOf("path"),
            ),
            destructive = true,
        ) { _, _ -> ToolResult.ok("") }

        val schema = def.schema
        assertEquals("function", schema["type"]!!.jsonPrimitive.content)
        val fn = schema["function"]!!.jsonObject
        assertEquals("read_file", fn["name"]!!.jsonPrimitive.content)
        assertEquals("Read a text file.", fn["description"]!!.jsonPrimitive.content)
        val params = fn["parameters"]!!.jsonObject
        assertEquals("object", params["type"]!!.jsonPrimitive.content)
        assertEquals(listOf("path"), params["required"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertFalse(params["additionalProperties"]!!.jsonPrimitive.boolean)
        val props = params["properties"]!!.jsonObject
        assertEquals("string", props["path"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        val limit = props["limit"]!!.jsonObject
        assertEquals("integer", limit["type"]!!.jsonPrimitive.content)
        assertEquals(1, limit["minimum"]!!.jsonPrimitive.int)
        assertEquals(2000, limit["maximum"]!!.jsonPrimitive.int)
        assertTrue(def.destructive)
    }

    @Test
    fun schemaHelpersMatchTheDartFields() {
        val obj = schemaObj(
            mapOf(
                "on" to schemaBool("toggle"),
                "ratio" to schemaNum("amount"),
                "mode" to schemaEnum("which", listOf("a", "b")),
            ),
            required = listOf("mode"),
        )
        val props = obj["properties"]!!.jsonObject
        assertEquals("boolean", props["on"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("number", props["ratio"]!!.jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals(listOf("a", "b"), props["mode"]!!.jsonObject["enum"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(listOf("mode"), obj["required"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertFalse(obj["additionalProperties"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun registryDispatchesByNameAppliesTheGateAndReportsUnknownTools() = runBlocking {
        val provider = ToolRegistry(
            tools = listOf(
                ToolDef(
                    name = "echo",
                    description = "echo",
                    parameters = schemaObj(emptyMap()),
                ) { args, _ -> ToolResult.ok("echo:" + args["v"]!!.jsonPrimitive.content) },
                tool("blocked"),
            ),
            gate = { def, _ ->
                if (def.name == "blocked") ToolResult.error("Session gate") else null
            },
        )
        val context = ctx()
        assertEquals(listOf("echo", "blocked"), provider.defs(context).map { it.name })

        val ok = provider.call("echo", buildJsonObject { put("v", "hi") }, context)
        assertFalse(ok.isError)
        assertEquals("echo:hi", ok.content)

        val gated = provider.call("blocked", JsonObject(emptyMap()), context)
        assertTrue(gated.isError)
        assertEquals("Session gate", gated.content)

        val unknown = provider.call("nope", JsonObject(emptyMap()), context)
        assertTrue(unknown.isError)
        assertEquals("Unknown tool: nope", unknown.content)
    }

    @Test
    fun capabilityFilteringMatchesBuildToolsRules() {
        val names = listOf("ui_snapshot", "screenshot", "open_app", "web_open", "list_dir")
        val defs = names.map { tool(it) }
        val allOn = mapOf(
            "screenControl" to true,
            "apps" to true,
            "screenshots" to true,
            "browser" to true,
        )
        assertEquals(names, filterToolsForCapabilities(defs, allOn).map { it.name })

        val allOff = mapOf(
            "screenControl" to false,
            "apps" to false,
            "screenshots" to false,
            "browser" to false,
        )
        assertEquals(
            listOf("list_dir"),
            filterToolsForCapabilities(defs, allOff).map { it.name },
        )
        // Only open_app / web_* / screenshot are gated by their own keys.
        assertEquals(
            listOf("ui_snapshot", "web_open", "list_dir"),
            filterToolsForCapabilities(
                defs,
                mapOf("screenControl" to true, "apps" to false, "screenshots" to false),
            ).map { it.name },
        )
    }

    @Test
    fun screenToolNamesMatchDart() {
        assertEquals(19, screenToolNames.size)
        for (name in listOf(
            "start_screen_control", "stop_screen_control", "drive_screen_control",
            "screenshot", "screen_ui", "ui_snapshot", "ui_dump", "ui_find",
            "ui_tap_text", "ui_scroll_to", "ui_wait_for", "ui_do", "ui_hash",
            "tap", "tap_sequence", "long_press", "swipe", "type_text", "press",
        )) {
            assertTrue(name, isScreenTool(name))
        }
        assertFalse(isScreenTool("list_dir"))
    }

    private class FakeMcpSource : McpToolSource {
        val servers = listOf(
            McpServerConfig(
                id = "srv-1",
                name = "Mail",
                endpoint = "https://mail.example/mcp",
                tools = listOf(
                    McpToolSchema(
                        name = "search",
                        description = "Search mail",
                        inputSchema = buildJsonObject { put("type", "object") },
                        readOnly = true,
                    ),
                ),
            ),
        )

        override suspend fun loadServers(): List<McpServerConfig> = servers

        override fun catalog(servers: List<McpServerConfig>): List<McpCatalogEntry> =
            servers.flatMap { server ->
                server.tools.map { schema ->
                    McpCatalogEntry(server, schema, "mcp_${server.name.lowercase()}_${schema.name}")
                }
            }

        override fun toolDefs(servers: List<McpServerConfig>, only: Set<String>?): List<ToolDef> =
            catalog(servers)
                .filter { only == null || it.wire in only }
                .map { entry ->
                    ToolDef(
                        name = entry.wire,
                        description = entry.schema.description,
                        parameters = schemaObj(emptyMap()),
                        destructive = !entry.schema.readOnly,
                    ) { args, context ->
                        ToolResult.ok(callTool(entry.server, entry.schema.name, args, context))
                    }
                }

        override suspend fun callTool(
            server: McpServerConfig,
            tool: String,
            args: JsonObject,
            ctx: ToolContext,
        ): String = "called ${server.name}/$tool args=$args"
    }

    @Test
    fun mcpToolSourceListsActivatesAndCallsTools() = runBlocking {
        val source = FakeMcpSource()
        val servers = source.loadServers()
        val entries = source.catalog(servers)
        assertEquals(listOf("mcp_mail_search"), entries.map { it.wire })

        val activated = mutableSetOf<String>()
        source.activate(activated, entries)
        assertEquals(setOf("mcp_mail_search"), activated)

        assertTrue(source.toolDefs(servers, only = emptySet()).isEmpty())
        val defs = source.toolDefs(servers, only = activated)
        assertEquals(listOf("mcp_mail_search"), defs.map { it.name })
        assertFalse(defs.single().destructive)

        val result = defs.single().run(buildJsonObject { put("q", "hi") }, ctx())
        assertFalse(result.isError)
        assertTrue(result.content.startsWith("called Mail/search"))
    }
}
