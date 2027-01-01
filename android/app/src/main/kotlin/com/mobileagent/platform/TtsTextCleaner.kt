// Kotlin - platform/TtsTextCleaner.kt - markdown-to-speech text cleaner and sentence splitter
package com.mobileagent.platform

import java.text.BreakIterator
import java.util.Locale

private const val DEFAULT_MAX_CHUNK_CHARS = 320
private const val CODE_BLOCK_SPOKEN = "Code block."

private val HTML_COMMENT_REGEX = Regex("""<!--[\s\S]*?-->""")
private val FENCED_BLOCK_REGEX = Regex("""(?m)^[ \t]*(`{3,}|~{3,})[^\n]*\n[\s\S]*?(?:^[ \t]*\1[ \t]*$|\z)""")
private val IMAGE_LINK_REGEX = Regex("""!\[([^\]]*)]\([^)]*\)""")
private val MARKDOWN_LINK_REGEX = Regex("""\[([^\]]+)]\(([^)]*)\)""")
private val BARE_URL_REGEX = Regex("""https?://([^\s/()<>]+)(/[^\s<>]*?)?(?=([.,;:!?)}\]"']*)\s|([.,;:!?)}\]"']*)$)""")
private val INLINE_CODE_REGEX = Regex("""`([^`\n]+)`""")
private val HEADING_LINE_REGEX = Regex("""^[ \t]*#{1,6}[ \t]+(.+?)[ \t]*#*[ \t]*$""")
private val HR_LINE_REGEX = Regex("""^[ \t]*(?:[-*_][ \t]*){3,}$""")
private val TABLE_SEP_LINE_REGEX = Regex("""^[ \t]*\|?(?:[ \t]*:?-+:?[ \t]*\|)+[ \t]*:?-+:?[ \t]*\|?[ \t]*$""")
private val BLOCKQUOTE_PREFIX_REGEX = Regex("""^(?:[ \t]*>[ \t]?)+""")
private val TASK_LIST_PREFIX_REGEX = Regex("""^[ \t]*[-*+][ \t]+\[[ xX]][ \t]+""")
private val BULLET_LIST_PREFIX_REGEX = Regex("""^[ \t]*[-*+][ \t]+""")
private val BOLD_ASTERISK_REGEX = Regex("""\*\*(.+?)\*\*""")
private val BOLD_UNDERSCORE_REGEX = Regex("""(?<!\w)__(.+?)__(?!\w)""")
private val ITALIC_ASTERISK_REGEX = Regex("""(?<!\*)\*([^*\n]+)\*(?!\*)""")
private val ITALIC_UNDERSCORE_REGEX = Regex("""(?<!\w)_([^_\n]+)_(?!\w)""")
private val STRIKE_REGEX = Regex("""~~(.+?)~~""")
private val MULTI_SPACE_REGEX = Regex("""[ \t]{2,}""")

/**
 * True when an assistant transcript message holds user-facing prose rather
 * than an app-generated system note (e.g. `[background command] ...`).
 */
fun isSpeakableAssistantText(text: String): Boolean {
    val trimmed = text.trim()
    return trimmed.isNotEmpty() && !trimmed.startsWith("[background command]")
}

private val AUDIO_EXIT_PHRASES = setOf(
    "stop",
    "stop listening",
    "stop audio",
    "stop audio mode",
    "exit",
    "exit audio",
    "exit audio mode",
    "quit",
    "cancel",
    "done",
    "im done",
    "i'm done",
    "i am done",
    "all done",
    "were done",
    "we're done",
    "we are done",
    "thats all",
    "that's all",
    "that is all",
    "thats it",
    "that's it",
    "that is it",
    "nothing else",
    "no nothing else",
    "no thats all",
    "no that's all",
    "no thanks thats all",
    "no thanks that's all",
    "goodbye",
    "bye",
)

/**
 * True when a spoken utterance in Audio Mode is an explicit command to end
 * the voice conversation rather than send another turn to the model.
 */
fun isAudioModeExitPhrase(transcript: String): Boolean {
    val normalized = transcript
        .lowercase(Locale.US)
        .replace(Regex("""[.,!?;:"'()]+"""), " ")
        .replace(Regex("""\s+"""), " ")
        .trim()
    if (normalized in AUDIO_EXIT_PHRASES) return true
    // Also match apostrophe-kept variants after punctuation collapse (e.g. "i m done" -> "im done").
    val collapsed = normalized
        .replace("i m ", "im ")
        .replace("that s ", "thats ")
        .replace("we re ", "were ")
    return collapsed in AUDIO_EXIT_PHRASES
}

/**
 * Normalizes an in-progress streamed Markdown string so an unclosed fenced
 * code block is treated as an empty closed fence (`Code block.`) without
 * leaking partial code lines into live TTS.
 */
fun normalizeStreamingFences(markdown: String): String {
    val lines = markdown.replace("\r\n", "\n").replace('\r', '\n').split('\n')
    var activeFence: String? = null
    var fenceStartLine = -1
    for (i in lines.indices) {
        val trimmed = lines[i].trimStart()
        if (activeFence == null) {
            if (trimmed.length >= 3 && (trimmed.startsWith("```") || trimmed.startsWith("~~~"))) {
                val ch = trimmed[0]
                val len = trimmed.takeWhile { it == ch }.length
                val rest = trimmed.substring(len)
                if (ch != '`' || !rest.contains('`')) {
                    activeFence = ch.toString().repeat(len)
                    fenceStartLine = i
                }
            }
        } else {
            val ch = activeFence[0]
            if (trimmed.startsWith(activeFence) && trimmed.dropWhile { it == ch }.trim().isEmpty()) {
                activeFence = null
                fenceStartLine = -1
            }
        }
    }
    if (activeFence == null || fenceStartLine < 0) return markdown
    val prefix = lines.subList(0, fenceStartLine).joinToString("\n")
    // Only emit the closed fence placeholder once at least one newline followed the opening fence line.
    return if (fenceStartLine < lines.lastIndex) {
        "$prefix\n$activeFence\n$activeFence\n"
    } else {
        prefix
    }
}

/**
 * Converts assistant Markdown into clean, natural text for on-device TTS:
 * - Multi-line fenced code blocks become `"Code block."`
 * - Inline `` `code` `` keeps its words without backticks
 * - `[label](url)` keeps `label` and bare URLs shorten to their domain
 * - Headings, bullets, blockquotes, tables, and emphasis markers are stripped
 */
fun cleanForSpeech(markdown: String): String {
    if (markdown.isBlank()) return ""
    var text = markdown.replace("\r\n", "\n").replace('\r', '\n')
    text = HTML_COMMENT_REGEX.replace(text, " ")
    text = FENCED_BLOCK_REGEX.replace(text, "\n$CODE_BLOCK_SPOKEN\n")
    text = IMAGE_LINK_REGEX.replace(text) { it.groupValues[1].trim() }
    text = MARKDOWN_LINK_REGEX.replace(text) { shortenBareUrls(it.groupValues[1].trim()) }
    text = shortenBareUrls(text)
    text = INLINE_CODE_REGEX.replace(text) { it.groupValues[1] }

    val lines = mutableListOf<String>()
    for (rawLine in text.split('\n')) {
        var line = rawLine.trim()
        if (line.isEmpty()) {
            if (lines.isNotEmpty() && lines.last().isNotEmpty()) lines.add("")
            continue
        }
        if (HR_LINE_REGEX.matches(line) || TABLE_SEP_LINE_REGEX.matches(line)) continue
        line = BLOCKQUOTE_PREFIX_REGEX.replace(line, "").trim()
        if (line.isEmpty()) continue

        val heading = HEADING_LINE_REGEX.matchEntire(line)?.groupValues?.get(1)
        if (heading != null) {
            val clean = stripInlineFormatting(heading.trim())
            if (clean.isNotEmpty()) lines.add(ensureTerminalPause(clean))
            continue
        }

        if (line.startsWith("|") && line.endsWith("|") && line.count { it == '|' } >= 2) {
            val cells = line.trim('|').split('|')
                .map { stripInlineFormatting(it.trim()) }
                .filter { it.isNotEmpty() }
            if (cells.isNotEmpty()) lines.add(ensureTerminalPause(cells.joinToString(", ")))
            continue
        }

        val wasBullet = TASK_LIST_PREFIX_REGEX.containsMatchIn(line) ||
            BULLET_LIST_PREFIX_REGEX.containsMatchIn(line)
        line = TASK_LIST_PREFIX_REGEX.replace(line, "")
        line = BULLET_LIST_PREFIX_REGEX.replace(line, "")
        line = MULTI_SPACE_REGEX.replace(stripInlineFormatting(line), " ").trim()
        if (line.isNotEmpty()) {
            lines.add(if (wasBullet) ensureTerminalPause(line) else line)
        }
    }
    return lines.joinToString("\n").trim()
}

/**
 * Cleans [markdown] and splits it into sentence utterances using [BreakIterator],
 * keeping every chunk below [maxChunkChars] (well under Android's 4000-char TTS limit).
 */
fun splitForSpeech(
    markdown: String,
    maxChunkChars: Int = DEFAULT_MAX_CHUNK_CHARS,
): List<String> {
    if (!isSpeakableAssistantText(markdown)) return emptyList()
    val cleaned = cleanForSpeech(markdown)
    if (cleaned.isEmpty()) return emptyList()

    val chunks = mutableListOf<String>()
    val iterator = BreakIterator.getSentenceInstance(Locale.US)
    for (paragraph in cleaned.split('\n')) {
        val line = paragraph.trim()
        if (line.isEmpty()) continue
        iterator.setText(line)
        var start = iterator.first()
        var end = iterator.next()
        while (end != BreakIterator.DONE) {
            val sentence = line.substring(start, end).trim()
            if (sentence.isNotEmpty()) {
                splitLongSentence(sentence, maxChunkChars, chunks)
            }
            start = end
            end = iterator.next()
        }
    }
    return chunks
}

private fun splitLongSentence(sentence: String, maxLen: Int, out: MutableList<String>) {
    var rest = sentence
    while (rest.length > maxLen) {
        var cut = rest.lastIndexOf(' ', maxLen)
        if (cut <= 0) cut = maxLen
        out.add(rest.substring(0, cut).trim())
        rest = rest.substring(cut).trim()
    }
    if (rest.isNotEmpty()) out.add(rest)
}

private fun shortenBareUrls(input: String): String =
    BARE_URL_REGEX.replace(input) { match ->
        match.groupValues[1].removePrefix("www.").ifEmpty { "link" }
    }

private fun stripInlineFormatting(input: String): String {
    var out = input
    out = BOLD_ASTERISK_REGEX.replace(out, "$1")
    out = BOLD_UNDERSCORE_REGEX.replace(out, "$1")
    out = ITALIC_ASTERISK_REGEX.replace(out, "$1")
    out = ITALIC_UNDERSCORE_REGEX.replace(out, "$1")
    out = STRIKE_REGEX.replace(out, "$1")
    return out
}

private fun ensureTerminalPause(text: String): String {
    val trimmed = text.trimEnd()
    return if (trimmed.isEmpty() || trimmed.last() in ".!?:;") trimmed else "$trimmed."
}
