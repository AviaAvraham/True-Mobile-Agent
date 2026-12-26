// Kotlin - agent/Snapshot.kt - Phase 4a port of lib/core/snapshot.dart
//
// The read-act protocol for screen work: raw capture records normalise into
// numbered elements (n3 Button "Search"), format to compact text with an 8 KB
// budget, resolve refs against a fresh capture, and share one 60 s cache.
package com.mobileagent.agent

import java.time.Duration
import java.time.Instant

// Raw flag bits, mirrored from A11yService.captureUi.
const val FLAG_CLICKABLE = 1
const val FLAG_LONG_CLICKABLE = 2
const val FLAG_EDITABLE = 4
const val FLAG_CHECKABLE = 8
const val FLAG_CHECKED = 16
const val FLAG_SCROLLABLE = 32
const val FLAG_SELECTED = 64
const val FLAG_ENABLED = 128
const val FLAG_PASSWORD = 256
const val FLAG_FOCUSED = 512
const val FLAG_EXPANDED = 1024

const val INTERACTIVE_MASK: Int =
    FLAG_CLICKABLE or FLAG_LONG_CLICKABLE or FLAG_EDITABLE or FLAG_CHECKABLE or FLAG_SCROLLABLE

// ---- raw record -------------------------------------------------------------

data class RawNode(
    /** Position in the bridge's node list; what uiAct addresses. */
    val index: Int,
    val path: List<Int>,
    val cls: String,
    val text: String,
    val desc: String,
    val hint: String,
    val resId: String,
    val bounds: List<Int>,
    val flags: Int,
    /** Nearest labelled ancestor, from the bridge walk. */
    val ancestor: String,
)

// ---- normalised element -----------------------------------------------------

data class ScreenElement(
    val ref: Int,
    /** Normalised role: Button/Edit/Switch/Checkbox/Tab/Slider/List/Item/... */
    val role: String,
    /** Text + description + hint merged when they differ. */
    val label: String,
    /** Distinguishing ancestor label for repeated labels, or #2, #3, ... */
    val context: String,
    val resId: String,
    /** Index in the bridge capture (what uiAct wants). */
    val index: Int,
    val path: List<Int>,
    val bounds: List<Int>,
    val flags: Int,
    val ancestor: String,
) {
    val interactive: Boolean get() = (flags and INTERACTIVE_MASK) != 0
    val enabled: Boolean get() = (flags and FLAG_ENABLED) != 0
    val editable: Boolean get() = (flags and FLAG_EDITABLE) != 0
    val visible: Boolean get() =
        bounds.size >= 4 && bounds[2] > bounds[0] && bounds[3] > bounds[1]

    fun withContext(value: String): ScreenElement = copy(context = value)
}

// ---- snapshot ----------------------------------------------------------------

data class ScreenSnapshot(
    val id: String,
    val pkg: String,
    val window: String,
    val width: Int,
    val height: Int,
    val imeOpen: Boolean,
    val overlays: List<String>,
    val elements: List<ScreenElement>,
    val createdAt: Instant,
) {
    fun byRef(ref: String): ScreenElement? {
        val text = if (ref.startsWith("n")) ref.substring(1) else ref
        val n = text.trim().toIntOrNull() ?: return null
        return elements.firstOrNull { it.ref == n }
    }

    fun isExpired(now: Instant = Instant.now()): Boolean =
        Duration.between(createdAt, now) > Duration.ofSeconds(60)

    val expired: Boolean get() = isExpired()
}

// ---- snapshot cache ----------------------------------------------------------

/** One live snapshot per process: a newer capture replaces it, 60 s expires it. */
object SnapshotCache {
    private var counter = 100
    private var lastSnapshot: ScreenSnapshot? = null

    @Synchronized
    fun nextId(): String {
        counter += 1
        return "n$counter"
    }

    @Synchronized
    fun put(snapshot: ScreenSnapshot): ScreenSnapshot {
        lastSnapshot = snapshot
        return snapshot
    }

    @Synchronized
    fun last(now: Instant = Instant.now()): ScreenSnapshot? {
        val current = lastSnapshot ?: return null
        return if (current.isExpired(now)) null else current
    }

    /** The cached snapshot when [id] matches (n42 or 42 both accepted). */
    fun take(id: String?, now: Instant = Instant.now()): ScreenSnapshot? {
        val cached = last(now) ?: return null
        if (id == null) return cached
        return if (sameId(cached, id)) cached else null
    }

    fun sameId(snapshot: ScreenSnapshot, id: String): Boolean {
        val wanted = id.trim().lowercase()
        return wanted == snapshot.id.lowercase() ||
            wanted == snapshot.id.substring(1)
    }

    /** Test hook: drop the cached snapshot. */
    @Synchronized
    fun resetForTest() {
        lastSnapshot = null
    }
}

// ---- parsing -----------------------------------------------------------------

/** Parses the bridge capture into the element list the model sees. */
fun snapshotFromCapture(
    raw: Map<String, Any?>,
    displayId: String,
    createdAt: Instant? = null,
): ScreenSnapshot {
    val nodes = (raw["nodes"] as? List<*>) ?: emptyList<Any?>()
    val rawNodes = ArrayList<RawNode>(nodes.size)
    for (i in nodes.indices) {
        val m = nodes[i] as? Map<*, *> ?: emptyMap<Any?, Any?>()
        val pathText = m["p"] as? String ?: ""
        rawNodes.add(
            RawNode(
                index = i,
                path = pathText.split('/')
                    .filter { it.isNotEmpty() }
                    .map { it.toIntOrNull() ?: -1 },
                cls = m["c"] as? String ?: "",
                text = m["t"] as? String ?: "",
                desc = m["d"] as? String ?: "",
                hint = m["h"] as? String ?: "",
                resId = m["r"] as? String ?: "",
                bounds = ((m["b"] as? List<*>) ?: emptyList<Any?>())
                    .mapNotNull { (it as? Number)?.toInt() },
                flags = (m["f"] as? Number)?.toInt()
                    ?: (m["f"] as? String)?.trim()?.toIntOrNull()
                    ?: 0,
                ancestor = m["x"] as? String ?: "",
            ),
        )
    }
    return ScreenSnapshot(
        id = displayId,
        pkg = raw["package"] as? String ?: "",
        window = raw["window"] as? String ?: "Window",
        width = (raw["width"] as? Number)?.toInt() ?: 0,
        height = (raw["height"] as? Number)?.toInt() ?: 0,
        imeOpen = raw["ime"] == true,
        overlays = ((raw["overlays"] as? List<*>) ?: emptyList<Any?>())
            .mapNotNull { it as? String },
        elements = normalize(rawNodes),
        createdAt = createdAt ?: Instant.now(),
    )
}

fun mergeLabel(text: String, desc: String, hint: String): String {
    val parts = ArrayList<String>(3)
    for (raw in listOf(text, desc, hint)) {
        val s = raw.trim().replace(Regex("\\s+"), " ")
        if (s.isEmpty()) continue
        if (parts.none { it.lowercase() == s.lowercase() }) parts.add(s)
    }
    var merged = parts.joinToString(" · ")
    if (merged.length > 80) merged = merged.substring(0, 79) + "…"
    return merged
}

private val containerClasses = setOf(
    "View",
    "ViewGroup",
    "FrameLayout",
    "LinearLayout",
    "RelativeLayout",
    "ConstraintLayout",
    "ComposeView",
    "AndroidComposeView",
    "FlutterView",
    "ReactViewGroup",
)

/** Normalises a widget class (+ flags) into the short role vocabulary. */
fun roleOf(cls: String, flags: Int): String {
    val c = cls.substring(cls.lastIndexOf('.') + 1)
    if ((flags and FLAG_EDITABLE) != 0 ||
        c == "EditText" ||
        c == "TextInputEditText" ||
        c == "AutoCompleteTextView"
    ) {
        return "Edit"
    }
    when (c) {
        "Button", "ImageButton", "MaterialButton", "Chip" -> return "Button"
        "CheckBox", "CheckedTextView" -> return "Checkbox"
        "Switch", "SwitchCompat" -> return "Switch"
        "RadioButton" -> return "Radio"
        "SeekBar", "Slider" -> return "Slider"
        "TabView", "TabWidget" -> return "Tab"
        "RecyclerView", "ListView", "GridView", "ScrollView",
        "NestedScrollView", "ViewPager", "ViewPager2",
        -> return "List"

        "ImageView" -> return "Image"
        "WebView" -> return "WebView"
        "TextView" -> return "Text"
    }
    // Generic containers: a clickable one is a button-shaped target; anything
    // scrollable reads as a list.
    if ((flags and FLAG_CLICKABLE) != 0 && c in containerClasses) return "Button"
    if ((flags and FLAG_SCROLLABLE) != 0) return "List"
    if ((flags and FLAG_CHECKABLE) != 0) return "Checkbox"
    return if (c.isEmpty()) "View" else c
}

private fun normalize(nodes: List<RawNode>): List<ScreenElement> {
    val out = ArrayList<ScreenElement>(nodes.size)
    for (i in nodes.indices) {
        val n = nodes[i]
        val role = roleOf(n.cls, n.flags)
        var label = mergeLabel(n.text, n.desc, n.hint)
        // An interactive container with no own label borrows its children's text
        // (list rows, compose rows): the walk is depth-first, so descendants
        // follow contiguously.
        if (label.isEmpty() && (n.flags and INTERACTIVE_MASK) != 0) {
            label = descendantLabel(nodes, i, n)
        }
        val interactive = (n.flags and INTERACTIVE_MASK) != 0
        if (label.isEmpty() && !interactive) continue // decorative
        if (n.bounds.size < 4 ||
            n.bounds[2] <= n.bounds[0] ||
            n.bounds[3] <= n.bounds[1]
        ) {
            continue // not visible
        }
        out.add(
            ScreenElement(
                ref = out.size,
                role = role,
                label = label,
                context = "",
                resId = n.resId,
                index = n.index,
                path = n.path,
                bounds = n.bounds,
                flags = n.flags,
                ancestor = n.ancestor,
            ),
        )
    }
    addDistinguishingContext(out)
    return out
}

private fun descendantLabel(nodes: List<RawNode>, start: Int, parent: RawNode): String {
    val picked = ArrayList<String>(2)
    var total = 0
    var j = start + 1
    while (j < nodes.size && picked.size < 2) {
        val n = nodes[j]
        if (n.path.size <= parent.path.size) break // walked past the subtree
        var inside = true
        for (d in parent.path.indices) {
            if (d >= n.path.size || n.path[d] != parent.path[d]) {
                inside = false
                break
            }
        }
        if (!inside) break
        val l = mergeLabel(n.text, n.desc, n.hint)
        if (l.isEmpty() || picked.any { it.lowercase() == l.lowercase() }) {
            j++
            continue
        }
        if (total + l.length > 60) break
        picked.add(l)
        total += l.length
        j++
    }
    return picked.joinToString(" · ")
}

private fun addDistinguishingContext(elements: MutableList<ScreenElement>) {
    val groups = LinkedHashMap<String, MutableList<ScreenElement>>()
    for (e in elements) {
        groups.getOrPut("${e.role}|${e.label}") { mutableListOf() }.add(e)
    }
    for (group in groups.values) {
        if (group.size < 2) continue
        for (i in group.indices) {
            val anc = group[i].ancestor
            val unique = anc.isNotEmpty() && group.count { it.ancestor == anc } == 1
            val element = group[i]
            val replacement = if (unique) anc else "#${i + 1}"
            if (element.context != replacement) {
                val at = elements.indexOf(element)
                if (at >= 0) elements[at] = element.withContext(replacement)
            }
        }
    }
}

// ---- formatting ---------------------------------------------------------------

private fun flagText(flags: Int): String {
    val out = ArrayList<String>(8)
    if ((flags and FLAG_CHECKED) != 0) out.add("checked")
    if ((flags and FLAG_SELECTED) != 0) out.add("selected")
    if ((flags and FLAG_EXPANDED) != 0) out.add("expanded")
    if ((flags and FLAG_SCROLLABLE) != 0) out.add("scrollable")
    if ((flags and FLAG_PASSWORD) != 0) out.add("password")
    if ((flags and FLAG_FOCUSED) != 0) out.add("focused")
    if ((flags and FLAG_ENABLED) == 0) {
        out.add("disabled")
    } else if (out.isEmpty()) {
        out.add("enabled")
    }
    return out.joinToString(",")
}

private fun labelColumn(e: ScreenElement): String {
    var label = "\"${e.label}\""
    if (e.context.isNotEmpty()) {
        label = if (e.context.startsWith("#")) {
            "$label ${e.context}"
        } else {
            "$label (in \"${e.context}\")"
        }
    }
    if (label.length > 38) return label.substring(0, 35) + "…"
    return label.padEnd(38)
}

fun elementLine(e: ScreenElement, withBounds: Boolean = false): String {
    val id = if (e.resId.isEmpty()) {
        "".padEnd(15)
    } else {
        "id=${e.resId.split('/').last()}".padEnd(14) + " "
    }
    val bounds = if (withBounds) {
        " [${e.bounds[0]},${e.bounds[1]}][${e.bounds[2]},${e.bounds[3]}]"
    } else {
        ""
    }
    return "n${e.ref}".padEnd(4) +
        " ${e.role.padEnd(9)}" +
        " ${labelColumn(e)}" +
        " $id" +
        "${flagText(e.flags)}" +
        "$bounds"
}

private fun utf8Length(s: String): Int = s.toByteArray(Charsets.UTF_8).size

/**
 * Renders the compact snapshot text. Stops before the byte budget without
 * ever cutting mid-line; the header then says truncated=true and the hint
 * names the ref to continue from.
 */
fun formatSnapshot(
    snapshot: ScreenSnapshot,
    bounds: Boolean = false,
    after: String? = null,
    byteBudget: Int = 8192,
): String {
    val start = after?.let { it.replaceFirst("n", "").trim().toIntOrNull() } ?: -1
    val rest = snapshot.elements.filter { it.ref > start }

    val focused = snapshot.elements.firstOrNull { (it.flags and FLAG_FOCUSED) != 0 }

    val header = "screen ${snapshot.id} ${snapshot.pkg} ${snapshot.width}x${snapshot.height} " +
        "window=${snapshot.window} focus=${focused?.let { "n${it.ref}" } ?: "none"} " +
        "ime=${if (snapshot.imeOpen) "open" else "closed"} truncated="
    val overlays = if (snapshot.overlays.isEmpty()) {
        ""
    } else {
        "overlays: ${snapshot.overlays.joinToString(", ")}\n"
    }

    // The header, overlay line and the possible truncation hint all count
    // against the budget so the final text never exceeds it.
    var used = utf8Length("${header}false\n$overlays")
    val hintBytes = 64

    val body = StringBuilder()
    var truncated = false
    var lastEmitted = start
    for (e in rest) {
        val line = "${elementLine(e, withBounds = bounds)}\n"
        val cost = utf8Length(line)
        if (used + cost + hintBytes > byteBudget) {
            truncated = true
            break
        }
        body.append(line)
        used += cost
        lastEmitted = e.ref
    }

    var hint = ""
    if (truncated) {
        hint = "[truncated after n$lastEmitted — call ui_snapshot with " +
            "after=\"n$lastEmitted\" for the rest]\n"
    }
    return "$header${if (truncated) "true" else "false"}\n$overlays$body$hint"
}

// ---- ref resolution ------------------------------------------------------------

sealed interface ResolveResult

data class ResolveFailure(
    /** STALE_TARGET, AMBIGUOUS_TARGET, TARGET_DISABLED or TARGET_NOT_EDITABLE. */
    val kind: String,
    val message: String,
    /** Formatted candidate lines from the fresh capture. */
    val candidates: List<String> = emptyList(),
) : ResolveResult

data class ResolvedTarget(
    val element: ScreenElement,
    val fresh: ScreenSnapshot,
) : ResolveResult

/**
 * Resolves a snapshot ref against a fresh capture. Order:
 * 1. unique match on resource id + role + label;
 * 2. label (+ ancestor context refinement, relaxed role);
 * 3. same child path, only if the ancestor fingerprints still match and the
 *    label is unchanged;
 * then the target must be visible and enabled for the action. Duplicates are
 * ambiguous and renames are stale — the path never rescues a changed label.
 */
fun resolveRef(
    snapshot: ScreenSnapshot,
    fresh: ScreenSnapshot,
    refStr: String,
    requireEditable: Boolean = false,
): ResolveResult {
    val el = snapshot.byRef(refStr)
        ?: return ResolveFailure(
            "STALE_TARGET",
            "there is no $refStr in snapshot ${snapshot.id}",
        )

    fun sameLabel(role: Boolean = true, id: Boolean = true): List<ScreenElement> =
        fresh.elements.filter { e ->
            e.visible &&
                e.label == el.label &&
                (!role || e.role == el.role) &&
                (!id || (el.resId.isNotEmpty() && e.resId == el.resId))
        }

    fun refineByContext(candidates: List<ScreenElement>): List<ScreenElement> {
        if (candidates.size < 2) return candidates
        val context = el.context
        if (context.startsWith("#")) {
            val ordinal = context.substring(1).trim().toIntOrNull()
            if (ordinal != null && ordinal >= 1 && ordinal <= candidates.size) {
                return listOf(candidates[ordinal - 1])
            }
            return candidates
        }
        if (context.isEmpty()) return candidates
        val withContext = candidates.filter { it.context == context || it.ancestor == context }
        return if (withContext.isEmpty()) candidates else withContext
    }

    fun gate(match: ScreenElement): ResolveResult {
        if (!match.enabled) {
            return ResolveFailure(
                "TARGET_DISABLED",
                "\"${el.label}\" ($refStr) is disabled",
                candidates = candidateLines(fresh, el),
            )
        }
        if (requireEditable && !match.editable) {
            return ResolveFailure(
                "TARGET_NOT_EDITABLE",
                "\"${el.label}\" ($refStr) is a ${match.role}, not a text field",
                candidates = candidateLines(fresh, el),
            )
        }
        return ResolvedTarget(match, fresh)
    }

    fun ambiguous(matches: List<ScreenElement>): ResolveFailure = ResolveFailure(
        "AMBIGUOUS_TARGET",
        "\"${el.label}\" now appears ${matches.size} times on screen",
        candidates = matches.map { elementLine(it) },
    )

    for (attempt in listOf(
        sameLabel(role = true, id = true),
        sameLabel(role = true, id = false),
        sameLabel(role = false, id = false),
    )) {
        val refined = refineByContext(attempt)
        if (refined.size == 1) return gate(refined.single())
        if (refined.size > 1) return ambiguous(refined)
    }

    // Child path, ancestors intact and label unchanged.
    val byPath = fresh.elements.filter { samePath(it.path, el.path) }
    if (byPath.size == 1 &&
        byPath.single().label == el.label &&
        byPath.single().ancestor == el.ancestor
    ) {
        return gate(byPath.single())
    }

    return ResolveFailure(
        "STALE_TARGET",
        "\"${el.label}\" ($refStr) is gone from the live screen",
        candidates = candidateLines(fresh, el),
    )
}

private fun samePath(a: List<Int>, b: List<Int>): Boolean {
    if (a.size != b.size) return false
    for (i in a.indices) {
        if (a[i] != b[i]) return false
    }
    return true
}

private fun candidateLines(fresh: ScreenSnapshot, el: ScreenElement): List<String> {
    val needle = el.label.lowercase()
    val similar = ArrayList<ScreenElement>()
    for (e in fresh.elements) {
        if (e.label.lowercase().contains(needle) ||
            (needle.isNotEmpty() && e.role == el.role && e.label.isEmpty())
        ) {
            similar.add(e)
        }
        if (similar.size >= 15) break
    }
    if (similar.isEmpty()) return emptyList()
    return similar.map { elementLine(it) }
}
