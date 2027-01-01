// Kotlin - storage/ThreadStoreSaveRaceTest.kt - concurrent persists must never
// leave a torn thread file or mismatched meta sidecar.
package com.mobileagent.storage

import com.mobileagent.model.ChatMessage
import com.mobileagent.model.ChatThread
import com.mobileagent.model.Role
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ThreadStoreSaveRaceTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun concurrentSavesNeverLeaveATornThreadOrMeta() {
        val store = ThreadStore(tmp.newFolder("threads"))
        val writers = 8
        val writesPerThread = 20
        val pool = Executors.newFixedThreadPool(writers)
        val start = CountDownLatch(1)
        val done = CountDownLatch(writers)
        repeat(writers) { t ->
            pool.execute {
                try {
                    start.await()
                    repeat(writesPerThread) { w ->
                        val messages = (0 until 120).map { i ->
                            ChatMessage(
                                id = "m-$t-$w-$i",
                                role = Role.USER,
                                text = "writer=$t write=$w item=$i " + "x".repeat(200),
                            )
                        }.toMutableList()
                        store.save(ChatThread(id = "shared", title = "T$t-$w", messages = messages))
                    }
                } finally {
                    done.countDown()
                }
            }
        }
        start.countDown()
        assertTrue("writers did not finish", done.await(60, TimeUnit.SECONDS))
        pool.shutdown()

        val loaded = store.load("shared")
        assertNotNull(loaded)
        assertEquals(120, loaded!!.messages.size)
        // A saved snapshot is all from one save call, never interleaved.
        val tag = loaded.messages.first().text.substringBefore(" item=")
        assertTrue(loaded.messages.all { it.text.startsWith("$tag ") })
        val meta = store.list().single()
        assertEquals(loaded.messages.size, meta.count)
        assertEquals(loaded.title, meta.title)
    }
}
