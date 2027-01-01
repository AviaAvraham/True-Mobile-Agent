// Kotlin - platform/TtsTextCleanerTest.kt - unit tests for markdown-to-speech cleaning and splitting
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

        assertEquals(
            listOf("Run adb devices first.", "Code block.", "Then open Settings."),
            splitForSpeech(md),
        )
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
    fun splitForSpeechBreaksSentencesWithoutSplittingDecimalsAndCapsLongLines() {
        val sentences = splitForSpeech("Version 3.5 is ready! Open Settings now.")
        assertEquals(listOf("Version 3.5 is ready!", "Open Settings now."), sentences)

        val clauseA = "I checked your calendar for tomorrow morning and found three back to back meetings"
        val clauseB = "so I moved the reminder to two thirty in the afternoon"
        val longLine = "$clauseA $clauseB"
        val chunks = splitForSpeech(longLine, maxChunkChars = 90)
        assertTrue("Expected multiple chunks: $chunks", chunks.size >= 2)
        assertTrue(chunks.all { it.length <= 90 })
        assertEquals(longLine, chunks.joinToString(" "))
    }

    @Test
    fun audioModeExitPhrasesMatchNaturalVoiceClosingsWithoutCatchingNormalAnswers() {
        assertTrue(isAudioModeExitPhrase("stop"))
        assertTrue(isAudioModeExitPhrase("That's all!"))
        assertTrue(isAudioModeExitPhrase("I'm done."))
        assertTrue(isAudioModeExitPhrase("No, nothing else."))
        assertTrue(isAudioModeExitPhrase("Exit audio mode"))

        assertFalse("Plain 'no' may answer an agent yes/no question", isAudioModeExitPhrase("no"))
        assertFalse(isAudioModeExitPhrase("stop the timer"))
        assertFalse(isAudioModeExitPhrase("open settings and turn off Wi-Fi"))
    }

    @Test
    fun normalizeStreamingFencesSuppressesUnclosedCodeBlockIntoSinglePlaceholder() {
        val midFence = "Here is a snippet:\n```kotlin\nval x = 1\nprintln(x)"
        assertEquals(
            listOf("Here is a snippet:", "Code block."),
            splitForSpeech(normalizeStreamingFences(midFence)),
        )
    }
}
