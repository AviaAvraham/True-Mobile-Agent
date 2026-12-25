// Kotlin - agent/SettingsSaveQueueTest.kt - Phase 6 port of
// test/settings_save_queue_test.dart (2 cases)
//
// Pins the queue: a slow first save must not let a later save overtake it and
// then get overwritten by the older blob when it finally lands.
package com.mobileagent.agent

import com.mobileagent.model.Settings
import com.mobileagent.storage.SettingsStorage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SettingsSaveQueueTest {

    private class GatedSettingsStorage : SettingsStorage {
        val gate = CompletableDeferred<Unit>()
        val started = mutableListOf<String>()
        val completed = mutableListOf<String>()
        var failFirst = false
        var value: String? = null

        override suspend fun read(): String? = value

        override suspend fun write(value: String) {
            val model = Settings.fromJsonString(value).model
            started.add(model)
            if (started.size == 1) gate.await()
            if (failFirst) {
                failFirst = false
                throw IllegalStateException("disk full")
            }
            completed.add(model)
            this.value = value
        }
    }

    @Test
    fun slowFirstSaveBlocksLaterSavesInsteadOfBeingOvertaken() = runTest {
        val store = GatedSettingsStorage()
        val harness = buildAppHarness(backgroundScope, settingsStorage = store)
        try {
            val app = harness.app
            val first = backgroundScope.async {
                app.updateSettings(app.settings.value.copyWith(model = "first"))
            }
            runCurrent()
            val second = backgroundScope.async {
                app.updateSettings(app.settings.value.copyWith(model = "second"))
            }
            runCurrent()

            assertEquals(listOf("first"), store.started)
            assertTrue(store.completed.isEmpty())

            store.gate.complete(Unit)
            runCurrent()
            first.await()
            second.await()

            assertEquals(listOf("first", "second"), store.started)
            assertEquals(listOf("first", "second"), store.completed)
            assertEquals("second", app.settings.value.model)
        } finally {
            harness.cleanup()
        }
    }

    @Test
    fun failedSaveDoesNotBlockSavesBehindIt() = runTest {
        val store = GatedSettingsStorage().apply {
            gate.complete(Unit)
            failFirst = true
        }
        val harness = buildAppHarness(backgroundScope, settingsStorage = store)
        try {
            val app = harness.app
            var failure: Throwable? = null
            try {
                app.updateSettings(app.settings.value.copyWith(model = "first"))
            } catch (e: Throwable) {
                failure = e
            }
            assertTrue(failure is IllegalStateException)
            assertEquals("disk full", failure?.message)

            app.updateSettings(app.settings.value.copyWith(model = "second"))

            assertEquals(listOf("first", "second"), store.started)
            assertEquals(listOf("second"), store.completed)
            assertEquals("second", app.settings.value.model)
        } finally {
            harness.cleanup()
        }
    }
}
