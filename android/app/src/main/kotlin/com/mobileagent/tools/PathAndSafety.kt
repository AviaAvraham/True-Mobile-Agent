// Kotlin - tools/PathAndSafety.kt - Phase 4a port of tools.dart path/safety helpers
package com.mobileagent.tools

import android.annotation.SuppressLint

/**
 * Resolves a model-supplied path against the shared-storage root. Accepts
 * `~`, `/sdcard`, `/storage/emulated/0` and relative paths; resolves `.`/`..`
 * and refuses to climb above the filesystem root or escape [root].
 */
@SuppressLint("SdCardPath")
fun resolvePath(raw: String, root: String): String {
    var path = raw.trim()
    if (path.isEmpty()) return root
    if (path == "~") return root
    if (path.startsWith("~/")) path = "$root/${path.substring(2)}"
    if (path == "/sdcard") path = root
    if (path.startsWith("/sdcard/")) path = "$root/${path.substring(8)}"
    if (path == "/storage/emulated/0") path = root
    if (path.startsWith("/storage/emulated/0/")) {
        path = "$root${path.substring(19)}"
    }
    // Windows drive-letter paths (host test runner) are already absolute.
    val drivePath = path.length > 2 && path[1] == ':'
    if (!drivePath && !path.startsWith("/")) path = "$root/$path"

    // Resolve . and .. explicitly, and refuse to climb above the filesystem root.
    val parts = ArrayList<String>()
    for (segment in path.split('/')) {
        if (segment.isEmpty() || segment == ".") continue
        if (segment == "..") {
            if (parts.isEmpty()) {
                throw IllegalArgumentException(
                    "Path escapes the filesystem root. Use an absolute path without \"..\".",
                )
            }
            parts.removeAt(parts.size - 1)
            continue
        }
        parts.add(segment)
    }
    val joined = parts.joinToString("/")
    val resolved = if (joined.length > 2 && joined[1] == ':') joined else "/$joined"
    // Confine every resolved path to the storage root. Without this, `..`
    // segments (or a plain absolute path) reach the app's own sandbox —
    // prefs hold provider keys and MCP tokens — and any other path this UID
    // can read. The model gets a clear error instead of a result.
    val normRoot = if (root.endsWith("/")) root.substring(0, root.length - 1) else root
    if (resolved != normRoot && !resolved.startsWith("$normRoot/")) {
        throw IllegalArgumentException(
            "Path is outside the shared-storage root ($root). Use a path under it.",
        )
    }
    return resolved
}

@SuppressLint("SdCardPath")
fun isExternalPath(path: String): Boolean =
    path.startsWith("/storage") ||
        path.startsWith("/sdcard") ||
        path.startsWith("/mnt")

private val dangerousCommandRules: List<Regex> = listOf(
    Regex("""\brm\s+(-[a-z]*[rf]|--recursive)"""),
    Regex("""\b(mkfs|mke2fs|wipefs)\b"""),
    Regex("""\bdd\s+.*\bof="""),
    Regex("""\bchmod\s+-r\s+777\s+/"""),
    Regex("""\b(pm|cmd)\s+(uninstall|clear|disable)\b"""),
    Regex("""\bam\s+force-stop\b"""),
    Regex("""\bsettings\s+put\s+secure\b"""),
    Regex("""\|\s*(ba|z|da|k)?sh\b"""),
    Regex("""\bfind\b.*-delete\b"""),
    Regex("""\bcontent\s+delete\b"""),
    Regex("""\btruncate\s+-s\s*0\b"""),
    Regex("""\b(reboot|shutdown|svc\s+power)\b"""),
    Regex("""(^|\s)(su|sudo)(\s|$)"""),
    Regex(""">\s*/dev/block"""),
    Regex(""">\s*/(system|vendor|product)\b"""),
)

/** Patterns that should still stop and ask, even in auto-run mode. */
fun isDangerousCommand(command: String): Boolean {
    val c = command.lowercase().replace(Regex("""\s+"""), " ")
    return dangerousCommandRules.any { it.containsMatchIn(c) }
}
