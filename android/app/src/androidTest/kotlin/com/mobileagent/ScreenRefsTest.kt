// Kotlin - ScreenRefsTest.kt - Phase 5b port of integration_test/screen_refs_test.dart
//
// On-device verification of the snapshot/ref screen-control loop (ui_snapshot +
// ui_do) with zero model calls. Compiled only here (no device attached): same
// coverage intent as the Dart integration suite, without the Flutter harness's
// uninstall side effect. Accessibility automation stays live through
// UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES; the suite skips cases
// (never fails) when the accessibility service is not bound.
package com.mobileagent

import android.app.UiAutomation
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.mobileagent.agent.ScreenElement
import com.mobileagent.agent.ScreenSnapshot
import com.mobileagent.agent.SnapshotCache
import com.mobileagent.agent.snapshotFromCapture
import com.mobileagent.app.MobileAgentApp
import com.mobileagent.model.Settings
import com.mobileagent.platform.PlatformFacade
import com.mobileagent.tools.PlatformFacadeToolPlatform
import com.mobileagent.tools.ToolContext
import com.mobileagent.tools.ToolDef
import com.mobileagent.tools.ToolPlatform
import com.mobileagent.tools.ToolResult
import com.mobileagent.tools.buildTools
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.nio.charset.StandardCharsets
import kotlin.math.ceil

@RunWith(AndroidJUnit4::class)
class ScreenRefsTest {

    private val tappableRoles = setOf("Button", "Item", "Tab", "MenuItem")
    private val headerId = Regex("^screen (n\\d+) ")
    private val numberedLine = Regex("^n\\d+\\s+[A-Za-z]", RegexOption.MULTILINE)
    private val stepHeader = Regex("(\\d+) step\\(s\\) · (\\d+)ms")
    private val okStep = Regex("^ok\\s+\\d+\\.", RegexOption.MULTILINE)
    private val failStep = Regex("^FAIL\\s+\\d+\\.", RegexOption.MULTILINE)

    private lateinit var app: MobileAgentApp
    private lateinit var facade: PlatformFacade
    private lateinit var platform: ToolPlatform
    private lateinit var tools: Map<String, ToolDef>
    private lateinit var ctx: ToolContext
    private var screenReady = false

    @Before
    fun setUp() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val uiAutomation: UiAutomation = instrumentation.getUiAutomation(
            UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES,
        )
        checkNotNull(uiAutomation)
        app = instrumentation.targetContext.applicationContext as MobileAgentApp
        facade = app.container.facade
        platform = PlatformFacadeToolPlatform(facade)
        tools = buildTools().associateBy { it.name }
        // ui tools never touch storage; the root is only needed by file tools.
        ctx = ToolContext(
            settings = Settings(),
            confirm = { _, _ -> true },
            storageRoot = app.filesDir.absolutePath,
            platform = platform,
        )
        val status = facade.accessibilityStatus()
        println("accessibility status: $status")
        screenReady = status["connected"] == true
        if (!screenReady) {
            println(
                "SKIPPED: the accessibility service is not bound to " +
                    "com.mobileagent. Run .\\tools\\grant-permissions.ps1 -Serial " +
                    "<serial>, then re-run this suite.",
            )
        } else {
            // The native actOnUi path needs an explicit control session.
            runTool("start_screen_control", JsonObject(emptyMap()))
            ctx.screenSession = true
        }
    }

    @After
    fun tearDown() = runBlocking {
        try {
            runTool("stop_screen_control", JsonObject(emptyMap()))
        } catch (e: Exception) {
            println("could not stop screen control during teardown: $e")
        }
        // Leave the phone on the launcher, never inside a modal or an app.
        try {
            facade.press("home")
            println("state restored: back on the launcher")
        } catch (e: Exception) {
            println("could not press home during teardown: $e")
        }
    }

    private suspend fun runTool(name: String, args: JsonObject): ToolResult {
        val tool = tools[name] ?: throw AssertionError("tool $name is missing from buildTools()")
        return tool.run(args, ctx)
    }

    /** Bounded wait: bounded sleeps and a timeout-bounded waitFor, no polling. */
    private suspend fun openSettings(): Boolean {
        try {
            val result = facade.openApp("Settings")
            if (result["ok"] != true) {
                println(
                    "SKIPPED: the Settings app is not available " +
                        "(${result["reason"] ?: result["error"] ?: "openApp refused"}).",
                )
                return false
            }
        } catch (e: Exception) {
            println("SKIPPED: the Settings app is not available ($e).")
            return false
        }
        // Settles early when the list is there; hard timeout otherwise.
        try {
            facade.waitFor("Wi-Fi", 5000)
        } catch (e: Exception) {
            // Non-English ROM or an unusual Settings build; the snapshot below
            // still tells the truth.
        }
        delay(700)
        // Settings resumes on whichever page it was left on (tearDown only
        // presses home). Walk back to the root first so snapshots never start
        // on a subpage whose top-bar "Navigate up" chip is not a content row.
        for (i in 0 until 3) {
            val dump = try {
                facade.ui(220)
            } catch (e: Exception) {
                ""
            }
            val onSubpage = dump.contains("Navigate up", ignoreCase = true) ||
                dump.contains("ניווט")
            if (!onSubpage) break
            facade.press("back")
            delay(500)
        }
        return true
    }

    private suspend fun probeCapture(): ScreenSnapshot? = try {
        val cap = facade.captureUi()
        if (cap["ok"] != true) null else snapshotFromCapture(cap, displayId = "probe")
    } catch (e: Exception) {
        null
    }

    /** Opens a second app to change the screen; false when none is available. */
    private suspend fun openAppOther(): Boolean {
        try {
            val result = facade.openApp("com.mobileagent")
            if (result["ok"] != true) {
                println(
                    "openApp com.mobileagent refused: " +
                        "${result["reason"] ?: result["error"] ?: "?"}",
                )
                return false
            }
        } catch (e: Exception) {
            println("openApp com.mobileagent failed: $e")
            return false
        }
        delay(900)
        return true
    }

    /** First visible, enabled, clickable, labelled row that is not an input,
     * a switch, a checkbox or a slider — a tap target that only navigates. */
    private fun pickRow(
        snap: ScreenSnapshot,
        avoidLabels: Set<String> = emptySet(),
    ): ScreenElement? {
        // The Settings search header and navigation-up controls are buttons
        // whose labels mention search/back ("חפש בהגדרות · חיפוש", "הקודם",
        // "Navigate up"); tapping them never opens a content page, so neither
        // is a step target.
        fun isChrome(e: ScreenElement): Boolean {
            val lower = e.label.trim().lowercase()
            val id = e.resId.substringAfterLast('/').lowercase()
            return id == "up" || id == "header_view" ||
                lower.contains("חיפוש") || lower.contains("search") ||
                lower == "back" || lower == "close" ||
                lower == "הקודם" || lower == "חזרה" ||
                lower.startsWith("navigate ") || lower.contains("navigate up") ||
                lower.contains("ניווט")
        }
        fun ok(e: ScreenElement): Boolean =
            e.visible &&
                e.enabled &&
                e.interactive &&
                e.role != "Edit" &&
                e.role != "Switch" &&
                e.role != "Checkbox" &&
                e.role != "Slider" &&
                e.label.trim().isNotEmpty() &&
                !e.label.contains("\"") &&
                !isChrome(e) &&
                !avoidLabels.contains(e.label.lowercase())

        for (e in snap.elements) {
            if (ok(e) && e.role in tappableRoles) return e
        }
        for (e in snap.elements) {
            if (ok(e)) return e
        }
        return null
    }

    @Test
    fun uiSnapshotReadsTheLiveSettingsScreenAsPureText() = runBlocking {
        if (!screenReady) return@runBlocking
        if (!openSettings()) return@runBlocking

        val snapshot = runTool("ui_snapshot", JsonObject(emptyMap()))
        val content = snapshot.content
        assertFalse(content, snapshot.isError)

        val id = headerId.find(content)?.groupValues?.get(1)
        assertNotNull("header must carry a snapshot id:\n$content", id)

        val lines = numberedLine.findAll(content).count()
        assertTrue(
            "a Settings page has more than 5 labelled rows:\n$content",
            lines >= 5,
        )

        val bytes = content.toByteArray(StandardCharsets.UTF_8).size
        println("snapshot $id: $bytes bytes (budget 8192), $lines numbered lines")
        assertTrue("ui_snapshot must stay under the 8 KB budget", bytes <= 8192)

        println("--- first 15 lines ---")
        content.split('\n').take(15).forEach { println(it) }
    }

    @Test
    fun uiDoRunsA3StepRefBatchInOneCall() = runBlocking {
        if (!screenReady) return@runBlocking
        if (!openSettings()) return@runBlocking

        val snap = runTool("ui_snapshot", JsonObject(emptyMap()))
        assertFalse(snap.content, snap.isError)
        val snapId = headerId.find(snap.content)?.groupValues?.get(1)
        assertNotNull(snapId)
        val cached = SnapshotCache.last()
        assertNotNull(cached)
        assertTrue(
            "cache holds ${cached!!.id}, wanted $snapId",
            SnapshotCache.sameId(cached, snapId!!),
        )
        val row = pickRow(cached)
        if (row == null) {
            println("SKIPPED: no tappable labelled row in the Settings snapshot.")
            return@runBlocking
        }

        val steps = buildJsonArray {
            add(buildJsonObject { put("tap", "n${row.ref}") })
            add(buildJsonObject { put("press", "back") })
            add(buildJsonObject { put("openApp", "com.mobileagent") })
        }.toString()
        val result = runTool(
            "ui_do",
            buildJsonObject {
                put("steps", steps)
                put("snapshotId", snapId)
            },
        )
        assertFalse(result.content, result.isError)

        val okSteps = okStep.findAll(result.content).count()
        println("batch row=${row.label} → $okSteps/3 steps ok")
        println(result.content.split('\n').take(4).joinToString("\n"))
        assertEquals(result.content, 3, okSteps)
    }

    @Test
    fun actingOnAStaleRefReportsStaleTargetAndTapsNothing() = runBlocking {
        if (!screenReady) return@runBlocking
        if (!openSettings()) return@runBlocking

        // Snapshot the screen we are on (Settings), then move to another app.
        val result = runTool("ui_snapshot", JsonObject(emptyMap()))
        assertFalse(result.content, result.isError)
        val snapId = headerId.find(result.content)?.groupValues?.get(1)
        val cached = SnapshotCache.last()
        assertNotNull(cached)
        assertNotNull(snapId)

        val stale = openAppOther()
        if (!stale) {
            println("SKIPPED: no second app available to change the screen.")
            return@runBlocking
        }

        // The victim ref must name a label that is gone from the new screen.
        val fresh = probeCapture()
        val freshLabels = fresh?.elements?.map { it.label.lowercase() }?.toSet() ?: emptySet()
        var victim: ScreenElement? = null
        for (e in cached!!.elements) {
            if (e.visible &&
                e.enabled &&
                e.label.trim().isNotEmpty() &&
                !e.label.contains("\"") &&
                !freshLabels.contains(e.label.lowercase())
            ) {
                victim = e
                break
            }
        }
        val target = victim
        if (target == null) {
            println(
                "SKIPPED: every label of the snapshot also exists on the new " +
                    "screen, so no clean stale target exists.",
            )
            return@runBlocking
        }

        val steps = buildJsonArray {
            add(buildJsonObject { put("tap", "n${target.ref}") })
        }.toString()
        val acted = runTool(
            "ui_do",
            buildJsonObject {
                put("steps", steps)
                put("snapshotId", snapId!!)
            },
        )
        val content = acted.content
        println("stale target n${target.ref} (\"${target.label}\") →")
        println(content.split('\n').take(8).joinToString("\n"))

        assertTrue("a stale ref must fail, not tap", acted.isError)
        assertTrue(content, Regex("STALE_TARGET|AMBIGUOUS_TARGET").containsMatchIn(content))
        assertTrue(content, content.contains("stopped at step 1"))
        assertTrue(
            "nothing may be reported as tapped",
            okStep.findAll(content).count() == 0,
        )
        assertTrue(content, failStep.containsMatchIn(content))
    }

    @Test
    fun fourStepRefBatchRoundTripFiveRunsMedianAndP95() = runBlocking {
        if (!screenReady) return@runBlocking
        val times = mutableListOf<Int>()
        for (run in 1..5) {
            if (!openSettings()) return@runBlocking
            val snap = runTool("ui_snapshot", JsonObject(emptyMap()))
            assertFalse(snap.content, snap.isError)
            val snapId = headerId.find(snap.content)?.groupValues?.get(1)
            assertNotNull(snapId)
            val cached = SnapshotCache.last()
            assertNotNull(cached)
            val a = pickRow(cached!!)
            if (a == null) {
                println("SKIPPED: no tappable labelled row for the timing batch.")
                return@runBlocking
            }
            val b = pickRow(cached, avoidLabels = setOf(a.label.lowercase())) ?: a
            val steps = buildJsonArray {
                add(buildJsonObject { put("tap", "n${a.ref}") })
                add(buildJsonObject { put("press", "back") })
                add(buildJsonObject { put("tap", "n${b.ref}") })
                add(buildJsonObject { put("press", "back") })
            }.toString()
            val watch = System.currentTimeMillis()
            val result = runTool(
                "ui_do",
                buildJsonObject {
                    put("steps", steps)
                    put("snapshotId", snapId!!)
                },
            )
            val wall = System.currentTimeMillis() - watch
            assertFalse("timing batch must pass: ${result.content}", result.isError)
            val header = stepHeader.find(result.content)
            assertNotNull("step header missing:\n${result.content}", header)
            val ms = header!!.groupValues[2].toInt()
            times.add(ms)
            println("run $run: ${ms}ms on-device (wall clock ${wall}ms), refs n${a.ref}/n${b.ref}")
        }
        val sorted = times.sorted()
        val median = sorted[sorted.size / 2]
        val p95Index = minOf(sorted.size - 1, ceil(sorted.size * 0.95).toInt() - 1)
        val p95 = sorted[p95Index]
        println(
            "4-step ref batch over 5 runs: median ${median}ms, " +
                "p95 ${p95}ms (all: $sorted). Old executor baseline: 518ms.",
        )
    }

    @Test
    fun uiSnapshotOutputIsTextOnlyNoImagePayloadRidesAlong() = runBlocking {
        if (!screenReady) return@runBlocking
        if (!openSettings()) return@runBlocking
        val result = runTool("ui_snapshot", JsonObject(emptyMap()))
        assertFalse(result.content, result.isError)
        assertTrue(
            "a text-only model must be able to consume ui_snapshot",
            result.images.isEmpty(),
        )
        assertFalse(result.content.contains("base64"))
        assertFalse(Regex("data:image").containsMatchIn(result.content))
        var longest = 0
        for (line in result.content.split('\n')) {
            if (line.length > longest) longest = line.length
            assertTrue("snapshot lines stay short and readable: \"$line\"", line.length < 400)
        }
        println(
            "text-only path: ${result.content.toByteArray(StandardCharsets.UTF_8).size} bytes, " +
                "no image attachments, longest line $longest chars",
        )
    }
}
