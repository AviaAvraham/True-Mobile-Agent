// Kotlin - mcp/McpOAuthTest.kt - Phase 5d port of test/mcp_oauth_test.dart
// (7 tests) plus resume/timeout/pending-redirect/transport coverage.
package com.mobileagent.mcp

import com.mobileagent.support.Fixtures
import com.mobileagent.tools.McpException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Base64
import java.util.Random

private class TestRedirectSource : McpRedirectSource {
    private val flow = MutableSharedFlow<String>(extraBufferCapacity = 16)
    var pending: String? = null

    fun deliver(uri: String) {
        flow.tryEmit(uri)
    }

    override suspend fun takePending(): String? {
        val value = pending
        pending = null
        return value
    }

    override val events: Flow<String>
        get() = flow
}

private class PendingRedirectSource(private val uri: String) : McpRedirectSource {
    override suspend fun takePending(): String = uri
}

/** Deterministic byte source: first nextBytes (32-byte PKCE verifier) is all
 * zeros, second (16-byte OAuth state) is 0..15. */
private class ScriptedRandom : Random() {
    private var calls = 0

    override fun nextBytes(bytes: ByteArray) {
        calls++
        if (calls == 1) {
            bytes.fill(0)
        } else {
            for (i in bytes.indices) bytes[i] = i.toByte()
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class McpOAuthTest {

    private fun queryOf(url: String): Map<String, String> {
        val raw = java.net.URI(url).rawQuery ?: return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (part in raw.split('&')) {
            if (part.isEmpty()) continue
            val eq = part.indexOf('=')
            val key = if (eq >= 0) part.substring(0, eq) else part
            val value = if (eq >= 0) part.substring(eq + 1) else ""
            out[URLDecoder.decode(key, "UTF-8")] = URLDecoder.decode(value, "UTF-8")
        }
        return out
    }

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    // ---- pkce (2) ----------------------------------------------------------

    @Test
    fun rfc7636TestVector() {
        val vector = Fixtures.obj("oauth/pkce_vector.json")
        val verifier = vector["verifier"]!!.jsonPrimitive.content
        val challenge = vector["challenge"]!!.jsonPrimitive.content
        assertEquals(challenge, McpOAuth.challengeFor(verifier))
    }

    @Test
    fun pairVerifiesAndUsesAllowedCharset() {
        val (verifier, challenge) = McpOAuth.pkcePair()
        assertEquals(43, verifier.length)
        assertEquals(McpOAuth.challengeFor(verifier), challenge)
        assertFalse(verifier.contains('='))
        assertFalse(challenge.contains('+'))
    }

    // ---- token endpoint (1 + extras) ---------------------------------------

    @Test
    fun refreshParsesTokensAndSurfacesGoogleErrors() = runBlocking {
        var seenForm: Map<String, String>? = null
        val oauth = McpOAuth(
            tokenPost = McpTokenPost { _, form ->
                seenForm = form
                Pair(200, Fixtures.text("oauth/token_refresh_response.json"))
            },
            clock = { 1_000L },
        )
        val tokens = oauth.refresh("cid", "rt-1", clientSecret = "shh")
        assertEquals("ya29.new", tokens.accessToken)
        assertEquals("rt-2", tokens.refreshToken)
        assertEquals(listOf("https://www.googleapis.com/auth/calendar"), tokens.scopes)
        assertEquals(1_000L + 3599L * 1000L, tokens.expiryMs)
        assertEquals(
            mapOf(
                "client_id" to "cid",
                "client_secret" to "shh",
                "refresh_token" to "rt-1",
                "grant_type" to "refresh_token",
            ),
            seenForm,
        )

        val failing = McpOAuth(
            tokenPost = McpTokenPost { _, _ ->
                Pair(400, Fixtures.text("oauth/token_error.json"))
            },
        )
        val error = runCatching { failing.refresh("cid", "rt-dead") }.exceptionOrNull()
        assertTrue(error is McpException)
        assertTrue(error!!.message!!.contains("expired or revoked"))
    }

    @Test
    fun refreshOmitsEmptySecretAndMapsMalformedReplies() = runBlocking {
        var form: Map<String, String>? = null
        val oauth = McpOAuth(
            tokenPost = McpTokenPost { _, f ->
                form = f
                Pair(
                    200,
                    Fixtures.text("oauth/token_refresh_response.json")
                        .replace("\"refresh_token\": \"rt-2\",", ""),
                )
            },
            clock = { 500L },
        )
        val tokens = oauth.refresh("cid", "rt-1")
        assertFalse(form!!.containsKey("client_secret"))
        assertEquals("", tokens.refreshToken)

        val httpError = McpOAuth(tokenPost = McpTokenPost { _, _ -> Pair(500, "not json") })
        val e1 = runCatching { httpError.refresh("cid", "rt") }.exceptionOrNull()
        assertTrue(e1 is McpException)
        assertEquals("Token request failed: HTTP 500", e1!!.message)

        val noToken = McpOAuth(tokenPost = McpTokenPost { _, _ -> Pair(200, "{}") })
        val e2 = runCatching { noToken.refresh("cid", "rt") }.exceptionOrNull()
        assertTrue(e2 is McpException)
        assertEquals("Token response had no access token.", e2!!.message)

        val bareError = McpOAuth(
            tokenPost = McpTokenPost { _, _ -> Pair(400, "{\"error\":\"invalid_grant\"}") },
        )
        val e3 = runCatching { bareError.refresh("cid", "rt") }.exceptionOrNull()
        assertTrue(e3 is McpException)
        assertEquals("Token request failed: invalid_grant", e3!!.message)
    }

    @Test
    fun tokenRequestUsesOkHttpFormEncoding() = runBlocking {
        val server = okhttp3.mockwebserver.MockWebServer()
        server.start()
        try {
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(Fixtures.text("oauth/token_refresh_response.json")),
            )
            val oauth = McpOAuth(
                httpClient = OkHttpClient(),
                clock = { 5_000L },
                tokenEndpoint = server.url("/token").toString(),
            )
            val tokens = oauth.refresh("cid", "rt-1", clientSecret = "shh")
            assertEquals("ya29.new", tokens.accessToken)
            assertEquals(5_000L + 3599L * 1000L, tokens.expiryMs)
            val recorded = server.takeRequest()
            assertEquals("POST", recorded.method)
            assertEquals("/token", recorded.path)
            assertTrue(
                recorded.getHeader("Content-Type")!!
                    .startsWith("application/x-www-form-urlencoded"),
            )
            val body = recorded.body.readUtf8()
            assertEquals(
                "client_id=cid&client_secret=shh&refresh_token=rt-1&grant_type=refresh_token",
                body,
            )
        } finally {
            server.shutdown()
        }
    }

    // ---- sign-in loopback flow (4) -----------------------------------------

    @Test
    fun browserRedirectLandsCodeExchangesWithMatchingVerifier() = runBlocking {
        lateinit var authQuery: Map<String, String>
        var tokenForm: Map<String, String> = emptyMap()
        val oauth = McpOAuth(
            tokenPost = McpTokenPost { _, form ->
                tokenForm = form
                Pair(
                    200,
                    "{\"access_token\":\"ya29.x\",\"refresh_token\":\"rt-x\",\"expires_in\":3600}",
                )
            },
        )
        val http = OkHttpClient()
        try {
            val tokens = oauth.signIn(
                clientId = "cid.apps.googleusercontent.com",
                clientSecret = "shh",
                scopes = listOf("https://www.googleapis.com/auth/calendar"),
                open = { authUrl ->
                    authQuery = queryOf(authUrl)
                    val redirect = authQuery["redirect_uri"]!!
                    val uri = "$redirect?code=${encode("4/test-code")}&state=${encode(authQuery["state"]!!)}"
                    http.newCall(Request.Builder().url(uri).build()).execute().use { response ->
                        response.body?.string()
                    }
                },
                timeoutMs = 10_000L,
            )
            assertEquals("ya29.x", tokens.accessToken)
            assertEquals("rt-x", tokens.refreshToken)
            assertEquals("code", authQuery["response_type"])
            assertEquals("S256", authQuery["code_challenge_method"])
            assertEquals("offline", authQuery["access_type"])
            assertEquals("consent", authQuery["prompt"])
            // The exchanged verifier must hash to the advertised challenge.
            assertEquals(
                authQuery["code_challenge"],
                McpOAuth.challengeFor(tokenForm["code_verifier"]!!),
            )
            assertEquals("authorization_code", tokenForm["grant_type"])
            assertEquals("shh", tokenForm["client_secret"])
            assertEquals("4/test-code", tokenForm["code"])
            assertEquals(authQuery["redirect_uri"], tokenForm["redirect_uri"])
        } finally {
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
        }
    }

    @Test
    fun androidRedirectLandsViaDeepLinkNoSecretSent() = runBlocking {
        assertEquals(
            "com.googleusercontent.apps.123-abc:/oauth2redirect",
            McpOAuth.androidRedirectUriFor("123-abc.apps.googleusercontent.com"),
        )
        var tokenForm: Map<String, String> = emptyMap()
        val redirects = TestRedirectSource()
        val oauth = McpOAuth(
            tokenPost = McpTokenPost { _, form ->
                tokenForm = form
                Pair(
                    200,
                    "{\"access_token\":\"ya29.android\",\"refresh_token\":\"rt-android\",\"expires_in\":3600}",
                )
            },
            redirects = redirects,
        )
        val tokens = oauth.signIn(
            clientId = "123-abc.apps.googleusercontent.com",
            scopes = listOf("https://www.googleapis.com/auth/calendar"),
            androidRedirect = true,
            open = { authUrl ->
                val q = queryOf(authUrl)
                val redirect = q["redirect_uri"]!!
                redirects.deliver(
                    "$redirect?code=${encode("4/android-code")}&state=${encode(q["state"]!!)}",
                )
            },
            timeoutMs = 10_000L,
        )
        assertEquals("ya29.android", tokens.accessToken)
        assertEquals("com.googleusercontent.apps.123-abc:/oauth2redirect", tokenForm["redirect_uri"])
        assertFalse(tokenForm.containsKey("client_secret"))
        assertEquals("4/android-code", tokenForm["code"])
    }

    @Test
    fun aGoogleErrorRedirectSurfacesWithoutExchanging() = runBlocking {
        var exchanged = false
        val oauth = McpOAuth(
            tokenPost = McpTokenPost { _, _ ->
                exchanged = true
                Pair(200, "{}")
            },
        )
        val http = OkHttpClient()
        try {
            val error = runCatching {
                oauth.signIn(
                    clientId = "cid",
                    scopes = listOf("scope"),
                    open = { authUrl ->
                        val q = queryOf(authUrl)
                        val uri = q["redirect_uri"] +
                            "?error=access_denied&state=${encode(q["state"]!!)}"
                        http.newCall(Request.Builder().url(uri).build()).execute().use { response ->
                            response.body?.string()
                        }
                    },
                    timeoutMs = 10_000L,
                )
            }.exceptionOrNull()
            assertTrue(error is McpException)
            assertTrue(error!!.message!!.contains("access_denied"))
        } finally {
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
        }
        assertFalse(exchanged)
    }

    @Test
    fun wrongStateIsRejectedWithoutExchanging() = runBlocking {
        var exchanged = false
        val oauth = McpOAuth(
            tokenPost = McpTokenPost { _, _ ->
                exchanged = true
                Pair(200, "{}")
            },
        )
        val http = OkHttpClient()
        try {
            val error = runCatching {
                oauth.signIn(
                    clientId = "cid",
                    scopes = listOf("scope"),
                    open = { authUrl ->
                        val q = queryOf(authUrl)
                        val uri = q["redirect_uri"] + "?code=x&state=forged"
                        http.newCall(Request.Builder().url(uri).build()).execute().use { response ->
                            response.body?.string()
                        }
                    },
                    timeoutMs = 10_000L,
                )
            }.exceptionOrNull()
            assertTrue(error is McpException)
            assertEquals("Google sign-in returned no code.", error!!.message)
        } finally {
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
        }
        assertFalse(exchanged)
    }

    @Test
    fun androidWrongStateRedirectIsIgnored() = runBlocking {
        var exchanged = false
        val redirects = TestRedirectSource()
        val oauth = McpOAuth(
            tokenPost = McpTokenPost { _, _ ->
                exchanged = true
                Pair(200, "{}")
            },
            redirects = redirects,
        )
        val error = runCatching {
            oauth.signIn(
                clientId = "123.apps.googleusercontent.com",
                scopes = listOf("scope"),
                androidRedirect = true,
                open = { authUrl ->
                    val q = queryOf(authUrl)
                    redirects.deliver("${q["redirect_uri"]}?code=x&state=forged")
                    redirects.deliver(q["redirect_uri"] + "?code=ok&state=${encode(q["state"]!!)}")
                },
                timeoutMs = 10_000L,
            )
        }
        // First (wrong state) event is skipped; the valid one exchanges.
        assertTrue(exchanged)
        assertTrue(error.exceptionOrNull() is McpException)
        assertTrue(error.exceptionOrNull()!!.message!!.contains("no access token"))
    }

    // ---- extras: resume watcher, timeout, cold redirect --------------------

    @Test
    fun resumeWithoutRedirectCancelsSignIn() = runTest {
        val resumes = MutableSharedFlow<Unit>(replay = 1)
        resumes.tryEmit(Unit)
        val oauth = McpOAuth(
            resumeEvents = resumes,
            redirects = TestRedirectSource(),
        )
        val error = runCatching {
            oauth.signIn(
                clientId = "123.apps.googleusercontent.com",
                scopes = listOf("scope"),
                androidRedirect = true,
                open = {},
                timeoutMs = 60_000L,
            )
        }.exceptionOrNull()
        assertTrue(error is McpException)
        assertEquals("Sign-in cancelled.", error!!.message)
    }

    @Test
    fun signInTimesOut() = runTest {
        val oauth = McpOAuth(redirects = TestRedirectSource())
        val error = runCatching {
            oauth.signIn(
                clientId = "123.apps.googleusercontent.com",
                scopes = listOf("scope"),
                androidRedirect = true,
                open = {},
                timeoutMs = 1_000L,
            )
        }.exceptionOrNull()
        assertTrue(error is McpException)
        assertEquals("Sign-in timed out. Try again.", error!!.message)
    }

    @Test
    fun coldPendingRedirectIsConsumed() = runBlocking {
        var tokenForm: Map<String, String> = emptyMap()
        val stateBytes = ByteArray(16) { it.toByte() }
        val expectedState = Base64.getUrlEncoder().withoutPadding().encodeToString(stateBytes)
        val oauth = McpOAuth(
            tokenPost = McpTokenPost { _, form ->
                tokenForm = form
                Pair(200, "{\"access_token\":\"ya29.cold\",\"expires_in\":3600}")
            },
            random = ScriptedRandom(),
            redirects = PendingRedirectSource(
                "com.googleusercontent.apps.123:/oauth2redirect?code=cold-code&state=" +
                    encode(expectedState),
            ),
        )
        var openedState: String? = null
        val tokens = oauth.signIn(
            clientId = "123.apps.googleusercontent.com",
            scopes = listOf("scope"),
            androidRedirect = true,
            open = { authUrl ->
                openedState = queryOf(authUrl)["state"]
            },
            timeoutMs = 10_000L,
        )
        assertEquals(expectedState, openedState)
        assertEquals("ya29.cold", tokens.accessToken)
        assertEquals("cold-code", tokenForm["code"])
        assertEquals("", tokens.refreshToken)
        assertNotNull(tokenForm["code_verifier"])
    }
}
