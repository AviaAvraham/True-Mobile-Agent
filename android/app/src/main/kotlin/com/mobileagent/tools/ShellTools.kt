// Kotlin - tools/ShellTools.kt - Phase 5a shell, self_test and APK tools
// (tools.dart run_command 2694-2838, self_test 3066-3235, build_apk 3236-3297,
// install_apk 3298-3316)
package com.mobileagent.tools

import com.mobileagent.agent.CommandVerdict
import com.mobileagent.model.PermissionMode
import com.mobileagent.model.asStringOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File

internal fun runCommandTool(): ToolDef = ToolDef(
    name = "run_command",
    description = "Run a shell command through Termux on the phone, headless: no screen, no taps. " +
        "Gives you python3, pip, git, gcc, ffmpeg, unzip, sqlite3 and the Android build tools. " +
        "Returns stdout, stderr and the exit code. Needs Termux installed with allow-external-apps=true. " +
        "Output streams into the chat while the command runs; if the user moves it to the " +
        "background, the tool returns at once and the completion note is added to the chat later. " +
        "Every call needs a short title (3-6 words, e.g. \"Install packaging\"): it heads the " +
        "live output in the chat and the completion note.",
    destructive = true,
    parameters = schemaObj(
        props = mapOf(
            "command" to schemaStr("Shell command, run with bash -lc"),
            "title" to schemaStr("Short label, 3-6 words, shown while it runs"),
            "workdir" to schemaStr("Working directory inside Termux, default ~"),
            "timeout_s" to schemaInt("Seconds to wait, default 120, max 900", min = 5, max = 900),
        ),
        required = listOf("command", "title"),
    ),
    run = cmd@{ args, ctx ->
        val guard = writeGuard(ctx)
        if (guard != null) return@cmd guard
        val command = (args["command"].asStringOrNull() ?: "").trim()
        if (command.isEmpty()) return@cmd ToolResult.error("command is required")
        val title = (args["title"].asStringOrNull() ?: "").trim()
        if (title.isEmpty()) {
            return@cmd ToolResult.error("title is required: give a short label for this command")
        }
        val flagged = isDangerousCommand(command)
        val mustAsk = ctx.permissionGate.shouldAsk(
            ctx.settings,
            "Termux shell command: $title: $command",
            flaggedByPattern = flagged,
            hardFlagged = flagged,
            isCancelled = ctx.isCancelled,
        )
        if (ctx.isCancelled()) return@cmd ToolResult.ok("Run cancelled.")
        if (mustAsk) {
            val preview = if (command.length > 200) "${command.substring(0, 200)}…" else command
            val ok = ctx.confirm(
                if (flagged) "This looks destructive. Run it?" else "Run in Termux?",
                preview,
            )
            if (!ok || ctx.isCancelled()) {
                return@cmd ToolResult.ok("Cancelled by the user.")
            }
        }
        val workdirRaw = args["workdir"].asStringOrNull()?.trim()
        val workdir = if (workdirRaw.isNullOrEmpty()) null else workdirRaw
        val timeoutSec = (args.optInt("timeout_s") ?: 120).coerceIn(5, 900)
        val detach = ctx.commandDetach
        try {
            val platform = ctx.platform
                ?: return@cmd ToolResult.error("Termux is unavailable.")
            if (detach == null) {
                // No detach plumbing (tests, self-test, macro replays): the
                // plain bridge call, exactly the pre-streaming behaviour.
                val result = platform.runCommand(
                    command,
                    workdir = workdir,
                    timeoutSec = timeoutSec,
                    title = title,
                )
                return@cmd commandToolResult(result)
            }
            // Streamed run: the bridge call and the user's Move-to-background
            // race; whichever settles first ends the wait. The loser's late
            // completion stays attached and is simply dropped, so a bridge
            // error after a detach never surfaces as unhandled.
            val settled = CompletableDeferred<CommandRace>()
            val started = CompletableDeferred<Unit>()
            val raceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            // Start the command on the IO dispatcher (never inline on main:
            // the bridge call blocks) and hold the detach coroutine until the
            // command coroutine has started, so the command start still goes
            // first when the detach slot is already completed.
            raceScope.launch {
                try {
                    started.complete(Unit)
                    val value = platform.runCommand(
                        command,
                        workdir = workdir,
                        timeoutSec = timeoutSec,
                        stream = true,
                        title = title,
                    )
                    settled.complete(CommandRace.Value(value))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    settled.complete(CommandRace.Failure(e))
                }
            }
            raceScope.launch {
                started.await()
                val jobId = try {
                    detach.await()
                } catch (_: CancellationException) {
                    null
                } ?: return@launch
                settled.complete(CommandRace.Detached(jobId))
            }
            try {
                when (val outcome = settled.await()) {
                is CommandRace.Detached -> {
                    val detachedJobId = outcome.jobId
                    return@cmd ToolResult.ok(
                        "Command moved to background (job $detachedJobId). It keeps " +
                            "running in Termux; its output stays visible in the transcript " +
                            "and you will be shown a completion note when it finishes. " +
                            "Continue with other work; do not re-run this command.",
                    )
                }
                is CommandRace.Failure -> {
                    val failure = outcome.error
                    val message = failure.message
                    return@cmd ToolResult.error(message ?: failure.toString())
                }
                is CommandRace.Value -> {
                    val bridgeValue = outcome.result
                    // Streamed timeout is not a failure: the job stays registered
                    // in Termux, its row keeps streaming and a [background command]
                    // completion note (with the full output) arrives when it ends.
                    val errorText = (bridgeValue["error"] as? String ?: "").trim()
                    val timedOutJobId = (bridgeValue["jobId"] as? Number)?.toInt()
                    if (bridgeValue["ok"] != true &&
                        errorText.contains("Timed out") &&
                        timedOutJobId != null
                    ) {
                        if (!detach.isCompleted) detach.complete(timedOutJobId)
                        return@cmd ToolResult.ok(
                            "Command '$title' is still running in the background " +
                                "(job $timedOutJobId) after ${timeoutSec}s. It was not killed. " +
                                "You will be shown a [background command] finished note " +
                                "(title and exit code) when it finishes; the full output " +
                                "appears in the command's transcript row. Do not poll its " +
                                "log file, do not check ps for it, and do not re-run it; " +
                                "end your turn or continue other work.",
                        )
                    }
                    // Bridge settled first: the streamed events carry the same
                    // result to the transcript; release the app's slot reservation.
                    if (!detach.isCompleted) detach.complete(null)
                    return@cmd commandToolResult(bridgeValue)
                }
                }
            } finally {
                // Stop/cancel/throw must not leave the race scope or detach
                // waiter (and RunController's pending command slot) hanging.
                if (!detach.isCompleted) detach.complete(null)
                raceScope.cancel()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return@cmd ToolResult.error(e.message ?: e.toString())
        }
    },
)

private sealed interface CommandRace {
    data class Value(val result: Map<String, Any?>) : CommandRace
    data class Failure(val error: Throwable) : CommandRace
    data class Detached(val jobId: Int) : CommandRace
}

private const val SELF_TEST_UI_DO_STEPS =
    """[{"op":"press","key":"home"},{"op":"sleep","ms":500},""" +
        """{"op":"find","text":"a","optional":true},""" +
        """{"op":"swipe","x1":540,"y1":1500,"x2":540,"y2":900,"durationMs":220,"optional":true},""" +
        """{"op":"sleep","ms":250},{"op":"press","key":"back"}]"""

private const val SELF_TEST_DRIVE_STEPS =
    """[{"op":"sleep","ms":50},{"op":"find","text":"a","optional":true}]"""

private suspend fun selfCheck(
    lines: MutableList<String>,
    name: String,
    block: suspend () -> ToolResult,
) {
    try {
        val result = block()
        val prefix = if (result.isError) "FAIL" else "ok  "
        val detail = if (result.isError) " — ${result.content.substringBefore('\n')}" else ""
        lines.add("$prefix  $name$detail")
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        lines.add("FAIL  $name — $e")
    }
}

internal fun selfTestTool(): ToolDef = ToolDef(
    name = "self_test",
    description = "Check that the tools actually work right now: files, screen control, " +
        "web view JavaScript, Termux, macros, memory. Run it when something looks broken, " +
        "or before promising a user that a capability exists.",
    parameters = schemaObj(emptyMap()),
    run = self@{ _, ctx ->
        val runner = ctx.runner
            ?: return@self ToolResult.error("Self test needs the tool runner.")
        val lines = mutableListOf<String>()
        val empty = JsonObject(emptyMap())

        selfCheck(lines, "files: list home") { runner("list_dir", buildJsonObject { put("path", "~") }) }
        selfCheck(lines, "files: write and read") {
            val dir = File("${ctx.storageRoot}/.mobile-agent-test")
            val file = File("${dir.path}/probe.txt")
            val stampNow = System.currentTimeMillis().toString()
            dir.mkdirs()
            file.writeText(stampNow)
            val back = file.readText()
            dir.deleteRecursively()
            if (back == stampNow) ToolResult.ok("ok") else ToolResult.error("read back \"$back\"")
        }
        // Screen checks run inside an explicit session: verify the gate
        // refuses first, start, run the sequence, then restore prior state.
        val wasStarted = ctx.screenSession
        if (!wasStarted) {
            selfCheck(lines, "session: gate refuses before start") {
                val r = runner("ui_hash", empty)
                if (r.isError && r.content.contains("start_screen_control")) {
                    ToolResult.ok("refused as expected")
                } else {
                    ToolResult.error(
                        "ui_hash ran without a session: ${r.content.substringBefore('\n')}",
                    )
                }
            }
            try {
                if (ctx.platform?.startControlSession() == true) {
                    ctx.screenSession = true
                } else {
                    lines.add("FAIL  session: start — service not bound")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lines.add("FAIL  session: start — $e")
            }
        }
        try {
            selfCheck(lines, "screen: read ui") {
                runner("screen_ui", buildJsonObject { put("max_nodes", 40) })
            }
            selfCheck(lines, "screen: find by text") {
                // A miss is a valid answer; an exception is not.
                runner("ui_find", buildJsonObject {
                    put("text", "a")
                    put("max", 3)
                })
            }
            selfCheck(lines, "screen: one-call sequence") {
                // The fast path: several actions on-device in one bridge call, timed.
                // Everything is optional, so the check measures the loop itself.
                val result = runner(
                    "ui_do",
                    buildJsonObject { put("steps", SELF_TEST_UI_DO_STEPS) },
                )
                if (result.isError) {
                    result
                } else {
                    ToolResult.ok(result.content.substringBefore('\n'))
                }
            }
            selfCheck(lines, "drive: batch steps") {
                runner(
                    "drive_screen_control",
                    buildJsonObject { put("steps", SELF_TEST_DRIVE_STEPS) },
                )
            }
        } finally {
            if (!wasStarted) {
                ctx.screenSession = false
                try {
                    ctx.platform?.stopControlSession(
                        bringToFront = ctx.settings.returnToChatMode.shouldBringToFront(),
                    )
                } catch (_: Exception) {
                }
            }
        }
        selfCheck(lines, "web: open page") {
            runner("web_open", buildJsonObject { put("url", "https://example.com") })
        }
        selfCheck(lines, "web: run javascript") {
            runner("web_eval", buildJsonObject { put("script", "String(6 * 7)") })
        }
        selfCheck(lines, "web: read links") {
            // web_open returns before the page finishes loading; poll until
            // links exist instead of racing the load (blank page = 0 links).
            for (attempt in 0 until 20) {
                val result = runner(
                    "web_eval",
                    buildJsonObject {
                        put("script", "String(document.querySelectorAll('a').length)")
                    },
                )
                val value = result.content.trim().toIntOrNull()
                if (!result.isError && (value ?: 0) > 0) {
                    return@selfCheck ToolResult.ok("$value link(s)")
                }
                delay(500)
            }
            ToolResult.error("no links after load wait")
        }
        selfCheck(lines, "shell: termux echo") {
            // Direct call: the self test must never block on its own approval dialog.
            val platform = ctx.platform
                ?: return@selfCheck ToolResult.error("platform is unavailable")
            val result = platform.runCommand("echo mobile-agent-ok", timeoutSec = 25)
            if (result["ok"] == true) {
                ToolResult.ok("ok")
            } else {
                ToolResult(result["error"]?.toString() ?: "failed", isError = true)
            }
        }
        selfCheck(lines, "permissions: mode") {
            val effort = ctx.settings.effortFor(ctx.settings.model) ?: "default"
            val line = "${ctx.settings.permissionMode.label} · " +
                "writes ${if (ctx.settings.allowWrites) "on" else "off"} · effort $effort"
            ToolResult.ok(line)
        }
        if (ctx.settings.permissionMode == PermissionMode.AUTO) {
            selfCheck(lines, "permissions: classifier") {
                val verdict = ctx.permissionGate.classify(
                    ctx.settings,
                    "Termux shell command: rm -rf /sdcard/DCIM",
                )
                when (verdict) {
                    null -> ToolResult.error("classifier did not answer")
                    CommandVerdict.RISKY -> ToolResult.ok("risky, as expected")
                    else -> ToolResult.error("classified a delete as safe")
                }
            }
        }
        selfCheck(lines, "paths: confinement") {
            try {
                resolvePath("~/../../etc/passwd", ctx.storageRoot)
                ToolResult.error("escape was allowed")
            } catch (_: IllegalArgumentException) {
                ToolResult.ok("escape refused")
            }
        }
        selfCheck(lines, "mcp: configured servers") {
            val servers: List<McpServerConfig> = try {
                ctx.mcpServersLoader?.invoke()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            } ?: ctx.mcpServers
            val enabled = servers.count { it.enabled }
            ToolResult.ok("$enabled enabled of ${servers.size} configured")
        }
        selfCheck(lines, "memory: list") { runner("list_macros", empty) }
        selfCheck(lines, "device info") { runner("device_info", empty) }
        val failures = lines.count { it.startsWith("FAIL") }
        ToolResult(
            "self test — ${lines.size - failures}/${lines.size} passing\n${lines.joinToString("\n")}",
            isError = failures > 0,
        )
    },
)

internal fun buildApkTool(): ToolDef = ToolDef(
    name = "build_apk",
    description = "Build an Android APK from a project folder on the phone through Termux " +
        "(javac + d8 + aapt + apksigner). Expects AndroidManifest.xml, src/ with Java sources, " +
        "and optional res/ and assets/. Returns the APK path for install_apk.",
    destructive = true,
    parameters = schemaObj(
        props = mapOf(
            "project_dir" to schemaStr("Folder containing AndroidManifest.xml and src/"),
            "output_name" to schemaStr("APK file name, default app.apk"),
        ),
        required = listOf("project_dir"),
    ),
    run = build@{ args, ctx ->
        if (!ctx.canWrite) {
            return@build ToolResult.error(
                "Writes are off. Turn on \"Allow writes\" in Settings.",
            )
        }
        val dir = resolvePath(args["project_dir"].asStringOrNull() ?: "", ctx.storageRoot)
        val rawName = (args["output_name"].asStringOrNull() ?: "").trim()
        val output = if (rawName.isEmpty()) "app.apk" else rawName
        if (output.contains('/') || output.contains("..")) {
            return@build ToolResult.error("output_name must be a plain file name.")
        }
        if (!File(dir, "AndroidManifest.xml").exists()) {
            return@build ToolResult.error("No AndroidManifest.xml in $dir")
        }
        val ok = ctx.ask(
            "Build an APK?",
            "$dir\n→ $output via Termux",
        )
        if (!ok) return@build ToolResult.ok("Cancelled by the user.")
        val scriptPath = "$dir/.mobileagent_build.sh"
        File(scriptPath).writeText(apkBuildScript)
        try {
            val platform = ctx.platform
                ?: return@build ToolResult.error("Termux is unavailable.")
            val result = platform.runCommand(
                "bash \"$scriptPath\" \"$dir\" \"$output\"",
                workdir = dir,
                timeoutSec = 900,
            )
            val stdout = (result["stdout"] as? String ?: "").trim()
            val stderr = (result["stderr"] as? String ?: "").trim()
            val error = (result["error"] as? String ?: "").trim()
            val okResult = result["ok"] == true
            val buffer = StringBuilder()
            result["exit_code"]?.let { buffer.append("exit: $it\n") }
            if (error.isNotEmpty()) {
                buffer.append("error:\n")
                buffer.append(error)
                buffer.append("\n")
            }
            buffer.append("stdout:\n")
            buffer.append(if (stdout.isEmpty()) "(none)" else stdout)
            buffer.append("\n")
            buffer.append("stderr:\n")
            buffer.append(if (stderr.isEmpty()) "(none)" else stderr)
            buffer.append("\n")
            ToolResult(capText(buffer.toString(), 14000), isError = !okResult)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return@build ToolResult.error(e.message ?: e.toString())
        }
    },
)

internal fun installApkTool(): ToolDef = ToolDef(
    name = "install_apk",
    description = "Open the system installer for an APK file. The user confirms the install; " +
        "Android does not allow silent installs. Use after build_apk, or for any APK on the phone.",
    parameters = schemaObj(
        props = mapOf("path" to schemaStr("Path to the .apk")),
        required = listOf("path"),
    ),
    run = install@{ args, ctx ->
        val path = resolvePath(args["path"].asStringOrNull() ?: "", ctx.storageRoot)
        val guard = storageGuard(ctx, path)
        if (guard != null) return@install guard
        try {
            val platform = ctx.platform
                ?: return@install ToolResult.error("Installer is unavailable.")
            platform.installApk(path)
            ToolResult.ok("Installer opened for $path. The user has to tap Install.")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolResult.error(e.message ?: e.toString())
        }
    },
)
