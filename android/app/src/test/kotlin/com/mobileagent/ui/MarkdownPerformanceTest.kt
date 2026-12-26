// Kotlin - ui/MarkdownPerformanceTest.kt - Compose-native markdown parser,
// inline builder, streaming throttle and micro-benchmark (JVM/Robolectric).
package com.mobileagent.ui

import androidx.compose.ui.text.AnnotatedString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MarkdownPerformanceTest {

    private fun longDocument(sections: Int): String {
        val sb = StringBuilder()
        for (index in 0 until sections) {
            sb.append("## Section $index\n\n")
            sb.append(
                "This is a **bold** and *italic* paragraph with `inline code`, " +
                    "[a link](https://example.com/$index) and plenty of streamed prose " +
                    "that arrives token by token while the model is still talking.\n\n",
            )
            sb.append("- item one with **bold** text\n- item two with `code`\n- item three\n\n")
            sb.append("> quoted note about section $index\n\n")
            sb.append("```kotlin\n")
            for (line in 0 until 8) {
                sb.append("val value$line = computeValue($line, \"section $index\") // note $line\n")
            }
            sb.append("```\n\n")
        }
        return sb.toString()
    }

    @Test
    fun parserRecognisesBlocksAndInlineStyles() {
        val doc = MarkdownParser.parse(
            """
            # Heading

            Paragraph with **bold**, *italic*, `code` and [link](https://example.com).

            - one
            - two

            > quote

            ---

            ```kotlin
            val x = 1
            ```

            [unsafe](javascript:alert(1))
            """.trimIndent(),
        )
        val kinds = doc.blocks.map { it::class.simpleName }
        assertTrue(kinds.contains("MarkdownHeading"))
        assertTrue(kinds.contains("MarkdownParagraph"))
        assertTrue(kinds.contains("MarkdownList"))
        assertTrue(kinds.contains("MarkdownQuote"))
        assertTrue(kinds.contains("MarkdownRule"))
        assertTrue(kinds.contains("MarkdownCode"))
        val heading = doc.blocks.first() as MarkdownHeading
        assertEquals(1, heading.level)
        assertEquals("Heading", heading.text)
        val code = doc.blocks.first { it is MarkdownCode } as MarkdownCode
        assertEquals("kotlin", code.language)
        assertEquals("val x = 1", code.code)

        val annotated: AnnotatedString = MarkdownInline.build(
            "**bold** and *italic* and `code` and [link](https://example.com)",
        )
        assertEquals("bold and italic and code and link", annotated.text)
        val spans = annotated.spanStyles
        assertTrue(spans.any { it.item.fontWeight == androidx.compose.ui.text.font.FontWeight.W700 })
        assertTrue(spans.any { it.item.fontStyle == androidx.compose.ui.text.font.FontStyle.Italic })
        assertTrue(spans.any { it.item.fontFamily == androidx.compose.ui.text.font.FontFamily.Monospace })
        assertFalse(isOpenableLink("javascript:alert(1)"))
        assertTrue(isOpenableLink("https://example.com"))
        assertTrue(isOpenableLink(" http://example.com "))
        assertFalse(isOpenableLink("file:///sdcard/x"))
        assertFalse(isOpenableLink(""))
    }

    @Test
    fun throttleCoalescesStreamingDeltasWithinAFrame() {
        val throttle = MarkdownThrottle()
        val base = "Streaming answer with **markdown** and `code`.\n\nStart"
        val first = throttle.current(base)
        assertEquals(1, throttle.parseCount)
        assertFalse(throttle.hasPending())

        var latest = base
        repeat(60) { index ->
            latest += " token$index"
            throttle.current(latest)
            if (index < 59) assertFalse(throttle.hasPending() && throttle.parseCount > 1)
        }
        assertEquals(1, throttle.parseCount)
        assertTrue(throttle.hasPending())
        assertTrue(throttle.flush())
        assertEquals(2, throttle.parseCount)
        val flushed = throttle.current(latest)
        assertTrue(
            flushed.blocks.any { it is MarkdownParagraph && it.text.endsWith("token59") },
        )
        assertFalse(throttle.flush())

        // A non-continuation replacement parses immediately (not throttled).
        throttle.current("A completely different document")
        assertEquals(3, throttle.parseCount)
    }

    @Test
    fun longStreamingDocumentParseAndRenderStaysWithinBudget() {
        // 60–100 KB markdown with headings, inline styling, links, lists,
        // quotes and code fences — a long streamed answer.
        val document = longDocument(150)
        val sizeKb = document.length / 1024
        assertTrue("document size=${document.length}", document.length in 50_000..120_000)

        // Warm up JIT and regex/parser paths.
        repeat(12) {
            val parsed = MarkdownParser.parse(document)
            buildMarkdownAnnotated(parsed)
        }

        val iterations = 40
        var parseTotalNs = 0L
        var renderTotalNs = 0L
        for (i in 0 until iterations) {
            val t0 = System.nanoTime()
            val parsed = MarkdownParser.parse(document)
            val t1 = System.nanoTime()
            buildMarkdownAnnotated(parsed)
            val t2 = System.nanoTime()
            parseTotalNs += t1 - t0
            renderTotalNs += t2 - t1
        }
        val parseMs = parseTotalNs / 1_000_000.0 / iterations
        val renderMs = renderTotalNs / 1_000_000.0 / iterations
        val totalMs = parseMs + renderMs
        println(
            "MarkdownBenchmark size=${document.length}B (${sizeKb}KB) blocks=" +
                "${MarkdownParser.parse(document).blocks.size} " +
                "parse=${"%.2f".format(parseMs)}ms render=${"%.2f".format(renderMs)}ms " +
                "total=${"%.2f".format(totalMs)}ms (avg of $iterations, JVM)",
        )

        // Documented thresholds: with frame coalescing (MarkdownThrottle) a
        // full 50-120 KB re-parse+build must fit in one 60 Hz frame budget
        // on the JVM; parsing alone must stay under 5 ms. CI runners have CPU
        // jitter, so CI keeps a looser sanity ceiling while local runs stay
        // strict.
        val ci = System.getenv("CI") == "true"
        val parseLimit = if (ci) 100.0 else 5.0
        val totalLimit = if (ci) 200.0 else 16.0
        assertTrue("parse=${parseMs}ms limit=$parseLimit", parseMs < parseLimit)
        assertTrue("total=${totalMs}ms limit=$totalLimit", totalMs < totalLimit)
    }

    @Test
    fun smallStreamingUpdateStaysWellUnderAFrameBudget() {
        // Typical live answer (2-8 KB) re-parsed per coalesced frame.
        val document = longDocument(12)
        repeat(10) {
            val parsed = MarkdownParser.parse(document)
            buildMarkdownAnnotated(parsed)
        }
        val iterations = 30
        var totalNs = 0L
        for (i in 0 until iterations) {
            val t0 = System.nanoTime()
            val parsed = MarkdownParser.parse(document)
            buildMarkdownAnnotated(parsed)
            totalNs += System.nanoTime() - t0
        }
        val avgMs = totalNs / 1_000_000.0 / iterations
        println("MarkdownSmallBenchmark size=${document.length}B update=${"%.3f".format(avgMs)}ms")
        val limit = if (System.getenv("CI") == "true") 50.0 else 2.0
        assertTrue("avg=${avgMs}ms limit=$limit", avgMs < limit)
    }
}
