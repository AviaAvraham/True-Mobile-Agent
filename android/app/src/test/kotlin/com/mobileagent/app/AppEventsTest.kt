// Kotlin - app/AppEventsTest.kt - event bus, stop/confirm broadcast, oauth, termux mapping
package com.mobileagent.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.mobileagent.AgentRunService
import com.mobileagent.ConfirmReceiver
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AppEventsTest {

    private fun TestScope.collect(events: AppEvents): MutableList<AppEvent> {
        val out = mutableListOf<AppEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            events.events.collect { out.add(it) }
        }
        return out
    }

    @Test
    fun confirmBroadcastRoutesAllowAndDeny() = runTest {
        val events = AppEvents()
        val received = collect(events)
        events.onStopBroadcast(ConfirmReceiver.ACTION_CONFIRM, true)
        events.onStopBroadcast(ConfirmReceiver.ACTION_CONFIRM, false)
        runCurrent()
        assertEquals(
            listOf(AppEvent.ConfirmAnswer(true), AppEvent.ConfirmAnswer(false)),
            received,
        )
    }

    @Test
    fun stopBroadcastRoutesControlStopped() = runTest {
        val events = AppEvents()
        val received = collect(events)
        events.onStopBroadcast(AgentRunService.ACTION_STOP, false)
        runCurrent()
        assertEquals(listOf(AppEvent.ControlStopped), received)
    }

    @Test
    fun stopBroadcastReceiverParsesIntentExtras() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val events = AppEvents()
        val received = runTestCollecting(events) {
            val allow = Intent(ConfirmReceiver.ACTION_CONFIRM).putExtra("allow", true)
            StopBroadcastReceiver(events).onReceive(ctx, allow)
            val stop = Intent(AgentRunService.ACTION_STOP)
            StopBroadcastReceiver(events).onReceive(ctx, stop)
        }
        assertEquals(
            listOf(AppEvent.ConfirmAnswer(true), AppEvent.ControlStopped),
            received,
        )
    }

    @Test
    fun oauthRedirectIsStoredAndEmittedForColdAndWarmStarts() = runTest {
        val events = AppEvents()
        val received = collect(events)
        val cold = "com.googleusercontent.apps.498086483379-h93i8ikkr6cnmhjnapcrf5acir6jjcs0://callback?code=1"
        val warm = "com.googleusercontent.apps.498086483379-h93i8ikkr6cnmhjnapcrf5acir6jjcs0://callback?code=2"

        events.onOAuthUri(cold)
        assertEquals(cold, events.takeOAuthRedirect())
        assertNull(events.takeOAuthRedirect())
        events.onOAuthUri(warm)
        events.onOAuthUri("https://not-oauth.example/x")
        runCurrent()

        assertEquals(warm, events.takeOAuthRedirect())
        assertNull(events.takeOAuthRedirect())
        assertEquals(
            listOf(AppEvent.OAuthRedirect(cold), AppEvent.OAuthRedirect(warm)),
            received,
        )
    }

    @Test
    fun appContainerHandlesColdAndWarmOAuthIntents() = runTest {
        val app = ApplicationProvider.getApplicationContext<MobileAgentApp>()
        val container = app.container
        val received = collect(container.events)
        val coldUri = Uri.parse(
            "com.googleusercontent.apps.498086483379-h93i8ikkr6cnmhjnapcrf5acir6jjcs0://callback?code=cold",
        )
        val warmUri = Uri.parse(
            "com.googleusercontent.apps.498086483379-h93i8ikkr6cnmhjnapcrf5acir6jjcs0://callback?code=warm",
        )
        container.onOAuthIntent(Intent(Intent.ACTION_VIEW, coldUri))
        assertEquals(coldUri.toString(), container.facade.takeOAuthRedirect())
        container.onOAuthIntent(Intent(Intent.ACTION_VIEW, warmUri))
        runCurrent()
        assertEquals(warmUri.toString(), container.facade.takeOAuthRedirect())
        assertEquals(
            listOf(
                AppEvent.OAuthRedirect(coldUri.toString()),
                AppEvent.OAuthRedirect(warmUri.toString()),
            ),
            received,
        )
    }

    @Test
    fun foregroundTransitionToResumedEmitsResumesAsWellAsNotifying() = runTest {
        val events = AppEvents()
        val resumes = mutableListOf<Unit>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            events.resumes.collect { resumes.add(it) }
        }
        events.setForeground(true)
        events.setForeground(true)
        events.setForeground(false)
        events.setForeground(true)
        runCurrent()
        assertEquals(2, resumes.size)
        assertTrue(events.isInForeground)
    }

    @Test
    fun permissionsChangedEmitsEvent() = runTest {
        val events = AppEvents()
        val received = collect(events)
        events.onPermissionsChanged()
        runCurrent()
        assertEquals(listOf(AppEvent.PermissionsChanged), received)
    }

    @Test
    fun termuxEventsMapPayloads() = runTest {
        val events = AppEvents()
        val received = collect(events)
        events.onTermuxEvent("termuxStarted", mapOf("jobId" to 1001))
        events.onTermuxEvent(
            "termuxOutput",
            mapOf("jobId" to 1001, "delta" to "hello\n"),
        )
        events.onTermuxEvent(
            "termuxDone",
            mapOf("jobId" to 1001, "title" to "build", "ok" to true, "exit_code" to 0),
        )
        // Noise the old Dart handler ignored.
        events.onTermuxEvent("termuxOutput", mapOf("jobId" to 1001, "delta" to ""))
        events.onTermuxEvent("termuxStarted", emptyMap())
        runCurrent()

        assertEquals(3, received.size)
        val started = received[0] as AppEvent.TermuxStarted
        assertEquals(1001, started.jobId)
        assertEquals(mapOf("jobId" to 1001), started.args)
        val output = received[1] as AppEvent.TermuxOutput
        assertEquals(1001, output.jobId)
        assertEquals("hello\n", output.delta)
        assertEquals(mapOf("jobId" to 1001, "delta" to "hello\n"), output.args)
        val done = received[2] as AppEvent.TermuxDone
        assertEquals(1001, done.jobId)
        assertEquals("build", done.args["title"])
        assertEquals(true, done.args["ok"])
    }

    @Test
    fun appContainerWiresHooksAndForegroundState() {
        val app = ApplicationProvider.getApplicationContext<MobileAgentApp>()
        val container = app.container
        container.onActivityResumed()
        assertTrue(container.events.isInForeground)
        container.onActivityPaused()
        assertFalse(container.events.isInForeground)
    }

    private fun runTestCollecting(
        events: AppEvents,
        block: () -> Unit,
    ): List<AppEvent> {
        val out = mutableListOf<AppEvent>()
        runTest {
            val received = collect(events)
            block()
            runCurrent()
            out.addAll(received)
        }
        return out
    }
}
