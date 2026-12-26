// Kotlin - test/kotlin/com/mobileagent/llm/LiveProviderSmokeTest.kt - optional live provider smoke test
package com.mobileagent.llm

import com.mobileagent.model.ProviderPreset
import com.mobileagent.model.Settings
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Optional live check of the OpenCode Go preset defaults. Skipped unless
 * `LIVE_LLM_API_KEY` is set, so the normal `testDebugUnitTest` run stays
 * offline (the test shows as skipped). Triggered manually by the
 * `live-provider` workflow job (`workflow_dispatch` with `live=true`).
 *
 * Env:
 *   LIVE_LLM_API_KEY   required to run (repo secret in CI)
 *   LIVE_LLM_BASE_URL  optional override (default: OpenCode Go preset base URL)
 *   LIVE_LLM_MODEL     optional override (default: OpenCode Go preset model)
 */
class LiveProviderSmokeTest {

    @Test
    fun liveProviderRepliesToPing() {
        val apiKey = System.getenv("LIVE_LLM_API_KEY").orEmpty().trim()
        assumeTrue("LIVE_LLM_API_KEY not set; skipping live provider smoke test", apiKey.isNotEmpty())

        val preset = ProviderPreset.opencode
        val baseUrl = System.getenv("LIVE_LLM_BASE_URL").orEmpty().trim().ifEmpty { preset.baseUrl }
        val model = System.getenv("LIVE_LLM_MODEL").orEmpty().trim().ifEmpty { preset.model.orEmpty() }
        assumeTrue("LIVE_LLM_MODEL is empty and preset has no model", model.isNotEmpty())

        val settings = Settings(
            provider = preset.id,
            baseUrl = baseUrl,
            apiKey = apiKey,
            model = model,
            temperature = 0.0,
            maxTokens = 32,
            maxSteps = 0,
            stream = false,
        )
        val client = LlmClient(settings, sessionId = "live-provider-smoke")

        val prompt = buildJsonObject {
            put("role", "user")
            put("content", "Reply with the single word: pong")
        }

        try {
            val turn = runBlocking { client.chat(listOf(prompt)) }
            assertTrue(
                "Expected non-empty reply text from $baseUrl ($model), got: $turn",
                turn.text.isNotBlank(),
            )
            println("Live provider reply ($model): ${turn.text.trim()}")
        } catch (e: LlmException) {
            // Surface the provider's error copy (including 402/429 messages)
            // as a test failure so a manual dispatch shows the real reason.
            throw AssertionError(
                "Live provider $model at $baseUrl failed (status=${e.status}): ${e.message}",
                e,
            )
        }
    }
}
