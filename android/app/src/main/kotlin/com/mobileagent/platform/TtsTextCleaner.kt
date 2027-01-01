// Kotlin - platform/TtsTextCleaner.kt - markdown-to-speech cleaner and streaming sentence chunker
package com.mobileagent.platform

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

private val ABBREVIATIONS = setOf(
    "mr", "mrs", "ms", "dr", "prof", "sr", "jr", "st", "vs", "etc", "e.g", "i.e", "fig", "no", "vol",
)

/**
 * True when an assistant transcript message holds user-facing prose rather
 * than an app-generated system note (e.g. `[background command] ...`).
 */
fun isSpeakableAssistantText(text: String): Boolean {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return false
    if (trimmed.startsWith("[background command]")) return false
    return true
}

/**
 * Converts assistant Markdown into clean, natural text for on-device TTS:
 * - Multi-line fenced code blocks become `"Code block."`
 * - Inline `` `code` `` keeps its words without backticks
 * - `[label](url)` keeps `label`; bare URLs shorten to their domain
 * - Headings, bullets, blockquotes, tables, and emphasis markers are stripped
 */
fun cleanForSpeech(markdown: String): String {
    if (markdown.isBlank()) return ""
    var text = markdown.replace("\r\n", "\n").replace('\r', '\n')
    text = HTML_COMMENT_REGEX.replace(text, " ")
    text = FENCED_BLOCK_REGEX.replace(text, "\n$CODE_BLOCK_SPOKEN\n")

    text = IMAGE_LINK_REGEX.replace(text) { match ->
        val alt = match.groupValues[1].trim()
        if (alt.isEmpty()) "" else alt
    }
    text = MARKDOWN_LINK_REGEX.replace(text) { match ->
        val label = match.groupValues[1].trim()
        shortenBareUrls(label)
    }
    text = shortenBareUrls(text)
    text = INLINE_CODE_REGEX.replace(text) { it.groupValues[1] }

    val cleanedLines = mutableListOf<String>()
    for (rawLine in text.split('\n')) {
        var line = rawLine.trim()
        if (line.isEmpty()) {
            cleanedLines.add("")
            continue
        }
        if (HR_LINE_REGEX.matches(line) || TABLE_SEP_LINE_REGEX.matches(line)) {
            continue
        }
        line = BLOCKQUOTE_PREFIX_REGEX.replace(line, "").trim()
        if (line.isEmpty()) continue

        val headingMatch = HEADING_LINE_REGEX.matchEntire(line)
        if (headingMatch != null) {
            val heading = stripInlineFormatting(headingMatch.groupValues[1].trim())
            if (heading.isNotEmpty()) {
                cleanedLines.add(ensureTerminalPause(heading))
            }
            continue
        }

        if (line.startsWith("|") && line.endsWith("|") && line.count { it == '|' } >= 2) {
            val cells = line.trim('|')
                .split('|')
                .map { stripInlineFormatting(it.trim()) }
                .filter { it.isNotEmpty() }
            if (cells.isNotEmpty()) {
                cleanedLines.add(ensureTerminalPause(cells.joinToString(", ")))
            }
            continue
        }

        val wasBullet = TASK_LIST_PREFIX_REGEX.containsMatchIn(line) ||
            BULLET_LIST_PREFIX_REGEX.containsMatchIn(line)
        line = TASK_LIST_PREFIX_REGEX.replace(line, "")
        line = BULLET_LIST_PREFIX_REGEX.replace(line, "")
        line = stripInlineFormatting(line).trim()
        if (line.isEmpty()) continue
        cleanedLines.add(if (wasBullet) ensureTerminalPause(line) else line)
    }

    val joined = buildString {
        var prevBlank = true
        for (line in cleanedLines) {
            if (line.isEmpty()) {
                if (!prevBlank) {
                    append('\n')
                    prevBlank = true
                }
            } else {
                if (isNotEmpty() && last() != '\n') {
                    append(' ')
                }
                append(line)
                prevBlank = false
            }
        }
    }
    return MULTI_SPACE_REGEX.replace(joined, " ").trim()
}

/**
 * Splits a complete Markdown message into speakable sentence chunks so
 * long replies start immediately and stay well below Android's 4000-char
 * `TextToSpeech.getMaxSpeechInputLength()` cap.
 */
fun splitForSpeech(
    markdown: String,
    maxChunkChars: Int = DEFAULT_MAX_CHUNK_CHARS,
): List<String> {
    if (!isSpeakableAssistantText(markdown)) return emptyList()
    val chunker = SentenceChunker(maxChunkChars = maxChunkChars)
    val out = mutableListOf<String>()
    out += chunker.push(markdown)
    out += chunker.flush()
    return out
}

/**
 * Incremental sentence chunker for streamed assistant text deltas.
 *
 * Tracks Markdown code fences across deltas so live Audio Mode speaks
 * `"Code block."` once and suppresses raw code lines while streaming.
 */
class SentenceChunker(
    private val maxChunkChars: Int = DEFAULT_MAX_CHUNK_CHARS,
) {
    private val lineBuffer = StringBuilder()
    private val proseBuffer = StringBuilder()
    private var fenceMarker: String? = null

    fun reset() {
        lineBuffer.clear()
        proseBuffer.clear()
        fenceMarker = null
    }

    /** Feeds the next streamed text [delta] and returns any ready spoken chunks. */
    fun push(delta: String): List<String> {
        if (delta.isEmpty()) return emptyList()
        val normalized = delta.replace("\r\n", "\n").replace('\r', '\n')
        val emitted = mutableListOf<String>()

        var idx = 0
        while (idx < normalized.length) {
            val nl = normalized.indexOf('\n', idx)
            if (nl < 0) {
                lineBuffer.append(normalized, idx, normalized.length)
                break
            }
            lineBuffer.append(normalized, idx, nl)
            val fullLine = lineBuffer.toString()
            lineBuffer.clear()
            processCompleteLine(fullLine, emitted)
            idx = nl + 1
        }

        // If outside a code fence and not starting a potential fence marker,
        // inspect the partial line together with proseBuffer for completed sentences.
        if (fenceMarker == null && lineBuffer.isNotEmpty() && !looksLikePotentialFencePrefix(lineBuffer)) {
            proseBuffer.append(lineBuffer)
            lineBuffer.clear()
            drainCompletedSentences(emitted)
        }
        return emitted
    }

    /** Flushes any remaining buffered prose at the end of a turn. */
    fun flush(): List<String> {
        val emitted = mutableListOf<String>()
        if (lineBuffer.isNotEmpty()) {
            val tail = lineBuffer.toString()
            lineBuffer.clear()
            processCompleteLine(tail, emitted)
        }
        if (fenceMarker == null && proseBuffer.isNotEmpty()) {
            val remaining = cleanForSpeech(proseBuffer.toString())
            proseBuffer.clear()
            if (remaining.isNotEmpty()) {
                emitted += splitOverlongChunk(remaining, maxChunkChars)
            }
        } else {
            proseBuffer.clear()
        }
        fenceMarker = null
        return emitted
    }

    private fun processCompleteLine(line: String, emitted: MutableList<String>) {
        val trimmed = line.trimStart()
        val activeFence = fenceMarker
        if (activeFence == null) {
            val fenceOpen = matchFenceDelimiter(trimmed)
            if (fenceOpen != null) {
                flushProseBuffer(emitted)
                fenceMarker = fenceOpen
                emitted += CODE_BLOCK_SPOKEN
                return
            }
            if (proseBuffer.isNotEmpty()) proseBuffer.append('\n')
            proseBuffer.append(line)
            proseBuffer.append('\n')
            drainCompletedSentences(emitted)
        } else {
            val fenceChar = activeFence[0]
            if (trimmed.startsWith(activeFence) &&
                trimmed.dropWhile { it == fenceChar }.trim().isEmpty()
            ) {
                fenceMarker = null
            }
        }
    }

    private fun flushProseBuffer(emitted: MutableList<String>) {
        if (proseBuffer.isEmpty()) return
        val cleaned = cleanForSpeech(proseBuffer.toString())
        proseBuffer.clear()
        if (cleaned.isNotEmpty()) {
            emitted += splitOverlongChunk(cleaned, maxChunkChars)
        }
    }

    private fun drainCompletedSentences(emitted: MutableList<String>) {
        while (true) {
            val boundary = findSentenceBoundary(proseBuffer)
            if (boundary < 0) break
            val rawSentence = proseBuffer.substring(0, boundary)
            proseBuffer.delete(0, boundary)
            while (proseBuffer.isNotEmpty() && (proseBuffer[0] == ' ' || proseBuffer[0] == '\t')) {
                proseBuffer.deleteCharAt(0)
            }
            val cleaned = cleanForSpeech(rawSentence)
            if (cleaned.isNotEmpty()) {
                emitted += splitOverlongChunk(cleaned, maxChunkChars)
            }
        }
        // Guard against unbounded unpunctuated prose while streaming.
        if (proseBuffer.length > maxChunkChars && !hasUnclosedInlineConstruct(proseBuffer)) {
            val splitAt = findClauseSplit(proseBuffer, maxChunkChars)
            if (splitAt > 0) {
                val rawClause = proseBuffer.substring(0, splitAt)
                proseBuffer.delete(0, splitAt)
                while (proseBuffer.isNotEmpty() && proseBuffer[0] == ' ') {
                    proseBuffer.deleteCharAt(0)
                }
                val cleaned = cleanForSpeech(rawClause)
                if (cleaned.isNotEmpty()) {
                    emitted += cleaned
                }
            }
        }
    }
}

private fun looksLikePotentialFencePrefix(buf: CharSequence): Boolean {
    val trimmed = buf.toString().trimStart()
    if (trimmed.isEmpty()) return true
    if (trimmed.startsWith("`") || trimmed.startsWith("~")) return true
    // Also wait on newline for markdown line-level constructs (headings, lists, tables, quotes)
    // so cleanForSpeech sees the complete line.
    if (trimmed.startsWith("#") ||
        trimmed.startsWith("|") ||
        trimmed.startsWith(">") ||
        trimmed.startsWith("-") ||
        trimmed.startsWith("*") ||
        trimmed.startsWith("+")
    ) {
        return true
    }
    return false
}

private fun hasUnclosedInlineConstruct(buf: CharSequence): Boolean {
    val openBracket = buf.lastIndexOf('[')
    if (openBracket >= 0) {
        val closeParen = buf.indexOf(")", openBracket)
        if (closeParen < 0) return true
    }
    val backticks = buf.count { it == '`' }
    return backticks % 2 != 0
}

private fun matchFenceDelimiter(trimmedStart: String): String? {
    if (trimmedStart.length < 3) return null
    val first = trimmedStart[0]
    if (first != '`' && first != '~') return null
    val runLen = trimmedStart.takeWhile { it == first }.length
    if (runLen < 3) return null
    val rest = trimmedStart.substring(runLen)
    // Inline triple-backtick on a single line (e.g. ```foo```) is not a multiline fence.
    if (first == '`' && rest.contains('`')) return null
    return first.toString().repeat(runLen)
}

/**
 * Returns the exclusive end index of the earliest completed sentence in [buf],
 * or `-1` if no complete sentence boundary has arrived yet.
 */
private fun findSentenceBoundary(buf: CharSequence): Int {
    val len = buf.length
    var inInlineCode = false
    var parenDepth = 0
    var bracketDepth = 0

    for (i in 0 until len) {
        val ch = buf[i]
        if (ch == '`') {
            inInlineCode = !inInlineCode
            continue
        }
        if (inInlineCode) continue
        when (ch) {
            '[' -> bracketDepth++
            ']' -> if (bracketDepth > 0) bracketDepth--
            '(' -> if (bracketDepth > 0 || (i > 0 && buf[i - 1] == ']')) parenDepth++
            ')' -> if (parenDepth > 0) parenDepth--
        }
        if (bracketDepth > 0 || parenDepth > 0) continue

        if (ch == '\n') {
            // Newline breaks a chunk when preceded by non-whitespace content.
            if (buf.subSequence(0, i).any { !it.isWhitespace() }) {
                return i + 1
            }
            continue
        }

        if (ch == '.' || ch == '!' || ch == '?') {
            // Consume consecutive terminal punctuation / closing quotes or parens (e.g. `?!`, `."`).
            var end = i + 1
            while (end < len && (buf[end] == '.' || buf[end] == '!' || buf[end] == '?' || buf[end] == '"' || buf[end] == '\'' || buf[end] == ')')) {
                end++
            }
            // Must be followed by whitespace to confirm the sentence ended (avoids `3.5` or `github.com` mid-token).
            if (end >= len || !buf[end].isWhitespace()) continue

            if (ch == '.' && isNonSentencePeriod(buf, i)) continue
            return end
        }
    }
    return -1
}

private fun isNonSentencePeriod(buf: CharSequence, dotIndex: Int): Boolean {
    // Numbered list prefix like `1. ` at start of buffer or line.
    var start = dotIndex - 1
    while (start >= 0 && buf[start].isDigit()) start--
    if (start < dotIndex - 1) {
        val atLineStart = start < 0 || buf[start] == '\n' ||
            buf.subSequence(0, start + 1).toString().substringAfterLast('\n').isBlank()
        if (atLineStart) return true
    }

    // Extract word immediately preceding the period.
    var wordStart = dotIndex - 1
    while (wordStart >= 0 && (buf[wordStart].isLetter() || buf[wordStart] == '.')) {
        wordStart--
    }
    val word = buf.subSequence(wordStart + 1, dotIndex).toString().trim('.').lowercase()
    if (word in ABBREVIATIONS) return true
    // Single uppercase initial like `A. Smith`.
    if (word.length == 1 && buf[dotIndex - 1].isUpperCase()) return true
    return false
}

private fun splitOverlongChunk(text: String, maxChunkChars: Int): List<String> {
    if (text.length <= maxChunkChars) return listOf(text)
    val parts = mutableListOf<String>()
    var remaining = text.trim()
    while (remaining.length > maxChunkChars) {
        val cut = findClauseSplit(remaining, maxChunkChars)
        if (cut <= 0) {
            parts += remaining.substring(0, maxChunkChars).trim()
            remaining = remaining.substring(maxChunkChars).trim()
        } else {
            parts += remaining.substring(0, cut).trim()
            remaining = remaining.substring(cut).trim()
        }
    }
    if (remaining.isNotEmpty()) parts += remaining
    return parts.filter { it.isNotEmpty() }
}

private fun findClauseSplit(buf: CharSequence, maxLen: Int): Int {
    val limit = minOf(maxLen, buf.length)
    // Prefer splitting after `, `, `; `, `: `.
    for (i in limit - 1 downTo limit / 3) {
        val ch = buf[i]
        if ((ch == ',' || ch == ';' || ch == ':') && i + 1 < buf.length && buf[i + 1].isWhitespace()) {
            return i + 1
        }
    }
    // Fall back to last whitespace before limit.
    for (i in limit - 1 downTo 1) {
        if (buf[i].isWhitespace()) return i
    }
    return limit
}

private fun shortenBareUrls(input: String): String =
    BARE_URL_REGEX.replace(input) { match ->
        val host = match.groupValues[1].removePrefix("www.")
        host.ifEmpty { "link" }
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
    if (trimmed.isEmpty()) return trimmed
    val last = trimmed.last()
    return if (last == '.' || last == '!' || last == '?' || last == ':' || last == ';') {
        trimmed
    } else {
        "$trimmed."
    }
}
