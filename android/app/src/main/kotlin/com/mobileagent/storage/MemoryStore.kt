// Kotlin - storage/MemoryStore.kt - durable notes the agent keeps
package com.mobileagent.storage

import com.mobileagent.model.MemoryNotes
import java.io.File
import java.time.LocalDateTime

class MemoryStore(
    private val dir: File,
    private val now: () -> LocalDateTime = { LocalDateTime.now() },
) {
    fun file(): File = File(dir, MemoryNotes.FILE_NAME)

    fun read(): String {
        return try {
            val target = file()
            if (!target.exists()) return ""
            MemoryNotes.cap(target.readText())
        } catch (_: Exception) {
            ""
        }
    }

    fun write(text: String) {
        val target = file()
        target.parentFile?.mkdirs()
        target.writeText(MemoryNotes.cap(text))
    }

    fun append(note: String): String {
        val existing = read()
        val line = MemoryNotes.formatLine(note, now())
        write(MemoryNotes.appendTo(existing, line))
        return line
    }

    /** Removes every line containing [needle]. Returns how many went. */
    fun remove(needle: String): Int {
        val existing = read()
        if (existing.isEmpty()) return 0
        val lower = needle.lowercase()
        val kept = mutableListOf<String>()
        var removed = 0
        for (line in existing.split('\n')) {
            if (line.lowercase().contains(lower)) {
                removed++
                continue
            }
            kept.add(line)
        }
        if (removed > 0) write(kept.joinToString("\n"))
        return removed
    }

    companion object {
        const val FILE_NAME = MemoryNotes.FILE_NAME
        const val MAX_CHARS = MemoryNotes.MAX_CHARS
    }
}
