// Kotlin - tools/ToolHelpers.kt - shared helpers ported from lib/core/tools.dart
package com.mobileagent.tools

import com.mobileagent.storage.MacroStore
import com.mobileagent.storage.MemoryStore
import com.mobileagent.storage.RoutineStore
import kotlinx.coroutines.CancellationException
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

// ---- text and format helpers ------------------------------------------------

/** Turns an HTML document into readable text. Ported from `htmlToText` in tools.dart. */
fun htmlToText(html: String): String {
    val scriptBlocks = Regex(
        """<(script|style|noscript|svg|head)[^>]*>.*?</\1>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    val breaks = Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE)
    val blockEnds = Regex(
        """</(p|div|li|tr|h[1-6]|section|article|header|footer)>""",
        RegexOption.IGNORE_CASE,
    )
    val listItems = Regex("""<li[^>]*>""", RegexOption.IGNORE_CASE)
    val tags = Regex("""<[^>]+>""")
    val numericEntity = Regex("""&#(\d+);""")

    val text = html
        .replace(scriptBlocks, " ")
        .replace(breaks, "\n")
        .replace(blockEnds, "\n")
        .replace(listItems, "\n- ")
        .replace(tags, " ")
        .replace("&nbsp;", " ")
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&apos;", "'")
        .replace("&mdash;", "—")
        .replace("&ndash;", "–")
        .replace(numericEntity, " ")
        .replace(Regex("""[ \t]+"""), " ")
        .replace(Regex("""\n[ ]+"""), "\n")
        .replace(Regex("""\n{3,}"""), "\n\n")
    return text.trim()
}

internal fun capText(text: String, limit: Int): String =
    if (text.length <= limit) {
        text
    } else {
        "${text.substring(0, limit)}\n[truncated, ${text.length} chars total]"
    }

internal fun humanSize(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024) {
        return String.format(Locale.US, if (kb < 10) "%.1f" else "%.0f", kb) + " KB"
    }
    val mb = kb / 1024.0
    if (mb < 1024) {
        return String.format(Locale.US, if (mb < 10) "%.1f" else "%.0f", mb) + " MB"
    }
    return String.format(Locale.US, "%.2f", mb / 1024.0) + " GB"
}

private val stampFormatter: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.US)

internal fun stamp(epochMillis: Long): String =
    stampFormatter.format(Instant.ofEpochMilli(epochMillis).atZone(ZoneId.systemDefault()))

internal fun extOf(path: String): String {
    val name = path.split('/').last()
    val dot = name.lastIndexOf('.')
    return if (dot < 0) "" else name.substring(dot + 1).lowercase()
}

internal fun looksBinary(bytes: ByteArray): Boolean {
    val limit = minOf(bytes.size, 512)
    for (i in 0 until limit) {
        if (bytes[i] == 0.toByte()) return true
    }
    return false
}

/** Splits on `\n`, keeping a trailing empty element like Dart's `split`. */
internal fun splitLinesKeepTrailing(text: String): List<String> {
    val out = ArrayList<String>()
    var start = 0
    for (i in text.indices) {
        if (text[i] == '\n') {
            out.add(text.substring(start, i))
            start = i + 1
        }
    }
    out.add(text.substring(start))
    return out
}

internal fun File.slashPath(): String = path.replace('\\', '/')

internal fun listFiles(dir: File): List<File>? = try {
    dir.listFiles()?.toList()
} catch (_: SecurityException) {
    null
}

// ---- skip rules and extension sets -----------------------------------------

private val skipDirs = setOf(
    ".git",
    "node_modules",
    ".gradle",
    ".thumbnails",
    "Android/data",
    "Android/obb",
    ".Trash",
    ".cache",
    "__pycache__",
)

internal fun skipName(name: String): Boolean =
    name.startsWith(".") || name == "Android" || skipDirs.contains(name)

internal val textExtensions: Set<String> = setOf(
    "txt", "md", "markdown", "json", "yaml", "yml", "xml", "csv", "log",
    "ini", "conf", "cfg", "kt", "kts", "java", "dart", "js", "jsx", "ts",
    "tsx", "py", "rb", "go", "rs", "c", "h", "cpp", "hpp", "cs", "php",
    "swift", "sh", "bash", "zsh", "gradle", "toml", "properties", "html",
    "htm", "css", "scss", "sql", "env", "gitignore", "plist", "srt", "vtt",
)

internal val imageExtensions: Set<String> = setOf(
    "jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif",
)

// ---- guards -----------------------------------------------------------------

/** Hard bound for side-effecting tools beyond the file tools. */
internal fun writeGuard(ctx: ToolContext): ToolResult? =
    if (ctx.canWrite) {
        null
    } else {
        ToolResult.error(
            "Writes are disabled. Ask the user to turn on \"Allow writes\" in " +
                "Settings > Behaviour before doing that.",
        )
    }

internal suspend fun storageGuard(ctx: ToolContext, path: String): ToolResult? {
    if (!isExternalPath(path)) return null
    val allowed = ctx.platform?.allFiles() ?: false
    if (allowed) return null
    return ToolResult.error(
        "No storage access yet. The user must grant \"All files access\" in Settings > Apps > " +
            "Mobile Agent > Special access. Path checked: $path",
    )
}

// ---- breadth-first walk -----------------------------------------------------

internal suspend fun walkFiles(
    root: File,
    maxDepth: Int = 8,
    isCancelled: () -> Boolean = { false },
    onEntity: suspend (File) -> Boolean,
) {
    val queue = ArrayDeque<Pair<File, Int>>()
    queue.addLast(root to 0)
    var visited = 0
    while (queue.isNotEmpty()) {
        if (isCancelled()) return
        val (current, depth) = queue.removeFirst()
        if (depth > maxDepth) continue
        val items = try {
            listFiles(current)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } ?: continue
        for (item in items) {
            visited++
            if (visited > 20000) return
            if (isCancelled()) return
            if (skipName(item.name)) continue
            val keepGoing = onEntity(item)
            if (!keepGoing) return
            if (item.isDirectory) queue.addLast(item to depth + 1)
        }
    }
}

// ---- store resolution -------------------------------------------------------

internal fun ToolContext.resolveMemory(fallback: MemoryStore? = null): MemoryStore? =
    memory ?: fallback ?: app?.let { MemoryStore(it.filesDir) }

internal fun ToolContext.resolveMacros(): MacroStore? =
    macros ?: app?.let { MacroStore(it.filesDir) }

internal fun ToolContext.resolveRoutines(): RoutineStore? =
    routines ?: app?.let { RoutineStore(it.filesDir) }

// ---- embedded APK build script (tools.dart _apkBuildScript) ------------------

internal val apkBuildScript: String = """
set -eu
PROJECT="${'$'}{1:?project dir}"
OUT_NAME="${'$'}{2:-app.apk}"
SDK="${'$'}HOME/android-sdk-lite"
cd "${'$'}PROJECT"

need() {
  command -v "${'$'}1" >/dev/null 2>&1 || { echo "missing: ${'$'}1  ->  pkg install ${'$'}2"; exit 3; }
}
need javac openjdk-17
need d8 d8
need aapt aapt
need apksigner apksigner
need zip zip
need curl curl
need unzip unzip

mkdir -p "${'$'}SDK"
if [ ! -f "${'$'}SDK/android.jar" ]; then
  echo "fetching android.jar once (about 60 MB)"
  curl -L --fail -o "${'$'}SDK/platform.zip" https://dl.google.com/android/repository/platform-34-ext7_r03.zip
  unzip -o -q "${'$'}SDK/platform.zip" -d "${'$'}SDK/platform"
  JAR=${'$'}(find "${'$'}SDK/platform" -name android.jar | head -n1)
  [ -n "${'$'}JAR" ] || { echo "android.jar missing from platform zip"; exit 4; }
  cp "${'$'}JAR" "${'$'}SDK/android.jar"
fi

rm -rf build/classes build/dex build/gen
mkdir -p build/classes build/dex build/gen
find src -name '*.java' > build/sources.txt
[ -s build/sources.txt ] || { echo "no .java files under src/"; exit 5; }

AAPT_GEN_ARGS="-f -M AndroidManifest.xml -I ${'$'}SDK/android.jar -J build/gen"
[ -d res ] && AAPT_GEN_ARGS="${'$'}AAPT_GEN_ARGS -S res"
[ -d assets ] && AAPT_GEN_ARGS="${'$'}AAPT_GEN_ARGS -A assets"
aapt package ${'$'}AAPT_GEN_ARGS -F build/app.unsigned.apk

find build/gen -name '*.java' >> build/sources.txt 2>/dev/null || true
javac -source 17 -target 17 -encoding UTF-8 -cp "${'$'}SDK/android.jar" -d build/classes @build/sources.txt
find build/classes -name '*.class' > build/classes.txt
d8 --lib "${'$'}SDK/android.jar" --output build/dex @build/classes.txt

( cd build && zip -q -u app.unsigned.apk dex/classes.dex )

if [ ! -f "${'$'}SDK/debug.keystore" ]; then
  keytool -genkeypair -keystore "${'$'}SDK/debug.keystore" -alias androiddebugkey \
    -storepass android -keypass android -dname "CN=Mobile Agent Debug" \
    -keyalg RSA -validity 10000 >/dev/null 2>&1
fi

apksigner sign --ks "${'$'}SDK/debug.keystore" --ks-pass pass:android --key-pass pass:android \
  --out "build/${'$'}OUT_NAME" build/app.unsigned.apk
cp "build/${'$'}OUT_NAME" "${'$'}PROJECT/${'$'}OUT_NAME"
echo "APK_PATH=${'$'}PROJECT/${'$'}OUT_NAME"
""".trimStart('\n')
