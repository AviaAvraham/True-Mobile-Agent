// Kotlin - tools/FileTools.kt - Phase 5a file tools (tools.dart 1080-1495)
package com.mobileagent.tools

import android.annotation.SuppressLint
import com.mobileagent.model.asBoolOrNull
import com.mobileagent.model.asDoubleOrNull
import com.mobileagent.model.asIntOrNull
import com.mobileagent.model.asLongOrNull
import com.mobileagent.model.asStringOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

internal fun listDirTool(): ToolDef = ToolDef(
    name = "list_dir",
    description = "List a directory on the phone. Start here instead of guessing paths. " +
        "Accepts absolute paths, ~ for the shared storage root, or a path relative to ~.",
    parameters = schemaObj(
        props = mapOf("path" to schemaStr("Directory path, default ~")),
    ),
    run = list@{ args, ctx ->
        val path = resolvePath(args["path"].asStringOrNull() ?: "~", ctx.storageRoot)
        val guard = storageGuard(ctx, path)
        if (guard != null) return@list guard
        val dir = File(path)
        if (!dir.isDirectory) {
            val parent = dir.parentFile ?: dir
            var siblings = "(parent missing)"
            try {
                if (parent.exists()) {
                    val entries = listFiles(parent) ?: emptyList()
                    siblings = entries.take(60).joinToString(", ") {
                        it.name + if (it.isDirectory) "/" else ""
                    }
                }
            } catch (_: Exception) {
            }
            return@list ToolResult.error(
                "Not a directory: $path\n" +
                    "Contents of ${parent.path}: $siblings\n" +
                    "Names are case-sensitive. Use list_dir(\"~\") to see the top level.",
            )
        }
        val items = try {
            listFiles(dir) ?: return@list ToolResult.error("Cannot read $path: null")
        } catch (e: SecurityException) {
            return@list ToolResult.error("Cannot read $path: ${e.message}")
        }
        if (items.isEmpty()) return@list ToolResult.ok("$path is empty.")
        val sorted = items.sortedWith(
            compareBy<File>({ if (it.isDirectory) 0 else 1 }, { it.name.lowercase() }),
        )
        val buffer = StringBuilder("$path (${sorted.size} entries)\n")
        for (item in sorted.take(400)) {
            if (item.isDirectory) {
                buffer.append("dir        ${item.name}/\n")
            } else {
                val size = item.length()
                buffer.append(
                    "${humanSize(size).padStart(9)}  ${stamp(item.lastModified())}  ${item.name}\n",
                )
            }
        }
        if (sorted.size > 400) {
            buffer.append("... ${sorted.size - 400} more entries, narrow the path\n")
        }
        ToolResult.ok(capText(buffer.toString(), 12000))
    },
)

internal fun readFileTool(): ToolDef = ToolDef(
    name = "read_file",
    description = "Read a text file. Returns numbered lines. Use offset/limit for big files.",
    parameters = schemaObj(
        props = mapOf(
            "path" to schemaStr("File path"),
            "offset" to schemaInt("First line, 1-based", min = 1),
            "limit" to schemaInt("How many lines, default 400, max 2000", min = 1, max = 2000),
        ),
        required = listOf("path"),
    ),
    run = read@{ args, ctx ->
        val path = resolvePath(args["path"].asStringOrNull() ?: "", ctx.storageRoot)
        val guard = storageGuard(ctx, path)
        if (guard != null) return@read guard
        val file = File(path)
        if (!file.exists() || file.isDirectory) {
            return@read ToolResult.error("No such file: $path")
        }
        val size = file.length()
        if (size > 8L * 1024 * 1024) {
            return@read ToolResult.error(
                "File is ${humanSize(size)}, too large to read. Use grep_files.",
            )
        }
        val bytes = try {
            file.readBytes()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            return@read ToolResult.error("Cannot read $path: ${e.message}")
        }
        if (looksBinary(bytes)) {
            if (imageExtensions.contains(extOf(path))) {
                return@read ToolResult.error("That is an image. Use view_image to look at it.")
            }
            return@read ToolResult.error("Binary file (${humanSize(size)}). Not text.")
        }
        val lines = splitLinesKeepTrailing(String(bytes, Charsets.UTF_8))
        val offset = (args.optInt("offset") ?: 1).coerceIn(1, lines.size + 1)
        val limit = (args.optInt("limit") ?: 400).coerceIn(1, 2000)
        val slice = lines.drop(offset - 1).take(limit)
        val buffer = StringBuilder(
            "$path — ${lines.size} lines, ${humanSize(size)}\n",
        )
        for (i in slice.indices) {
            val number = (offset + i).toString().padStart(5, ' ')
            buffer.append("$number| ${slice[i]}\n")
        }
        if (offset - 1 + slice.size < lines.size) {
            buffer.append("... ${lines.size - (offset - 1 + slice.size)} more lines\n")
        }
        ToolResult.ok(capText(buffer.toString(), 16000))
    },
)

internal fun writeFileTool(): ToolDef = ToolDef(
    name = "write_file",
    description = "Create or overwrite a text file. Creates parent folders. " +
        "Set append to true to add at the end.",
    destructive = true,
    parameters = schemaObj(
        props = mapOf(
            "path" to schemaStr("File path"),
            "content" to schemaStr("Full text to write"),
            "append" to schemaBool("Append instead of overwrite"),
        ),
        required = listOf("path", "content"),
    ),
    run = write@{ args, ctx ->
        if (!ctx.canWrite) {
            return@write ToolResult.error(
                "Writes are off. Turn on \"Allow writes\" in Settings.",
            )
        }
        val path = resolvePath(args["path"].asStringOrNull() ?: "", ctx.storageRoot)
        val guard = storageGuard(ctx, path)
        if (guard != null) return@write guard
        val content = args["content"].asStringOrNull() ?: ""
        if (content.length > 200000) {
            return@write ToolResult.error("Content too large (${content.length} chars).")
        }
        val append = args["append"].asBoolOrNull() ?: false
        val file = File(path)
        val exists = file.exists()
        if (exists) {
            val ok = ctx.ask(
                if (append) "Append to file?" else "Overwrite file?",
                "$path\n\n${humanSize(content.length.toLong())}",
            )
            if (!ok) {
                return@write ToolResult.ok("Cancelled by the user. Nothing was changed.")
            }
            if (ctx.isCancelled()) {
                return@write ToolResult.ok("Run cancelled. Nothing was changed.")
            }
        }
        try {
            file.parentFile?.mkdirs()
            FileOutputStream(file, append).use { out ->
                out.write(content.toByteArray(Charsets.UTF_8))
            }
        } catch (e: IOException) {
            return@write ToolResult.error("Write failed: ${e.message}")
        } catch (e: SecurityException) {
            return@write ToolResult.error("Write failed: ${e.message}")
        }
        ToolResult.ok(
            "${if (append) "Appended" else "Wrote"} ${content.length} chars to $path",
        )
    },
)

internal fun makeDirTool(): ToolDef = ToolDef(
    name = "make_dir",
    description = "Create a directory (recursively).",
    parameters = schemaObj(
        props = mapOf("path" to schemaStr("Directory path")),
        required = listOf("path"),
    ),
    run = mkdir@{ args, ctx ->
        if (!ctx.canWrite) {
            return@mkdir ToolResult.error("Writes are off in Settings.")
        }
        val path = resolvePath(args["path"].asStringOrNull() ?: "", ctx.storageRoot)
        val guard = storageGuard(ctx, path)
        if (guard != null) return@mkdir guard
        try {
            val dir = File(path)
            if (!dir.mkdirs() && !dir.isDirectory) {
                throw IOException("could not create directory")
            }
            return@mkdir ToolResult.ok("Created $path")
        } catch (e: IOException) {
            return@mkdir ToolResult.error("mkdir failed: ${e.message}")
        } catch (e: SecurityException) {
            return@mkdir ToolResult.error("mkdir failed: ${e.message}")
        }
    },
)

@SuppressLint("SdCardPath")
internal fun deletePathTool(): ToolDef = ToolDef(
    name = "delete_path",
    description = "Delete a file or a folder (folders are deleted recursively). " +
        "Always asks the user in the app.",
    destructive = true,
    parameters = schemaObj(
        props = mapOf("path" to schemaStr("Path to delete")),
        required = listOf("path"),
    ),
    run = delete@{ args, ctx ->
        if (!ctx.canWrite) {
            return@delete ToolResult.error("Writes are off in Settings.")
        }
        val path: String = try {
            resolvePath(args["path"].asStringOrNull() ?: "", ctx.storageRoot)
        } catch (e: IllegalArgumentException) {
            return@delete ToolResult.error(e.message ?: "Invalid path")
        }
        val guard = storageGuard(ctx, path)
        if (guard != null) return@delete guard
        val file = File(path)
        if (!file.exists()) {
            return@delete ToolResult.error("Nothing to delete at $path")
        }
        val depth = path.split('/').count { it.isNotEmpty() }
        val protected = setOf(
            "/",
            "/storage",
            "/storage/emulated",
            "/storage/emulated/0",
            "/mnt",
            "/mnt/sdcard",
            "/mnt/media_rw",
            "/sdcard",
        )
        if (protected.contains(path) || path == ctx.storageRoot || depth < 2) {
            return@delete ToolResult.error(
                "Refusing to delete $path: that is a storage root or too close to it.",
            )
        }
        if (ctx.settings.confirmDestructive) {
            val ok = ctx.ask("Delete permanently?", path)
            if (!ok) {
                return@delete ToolResult.ok("Cancelled by the user. Nothing was deleted.")
            }
            if (ctx.isCancelled()) {
                return@delete ToolResult.ok("Run cancelled. Nothing was deleted.")
            }
        }
        try {
            val deleted = if (file.isDirectory) file.deleteRecursively() else file.delete()
            if (!deleted) throw IOException("could not delete")
        } catch (e: IOException) {
            return@delete ToolResult.error("Delete failed: ${e.message}")
        } catch (e: SecurityException) {
            return@delete ToolResult.error("Delete failed: ${e.message}")
        }
        ToolResult.ok("Deleted $path")
    },
)

internal fun movePathTool(): ToolDef = ToolDef(
    name = "move_path",
    description = "Move or rename a file or folder.",
    destructive = true,
    parameters = schemaObj(
        props = mapOf(
            "from" to schemaStr("Source path"),
            "to" to schemaStr("Destination path"),
        ),
        required = listOf("from", "to"),
    ),
    run = move@{ args, ctx ->
        if (!ctx.canWrite) {
            return@move ToolResult.error("Writes are off in Settings.")
        }
        val from = resolvePath(args["from"].asStringOrNull() ?: "", ctx.storageRoot)
        val to = resolvePath(args["to"].asStringOrNull() ?: "", ctx.storageRoot)
        for (path in listOf(from, to)) {
            val guard = storageGuard(ctx, path)
            if (guard != null) return@move guard
        }
        val source = File(from)
        if (!source.exists()) {
            return@move ToolResult.error("Missing: $from")
        }
        val target = File(to)
        if (target.exists()) {
            return@move ToolResult.error("$to already exists. Delete or rename it first.")
        }
        if (ctx.settings.confirmDestructive) {
            val ok = ctx.ask("Move?", "$from\n→ $to")
            if (!ok) return@move ToolResult.ok("Cancelled by the user.")
            if (ctx.isCancelled()) {
                return@move ToolResult.ok("Run cancelled. Nothing was moved.")
            }
        }
        try {
            target.parentFile?.mkdirs()
            if (!source.renameTo(target)) {
                val cross = try {
                    val a = java.nio.file.Files.getFileStore(source.toPath())
                    val b = java.nio.file.Files.getFileStore(target.toPath())
                    a != b
                } catch (_: Exception) {
                    false
                }
                if (cross) {
                    return@move ToolResult.error(
                        "Cross-device move: read the file and write it to the new path instead.",
                    )
                }
                throw IOException("could not rename $from")
            }
        } catch (e: IOException) {
            return@move ToolResult.error("Move failed: ${e.message}")
        } catch (e: SecurityException) {
            return@move ToolResult.error("Move failed: ${e.message}")
        }
        ToolResult.ok("Moved to $to")
    },
)

internal fun statPathTool(): ToolDef = ToolDef(
    name = "stat_path",
    description = "Get type, size, modified time and guessed mime type for a path.",
    parameters = schemaObj(
        props = mapOf("path" to schemaStr("Path")),
        required = listOf("path"),
    ),
    run = stat@{ args, ctx ->
        val path = resolvePath(args["path"].asStringOrNull() ?: "", ctx.storageRoot)
        val guard = storageGuard(ctx, path)
        if (guard != null) return@stat guard
        val file = File(path)
        if (file.isDirectory) {
            val count = listFiles(file)?.size ?: 0
            return@stat ToolResult.ok("dir  $path  ($count entries)")
        }
        if (!file.exists()) {
            return@stat ToolResult.error("Does not exist: $path")
        }
        val size = file.length()
        val ext = extOf(path)
        return@stat ToolResult.ok(
            "file  $path\nsize: $size (${humanSize(size)})\n" +
                "modified: ${stamp(file.lastModified())}\n" +
                "extension: ${if (ext.isEmpty()) "none" else ext}",
        )
    },
)

internal fun searchFilesTool(): ToolDef = ToolDef(
    name = "search_files",
    description = "Find files by name (case-insensitive substring) under a folder.",
    parameters = schemaObj(
        props = mapOf(
            "query" to schemaStr("Part of the file name"),
            "root" to schemaStr("Folder to search, default ~"),
            "max_results" to schemaInt("Default 60, max 200", min = 1, max = 200),
        ),
        required = listOf("query"),
    ),
    run = search@{ args, ctx ->
        val query = (args["query"].asStringOrNull() ?: "").lowercase()
        val root = resolvePath(args["root"].asStringOrNull() ?: "~", ctx.storageRoot)
        val maxResults = (args["max_results"].asDoubleOrNull()?.toInt() ?: 60).coerceIn(1, 200)
        val guard = storageGuard(ctx, root)
        if (guard != null) return@search guard
        val rootFile = File(root)
        if (!rootFile.isDirectory) {
            return@search ToolResult.error("No such folder: $root")
        }
        val found = mutableListOf<String>()
        walkFiles(rootFile, maxDepth = 8, isCancelled = ctx.isCancelled) { item ->
            val name = item.name.lowercase()
            if (name.contains(query)) {
                if (item.isDirectory) {
                    found.add("${item.slashPath()}/")
                } else {
                    found.add("${item.slashPath()}  (${humanSize(item.length())})")
                }
            }
            found.size < maxResults
        }
        if (found.isEmpty()) {
            return@search ToolResult.ok("No match for \"$query\" under $root")
        }
        ToolResult.ok(capText("${found.size} matches under $root\n${found.joinToString("\n")}", 12000))
    },
)

internal fun grepFilesTool(): ToolDef = ToolDef(
    name = "grep_files",
    description = "Search text inside files (regex, case-insensitive) under a folder.",
    parameters = schemaObj(
        props = mapOf(
            "pattern" to schemaStr("Regex or literal text"),
            "root" to schemaStr("Folder to search, default ~"),
            "max_results" to schemaInt("Default 60, max 200", min = 1, max = 200),
        ),
        required = listOf("pattern"),
    ),
    run = grep@{ args, ctx ->
        val patternText = args["pattern"].asStringOrNull() ?: ""
        val root = resolvePath(args["root"].asStringOrNull() ?: "~", ctx.storageRoot)
        val maxResults = (args["max_results"].asDoubleOrNull()?.toInt() ?: 60).coerceIn(1, 200)
        val guard = storageGuard(ctx, root)
        if (guard != null) return@grep guard
        val regex = try {
            Regex(patternText, RegexOption.IGNORE_CASE)
        } catch (e: Exception) {
            return@grep ToolResult.error("Bad regex: $e")
        }
        val hits = mutableListOf<String>()
        walkFiles(File(root), maxDepth = 8, isCancelled = ctx.isCancelled) { item ->
            if (!textExtensions.contains(extOf(item.name))) return@walkFiles true
            if (!item.isFile) return@walkFiles true
            if (item.length() > 2L * 1024 * 1024) return@walkFiles true
            val text = try {
                String(item.readBytes(), Charsets.UTF_8)
            } catch (_: Exception) {
                return@walkFiles true
            }
            val lines = splitLinesKeepTrailing(text)
            for (i in lines.indices) {
                if (regex.containsMatchIn(lines[i])) {
                    val line = lines[i]
                    val preview = if (line.length > 160) "${line.substring(0, 160)}..." else line
                    hits.add("${item.slashPath()}:${i + 1}: ${preview.trim()}")
                    if (hits.size >= maxResults) return@walkFiles false
                }
            }
            true
        }
        if (hits.isEmpty()) {
            return@grep ToolResult.ok("No matches for \"$patternText\" under $root")
        }
        ToolResult.ok(capText(hits.joinToString("\n"), 14000))
    },
)

internal fun JsonObject.optInt(name: String): Int? =
    this[name].asDoubleOrNull()?.toInt() ?: this[name].asIntOrNull()

internal fun JsonObject.optLong(name: String): Long? =
    this[name].asDoubleOrNull()?.toLong() ?: this[name].asLongOrNull()
