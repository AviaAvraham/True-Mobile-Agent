// Kotlin - model/MemoryNotes.kt - durable note formatting helpers
package com.mobileagent.model

import java.time.LocalDateTime

object MemoryNotes {
    const val FILE_NAME = "memory.md"
    const val MAX_CHARS = 12_000

    private fun two(value: Int): String = value.toString().padStart(2, '0')

    /** `- YYYY-MM-DD HH:MM — note` */
    fun formatLine(note: String, now: LocalDateTime): String {
        val stamp = "${now.year}-${two(now.monthValue)}-${two(now.dayOfMonth)} " +
            "${two(now.hour)}:${two(now.minute)}"
        return "- $stamp \u2014 ${note.trim()}"
    }

    fun cap(text: String, maxChars: Int = MAX_CHARS): String =
        if (text.length > maxChars) text.substring(0, maxChars) else text

    /** Keeps the newest lines and drops the oldest until [line] fits. */
    fun appendTo(existing: String, line: String, maxChars: Int = MAX_CHARS): String {
        val lines = existing.split('\n')
            .filter { it.trim().isNotEmpty() }
            .toMutableList()
        while (lines.isNotEmpty() && "${lines.joinToString("\n")}\n$line".length > maxChars) {
            lines.removeAt(0)
        }
        return (lines + line).joinToString("\n")
    }

    fun splitLines(text: String): List<String> =
        if (text.isEmpty()) emptyList() else text.split('\n')
}
