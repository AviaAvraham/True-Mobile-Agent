// Kotlin - tools/AppControlTools.kt - Phase 5b app/clipboard/device tools
// (tools.dart 2196-2208, 2262-2344: open_app, list_apps, clipboard, device_info)
package com.mobileagent.tools

import com.mobileagent.model.asStringOrNull
import kotlinx.coroutines.CancellationException

internal fun openAppTool(): ToolDef = ToolDef(
    name = "open_app",
    description = "Open an app by package name or by (part of) its label.",
    parameters = schemaObj(
        props = mapOf("query" to schemaStr("Package name or app label")),
        required = listOf("query"),
    ),
    run = open@{ args, ctx ->
        val query = args["query"].asStringOrNull() ?: ""
        try {
            val platform = ctx.platform
                ?: return@open ToolResult.error("Apps are unavailable.")
            val result = platform.openApp(query)
            ToolResult.ok("Opened ${dartText(result["package"])}")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolResult.error(e.message ?: e.toString())
        }
    },
)

internal fun listAppsTool(): ToolDef = ToolDef(
    name = "list_apps",
    description = "List installed apps (label + package). Filter with a query.",
    parameters = schemaObj(
        props = mapOf("query" to schemaStr("Optional filter")),
    ),
    run = list@{ args, ctx ->
        val query = args["query"].asStringOrNull() ?: ""
        try {
            val platform = ctx.platform
                ?: return@list ToolResult.error("Apps are unavailable.")
            val apps = platform.listApps(query)
            if (apps.isEmpty()) return@list ToolResult.ok("No matching apps.")
            val lines = apps.take(150).map { app ->
                "${dartText(app["label"])}  (${dartText(app["package"])})"
            }
            ToolResult.ok("${apps.size} apps\n${lines.joinToString("\n")}")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolResult.error(e.message ?: e.toString())
        }
    },
)

internal fun clipboardTool(): ToolDef = ToolDef(
    name = "clipboard",
    description = "Read the clipboard, or write text into it.",
    parameters = schemaObj(
        props = mapOf(
            "action" to schemaEnum("get or set", listOf("get", "set")),
            "text" to schemaStr("Text for set"),
        ),
        required = listOf("action"),
    ),
    run = clip@{ args, ctx ->
        try {
            if (args["action"].asStringOrNull() == "set") {
                val guard = writeGuard(ctx)
                if (guard != null) return@clip guard
                val setText = args["text"].asStringOrNull() ?: ""
                val preview = if (setText.length > 200) {
                    setText.substring(0, 200) + "…"
                } else {
                    setText
                }
                val ok = ctx.ask(
                    "Copy to clipboard?",
                    preview,
                    flagged = false,
                )
                if (!ok) return@clip ToolResult.ok("Cancelled by the user.")
                val platform = ctx.platform
                    ?: return@clip ToolResult.error("Clipboard is unavailable.")
                platform.clipboard(action = "set", text = setText)
                return@clip ToolResult.ok("Copied to clipboard.")
            }
            val platform = ctx.platform
                ?: return@clip ToolResult.error("Clipboard is unavailable.")
            val result = platform.clipboard()
            if (result["ok"] != true) {
                return@clip ToolResult.error(
                    result["reason"] as? String ?: "Could not read the clipboard.",
                )
            }
            val text = result["text"] as? String ?: ""
            ToolResult.ok(
                if (text.isEmpty()) "Clipboard is empty." else "Clipboard:\n$text",
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolResult.error(e.message ?: e.toString())
        }
    },
)

internal fun deviceInfoTool(): ToolDef = ToolDef(
    name = "device_info",
    description = "Phone model, Android version, screen size, storage, battery, network, " +
        "permission state.",
    parameters = schemaObj(emptyMap()),
    run = info@{ _, ctx ->
        try {
            val platform = ctx.platform
                ?: return@info ToolResult.error("Device info is unavailable.")
            val data = platform.deviceInfo()
            val total = (data["storageTotal"] as? Number)?.toLong() ?: 0L
            val free = (data["storageFree"] as? Number)?.toLong() ?: 0L
            val termux = if (data["termux"] == true) {
                if (data["termuxReady"] == true) {
                    "installed (run_command ready)"
                } else {
                    "installed (run_command not granted yet — see Settings > Tools)"
                }
            } else {
                "not installed (no shell, no python; JS via web_eval still works)"
            }
            ToolResult.ok(
                listOf(
                    "${dartText(data["manufacturer"])} ${dartText(data["model"])} — " +
                        "Android ${dartText(data["android"])} (API ${dartText(data["sdk"])})",
                    "screen: ${dartText(data["screenWidth"])}x${dartText(data["screenHeight"])} px, " +
                        "density ${dartText(data["density"])}",
                    "storage root: ${dartText(data["storageRoot"])}",
                    "storage: ${humanSize(free)} free of ${humanSize(total)}",
                    "battery: ${dartText(data["battery"])}%" +
                        (if (data["charging"] == true) " charging" else "") +
                        ", network: ${dartText(data["network"])}",
                    "all files access: ${dartText(data["allFiles"])}, " +
                        "screen control: ${dartText(data["accessibility"])}" +
                        if (data["accessibilityConnected"] == true) {
                            " (connected)"
                        } else {
                            " (NOT connected — tap repair in the app)"
                        },
                    "termux: $termux",
                    "root: ${if (data["root"] == true) "present" else "absent"}",
                ).joinToString("\n"),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolResult.error(e.message ?: e.toString())
        }
    },
)
