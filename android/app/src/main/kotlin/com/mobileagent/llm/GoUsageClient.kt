// Kotlin - llm/GoUsageClient.kt - OpenCode Go quota endpoint over OkHttp
package com.mobileagent.llm

import com.mobileagent.model.GoUsage
import com.mobileagent.model.GoUsageResult
import com.mobileagent.model.Settings
import com.mobileagent.model.usageCacheTtl
import com.mobileagent.model.usageUrlFor
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.InterruptedIOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.time.Duration
import java.time.Instant

/** GET /v1/usage with the same key the chat client uses. A missing key, a
 * timeout, a non-200 or a bad body all come back as a failed result. */
class GoUsageClient(
    private val httpClient: OkHttpClient = OkHttpClient(),
) {
    private var cached: GoUsage? = null
    private var cachedAt: Instant? = null
    private var cachedKey: String = ""

    fun fetch(
        settings: Settings,
        timeout: Duration = Duration.ofSeconds(10),
    ): GoUsageResult {
        val key = settings.effectiveApiKey
        if (key.isEmpty()) return GoUsageResult.failed("no API key set")
        return try {
            val request = Request.Builder()
                .url(usageUrlFor(settings.baseUrl))
                .header("authorization", "Bearer $key")
                .header("user-agent", "MobileAgent/1.0")
                .get()
                .build()
            val client = httpClient.newBuilder()
                .callTimeout(timeout)
                .connectTimeout(timeout)
                .readTimeout(timeout)
                .writeTimeout(timeout)
                .build()
            client.newCall(request).execute().use { response ->
                val code = response.code
                if (code < 200 || code >= 300) {
                    return@use GoUsageResult.failed("HTTP $code")
                }
                val body = response.body?.string().orEmpty()
                val decoded = try {
                    Json.parseToJsonElement(body)
                } catch (_: Exception) {
                    return@use GoUsageResult.failed("the response was not JSON")
                }
                val obj = decoded as? JsonObject
                if (obj == null) {
                    GoUsageResult.failed("unexpected response shape")
                } else {
                    val usage = GoUsage.tryParse(obj)
                    if (usage == null) {
                        GoUsageResult.failed("no usage windows in the response")
                    } else {
                        GoUsageResult.ok(usage)
                    }
                }
            }
        } catch (_: SocketTimeoutException) {
            GoUsageResult.failed("timed out")
        } catch (_: InterruptedIOException) {
            GoUsageResult.failed("timed out")
        } catch (e: SocketException) {
            GoUsageResult.failed("network error: ${e.message}")
        } catch (_: Exception) {
            GoUsageResult.failed("could not read the response")
        }
    }

    /** [fetch] behind a 60 s cache. [force] skips the cache (pull-to-refresh);
     * [now] lets tests move the clock. */
    fun fetchCached(
        settings: Settings,
        force: Boolean = false,
        now: () -> Instant = { Instant.now() },
    ): GoUsageResult {
        val key = "${settings.baseUrl}|${settings.effectiveApiKey}"
        val existing = cached
        val at = cachedAt
        if (!force && existing != null && at != null && key == cachedKey) {
            val age = Duration.between(at, now())
            if (age < usageCacheTtl) return GoUsageResult.ok(existing)
        }
        val result = fetch(settings)
        val usage = result.usage
        if (usage != null) {
            cached = usage
            cachedAt = now()
            cachedKey = key
        }
        return result
    }
}
