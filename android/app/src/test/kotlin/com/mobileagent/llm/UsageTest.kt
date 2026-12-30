// Kotlin - llm/UsageTest.kt - Phase 1 port of the unit cases of test/usage_test.dart
package com.mobileagent.llm

import com.mobileagent.model.GoUsage
import com.mobileagent.model.Role
import com.mobileagent.model.Settings
import com.mobileagent.model.Usage
import com.mobileagent.model.ChatMessage
import com.mobileagent.model.ChatThread
import com.mobileagent.model.resetLabel
import com.mobileagent.model.usageUrlFor
import com.mobileagent.storage.ThreadStore
import com.mobileagent.storage.storedDeviceUsage
import com.mobileagent.support.Fixtures
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.TimeUnit

class UsageTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var baseUrl: String
    private var hits = 0
    private var status = 200
    private var body = ""
    private var delayMs = 0L
    private val auth = mutableListOf<String>()
    private var runCounter = 0

    @Before
    fun setUp() {
        hits = 0
        status = 200
        delayMs = 0L
        auth.clear()
        body = Fixtures.text("usage/go_quota.json")
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                if (!path.endsWith("/v1/usage")) {
                    return MockResponse().setResponseCode(404)
                }
                hits++
                auth.add(request.getHeader("authorization") ?: "")
                val response = MockResponse()
                    .setResponseCode(status)
                    .setHeader("Content-Type", "application/json")
                    .setBody(body)
                if (delayMs > 0) response.setBodyDelay(delayMs, TimeUnit.MILLISECONDS)
                return response
            }
        }
        server.start()
        runCounter++
        baseUrl = server.url("/go$runCounter${System.nanoTime()}/openai/v1").toString()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun opencode(): Settings = Settings(
        provider = "opencode",
        baseUrl = baseUrl,
        apiKey = "test-key",
        model = "qwen3.8-flash",
    )

    private fun client(): GoUsageClient = GoUsageClient(OkHttpClient())

    @Test
    fun usageUrlForDerivesTheQuotaEndpointFromChatBase() {
        assertEquals(
            "https://opencode.ai/inference/go/v1/usage",
            usageUrlFor("https://opencode.ai/inference/go/openai/v1"),
        )
        assertEquals(
            "https://opencode.ai/inference/go/v1/usage",
            usageUrlFor("https://opencode.ai/inference/go/openai/v1/chat/completions"),
        )
        assertEquals(
            "https://opencode.ai/inference/go/v1/usage",
            usageUrlFor("https://opencode.ai/inference/go/openai/v1/"),
        )
    }

    @Test
    fun fetchParsesTheThreeWindowsAndCarriesTheBearerKey() {
        val result = client().fetch(opencode())
        assertNull(result.error)
        val usage = result.usage!!
        assertEquals(31, usage.rolling.percent)
        assertEquals(71, usage.weekly.percent)
        assertEquals(38, usage.monthly.percent)
        assertEquals("ok", usage.rolling.status)
        assertNotNull(usage.rolling.resetsAt)
        assertEquals(1, hits)
        assertEquals(listOf("Bearer test-key"), auth)
    }

    @Test
    fun percentClampsTo0To100AndBadShapeParsesToNull() {
        val errors = Fixtures.obj("usage/go_quota_errors.json")
        val clamped = errors["clamped"]!!.jsonObject
        val usage = GoUsage.tryParse(clamped)!!
        assertEquals(100, usage.rolling.percent)
        assertEquals(0, usage.weekly.percent)
        assertNull(usage.weekly.resetsAt)
        assertEquals(38, usage.monthly.percent)
        assertEquals(
            2026,
            usage.monthly.resetsAt!!.atZone(ZoneOffset.UTC).year,
        )
        assertNull(GoUsage.tryParse(buildJsonObject { }))
        assertNull(GoUsage.tryParse(buildJsonObject { put("usage", buildJsonObject { }) }))
        assertNull(GoUsage.tryParse(Fixtures.obj("usage/go_quota_malformed.json")))
        assertNull(GoUsage.tryParse(buildJsonObject { put("usage", buildJsonObject { put("rolling", 3) }) }))
    }

    @Test
    fun non200AndBadJsonComeBackFailedNeverThrown() {
        val errors = Fixtures.obj("usage/go_quota_errors.json")
        status = 500
        var result = client().fetch(opencode())
        assertNull(result.usage)
        assertTrue(result.error!!.contains("500"))

        body = errors["not_json"]!!.jsonPrimitive.content
        status = 200
        result = client().fetch(opencode())
        assertNull(result.usage)
        assertTrue(result.error!!.contains("JSON"))

        body = errors["unrelated"]!!.toString()
        result = client().fetch(opencode())
        assertNull(result.usage)
        assertNotNull(result.error)

        body = errors["scalar"]!!.toString()
        result = client().fetch(opencode())
        assertNull(result.usage)
        assertEquals("unexpected response shape", result.error)
    }

    @Test
    fun slowEndpointTimesOutIntoAFailedResult() {
        delayMs = 800
        val result = client().fetch(opencode(), timeout = Duration.ofMillis(150))
        assertNull(result.usage)
        assertTrue(result.error!!.contains("timed out"))
    }

    @Test
    fun resetLabelHoursUnderADayWeekdayBeyond() {
        val zone = ZoneId.systemDefault()
        val now = LocalDateTime.of(2026, 12, 3, 13, 0).atZone(zone).toInstant()
        assertEquals("resets in 6h", resetLabel(now.plus(Duration.ofHours(6).plusMinutes(36)), now))
        assertEquals("resets in 45m", resetLabel(now.plus(Duration.ofMinutes(45)), now))
        assertEquals("resets in 23h", resetLabel(now.plus(Duration.ofHours(23).plusMinutes(59)), now))
        assertEquals(
            "resets Mon 07 Dec",
            resetLabel(LocalDateTime.of(2026, 12, 7, 0, 0).atZone(zone).toInstant(), now),
        )
        assertEquals(
            "resets Tue 22 Dec",
            resetLabel(LocalDateTime.of(2026, 12, 22, 17, 25).atZone(zone).toInstant(), now),
        )
        assertEquals("resets now", resetLabel(now, now))
    }

    @Test
    fun sixtySecondCacheRepeatsWithoutSecondHitThenExpires() {
        var clock = LocalDateTime.of(2026, 12, 3, 12, 0)
            .atZone(ZoneId.systemDefault()).toInstant()
        val settings = opencode()
        val client = client()
        val first = client.fetchCached(settings, now = { clock })
        assertNotNull(first.usage)
        assertEquals(1, hits)

        // Inside the window the cache answers; the endpoint sees nothing.
        clock = clock.plus(Duration.ofSeconds(30))
        val cached = client.fetchCached(settings, now = { clock })
        assertEquals(31, cached.usage!!.rolling.percent)
        assertEquals(1, hits)

        // Past the window the endpoint is asked again.
        clock = clock.plus(Duration.ofSeconds(31))
        client.fetchCached(settings, now = { clock })
        assertEquals(2, hits)

        // Force skips the cache even inside the window.
        client.fetchCached(settings, force = true, now = { clock })
        assertEquals(3, hits)
    }

    @Test
    fun storedDeviceUsageSumsEveryStoredThreadFromDisk() {
        val dir = tmp.newFolder()
        val store = ThreadStore(dir)
        val t1 = ChatThread(id = "t1")
        t1.messages.addAll(
            listOf(
                ChatMessage(
                    id = "a1",
                    role = Role.ASSISTANT,
                    text = "one",
                    usage = Usage(prompt = 1532, completion = 5, cached = 1408, listCost = 0.0002328),
                ),
                ChatMessage(id = "u1", role = Role.USER, text = "hi"),
                ChatMessage(id = "a2", role = Role.ASSISTANT, text = "no usage"),
            ),
        )
        store.save(t1)
        val t2 = ChatThread(id = "t2")
        t2.messages.add(
            ChatMessage(
                id = "a3",
                role = Role.ASSISTANT,
                text = "two",
                usage = Usage(prompt = 1000, completion = 10, cached = 1000),
            ),
        )
        store.save(t2)

        val totals = storedDeviceUsage(store)
        assertEquals(2, totals.turns)
        assertEquals(2532, totals.prompt)
        assertEquals(15, totals.completion)
        assertEquals(2408, totals.cached)
        assertEquals(95, totals.cachePercent)
        assertEquals(0.0002328, totals.listCost, 1e-9)

        // An unreadable thread file is skipped, not fatal.
        File(dir, "broken.json").writeText("{oops")
        assertEquals(2, storedDeviceUsage(store).turns)
    }

    @Test
    fun malformedBaseUrlReturnsAFailedResultInsteadOfThrowing() {
        val result = client().fetch(
            Settings(
                provider = "opencode",
                baseUrl = "not a url",
                apiKey = "k",
            ),
        )
        assertNull(result.usage)
        assertTrue(!result.error.isNullOrEmpty())
    }
}
