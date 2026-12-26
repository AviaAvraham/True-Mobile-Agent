// Kotlin - tools/WebAndFetchToolsTest.kt - Phase 5c web_* / open_url / fetch_url
//
// Ports the 2 deferred tools_test.dart web_eval gating cases 1:1 and adds the
// Group 3 surfaces: web_open/snapshot/click_text/click/type/close, open_url
// (including the no-activity copy), and fetch_url over MockWebServer.
package com.mobileagent.tools

import com.mobileagent.model.Settings
import com.mobileagent.platform.ActivityGateway
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

class WebAndFetchToolsTest {

    private lateinit var platform: FakeToolPlatform
    private val confirms = mutableListOf<Pair<String, String>>()
    private var confirmAnswer = true
    private var server: MockWebServer? = null

    @Before
    fun setUp() {
        platform = FakeToolPlatform()
        confirms.clear()
        confirmAnswer = true
    }

    @After
    fun tearDown() {
        server?.shutdown()
        server = null
    }

    private fun ctx(): ToolContext = testCtx(
        storageRoot = "/tmp",
        settings = Settings(),
        platform = platform,
        confirm = { title, body ->
            confirms.add(title to body)
            confirmAnswer
        },
    )

    private suspend fun run(name: String, args: JsonObject): ToolResult =
        tool(name).run(args, ctx())

    private fun startServer(): MockWebServer {
        val s = MockWebServer()
        s.start()
        server = s
        return s
    }

    private fun okClient(): OkHttpClient =
        OkHttpClient.Builder().readTimeout(5, TimeUnit.SECONDS).build()

    private suspend fun runFetch(
        url: String,
        tool: ToolDef,
        maxChars: Int? = null,
        context: ToolContext = ctx(),
    ): ToolResult {
        val args = if (maxChars == null) {
            argsOf("url" to url)
        } else {
            argsOf("url" to url, "max_chars" to maxChars)
        }
        return tool.run(args, context)
    }

    // ---- web_eval gating (tools_test.dart 301-346) --------------------------

    @Test
    fun inertScriptsRunWithoutAskingEvenInManual() = runBlocking {
        platform.webEvalResult = mapOf("ok" to true, "value" to "42")
        for (script in listOf(
            "String(6 * 7)",
            "document.querySelectorAll('a').length",
            "JSON.stringify([...document.querySelectorAll('h1')].map(e => e.innerText))",
            "document.querySelector('input').value == ''",
        )) {
            val r = run("web_eval", argsOf("script" to script))
            assertFalse(script, r.isError)
            assertEquals(script, "42", r.content)
        }
        assertTrue(confirms.isEmpty())
        assertEquals(4, platform.calls.count { it.method == "webEval" })
    }

    @Test
    fun identityNetworkMutatingScriptsAskFirst() = runBlocking {
        platform.webEvalResult = mapOf("ok" to true, "value" to "42")
        val scripts = listOf(
            "document.cookie",
            "localStorage.getItem('token')",
            "fetch('/api/me')",
            "document.querySelector('button').click()",
            "document.querySelector('input').value = 'x'",
            "location.href = 'https://example.com'",
        )
        for (script in scripts) {
            confirms.clear()
            confirmAnswer = false
            val refused = run("web_eval", argsOf("script" to script))
            assertTrue(script, refused.content.contains("Cancelled by the user."))
            assertEquals(script, 1, confirms.size)
            assertEquals("Run JavaScript in the browser?", confirms.single().first)
            confirmAnswer = true
            val allowed = run("web_eval", argsOf("script" to script))
            assertEquals(script, "42", allowed.content)
        }
        assertEquals(6, platform.calls.count { it.method == "webEval" })
    }

    // ---- web_* tools --------------------------------------------------------

    @Test
    fun webOpenReportsResultUrlOrFallsBackToTheArgument() = runBlocking {
        platform.webOpenResult = mapOf("ok" to true, "url" to "https://example.com/")
        val opened = run("web_open", argsOf("url" to "example.com"))
        assertEquals("Opened https://example.com/", opened.content)
        assertEquals("webOpen", platform.calls.last().method)
        assertEquals("example.com", platform.calls.last().args["url"])

        platform.webOpenResult = mapOf("ok" to true)
        val fallback = run("web_open", argsOf("url" to "https://example.com/x"))
        assertEquals("Opened https://example.com/x", fallback.content)

        platform.webOpenError = IllegalStateException("WebView unavailable")
        val failed = run("web_open", argsOf("url" to "https://example.com/x"))
        assertTrue(failed.isError)
        assertEquals("WebView unavailable", failed.content)
    }

    @Test
    fun webSnapshotFormatsUrlTitleElementsAndTextExactly() = runBlocking {
        val items =
            "[{\"i\":0,\"tag\":\"a\",\"type\":\"\",\"text\":\"Docs\",\"href\":\"https://example.com/docs\"}," +
                "{\"i\":1,\"tag\":\"input\",\"type\":\"text\",\"text\":\"\",\"href\":\"\"}]"
        platform.webSnapshotResult = mapOf(
            "ok" to true,
            "url" to "https://example.com/x",
            "title" to "Example",
            "items" to items,
            "text" to "Hello world",
        )
        val result = run("web_snapshot", JsonObject(emptyMap()))
        assertFalse(result.isError)
        assertEquals(
            "url: https://example.com/x\n" +
                "title: Example\n" +
                "\n" +
                "elements:\n" +
                "  [0] a \"Docs\" -> https://example.com/docs\n" +
                "  [1] input[text] \"(no label)\"\n" +
                "\n" +
                "text:\n" +
                "Hello world\n",
            result.content,
        )
    }

    @Test
    fun webSnapshotHandlesEmptyItemsInvalidItemsAndErrors() = runBlocking {
        platform.webSnapshotResult = mapOf(
            "ok" to true,
            "url" to "u",
            "title" to "t",
            "items" to "[]",
            "text" to "abc",
        )
        assertEquals(
            "url: u\ntitle: t\n\n(no interactive elements)\n\ntext:\nabc\n",
            run("web_snapshot", JsonObject(emptyMap())).content,
        )

        platform.webSnapshotResult = mapOf(
            "ok" to true,
            "url" to "u",
            "title" to "t",
            "items" to "not json",
            "text" to "abc",
        )
        assertEquals(
            "url: u\ntitle: t\n\n\ntext:\nabc\n",
            run("web_snapshot", JsonObject(emptyMap())).content,
        )

        platform.webSnapshotResult = mapOf("ok" to false)
        val noPage = run("web_snapshot", JsonObject(emptyMap()))
        assertTrue(noPage.isError)
        assertEquals("No page open.", noPage.content)

        platform.webSnapshotResult = mapOf("ok" to false, "error" to "Page did not respond")
        assertEquals("Page did not respond", run("web_snapshot", JsonObject(emptyMap())).content)

        platform.webSnapshotError = IllegalStateException("boom")
        val thrown = run("web_snapshot", JsonObject(emptyMap()))
        assertTrue(thrown.isError)
        assertEquals("boom", thrown.content)
    }

    @Test
    fun webSnapshotClampsMaxChars() = runBlocking {
        val longText = "x".repeat(600)
        platform.webSnapshotResult = mapOf(
            "ok" to true,
            "url" to "u",
            "title" to "t",
            "text" to longText,
        )
        // min bound: 10 clamps to 500
        val clamped = run("web_snapshot", argsOf("max_chars" to 10))
        assertTrue(clamped.content.contains("x".repeat(500)))
        assertFalse(clamped.content.contains("x".repeat(501)))
        assertTrue(clamped.content.contains("[truncated, 600 chars total]"))
        // max bound: 999999 clamps to 12000 -> full 600 chars kept, no marker
        val full = run("web_snapshot", argsOf("max_chars" to 999999))
        assertTrue(full.content.contains(longText))
        assertFalse(full.content.contains("[truncated"))
        // default 4000: full text
        val defaultRun = run("web_snapshot", JsonObject(emptyMap()))
        assertTrue(defaultRun.content.contains(longText))
    }

    @Test
    fun webClickTextRunsTheDartScriptAndHandlesMissAndErrors() = runBlocking {
        platform.webEvalResult = mapOf("ok" to true, "value" to "clicked:2")
        val clicked = run("web_click_text", argsOf("text" to "Sign In"))
        assertFalse(clicked.isError)
        assertEquals(
            "Clicked \"Sign In\". Read the page again to see what changed.",
            clicked.content,
        )
        val script = platform.calls.last { it.method == "webEval" }.args["script"] as String
        assertEquals(
            "(function(){var els=Array.prototype.slice.call(document.querySelectorAll(" +
                "'a,button,[role=button],input,summary'));" +
                "for(var i=0;i<els.length;i++){var e=els[i];" +
                "var l=(e.innerText||e.value||e.getAttribute(\"aria-label\")||\"\").toLowerCase();" +
                "if(l.indexOf(\"sign in\")>=0){e.scrollIntoView({block:\"center\"});" +
                "e.click();return \"clicked:\"+i;}}return \"miss\";})()",
            script,
        )

        platform.webEvalResult = mapOf("ok" to true, "value" to "miss")
        val miss = run("web_click_text", argsOf("text" to "Nope"))
        assertTrue(miss.isError)
        assertEquals("Nothing on the page says \"Nope\".", miss.content)

        platform.webEvalResult = mapOf("ok" to false)
        assertEquals(
            "The page could not be read.",
            run("web_click_text", argsOf("text" to "Nope")).content,
        )
        platform.webEvalResult = mapOf("ok" to false, "error" to "no page")
        assertEquals(
            "no page",
            run("web_click_text", argsOf("text" to "Nope")).content,
        )
    }

    @Test
    fun webClickForwardsIndexAndUsesDartErrorCopies() = runBlocking {
        val clicked = run("web_click", argsOf("index" to 3))
        assertFalse(clicked.isError)
        assertEquals("Clicked 3", clicked.content)
        val call = platform.calls.last { it.method == "webClick" }
        assertEquals(3, call.args["index"])

        platform.webClickResult = mapOf("ok" to false)
        val failed = run("web_click", argsOf("index" to 3))
        assertTrue(failed.isError)
        assertEquals("Click failed.", failed.content)

        platform.webClickResult = mapOf("ok" to false, "error" to "stale element")
        assertEquals("stale element", run("web_click", argsOf("index" to 3)).content)

        platform.webClickError = IllegalStateException("gone")
        assertEquals("gone", run("web_click", argsOf("index" to 3)).content)
    }

    @Test
    fun webTypeForwardsSubmitAndUsesDartErrorCopies() = runBlocking {
        val typed = run("web_type", argsOf("index" to 0, "text" to "hello"))
        assertFalse(typed.isError)
        assertEquals("Typed into 0", typed.content)
        val call = platform.calls.last { it.method == "webType" }
        assertEquals(0, call.args["index"])
        assertEquals("hello", call.args["text"])
        assertEquals(false, call.args["submit"])

        run("web_type", argsOf("index" to 1, "text" to "hi", "submit" to true))
        assertEquals(true, platform.calls.last { it.method == "webType" }.args["submit"])

        platform.webTypeResult = mapOf("ok" to false)
        val failed = run("web_type", argsOf("index" to 1, "text" to "hi"))
        assertTrue(failed.isError)
        assertEquals("Typing failed.", failed.content)

        platform.webTypeResult = mapOf("ok" to false, "error" to "field gone")
        assertEquals(
            "field gone",
            run("web_type", argsOf("index" to 1, "text" to "hi")).content,
        )
    }

    @Test
    fun webEvalCapsValueAndUsesScriptFailedCopy() = runBlocking {
        platform.webEvalResult = mapOf("ok" to true, "value" to "9".repeat(9000))
        val capped = run("web_eval", argsOf("script" to "String(1)"))
        assertFalse(capped.isError)
        assertTrue(capped.content.startsWith("9".repeat(8000)))
        assertTrue(capped.content.endsWith("[truncated, 9000 chars total]"))

        platform.webEvalResult = mapOf("ok" to false)
        val failed = run("web_eval", argsOf("script" to "String(1)"))
        assertTrue(failed.isError)
        assertEquals("Script failed.", failed.content)

        platform.webEvalResult = mapOf("ok" to false, "error" to "ERR: boom")
        assertEquals("ERR: boom", run("web_eval", argsOf("script" to "String(1)")).content)

        platform.webEvalError = IllegalStateException("no webview")
        assertEquals("no webview", run("web_eval", argsOf("script" to "String(1)")).content)
    }

    @Test
    fun webEvalLongScriptAskPreviewIsTruncatedAt200() = runBlocking {
        platform.webEvalResult = mapOf("ok" to true, "value" to "ok")
        confirmAnswer = false
        val long = "document.cookie + '" + "x".repeat(400) + "'"
        val refused = run("web_eval", argsOf("script" to long))
        assertTrue(refused.content.contains("Cancelled by the user."))
        val body = confirms.single().second
        assertEquals(201, body.length)
        assertTrue(body.endsWith("…"))
    }

    @Test
    fun webCloseReportsClosedAndSurfacesErrors() = runBlocking {
        val closed = run("web_close", JsonObject(emptyMap()))
        assertEquals("Closed", closed.content)
        assertEquals("webClose", platform.calls.last().method)
        platform.webCloseError = IllegalStateException("close failed")
        val failed = run("web_close", JsonObject(emptyMap()))
        assertTrue(failed.isError)
        assertEquals("close failed", failed.content)
    }

    // ---- open_url -----------------------------------------------------------

    @Test
    fun openUrlValidatesSchemeAndForwardsPartial() = runBlocking {
        for (bad in listOf("ftp://example.com/x", "example.com/x", "", "javascript:alert(1)")) {
            val refused = run("open_url", argsOf("url" to bad))
            assertTrue(bad, refused.isError)
            assertEquals(bad, "Only http(s) URLs can be opened.", refused.content)
        }
        assertTrue(platform.calls.none { it.method == "openUrl" })

        val opened = run("open_url", argsOf("url" to "  https://example.com/a  "))
        assertFalse(opened.isError)
        assertEquals("Opened https://example.com/a in the browser.", opened.content)
        val call = platform.calls.last { it.method == "openUrl" }
        assertEquals("https://example.com/a", call.args["url"])
        assertEquals(true, call.args["partial"])

        run("open_url", argsOf("url" to "http://example.com/b", "partial" to false))
        assertEquals(false, platform.calls.last { it.method == "openUrl" }.args["partial"])
    }

    @Test
    fun openUrlNoActivityErrorMatchesTheGatewayCopy() = runBlocking {
        platform.openUrlError = IllegalStateException(ActivityGateway.noActivityMessage("openUrl"))
        val failed = run("open_url", argsOf("url" to "https://example.com"))
        assertTrue(failed.isError)
        assertEquals(
            "No active activity for openUrl. Open Mobile Agent and try again.",
            failed.content,
        )
    }

    // ---- fetch_url (MockWebServer) -----------------------------------------

    @Test
    fun fetchRejectsBadUrlsBeforeAnyAskOrRequest() = runBlocking {
        val tool = fetchUrlTool(client = okClient(), hostIsPrivate = { false })
        for (bad in listOf("ftp://example.com/x", "example.com/x", "", "not a url")) {
            val refused = runFetch(bad, tool)
            assertTrue(bad, refused.isError)
            assertEquals(bad, "Only http(s) URLs are supported.", refused.content)
        }
        assertTrue(confirms.isEmpty())
    }

    @Test
    fun fetchRefusesPrivateHostsBeforeAsking() = runBlocking {
        val tool = fetchUrlTool(client = okClient(), hostIsPrivate = { isPrivateHost(it) })
        val refused = runFetch("http://127.0.0.1:8080/x", tool)
        assertTrue(refused.isError)
        assertEquals(
            "Refusing to fetch a loopback or private-network address. " +
                "Open it in the phone browser and read the screen instead.",
            refused.content,
        )
        assertTrue(confirms.isEmpty())
    }

    @Test
    fun privateHostParsingMatchesDart() {
        for (host in listOf(
            "localhost", "foo.local", "::1", "0x7f000001", "127.1", "2130706433",
            "127.0.0.1", "10.0.0.5", "172.16.0.1", "172.31.255.255", "192.168.1.1",
            "169.254.1.1",
        )) {
            assertTrue(host, isPrivateHost(host))
        }
        for (host in listOf("8.8.8.8", "172.32.0.1", "172.15.0.1", "example.com", "1.2.3.4")) {
            assertFalse(host, isPrivateHost(host))
        }
    }

    @Test
    fun fetchAsksWithHostAndPathThenReturnsHtmlTextAndTitle() = runBlocking {
        val s = startServer()
        val html = "<html><head><title>Hello  \n World</title></head>" +
            "<body><h1>Heading</h1><p>Body &amp; more</p></body></html>"
        s.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/html; charset=utf-8")
                .setBody(html),
        )
        val url = s.url("/docs/page?token=secret").toString()
        val tool = fetchUrlTool(client = okClient(), hostIsPrivate = { false })
        val result = runFetch(url, tool)
        assertFalse(result.isError)
        assertEquals("Fetch web page?", confirms.single().first)
        val host = java.net.URI(url).host
        assertEquals("$host/docs/page", confirms.single().second)
        assertFalse(confirms.single().second.contains("token"))
        val expectedUrl = s.url("/docs/page?token=secret").toString()
        val expectedHeader = "title: Hello World\nurl: $expectedUrl\ntype: text/html"
        assertEquals("$expectedHeader\n\n${htmlToText(html)}", result.content)
        assertTrue(result.content.contains("Body & more"))
        val request = s.takeRequest()
        assertEquals("MobileAgent/1.0 (+android)", request.getHeader("user-agent"))
        assertEquals(
            "text/html,application/json,text/plain;q=0.9,*/*;q=0.5",
            request.getHeader("accept"),
        )
    }

    @Test
    fun fetchJsonBodyIsReturnedRawWithTypeDetection() = runBlocking {
        val s = startServer()
        val json = "{\"title\":\"<b>raw</b>\",\"n\":1}"
        s.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(json),
        )
        val tool = fetchUrlTool(client = okClient(), hostIsPrivate = { false })
        val result = runFetch(s.url("/api").toString(), tool)
        assertFalse(result.isError)
        assertEquals(
            "url: ${s.url("/api").toString()}\ntype: application/json\n\n$json",
            result.content,
        )
    }

    @Test
    fun fetchMissingContentTypeAndInvalidUtf8UseDartFallbacks() = runBlocking {
        val s = startServer()
        val bytes = byteArrayOf(0x48, 0x69, 0x20, 0xFF.toByte(), 0x20, 0x3C, 0x62, 0x3E, 0x78, 0x3C, 0x2F, 0x62, 0x3E)
        s.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(okio.Buffer().write(bytes)),
        )
        val tool = fetchUrlTool(client = okClient(), hostIsPrivate = { false })
        val result = runFetch(s.url("/bin").toString(), tool)
        assertFalse(result.isError)
        assertTrue(result.content.contains("type: unknown"))
        assertTrue(result.content.contains("Hi \uFFFD x"))
    }

    @Test
    fun fetchCancelledAskNeverHitsTheServer() = runBlocking {
        val s = startServer()
        s.enqueue(MockResponse().setResponseCode(200).setBody("should not be fetched"))
        confirmAnswer = false
        val tool = fetchUrlTool(client = okClient(), hostIsPrivate = { false })
        val result = runFetch(s.url("/x").toString(), tool)
        assertFalse(result.isError)
        assertEquals("Cancelled by the user.", result.content)
        assertEquals(0, s.requestCount)
    }

    @Test
    fun fetchFollowsRelativeRedirectsAndReportsTheFinalUrl() = runBlocking {
        val s = startServer()
        s.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/start" -> MockResponse()
                        .setResponseCode(302)
                        .setHeader("Location", "/final")
                    "/final" -> MockResponse()
                        .setResponseCode(200)
                        .setHeader("Content-Type", "text/html")
                        .setBody("<html><head><title>Done</title></head><body>Arrived</body></html>")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        val tool = fetchUrlTool(client = okClient(), hostIsPrivate = { false })
        val result = runFetch(s.url("/start").toString(), tool)
        assertFalse(result.isError)
        assertTrue(result.content.startsWith("title: Done\nurl: ${s.url("/final")}\ntype: text/html\n\n"))
        assertTrue(result.content.contains("Arrived"))
        assertEquals(2, s.requestCount)
    }

    @Test
    fun fetchRedirectErrorsUseDartCopies() = runBlocking {
        val s = startServer()
        s.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/noloc" -> MockResponse().setResponseCode(302)
                    "/ftp" -> MockResponse()
                        .setResponseCode(302)
                        .setHeader("Location", "ftp://example.com/x")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        val tool = fetchUrlTool(client = okClient(), hostIsPrivate = { false })
        val noLocUrl = s.url("/noloc").toString()
        val noLoc = runFetch(noLocUrl, tool)
        assertTrue(noLoc.isError)
        assertEquals("HTTP 302 (redirect without location) for $noLocUrl", noLoc.content)

        val ftpUrl = s.url("/ftp").toString()
        val ftp = runFetch(ftpUrl, tool)
        assertTrue(ftp.isError)
        assertEquals("Refusing redirect to a ftp URL.", ftp.content)
    }

    @Test
    fun fetchStopsAfterFiveRedirects() = runBlocking {
        val s = startServer()
        var hops = 0
        s.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                hops++
                return MockResponse()
                    .setResponseCode(302)
                    .setHeader("Location", "/hop$hops")
            }
        }
        val raw = s.url("/hop0").toString()
        val tool = fetchUrlTool(client = okClient(), hostIsPrivate = { false })
        val result = runFetch(raw, tool)
        assertTrue(result.isError)
        assertEquals("Too many redirects for $raw", result.content)
        // initial request + 5 allowed redirects, then the 6th redirect is refused
        assertEquals(6, s.requestCount)
    }

    @Test
    fun fetchRevalidatesPrivateHostsOnEveryRedirectHop() = runBlocking {
        val s = startServer()
        s.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/start" -> MockResponse()
                        .setResponseCode(302)
                        .setHeader("Location", "/private-next")
                    else -> MockResponse().setResponseCode(200).setBody("secret")
                }
            }
        }
        var checks = 0
        val tool = fetchUrlTool(
            client = okClient(),
            hostIsPrivate = {
                checks++
                // initial check + first hop allowed; the post-redirect hop is refused
                checks >= 3
            },
        )
        val result = runFetch(s.url("/start").toString(), tool)
        assertTrue(result.isError)
        assertEquals(
            "Refusing to fetch a loopback or private-network address. " +
                "Open it in the phone browser and read the screen instead.",
            result.content,
        )
        assertEquals(1, s.requestCount)
    }

    @Test
    fun fetchNon2xxReturnsDartCopyAndNeverReadsBodyAsText() = runBlocking {
        val s = startServer()
        s.enqueue(MockResponse().setResponseCode(404).setBody("missing"))
        val raw = s.url("/gone").toString()
        val tool = fetchUrlTool(client = okClient(), hostIsPrivate = { false })
        val result = runFetch(raw, tool)
        assertTrue(result.isError)
        assertEquals("HTTP 404 for $raw", result.content)
    }

    @Test
    fun fetchClampsMaxCharsAndCapsTheResponseBodyAt2Mb() = runBlocking {
        val s = startServer()
        val big = "y".repeat(3_000_000)
        s.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/plain")
                .setBody(big),
        )
        val tool = fetchUrlTool(client = okClient(), hostIsPrivate = { false })
        val result = runFetch(s.url("/big").toString(), tool, maxChars = 900)
        assertFalse(result.isError)
        val match = Regex("\\[truncated, (\\d+) chars total\\]").find(result.content)
        assertTrue("missing truncation marker", match != null)
        val total = match!!.groupValues[1].toLong()
        assertTrue("total=$total", total >= 2_097_152L)
        assertTrue("total=$total", total < 3_000_000L)
        // max_chars 900 kept 900 body chars before the marker + newline
        val bodyPart = result.content.substringAfter("\n\n")
        assertTrue(bodyPart.startsWith("y".repeat(900)))
    }

    @Test
    fun fetchMaxCharsMinimumIs500() = runBlocking {
        val s = startServer()
        s.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/plain")
                .setBody("z".repeat(600)),
        )
        val tool = fetchUrlTool(client = okClient(), hostIsPrivate = { false })
        val result = runFetch(s.url("/text").toString(), tool, maxChars = 10)
        assertFalse(result.isError)
        val bodyPart = result.content.substringAfter("\n\n")
        assertTrue(bodyPart.startsWith("z".repeat(500)))
        assertFalse(bodyPart.startsWith("z".repeat(501)))
        assertTrue(bodyPart.contains("[truncated, 600 chars total]"))
    }

    @Test
    fun fetchNetworkErrorAndTimeoutCopies() = runBlocking {
        val s = startServer()
        s.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START))
        val tool = fetchUrlTool(client = okClient(), hostIsPrivate = { false })
        val failed = runFetch(s.url("/drop").toString(), tool)
        assertTrue(failed.isError)
        assertTrue(failed.content, failed.content.startsWith("Network error:"))
        s.shutdown()
        server = null

        val slow = startServer()
        slow.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeadersDelay(2, TimeUnit.SECONDS)
                .setBody("late"),
        )
        val shortClient = OkHttpClient.Builder().readTimeout(100, TimeUnit.MILLISECONDS).build()
        val timed = fetchUrlTool(client = shortClient, hostIsPrivate = { false })
        val timeout = runFetch(slow.url("/slow").toString(), timed)
        assertTrue(timeout.isError)
        assertEquals("The site did not answer in time.", timeout.content)
    }
}
