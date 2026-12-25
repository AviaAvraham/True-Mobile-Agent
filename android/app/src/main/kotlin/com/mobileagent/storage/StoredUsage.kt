// Kotlin - storage/StoredUsage.kt - sum persisted thread usage
package com.mobileagent.storage

import com.mobileagent.model.DeviceUsage
import com.mobileagent.model.Role

/** Sums Usage over every stored thread. Unreadable or missing thread files
 * are skipped, so one broken save never blanks the totals. */
fun storedDeviceUsage(store: ThreadStore): DeviceUsage {
    val metas = store.list()
    var turns = 0
    var prompt = 0
    var completion = 0
    var cached = 0
    var listCost = 0.0
    for (meta in metas) {
        val thread = store.load(meta.id) ?: continue
        for (message in thread.messages) {
            if (message.role != Role.ASSISTANT) continue
            val usage = message.usage ?: continue
            turns++
            prompt += usage.prompt
            completion += usage.completion
            cached += usage.cached
            listCost += usage.listCost
        }
    }
    return DeviceUsage(
        turns = turns,
        prompt = prompt,
        completion = completion,
        cached = cached,
        listCost = listCost,
    )
}
