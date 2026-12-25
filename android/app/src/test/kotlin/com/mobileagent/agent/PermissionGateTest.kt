// Kotlin - agent/PermissionGateTest.kt - Phase 4a classifier wire/cache/cooldown
package com.mobileagent.agent

import com.mobileagent.llm.LlmException
import com.mobileagent.model.PermissionMode
import com.mobileagent.model.Settings
import com.mobileagent.support.FakeLlmServer
import com.mobileagent.support.ScriptedTurn
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Duration
import java.time.Instant

class PermissionGateTest {

    private lateinit var server: FakeLlmServer

    @Before
    fun setUp() {
        server = FakeLlmServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.close()
    }

    private fun settings(
        mode: PermissionMode = PermissionMode.AUTO,
        baseUrl: String = "https://example.invalid/v1",
        apiKey: String = "test-key",
    ): Settings = Settings(
        permissionMode = mode,
        baseUrl = baseUrl,
        apiKey = apiKey,
    )

    private fun gate(reply: suspend (Settings, String) -> String): PermissionGate =
        PermissionGate(classifier = ClassifierCall { s, a -> reply(s, a) })

    @Test
    fun networkClassifierSendsExactRequestAndParsesReply() = runBlocking {
        server.queue.add(ScriptedTurn(text = "  safe\n"))
        val settings = Settings(
            provider = "gemini",
            baseUrl = server.baseUrl,
            apiKey = "test-key",
            model = "gemini-3.5-flash-lite",
            classifierModel = "gate-classifier",
            temperature = 0.7,
            maxTokens = 1024,
            stream = true,
            fallbackModels = listOf("fb/model"),
            effortByModel = mapOf(
                "gate-classifier" to "high",
                "gemini-3.5-flash-lite" to "low",
            ),
        )
        val gate = PermissionGate()
        assertEquals(
            CommandVerdict.SAFE,
            gate.classify(settings, "Termux shell command: ls"),
        )

        val request = server.requests.single()
        assertEquals("/v1/chat/completions", request.path)
        assertEquals("gate-classifier", request.model)
        assertEquals("permission-gate", request.headers["x-opencode-session"])
        assertEquals(2, request.messages.size)
        val system = request.messages[0].jsonObject
        assertEquals("system", system["role"]?.jsonPrimitive?.content)
        assertEquals(kClassifierSystemPrompt, system["content"]?.jsonPrimitive?.content)
        val user = request.messages[1].jsonObject
        assertEquals("user", user["role"]?.jsonPrimitive?.content)
        assertEquals(
            "<action>Termux shell command: ls</action>",
            user["content"]?.jsonPrimitive?.content,
        )
        val body = request.body
        assertFalse(body["stream"]!!.jsonPrimitive.boolean)
        assertEquals(256, body["max_tokens"]!!.jsonPrimitive.int)
        assertEquals(0.0, body["temperature"]!!.jsonPrimitive.double, 0.0)
        assertFalse(body.containsKey("tools"))
        assertFalse(body.containsKey("tool_choice"))
        assertFalse(body.containsKey("reasoning_effort"))
        assertEquals(1, gate.cachedCount)
    }

    @Test
    fun networkClassifierParseOfRiskyReplyAsksInAutoMode() = runBlocking {
        server.queue.add(ScriptedTurn(text = "RISKY"))
        val settings = Settings(
            permissionMode = PermissionMode.AUTO,
            baseUrl = server.baseUrl,
            apiKey = "test-key",
        )
        val gate = PermissionGate()
        assertTrue(
            gate.shouldAsk(settings, "Termux shell command: rm -rf /tmp/x", flaggedByPattern = true),
        )
        assertEquals(1, server.requests.size)
    }

    @Test
    fun responseParsingAcceptsMixedCaseAndPrefersRisky() = runBlocking {
        val replies = ArrayDeque(listOf("  safe\n", "RiSkY", "this is RISKY but also SAFE", "no verdict"))
        val gate = gate { _, _ -> replies.removeFirst() }
        val s = settings()
        assertEquals(CommandVerdict.SAFE, gate.classify(s, "one"))
        assertEquals(CommandVerdict.RISKY, gate.classify(s, "two"))
        assertEquals(CommandVerdict.RISKY, gate.classify(s, "three"))
        assertNull(gate.classify(s, "four"))
        assertEquals(3, gate.cachedCount)
    }

    @Test
    fun classifierResultIsCachedPerKey() = runBlocking {
        var calls = 0
        val gate = gate { _, _ ->
            calls++
            "SAFE"
        }
        val s = settings()
        assertEquals(CommandVerdict.SAFE, gate.classify(s, "ls"))
        assertEquals(CommandVerdict.SAFE, gate.classify(s, "ls"))
        assertEquals(1, calls)
        assertEquals(1, gate.cachedCount)
        // A different classifier model is a different key.
        assertEquals(CommandVerdict.SAFE, gate.classify(s.copyWith(model = "other"), "ls"))
        assertEquals(2, calls)
    }

    @Test
    fun explicitCacheKeySharesAVerdictAcrossDifferentActions() = runBlocking {
        var calls = 0
        val gate = gate { _, _ ->
            calls++
            "SAFE"
        }
        val s = settings()
        assertEquals(CommandVerdict.SAFE, gate.classify(s, "one", cacheKey = "shared"))
        assertEquals(CommandVerdict.SAFE, gate.classify(s, "two", cacheKey = "shared"))
        assertEquals(1, calls)
    }

    @Test
    fun failureCooldownRetriesAfterSixtySeconds() = runBlocking {
        var now = Instant.parse("2026-12-24T12:00:00Z")
        var calls = 0
        val gate = PermissionGate(
            clock = { now },
            classifier = ClassifierCall { _, _ ->
                calls++
                if (calls == 1) throw LlmException("offline") else "SAFE"
            },
        )
        val s = settings()
        assertNull(gate.classify(s, "ls"))
        assertNull(gate.classify(s, "ls"))
        assertEquals(1, calls)
        now = now.plusSeconds(60)
        assertEquals(CommandVerdict.SAFE, gate.classify(s, "ls"))
        assertEquals(2, calls)
    }

    @Test
    fun failureSetsGlobalCooldownAndClearCacheResetsIt() = runBlocking {
        var now = Instant.parse("2026-12-24T12:00:00Z")
        var calls = 0
        val gate = PermissionGate(
            clock = { now },
            classifier = ClassifierCall { _, _ ->
                calls++
                if (calls == 1) throw LlmException("offline") else "SAFE"
            },
        )
        val s = settings()
        assertNull(gate.classify(s, "first"))
        // A different action is suppressed by the global cooldown: no request.
        assertNull(gate.classify(s, "second"))
        assertEquals(1, calls)
        now = now.plusSeconds(10)
        gate.clearCache()
        assertEquals(CommandVerdict.SAFE, gate.classify(s, "second"))
        assertEquals(2, calls)
        assertEquals(1, gate.cachedCount)
    }

    @Test
    fun cancellationAbandonsTheRequestWithoutPoisoningTheCache() = runBlocking {
        var calls = 0
        var delayNext = 5_000L
        val gate = PermissionGate(
            classifier = ClassifierCall { _, _ ->
                calls++
                if (delayNext > 0) delay(delayNext)
                "SAFE"
            },
            pollIntervalMs = 10,
        )
        val s = settings()
        val started = System.nanoTime()
        assertNull(gate.classify(s, "ls", isCancelled = { true }))
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue("cancel took ${elapsedMs}ms", elapsedMs < 2_000)
        assertEquals(1, calls)
        // Cancellation recorded no failure/cooldown: the same key works next.
        delayNext = 0
        assertEquals(CommandVerdict.SAFE, gate.classify(s, "ls", isCancelled = { false }))
        assertEquals(2, calls)
    }

    @Test
    fun timeoutRecordsAFailureAndFallsIntoCooldown() = runBlocking {
        var calls = 0
        val gate = PermissionGate(
            classifier = ClassifierCall { _, _ ->
                calls++
                delay(5_000)
                "SAFE"
            },
            timeout = Duration.ofMillis(50),
        )
        val s = settings()
        assertNull(gate.classify(s, "ls"))
        assertEquals(1, calls)
        val started = System.nanoTime()
        assertNull(gate.classify(s, "other"))
        assertTrue(((System.nanoTime() - started) / 1_000_000) < 1_000)
        assertEquals(1, calls)
    }
}
