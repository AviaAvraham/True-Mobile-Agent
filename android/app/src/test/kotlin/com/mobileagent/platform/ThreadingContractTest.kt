// Kotlin - platform/ThreadingContractTest.kt - main-callback waits, cancellation, off-thread work
package com.mobileagent.platform

import androidx.test.core.app.ApplicationProvider
import com.mobileagent.app.AppEvents
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.seconds

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ThreadingContractTest {

    private fun facade(
        events: AppEvents,
        gateway: ActivityGateway,
        ui: FakeUiBackend = FakeUiBackend(),
        clipboard: FakeClipboardBackend = FakeClipboardBackend(),
        pickedFiles: FakePickedFileStore = FakePickedFileStore(),
        io: kotlinx.coroutines.CoroutineDispatcher,
        main: kotlinx.coroutines.CoroutineDispatcher,
    ): PlatformFacade = PlatformFacade(
        appContext = ApplicationProvider.getApplicationContext(),
        events = events,
        gateway = gateway,
        ui = ui,
        web = FakeWebBackend(),
        commands = FakeCommandBackend(),
        runService = FakeRunServiceBackend(),
        cipher = FakePlatformCipher(),
        clipboard = clipboard,
        pickedFiles = pickedFiles,
        tts = FakeTtsBackend(),
        ioDispatcher = io,
        mainDispatcher = main,
    )

    @Test
    fun methodWaitingOnMainCallbackCompletesFromRunTestWithoutDeadlock() = runTest(timeout = 5.seconds) {
        val events = AppEvents()
        val main = StandardTestDispatcher(testScheduler)
        val gateway = ActivityGateway(events, mainDispatcher = main)
        val callbackScope = CoroutineScope(main)
        var launches = 0
        gateway.attachLaunchersForTest(object : ActivityLaunchers {
            override fun launchPickFile() {
                launches++
                // The picker answer is delivered later on the main dispatcher.
                callbackScope.launch { gateway.onPickResultUri("content://docs/42") }
            }

            override fun launchPermissions(permissions: Array<String>, requestCode: Int) {}
        })
        val pickedFiles = FakePickedFileStore()
        val facade = facade(
            events, gateway,
            pickedFiles = pickedFiles,
            io = Dispatchers.Unconfined,
            main = main,
        )

        // Calling from the test/main dispatcher: a latch-based wait would
        // deadlock here because the callback also needs the main dispatcher.
        val result = facade.pickFile()
        assertEquals(1, launches)
        assertEquals("/cache/picked/file.txt", result?.get("path"))
        assertEquals("content://docs/42", pickedFiles.imported)
        callbackScope.cancel()
    }

    @Test
    fun cancellingPickWaitClearsGatewayForNextRequest() = runTest {
        val events = AppEvents()
        val main = StandardTestDispatcher(testScheduler)
        val gateway = ActivityGateway(events, mainDispatcher = main)
        gateway.attachLaunchersForTest(object : ActivityLaunchers {
            override fun launchPickFile() {}
            override fun launchPermissions(permissions: Array<String>, requestCode: Int) {}
        })
        val facade = facade(
            events, gateway,
            io = Dispatchers.Unconfined,
            main = main,
        )
        val job = launch { facade.pickFile() }
        runCurrent()
        assertFalse(job.isCompleted)
        job.cancel()
        runCurrent()
        assertTrue(job.isCancelled)

        val next = async { gateway.pickFileUri() }
        runCurrent()
        launch(main) { gateway.onPickResultUri("content://next") }
        assertEquals("content://next", next.await())
    }

    @Test
    fun mainDispatcherMethodsRunThroughProvidedMainDispatcher() = runTest {
        val main = StandardTestDispatcher(testScheduler)
        val gateway = ActivityGateway(AppEvents(), mainDispatcher = main)
        val clipboard = FakeClipboardBackend().apply { value = "clip" }
        val facade = facade(
            AppEvents(), gateway,
            clipboard = clipboard,
            io = Dispatchers.Unconfined,
            main = main,
        )
        val job = async { facade.clipboard("get") }
        runCurrent()
        assertTrue(job.isCompleted)
        assertEquals(mapOf("ok" to true, "text" to "clip"), job.await())
        assertEquals(listOf("get"), clipboard.calls)
    }

    @Test
    fun cancellingFacadeCallInterruptsBlockingBackend() = runBlocking {
        val started = CountDownLatch(1)
        val interrupted = AtomicBoolean(false)
        val release = CountDownLatch(1)
        val ui = FakeUiBackend().apply {
            dumpHandler = {
                started.countDown()
                try {
                    release.await()
                } catch (e: InterruptedException) {
                    interrupted.set(true)
                    throw e
                }
                "late"
            }
        }
        val gateway = ActivityGateway(AppEvents(), mainDispatcher = Dispatchers.Unconfined)
        val facade = facade(
            AppEvents(), gateway,
            ui = ui,
            io = Dispatchers.IO,
            main = Dispatchers.Unconfined,
        )
        val job = launch(Dispatchers.Default) { facade.ui() }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        withTimeout(5_000) { job.cancelAndJoin() }
        release.countDown()
        assertTrue(job.isCancelled)
        assertTrue("runInterruptible must interrupt the blocking backend", interrupted.get())
    }
}
