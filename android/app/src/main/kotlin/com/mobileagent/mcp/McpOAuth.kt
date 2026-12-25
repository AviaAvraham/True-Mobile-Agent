// Kotlin - mcp/McpOAuth.kt - Phase 5d port of lib/core/mcp_oauth.dart
//
// Installed-app flow with PKCE (S256): the browser (Custom Tab) does the
// consent screen; Desktop clients land on a loopback HTTP server, Android
// clients land via deep link (AppEvents.OAuthRedirect / takeOAuthRedirect).
// Desktop endpoints also require the client secret on exchange + refresh;
// Android clients are secretless. McpClient refreshes access tokens.
package com.mobileagent.mcp

import com.mobileagent.model.tolerantJson
import com.mobileagent.tools.McpException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Random
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

data class McpOAuthTokens(
    val accessToken: String,
    val refreshToken: String = "",
    val expiryMs: Long,
    /** Scopes Google actually granted (may be narrower than requested). */
    val scopes: List<String> = emptyList(),
)

/** POST to the token endpoint; returns (status, body). */
fun interface McpTokenPost {
    suspend fun post(url: String, form: Map<String, String>): Pair<Int, String>
}

/** Deep-link redirect source for Android-client OAuth (cold + warm starts). */
interface McpRedirectSource {
    /** Cold-start redirect captured before sign-in started; consumed once. */
    suspend fun takePending(): String? = null

    /** Live deep-link redirects (warm starts). */
    val events: Flow<String> get() = emptyFlow()
}

object NoMcpRedirects : McpRedirectSource

class McpOAuth(
    private val tokenPost: McpTokenPost? = null,
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val random: Random = SecureRandom(),
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val redirects: McpRedirectSource = NoMcpRedirects,
    /** Emits when the host app resumes (Activity onResume). */
    private val resumeEvents: Flow<Unit> = emptyFlow(),
    private val resumeDelayMs: Long = 700L,
    private val tokenEndpoint: String = TOKEN_ENDPOINT,
) {
    /** GitHub-style Dart `_httpPost`; form encoded, 30 s timeout. */
    private suspend fun httpPost(url: String, form: Map<String, String>): Pair<Int, String> =
        withContext(Dispatchers.IO) {
            val body = FormBody.Builder().apply {
                for ((key, value) in form) add(key, value)
            }.build()
            val request = Request.Builder().url(url).post(body).build()
            httpClient.newCall(request).execute().use { response ->
                response.code to (response.body?.string() ?: "")
            }
        }

    private suspend fun tokenRequest(form: Map<String, String>): McpOAuthTokens {
        val (status, body) = if (tokenPost != null) {
            tokenPost.post(tokenEndpoint, form)
        } else {
            httpPost(tokenEndpoint, form)
        }
        val decoded: JsonObject? = try {
            tolerantJson.parseToJsonElement(body) as? JsonObject
        } catch (_: Exception) {
            null
        }
        if (status != 200 || decoded == null) {
            val message = decoded?.let { obj ->
                val description = obj["error_description"]
                val error = obj["error"]
                when {
                    description != null && description !is JsonNull -> mcpFlexString(description)
                    error != null && error !is JsonNull -> mcpFlexString(error)
                    else -> null
                }
            }
            throw McpException("Token request failed: ${message ?: "HTTP $status"}")
        }
        val access = mcpFlexString(decoded["access_token"])
        if (access.isEmpty()) throw McpException("Token response had no access token.")
        val expiresIn = (decoded["expires_in"] as? JsonPrimitive)?.let { p ->
            if (p.isString) {
                p.content.trim().toLongOrNull() ?: p.content.trim().toDoubleOrNull()?.toLong()
            } else {
                p.content.toLongOrNull() ?: p.content.toDoubleOrNull()?.toLong()
            }
        } ?: 3600L
        val scope = mcpFlexString(decoded["scope"])
        return McpOAuthTokens(
            accessToken = access,
            refreshToken = mcpFlexString(decoded["refresh_token"]),
            expiryMs = clock() + expiresIn * 1000L,
            scopes = scope.split(' ').filter { it.isNotEmpty() },
        )
    }

    suspend fun refresh(
        clientId: String,
        refreshToken: String,
        clientSecret: String = "",
    ): McpOAuthTokens = tokenRequest(
        linkedMapOf<String, String>(
            "client_id" to clientId,
        ).apply {
            if (clientSecret.isNotEmpty()) put("client_secret", clientSecret)
            put("refresh_token", refreshToken)
            put("grant_type", "refresh_token")
        },
    )

    /**
     * Full browser sign-in. [open] receives the Google consent URL (in the
     * app: a Custom Tab). Desktop clients land on the loopback server;
     * Android clients land via deep link (see [McpRedirectSource]).
     */
    suspend fun signIn(
        clientId: String,
        clientSecret: String = "",
        scopes: List<String>,
        open: suspend (String) -> Unit,
        androidRedirect: Boolean = false,
        timeoutMs: Long = 5L * 60_000L,
    ): McpOAuthTokens {
        var server: ServerSocket? = null
        val jobs = mutableListOf<Job>()
        try {
            val redirectUri: String
            if (androidRedirect) {
                redirectUri = androidRedirectUriFor(clientId)
            } else {
                server = bindLoopback()
                redirectUri = "http://127.0.0.1:${server.localPort}/"
            }
            val (verifier, challenge) = pkcePair(random)
            val stateBytes = ByteArray(16)
            random.nextBytes(stateBytes)
            val state = b64url(stateBytes)
            val authUrl = buildAuthUrl(clientId, redirectUri, scopes, challenge, state)

            val code = AtomicReference<String?>(null)
            val error = AtomicReference<String?>(null)
            val cancelled = AtomicBoolean(false)
            val done = CompletableDeferred<Unit>()
            fun completeDone() {
                done.complete(Unit)
            }
            fun finish(q: Map<String, String>) {
                if (q.containsKey("error")) {
                    error.set(q["error"])
                } else {
                    code.set(q["code"])
                }
                completeDone()
            }

            try {
                coroutineScope {
                    try {
                        if (androidRedirect) {
                            jobs.add(
                                launch(start = CoroutineStart.UNDISPATCHED) {
                                    redirects.events.collect { uri ->
                                        val q = queryParameters(uri)
                                        if (q["state"] != state) return@collect
                                        finish(q)
                                    }
                                },
                            )
                            // Cold-start redirect captured before the collector attached.
                            val pending = redirects.takePending()
                            if (pending != null) {
                                val q = queryParameters(pending)
                                if (q["state"] == state) finish(q)
                            }
                        } else {
                            val srv = server!!
                            jobs.add(
                                launch(Dispatchers.IO) {
                                    while (isActive) {
                                        val socket = try {
                                            srv.accept()
                                        } catch (_: Exception) {
                                            break
                                        }
                                        try {
                                            handleLoopback(socket, state, ::finish, ::completeDone)
                                        } catch (e: CancellationException) {
                                            throw e
                                        } catch (_: Exception) {
                                            completeDone()
                                        }
                                    }
                                },
                            )
                        }

                        jobs.add(
                            launch(start = CoroutineStart.UNDISPATCHED) {
                                resumeEvents.collect {
                                    launch {
                                        delay(resumeDelayMs)
                                        if (!done.isCompleted && code.get() == null && error.get() == null) {
                                            cancelled.set(true)
                                            completeDone()
                                        }
                                    }
                                }
                            },
                        )

                        open(authUrl)

                        val completed = withTimeoutOrNull(timeoutMs) { done.await() }
                        if (completed == null) throw McpException("Sign-in timed out. Try again.")
                    } finally {
                        // Cancel watchers and unblock accept() BEFORE
                        // coroutineScope joins its children.
                        jobs.forEach { it.cancel() }
                        try {
                            server?.close()
                        } catch (_: Exception) {
                        }
                    }
                }
            } finally {
                try {
                    server?.close()
                } catch (_: Exception) {
                }
            }

            if (cancelled.get()) throw McpException("Sign-in cancelled.")
            val failure = error.get()
            if (failure != null) throw McpException("Google sign-in failed: $failure")
            val authCode = code.get()
                ?: throw McpException("Google sign-in returned no code.")
            return tokenRequest(
                linkedMapOf<String, String>(
                    "client_id" to clientId,
                ).apply {
                    if (clientSecret.isNotEmpty()) put("client_secret", clientSecret)
                    put("code", authCode)
                    put("code_verifier", verifier)
                    put("redirect_uri", redirectUri)
                    put("grant_type", "authorization_code")
                },
            )
        } finally {
            try {
                server?.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun bindLoopback(): ServerSocket {
        val address = InetAddress.getByName("127.0.0.1")
        return ServerSocket(0, 0, address)
    }

    private fun buildAuthUrl(
        clientId: String,
        redirectUri: String,
        scopes: List<String>,
        challenge: String,
        state: String,
    ): String {
        val params = linkedMapOf(
            "client_id" to clientId,
            "redirect_uri" to redirectUri,
            "response_type" to "code",
            "scope" to scopes.joinToString(" "),
            "access_type" to "offline",
            "prompt" to "consent",
            "code_challenge" to challenge,
            "code_challenge_method" to "S256",
            "state" to state,
        )
        val query = params.entries.joinToString("&") { (key, value) ->
            "${URLEncoder.encode(key, "UTF-8")}=${URLEncoder.encode(value, "UTF-8")}"
        }
        return "$AUTH_ENDPOINT?$query"
    }

    private fun handleLoopback(
        socket: Socket,
        state: String,
        finish: (Map<String, String>) -> Unit,
        completeDone: () -> Unit,
    ) {
        try {
            socket.soTimeout = 5000
            val reader = socket.getInputStream().bufferedReader(Charsets.UTF_8)
            val requestLine = reader.readLine() ?: ""
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
            }
            val target = requestLine.split(' ').getOrNull(1) ?: "/"
            val q = queryParameters(target)
            val okState = q["state"] == state
            val body = if (okState) {
                "Signed in. Return to Mobile Agent — you can close this tab."
            } else {
                "Bad state. Return to Mobile Agent."
            }
            val bytes = body.toByteArray(Charsets.UTF_8)
            val status = if (okState) "HTTP/1.1 200 OK" else "HTTP/1.1 400 Bad Request"
            val head = "$status\r\n" +
                "Content-Type: text/html; charset=utf-8\r\n" +
                "Content-Length: ${bytes.size}\r\n" +
                "Connection: close\r\n\r\n"
            val out = socket.getOutputStream()
            out.write(head.toByteArray(Charsets.US_ASCII))
            out.write(bytes)
            out.flush()
            if (okState) finish(q) else completeDone()
        } finally {
            try {
                socket.close()
            } catch (_: Exception) {
            }
            completeDone()
        }
    }

    companion object {
        const val AUTH_ENDPOINT = "https://accounts.google.com/o/oauth2/v2/auth"
        const val TOKEN_ENDPOINT = "https://oauth2.googleapis.com/token"

        private fun b64url(bytes: ByteArray): String =
            Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

        fun challengeFor(verifier: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(verifier.toByteArray(Charsets.UTF_8))
            return b64url(digest)
        }

        fun pkcePair(random: Random = SecureRandom()): Pair<String, String> {
            val bytes = ByteArray(32)
            random.nextBytes(bytes)
            val verifier = b64url(bytes)
            return verifier to challengeFor(verifier)
        }

        /**
         * Redirect URI Google expects for an Android-type client: the client
         * ID with its domain suffix swapped for the googleusercontent scheme.
         */
        fun androidRedirectUriFor(clientId: String): String {
            val suffix = ".apps.googleusercontent.com"
            val bare = if (clientId.endsWith(suffix)) {
                clientId.substring(0, clientId.length - suffix.length)
            } else {
                clientId
            }
            return "com.googleusercontent.apps.$bare:/oauth2redirect"
        }

        private fun queryParameters(uri: String): Map<String, String> {
            val start = uri.indexOf('?')
            if (start < 0) return emptyMap()
            var query = uri.substring(start + 1)
            val hash = query.indexOf('#')
            if (hash >= 0) query = query.substring(0, hash)
            val out = LinkedHashMap<String, String>()
            for (part in query.split('&')) {
                if (part.isEmpty()) continue
                val eq = part.indexOf('=')
                val rawKey = if (eq >= 0) part.substring(0, eq) else part
                val rawValue = if (eq >= 0) part.substring(eq + 1) else ""
                out[decodeComponent(rawKey)] = decodeComponent(rawValue)
            }
            return out
        }

        private fun decodeComponent(value: String): String = try {
            URLDecoder.decode(value, "UTF-8")
        } catch (_: Exception) {
            value
        }

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .build()
    }
}
