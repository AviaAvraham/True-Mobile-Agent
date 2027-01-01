// Kotlin - tools/FetchUrlTool.kt - Phase 5c fetch_url over OkHttp (tools.dart 2357-2467)
//
// Manual redirects (each hop re-checked for private hosts), 2 MB body cap,
// UTF-8 decoding with replacement, JSON raw / HTML via htmlToText, title
// extraction, exact Dart error copies. The client and the private-host check
// are injectable so JVM tests can drive MockWebServer on loopback.
package com.mobileagent.tools

import com.mobileagent.model.asLongOrNull
import com.mobileagent.model.asStringOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit

private const val fetchMaxBytes = 2 * 1024 * 1024
private const val fetchPrivateHostMsg =
    "Refusing to fetch a loopback or private-network address. " +
        "Open it in the phone browser and read the screen instead."

internal val defaultFetchClient: OkHttpClient by lazy {
    OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()
}

internal fun fetchUrlTool(
    client: OkHttpClient = defaultFetchClient,
    hostIsPrivate: suspend (String) -> Boolean = ::hostIsPrivate,
): ToolDef = ToolDef(
    name = "fetch_url",
    description = "Fetch a web page or API response over HTTPS and return readable text. " +
        "Use it to read docs, articles, issues or search results. " +
        "For pages that need a login or heavy JavaScript, drive the browser app instead.",
    parameters = schemaObj(
        props = mapOf(
            "url" to schemaStr("http(s) URL"),
            "max_chars" to schemaInt("Default 8000, max 20000", min = 500, max = 20000),
        ),
        required = listOf("url"),
    ),
    run = fetch@{ args, ctx ->
        val raw = (args["url"].asStringOrNull() ?: "").trim()
        val uri: HttpUrl = raw.toHttpUrlOrNull()
            ?: return@fetch ToolResult.error("Only http(s) URLs are supported.")
        if (hostIsPrivate(uri.host)) {
            return@fetch ToolResult.error(fetchPrivateHostMsg)
        }
        // Outbound request: confirm in Manual, classify host+path in Auto
        // (query deliberately excluded — that is where exfiltrated data
        // would ride, and the classifier does not need it to judge a fetch).
        val fetchOk = ctx.ask(
            "Fetch web page?",
            "${uri.host}${dartPath(raw, uri)}",
            flagged = false,
        )
        if (!fetchOk) return@fetch ToolResult.ok("Cancelled by the user.")
        val maxChars = (args["max_chars"].asLongOrNull()?.toInt() ?: 8000)
            .coerceIn(500, 20000)
        val noRedirect = client.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
        try {
            // Manual redirects: every hop is re-validated, so a public URL
            // cannot bounce this fetcher onto the phone's LAN.
            var current = uri
            var redirects = 0
            var statusCode = 0
            var contentTypeHeader: String? = null
            var bytes = ByteArray(0)
            while (true) {
                if (hostIsPrivate(current.host)) {
                    return@fetch ToolResult.error(fetchPrivateHostMsg)
                }
                val request = Request.Builder()
                    .url(current)
                    .header("user-agent", "MobileAgent/1.0 (+android)")
                    .header("accept", "text/html,application/json,text/plain;q=0.9,*/*;q=0.5")
                    .get()
                    .build()
                val response = withContext(Dispatchers.IO) {
                    noRedirect.newCall(request).execute()
                }
                val code = response.code
                if (code < 300 || code >= 400) {
                    val typeHeader = response.header("Content-Type")
                    val body = try {
                        withContext(Dispatchers.IO) { readCapped(response) }
                    } finally {
                        response.close()
                    }
                    statusCode = code
                    contentTypeHeader = typeHeader
                    bytes = body
                    break
                }
                val location = response.header("Location")
                response.close()
                if (location == null) {
                    return@fetch ToolResult.error(
                        "HTTP $code (redirect without location) for $current",
                    )
                }
                if (++redirects > 5) {
                    return@fetch ToolResult.error("Too many redirects for $raw")
                }
                val schemeMatch = Regex("^([a-zA-Z][a-zA-Z0-9+.\\-]*):").find(location)
                if (schemeMatch != null) {
                    val scheme = schemeMatch.groupValues[1].lowercase()
                    if (scheme != "http" && scheme != "https") {
                        return@fetch ToolResult.error("Refusing redirect to a $scheme URL.")
                    }
                }
                val next = current.resolve(location)
                    ?: return@fetch ToolResult.error("Invalid redirect location: $location")
                current = next
            }
            if (statusCode >= 400) {
                return@fetch ToolResult.error("HTTP $statusCode for $raw")
            }
            val body = String(bytes, Charsets.UTF_8)
            val media = contentTypeHeader?.toMediaTypeOrNull()
            val type = if (media == null) {
                ""
            } else {
                "${media.type.lowercase()}/${media.subtype.lowercase()}"
            }
            val isJson = type.contains("json")
            val text = if (isJson) body else htmlToText(body)
            val titleMatch = Regex(
                "<title[^>]*>(.*?)</title>",
                setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
            ).find(body)
            val title = titleMatch?.groupValues?.get(1)
                ?.replace(Regex("\\s+"), " ")
                ?.trim()
                ?: ""
            val header = buildList {
                if (title.isNotEmpty()) add("title: $title")
                add("url: $current")
                add("type: ${if (type.isEmpty()) "unknown" else type}")
            }.joinToString("\n")
            ToolResult.ok("$header\n\n${capText(text, maxChars)}")
        } catch (e: CancellationException) {
            throw e
        } catch (e: SocketTimeoutException) {
            ToolResult.error("The site did not answer in time.")
        } catch (e: IOException) {
            ToolResult.error("Network error: ${e.message}")
        } catch (e: Exception) {
            ToolResult.error(e.message ?: e.toString())
        }
    },
)

private fun readCapped(response: okhttp3.Response): ByteArray {
    val out = ByteArrayOutputStream()
    val stream = response.body?.byteStream() ?: return ByteArray(0)
    val buffer = ByteArray(8192)
    while (true) {
        val n = stream.read(buffer)
        if (n <= 0) break
        out.write(buffer, 0, n)
        if (out.size() > fetchMaxBytes) break
    }
    return out.toByteArray()
}

/** Dart Uri.path for the request prompt body: encoded path, "" when absent. */
private fun dartPath(rawUrl: String, url: HttpUrl): String {
    val afterScheme = rawUrl.substringAfter("://", "")
    val delim = afterScheme.indexOfFirst { it == '/' || it == '?' || it == '#' }
    if (delim < 0 || afterScheme[delim] != '/') return ""
    return url.encodedPath
}

// ---- private-host check (tools.dart _hostIsPrivate / _privateHost) ---------

/** True when [host] is, or resolves to, a loopback/private address. */
internal suspend fun hostIsPrivate(host: String): Boolean {
    if (isPrivateHost(host)) return true
    return try {
        val addrs = withTimeoutOrNull(5000) {
            withContext(Dispatchers.IO) { InetAddress.getAllByName(host) }
        } ?: return false
        addrs.any { isPrivateAddress(it) }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }
}

/**
 * Shorthand numeric forms (`127.1`, `2130706433`, `0x7f000001`) count as
 * private: only canonical dotted quads can be public.
 */
internal fun isPrivateHost(host: String): Boolean {
    val h = host.lowercase()
    if (h == "localhost" || h.endsWith(".local") || h == "::1") return true
    if (h.startsWith("0x")) return true
    val numericParts = h.split(".")
    if (numericParts.size != 4 && numericParts.all { it.toIntOrNull() != null }) {
        return true
    }
    val ip = parseLiteralAddress(h) ?: return false
    if (ip.isLoopbackAddress || ip.isLinkLocalAddress) return true
    if (ip is Inet4Address) {
        val parts = h.split(".").map { it.toIntOrNull() }
        if (parts.size == 4 && parts.all { it != null }) {
            val a = parts[0]!!
            val b = parts[1]!!
            if (a == 10 || a == 127) return true
            if (a == 169 && b == 254) return true
            if (a == 192 && b == 168) return true
            if (a == 172 && b >= 16 && b <= 31) return true
        }
    }
    return false
}

private fun isPrivateAddress(ip: InetAddress): Boolean {
    if (ip.isLoopbackAddress || ip.isLinkLocalAddress) return true
    if (ip is Inet4Address) {
        val b = ip.address.map { it.toInt() and 0xff }
        val a = b[0]
        val s = b[1]
        if (a == 10 || a == 127) return true
        if (a == 169 && s == 254) return true
        if (a == 192 && s == 168) return true
        if (a == 172 && s in 16..31) return true
    }
    return false
}

/** Literal IPv4/IPv6 parse without DNS. */
private fun parseLiteralAddress(h: String): InetAddress? {
    if (h.contains(':')) {
        return try {
            InetAddress.getByName(h)
        } catch (_: Exception) {
            null
        }
    }
    val parts = h.split(".")
    if (parts.size != 4) return null
    val bytes = ByteArray(4)
    for (i in 0 until 4) {
        val value = parts[i].toIntOrNull() ?: return null
        if (value < 0 || value > 255) return null
        bytes[i] = value.toByte()
    }
    return try {
        InetAddress.getByAddress(bytes)
    } catch (_: Exception) {
        null
    }
}
