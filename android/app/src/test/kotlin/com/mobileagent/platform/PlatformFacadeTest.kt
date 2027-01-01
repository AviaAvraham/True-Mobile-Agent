// Kotlin - platform/PlatformFacadeTest.kt - typed facade behaviour, fakes, error strings
package com.mobileagent.platform

import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.mobileagent.PromptReceiver
import com.mobileagent.app.AppEvents
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PlatformFacadeTest {

    private class Harness {
        val ctx: Context = ApplicationProvider.getApplicationContext()
        val events = AppEvents()
        val gateway = ActivityGateway(events, mainDispatcher = Dispatchers.Unconfined)
        val ui = FakeUiBackend()
        val web = FakeWebBackend()
        val commands = FakeCommandBackend()
        val runService = FakeRunServiceBackend()
        val cipher = FakePlatformCipher()
        val clipboard = FakeClipboardBackend()
        val pickedFiles = FakePickedFileStore()
        val facade = PlatformFacade(
            appContext = ctx,
            events = events,
            gateway = gateway,
            ui = ui,
            web = web,
            commands = commands,
            runService = runService,
            cipher = cipher,
            clipboard = clipboard,
            pickedFiles = pickedFiles,
            ioDispatcher = Dispatchers.Unconfined,
            mainDispatcher = Dispatchers.Unconfined,
        )
    }

    @Test
    fun capabilitiesMatchOldBridgeShape() = runBlocking {
        val map = Harness().facade.capabilities()
        assertEquals("android", map["platform"])
        assertEquals(true, map["files"])
        assertEquals(true, map["media"])
        assertEquals(true, map["apps"])
        assertEquals(true, map["clipboard"])
        assertEquals(true, map["screenControl"])
        assertEquals(true, map["browser"])
        assertEquals(true, map["calendar"])
        assertEquals(true, map["screenshots"])
    }

    @Test
    fun accessibilityStatusUsesUiBackendConnectedState() = runBlocking {
        val h = Harness()
        h.ui.connected = true
        val status = h.facade.accessibilityStatus()
        assertEquals(setOf("enabled", "connected"), status.keys)
        assertTrue(status["connected"] == true)
        assertFalse(h.facade.accessibilityEnabled())
    }

    @Test
    fun uiTreeAndGesturesDelegateWithExactArgs() = runBlocking {
        val h = Harness()
        assertEquals("tree", h.facade.ui(100))
        assertEquals("[]", h.facade.findUi("Save", 4))
        assertEquals("{\"found\":false}", h.facade.scrollTo("End", 3, false))
        assertEquals("{\"found\":false}", h.facade.waitFor("Done", 250))
        assertEquals("none", h.facade.screenHash())
        assertEquals("{\"ok\":true}", h.facade.runSteps("[{\"op\":\"tap\"}]"))
        assertEquals(mapOf("captureId" to 1), h.facade.captureUi(50, "old"))
        assertEquals(
            mapOf("ok" to true),
            h.facade.uiAct("tap", 7L, 2, "0/1", "Save", "txt", clear = true, forward = false),
        )
        assertEquals(mapOf("ok" to true), h.facade.tapUiText("Save", 1))
        assertEquals(mapOf("ok" to true, "submitted" to true), h.facade.typeText("hi", submit = true))
        assertTrue(h.facade.press("back"))
        assertTrue(h.facade.tap(10.5, 20.5))
        assertTrue(h.facade.longPress(11.5, 21.5))
        assertTrue(h.facade.swipe(1.5, 2.5, 3.5, 4.5, 250))
        assertEquals(mapOf("base64" to "img"), h.facade.screenshot(800, 70))

        assertEquals("dumpUi:100", h.ui.calls[0])
        assertTrue(h.ui.calls.contains("findUi:Save:4"))
        assertTrue(h.ui.calls.contains("scrollTo:End:3:false"))
        assertTrue(h.ui.calls.contains("captureUi:50:old"))
        assertTrue(h.ui.calls.contains("actOnUi:tap:7:2:0/1:Save:txt:true:false"))
        assertTrue(h.ui.calls.contains("tap:10.5:20.5"))
        assertTrue(h.ui.calls.contains("swipe:1.5:2.5:3.5:4.5:250"))
        assertTrue(h.ui.calls.contains("screenshot:800:70"))
    }

    @Test
    fun webBackendDelegates() = runBlocking {
        val h = Harness()
        assertEquals(mapOf("ok" to true, "url" to "https://x"), h.facade.webOpen("https://x"))
        assertEquals("https://x", h.facade.webSnapshot()["url"])
        assertEquals(mapOf("ok" to true), h.facade.webClick(2))
        assertEquals(mapOf("ok" to true), h.facade.webType(2, "q", submit = true))
        assertEquals("1", h.facade.webEval("1+0")["value"])
        h.facade.webClose()
        assertEquals(
            listOf("open:https://x", "snapshot", "click:2", "type:2:q:true", "eval:1+0", "close"),
            h.web.calls,
        )
    }

    @Test
    fun commandsAndRunsDelegate() = runBlocking {
        val h = Harness()
        val result = h.facade.runCommand("ls -la", workdir = "  ", timeoutSec = 30, stream = true, title = "T")
        assertEquals("done", result["stdout"])
        assertEquals("ls -la", h.commands.lastRun?.command)
        assertNull(h.commands.lastRun?.workdir)
        assertEquals(30, h.commands.lastRun?.timeoutSec)
        assertEquals(true, h.commands.lastRun?.stream)
        assertEquals("T", h.commands.lastRun?.title)

        h.facade.runCommand("pwd")
        assertEquals(120, h.commands.lastRun?.timeoutSec)
        assertEquals(false, h.commands.lastRun?.stream)
        assertEquals("", h.commands.lastRun?.title)

        h.commands.detachResult = true
        assertTrue(h.facade.detachCommand(1001))
        assertEquals("detach:1001", h.commands.calls.last())

        assertTrue(h.facade.startRun("Job"))
        assertEquals("Job", h.runService.startedTitle)
        assertTrue(h.runService.active)
        assertTrue(h.ui.calls.contains("setRunActive:true"))

        h.commands.hasDetached = true
        h.facade.stopRun()
        assertFalse(h.runService.active)
        assertEquals(0, h.runService.stopCalls)
        assertTrue(h.ui.calls.contains("setRunActive:false"))

        h.commands.hasDetached = false
        h.facade.stopRun()
        assertEquals(1, h.runService.stopCalls)

        h.runService.failStart = true
        assertFalse(h.facade.startRun("Boom"))
    }

    @Test
    fun pickFileWaitsForPickerCallbackAndImports() = runBlocking {
        val h = Harness()
        var launches = 0
        h.gateway.attachLaunchersForTest(object : ActivityLaunchers {
            override fun launchPickFile() {
                launches++
                h.gateway.onPickResultUri("content://docs/1")
            }

            override fun launchPermissions(permissions: Array<String>, requestCode: Int) {}
        })
        val picked = h.facade.pickFile()
        assertNotNull(picked)
        assertEquals("/cache/picked/file.txt", picked!!["path"])
        assertEquals("content://docs/1", h.pickedFiles.imported)
        assertEquals(1, launches)
    }

    @Test
    fun pickImageEncodesCameraPhotoThroughTheGateway() = runBlocking {
        val h = Harness()
        val png = java.io.File.createTempFile("picked", ".png").apply {
            writeBytes(java.util.Base64.getDecoder().decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=",
            ))
            deleteOnExit()
        }
        h.pickedFiles.result = mapOf(
            "path" to png.absolutePath,
            "mime" to "image/png",
            "size" to png.length(),
            "name" to "photo.png",
        )
        var sourceSeen: String? = null
        h.gateway.attachLaunchersForTest(object : ActivityLaunchers {
            override fun launchPickFile() {}
            override fun launchPickImage(source: String) {
                sourceSeen = source
                h.gateway.onPickImageResultUri("content://img/1")
            }
            override fun launchPermissions(permissions: Array<String>, requestCode: Int) {}
        })
        val picked = h.facade.pickImage("camera", 1400)
        assertNotNull(picked)
        assertEquals("camera", sourceSeen)
        assertEquals("photo.png", picked!!["name"])
        // ImageOps re-encodes to JPEG, so the attachment MIME must be JPEG too.
        assertEquals("image/jpeg", picked["mime"])
        val bytes = java.util.Base64.getDecoder().decode(picked["base64"] as String)
        assertEquals(0xFF.toByte(), bytes[0])
        assertEquals(0xD8.toByte(), bytes[1])
        assertTrue((picked["base64"] as String).isNotEmpty())
        assertEquals("content://img/1", h.pickedFiles.imported)
    }

    @Test
    fun pickImageReturnsNullWhenUserCancels() = runBlocking {
        val h = Harness()
        h.gateway.attachLaunchersForTest(object : ActivityLaunchers {
            override fun launchPickFile() {}
            override fun launchPickImage(source: String) {
                h.gateway.onPickImageResultUri(null)
            }
            override fun launchPermissions(permissions: Array<String>, requestCode: Int) {}
        })
        assertNull(h.facade.pickImage("gallery"))
        assertNull(h.pickedFiles.imported)
    }

    @Test
    fun pickFileReturnsNullWhenUserCancels() = runBlocking {
        val h = Harness()
        h.gateway.attachLaunchersForTest(object : ActivityLaunchers {
            override fun launchPickFile() {
                h.gateway.onPickResultUri(null)
            }

            override fun launchPermissions(permissions: Array<String>, requestCode: Int) {}
        })
        assertNull(h.facade.pickFile())
        assertNull(h.pickedFiles.imported)
    }

    @Test
    fun cipherClipboardAndPromptsDelegate() = runBlocking {
        val h = Harness()
        assertEquals("enc:secret", h.facade.secureEncrypt("secret"))
        assertEquals("secret", h.facade.secureDecrypt("enc:secret"))
        h.cipher.failDecrypt = true
        val decryptError = runCatching { h.facade.secureDecrypt("enc:x") }.exceptionOrNull()
        assertEquals("bad ciphertext", decryptError?.message)

        assertEquals(mapOf("ok" to true), h.facade.clipboard("set", "abc"))
        assertEquals(mapOf("ok" to true, "text" to "abc"), h.facade.clipboard("get"))
        h.clipboard.value = null
        assertEquals(
            mapOf(
                "ok" to false,
                "reason" to "Android only lets the app in front read the clipboard. Open the app that holds the text, then try again.",
            ),
            h.facade.clipboard("get"),
        )

        PromptReceiver.store(h.ctx, "check the weather")
        assertEquals("check the weather", h.facade.takePrompt())
        assertNull(h.facade.takePrompt())

        h.events.storeOAuthRedirect("com.googleusercontent.apps.x://cb?code=1")
        assertEquals("com.googleusercontent.apps.x://cb?code=1", h.facade.takeOAuthRedirect())
        assertNull(h.facade.takeOAuthRedirect())
    }

    @Test
    fun notifyConfirmSuppressedInForegroundAndDismissed() = runBlocking {
        val h = Harness()
        val nm = h.ctx.getSystemService(NotificationManager::class.java)
        val shadow = shadowOf(nm)
        val before = shadow.size()

        h.events.setForeground(true)
        h.facade.notifyConfirm("Allow?", "run tool")
        assertEquals(before, shadow.size())

        h.events.setForeground(false)
        h.facade.notifyConfirm("Allow?", "run tool")
        assertEquals(before + 1, shadow.size())

        h.facade.dismissConfirm()
        assertEquals(before, shadow.size())
    }

    @Test
    fun controlSessionIndicatorMethodsDelegateOnMain() = runBlocking {
        val h = Harness()
        h.facade.hideControlIndicator()
        h.facade.armControlIndicator()
        h.facade.showControlIndicator("Working")
        assertTrue(h.facade.startControlSession())
        h.facade.stopControlSession()
        assertEquals(
            listOf(
                "setRunActive:false",
                "setRunActive:true",
                "showIndicator:Working",
                "startControlSession",
                "stopControlSession",
            ),
            h.ui.calls,
        )
    }

    @Test
    fun errorsKeepOldBridgeMessages() = runBlocking {
        val h = Harness()

        assertEquals("path is required", failure { h.facade.encodeImage("") })
        assertEquals(
            "File not found: /no/such/file.png",
            failure { h.facade.encodeImage("/no/such/file.png") },
        )
        assertEquals("search text is required", failure { h.facade.openApp("  ") })
        assertEquals("APK not found: /no/such.apk", failure { h.facade.installApk("/no/such.apk") })

        val notApk = File(h.ctx.cacheDir, "not-an-apk.txt").apply { writeText("x") }
        assertEquals(
            "Not an APK file: ${notApk.absolutePath}",
            failure { h.facade.installApk(notApk.absolutePath) },
        )

        assertEquals(
            "Calendar access is not granted. Ask the user to allow it in Settings.",
            failure { h.facade.calendar() },
        )
        assertEquals(
            "Calendar access is not granted. Ask the user to allow it in Settings.",
            failure { h.facade.calendars() },
        )

        assertEquals(
            ActivityGateway.noActivityMessage("currentLocation"),
            failure { h.facade.currentLocation() },
        )
        assertEquals(
            ActivityGateway.noActivityMessage("speech"),
            failure { h.facade.speech() },
        )
        assertEquals(
            ActivityGateway.noActivityMessage("openUrl"),
            failure { h.facade.openUrl("https://example.com") },
        )
        assertEquals(
            ActivityGateway.noActivityMessage("openExternalUrl"),
            failure { h.facade.openExternalUrl("https://example.com") },
        )
        assertEquals(
            ActivityGateway.noActivityMessage("requestAllFiles"),
            failure { h.facade.requestAllFiles() },
        )
        assertEquals(
            ActivityGateway.noActivityMessage("openAccessibilitySettings"),
            failure { h.facade.openAccessibilitySettings() },
        )
        assertEquals(
            ActivityGateway.noActivityMessage("requestPermissions"),
            failure { h.facade.requestNotifications() },
        )
        assertEquals(
            ActivityGateway.noActivityMessage("pickFile"),
            failure { h.facade.pickFile() },
        )
        assertEquals(
            ActivityGateway.noActivityMessage("pickImage"),
            failure { h.facade.pickImage("camera") },
        )
    }

    @Test
    fun scheduleAndCancelRoutineDelegate() = runBlocking {
        val h = Harness()
        assertTrue(
            h.facade.scheduleRoutine(
                id = "r1",
                atMillis = System.currentTimeMillis() + 60_000L,
                prompt = "ping",
                daily = false,
                hour = 7,
                minute = 30,
            ),
        )
        h.facade.cancelRoutine("r1")
    }

    private suspend fun failure(block: suspend () -> Unit): String? {
        try {
            block()
        } catch (e: AssertionError) {
            throw e
        } catch (e: Throwable) {
            return e.message
        }
        fail("expected failure")
        return null
    }
}
