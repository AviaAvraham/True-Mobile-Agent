// Kotlin - agent/MessageIdsTest.kt - shared id generator stays unique under
// concurrent calls within the same millisecond.
package com.mobileagent.agent

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap

class MessageIdsTest {

    @Test
    fun idsStayUniqueAcrossThreadsWithinTheSameMillisecond() {
        val seen = ConcurrentHashMap.newKeySet<String>()
        val threads = List(4) {
            Thread { repeat(2_000) { seen.add(MessageIds.next()) } }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        assertEquals(8_000, seen.size)
    }
}
