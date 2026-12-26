// Kotlin - app/AppContainerTest.kt - Phase 6 wiring sanity (Robolectric)
package com.mobileagent.app

import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AppContainerTest {

    @Test
    fun containerExposesAppStateWrappingRunController() {
        val app = ApplicationProvider.getApplicationContext<MobileAgentApp>()
        val container = app.container
        assertSame(container, MobileAgentApp.container(app))
        assertSame(container.runController, container.appState.controller)

        // Run-owned StateFlows are projections of one owner.
        assertSame(container.runController.state, container.appState.state)
        assertSame(container.runController.running, container.appState.running)
        assertSame(container.runController.queued, container.appState.queued)
        assertSame(container.runController.threadsFlow, container.appState.threads)
        assertSame(container.runController.pendingConfirm, container.appState.pendingConfirm)
        assertSame(container.runController.commandJobs, container.appState.commandJobs)
        assertSame(container.runController.settings, container.appState.settings)
        assertSame(container.runController.memory, container.appState.memory)
        assertSame(container.runController.runtimeOverrides, container.appState.runtimeOverrides)

        // App-owned flows start in safe defaults before load().
        assertTrue(container.appState.catalog.value.isEmpty())
        assertEquals("", container.appState.catalogError.value)
        assertFalse(container.appState.catalogLoading.value)
        assertFalse(container.appState.allFiles.value)
        assertFalse(container.appState.screenControl.value)
        assertFalse(container.appState.mediaAccess.value)
        assertFalse(container.appState.calendarAccess.value)
        assertFalse(container.appState.notificationsAllowed.value)
        assertTrue(container.appState.capabilities.value.isEmpty())
        assertTrue(container.appState.device.value.isEmpty())
        assertTrue(container.appState.mcpServers.value.isEmpty())
        assertNull(container.appState.pendingExternalPrompt.value)
        assertEquals(container.appState.state.value.threadId, container.runController.state.value.threadId)
    }

    @Test
    fun appStateDelegatesRunActionsAndTestSeamToRunController() {
        val app = ApplicationProvider.getApplicationContext<MobileAgentApp>()
        val container = app.container
        val state = container.appState
        try {
            state.queue("queued hello")
            assertEquals(listOf("queued hello"), state.queued.value.map { it.text })
            assertEquals(listOf("queued hello"), container.runController.queued.value.map { it.text })
            state.cancelQueued(0)
            assertTrue(state.queued.value.isEmpty())

            state.overrideLlmEndpointForTests("http://127.0.0.1:9")
            assertEquals("http://127.0.0.1:9", state.effectiveSettings().baseUrl)
        } finally {
            state.clearLlmEndpointOverrideForTests()
        }
    }
}
