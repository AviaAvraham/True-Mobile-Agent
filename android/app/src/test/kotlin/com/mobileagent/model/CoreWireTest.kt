// Kotlin - model/CoreWireTest.kt - Phase 1 port of test/core_test.dart
package com.mobileagent.model

import com.mobileagent.support.Fixtures
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class CoreWireTest {

    // ---- wire format -------------------------------------------------------

    @Test
    fun assistantToolCallKeepsEmptyContentAsNull() {
        val message = ChatMessage(
            id = "m1",
            role = Role.ASSISTANT,
            toolCalls = listOf(
                ToolCall(id = "c1", name = "tap", arguments = "{\"x\":1,\"y\":2}"),
            ),
        )
        val wire = message.toWire()
        assertEquals("assistant", wire["role"]?.jsonPrimitive?.content)
        assertTrue(wire.containsKey("content"))
        assertTrue(wire["content"] is kotlinx.serialization.json.JsonNull)
        assertEquals(1, wire["tool_calls"]!!.jsonArray.size)
    }

    @Test
    fun editedUserMessageSurvivesJsonRoundTrip() {
        val message = ChatMessage(
            id = "m3",
            role = Role.USER,
            text = "revised",
            edited = true,
            reasoning = "why not",
        )
        val restored = ChatMessage.fromJsonObject(
            Json.parseToJsonElement(message.toJsonObject().toString()).jsonObject,
        )
        assertTrue(restored.edited)
        assertEquals("revised", restored.text)
        assertEquals("why not", restored.reasoning)
    }

    @Test
    fun userMessageWithImageBecomesContentArray() {
        val message = ChatMessage(
            id = "m2",
            role = Role.USER,
            text = "look",
            images = listOf(Attachment(base64 = "AAAA", label = "shot.jpg")),
        )
        val wire = message.toWire()
        val parts = wire["content"]!!.jsonArray
        assertEquals("text", parts.first().jsonObject["type"]?.jsonPrimitive?.content)
        assertEquals("image_url", parts.last().jsonObject["type"]?.jsonPrimitive?.content)
        val url = parts.last().jsonObject["image_url"]!!.jsonObject["url"]!!
            .jsonPrimitive.content
        assertTrue(url.startsWith("data:image/jpeg;base64,"))
    }

    @Test
    fun toolMessageCarriesTheCallId() {
        val message = ChatMessage(
            id = "m3",
            role = Role.TOOL,
            toolCallId = "c1",
            text = "ok",
        )
        assertEquals(
            buildJsonObject {
                put("role", "tool")
                put("tool_call_id", "c1")
                put("content", "ok")
            },
            message.toWire(),
        )
    }

    @Test
    fun roundTripsThroughJson() {
        val message = ChatMessage(
            id = "m4",
            role = Role.ASSISTANT,
            text = "done",
            usage = Usage(prompt = 3, completion = 2),
        )
        val restored = ChatMessage.fromJsonObject(
            Json.parseToJsonElement(message.toJsonObject().toString()).jsonObject,
        )
        assertEquals("done", restored.text)
        assertEquals(5, restored.usage?.total)
        assertEquals(Role.ASSISTANT, restored.role)
    }

    @Test
    fun usageFromJsonParsesCachedReasoningCostBlocks() {
        val usage = Usage.fromJsonObject(Fixtures.obj("usage/usage_opencode.json"))
        assertEquals(1532, usage.prompt)
        assertEquals(5, usage.completion)
        assertEquals(1408, usage.cached)
        assertEquals(5, usage.reasoning)
        assertEquals(0.0002328, usage.listCost, 1e-9)
        assertEquals(0.00013968, usage.allowance, 1e-9)
        assertEquals(92, usage.cachePercent)
    }

    @Test
    fun usageFromJsonWithoutDetailBlocksStaysAllZero() {
        val bare = Usage.fromJsonObject(
            Json.parseToJsonElement("""{"prompt_tokens": 12, "completion_tokens": 3}""")
                .jsonObject,
        )
        assertEquals(12, bare.prompt)
        assertEquals(3, bare.completion)
        assertEquals(0, bare.cached)
        assertEquals(0, bare.reasoning)
        assertEquals(0.0, bare.listCost, 0.0)
        assertEquals(0.0, bare.allowance, 0.0)
        assertEquals(0, bare.cachePercent)

        val persisted = Usage.fromJsonObject(Fixtures.obj("usage/usage_legacy_short.json"))
        assertEquals(9, persisted.prompt)
        assertEquals(0, persisted.cached)
        assertEquals(0, Usage.fromJsonObject(JsonObject(emptyMap())).total)
    }

    @Test
    fun usageKeepsCachedReasoningCostAcrossJsonRoundTrip() {
        val usage = Usage.fromJsonObject(
            Json.parseToJsonElement(
                """
                {
                  "prompt_tokens": 1532,
                  "completion_tokens": 5,
                  "prompt_tokens_details": {"cached_tokens": 1408},
                  "completion_tokens_details": {"reasoning_tokens": 5},
                  "opencode": {"list_cost": 0.0002328, "allowance": 0.00013968}
                }
                """.trimIndent(),
            ).jsonObject,
        )
        val restored = Usage.fromJsonObject(
            Json.parseToJsonElement(usage.toJsonObject().toString()).jsonObject,
        )
        assertEquals(1408, restored.cached)
        assertEquals(5, restored.reasoning)
        assertEquals(0.0002328, restored.listCost, 1e-9)
        assertEquals(0.00013968, restored.allowance, 1e-9)
        assertEquals(92, restored.cachePercent)
        assertEquals(
            buildJsonObject {
                put("prompt", 0)
                put("completion", 0)
            },
            Usage().toJsonObject(),
        )
    }

    @Test
    fun cachePercentageMaths() {
        assertEquals(92, cachePercentOf(1408, 1532))
        assertEquals(93, cachePercentOf(198000, 214000))
        assertEquals(100, cachePercentOf(4200, 4200))
        assertEquals(100, cachePercentOf(5000, 4200))
        assertEquals(0, cachePercentOf(0, 4200))
        assertEquals(0, cachePercentOf(1408, 0))
    }

    // ---- runtime overrides -------------------------------------------------

    @Test
    fun runtimeOverridesAcceptStringsForNumbersAndRejectJunk() {
        val applied = RuntimeConfig.apply(
            Settings(),
            mapOf(
                "maxSteps" to JsonPrimitive("12"),
                "vision" to JsonPrimitive("true"),
                "model" to JsonPrimitive("x/y"),
                "maxStepsBogus" to JsonPrimitive(5),
            ),
        )
        assertEquals(12, applied.maxSteps)
        assertTrue(applied.vision)
        assertEquals("x/y", applied.model)
    }

    @Test
    fun runtimeOverridesCannotTurnOffSafetyFlagsFromWritableFile() {
        val base = Settings(allowWrites = false, confirmDestructive = true)
        val applied = RuntimeConfig.apply(
            base,
            mapOf(
                "allowWrites" to JsonPrimitive("true"),
                "confirmDestructive" to JsonPrimitive(false),
                "autoApproveShell" to JsonPrimitive(true),
            ),
        )
        assertFalse(applied.allowWrites)
        assertTrue(applied.confirmDestructive)
        assertFalse(applied.autoApproveShell)
    }

    @Test
    fun runtimeOverridesClampAbsurdStepCounts() {
        val applied = RuntimeConfig.apply(
            Settings(),
            mapOf("maxSteps" to JsonPrimitive(100000)),
        )
        assertEquals(10000, applied.maxSteps)
    }

    @Test
    fun runtimeOverridesZeroMeansNoStepLimit() {
        val applied = RuntimeConfig.apply(
            Settings(),
            mapOf("maxSteps" to JsonPrimitive(0)),
        )
        assertEquals(0, applied.maxSteps)
    }

    // ---- settings ----------------------------------------------------------

    @Test
    fun settingsSurvivesJsonRoundTrip() {
        val settings = Settings(
            baseUrl = "https://example.test/v1",
            model = "some/model",
            temperature = 0.2,
            maxSteps = 12,
            vision = true,
            permissionMode = PermissionMode.AUTO,
            effortByModel = mapOf("some/model" to "high"),
        )
        val restored = Settings.fromJsonObject(
            Json.parseToJsonElement(settings.toJsonString()).jsonObject,
        )
        assertEquals("https://example.test/v1", restored.baseUrl)
        assertEquals("some/model", restored.model)
        assertEquals(0.2, restored.temperature ?: 0.0, 0.0)
        assertEquals(12, restored.maxSteps)
        assertTrue(restored.vision)
        assertEquals(PermissionMode.AUTO, restored.permissionMode)
        assertEquals("high", restored.effortFor("some/model"))
    }

    @Test
    fun oldBooleanStillMigratesToPermissionMode() {
        val restored = Settings.fromJsonObject(
            buildJsonObject { put("autoApproveShell", true) },
        )
        assertEquals(PermissionMode.UNRESTRICTED, restored.permissionMode)
        val manual = Settings.fromJsonObject(JsonObject(emptyMap()))
        assertEquals(PermissionMode.MANUAL, manual.permissionMode)
    }

    @Test
    fun permissionModeCannotBeChangedFromAgentConfig() {
        val base = Settings(permissionMode = PermissionMode.MANUAL)
        val applied = RuntimeConfig.apply(
            base,
            mapOf(
                "permissionMode" to JsonPrimitive("unrestricted"),
                "autoApproveShell" to JsonPrimitive(true),
            ),
        )
        assertEquals(PermissionMode.MANUAL, applied.permissionMode)
    }

    @Test
    fun systemPromptListsOpenAppOutsideScreenControlGate() {
        val prompt = buildSystemPrompt(Settings(), emptyMap())
        val gateLine = prompt.split('\n')
            .first { it.contains("call start_screen_control before any screen tool") }
        assertFalse(gateLine.contains("open_app"))
        assertTrue(prompt.contains("open_app launches an app"))
    }

    // ---- phase 1 helper ports not in core_test -----------------------------

    @Test
    fun locationSnippetCarriesCoordinatesAndMapsLink() {
        val text = formatLocationSnippet(32.0852999, 34.7817676)
        assertTrue(text.startsWith("Location: "))
        assertTrue(text.contains("32.08530"))
        assertTrue(text.contains("34.78177"))
        assertTrue(text.contains("https://maps.google.com/?q=32.08530,34.78177"))
    }

    @Test
    fun providerPresetsKeepExactIdsAndValues() {
        assertEquals(6, ProviderPreset.all.size)
        assertEquals("opencode", ProviderPreset.opencode.id)
        assertEquals("OpenCode Go", ProviderPreset.opencode.label)
        assertEquals(
            "https://opencode.ai/inference/go/openai/v1",
            ProviderPreset.opencode.baseUrl,
        )
        assertEquals("qwen3.8-flash", ProviderPreset.opencode.model)
        assertEquals("https://openrouter.ai/api/v1", ProviderPreset.openrouter.baseUrl)
        assertEquals("anthropic/claude-sonnet-4.5", ProviderPreset.openrouter.model)
        assertEquals("https://api.openai.com/v1", ProviderPreset.openai.baseUrl)
        assertEquals("https://api.groq.com/openai/v1", ProviderPreset.groq.baseUrl)
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/openai",
            ProviderPreset.gemini.baseUrl,
        )
        assertEquals("custom", ProviderPreset.byId("nope").id)
        assertEquals("", ProviderPreset.custom.baseUrl)
    }

    @Test
    fun permissionModeWireValuesAndLabelsAreExact() {
        assertEquals("manual", PermissionMode.MANUAL.wire)
        assertEquals("auto", PermissionMode.AUTO.wire)
        assertEquals("unrestricted", PermissionMode.UNRESTRICTED.wire)
        assertEquals("Manual", PermissionMode.MANUAL.label)
        assertEquals("Unrestricted", PermissionMode.UNRESTRICTED.label)
        assertEquals(PermissionMode.UNRESTRICTED, PermissionMode.fromWire("unrestricted"))
        assertEquals(PermissionMode.MANUAL, PermissionMode.fromWire(42))
        assertEquals(PermissionMode.UNRESTRICTED, PermissionMode.fromWire(null, legacyAutoApprove = true))
    }

    @Test
    fun liveRowHelpersMatchDartBehavior() {
        assertTrue(isRunningText("running\u2026"))
        assertTrue(isRunningText("running\u2026\nsome output\n"))
        assertTrue(isRunningText("running in background\u2026"))
        assertTrue(isBackgroundedText("running in background\u2026\ntail"))
        assertFalse(isBackgroundedText("running\u2026"))
        assertFalse(isRunningText("exit: 0\nstdout:\nok"))
        assertEquals(
            listOf("line 1", "line 2", "line 3"),
            commandPreviewLines("running\u2026\nline 1\nline 2\nline 3\n\n"),
        )
        assertEquals("Build", commandTitleFromArgs("{\"title\":\"  Build  \"}"))
        assertNull(commandTitleFromArgs("not json"))
        assertEquals("12s", formatElapsed(Instant.EPOCH, Instant.EPOCH.plusSeconds(12)))
        assertEquals("1m05s", formatElapsed(Instant.EPOCH, Instant.EPOCH.plusSeconds(65)))
        assertEquals("2h07m", formatElapsed(Instant.EPOCH, Instant.EPOCH.plusSeconds(2 * 3600 + 7 * 60)))
        val message = ChatMessage(
            id = "r",
            role = Role.TOOL,
            text = "running\u2026",
            toolJobId = 7,
            createdAt = Instant.EPOCH,
        )
        assertTrue(canMoveToBackground(message, Instant.EPOCH.plusSeconds(10)))
        assertFalse(canMoveToBackground(message, Instant.EPOCH.plusSeconds(9)))
    }

    @Test
    fun systemPromptIncludesDeviceMemoryAndUserInstructions() {
        val settings = Settings(
            permissionMode = PermissionMode.AUTO,
            allowWrites = false,
            vision = false,
            systemPrompt = "  be brief  ",
            effortByModel = mapOf(Settings().model to "high"),
        )
        val prompt = buildSystemPrompt(
            settings,
            mapOf(
                "model" to "Pixel 8",
                "android" to "14",
                "screenWidth" to 1080,
                "screenHeight" to 2400,
                "storageRoot" to "/sdcard",
            ),
            mapOf("screenControl" to false),
            "  likes tea  ",
        )
        assertTrue(prompt.contains("Pixel 8, Android 14, screen 1080x2400 px"))
        assertTrue(prompt.contains("shared storage root: /sdcard"))
        assertTrue(prompt.contains("writes disabled"))
        assertTrue(prompt.contains("permissions: auto \u2014 chosen by the user; you cannot change it"))
        assertTrue(prompt.contains("- reasoning effort: high"))
        assertTrue(prompt.contains("the selected model is text only"))
        assertTrue(prompt.contains("screen control is NOT available on this platform"))
        assertTrue(prompt.contains("What you remember about this user, from earlier sessions\nlikes tea"))
        assertTrue(prompt.contains("Additional instructions from the user\nbe brief"))
    }

    @Test
    fun configStoreAcceptsNumbersAsStrings() {
        val base = Settings(maxSteps = 3, temperature = 0.1, maxTokens = 10)
        val applied = RuntimeConfig.apply(
            base,
            mapOf(
                "temperature" to JsonPrimitive("1.25"),
                "maxTokens" to JsonPrimitive("2048"),
                "stream" to JsonPrimitive("0"),
                "vision" to JsonPrimitive("YES"),
                "systemPrompt" to JsonPrimitive("   "),
            ),
        )
        assertEquals(1.25, applied.temperature ?: 0.0, 0.0)
        assertEquals(2048, applied.maxTokens)
        assertFalse(applied.stream)
        assertTrue(applied.vision)
        assertEquals("", applied.systemPrompt)
    }

    @Test
    fun commandTitleAndModelInfoHelpers() {
        val model = ModelInfo(id = "m", name = "pretty", efforts = listOf("low"))
        assertTrue(model.reasoning)
        assertTrue(model.chat)
        assertEquals("pretty", model.label)
        assertEquals("pretty", modelDisplayName(listOf(model), "m"))
        assertEquals("x", modelDisplayName(listOf(model), "x"))
        assertEquals("m", ModelInfo(id = "m").toString())
        assertNotNull(JsonPrimitive("x").contentOrNull)
    }
}
