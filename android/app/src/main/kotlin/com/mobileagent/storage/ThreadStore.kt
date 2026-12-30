// Kotlin - storage/ThreadStore.kt - chat threads on disk
package com.mobileagent.storage

import com.mobileagent.model.ChatMessage
import com.mobileagent.model.ChatThread
import com.mobileagent.model.ChatThreadSerializer
import com.mobileagent.model.ThreadMeta
import com.mobileagent.model.asArrayOrNull
import com.mobileagent.model.asIntOrNull
import com.mobileagent.model.asLongOrNull
import com.mobileagent.model.asStringOrNull
import com.mobileagent.model.tolerantJson
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant

class ThreadStore(val dir: File) {
    private val ioLock = Any()

    fun file(id: String): File = File(dir, "$id.json")

    fun metaFile(id: String): File = File(dir, "$id.meta")

    fun list(): List<ThreadMeta> {
        if (!dir.exists()) return emptyList()
        val entries = dir.listFiles() ?: return emptyList()
        val metas = mutableListOf<ThreadMeta>()
        for (entity in entries) {
            if (!entity.isFile) continue
            val name = entity.name
            if (name.endsWith(".meta")) {
                val id = name.removeSuffix(".meta")
                if (metas.any { it.id == id }) continue
                try {
                    val json = tolerantJson.parseToJsonElement(entity.readText()).jsonObject
                    metas.add(
                        ThreadMeta(
                            id = json["id"].asStringOrNull()
                                ?: throw IllegalArgumentException("meta id missing"),
                            title = json["title"].asStringOrNull() ?: "Chat",
                            updatedAt = Instant.ofEpochMilli(
                                json["updatedAt"].asLongOrNull() ?: 0L,
                            ),
                            count = json["count"].asIntOrNull() ?: 0,
                        ),
                    )
                } catch (_: Exception) {
                    // Ignore a broken sidecar; a full read rebuilds it on next save.
                }
            } else if (name.endsWith(".json")) {
                val id = name.removeSuffix(".json")
                if (metas.any { it.id == id }) continue
                try {
                    val json = tolerantJson.parseToJsonElement(entity.readText()).jsonObject
                    metas.add(
                        ThreadMeta(
                            id = json["id"].asStringOrNull() ?: id,
                            title = json["title"].asStringOrNull() ?: "Chat",
                            updatedAt = Instant.ofEpochMilli(
                                json["updatedAt"].asLongOrNull() ?: 0L,
                            ),
                            count = json["messages"].asArrayOrNull()?.size ?: 0,
                        ),
                    )
                } catch (_: Exception) {
                    // Half-written or legacy thread: skip it.
                }
            }
        }
        metas.sortByDescending { it.updatedAt }
        return metas
    }

    fun load(id: String): ChatThread? {
        val target = file(id)
        if (!target.exists()) return null
        return try {
            tolerantJson.decodeFromString(ChatThreadSerializer, target.readText())
        } catch (_: Exception) {
            null
        }
    }

    fun save(thread: ChatThread) {
        thread.updatedAt = Instant.now()
        val diskMessages = forDisk(thread.messages)
        val payload = buildJsonObject {
            put("id", thread.id)
            put("title", thread.title)
            put("updatedAt", thread.updatedAt.toEpochMilli())
            put(
                "messages",
                buildJsonArray { diskMessages.forEach { add(it.toJsonObject()) } },
            )
        }
        val body = tolerantJson.encodeToString(JsonObject.serializer(), payload)
        val meta = tolerantJson.encodeToString(
            JsonObject.serializer(),
            buildJsonObject {
                put("id", thread.id)
                put("title", thread.title)
                put("updatedAt", thread.updatedAt.toEpochMilli())
                put("count", thread.messages.size)
            },
        )
        // Persists run from several IO threads (streamed output, cleanup,
        // stop). Serialize and use a per-call temp name so two saves can
        // never truncate/rename each other's tmp file into a torn history.
        synchronized(ioLock) {
            if (!dir.exists()) dir.mkdirs()
            atomicWrite(file(thread.id), body)
            atomicWrite(metaFile(thread.id), meta)
        }
    }

    private fun atomicWrite(target: File, text: String) {
        val tmp = File(dir, "${target.name}.${System.nanoTime()}.tmp")
        FileOutputStream(tmp).use { out ->
            out.write(text.toByteArray(Charsets.UTF_8))
            out.flush()
            out.fd.sync()
        }
        try {
            Files.move(
                tmp.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: Exception) {
            Files.move(
                tmp.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        }
    }

    fun delete(id: String) {
        synchronized(ioLock) {
            for (target in listOf(file(id), metaFile(id))) {
                if (target.exists()) target.delete()
            }
        }
    }

    /** Keeps files small without touching what is on screen: only the newest
     * images keep their pixels on disk. */
    private fun forDisk(messages: List<ChatMessage>): List<ChatMessage> {
        val copy = messages.toMutableList()
        var kept = 0
        for (i in copy.indices.reversed()) {
            val message = copy[i]
            if (message.images.isEmpty()) continue
            kept += message.images.size
            if (kept > KEEP_IMAGES) {
                copy[i] = message.copyWith(
                    images = emptyList(),
                    text = "${message.text}\n[image not stored]".trim(),
                )
            }
        }
        return copy
    }

    fun prune(keep: Int = PRUNE_KEEP) {
        val metas = list()
        for (meta in metas.drop(keep)) {
            delete(meta.id)
        }
    }

    companion object {
        const val PRUNE_KEEP = 40
        const val KEEP_IMAGES = 6

        fun open(filesDir: File): ThreadStore {
            val threads = File(filesDir, "threads")
            if (!threads.exists()) threads.mkdirs()
            return ThreadStore(threads)
        }
    }
}
