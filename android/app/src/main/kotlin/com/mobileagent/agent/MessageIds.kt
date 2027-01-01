// Kotlin - agent/MessageIds.kt - one process-wide generator for messages,
// tool rows, threads and pending ids.
package com.mobileagent.agent

import java.util.concurrent.atomic.AtomicLong

/**
 * Every id must be unique across the controller and the engine. Previously the
 * controller and [Agent] each kept their own counter with the same
 * "millis-counter" shape, so an injected queued user message and the next
 * assistant placeholder could get the same id in the same millisecond; the
 * assistant update then matched the user row (first id match) and replaced the
 * queued bubble.
 */
internal object MessageIds {
    private val seq = AtomicLong(0)

    fun next(): String = "${System.currentTimeMillis()}-${seq.incrementAndGet()}"
}
