// Kotlin - tools/AppToolsTest.kt - Phase 5b port of the deferred core_test.dart
// tool-surface cases (screenshot capability, tool schemas, screen-tool gate,
// open_app capability gating).
package com.mobileagent.tools

import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppToolsTest {

    @Test
    fun dropsScreenshotWhenThePlatformCannotTakeOne() {
        val tools = buildTools(mapOf("screenControl" to true, "screenshots" to false))
        assertTrue(tools.none { it.name == "screenshot" })
        assertTrue(tools.any { it.name == "screen_ui" })
    }

    @Test
    fun toolSchemasAreValidFunctionDefinitions() {
        val tools = buildTools()
        assertEquals(59, tools.size)
        assertTrue(tools.size > 15)
        for (tool in tools) {
            val schema = tool.schema
            assertEquals("function", schema["type"]!!.jsonPrimitive.content)
            val fn = schema["function"]!!.jsonObject
            assertEquals(tool.name, fn["name"]!!.jsonPrimitive.content)
            val params = fn["parameters"]!!.jsonObject
            assertEquals("object", params["type"]!!.jsonPrimitive.content)
            assertFalse(params["additionalProperties"]!!.jsonPrimitive.booleanOrNull == true)
        }
    }

    @Test
    fun screenToolsDisappearWithoutTheCapability() {
        val tools = buildTools(mapOf("screenControl" to false))
        assertTrue(tools.none { it.name in screenToolNames })
        assertTrue(tools.any { it.name == "list_dir" })
        assertEquals(40, tools.size)
        for (name in listOf("clipboard", "device_info", "wait")) {
            assertTrue(name, tools.any { it.name == name })
        }
    }

    @Test
    fun openAppStaysAvailableWithoutScreenControl() {
        val tools = buildTools(mapOf("screenControl" to false))
        assertTrue(tools.any { it.name == "open_app" })
        assertTrue(tools.any { it.name == "list_apps" })
    }

    @Test
    fun openAppHidesWhenTheBridgeHasNoAppsCapability() {
        val tools = buildTools(mapOf("screenControl" to true, "apps" to false))
        assertTrue(tools.none { it.name == "open_app" })
        assertTrue(tools.any { it.name == "list_apps" })
    }

    @Test
    fun everyGroup2ToolIsPresentWithScreenControlOn() {
        val byName = buildTools().associateBy { it.name }
        val group2 = listOf(
            "ui_find", "ui_tap_text", "ui_scroll_to", "ui_wait_for", "ui_hash", "ui_do",
            "start_screen_control", "stop_screen_control", "drive_screen_control",
            "ui_snapshot", "tap_sequence", "screenshot", "screen_ui", "ui_dump", "tap",
            "long_press", "swipe", "type_text", "press", "open_app", "list_apps",
            "clipboard", "device_info", "wait",
        )
        for (name in group2) {
            assertTrue("missing $name", byName.containsKey(name))
        }
    }

    @Test
    fun everyGroup3ToolIsPresentWithTheDefaultCapabilities() {
        val byName = buildTools().associateBy { it.name }
        val group3 = listOf(
            "calendar", "fetch_url", "web_open", "web_snapshot", "web_click_text",
            "web_click", "web_type", "web_eval", "web_close", "open_url",
        )
        for (name in group3) {
            assertTrue("missing $name", byName.containsKey(name))
        }
    }

    @Test
    fun browserCapabilityHidesOnlyWebStarTools() {
        val tools = buildTools(mapOf("screenControl" to true, "browser" to false))
        assertTrue(tools.none { it.name.startsWith("web_") })
        for (name in listOf("calendar", "fetch_url", "open_url", "list_dir")) {
            assertTrue(name, tools.any { it.name == name })
        }
    }

    @Test
    fun useMcpIsThe59thBuiltInAndIsNeverCapabilityGated() {
        val tools = buildTools()
        assertEquals("use_mcp", tools.last().name)
        assertEquals(59, tools.size)
        for (caps in listOf(
            mapOf("screenControl" to false, "apps" to false, "screenshots" to false, "browser" to false),
            mapOf("screenControl" to true),
        )) {
            assertTrue(caps.toString(), buildTools(caps).any { it.name == "use_mcp" })
        }
        val useMcp = tools.first { it.name == "use_mcp" }
        assertEquals(
            "What you want to do, or a tool name",
            useMcp.parameters["properties"]!!.jsonObject["query"]!!.jsonObject["description"]!!
                .jsonPrimitive.content,
        )
        assertEquals(
            listOf("query"),
            useMcp.parameters["required"]!!.jsonArray.map { it.jsonPrimitive.content },
        )
    }
}
