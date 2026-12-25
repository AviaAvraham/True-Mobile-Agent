// Kotlin - tools/CommandResult.kt - Phase 4b port of formatCommandResult (tools.dart)
package com.mobileagent.tools

/** Formats a Termux job result map for a transcript row; keys and order match
 * `formatCommandResult` in tools.dart. */
fun formatCommandResult(result: Map<String, Any?>): String {
    val out = StringBuilder()
    val error = (result["error"] as? String ?: "").trim()
    val exitCode = result["exit_code"]
    val stdout = (result["stdout"] as? String ?: "").trim()
    val stderr = (result["stderr"] as? String ?: "").trim()
    if (exitCode != null) out.append("exit: ").append(exitCode).append('\n')
    if (error.isNotEmpty()) {
        out.append("error:\n").append(error).append('\n')
    }
    if (stdout.isNotEmpty()) {
        out.append("stdout:\n").append(stdout).append('\n')
    }
    if (stderr.isNotEmpty()) {
        out.append("stderr:\n").append(stderr).append('\n')
    }
    if (result["truncated"] == true) {
        out.append("[output truncated by Termux]\n")
    }
    return out.toString()
}

/** [formatCommandResult] wrapped as a tool result: an error unless Termux
 * reported `ok`. */
fun commandToolResult(result: Map<String, Any?>): ToolResult {
    val formatted = capText(formatCommandResult(result), 12000)
    return if (result["ok"] == true) ToolResult.ok(formatted) else ToolResult(formatted, isError = true)
}
