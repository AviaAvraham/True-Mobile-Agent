// Kotlin - A11yOverlayE2eTest.kt - Phase 8b instrumentation E2E: the real
// accessibility service, the screen-control overlay bar lifecycle and its
// app-scoped ControlStopped route (port of the a11y/overlay/indicator half of
// tools/ui-cases/run-lifecycle.case.ps1 + the bar detection from
// tools/overlay-proof.ps1), plus background/foreground while a run is live.
//
// The overlay bar is a TYPE_ACCESSIBILITY_OVERLAY window of the bare package:
// it is counted from `dumpsys window windows` via the retained UiAutomation
// shell (never uiautomator dump while the bar is up: MIUI tears the a11y
// service down on a dump). The bar's Stop pill ACTION_UP handler calls
// A11yService.onStopRequested (wired by AppContainer to AppEvent.ControlStopped)
// then stopControlSession(); the stop-pill test drives that exact hook plus
// stopControlSession because the pill is not a clickable accessibility node
// and a uiautomator dump would drop the bar before it could be tapped.
package com.mobileagent

import android.app.UiAutomation
import android.os.Build
import android.util.Base64
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.mobileagent.app.AppEvent
import com.mobileagent.support.A11yTestSupport
import com.mobileagent.support.AppHarness
import com.mobileagent.support.ScreenshotOnFailureRule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(AndroidJUnit4::class)
class A11yOverlayE2eTest {

    @get:Rule(order = 0)
    val screenshotRule = ScreenshotOnFailureRule()

    @get:Rule(order = 1)
    val composeRule = createAndroidComposeRule<MainActivity>()

    private lateinit var harness: AppHarness
    private lateinit var uiAutomation: UiAutomation

    private val facade get() = harness.app.container.facade
    private val packageName get() = harness.app.packageName

    @Before
    fun setUp() {
        harness = AppHarness(composeRule)
        harness.start()
        harness.prepareChat()
        uiAutomation = A11yTestSupport.uiAutomation()
    }

    @After
    fun tearDown() {
        try {
            if (harness.appState.running.value) harness.appState.stop()
        } catch (_: Throwable) {
        }
        try {
            runBlocking { facade.stopControlSession() }
        } catch (_: Throwable) {
        }
        harness.close()
    }

    @Test
    fun screenControlBarIsUpDuringRunAndClearsWithinTwoSecondsOfStop() {
        A11yTestSupport.assumeAccessibilityBound(facade, harness.app)
        runBlocking { facade.stopControlSession() }
        A11yTestSupport.waitForOverlay(
            uiAutomation, packageName, wantUp = false, timeoutMs = 3_000,
        )

        // A run held open by a scripted reply, so the mid-run sample is
        // deterministic even when emulator frames take seconds.
        val release = harness.newHold()
        harness.queueTurn(
            text = "late scripted reply",
            stream = true,
            holdBeforeHeaders = release,
        )
        harness.sendPrompt("hold the run for the overlay check")
        harness.waitForTag("stop_button", 60_000)
        assertTrue("the run must be live before starting the session", harness.appState.running.value)

        // A1: opening a screen-control session raises the overlay bar.
        val started = runBlocking { facade.startControlSession() }
        assertTrue("startControlSession must bind to the live accessibility service", started)
        val upMs = A11yTestSupport.waitForOverlay(
            uiAutomation, packageName, wantUp = true, timeoutMs = 5_000,
        )
        assertTrue(
            "the screen-control bar should be an overlay window of $packageName " +
                "(waited ${upMs}ms)",
            upMs >= 0,
        )
        println("overlay bar up ${upMs}ms after startControlSession")

        // A2: the bar is still up later in the same run.
        Thread.sleep(900)
        assertTrue("the run must still be active for the mid-run sample", harness.appState.running.value)
        val midCount = A11yTestSupport.overlayWindowCount(uiAutomation, packageName)
        assertTrue("the screen-control bar must still be up mid-run (count=$midCount)", midCount >= 1)

        // D/E: stop through the real composer Stop button; the bar must clear
        // within the 2 s requirement and the composer return to idle Send.
        if (harness.inputValue().isNotEmpty()) harness.replaceInput("")
        harness.waitForTag("stop_button", 60_000)
        val t0 = System.currentTimeMillis()
        harness.clickTag("stop_button")
        val clearedMs = A11yTestSupport.waitForOverlay(
            uiAutomation, packageName, wantUp = false, timeoutMs = 8_000, startedAtMs = t0,
        )
        harness.waitForSendIdle(60_000)
        assertFalse("the run must be idle after Stop", harness.appState.running.value)
        assertEquals("Send message", harness.contentDescriptionOfTag("send_button"))
        assertEquals(0, harness.countTag("status_text"))
        assertTrue("the screen-control bar was still up 8 s after Stop", clearedMs >= 0)
        assertTrue(
            "the screen-control bar took ${clearedMs}ms to clear after Stop (> 2000 ms)",
            clearedMs <= 2_000,
        )
        println("screen-control bar gone ${clearedMs}ms after Stop")
    }

    @Test
    fun overlayStopRouteStopsTheRunClearsTheBarAndEmitsControlStopped() {
        A11yTestSupport.assumeAccessibilityBound(facade, harness.app)
        runBlocking { facade.stopControlSession() }
        A11yTestSupport.waitForOverlay(
            uiAutomation, packageName, wantUp = false, timeoutMs = 3_000,
        )

        val release = harness.newHold()
        harness.queueTurn(
            text = "late overlay reply",
            stream = true,
            holdBeforeHeaders = release,
        )
        harness.sendPrompt("hold the run for the overlay stop pill")
        harness.waitForTag("stop_button", 60_000)
        assertTrue(runBlocking { facade.startControlSession() })
        assertTrue(
            "bar should be up before the stop route runs",
            A11yTestSupport.waitForOverlay(
                uiAutomation, packageName, wantUp = true, timeoutMs = 5_000,
            ) >= 0,
        )

        val seen = CopyOnWriteArrayList<AppEvent>()
        val collectorScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val collector = collectorScope.launch(start = CoroutineStart.UNDISPATCHED) {
            harness.app.container.events.events.collect { seen.add(it) }
        }
        try {
            // Same two calls the bar's Stop pill ACTION_UP handler makes
            // (A11yService.onTouch: onStopRequested?.invoke(); stopControlSession()).
            val hook = A11yService.onStopRequested
            assertNotNull("AppContainer.onCreate must wire A11yService.onStopRequested", hook)
            val t0 = System.currentTimeMillis()
            hook!!.invoke()
            runBlocking { facade.stopControlSession() }
            val clearedMs = A11yTestSupport.waitForOverlay(
                uiAutomation, packageName, wantUp = false, timeoutMs = 8_000, startedAtMs = t0,
            )
            harness.waitForSendIdle(60_000)
            composeRule.waitUntil(20_000) { seen.any { it is AppEvent.ControlStopped } }
            assertFalse("ControlStopped must stop the live run", harness.appState.running.value)
            assertEquals("Send message", harness.contentDescriptionOfTag("send_button"))
            assertTrue("the bar was still up 8 s after the overlay stop route", clearedMs >= 0)
            assertTrue(
                "the overlay stop route took ${clearedMs}ms to clear the bar (> 2000 ms)",
                clearedMs <= 2_000,
            )
            println(
                "overlay stop route: ControlStopped observed on AppEvents, run idle, " +
                    "bar gone ${clearedMs}ms",
            )
        } finally {
            collector.cancel()
            collectorScope.cancel()
        }
    }

    @Test
    fun realAccessibilityServiceCoversUiFindTapSwipeTypeTextPressScreenshotAndEncode() {
        A11yTestSupport.assumeAccessibilityBound(facade, harness.app)
        runBlocking { facade.stopControlSession() }
        A11yTestSupport.waitForOverlay(
            uiAutomation, packageName, wantUp = false, timeoutMs = 3_000,
        )

        // Own-app snapshot on the chat screen: text tree with the screen header.
        val chatUi = runBlocking { facade.ui(140) }
        println("ui dump head: " + chatUi.lineSequence().take(3).joinToString(" | "))
        assertTrue("ui dump should start with a package header:\n$chatUi", chatUi.startsWith("package: "))
        val sizeMatch = Regex("""screen:\s*(\d+)x(\d+)""").find(chatUi)
        assertNotNull("ui dump carries the screen size:\n$chatUi", sizeMatch)
        val screenW = sizeMatch!!.groupValues[1].toInt()
        val screenH = sizeMatch.groupValues[2].toInt()

        // Settings via the drawer (Compose semantics), then the native surface.
        harness.openSettingsFromChat()
        harness.waitForTag("settings_screen")
        assertTrue("startControlSession should bind", runBlocking { facade.startControlSession() })
        // Let the control bar finish being added and laid out before the first
        // dispatched gesture: a tap injected while the overlay window is still
        // settling can be lost.
        assertTrue(
            "the screen-control bar should come up",
            A11yTestSupport.waitForOverlay(
                uiAutomation, packageName, wantUp = true, timeoutMs = 5_000,
            ) >= 0,
        )

        // findUi returns JSON bounds; tap the centre of "Phone access" with a real gesture.
        val matches = runBlocking { facade.findUi("Phone access", 5) }
        println("findUi(Phone access): $matches")
        val arr = JSONArray(matches)
        assertTrue("findUi should locate the Phone access tile:\n$matches", arr.length() > 0)
        var pick = arr.getJSONObject(0)
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            if (obj.optString("text").contains("Phone access", ignoreCase = true)) {
                pick = obj
                break
            }
        }
        val bounds = pick.getJSONArray("bounds")
        val cx = (bounds.getInt(0) + bounds.getInt(2)) / 2.0
        val cy = (bounds.getInt(1) + bounds.getInt(3)) / 2.0
        assertTrue(
            "tap($cx, $cy) should dispatch through the accessibility service",
            runBlocking { facade.tap(cx, cy) },
        )
        // The tap goes through the real accessibility gesture, so the state
        // change happens outside Compose's test APIs: pump frames while the
        // accessibility tree catches up, or recomposition never runs on the
        // test clock.
        var found = ""
        val deadline = System.currentTimeMillis() + 20_000
        while (System.currentTimeMillis() < deadline) {
            found = runBlocking { facade.waitFor("Calendar (read-only)", 150) }
            if (found.contains("\"found\":true")) break
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.waitForIdle()
        }
        assertTrue(
            "tapping the Phone access tile should open the page with the calendar row:\n$found",
            found.contains("\"found\":true"),
        )

        // Real swipe gesture on the Phone access page.
        assertTrue(
            "swipe should dispatch through the accessibility service",
            runBlocking {
                facade.swipe(
                    screenW / 2.0, screenH * 0.55, screenW / 2.0, screenH * 0.30, 260,
                )
            },
        )

        // press back twice (Phone access -> Settings root -> chat).
        assertTrue(runBlocking { facade.press("back") })
        composeRule.waitUntil(20_000) { harness.hasTag("category_about") }
        assertTrue(runBlocking { facade.press("back") })
        composeRule.waitUntil(20_000) { !harness.hasTag("settings_screen") }
        composeRule.waitForIdle()

        // type_text: focus the composer with a real tap, then set its text.
        // chat_root stays mounted under Settings, so waiting on it proves
        // nothing; the a11y tree also trails Compose by a frame or two on a
        // slow emulator. Poll the live dump while pumping frames until the
        // editable composer actually shows up.
        val boundsRe = Regex("""\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]""")
        val editableRe = Regex("""(^|\s)edit(\s|$)""")
        var chatDump = ""
        var editLine: String? = null
        val dumpDeadline = System.currentTimeMillis() + 20_000
        while (System.currentTimeMillis() < dumpDeadline) {
            chatDump = runBlocking { facade.ui(180) }
            val editLines = chatDump.lines().filter {
                editableRe.containsMatchIn(it) && boundsRe.containsMatchIn(it)
            }
            editLine = editLines.firstOrNull { it.contains("EditText") } ?: editLines.firstOrNull()
            if (editLine != null) break
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.waitForIdle()
            Thread.sleep(100)
        }
        assertNotNull("the chat composer should be an editable node:\n$chatDump", editLine)
        val eb = boundsRe.find(editLine!!)!!.groupValues
        val ex = (eb[1].toInt() + eb[3].toInt()) / 2.0
        val ey = (eb[2].toInt() + eb[4].toInt()) / 2.0
        assertTrue(
            "tap($ex, $ey) should focus the composer",
            runBlocking { facade.tap(ex, ey) },
        )
        var typed: Map<String, Any?> = emptyMap()
        val typeDeadline = System.currentTimeMillis() + 15_000
        while (System.currentTimeMillis() < typeDeadline) {
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.waitForIdle()
            typed = runBlocking { facade.typeText("hello from a11y") }
            if (typed["ok"] == true) break
            Thread.sleep(200)
        }
        assertEquals("type_text should set the focused composer text: $typed", true, typed["ok"])
        composeRule.waitUntil(15_000) { harness.inputValue() == "hello from a11y" }
        assertEquals("hello from a11y", harness.inputValue())
        harness.replaceInput("")

        // screenshot + encodeImage return base64 (API 30+ for AccessibilityService.takeScreenshot).
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val shot = runBlocking { facade.screenshot(720, 70) }
            val base64 = shot["base64"] as? String
            assertNotNull("screenshot should return base64: $shot", base64)
            assertTrue("screenshot base64 should not be empty", base64!!.length > 100)
            assertTrue(
                "screenshot width should be positive",
                ((shot["width"] as? Number)?.toInt() ?: 0) > 0,
            )
            val tmp = File(
                harness.app.cacheDir,
                "a11y-e2e-shot-${System.currentTimeMillis()}.jpg",
            )
            try {
                tmp.writeBytes(Base64.decode(base64, Base64.DEFAULT))
                val encoded = runBlocking { facade.encodeImage(tmp.absolutePath, 720, 70) }
                val encodedB64 = encoded["base64"] as? String
                assertNotNull("encodeImage should return base64: $encoded", encodedB64)
                assertTrue("encodeImage base64 should not be empty", encodedB64!!.length > 100)
                println(
                    "screenshot ${shot["scaledWidth"]}x${shot["scaledHeight"]} -> " +
                        "${base64.length} b64 chars, encodeImage ${encodedB64.length} b64 chars",
                )
            } finally {
                tmp.delete()
            }
        } else {
            println("SKIPPED screenshot/encodeImage: API < 30 has no AccessibilityService.takeScreenshot")
        }

        // press home, then bring the app back to the front through openApp.
        assertTrue("press(home) should dispatch a global action", runBlocking { facade.press("home") })
        // HOME is asynchronous: let the pause land first, or the launcher can
        // overtake the relaunch and the app never returns to the front.
        val events = harness.app.container.events
        val pauseDeadline = System.currentTimeMillis() + 5_000
        while (events.isInForeground && System.currentTimeMillis() < pauseDeadline) {
            Thread.sleep(50)
        }
        var back = false
        var attempts = 0
        while (!back && attempts < 3) {
            val reopened = runBlocking { facade.openApp(harness.app.packageName) }
            assertEquals("openApp should bring Mobile Agent back: $reopened", true, reopened["ok"])
            attempts++
            val settleUntil = System.currentTimeMillis() + 4_000
            while (System.currentTimeMillis() < settleUntil) {
                // Returning from home can leave the activity detached for a
                // beat; the semantics lookup throws "No compose hierarchies
                // found" until it is back.
                back = try {
                    harness.hasTag("chat_root")
                } catch (_: IllegalStateException) {
                    false
                }
                if (back) break
                composeRule.mainClock.advanceTimeByFrame()
                composeRule.waitForIdle()
                Thread.sleep(100)
            }
        }
        assertTrue(
            "openApp should bring Mobile Agent back to chat_root " +
                "(attempts=$attempts, foreground=${events.isInForeground})",
            back,
        )
        runBlocking { facade.stopControlSession() }
    }

    @Test
    fun backgroundDuringLiveRunKeepsBarRunAndDeliversLateReply() {
        A11yTestSupport.assumeAccessibilityBound(facade, harness.app)
        runBlocking { facade.stopControlSession() }
        A11yTestSupport.waitForOverlay(
            uiAutomation, packageName, wantUp = false, timeoutMs = 3_000,
        )

        // A run held open across backgrounding so the bar stays up and the
        // late reply only lands after the test releases it in the foreground.
        val release = harness.newHold()
        harness.queueTurn(
            text = "reply after background",
            stream = true,
            holdBeforeHeaders = release,
        )
        harness.sendPrompt("hold the run across background")
        harness.waitForTag("stop_button", 60_000)
        assertTrue(runBlocking { facade.startControlSession() })
        assertTrue(
            "bar should be up before backgrounding",
            A11yTestSupport.waitForOverlay(
                uiAutomation, packageName, wantUp = true, timeoutMs = 5_000,
            ) >= 0,
        )

        // Background the activity (same process); the run and bar must survive.
        composeRule.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        Thread.sleep(500)
        assertTrue("the run must survive backgrounding", harness.appState.running.value)
        val bgCount = A11yTestSupport.overlayWindowCount(uiAutomation, packageName)
        assertTrue("the overlay bar must stay up while backgrounded (count=$bgCount)", bgCount >= 1)

        // Foreground again: still live, then the late reply lands as usual.
        composeRule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        composeRule.waitForIdle()
        harness.waitForTag("chat_root", 60_000)
        harness.waitForTag("stop_button", 60_000)
        assertTrue(harness.appState.running.value)
        release.countDown()
        harness.waitForAssistantText("reply after background", timeoutMs = 60_000)
        harness.waitForSendIdle(60_000)
        harness.waitForUserMessageText("hold the run across background", timeoutMs = 60_000)
    }
}
