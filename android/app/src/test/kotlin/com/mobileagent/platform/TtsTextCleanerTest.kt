// Kotlin - platform/TtsTextCleanerTest.kt - unit tests for markdown-to-speech cleaning and chunking
package com.mobileagent.platform

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TtsTextCleanerTest {

    @Test
    fun speakableAssistantFilterRejectsBlankAndBackgroundCommandNotes() {
        assertFalse(isSpeakableAssistantText(""))
        assertFalse(isSpeakableAssistantText("   \n\t  "))
        assertFalse(isSpeakableAssistantText("[background command] job 7 exited 0"))
        assertTrue(isSpeakableAssistantText("Wi-Fi is now enabled."))
    }

    @Test
    fun fencedCodeBlocksBecomeSpokenCodeBlockPlaceholderWhileInlineCodeStays() {
        val md = """
            Run `adb devices` first.

            ```kotlin
            fun main() {
                println("hello {world}")
            }
            ```

            Then open `Settings`.
        """.trimIndent()

        val cleaned = cleanForSpeech(md)
        assertEquals("Run adb devices first.\nCode block.\nThen open Settings.", cleaned)
    }

    @Test
    fun markdownLinksKeepLabelAndBareUrlsShortenToDomain() {
        val md = "See [Issue 13](https://github.com/AviaAvraham/True-Mobile-Agent/issues/13) or visit https://www.example.com/docs/v2/guide?x=1."
        assertEquals("See Issue 13 or visit example.com.", cleanForSpeech(md))
    }

    @Test
    fun headingsBulletsEmphasisAndTablesAreCleanedForNaturalSpeech() {
        val md = """
            ## Battery Summary
            - **Level**: 84%
            - *Charging*: _fast_
            - [x] ~~Old check~~
            snake_case_name stays intact.

            | App | Usage |
            | --- | :---: |
            | Maps | 12% |
        """.trimIndent()

        val cleaned = cleanForSpeech(md)
        assertTrue("cleaned=$cleaned", cleaned.contains("Battery Summary."))
        assertTrue("cleaned=$cleaned", cleaned.contains("Level: 84%."))
        assertTrue("cleaned=$cleaned", cleaned.contains("Charging: fast."))
        assertTrue("cleaned=$cleaned", cleaned.contains("Old check."))
        assertTrue("cleaned=$cleaned", cleaned.contains("snake_case_name stays intact."))
        assertTrue("cleaned=$cleaned", cleaned.contains("Maps, 12%."))
        assertFalse("cleaned=$cleaned", cleaned.contains("**"))
        assertFalse("cleaned=$cleaned", cleaned.contains("##"))
        assertFalse("cleaned=$cleaned", cleaned.contains("|"))
    }

    @Test
    fun sentenceChunkerSplitsStreamedSentencesWithoutBreakingDecimalsOrAbbreviations() {
        val chunker = SentenceChunker()
        val out = mutableListOf<String>()

        out += chunker.push("Version 3.5 is ready, e.g. on Dr. ")
        assertTrue("Should not split on decimal or abbreviation yet: $out", out.isEmpty())

        out += chunker.push("Smith's Pixel 7. ")
        assertEquals(listOf("Version 3.5 is ready, e.g. on Dr. Smith's Pixel 7."), out)

        out.clear()
        out += chunker.push("1. Open Settings! 2. Tap Wi-Fi")
        assertEquals(listOf("1. Open Settings!"), out)

        out += chunker.flush()
        assertEquals(listOf("1. Open Settings!", "2. Tap Wi-Fi"), out)
    }

    @Test
    fun sentenceChunkerSuppressesStreamedCodeBlockAcrossMultipleDeltas() {
        val chunker = SentenceChunker()
        val out = mutableListOf<String>()

        out += chunker.push("Here is a snippet:\n```kot")
        assertEquals(listOf("Here is a snippet:"), out)

        out.clear()
        out += chunker.push("lin\nval x = 1.0\nprintln(\"Sentence inside code. Another!\")\n")
        assertEquals(listOf("Code block."), out)

        out.clear()
        out += chunker.push("```\nAll done now.")
        out += chunker.flush()
        assertEquals(listOf("All done now."), out)
    }

    @Test
    fun overlongUnpunctuatedProseSplitsCleanlyBelowMaxChunkLimit() {
        val clauseA = "I checked your calendar for tomorrow morning and found three back to back meetings"
        val clauseB = "so I moved the reminder to two thirty in the afternoon"
        val longLine = "$clauseA, $clauseB"
        val chunks = splitForSpeech(longLine, maxChunkChars = 95)

        assertTrue("Expected multiple chunks: $chunks", chunks.size >= 2)
        assertTrue(chunks.all { it.length <= 95 })
        assertEquals("$clauseA, $clauseB", chunks.joinToString(" "))
    }
}
