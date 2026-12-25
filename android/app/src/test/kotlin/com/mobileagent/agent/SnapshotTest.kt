// Kotlin - agent/SnapshotTest.kt - Phase 4a port of test/snapshot_test.dart
//
// The pure read-act protocol: formatter (roles, label merging, flags, byte
// budget, pagination, duplicate context), ref resolver (moved/renamed/
// duplicate/removed/disabled/not-editable), cache staleness, and ui_do step
// parsing. Tool-backed ui_do/ui_snapshot/scroll batches defer to Phase 5.
package com.mobileagent.agent

import com.mobileagent.support.Fixtures
import com.mobileagent.support.toPlain
import com.mobileagent.tools.StepError
import com.mobileagent.tools.parseUiSteps
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Instant

class SnapshotTest {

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

    private fun snap(nodes: List<Map<String, Any?>>, id: String = "n401"): ScreenSnapshot =
        snapshotFromCapture(capture(nodes), displayId = id)

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    @Suppress("UNCHECKED_CAST")
    private fun fixtureCapture(path: String): Map<String, Any?> =
        Fixtures.obj(path).toPlain() as Map<String, Any?>

    private fun errorAt(raw: String): StepError {
        try {
            parseUiSteps(raw)
        } catch (e: StepError) {
            return e
        }
        throw AssertionError("expected StepError for $raw")
    }

    @Before
    fun setUp() {
        SnapshotCache.resetForTest()
    }

    @After
    fun tearDown() {
        SnapshotCache.resetForTest()
    }

    // ---- roles -------------------------------------------------------------

    @Test
    fun widgetClassesNormaliseOntoTheShortVocabulary() {
        assertEquals("Edit", roleOf("android.widget.EditText", FLAG_EDITABLE))
        assertEquals("Edit", roleOf("android.widget.TextView", FLAG_EDITABLE))
        assertEquals("Button", roleOf("android.widget.Button", 0))
        assertEquals("Button", roleOf("android.widget.ImageButton", 0))
        assertEquals("Switch", roleOf("android.widget.Switch", 0))
        assertEquals("Checkbox", roleOf("android.widget.CheckBox", 0))
        assertEquals("Slider", roleOf("android.widget.SeekBar", 0))
        assertEquals("List", roleOf("android.widget.RecyclerView", FLAG_SCROLLABLE))
        assertEquals("Image", roleOf("android.widget.ImageView", 0))
        assertEquals("WebView", roleOf("android.webkit.WebView", 0))
        assertEquals("Text", roleOf("android.widget.TextView", 0))
        // Compose/Flutter containers: clickable generic views read as buttons.
        assertEquals("Button", roleOf("android.view.View", FLAG_CLICKABLE))
        assertEquals("Button", roleOf("android.compose.ui.platform.ComposeView", FLAG_CLICKABLE))
        // Unknown classes pass through instead of being invented away.
        assertEquals("Whatever", roleOf("com.custom.Whatever", 0))
    }

    // ---- label merging -----------------------------------------------------

    @Test
    fun textDescriptionAndHintJoinOnlyWhenTheyDiffer() {
        assertEquals("Search", mergeLabel("Search", "Search", ""))
        assertEquals("Send · Send the message", mergeLabel("Send", "Send the message", ""))
        assertEquals("Type a message", mergeLabel("", "", "Type a message"))
        assertEquals("To", mergeLabel("To", "To", "To"))
    }

    @Test
    fun longLabelsCapAt80Characters() {
        val merged = mergeLabel("x".repeat(200), "y".repeat(90), "")
        assertEquals(80, merged.length)
        assertTrue(merged.endsWith("…"))
    }

    @Test
    fun rowWithoutItsOwnLabelInheritsItsChildrenText() {
        val s = snap(
            listOf(
                node("0", "android.view.View", b = listOf(0, 0, 1080, 200), f = FLAG_CLICKABLE or FLAG_ENABLED),
                node("0/0", "android.widget.TextView", t = "Alice", f = FLAG_ENABLED, x = ""),
                node("0/1", "android.widget.TextView", t = "Hey, are you free?", f = FLAG_ENABLED, x = ""),
            ),
        )
        assertEquals(3, s.elements.size)
        assertEquals("Alice · Hey, are you free?", s.elements.first().label)
        assertEquals("Button", s.elements.first().role)
    }

    // ---- filtering and flags -----------------------------------------------

    @Test
    fun decorativeUnlabelledNonInteractiveNodesAreSkipped() {
        val s = snap(
            listOf(
                node("0", "android.widget.FrameLayout", f = FLAG_ENABLED),
                node("0/0", "android.widget.ImageView", f = FLAG_ENABLED),
                node("0/1", "android.widget.TextView", t = "Settings", f = FLAG_ENABLED),
                node("0/2", "android.widget.Button", t = "OK", f = FLAG_CLICKABLE or FLAG_ENABLED),
            ),
        )
        // Root frame, unlabelled image gone; text and button stay.
        assertEquals(2, s.elements.size)
        assertEquals("Settings", s.elements.first().label)
        assertEquals("OK", s.elements.last().label)
    }

    @Test
    fun zeroBoundsElementsAreNotVisibleAndNotOffered() {
        val s = snap(
            listOf(
                node(
                    "0/0", "android.widget.Button", t = "Ghost",
                    b = listOf(0, 0, 0, 0), f = FLAG_CLICKABLE or FLAG_ENABLED,
                ),
                node("0/1", "android.widget.Button", t = "Real", f = FLAG_CLICKABLE or FLAG_ENABLED),
            ),
        )
        assertEquals(1, s.elements.size)
        assertEquals("Real", s.elements.single().label)
    }

    @Test
    fun flagTextPrintsOnlyTheInterestingState() {
        val s = snap(
            listOf(
                node("0/0", "android.widget.Button", t = "A", f = FLAG_CLICKABLE or FLAG_ENABLED),
                node(
                    "0/1", "android.widget.EditText", t = "B",
                    f = FLAG_EDITABLE or FLAG_ENABLED or FLAG_FOCUSED,
                ),
                node("0/2", "android.widget.Button", t = "C", f = FLAG_CLICKABLE),
                node(
                    "0/3", "android.widget.CheckBox", t = "D",
                    f = FLAG_CHECKABLE or FLAG_ENABLED or FLAG_CHECKED,
                ),
            ),
        )
        val text = formatSnapshot(s)
        assertTrue(text.contains("n0   Button    \"A\""))
        assertTrue(text.contains("enabled"))
        assertTrue(text.contains("focused"))
        assertTrue(text.contains("n2   Button    \"C\""))
        assertTrue(text.contains("disabled"))
        assertTrue(text.contains("checked"))
    }

    // ---- header and budget -------------------------------------------------

    @Test
    fun headerCarriesPackageSizeFocusRefImeAndTruncatedFlag() {
        val s = snapshotFromCapture(
            capture(
                listOf(
                    node("0", "android.widget.TextView", t = "Title", f = FLAG_ENABLED),
                    node(
                        "0/0", "android.widget.EditText", t = "Query",
                        f = FLAG_EDITABLE or FLAG_ENABLED or FLAG_FOCUSED,
                    ),
                ),
                pkg = "com.whatsapp",
                window = "Dialog",
                ime = true,
                overlays = listOf("com.android.systemui system"),
            ),
            displayId = "n42",
        )
        val text = formatSnapshot(s)
        assertTrue(
            text.startsWith(
                "screen n42 com.whatsapp 1080x2400 window=Dialog " +
                    "focus=n1 ime=open truncated=false",
            ),
        )
        assertTrue(text.contains("overlays: com.android.systemui system"))
    }

    @Test
    fun budgetTruncatesOnALineBoundaryAndFlagsTheHeader() {
        val nodes = (0 until 400).map { i ->
            node(
                "0/$i", "android.widget.Button",
                t = "Button number $i with a decently long label to fill bytes",
                r = "com.example:id/b$i",
                f = FLAG_CLICKABLE or FLAG_ENABLED,
            )
        }
        val s = snap(nodes, id = "n7")
        val text = formatSnapshot(s)

        assertTrue(text.contains("truncated=true"))
        assertTrue(text.toByteArray(Charsets.UTF_8).size <= 8192)
        // Never cut mid-line: every body line starts with a ref column.
        val lines = text.split("\n")
        for (line in lines) {
            if (line.isEmpty() || line.startsWith("screen ") || line.startsWith("[truncated")) {
                continue
            }
            assertTrue("bad line: $line", Regex("^n\\d+\\s+\\S").containsMatchIn(line))
        }
        // The hint names the ref to continue from.
        assertTrue(
            Regex(
                "\\[truncated after n\\d+ — call ui_snapshot with after=\"n\\d+\" for the rest\\]",
            ).containsMatchIn(text),
        )
    }

    @Test
    fun afterResumesAtTheNextRefWithTheSameSnapshotId() {
        val nodes = (0 until 300).map { i ->
            node("0/$i", "android.widget.Button", t = "B$i", f = FLAG_CLICKABLE or FLAG_ENABLED)
        }
        val s = snap(nodes, id = "n9")
        val page1 = formatSnapshot(s)
        val lastRef = Regex("after=\"n(\\d+)\" for the rest\\]").find(page1)!!
            .groupValues[1]
        val page2 = formatSnapshot(s, after = "n$lastRef")

        assertTrue(page2.startsWith("screen n9 com.example 1080x2400"))
        assertFalse(page2.contains("n$lastRef   Button"))
        assertTrue(page2.contains("n${lastRef.toInt() + 1}"))
    }

    @Test
    fun boundsAppendsPixelBounds() {
        val s = snap(
            listOf(
                node(
                    "0/0", "android.widget.Button", t = "OK",
                    b = listOf(10, 20, 210, 90), f = FLAG_CLICKABLE or FLAG_ENABLED,
                ),
            ),
        )
        assertTrue(formatSnapshot(s, bounds = true).contains("[10,20][210,90]"))
    }

    // ---- repeated labels get context ---------------------------------------

    @Test
    fun duplicatesInheritTheirSectionIdenticalOnesGetOrdinals() {
        val s = snap(
            listOf(
                node("0", "android.widget.TextView", t = "Camera", f = FLAG_ENABLED),
                node("0/0", "android.widget.Button", t = "Allow", f = FLAG_CLICKABLE or FLAG_ENABLED, x = "Camera"),
                node("1", "android.widget.TextView", t = "Microphone", f = FLAG_ENABLED),
                node("1/0", "android.widget.Button", t = "Allow", f = FLAG_CLICKABLE or FLAG_ENABLED, x = "Microphone"),
                node("2/0", "android.widget.Button", t = "Allow", f = FLAG_CLICKABLE or FLAG_ENABLED, x = ""),
                node("3/0", "android.widget.Button", t = "Allow", f = FLAG_CLICKABLE or FLAG_ENABLED, x = ""),
            ),
        )
        val text = formatSnapshot(s)
        assertTrue(text.contains("\"Allow\" (in \"Camera\")"))
        assertTrue(text.contains("\"Allow\" (in \"Microphone\")"))
        // No distinguishing ancestor: ordinals.
        assertTrue(text.contains("\"Allow\" #3"))
        assertTrue(text.contains("\"Allow\" #4"))
    }

    // ---- ref resolution ----------------------------------------------------

    @Test
    fun movedElementStillResolvesByLabel() {
        val before = snap(
            listOf(
                node(
                    "0/1/2", "android.widget.Button", t = "Battery",
                    r = "com.example:id/row", f = FLAG_CLICKABLE or FLAG_ENABLED,
                ),
            ),
            id = "n50",
        )
        val after = snap(
            listOf(
                node("0/0", "android.widget.TextView", t = "Other", f = FLAG_ENABLED),
                node(
                    "0/9/4", "android.widget.Button", t = "Battery",
                    r = "com.example:id/row", f = FLAG_CLICKABLE or FLAG_ENABLED,
                ),
            ),
        )
        val resolved = resolveRef(before, after, "n0")
        assertTrue(resolved is ResolvedTarget)
        assertEquals(listOf(0, 9, 4), (resolved as ResolvedTarget).element.path)
    }

    @Test
    fun renamedElementFailsWithStaleTarget() {
        val before = snap(
            listOf(
                node(
                    "0/1/2", "android.widget.Button", t = "Send",
                    r = "com.example:id/send", f = FLAG_CLICKABLE or FLAG_ENABLED,
                ),
            ),
            id = "n51",
        )
        val after = snap(
            listOf(
                node(
                    "0/1/2", "android.widget.Button", t = "Submit",
                    r = "com.example:id/send", f = FLAG_CLICKABLE or FLAG_ENABLED,
                ),
            ),
        )
        val resolved = resolveRef(before, after, "n0")
        assertTrue(resolved is ResolveFailure)
        resolved as ResolveFailure
        assertEquals("STALE_TARGET", resolved.kind)
        assertTrue(resolved.message.contains("gone from the live screen"))
    }

    @Test
    fun newDuplicateFailsWithAmbiguousTargetAndBothCandidates() {
        val before = snap(
            listOf(
                node("0/1/2", "android.widget.Button", t = "Allow", f = FLAG_CLICKABLE or FLAG_ENABLED, x = "Camera"),
            ),
            id = "n52",
        )
        val after = snap(
            listOf(
                node("0/1/2", "android.widget.Button", t = "Allow", f = FLAG_CLICKABLE or FLAG_ENABLED, x = "Camera"),
                node("0/5/0", "android.widget.Button", t = "Allow", f = FLAG_CLICKABLE or FLAG_ENABLED, x = "Camera"),
            ),
        )
        val resolved = resolveRef(before, after, "n0")
        assertTrue(resolved is ResolveFailure)
        val failure = resolved as ResolveFailure
        assertEquals("AMBIGUOUS_TARGET", failure.kind)
        assertEquals(2, failure.candidates.size)
        assertTrue(failure.candidates.first().startsWith("n0"))
        assertTrue(failure.candidates.last().startsWith("n1"))
    }

    @Test
    fun removedElementFailsWithStaleTargetAndNearCandidates() {
        val before = snap(
            listOf(
                node("0/1/2", "android.widget.Button", t = "Battery", f = FLAG_CLICKABLE or FLAG_ENABLED),
            ),
            id = "n53",
        )
        val after = snap(
            listOf(
                node("0/3", "android.widget.Button", t = "Battery usage", f = FLAG_CLICKABLE or FLAG_ENABLED),
            ),
        )
        val resolved = resolveRef(before, after, "n0")
        assertTrue(resolved is ResolveFailure)
        val failure = resolved as ResolveFailure
        assertEquals("STALE_TARGET", failure.kind)
        assertTrue(failure.candidates.single().contains("Battery usage"))
    }

    @Test
    fun enabledFalseMatchBlocksTheAction() {
        val before = snap(
            listOf(
                node("0/1", "android.widget.Button", t = "Send", f = FLAG_CLICKABLE or FLAG_ENABLED),
            ),
            id = "n54",
        )
        val after = snap(
            listOf(
                node("0/1", "android.widget.Button", t = "Send", f = FLAG_CLICKABLE),
            ),
        )
        val resolved = resolveRef(before, after, "n0")
        assertTrue(resolved is ResolveFailure)
        assertEquals("TARGET_DISABLED", (resolved as ResolveFailure).kind)
    }

    @Test
    fun typeRefMustResolveToAnEditableField() {
        val before = snap(
            listOf(
                node("0/1", "android.widget.EditText", t = "Message", f = FLAG_EDITABLE or FLAG_ENABLED),
                node("0/2", "android.widget.Button", t = "Send", f = FLAG_CLICKABLE or FLAG_ENABLED),
            ),
            id = "n55",
        )
        val after = snap(
            listOf(
                node("0/1", "android.widget.EditText", t = "Message", f = FLAG_EDITABLE or FLAG_ENABLED),
                node("0/2", "android.widget.Button", t = "Send", f = FLAG_CLICKABLE or FLAG_ENABLED),
            ),
        )
        val resolved = resolveRef(before, after, "n1", requireEditable = true)
        assertTrue(resolved is ResolveFailure)
        assertEquals("TARGET_NOT_EDITABLE", (resolved as ResolveFailure).kind)
    }

    @Test
    fun identicalLabelsResolveThroughTheirSectionContext() {
        val nodes = listOf(
            node("0", "android.widget.TextView", t = "Camera", f = FLAG_ENABLED),
            node("0/0", "android.widget.Button", t = "Allow", f = FLAG_CLICKABLE or FLAG_ENABLED, x = "Camera"),
            node("1", "android.widget.TextView", t = "Microphone", f = FLAG_ENABLED),
            node("1/0", "android.widget.Button", t = "Allow", f = FLAG_CLICKABLE or FLAG_ENABLED, x = "Microphone"),
        )
        val before = snap(nodes, id = "n56")
        val after = snap(nodes)
        val resolved = resolveRef(before, after, "n3")
        assertTrue(resolved is ResolvedTarget)
        assertEquals(listOf(1, 0), (resolved as ResolvedTarget).element.path)
    }

    @Test
    fun unknownRefIsAStaleFailureNotACrash() {
        val before = snap(emptyList(), id = "n57")
        val resolved = resolveRef(before, snap(emptyList()), "n99")
        assertTrue(resolved is ResolveFailure)
        assertEquals("STALE_TARGET", (resolved as ResolveFailure).kind)
    }

    // ---- step parsing ------------------------------------------------------

    @Test
    fun compactRefStepsParseWithTheirParams() {
        val steps = parseUiSteps(
            """[{"tap":"n3"},{"type":"n7","text":"hello","clear":true},""" +
                """{"scroll":"n5","direction":"backward"},{"toggle":"n9"},""" +
                """{"longPress":"n3"},{"openApp":"com.whatsapp"},{"press":"back"}]""",
        )
        assertEquals(7, steps.size)
        assertTrue(steps.all { !it.legacy })
        assertEquals("tap", steps[0].action)
        assertEquals("n3", steps[0].ref)
        assertTrue(steps[1].needsSnapshot)
        assertEquals("hello", steps[1].params.str("text"))
        assertEquals("openApp", steps[5].action)
        assertFalse(steps[5].needsSnapshot)
        assertEquals("press", steps[6].action)
        assertEquals("back", steps[6].ref)
    }

    @Test
    fun legacyOpStepsStillParseAndKeepTheirForm() {
        val steps = parseUiSteps(
            """[{"op":"tapText","text":"Settings"},{"op":"tap","x":540,"y":1200},""" +
                """{"op":"sleep","ms":300}]""",
        )
        assertTrue(steps.all { it.legacy })
        assertFalse(steps[1].needsSnapshot)
    }

    @Test
    fun badStepsNameTheirOneBasedIndex() {
        val e1 = assertThrows(StepError::class.java) {
            parseUiSteps("""[{"tap":"n3"},{"tap":"n4","type":"n9"}]""")
        }
        assertEquals(2, e1.index)
        assertTrue(e1.toString().contains("exactly one action"))

        val e2 = assertThrows(StepError::class.java) {
            parseUiSteps("""[{"op":"tap","x":10,"y":20},{"op":"fly"}]""")
        }
        assertEquals(2, e2.index)

        val e3 = assertThrows(StepError::class.java) {
            parseUiSteps("""[{"type":"n7"}]""")
        }
        assertEquals(1, e3.index)
        assertTrue(e3.toString().contains("type needs \"text\""))

        val e4 = assertThrows(StepError::class.java) { parseUiSteps("[42]") }
        assertEquals(1, e4.index)

        assertThrows(IllegalArgumentException::class.java) { parseUiSteps("[]") }
        assertThrows(IllegalArgumentException::class.java) { parseUiSteps("""{"op":"tap"}""") }
    }

    @Test
    fun legacyOpsValidateTheirArgumentsBeforeAnythingRuns() {
        // Label steps need non-empty text.
        assertEquals(1, errorAt("""[{"op":"tapText"}]""").index)
        assertTrue(errorAt("""[{"op":"scrollTo","text":"  "}]""").toString().contains("needs a non-empty \"text\""))
        assertEquals(1, errorAt("""[{"op":"waitFor"}]""").index)
        assertEquals(1, errorAt("""[{"op":"find","text":3}]""").index)
        // Coordinate steps need numbers (the runners cast unconditionally).
        assertTrue(errorAt("""[{"op":"tap","x":10}]""").toString().contains("numeric \"y\""))
        assertTrue(errorAt("""[{"op":"swipe","x1":0,"y1":0,"x2":9}]""").toString().contains("numeric \"y2\""))
        // openApp needs a target; type needs its string.
        assertTrue(errorAt("""[{"op":"openApp"}]""").toString().contains("\"query\""))
        assertEquals(1, errorAt("""[{"op":"type","text":7}]""").index)
        // A bad later step fails the whole batch at its own index.
        assertEquals(2, errorAt("""[{"op":"sleep","ms":10},{"op":"tapText"}]""").index)
        // Valid forms still parse.
        val ok = parseUiSteps("""[{"op":"openApp","app":"Settings"},{"op":"press"},{"op":"sleep"}]""")
        assertEquals(3, ok.size)
    }

    // ---- cache rules -------------------------------------------------------

    @Test
    fun cacheAcceptsFullAndShortIdsAndRejectsAMismatch() {
        val snapshot = snap(
            listOf(node("0/0", "android.widget.Button", t = "OK", f = FLAG_CLICKABLE or FLAG_ENABLED)),
            id = "n42",
        )
        SnapshotCache.put(snapshot)
        assertSame(snapshot, SnapshotCache.last())
        assertSame(snapshot, SnapshotCache.take("n42"))
        assertSame(snapshot, SnapshotCache.take("42"))
        assertSame(snapshot, SnapshotCache.take(" N42 "))
        assertNull(SnapshotCache.take("n43"))
    }

    @Test
    fun cacheExpiresAfterSixtySeconds() {
        val now = Instant.parse("2026-12-24T12:00:00Z")
        val snapshot = snapshotFromCapture(
            capture(emptyList()),
            displayId = "n42",
            createdAt = now.minusSeconds(61),
        )
        SnapshotCache.put(snapshot)
        assertNull(SnapshotCache.last(now))
        assertNull(SnapshotCache.take("n42", now))

        val fresh = snapshotFromCapture(capture(emptyList()), displayId = "n43", createdAt = now.minusSeconds(59))
        SnapshotCache.put(fresh)
        assertSame(fresh, SnapshotCache.last(now))
    }

    @Test
    fun newerCaptureReplacesTheCacheAndIdsIncrement() {
        val first = snap(emptyList(), id = "n1")
        val second = snap(emptyList(), id = "n2")
        SnapshotCache.put(first)
        SnapshotCache.put(second)
        assertSame(second, SnapshotCache.last())

        val id1 = SnapshotCache.nextId()
        val id2 = SnapshotCache.nextId()
        assertTrue(id1.startsWith("n"))
        assertNotNull(id1.substring(1).toIntOrNull())
        assertEquals(id1.substring(1).toInt() + 1, id2.substring(1).toInt())
    }

    // ---- extracted fixtures ------------------------------------------------

    @Test
    fun basicCaptureFormatsToTheGoldenText() {
        val raw = fixtureCapture("snapshot/capture_basic.json")
        val snapshot = snapshotFromCapture(raw, displayId = "n42")
        assertEquals(
            Fixtures.text("snapshot/capture_basic.txt"),
            formatSnapshot(snapshot),
        )
        assertEquals("com.whatsapp", snapshot.pkg)
        assertEquals(2, snapshot.elements.size)
        assertEquals("Query", snapshot.elements[1].label)
        assertEquals("Edit", snapshot.elements[1].role)
    }

    @Test
    fun repeatedLabelsFixtureGetsSectionContext() {
        val raw = fixtureCapture("snapshot/capture_repeated_labels.json")
        val snapshot = snapshotFromCapture(raw, displayId = "n56")
        val text = formatSnapshot(snapshot)
        assertTrue(text.contains("\"Allow\" (in \"Camera\")"))
        assertTrue(text.contains("\"Allow\" (in \"Microphone\")"))
        assertTrue(text.contains("\"Allow\" #3"))
    }

    @Test
    fun staleCaptureFixtureFailsResolutionWithLiveCandidates() {
        val raw = fixtureCapture("snapshot/capture_stale.json")
        val fresh = snapshotFromCapture(raw, displayId = "n78")
        val before = snap(
            listOf(node("0/1", "android.widget.Button", t = "Battery", f = FLAG_CLICKABLE or FLAG_ENABLED)),
            id = "n62",
        )
        val resolved = resolveRef(before, fresh, "n0")
        assertTrue(resolved is ResolveFailure)
        val failure = resolved as ResolveFailure
        assertEquals("STALE_TARGET", failure.kind)
        assertTrue(failure.candidates.any { it.contains("\"Battery usage\"") })
    }
}

