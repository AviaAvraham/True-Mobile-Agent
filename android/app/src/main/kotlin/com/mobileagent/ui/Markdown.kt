// Kotlin - ui/Markdown.kt - Compose-native markdown (zero extra dependencies)
//
// Block parser + inline annotated-string builder + streaming throttle. The
// parser and annotated builder are pure JVM code so the benchmark and the
// throttle tests run without Android.
package com.mobileagent.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mobileagent.ui.theme.AppPalette
import java.net.URI

sealed interface MarkdownBlock

data class MarkdownHeading(val level: Int, val text: String) : MarkdownBlock
data class MarkdownParagraph(val text: String) : MarkdownBlock
data class MarkdownCode(val language: String?, val code: String) : MarkdownBlock
data class MarkdownListItem(val marker: String, val indent: Int, val text: String)
data class MarkdownList(val items: List<MarkdownListItem>) : MarkdownBlock
data class MarkdownQuote(val text: String) : MarkdownBlock
data object MarkdownRule : MarkdownBlock

data class MarkdownDocument(val blocks: List<MarkdownBlock>)

object MarkdownParser {
    private val heading = Regex("""^\s{0,3}(#{1,6})\s+(.*?)\s*#*\s*$""")
    private val bullet = Regex("""^(\s*)([-*+])\s+(.*)$""")
    private val ordered = Regex("""^(\s*)(\d+[.)])\s+(.*)$""")
    private val fence = Regex("""^\s{0,3}(```|~~~)\s*(.*)$""")

    fun parse(source: String): MarkdownDocument {
        val text = source.replace("\r\n", "\n").replace('\r', '\n')
        if (text.isEmpty()) return MarkdownDocument(emptyList())
        val lines = text.split('\n')
        val blocks = ArrayList<MarkdownBlock>()
        var i = 0
        val n = lines.size

        fun isBlank(line: String) = line.trim().isEmpty()

        while (i < n) {
            val line = lines[i]
            if (isBlank(line)) {
                i++
                continue
            }
            val trimmed = line.trim()
            val fenceMatch = fence.matchEntire(line)
            if (fenceMatch != null) {
                val marker = fenceMatch.groupValues[1]
                val language = fenceMatch.groupValues[2].trim().ifEmpty { null }
                i++
                val code = ArrayList<String>()
                while (i < n) {
                    val cur = lines[i]
                    if (cur.trim().startsWith(marker)) {
                        i++
                        break
                    }
                    code.add(cur)
                    i++
                }
                blocks.add(MarkdownCode(language, code.joinToString("\n")))
                continue
            }
            val headingMatch = heading.matchEntire(line)
            if (headingMatch != null) {
                blocks.add(
                    MarkdownHeading(
                        headingMatch.groupValues[1].length,
                        headingMatch.groupValues[2],
                    ),
                )
                i++
                continue
            }
            if (trimmed == "---" || trimmed == "***" || trimmed == "___") {
                blocks.add(MarkdownRule)
                i++
                continue
            }
            if (trimmed.startsWith(">")) {
                val quote = ArrayList<String>()
                while (i < n && lines[i].trim().startsWith(">")) {
                    quote.add(lines[i].trim().removePrefix(">").removePrefix(" "))
                    i++
                }
                blocks.add(MarkdownQuote(quote.joinToString("\n")))
                continue
            }
            val bulletMatch = bullet.matchEntire(line) ?: ordered.matchEntire(line)
            if (bulletMatch != null) {
                val items = ArrayList<MarkdownListItem>()
                while (i < n) {
                    val cur = lines[i]
                    val b = bullet.matchEntire(cur)
                    val o = ordered.matchEntire(cur)
                    if (b != null) {
                        items.add(
                            MarkdownListItem(
                                marker = "•",
                                indent = b.groupValues[1].length / 2,
                                text = b.groupValues[3],
                            ),
                        )
                        i++
                    } else if (o != null) {
                        items.add(
                            MarkdownListItem(
                                marker = o.groupValues[2],
                                indent = o.groupValues[1].length / 2,
                                text = o.groupValues[3],
                            ),
                        )
                        i++
                    } else {
                        break
                    }
                }
                blocks.add(MarkdownList(items))
                continue
            }
            // Paragraph: gather until blank line or a block starter.
            val paragraph = ArrayList<String>()
            while (i < n) {
                val cur = lines[i]
                if (isBlank(cur)) break
                if (paragraph.isNotEmpty()) {
                    if (fence.matches(cur) ||
                        heading.matches(cur) ||
                        cur.trim().startsWith(">") ||
                        bullet.matches(cur) ||
                        ordered.matches(cur) ||
                        cur.trim() in setOf("---", "***", "___")
                    ) {
                        break
                    }
                }
                paragraph.add(cur.trimStart())
                i++
            }
            if (paragraph.isNotEmpty()) {
                blocks.add(MarkdownParagraph(paragraph.joinToString("\n")))
            }
        }
        return MarkdownDocument(blocks)
    }
}

/** Only http/https links leave the app. */
fun isOpenableLink(url: String): Boolean {
    val trimmed = url.trim()
    if (trimmed.isEmpty()) return false
    return try {
        val uri = URI(trimmed)
        uri.scheme == "http" || uri.scheme == "https"
    } catch (_: Exception) {
        false
    }
}

object MarkdownInline {
    private fun isSpecial(text: String, index: Int): Boolean {
        val ch = text[index]
        return ch == '`' || ch == '*' || ch == '_' || ch == '~' ||
            ch == '[' || ch == '!' || ch == '\\'
    }

    private fun isAlnum(ch: Char): Boolean = ch.isLetterOrDigit()

    fun build(
        text: String,
        color: Color = AppPalette.text,
        accent: Color = AppPalette.accent,
        onOpenLink: ((String) -> Unit)? = null,
    ): AnnotatedString = buildAnnotatedString {
        appendInline(this, text, color, accent, onOpenLink)
    }

    private fun appendInline(
        out: AnnotatedString.Builder,
        text: String,
        color: Color,
        accent: Color,
        onOpenLink: ((String) -> Unit)?,
    ) {
        val n = text.length
        var i = 0
        while (i < n) {
            val ch = text[i]
            if (!isSpecial(text, i)) {
                val start = i
                while (i < n && !isSpecial(text, i)) i++
                out.append(text.substring(start, i))
                continue
            }
            when {
                ch == '`' -> {
                    val end = text.indexOf('`', i + 1)
                    if (end > i + 1) {
                        out.withStyle(
                            SpanStyle(
                                fontFamily = FontFamily.Monospace,
                                fontSize = 13.sp,
                                color = accent,
                                background = AppPalette.panelHi,
                            ),
                        ) { append(text.substring(i + 1, end)) }
                        i = end + 1
                    } else {
                        out.append(ch)
                        i++
                    }
                }
                ch == '*' && i + 1 < n && text[i + 1] == '*' -> {
                    val end = text.indexOf("**", i + 2)
                    if (end > i + 2) {
                        out.withStyle(SpanStyle(color = color, fontWeight = FontWeight.W700)) {
                            appendInline(out, text.substring(i + 2, end), color, accent, onOpenLink)
                        }
                        i = end + 2
                    } else {
                        out.append(ch)
                        i++
                    }
                }
                ch == '_' && i + 1 < n && text[i + 1] == '_' -> {
                    val end = text.indexOf("__", i + 2)
                    if (end > i + 2) {
                        out.withStyle(SpanStyle(color = color, fontWeight = FontWeight.W700)) {
                            appendInline(out, text.substring(i + 2, end), color, accent, onOpenLink)
                        }
                        i = end + 2
                    } else {
                        out.append(ch)
                        i++
                    }
                }
                ch == '~' && i + 1 < n && text[i + 1] == '~' -> {
                    val end = text.indexOf("~~", i + 2)
                    if (end > i + 2) {
                        out.withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) {
                            appendInline(out, text.substring(i + 2, end), color, accent, onOpenLink)
                        }
                        i = end + 2
                    } else {
                        out.append(ch)
                        i++
                    }
                }
                ch == '!' && i + 1 < n && text[i + 1] == '[' -> {
                    // Image syntax: render the alt text only.
                    val close = text.indexOf(']', i + 2)
                    val open = if (close > 0 && close + 1 < n && text[close + 1] == '(') {
                        text.indexOf(')', close + 2)
                    } else {
                        -1
                    }
                    if (close > i + 1 && open > close + 2) {
                        out.append(text.substring(i + 2, close))
                        i = open + 1
                    } else {
                        out.append(ch)
                        i++
                    }
                }
                ch == '[' -> {
                    val close = text.indexOf(']', i + 1)
                    if (close > i + 1 && close + 1 < n && text[close + 1] == '(') {
                        val end = text.indexOf(')', close + 2)
                        if (end > close + 2) {
                            val label = text.substring(i + 1, close)
                            val url = text.substring(close + 2, end)
                            val underline = TextDecoration.Underline
                            val linkStyle = SpanStyle(color = accent, textDecoration = underline)
                            if (onOpenLink != null) {
                                val annotation = LinkAnnotation.Clickable(
                                    tag = url,
                                    styles = TextLinkStyles(style = linkStyle),
                                    linkInteractionListener = { onOpenLink(url) },
                                )
                                out.withLink(annotation) {
                                    appendInline(out, label, color, accent, onOpenLink)
                                }
                            } else {
                                out.withStyle(linkStyle) {
                                    appendInline(out, label, color, accent, onOpenLink)
                                }
                            }
                            i = end + 1
                        } else {
                            out.append(ch)
                            i++
                        }
                    } else {
                        out.append(ch)
                        i++
                    }
                }
                (ch == '*' || ch == '_') -> {
                    val prev = if (i > 0) text[i - 1] else ' '
                    val canOpen = ch == '*' || !isAlnum(prev)
                    var end = if (canOpen) text.indexOf(ch, i + 1) else -1
                    if (end > i && ch == '*' && end + 1 < n && text[end + 1] == '*') end = -1
                    if (end > i + 1 && ch == '_') {
                        val after = if (end + 1 < n) text[end + 1] else ' '
                        if (isAlnum(after)) end = -1
                    }
                    if (canOpen && end > i + 1) {
                        out.withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                            appendInline(out, text.substring(i + 1, end), color, accent, onOpenLink)
                        }
                        i = end + 1
                    } else {
                        out.append(ch)
                        i++
                    }
                }
                ch == '\\' && i + 1 < n -> {
                    out.append(text[i + 1])
                    i += 2
                }
                else -> {
                    out.append(ch)
                    i++
                }
            }
        }
    }
}

/** Builds the annotated text for every text-bearing block (benchmark seam). */
fun buildMarkdownAnnotated(
    document: MarkdownDocument,
    color: Color = AppPalette.text,
    accent: Color = AppPalette.accent,
    onOpenLink: ((String) -> Unit)? = null,
): List<AnnotatedString> {
    val out = ArrayList<AnnotatedString>(document.blocks.size)
    for (block in document.blocks) {
        when (block) {
            is MarkdownHeading -> out.add(MarkdownInline.build(block.text, color, accent, onOpenLink))
            is MarkdownParagraph -> out.add(MarkdownInline.build(block.text, color, accent, onOpenLink))
            is MarkdownQuote -> out.add(MarkdownInline.build(block.text, color, accent, onOpenLink))
            is MarkdownList -> for (item in block.items) {
                out.add(MarkdownInline.build(item.text, color, accent, onOpenLink))
            }
            is MarkdownCode -> out.add(AnnotatedString(block.code))
            MarkdownRule -> out.add(AnnotatedString(""))
        }
    }
    return out
}

/**
 * Coalesces streaming re-parses: while text grows within a frame, `current`
 * returns the previous document and records the newest text; `flush` runs once
 * on the next frame. First render and non-continuation replacements parse
 * synchronously.
 */
class MarkdownThrottle {
    private var cachedText: String? = null
    private var cachedDoc: MarkdownDocument = MarkdownDocument(emptyList())
    private var pendingText: String? = null
    var parseCount: Int = 0
        private set

    fun current(text: String): MarkdownDocument {
        if (cachedText == text) {
            pendingText = null
            return cachedDoc
        }
        val previous = cachedText
        if (previous == null || !isContinuation(previous, text)) {
            parseNow(text)
            return cachedDoc
        }
        pendingText = text
        return cachedDoc
    }

    fun hasPending(): Boolean {
        val pending = pendingText ?: return false
        return pending != cachedText
    }

    /** Parses the newest pending text; true when a re-render is needed. */
    fun flush(): Boolean {
        val pending = pendingText ?: return false
        pendingText = null
        if (pending == cachedText) return false
        parseNow(pending)
        return true
    }

    private fun parseNow(text: String) {
        cachedDoc = MarkdownParser.parse(text)
        cachedText = text
        parseCount++
    }

    private fun isContinuation(old: String, new: String): Boolean =
        new.startsWith(old) || old.startsWith(new)
}

/** Selectable markdown body; links call [LocalUiBridge]'s external opener. */
@Composable
fun MarkdownView(
    text: String,
    color: Color = AppPalette.text,
    modifier: Modifier = Modifier,
    onOpenLink: ((String) -> Unit)? = null,
) {
    val bridge = LocalUiBridge.current
    val notices = LocalAppNotice.current
    val linkOpener: (String) -> Unit = onOpenLink ?: { url -> bridge.openExternalUrl(url) }
    val handledOpen: (String) -> Unit = { url ->
        if (isOpenableLink(url)) {
            try {
                linkOpener(url.trim())
            } catch (_: Throwable) {
                notices?.show("Could not open that link", tone = AppNoticeTone.ERROR)
            }
        }
    }
    val throttle = remember { MarkdownThrottle() }
    var frameTick by remember { mutableIntStateOf(0) }
    val document = remember(frameTick, text) { throttle.current(text) }
    val pending = throttle.hasPending()
    LaunchedEffect(text, pending) {
        if (pending) {
            withFrameNanos { }
            if (throttle.flush()) frameTick++
        }
    }
    val accent = AppPalette.accent
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SelectionContainer {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for (block in document.blocks) {
                    when (block) {
                        is MarkdownHeading -> {
                            val size = when (block.level) {
                                1 -> 20f
                                2 -> 17.5f
                                3 -> 16f
                                else -> 15.5f
                            }
                            val weight = if (block.level <= 3) FontWeight.W700 else FontWeight.W600
                            if (block.level == 3) {
                                Text(
                                    text = MarkdownInline.build(block.text, color, accent, handledOpen),
                                    style = TextStyle(
                                        color = color,
                                        fontSize = size.sp,
                                        fontWeight = FontWeight.W600,
                                        lineHeight = (size * 1.3f).sp,
                                    ),
                                )
                            } else {
                                Text(
                                    text = MarkdownInline.build(block.text, color, accent, handledOpen),
                                    style = TextStyle(
                                        color = color,
                                        fontSize = size.sp,
                                        fontWeight = weight,
                                        lineHeight = (size * 1.3f).sp,
                                    ),
                                )
                            }
                        }
                        is MarkdownParagraph -> Text(
                            text = MarkdownInline.build(block.text, color, accent, handledOpen),
                            style = TextStyle(
                                color = color,
                                fontSize = 15.5.sp,
                                lineHeight = (15.5 * 1.45f).sp,
                            ),
                        )
                        is MarkdownCode -> Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(AppPalette.panelHi, RoundedCornerShape(10.dp))
                                .border(1.dp, AppPalette.line, RoundedCornerShape(10.dp))
                                .padding(12.dp),
                        ) {
                            Text(
                                text = block.code,
                                style = TextStyle(
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 13.sp,
                                    lineHeight = (13 * 1.4f).sp,
                                    color = accent,
                                ),
                            )
                        }
                        is MarkdownList -> Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            for (item in block.items) {
                                Row(modifier = Modifier.padding(start = (item.indent * 18).dp)) {
                                    Text(
                                        text = item.marker,
                                        style = TextStyle(
                                            color = color,
                                            fontSize = 15.5.sp,
                                            lineHeight = (15.5 * 1.45f).sp,
                                        ),
                                        modifier = Modifier.width(18.dp),
                                    )
                                    Text(
                                        text = MarkdownInline.build(item.text, color, accent, handledOpen),
                                        style = TextStyle(
                                            color = color,
                                            fontSize = 15.5.sp,
                                            lineHeight = (15.5 * 1.45f).sp,
                                        ),
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                        }
                        is MarkdownQuote -> Row(modifier = Modifier.height(IntrinsicSize.Min)) {
                            Box(
                                modifier = Modifier
                                    .width(2.dp)
                                    .fillMaxHeight()
                                    .background(accent),
                            )
                            Spacer(Modifier.width(10.dp))
                            Text(
                                text = MarkdownInline.build(block.text, color, accent, handledOpen),
                                style = TextStyle(
                                    color = color,
                                    fontSize = 15.5.sp,
                                    lineHeight = (15.5 * 1.45f).sp,
                                ),
                                modifier = Modifier.weight(1f),
                            )
                        }
                        MarkdownRule -> Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(1.dp)
                                .background(AppPalette.line),
                        )
                    }
                }
            }
        }
    }
}
