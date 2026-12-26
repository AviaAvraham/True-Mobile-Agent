// Kotlin - platform/ActivityGatewayTest.kt - no-activity errors, deferred waiters, cancellation
package com.mobileagent.platform

import com.mobileagent.app.AppEvent
import com.mobileagent.app.AppEvents
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class ActivityGatewayTest {

    private class RecordingLaunchers : ActivityLaunchers {
        var pickLaunches = 0
        val imagePickSources = mutableListOf<String>()
        val permissionLaunches = mutableListOf<Pair<List<String>, Int>>()
        override fun launchPickFile() {
            pickLaunches++
        }

        override fun launchPickImage(source: String) {
            imagePickSources.add(source)
        }

        override fun launchPermissions(permissions: Array<String>, requestCode: Int) {
            permissionLaunches.add(permissions.toList() to requestCode)
        }
    }

    private fun TestScope.collect(events: AppEvents): MutableList<AppEvent> {
        val out = mutableListOf<AppEvent>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            events.events.collect { out.add(it) }
        }
        return out
    }

    @Test
    fun callsWithoutActivityFailWithNoActivityError() = runTest {
        val gateway = ActivityGateway(AppEvents(), mainDispatcher = StandardTestDispatcher(testScheduler))
        val pickError = runCatching { gateway.pickFileUri() }.exceptionOrNull()
        assertTrue(pickError is IllegalStateException)
        assertEquals(ActivityGateway.noActivityMessage("pickFile"), pickError!!.message)

        val requestError = runCatching {
            gateway.requestPermissions(arrayOf("p"), ActivityGateway.REQUEST_MEDIA)
        }.exceptionOrNull()
        assertEquals(ActivityGateway.noActivityMessage("requestPermissions"), requestError!!.message)

        val awaitedError = runCatching {
            gateway.requestPermissionResult(arrayOf("p"), ActivityGateway.REQUEST_LOCATION)
        }.exceptionOrNull()
        assertEquals(ActivityGateway.noActivityMessage("requestPermissions"), awaitedError!!.message)

        val activityError = runCatching { gateway.requireActivity("speech") }.exceptionOrNull()
        assertEquals(ActivityGateway.noActivityMessage("speech"), activityError!!.message)
    }

    @Test
    fun pickFileCompletesFromMainDispatchedCallbackWithoutDeadlock() = runTest(timeout = 5.seconds) {
        val main = StandardTestDispatcher(testScheduler)
        val gateway = ActivityGateway(AppEvents(), mainDispatcher = main)
        val launchers = RecordingLaunchers()
        gateway.attachLaunchersForTest(launchers)

        val pick = async { gateway.pickFileUri() }
        runCurrent()
        assertEquals(1, launchers.pickLaunches)

        // The picker answer arrives from the main looper while the caller waits.
        launch(main) { gateway.onPickResultUri("content://docs/1") }
        assertEquals("content://docs/1", pick.await())
    }

    @Test
    fun pickImageCompletesAndIsIgnoredWhileInFlight() = runTest(timeout = 5.seconds) {
        val main = StandardTestDispatcher(testScheduler)
        val gateway = ActivityGateway(AppEvents(), mainDispatcher = main)
        val launchers = RecordingLaunchers()
        gateway.attachLaunchersForTest(launchers)

        val pick = async { gateway.pickImageUri("camera") }
        runCurrent()
        assertEquals(listOf("camera"), launchers.imagePickSources)
        // A second concurrent pick is ignored (returns null immediately).
        assertEquals(null, gateway.pickImageUri("gallery"))

        launch(main) { gateway.onPickImageResultUri("content://img/1") }
        assertEquals("content://img/1", pick.await())
    }

    @Test
    fun pickFileCancellationClearsWaiterAndAllowsNextPick() = runTest {
        val main = StandardTestDispatcher(testScheduler)
        val gateway = ActivityGateway(AppEvents(), mainDispatcher = main)
        val launchers = RecordingLaunchers()
        gateway.attachLaunchersForTest(launchers)

        val pick = async { gateway.pickFileUri() }
        runCurrent()
        pick.cancel()
        runCurrent()
        assertTrue(pick.isCancelled)

        // A late callback must not poison the next request.
        gateway.onPickResultUri("late")
        val second = async { gateway.pickFileUri() }
        runCurrent()
        assertEquals(2, launchers.pickLaunches)
        launch(main) { gateway.onPickResultUri("fresh") }
        assertEquals("fresh", second.await())
    }

    @Test
    fun awaitedPermissionCompletesAndBroadcastCodesEmitEvent() = runTest {
        val events = AppEvents()
        val received = collect(events)
        val gateway = ActivityGateway(events, mainDispatcher = StandardTestDispatcher(testScheduler))
        val launchers = RecordingLaunchers()
        gateway.attachLaunchersForTest(launchers)

        val location = async {
            gateway.requestPermissionResult(
                arrayOf(android.Manifest.permission.ACCESS_FINE_LOCATION),
                ActivityGateway.REQUEST_LOCATION,
            )
        }
        runCurrent()
        gateway.onPermissionResult(ActivityGateway.REQUEST_LOCATION, mapOf("fine" to true))
        assertTrue(location.await())
        runCurrent()
        assertTrue("awaited codes must not emit PermissionResult", received.isEmpty())

        gateway.requestPermissions(
            arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),
            ActivityGateway.REQUEST_NOTIFICATIONS,
        )
        runCurrent()
        assertEquals(
            listOf(android.Manifest.permission.POST_NOTIFICATIONS) to ActivityGateway.REQUEST_NOTIFICATIONS,
            launchers.permissionLaunches.last(),
        )
        gateway.onPermissionResult(ActivityGateway.REQUEST_NOTIFICATIONS, mapOf("notif" to false))
        gateway.onPermissionResult(ActivityGateway.REQUEST_MEDIA, mapOf("img" to true))
        runCurrent()
        assertEquals(
            listOf(AppEvent.PermissionResult(false), AppEvent.PermissionResult(true)),
            received,
        )
    }

    @Test
    fun permissionCancellationClearsWaiter() = runTest {
        val gateway = ActivityGateway(AppEvents(), mainDispatcher = StandardTestDispatcher(testScheduler))
        gateway.attachLaunchersForTest(RecordingLaunchers())
        val waiter = async {
            gateway.requestPermissionResult(arrayOf("p"), ActivityGateway.REQUEST_AUDIO)
        }
        runCurrent()
        waiter.cancel()
        runCurrent()
        assertTrue(waiter.isCancelled)
        // Late answer ignored; a fresh request on the same code still works.
        gateway.onPermissionResult(ActivityGateway.REQUEST_AUDIO, mapOf("p" to true))
        val fresh = async {
            gateway.requestPermissionResult(arrayOf("p"), ActivityGateway.REQUEST_AUDIO)
        }
        runCurrent()
        gateway.onPermissionResult(ActivityGateway.REQUEST_AUDIO, mapOf("p" to false))
        assertEquals(false, fresh.await())
    }

    @Test
    fun detachCompletesWaitersAndInvokesHook() = runTest {
        val gateway = ActivityGateway(AppEvents(), mainDispatcher = StandardTestDispatcher(testScheduler))
        gateway.attachLaunchersForTest(RecordingLaunchers())
        var detached = 0
        gateway.onDetach = { detached++ }

        val pick = async { gateway.pickFileUri() }
        runCurrent()
        gateway.detachForTest()
        assertNull(pick.await())
        assertEquals(1, detached)
        assertNull(gateway.activityOrNull())

        val error = runCatching { gateway.pickFileUri() }.exceptionOrNull()
        assertEquals(ActivityGateway.noActivityMessage("pickFile"), error!!.message)
    }
}
