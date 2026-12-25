// Kotlin - tools/WebTools.kt - Phase 5c agent-browser & link tools
// (tools.dart 2468-2693: web_open, web_snapshot, web_click_text, web_click,
// web_type, web_eval, web_close, open_url).
package com.mobileagent.tools

import com.mobileagent.model.asLongOrNull
import com.mobileagent.model.asStringOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal fun webOpenTool(): ToolDef = ToolDef(
    name = "web_open",
    description = "Open a page in the agent-owned browser (a hidden WebView with its own cookies, " +
        "separate from the user browser). Use this instead of the phone UI for web work: it keeps " +
        "running while the user is in other apps, and gives you a real DOM.",
    parameters = schemaObj(
        props = mapOf("url" to schemaStr("URL, https:// added if missing")),
        required = listOf("url"),
    ),
    run = open@{ args, ctx ->
        val url = args["url"].asStringOrNull() ?: ""
        try {
            val platform = ctx.platform ?: return@open ToolResult.error("Browser is unavailable.")
            val result = platform.webOpen(url)
            val opened = result["url"] ?: url
            ToolResult.ok("Opened ${dartText(opened)}")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolResult.error(e.message ?: e.toString())
        }
    },
)

internal fun webSnapshotTool(): ToolDef = ToolDef(
    name = "web_snapshot",
    description = "Read the current page: url, title, visible text, and an indexed list of links, " +
        "buttons and form fields. Call it before clicking; the indices are what web_click wants.",
    parameters = schemaObj(
        props = mapOf(
            "max_chars" to schemaInt("Text cap, default 4000", min = 500, max = 12000),
        ),
    ),
    run = snap@{ args, ctx ->
        try {
            val platform = ctx.platform ?: return@snap ToolResult.error("Browser is unavailable.")
            val snapshot = platform.webSnapshot()
            if (snapshot["ok"] != true) {
                return@snap ToolResult.error(
                    snapshot["error"] as? String ?: "No page open.",
                )
            }
            val maxChars = (args["max_chars"].asLongOrNull()?.toInt() ?: 4000)
                .coerceIn(500, 12000)
            val buffer = StringBuilder()
            buffer.append("url: ${dartText(snapshot["url"])}\n")
            buffer.append("title: ${dartText(snapshot["title"])}\n")
            buffer.append("\n")
            val items = snapshot["items"] as? String ?: "[]"
            val list = try {
                Json.parseToJsonElement(items) as? JsonArray
            } catch (_: Exception) {
                null
            }
            if (list != null) {
                if (list.isEmpty()) {
                    buffer.append("(no interactive elements)\n")
                } else {
                    buffer.append("elements:\n")
                    for (raw in list) {
                        val item = raw as? JsonObject ?: break
                        val typeEl = item["type"]
                        val typeStr = if (typeEl == null || typeEl is JsonNull) {
                            null
                        } else {
                            dartText(typeEl)
                        }
                        val tag = dartText(item["tag"])
                        val kind = if (typeStr == null || typeStr.isEmpty()) {
                            tag
                        } else {
                            "$tag[$typeStr]"
                        }
                        val text = item["text"].asStringOrNull() ?: ""
                        val label = if (text.isEmpty()) "(no label)" else text
                        val hrefText = item["href"].asStringOrNull() ?: ""
                        val href = if (hrefText.isEmpty()) "" else " -> $hrefText"
                        buffer.append("  [${dartText(item["i"])}] $kind \"$label\"$href\n")
                    }
                }
            }
            buffer.append("\n")
            buffer.append("text:\n")
            val text = snapshot["text"] as? String ?: ""
            buffer.append(capText(text, maxChars)).append("\n")
            ToolResult.ok(capText(buffer.toString(), 14000))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolResult.error(e.message ?: e.toString())
        }
    },
)

internal fun webClickTextTool(): ToolDef = ToolDef(
    name = "web_click_text",
    description = "Click the first link, button or field on the page whose text contains a phrase. " +
        "One call instead of snapshot then click.",
    parameters = schemaObj(
        props = mapOf("text" to schemaStr("Visible text to click")),
        required = listOf("text"),
    ),
    run = click@{ args, ctx ->
        val text = args["text"].asStringOrNull() ?: ""
        val needle = JsonPrimitive(text.lowercase()).toString()
        // Click inside the page: the elements webClick enumerates are a
        // different list, so an index from this query would not match.
        val script =
            "(function(){var els=Array.prototype.slice.call(document.querySelectorAll(" +
                "'a,button,[role=button],input,summary'));" +
                "for(var i=0;i<els.length;i++){var e=els[i];" +
                "var l=(e.innerText||e.value||e.getAttribute(\"aria-label\")||\"\").toLowerCase();" +
                "if(l.indexOf($needle)>=0){e.scrollIntoView({block:\"center\"});e.click();return \"clicked:\"+i;}}" +
                "return \"miss\";})()"
        try {
            val platform = ctx.platform ?: return@click ToolResult.error("Browser is unavailable.")
            val result = platform.webEval(script)
            val value = (result["value"] as? String ?: "").trim()
            if (result["ok"] != true) {
                return@click ToolResult.error(
                    result["error"] as? String ?: "The page could not be read.",
                )
            }
            if (value == "miss") {
                return@click ToolResult.error("Nothing on the page says \"$text\".")
            }
            ToolResult.ok(
                "Clicked \"$text\". Read the page again to see what changed.",
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolResult.error(e.message ?: e.toString())
        }
    },
)

internal fun webClickTool(): ToolDef = ToolDef(
    name = "web_click",
    description = "Click an element by the index from web_snapshot.",
    parameters = schemaObj(
        props = mapOf("index" to schemaInt("Element index", min = 0)),
        required = listOf("index"),
    ),
    run = click@{ args, ctx ->
        try {
            val platform = ctx.platform ?: return@click ToolResult.error("Browser is unavailable.")
            val index = args["index"].asLongOrNull()?.toInt() ?: 0
            val result = platform.webClick(index)
            if (result["ok"] != true) {
                return@click ToolResult.error(
                    result["error"] as? String ?: "Click failed.",
                )
            }
            ToolResult.ok("Clicked ${dartText(args["index"])}")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolResult.error(e.message ?: e.toString())
        }
    },
)

internal fun webTypeTool(): ToolDef = ToolDef(
    name = "web_type",
    description = "Type into a field by index from web_snapshot, replacing its value. " +
        "Set submit to press Enter or submit the form.",
    parameters = schemaObj(
        props = mapOf(
            "index" to schemaInt("Field index", min = 0),
            "text" to schemaStr("Text to enter"),
            "submit" to schemaBool("Submit after typing"),
        ),
        required = listOf("index", "text"),
    ),
    run = type@{ args, ctx ->
        try {
            val platform = ctx.platform ?: return@type ToolResult.error("Browser is unavailable.")
            val index = args["index"].asLongOrNull()?.toInt() ?: 0
            val text = args["text"].asStringOrNull() ?: ""
            val submit = isDartTrue(args["submit"])
            val result = platform.webType(index, text, submit)
            if (result["ok"] != true) {
                return@type ToolResult.error(
                    result["error"] as? String ?: "Typing failed.",
                )
            }
            ToolResult.ok("Typed into ${dartText(args["index"])}")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolResult.error(e.message ?: e.toString())
        }
    },
)

internal fun webEvalTool(): ToolDef = ToolDef(
    name = "web_eval",
    description = "Run a JavaScript expression inside the agent browser and return its value. " +
        "Returns a string; JSON.stringify results when you need structure.",
    parameters = schemaObj(
        props = mapOf("script" to schemaStr("JavaScript expression")),
        required = listOf("script"),
    ),
    run = eval@{ args, ctx ->
        val script = args["script"].asStringOrNull() ?: ""
        // Identity/network/mutating scripts go through the permission gate.
        // Plain reads and pure computation (arithmetic, querySelector text
        // extraction, JSON shaping) skip it — they are web_eval's equivalent
        // of read_file. The generic Auto classifier cannot make this call:
        // its prompt defines running code of unknown origin as RISKY, so it
        // asked on everything (and asked again whenever it timed out). The
        // local pattern decides here instead, hard-flagged so a match asks
        // immediately without a classifier round-trip.
        if (jsNeedsApproval(script)) {
            val ok = ctx.ask(
                "Run JavaScript in the browser?",
                if (script.length > 200) script.substring(0, 200) + "…" else script,
                flagged = true,
                hardFlagged = true,
            )
            if (!ok) return@eval ToolResult.ok("Cancelled by the user.")
        }
        try {
            val platform = ctx.platform ?: return@eval ToolResult.error("Browser is unavailable.")
            val result = platform.webEval(script)
            if (result["ok"] != true) {
                return@eval ToolResult.error(
                    result["error"] as? String ?: "Script failed.",
                )
            }
            ToolResult.ok(capText(result["value"] as? String ?: "", 8000))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolResult.error(e.message ?: e.toString())
        }
    },
)

internal fun webCloseTool(): ToolDef = ToolDef(
    name = "web_close",
    description = "Close the agent browser tab (cookies stay for next time).",
    parameters = schemaObj(emptyMap()),
    run = close@{ _, ctx ->
        try {
            val platform = ctx.platform ?: return@close ToolResult.error("Browser is unavailable.")
            platform.webClose()
            ToolResult.ok("Closed")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolResult.error(e.message ?: e.toString())
        }
    },
)

internal fun openUrlTool(): ToolDef = ToolDef(
    name = "open_url",
    description = "Open a link in the real browser on the phone (a Custom Tab): full Chrome engine, " +
        "the browser profile and its logins. Use this when the user wants to look at a page or " +
        "carry on with a site. Use fetch_url instead when you only need the text.",
    parameters = schemaObj(
        props = mapOf(
            "url" to schemaStr("http(s) URL"),
            "partial" to schemaBool("Show as a bottom sheet over the app (default true)"),
        ),
        required = listOf("url"),
    ),
    run = open@{ args, ctx ->
        val url = (args["url"].asStringOrNull() ?: "").trim()
        val scheme = httpSchemeOf(url)
        if (scheme == null || (scheme != "http" && scheme != "https")) {
            return@open ToolResult.error("Only http(s) URLs can be opened.")
        }
        try {
            val platform = ctx.platform
                ?: return@open ToolResult.error("Links are unavailable.")
            val partial = args["partial"].let { it == null || it is JsonNull } ||
                isDartTrue(args["partial"])
            platform.openUrl(url, partial)
            ToolResult.ok("Opened $url in the browser.")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolResult.error(e.message ?: e.toString())
        }
    },
)

/** Lowercased URL scheme, or null when the string has no scheme prefix. */
internal fun httpSchemeOf(raw: String): String? {
    val match = Regex("^([a-zA-Z][a-zA-Z0-9+.\\-]*):").find(raw) ?: return null
    return match.groupValues[1].lowercase()
}

// ---- JS approval heuristic (tools.dart _jsApprovalPattern) ------------------

/**
 * Scripts that touch identity, the network, or the DOM itself (as opposed
 * to reading it): cookies/storage, requests, code generation, clicks,
 * submits, navigation, and DOM writes. Heuristic, intentionally broad.
 */
private val jsApprovalPattern = Regex(
    "cookie|localStorage|sessionStorage|indexedDB|openDatabase|caches\\.|" +
        "fetch\\s*\\(|XMLHttpRequest|sendBeacon|WebSocket|EventSource|" +
        "eval\\s*\\(|Function\\s*\\(|importScripts|document\\.write|" +
        "\\.click\\s*\\(|\\.submit\\s*\\(|requestSubmit|window\\.open|dispatchEvent|" +
        "location\\s*=|location\\.href\\s*=|location\\.(replace|assign)|" +
        "history\\.(pushState|replaceState)|" +
        "\\.remove\\s*\\(|removeChild|removeAttribute|appendChild|insertBefore|" +
        "replaceChild|insertAdjacent|setAttribute|" +
        "(innerHTML|outerHTML|textContent|innerText|\\.value|\\.src)\\s*[-+|&^]?=(?!=)|" +
        "navigator\\.(clipboard|geolocation)",
)

internal fun jsNeedsApproval(script: String): Boolean = jsApprovalPattern.containsMatchIn(script)
