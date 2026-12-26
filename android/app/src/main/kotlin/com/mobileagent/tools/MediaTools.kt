// Kotlin - tools/MediaTools.kt - Phase 5a media tools (tools.dart 1496-1564)
package com.mobileagent.tools

import com.mobileagent.model.Attachment
import com.mobileagent.model.asStringOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject

internal fun listMediaTool(): ToolDef = ToolDef(
    name = "list_media",
    description = "List recent photos, videos or audio from the gallery (newest first). " +
        "Returns content:// URIs that view_image accepts.",
    parameters = schemaObj(
        props = mapOf(
            "kind" to schemaEnum("Media type", listOf("image", "video", "audio")),
            "limit" to schemaInt("Default 40, max 200", min = 1, max = 200),
        ),
    ),
    run = media@{ args, ctx ->
        val kind = args["kind"].asStringOrNull() ?: "image"
        val limit = (args.optInt("limit") ?: 40).coerceIn(1, 200)
        try {
            val platform = ctx.platform
                ?: return@media ToolResult.error("Media is unavailable.")
            val items = platform.media(kind, limit)
            if (items.isEmpty()) {
                return@media ToolResult.ok("No $kind items in the gallery.")
            }
            val buffer = StringBuilder("${items.size} $kind items (newest first)\n")
            for (item in items) {
                val date = (item["date"] as? Number)?.toLong() ?: 0L
                val size = (item["size"] as? Number)?.toLong() ?: 0L
                buffer.append(
                    "${stamp(date)}  ${humanSize(size).padStart(9)}  " +
                        "${item["name"]}  album=${item["album"]}  ${item["uri"]}\n",
                )
            }
            ToolResult.ok(capText(buffer.toString(), 14000))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolResult.error(e.message ?: e.toString())
        }
    },
)

internal fun viewImageTool(): ToolDef = ToolDef(
    name = "view_image",
    description = "Look at an image: a file path or a content:// URI from list_media. " +
        "The image is attached to the conversation so you can actually see it.",
    parameters = schemaObj(
        props = mapOf("path" to schemaStr("File path or content:// URI")),
        required = listOf("path"),
    ),
    run = view@{ args, ctx ->
        if (!ctx.settings.vision) {
            return@view ToolResult.error(
                "The selected model is marked as text-only, so images are not sent. " +
                    "Switch to a vision model in Settings and turn on \"Model sees images\".",
            )
        }
        val raw = args["path"].asStringOrNull() ?: ""
        val path = if (raw.startsWith("content://")) raw else resolvePath(raw, ctx.storageRoot)
        if (!raw.startsWith("content://")) {
            val guard = storageGuard(ctx, path)
            if (guard != null) return@view guard
        }
        try {
            val platform = ctx.platform
                ?: return@view ToolResult.error("Could not read image: $path")
            val encoded = platform.encodeImage(path)
            val base64 = encoded["base64"] as? String ?: ""
            if (base64.isEmpty()) {
                return@view ToolResult.error("Could not read image: $path")
            }
            return@view ToolResult(
                "Attached: $path (${encoded["width"]}x${encoded["height"]}, " +
                    "sent at ${encoded["scaledWidth"]}x${encoded["scaledHeight"]}). Look at the image.",
                images = listOf(Attachment(base64 = base64, label = path.split('/').last())),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return@view ToolResult.error(e.message ?: e.toString())
        }
    },
)
