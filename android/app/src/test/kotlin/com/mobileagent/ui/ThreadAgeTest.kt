// Kotlin - ui/ThreadAgeTest.kt - drawer relative-time labels match Dart.
package com.mobileagent.ui

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant

class ThreadAgeTest {

    @Test
    fun relativeAgeMatchesDartBuckets() {
        val now = Instant.parse("2026-01-01T12:00:00Z")
        assertEquals("now", relativeThreadAge(now.minusSeconds(30), now))
        assertEquals("1m ago", relativeThreadAge(now.minusSeconds(60), now))
        assertEquals("3m ago", relativeThreadAge(now.minusSeconds(180), now))
        assertEquals("1h ago", relativeThreadAge(now.minusSeconds(3600), now))
        assertEquals("2d ago", relativeThreadAge(now.minusSeconds(2 * 86400), now))
    }
}
