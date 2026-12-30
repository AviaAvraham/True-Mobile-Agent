// Kotlin - tools/ScreenToolsTest.kt - Phase 5b Group 2 screen & app-control tools
//
// Ports the deferred cases: tools_test.dart ui_do group (10), snapshot_test.dart
// ui_do batches / ui_snapshot tool / scroll-end (9), agent_loop_test.dart direct
// drive_screen_control cases (3), plus smoke coverage for the remaining tools.
package com.mobileagent.tools

import com.mobileagent.agent.FLAG_CLICKABLE
import com.mobileagent.agent.FLAG_EDITABLE
import com.mobileagent.agent.FLAG_ENABLED
import com.mobileagent.agent.SnapshotCache
import com.mobileagent.agent.snapshotFromCapture
import com.mobileagent.model.PermissionMode
import com.mobileagent.model.Settings
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ScreenToolsTest {

    private lateinit var platform: FakeToolPlatform
    private val confirms = mutableListOf<Pair<String, String>>()
    private var confirmAnswer = true
    private var cancelled = false

    @Before
    fun setUp() {
        platform = FakeToolPlatform()
        confirms.clear()
        confirmAnswer = true
        cancelled = false
        SnapshotCache.resetForTest()
    }

    @After
    fun tearDown() {
        SnapshotCache.resetForTest()
    }

    private fun ctx(
        settings: Settings = Settings(),
        platformOverride: ToolPlatform? = platform,
    ): ToolContext = testCtx(
        storageRoot = "/tmp",
        settings = settings,
        platform = platformOverride,
        confirm = { title, body ->
            confirms.add(title to body)
            confirmAnswer
        },
        isCancelled = { cancelled },
    )

    private suspend fun run(
        name: String,
        args: JsonObject,
        context: ToolContext = ctx(),
    ): ToolResult = tool(name).run(args, context)

    private fun node(
        path: String,
        cls: String,
        t: String = "",
        d: String = "",
        h: String = "",
        r: String = "",
        b: List<Int> = listOf(0, 0, 100, 60),
        f: Int,
        x: String = "",
    ): Map<String, Any?> = mapOf(
        "p" to path,
        "c" to cls,
        "t" to t,
        "d" to d,
        "h" to h,
        "r" to r,
        "b" to b,
        "f" to f,
        "x" to x,
    )

    private fun capture(
        nodes: List<Map<String, Any?>>,
        id: Int = 1,
        pkg: String = "com.example",
        window: String = "Activity",
        ime: Boolean = false,
        overlays: List<String> = emptyList(),
    ): Map<String, Any?> = mapOf(
        "ok" to true,
        "id" to id,
        "package" to pkg,
        "window" to window,
        "width" to 1080,
        "height" to 2400,
        "ime" to ime,
        "overlays" to overlays,
        "nodes" to nodes,
    )

    private fun snap(nodes: List<Map<String, Any?>>, id: String = "n401") =
        snapshotFromCapture(capture(nodes), displayId = id)

    // ---- ui_do (tools_test.dart group) --------------------------------------

    @Test
    fun rejectsMalformedStepsJsonWithoutTouchingTheBridge() = runBlocking {
        val result = run("ui_do", argsOf("steps" to "{\"op\":\"tap\""))
        assertTrue(result.isError)
        assertTrue(result.content.contains("steps must be a JSON array"))
        assertTrue(platform.calls.none { it.method == "uiSteps" })
    }

    @Test
    fun rejectsUnknownOpsAndNonMapSteps() = runBlocking {
        val unknown = run("ui_do", argsOf("steps" to """[{"op":"jump"}]"""))
        assertTrue(unknown.isError)
        assertTrue(unknown.content.contains("Allowed ops"))

        val notAMap = run("ui_do", argsOf("steps" to "[1]"))
        assertTrue(notAMap.isError)
        assertTrue(notAMap.content.contains("Bad step"))
        assertTrue(platform.calls.none { it.method == "uiSteps" })
    }

    @Test
    fun rejectsAnEmptyStepList() = runBlocking {
        val result = run("ui_do", argsOf("steps" to "[]"))
        assertTrue(result.isError)
        assertTrue(result.content.contains("steps is empty."))
    }

    @Test
    fun acceptsStepsSentAsANativeJsonArray() = runBlocking {
        val steps = buildJsonArray {
            add(buildJsonObject { put("op", "press"); put("key", "home") })
        }
        val result = run("ui_do", argsOf("steps" to steps))
        assertFalse(result.isError)
        val sent = platform.calls.single { it.method == "uiSteps" }
        assertEquals(steps, Json.parseToJsonElement(sent.args["steps"] as String))
    }

    @Test
    fun legacyStepsWithMissingArgumentsFailBeforeTheBridge() = runBlocking {
        val tap = run(
            "ui_do",
            argsOf("steps" to """[{"op":"sleep","ms":1},{"op":"tap","x":10}]"""),
        )
        assertTrue(tap.isError)
        assertTrue(tap.content.contains("Bad step 2"))
        assertTrue(platform.calls.none { it.method == "uiSteps" })
    }

    @Test
    fun startScreenControlReportsAnUnboundServiceHonestly() = runBlocking {
        platform.startSessionResult = false
        val refusedCtx = ctx()
        val refused = run("start_screen_control", JsonObject(emptyMap()), refusedCtx)
        assertTrue(refused.isError)
        assertTrue(refused.content.contains("reconnecting"))
        assertFalse(refusedCtx.screenSession)

        platform.startSessionResult = true
        val startedCtx = ctx()
        val started = run("start_screen_control", JsonObject(emptyMap()), startedCtx)
        assertFalse(started.isError)
        assertTrue(started.content.contains("Screen control started"))
        assertTrue(startedCtx.screenSession)
    }

    @Test
    fun acceptsTheFullDocumentedOpSetAndForwardsItToTheBridge() = runBlocking {
        val steps = """[{"op":"tapText","text":"Settings"},""" +
            """{"op":"scrollTo","text":"About phone","maxSwipes":6},""" +
            """{"op":"waitFor","text":"Network","timeoutMs":4000},""" +
            """{"op":"type","text":"hello","submit":true},""" +
            """{"op":"tap","x":540,"y":1200},""" +
            """{"op":"swipe","x1":540,"y1":1700,"x2":540,"y2":700},""" +
            """{"op":"press","key":"back"},{"op":"sleep","ms":600},""" +
            """{"op":"find","text":"Save"}]"""
        val result = run("ui_do", argsOf("steps" to steps))
        assertFalse(result.isError)
        assertTrue(result.content.contains("1 step(s) · 9ms"))
        val sent = platform.calls.single { it.method == "uiSteps" }
        assertEquals(
            Json.parseToJsonElement(steps),
            Json.parseToJsonElement(sent.args["steps"] as String),
        )
    }

    @Test
    fun rendersTheBridgeTraceAndFlagsAFailedRun() = runBlocking {
        platform.respond = { method, _ ->
            if (method == "uiSteps") {
                "{\"ok\":false,\"steps\":2,\"totalMs\":42,\"trace\":[" +
                    "{\"ok\":true,\"step\":1,\"op\":\"press\",\"ms\":10,\"detail\":\"home\"}," +
                    "{\"ok\":false,\"step\":2,\"op\":\"find\",\"ms\":8,\"detail\":\"miss\"}]}"
            } else {
                null
            }
        }
        val result = run("ui_do", argsOf("steps" to """[{"op":"press","key":"home"}]"""))
        assertTrue(result.isError)
        assertTrue(result.content.contains("2 step(s) · 42ms"))
        assertTrue(result.content.contains("stopped at the first failure"))
        assertTrue(result.content.contains("ok   1. press 10ms"))
        assertTrue(result.content.contains("FAIL 2. find 8ms"))
    }

    @Test
    fun failsGracefullyWhenTheBridgeReturnsGarbage() = runBlocking {
        platform.respond = { method, _ -> if (method == "uiSteps") "not-json{" else null }
        val result = run("ui_do", argsOf("steps" to """[{"op":"press","key":"home"}]"""))
        assertTrue(result.isError)
        assertTrue(result.content.contains("Unreadable step result"))
    }

    @Test
    fun failsGracefullyWhenTheBridgeThrows() = runBlocking {
        platform.respond = { method, _ ->
            if (method == "uiSteps") throw IllegalStateException("boom") else null
        }
        val result = run("ui_do", argsOf("steps" to """[{"op":"press","key":"home"}]"""))
        assertTrue(result.isError)
        assertTrue(result.content.contains("boom"))
    }

    @Test
    fun aCancelledRunShortCircuitsAfterValidation() = runBlocking {
        cancelled = true
        val result = run("ui_do", argsOf("steps" to """[{"op":"press","key":"home"}]"""))
        assertFalse(result.isError)
        assertTrue(result.content.contains("Run cancelled."))
        assertTrue(platform.calls.none { it.method == "uiSteps" })
    }

    // ---- snapshot_test.dart ui_do batches -----------------------------------

    @Test
    fun aRefBatchRunsPrintsStepLinesAndAppendsASnapshot() = runBlocking {
        SnapshotCache.put(
            snap(
                listOf(
                    node(
                        "0/1", "android.widget.Button", t = "Battery",
                        r = "com.example:id/b", f = FLAG_CLICKABLE or FLAG_ENABLED,
                    ),
                    node(
                        "0/2", "android.widget.EditText", t = "Search",
                        f = FLAG_EDITABLE or FLAG_ENABLED,
                    ),
                ),
                id = "n60",
            ),
        )
        platform.respond = { method, args ->
            when (method) {
                "uiCapture" -> capture(
                    listOf(
                        node(
                            "0/1", "android.widget.Button", t = "Battery",
                            r = "com.example:id/b", f = FLAG_CLICKABLE or FLAG_ENABLED,
                        ),
                        node(
                            "0/2", "android.widget.EditText", t = "Search",
                            f = FLAG_EDITABLE or FLAG_ENABLED,
                        ),
                    ),
                    id = 77,
                )
                "uiAct" -> if (args["action"] == "type") {
                    mapOf("ok" to true, "detail" to "typed 5 char(s) into \"Search\"")
                } else {
                    mapOf("ok" to true, "detail" to "tapped \"Battery\"")
                }
                else -> null
            }
        }
        val result = run(
            "ui_do",
            argsOf(
                "steps" to """[{"tap":"n0"},{"type":"n1","text":"hello"},{"press":"back"}]""",
                "snapshotId" to "n60",
            ),
        )
        assertFalse(result.isError)
        assertTrue(result.content.startsWith("3 step(s) ·"))
        assertTrue(result.content.contains("ok   1. tap n0"))
        assertTrue(result.content.contains("typed 5 char(s)"))
        assertTrue(result.content.contains("pressed back"))
        assertTrue(result.content.contains("snapshot:"))
        val tailId = Regex("snapshot:\\nscreen (n\\d+) ")
            .find(result.content)!!.groupValues[1]
        assertTrue(result.content.contains("screen $tailId com.example 1080x2400"))
        assertEquals(tailId, SnapshotCache.last()?.id)
        assertEquals(3, platform.calls.count { it.method == "uiCapture" })
        val acts = platform.calls.filter { it.method == "uiAct" }
        assertEquals(2, acts.size)
        assertEquals("tap", acts[0].args["action"])
        assertEquals(77L, acts[0].args["captureId"])
        assertEquals("Battery", acts[0].args["expected"])
        assertEquals("type", acts[1].args["action"])
        assertEquals("hello", acts[1].args["text"])
    }

    @Test
    fun aStaleRefStopsTheRunAtThatStepWithLiveCandidates() = runBlocking {
        SnapshotCache.put(
            snap(
                listOf(
                    node(
                        "0/1", "android.widget.Button", t = "Battery",
                        f = FLAG_CLICKABLE or FLAG_ENABLED,
                    ),
                ),
                id = "n62",
            ),
        )
        platform.respond = { method, _ ->
            if (method == "uiCapture") {
                capture(
                    listOf(
                        node(
                            "0/3", "android.widget.Button", t = "Battery usage",
                            f = FLAG_CLICKABLE or FLAG_ENABLED,
                        ),
                        node(
                            "0/4", "android.widget.Button", t = "Storage",
                            f = FLAG_CLICKABLE or FLAG_ENABLED,
                        ),
                    ),
                    id = 78,
                )
            } else {
                null
            }
        }
        val result = run(
            "ui_do",
            argsOf("steps" to """[{"tap":"n0"},{"tap":"n0"}]""", "snapshotId" to "n62"),
        )
        assertTrue(result.isError)
        assertTrue(result.content.contains("stopped at step 1 (STALE_TARGET)"))
        assertTrue(result.content.contains("STALE_TARGET: \"Battery\" (n0)"))
        assertTrue(result.content.contains("current candidates:"))
        assertTrue(result.content.contains("\"Battery usage\""))
        assertTrue(platform.calls.none { it.method == "uiAct" })
    }

    @Test
    fun theRunStopsAtTheFailingStepAndNeverReachesTheNext() = runBlocking {
        SnapshotCache.put(
            snap(
                listOf(
                    node(
                        "0/1", "android.widget.Button", t = "Keep",
                        f = FLAG_CLICKABLE or FLAG_ENABLED,
                    ),
                    node(
                        "0/2", "android.widget.Button", t = "Gone",
                        f = FLAG_CLICKABLE or FLAG_ENABLED,
                    ),
                    node(
                        "0/3", "android.widget.Button", t = "Third",
                        f = FLAG_CLICKABLE or FLAG_ENABLED,
                    ),
                ),
                id = "n63",
            ),
        )
        platform.respond = { method, _ ->
            when (method) {
                "uiCapture" -> capture(
                    listOf(
                        node(
                            "0/1", "android.widget.Button", t = "Keep",
                            f = FLAG_CLICKABLE or FLAG_ENABLED,
                        ),
                        node(
                            "0/9", "android.widget.Button", t = "Gone",
                            f = FLAG_CLICKABLE or FLAG_ENABLED, x = "Section one",
                        ),
                        node(
                            "0/7", "android.widget.Button", t = "Gone",
                            f = FLAG_CLICKABLE or FLAG_ENABLED, x = "Section one",
                        ),
                    ),
                    id = 80,
                )
                "uiAct" -> mapOf("ok" to true, "detail" to "tapped \"Keep\"")
                else -> null
            }
        }
        val result = run(
            "ui_do",
            argsOf("steps" to """[{"tap":"n0"},{"tap":"n1"},{"tap":"n0"}]""", "snapshotId" to "n63"),
        )
        assertTrue(result.isError)
        assertTrue(result.content.contains("ok   1. tap n0"))
        assertTrue(result.content.contains("FAIL 2. tap n1"))
        assertTrue(result.content.contains("AMBIGUOUS_TARGET"))
        assertTrue(result.content.contains("now appears 2 times"))
        assertEquals(1, platform.calls.count { it.method == "uiAct" })
    }

    @Test
    fun refStepsWithoutAUsableSnapshotRefuseToRun() = runBlocking {
        val result = run("ui_do", argsOf("steps" to """[{"tap":"n3"}]"""))
        assertTrue(result.isError)
        assertTrue(result.content.contains("Call ui_snapshot first"))
        assertTrue(platform.calls.isEmpty())
    }

    @Test
    fun aTypeStepRefusesANonEditableTarget() = runBlocking {
        SnapshotCache.put(
            snap(
                listOf(
                    node(
                        "0/1", "android.widget.EditText", t = "Search",
                        f = FLAG_EDITABLE or FLAG_ENABLED,
                    ),
                ),
                id = "n64",
            ),
        )
        platform.respond = { method, _ ->
            if (method == "uiCapture") {
                capture(
                    listOf(
                        node(
                            "0/1", "android.widget.Button", t = "Search",
                            f = FLAG_CLICKABLE or FLAG_ENABLED,
                        ),
                    ),
                    id = 81,
                )
            } else {
                null
            }
        }
        val result = run(
            "ui_do",
            argsOf("steps" to """[{"type":"n0","text":"hi"}]""", "snapshotId" to "n64"),
        )
        assertTrue(result.isError)
        assertTrue(result.content.contains("TARGET_NOT_EDITABLE"))
        assertTrue(platform.calls.none { it.method == "uiAct" })
    }

    @Test
    fun theFocusedOnlyTypeErrorPassesThroughUnchanged() = runBlocking {
        platform.respond = { method, _ ->
            if (method == "typeText") {
                mapOf(
                    "ok" to false,
                    "reason" to "No text field has focus. Tap the field first " +
                        "(or use a ui_do type ref), then type.",
                )
            } else {
                null
            }
        }
        val result = run(
            "ui_do",
            argsOf("steps" to """[{"press":"back"},{"op":"type","text":"hello"}]"""),
        )
        assertTrue(result.isError)
        assertTrue(result.content.contains("FAIL 2. type"))
        assertTrue(result.content.contains("No text field has focus"))

        val direct = run("type_text", argsOf("text" to "hello"))
        assertTrue(direct.isError)
        assertTrue(direct.content.contains("No text field has focus"))
    }

    // ---- snapshot_test.dart ui_snapshot tool --------------------------------

    @Test
    fun capturesCachesAndFormatsPaginationNeedsNoSecondCapture() = runBlocking {
        var captures = 0
        platform.respond = { method, _ ->
            if (method == "uiCapture") {
                captures++
                capture(
                    (0 until 500).map { i ->
                        node(
                            "0/$i", "android.widget.Button", t = "Row $i",
                            f = FLAG_CLICKABLE or FLAG_ENABLED,
                        )
                    },
                    id = 90 + captures,
                )
            } else {
                null
            }
        }
        val first = run("ui_snapshot", JsonObject(emptyMap()))
        assertFalse(first.isError)
        val id = Regex("screen (n\\d+) ").find(first.content)!!.groupValues[1]
        assertTrue(first.content.startsWith("screen $id com.example"))
        assertTrue(first.content.contains("truncated=true"))
        assertEquals(1, captures)

        val lastRef = Regex("after=\"n(\\d+)\"").find(first.content)!!.groupValues[1]
        val page = run("ui_snapshot", argsOf("after" to "n$lastRef"))
        assertFalse(page.isError)
        assertTrue(page.content.startsWith("screen $id com.example"))
        assertEquals(1, captures)
    }

    @Test
    fun boundsTrueAppendsPixelBoundsPerLine() = runBlocking {
        platform.respond = { method, _ ->
            if (method == "uiCapture") {
                capture(
                    listOf(
                        node(
                            "0/0", "android.widget.Button", t = "OK",
                            b = listOf(10, 20, 210, 90),
                            f = FLAG_CLICKABLE or FLAG_ENABLED,
                        ),
                    ),
                    id = 95,
                )
            } else {
                null
            }
        }
        val result = run("ui_snapshot", argsOf("bounds" to true))
        assertTrue(result.content.contains("[10,20][210,90]"))
    }

    // ---- snapshot_test.dart scroll-end detection ----------------------------

    @Test
    fun endTrueReadsAsReachedTheEndEndFalseSaysTheListMoves() = runBlocking {
        platform.respond = { method, _ ->
            if (method == "uiScrollTo") {
                "{\"found\":false,\"swipes\":4,\"end\":true,\"elapsedMs\":900}"
            } else {
                null
            }
        }
        val end = run("ui_scroll_to", argsOf("text" to "About phone"))
        assertFalse(end.isError)
        assertTrue(
            end.content.contains("Reached the end after 4 swipe(s) and nothing says"),
        )

        platform.respond = { method, _ ->
            if (method == "uiScrollTo") {
                "{\"found\":false,\"swipes\":6,\"end\":false,\"elapsedMs\":1200}"
            } else {
                null
            }
        }
        val more = run("ui_scroll_to", argsOf("text" to "About phone"))
        assertTrue(more.content.contains("The list can still scroll"))
        assertTrue(more.content.contains("raise max_swipes"))
    }

    // ---- agent_loop_test.dart direct drive_screen_control cases -------------

    private fun drivePlatform(): FakeToolPlatform {
        val p = FakeToolPlatform()
        p.respond = { method, args ->
            when (method) {
                "uiSteps" -> {
                    val steps = args["steps"] as? String ?: ""
                    val boom = steps.contains("BOOM")
                    val trace = buildJsonArray {
                        add(
                            buildJsonObject {
                                put("step", 1)
                                put("op", "sleep")
                                put("ok", true)
                                put("ms", 1)
                                put("detail", "slept")
                            },
                        )
                        if (boom) {
                            add(
                                buildJsonObject {
                                    put("step", 2)
                                    put("op", "tapText")
                                    put("ok", false)
                                    put("ms", 1)
                                    put("detail", "nothing says \"BOOM\"")
                                },
                            )
                        }
                    }
                    buildJsonObject {
                        put("ok", !boom)
                        put("steps", if (boom) 2 else 1)
                        put("totalMs", 5)
                        put("trace", trace)
                    }.toString()
                }
                "openApp" -> mapOf("ok" to true, "package" to "com.whatsapp")
                "uiCapture" -> mapOf("ok" to false, "reason" to "no window")
                else -> null
            }
        }
        return p
    }

    private fun driveCtx(p: FakeToolPlatform): ToolContext =
        testCtx(
            storageRoot = "/tmp",
            settings = Settings(),
            platform = p,
        ).also { it.screenSession = true }

    @Test
    fun driveRunsAMultiStepBatchInOneCallSplittingAtOpenApp() = runBlocking {
        val p = drivePlatform()
        val result = tool("drive_screen_control").run(
            argsOf(
                "steps" to "[{\"op\":\"sleep\",\"ms\":1},{\"op\":\"openApp\",\"app\":\"Brave\"}," +
                    "{\"op\":\"sleep\",\"ms\":1}]",
            ),
            driveCtx(p),
        )
        assertFalse(result.isError)
        assertTrue(result.content.contains("drive completed 3 step(s)"))
        assertTrue(result.content.contains("openApp Brave"))
        assertEquals(2, p.calls.count { it.method == "uiSteps" })
        assertTrue(p.calls.any { it.method == "openApp" })
    }

    @Test
    fun driveStopsAtTheFirstFailedStepAndSaysWhere() = runBlocking {
        val p = drivePlatform()
        val result = tool("drive_screen_control").run(
            argsOf(
                "steps" to "[{\"op\":\"sleep\",\"ms\":1},{\"op\":\"tapText\",\"text\":\"BOOM\"}," +
                    "{\"op\":\"sleep\",\"ms\":1}]",
            ),
            driveCtx(p),
        )
        assertTrue(result.isError)
        assertTrue(result.content.contains("drive stopped at step"))
        assertTrue(result.content.contains("nothing says \"BOOM\""))
    }

    @Test
    fun driveRejectsEmptyAndOversizedStepListsWithoutTouchingNative() = runBlocking {
        val p = drivePlatform()
        val empty = tool("drive_screen_control").run(
            argsOf("steps" to "[]"),
            driveCtx(p),
        )
        assertTrue(empty.isError)
        val hugeSteps = (0 until 31).joinToString(",", "[", "]") {
            "{\"op\":\"sleep\",\"ms\":1}"
        }
        val huge = tool("drive_screen_control").run(
            argsOf("steps" to hugeSteps),
            driveCtx(p),
        )
        assertTrue(huge.isError)
        assertTrue(huge.content.contains("max 30"))
        assertTrue(p.calls.none { it.method == "uiSteps" })
    }

    @Test
    fun driveAcceptsStepsSentAsANativeJsonArray() = runBlocking {
        val p = drivePlatform()
        val steps = buildJsonArray {
            add(buildJsonObject { put("op", "sleep"); put("ms", 1) })
        }
        val result = tool("drive_screen_control").run(
            argsOf("steps" to steps),
            driveCtx(p),
        )
        assertFalse(result.isError)
        assertTrue(result.content.contains("drive completed 1 step(s)"))
        assertTrue(p.calls.any { it.method == "uiSteps" })
    }

    // ---- extras: remaining Group 2 tools ------------------------------------

    @Test
    fun uiFindRendersMatchesAndTheEmptyMessage() = runBlocking {
        platform.uiFindResult = "[{" +
            "\"text\":\"Battery\",\"class\":\"Button\",\"bounds\":[0,10,100,60]," +
            "\"clickable\":true,\"editable\":false}]"
        val found = run("ui_find", argsOf("text" to "batt", "max" to 5))
        assertFalse(found.isError)
        assertEquals("Battery — Button [0,10][100,60] tap", found.content)
        val sent = platform.calls.single { it.method == "uiFind" }
        assertEquals("batt", sent.args["query"])
        assertEquals(5, sent.args["max"])

        platform.uiFindResult = "[]"
        val miss = run("ui_find", argsOf("text" to "Nothing"))
        assertEquals("No match for \"Nothing\".", miss.content)
    }

    @Test
    fun uiTapTextReportsSuccessAndTheFailureReason() = runBlocking {
        platform.tapUiTextResult = mapOf("ok" to true, "detail" to "tapped \"Save\"")
        val ok = run("ui_tap_text", argsOf("text" to "Save", "index" to 99))
        assertFalse(ok.isError)
        assertEquals("Tapped via the click action (tapped \"Save\").", ok.content)
        assertEquals(19, platform.calls.single { it.method == "uiTapText" }.args["index"])

        platform.tapUiTextResult = mapOf("ok" to false, "reason" to "nothing on screen says \"Save\"")
        val miss = run("ui_tap_text", argsOf("text" to "Save"))
        assertTrue(miss.isError)
        assertEquals("nothing on screen says \"Save\"", miss.content)
    }

    @Test
    fun uiWaitForClampsSecondsAndRendersTheMatch() = runBlocking {
        platform.waitForResult = "{\"found\":true,\"swipes\":0,\"elapsedMs\":120," +
            "\"match\":{\"text\":\"Wi-Fi\",\"class\":\"TextView\",\"bounds\":[1,2,3,4]}}"
        val result = run("ui_wait_for", argsOf("text" to "Wi-Fi", "timeout_s" to 999))
        assertFalse(result.isError)
        assertTrue(result.content.startsWith("Wi-Fi — TextView [1,2][3,4] · 0 swipe(s), 120ms"))
        assertEquals(30_000, platform.calls.single { it.method == "uiWaitFor" }.args["timeoutMs"])
    }

    @Test
    fun uiHashReturnsThePlatformHash() = runBlocking {
        platform.screenHashResult = "abc123"
        val result = run("ui_hash", JsonObject(emptyMap()))
        assertEquals("abc123", result.content)
    }

    @Test
    fun stopScreenControlClearsTheSessionAndCallsThePlatform() = runBlocking {
        val c = ctx()
        c.screenSession = true
        val result = run("stop_screen_control", JsonObject(emptyMap()), c)
        assertFalse(result.isError)
        assertEquals("Screen control stopped.", result.content)
        assertFalse(c.screenSession)
        assertEquals(1, platform.stopSessionCalls)
    }

    @Test
    fun tapAndGestureToolsReportAcceptedAndRefused() = runBlocking {
        val tapped = run("tap", argsOf("x" to 540, "y" to 1200))
        assertEquals("Tapped 540,1200", tapped.content)

        platform.tapResult = false
        val refused = run("tap", argsOf("x" to 1, "y" to 2))
        assertEquals("Tap was not accepted (screen off or locked?).", refused.content)
        platform.tapResult = true

        assertEquals("Held", run("long_press", argsOf("x" to 3, "y" to 4)).content)
        platform.longPressResult = false
        assertEquals(
            "Gesture was not accepted.",
            run("long_press", argsOf("x" to 3, "y" to 4)).content,
        )

        val swiped = run(
            "swipe",
            argsOf("x1" to 1, "y1" to 2, "x2" to 3, "y2" to 4, "duration_ms" to 500),
        )
        assertEquals("Swiped", swiped.content)
        val swipeCall = platform.calls.last { it.method == "swipe" }
        assertEquals(500, swipeCall.args["durationMs"])

        val pressed = run("press", argsOf("key" to "back"))
        assertEquals("Pressed back", pressed.content)
        platform.pressResult = false
        assertEquals("Key was not accepted.", run("press", argsOf("key" to "back")).content)
    }

    @Test
    fun directGestureToolsRejectMissingArgumentsInsteadOfDefaultingToZero() = runBlocking {
        assertTrue(run("tap", JsonObject(emptyMap())).isError)
        assertTrue(run("long_press", argsOf("x" to 1)).isError)
        assertTrue(run("swipe", argsOf("x1" to 1, "y1" to 2, "x2" to 3)).isError)
        assertTrue(run("tap_sequence", argsOf("points" to """[{"x":1}]""")).isError)
        assertTrue(run("type_text", JsonObject(emptyMap())).isError)
        assertTrue(
            platform.calls.none {
                it.method in setOf("tap", "longPress", "swipe", "typeText")
            },
        )
    }

    @Test
    fun tapSequenceTapsEachPointAndHonoursCancellation() = runBlocking {
        val result = run(
            "tap_sequence",
            argsOf(
                "points" to """[{"x":100,"y":200},{"x":100,"y":400}]""",
                "delay_ms" to 50,
            ),
        )
        assertFalse(result.isError)
        assertEquals("Tapped 2 points", result.content)
        assertEquals(2, platform.calls.count { it.method == "tap" })

        cancelled = true
        val stopped = run(
            "tap_sequence",
            argsOf("points" to """[{"x":1,"y":2}]""", "delay_ms" to 50),
        )
        assertEquals("Tapped 1 points", stopped.content)
        assertEquals(2, platform.calls.count { it.method == "tap" })
    }

    @Test
    fun tapSequenceAcceptsPointsSentAsANativeJsonArray() = runBlocking {
        val points = buildJsonArray {
            add(buildJsonObject { put("x", 100); put("y", 200) })
        }
        val result = run("tap_sequence", argsOf("points" to points, "delay_ms" to 50))
        assertFalse(result.isError)
        assertEquals("Tapped 1 points", result.content)
    }

    @Test
    fun screenshotHonoursVisionAndReturnsAnImageAttachment() = runBlocking {
        val textOnly = run(
            "screenshot",
            JsonObject(emptyMap()),
            ctx(settings = testSettings(vision = false)),
        )
        assertTrue(textOnly.isError)
        assertTrue(textOnly.content.contains("text-only"))

        val shot = run("screenshot", JsonObject(emptyMap()), ctx(settings = testSettings(vision = true)))
        assertFalse(shot.isError)
        assertEquals("Screenshot of the current screen (100x50).", shot.content)
        assertEquals(1, shot.images.size)
        assertEquals("screenshot", shot.images.single().label)

        platform.screenshotResult = mapOf("ok" to true, "base64" to "", "width" to 1, "height" to 1)
        val empty = run("screenshot", JsonObject(emptyMap()), ctx(settings = testSettings(vision = true)))
        assertTrue(empty.isError)
        assertEquals("Screenshot came back empty.", empty.content)
    }

    @Test
    fun screenUiAndUiDumpReturnTheCappedTree() = runBlocking {
        platform.uiResult = "PackageButton"
        assertEquals("PackageButton", run("screen_ui", JsonObject(emptyMap())).content)
        assertEquals("PackageButton", run("ui_dump", argsOf("max_nodes" to 9999)).content)
        assertEquals(600, platform.calls.last { it.method == "ui" }.args["maxNodes"])
    }

    @Test
    fun typeTextReportsLengthSubmissionAndFailureReason() = runBlocking {
        platform.typeTextResult = mapOf("ok" to true, "submitted" to true)
        val result = run("type_text", argsOf("text" to "hello", "submit" to true))
        assertFalse(result.isError)
        assertEquals("Typed 5 chars, submitted.", result.content)
        assertEquals(true, platform.calls.last { it.method == "typeText" }.args["submit"])

        platform.typeTextResult = mapOf("ok" to false, "reason" to "Type failed hard")
        val failed = run("type_text", argsOf("text" to "x"))
        assertTrue(failed.isError)
        assertEquals("Type failed hard", failed.content)
    }

    @Test
    fun openAppAndListAppsFormatThePlatformResults() = runBlocking {
        platform.openAppResult = mapOf("ok" to true, "package" to "com.whatsapp")
        val opened = run("open_app", argsOf("query" to "WhatsApp"))
        assertEquals("Opened com.whatsapp", opened.content)

        platform.openAppError = IllegalArgumentException("No app matches \"Nope\".")
        val failed = run("open_app", argsOf("query" to "Nope"))
        assertTrue(failed.isError)
        assertTrue(failed.content.contains("No app matches"))

        platform.listAppsResult = listOf(
            mapOf("label" to "Brave", "package" to "com.brave.browser"),
            mapOf("label" to "Settings", "package" to "com.android.settings"),
        )
        val listed = run("list_apps", argsOf("query" to "b"))
        assertEquals(
            "2 apps\nBrave  (com.brave.browser)\nSettings  (com.android.settings)",
            listed.content,
        )
        platform.listAppsResult = emptyList()
        assertEquals("No matching apps.", run("list_apps", JsonObject(emptyMap())).content)
    }

    @Test
    fun clipboardReadsAsksBeforeWritingAndHonoursWritesOff() = runBlocking {
        platform.clipboardResult = mapOf("ok" to true, "text" to "some text")
        val read = run("clipboard", argsOf("action" to "get"))
        assertEquals("Clipboard:\nsome text", read.content)

        platform.clipboardResult = mapOf("ok" to true, "text" to "")
        assertEquals("Clipboard is empty.", run("clipboard", argsOf("action" to "get")).content)

        platform.clipboardResult = mapOf("ok" to false, "reason" to "denied")
        val denied = run("clipboard", argsOf("action" to "get"))
        assertTrue(denied.isError)
        assertEquals("denied", denied.content)

        confirmAnswer = false
        val declined = run("clipboard", argsOf("action" to "set", "text" to "hello"))
        assertEquals("Cancelled by the user.", declined.content)
        assertEquals(1, confirms.size)
        assertEquals("Copy to clipboard?", confirms.single().first)
        assertTrue(platform.calls.none { it.method == "clipboard" && it.args["action"] == "set" })

        confirmAnswer = true
        val wrote = run("clipboard", argsOf("action" to "set", "text" to "hello"))
        assertEquals("Copied to clipboard.", wrote.content)
        val set = platform.calls.last { it.method == "clipboard" }
        assertEquals("set", set.args["action"])
        assertEquals("hello", set.args["text"])

        val blocked = run(
            "clipboard",
            argsOf("action" to "set", "text" to "hello"),
            ctx(settings = testSettings(allowWrites = false)),
        )
        assertTrue(blocked.isError)
        assertTrue(blocked.content.contains("Writes are disabled"))
    }

    @Test
    fun deviceInfoRendersEveryLine() = runBlocking {
        platform.deviceInfoResult = mapOf(
            "manufacturer" to "Xiaomi",
            "model" to "Poco X3 Pro",
            "android" to "13",
            "sdk" to 33,
            "screenWidth" to 1080,
            "screenHeight" to 2400,
            "density" to 2.75,
            "storageRoot" to "/storage/emulated/0",
            "storageTotal" to 64L * 1024 * 1024 * 1024,
            "storageFree" to 8L * 1024 * 1024 * 1024,
            "battery" to 73,
            "charging" to true,
            "network" to "wifi",
            "allFiles" to true,
            "accessibility" to true,
            "accessibilityConnected" to false,
            "termux" to true,
            "termuxReady" to false,
            "root" to false,
        )
        val result = run("device_info", JsonObject(emptyMap()))
        assertFalse(result.isError)
        val lines = result.content.split('\n')
        assertEquals("Xiaomi Poco X3 Pro — Android 13 (API 33)", lines[0])
        assertEquals("screen: 1080x2400 px, density 2.75", lines[1])
        assertEquals("storage root: /storage/emulated/0", lines[2])
        assertEquals("storage: 8.00 GB free of 64.00 GB", lines[3])
        assertEquals("battery: 73% charging, network: wifi", lines[4])
        assertEquals(
            "all files access: true, screen control: true (NOT connected — tap repair in the app)",
            lines[5],
        )
        assertEquals(
            "termux: installed (run_command not granted yet — see Settings > Tools)",
            lines[6],
        )
        assertEquals("root: absent", lines[7])
    }

    @Test
    fun uiScrollToFoundRendersMatchAndSwipeCount() = runBlocking {
        platform.scrollToResult = "{\"found\":true,\"swipes\":2,\"end\":false,\"elapsedMs\":410," +
            "\"match\":{\"text\":\"About\",\"class\":\"TextView\",\"bounds\":[5,6,7,8]," +
            "\"clickable\":false,\"editable\":true}}"
        val result = run(
            "ui_scroll_to",
            argsOf("text" to "About", "max_swipes" to 99, "direction" to "back"),
        )
        assertFalse(result.isError)
        assertEquals(
            "About — TextView [5,6][7,8] edit · 2 swipe(s), 410ms",
            result.content,
        )
        val sent = platform.calls.single { it.method == "uiScrollTo" }
        assertEquals(30, sent.args["maxSwipes"])
        assertEquals(false, sent.args["forward"])
    }

    @Test
    fun startScreenControlIsIdempotentWhenAlreadyStarted() = runBlocking {
        val c = ctx()
        c.screenSession = true
        val result = run("start_screen_control", JsonObject(emptyMap()), c)
        assertFalse(result.isError)
        assertEquals("Screen control is already started.", result.content)
        assertTrue(platform.calls.none { it.method == "startControlSession" })
    }

    @Test
    fun permissionModeDoesNotChangeUiDoBehaviour() = runBlocking {
        // ui_do never asks the permission gate; manual mode should run it as-is.
        val c = ctx(settings = testSettings(mode = PermissionMode.MANUAL))
        val result = run("ui_do", argsOf("steps" to """[{"op":"press","key":"home"}]"""), c)
        assertFalse(result.isError)
        assertTrue(confirms.isEmpty())
    }
}
