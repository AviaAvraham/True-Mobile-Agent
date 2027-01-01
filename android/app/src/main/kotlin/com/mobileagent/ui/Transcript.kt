// Kotlin - ui/Transcript.kt - pure transcript/activity helpers (JVM-testable)
// Ported 1:1 from lib/ui/widgets.dart + chat_screen.dart helpers.
package com.mobileagent.ui

import com.mobileagent.model.ChatMessage
import com.mobileagent.model.Role
import com.mobileagent.model.commandPreviewLines
import com.mobileagent.model.commandTitleFromArgs
import com.mobileagent.model.isRunningText
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.math.roundToLong

/** What one row of the turn-summary panel represents. */
enum class TurnActivityKind { TOOL, COMMAND, THOUGHT }

/**
 * One row of the turn-summary panel: a tool call, a shell command or a
 * reasoning block. Failed calls keep their row and say so.
 */
data class TurnActivity(
    val kind: TurnActivityKind,
    val message: ChatMessage,
    /** Parsed command line for shell executions, when the arguments carry it. */
    val command: String? = null,
) {
    val failed: Boolean get() = message.isError

    val running: Boolean
        get() = when (kind) {
            TurnActivityKind.THOUGHT -> message.streaming
            else -> isRunningText(message.text)
        }

    val kindLabel: String
        get() = when (kind) {
            TurnActivityKind.TOOL -> "Tool"
            TurnActivityKind.COMMAND -> "Command"
            TurnActivityKind.THOUGHT -> "Thought"
        }

    /** Row heading: the command's short title when its arguments carried one,
     * else the generic kind label. */
    val heading: String
        get() = when (kind) {
            TurnActivityKind.COMMAND -> commandTitleFromArgs(message.toolArgs) ?: kindLabel
            else -> kindLabel
        }

    /** One-line preview, pre-truncated at a fixed character budget. */
    val preview: String get() = budget(previewText)

    private val previewText: String
        get() = when (kind) {
            TurnActivityKind.COMMAND -> {
                val cmd = command
                if (!cmd.isNullOrEmpty()) cmd else oneLine(message.toolArgs ?: "")
            }
            TurnActivityKind.TOOL -> {
                val args = oneLine(message.toolArgs ?: "")
                val clean = if (args.isEmpty() || args == "{}") "" else " $args"
                "${message.toolName ?: "tool"}$clean"
            }
            TurnActivityKind.THOUGHT -> oneLine(message.reasoning.split('\n').first())
        }
}

internal fun budget(text: String, limit: Int = 64): String {
    val line = text.trim()
    if (line.length <= limit) return line
    return "${line.substring(0, limit)}…"
}

internal fun oneLine(text: String): String = text.replace(Regex("\\s+"), " ").trim()

internal fun commandFromArgs(args: String?): String? {
    if (args.isNullOrBlank()) return null
    return try {
        val decoded = Json.parseToJsonElement(args)
        val obj = decoded as? JsonObject ?: return null
        val command = (obj["command"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (command != null && command.trim().isNotEmpty()) command.trim() else null
    } catch (_: Exception) {
        null
    }
}

internal const val BACKGROUND_COMMAND_PREFIX = "[background command]"

/** True when an assistant message is an app-generated note rather than model prose. */
fun isAppNoteMessage(m: ChatMessage): Boolean =
    m.role == Role.ASSISTANT && m.text.startsWith(BACKGROUND_COMMAND_PREFIX)

/** One entry in the flat transcript. */
enum class TranscriptEntryKind { USER, BODY, THINKING, TOOLS }

data class TranscriptEntry(
    val kind: TranscriptEntryKind,
    val message: ChatMessage?,
    val tools: List<ChatMessage> = emptyList(),
    /** Last body segment of its turn: usage line and turn-level actions live there. */
    val isLastBodyOfTurn: Boolean = false,
    /** Combined user-facing assistant text across the turn (populated on [isLastBodyOfTurn]). */
    val turnText: String = message?.text.orEmpty(),
) {
    /** Stable list key: first message of the entry. */
    val id: String get() = if (kind == TranscriptEntryKind.TOOLS) tools.first().id else message!!.id
}

private fun entryHasBody(m: ChatMessage): Boolean =
    m.text.isNotEmpty() || m.streaming || m.images.isNotEmpty()

/**
 * Flattens a transcript into chronological entries. Consecutive tool results
 * collapse into one tools entry; an assistant message's reasoning becomes its
 * own thinking entry just before its body. System messages render nowhere.
 */
fun splitTranscript(messages: List<ChatMessage>): List<TranscriptEntry> {
    val turnTextByLastId = HashMap<String, String>()
    var candidate: String? = null
    val segments = ArrayList<String>()
    fun closeTurn() {
        val lastId = candidate
        if (lastId != null) {
            turnTextByLastId[lastId] = when (segments.size) {
                0 -> ""
                1 -> segments[0]
                else -> segments.joinToString("\n\n") { it.trim() }
            }
        }
        candidate = null
        segments.clear()
    }

    for (m in messages) {
        if (m.role == Role.USER) {
            closeTurn()
        } else if (m.role == Role.ASSISTANT && entryHasBody(m) && !isAppNoteMessage(m)) {
            candidate = m.id
            if (m.text.trim().isNotEmpty()) {
                segments.add(m.text)
            }
        }
    }
    closeTurn()

    val entries = ArrayList<TranscriptEntry>()
    val pending = ArrayList<ChatMessage>()
    fun flushTools() {
        if (pending.isEmpty()) return
        entries.add(
            TranscriptEntry(
                kind = TranscriptEntryKind.TOOLS,
                message = null,
                tools = pending.toList(),
            ),
        )
        pending.clear()
    }

    for (m in messages) {
        when (m.role) {
            Role.SYSTEM -> {}
            Role.USER -> {
                flushTools()
                entries.add(TranscriptEntry(TranscriptEntryKind.USER, m))
            }
            Role.ASSISTANT -> {
                if (m.reasoning.trim().isNotEmpty()) {
                    flushTools()
                    entries.add(TranscriptEntry(TranscriptEntryKind.THINKING, m))
                }
                if (entryHasBody(m)) {
                    flushTools()
                    val lastTurnText = turnTextByLastId[m.id]
                    entries.add(
                        TranscriptEntry(
                            kind = TranscriptEntryKind.BODY,
                            message = m,
                            isLastBodyOfTurn = lastTurnText != null,
                            turnText = lastTurnText ?: m.text,
                        ),
                    )
                }
            }
            Role.TOOL -> pending.add(m)
        }
    }
    flushTools()
    return entries
}

/** Panel rows for one run of consecutive tool calls. */
fun toolActivities(calls: List<ChatMessage>): List<TurnActivity> = calls.map { message ->
    val isCommand = message.toolName == "run_command"
    TurnActivity(
        kind = if (isCommand) TurnActivityKind.COMMAND else TurnActivityKind.TOOL,
        message = message,
        command = if (isCommand) commandFromArgs(message.toolArgs) else null,
    )
}

private fun count(n: Int, one: String, many: String): String =
    if (n == 1) "1 $one" else "$n $many"

/** Compact token count: `999`, `4.2k`, `1.3M`. */
fun formatTokens(count: Int): String {
    if (count < 1000) return if (count < 0) "0" else count.toString()
    if (count < 1_000_000) return "${compactNumber(count / 1000.0)}k"
    return "${compactNumber(count / 1_000_000.0)}M"
}

/** One decimal at most, and never a trailing `.0`: `4.2`, `12`, `1.3`. */
private fun compactNumber(value: Double): String {
    val rounded = (value * 10).roundToLong() / 10.0
    return if (rounded == rounded.roundToLong().toDouble()) {
        rounded.roundToLong().toString()
    } else {
        String.format(java.util.Locale.US, "%.1f", rounded)
    }
}

/** Collapsed line for one run of tool calls: `5 commands`,
 * `1 command, 1 tool`, plus `· 1 failed` when any failed. */
fun toolGroupLine(tools: Int = 0, commands: Int = 0, failed: Int = 0): String {
    val parts = ArrayList<String>()
    if (commands > 0) parts.add(count(commands, "command", "commands"))
    if (tools > 0) parts.add(count(tools, "tool", "tools"))
    if (parts.isEmpty()) return ""
    val base = parts.joinToString(", ")
    return if (failed > 0) "$base · $failed failed" else base
}

/** Removes the live marker line from a streamed row's text; the sentinel
 * itself stays in [ChatMessage.text] — only what is rendered is stripped. */
fun stripLiveMarker(text: String): String {
    if (!isRunningText(text)) return text
    val lines = text.split('\n')
    return if (lines.size <= 1) "" else lines.subList(1, lines.size).joinToString("\n")
}

/** Newest output line of a live command row, marker stripped and trailing
 * blanks dropped. Null before any output. */
fun lastOutputLine(text: String): String? =
    commandPreviewLines(text, 1).firstOrNull()

/** A cheap revision of visible transcript content. Streaming changes increase
 * it; status-only rebuilds do not, so they cannot trigger auto-follow. */
fun transcriptContentSize(messages: List<ChatMessage>): Int {
    var size = messages.size
    for (message in messages) {
        size += message.text.length + message.reasoning.length
        size += message.toolArgs?.length ?: 0
        for (call in message.toolCalls) size += call.arguments.length
    }
    return size
}

/** ModelChip short label: last path segment, ellipsized at 22 chars. */
fun modelChipLabel(model: String): String {
    val short = if (model.contains('/')) model.substringAfterLast('/') else model
    return if (short.length <= 22) short else "${short.substring(0, 21)}…"
}

/** Relative age for the thread picker (`now`, `4m ago`, `2h ago`, `3d ago`). */
fun relativeAge(millis: Long): String {
    val diff = millis.coerceAtLeast(0)
    val minutes = diff / 60_000
    if (minutes < 1) return "now"
    if (minutes < 60) return "${minutes}m ago"
    val hours = diff / 3_600_000
    if (hours < 24) return "${hours}h ago"
    return "${diff / 86_400_000}d ago"
}
