// Kotlin - A11yService.kt - screen reading, gestures, text input, screenshots
package com.mobileagent

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Path
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.Display
import android.view.Gravity
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.TextView
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class A11yService : AccessibilityService() {

    override fun onServiceConnected() {
        instance = this
        android.util.Log.i("MobileAgent", "accessibility connected")
        // A rebind can happen mid-run. Put the pill back if one is live.
        restoreIfRunning(this)
    }

    override fun onDestroy() {
        hideIndicator()
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    // ---- screen tree -------------------------------------------------------

    fun dumpUi(maxNodes: Int): String {
        showIndicator()
        val root = rootInActiveWindow ?: return "No active window. The screen may be locked or a secure window is in front."
        val out = StringBuilder()
        out.append("package: ").append(root.packageName).append("  screen: ").append(screenSizeText()).append('\n')
        var count = 0
        var visited = 0
        var truncated = false

        fun emit(node: AccessibilityNodeInfo, depth: Int) {
            visited++
            if (depth > 60 || count >= maxNodes || visited > maxNodes * 20) {
                if (count >= maxNodes || visited > maxNodes * 20) truncated = true
                return
            }
            val cls = node.className?.toString()?.substringAfterLast('.') ?: "View"
            val text = clean(node.text) ?: clean(node.contentDescription) ?: ""
            val hint = clean(node.hintText) ?: ""
            val id = node.viewIdResourceName?.substringAfterLast('/') ?: ""
            val rect = android.graphics.Rect()
            node.getBoundsInScreen(rect)
            val w = rect.width()
            val h = rect.height()

            // Zero-size containers still have visible children (Compose, WebView,
            // Flutter). Do not drop their subtree; just do not print them.
            val interesting = w > 0 && h > 0 && (
                text.isNotEmpty() || hint.isNotEmpty() || id.isNotEmpty() ||
                    node.isClickable || node.isEditable || node.isCheckable ||
                    node.isScrollable || node.isLongClickable
                )
            if (interesting) {
                count++
                out.append(" ".repeat(minOf(depth, 18) * 2))
                out.append(cls)
                if (id.isNotEmpty()) out.append(" id=").append(id)
                if (text.isNotEmpty()) out.append(" text=\"").append(text).append('"')
                if (hint.isNotEmpty()) out.append(" hint=\"").append(hint).append('"')
                out.append(" [").append(rect.left).append(',').append(rect.top).append("][")
                    .append(rect.right).append(',').append(rect.bottom).append(']')
                if (node.isClickable) out.append(" tap")
                if (node.isLongClickable) out.append(" hold")
                if (node.isEditable) out.append(" edit")
                if (node.isCheckable) out.append(if (node.isChecked) " checked" else " unchecked")
                if (node.isScrollable) out.append(" scroll")
                if (!node.isEnabled) out.append(" disabled")
                out.append('\n')
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                emit(child, depth + 1)
                if (count >= maxNodes) { truncated = true; break }
            }
        }

        emit(root, 0)
        if (truncated) out.append("[truncated at ").append(maxNodes).append(" nodes]\n")
        return out.toString()
    }

    private fun clean(cs: CharSequence?): String? {
        if (cs == null) return null
        val s = cs.toString().replace('\n', ' ').replace('"', '\'').trim()
        if (s.isEmpty()) return null
        return if (s.length > 90) s.take(90) + "..." else s
    }

    fun screenSizeText(): String {
        val size = realScreenSize()
        return "${size.first}x${size.second}"
    }

    // ---- control indicator ------------------------------------------------

    private var indicator: android.view.View? = null
    private var border: android.view.View? = null
    private var stopButton: android.view.View? = null
    private var stopRect: android.graphics.Rect? = null
    /** Set on hide so a late/parallel tool cannot raise the overlay again. */
    @Volatile
    private var suppressed = false
    private val ui = android.os.Handler(android.os.Looper.getMainLooper())

    /** Clear the stop suppression; the pill appears on the first real gesture. */
    fun armIndicator() {
        suppressed = false
        // Do NOT show the overlay here: a chat-only answer never touches the
        // screen, and an orange frame for a reply nobody asked to control is
        // noise. showIndicator() is called by every gesture instead.
    }

    fun showIndicator(label: String = "Mobile Agent is working") {
        if (suppressed) return
        overlayVisible = true
        // Views need a Looper; gestures call this from the bridge thread.
        ui.post {
            if (indicator != null) return@post
            val size = realScreenSize()

            val view = TextView(this).apply {
                setText(label)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(Color.parseColor("#E9EBF0"))
                setPadding(dp(14), dp(8), dp(14), dp(8))
                background = GradientDrawable().apply {
                    cornerRadius = dp(40).toFloat()
                    setColor(Color.parseColor("#F21B1E24"))
                    setStroke(dp(1), Color.parseColor("#FF8A3D"))
                }
            }

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                // Never touchable: injected gestures must pass through, and the
                // agent must not be able to tap its own Stop control.
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = dp(48)
            }

            val frame = android.view.View(this).apply {
                background = GradientDrawable().apply {
                    setColor(Color.TRANSPARENT)
                    setStroke(dp(3), Color.parseColor("#B3FF8A3D"))
                }
            }
            val frameParams = WindowManager.LayoutParams(
                size.first,
                size.second,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.START
            }

            val stop = TextView(this).apply {
                setText("■")
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setTextColor(Color.parseColor("#E9EBF0"))
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor("#F2B3261E"))
                    setStroke(dp(1), Color.parseColor("#FF8A3D"))
                }
                isClickable = true
                setOnClickListener {
                    onStopRequested?.invoke()
                    hideIndicator()
                }
            }
            val sizePx = dp(44)
            val stopParams = WindowManager.LayoutParams(
                sizePx,
                sizePx,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            ).apply {
                // Absolute left offset keeps the hit rect right in RTL locales.
                gravity = Gravity.TOP or Gravity.LEFT
                x = size.first - dp(12) - sizePx
                y = dp(48)
            }

            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val added = ArrayList<android.view.View>(3)
            try {
                wm.addView(frame, frameParams); added.add(frame)
                wm.addView(view, params); added.add(view)
                wm.addView(stop, stopParams); added.add(stop)
                border = frame
                indicator = view
                stopButton = stop
                // Agent taps inside this square are refused rather than swallowed.
                stopRect = android.graphics.Rect(
                    size.first - dp(12) - sizePx,
                    dp(48),
                    size.first - dp(12),
                    dp(48) + sizePx,
                )
            } catch (t: Throwable) {
                android.util.Log.e("MobileAgent", "control indicator failed: ${t.message}", t)
                for (v in added) {
                    try {
                        wm.removeView(v)
                    } catch (_: Throwable) {
                    }
                }
                indicator = null
                border = null
                stopButton = null
                stopRect = null
            }
        }
    }

    fun hideIndicator() {
        suppressed = true
        overlayVisible = false
        ui.post {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val pill = indicator
            indicator = null
            if (pill != null) {
                try {
                    wm.removeView(pill)
                } catch (_: Throwable) {
                }
            }
            val frame = border
            border = null
            if (frame != null) {
                try {
                    wm.removeView(frame)
                } catch (_: Throwable) {
                }
            }
            val stop = stopButton
            stopButton = null
            stopRect = null
            if (stop != null) {
                try {
                    wm.removeView(stop)
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun realScreenSize(): Pair<Int, Int> {
        val dm = android.util.DisplayMetrics()
        try {
            val manager = getSystemService(Context.DISPLAY_SERVICE) as android.hardware.display.DisplayManager
            manager.getDisplay(Display.DEFAULT_DISPLAY)?.getRealMetrics(dm)
        } catch (_: Throwable) {
            @Suppress("DEPRECATION")
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            wm.defaultDisplay.getRealMetrics(dm)
        }
        return dm.widthPixels to dm.heightPixels
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    /**
     * Search the current screen for a label and return matches with bounds.
     * One call instead of dumping the whole tree and reasoning over it.
     */
    fun findUi(query: String, max: Int = 10): String {
        val root = rootInActiveWindow ?: return "[]"
        val needle = query.lowercase()
        val items = ArrayList<String>()
        fun walk(node: AccessibilityNodeInfo, depth: Int) {
            if (depth > 40 || items.size >= max) return
            val label = (node.text ?: node.contentDescription)?.toString()
                ?.replace('\n', ' ')?.trim()
            if (!label.isNullOrEmpty() && label.lowercase().contains(needle)) {
                val rect = android.graphics.Rect()
                node.getBoundsInScreen(rect)
                if (rect.width() > 0 && rect.height() > 0) {
                    items.add(
                        "{" +
                            "\"text\":" + org.json.JSONObject.quote(label.take(80)) + "," +
                            "\"class\":\"" + (node.className?.toString()?.substringAfterLast('.') ?: "") + "\"," +
                            "\"bounds\":[${rect.left},${rect.top},${rect.right},${rect.bottom}]," +
                            "\"clickable\":${node.isClickable}," +
                            "\"editable\":${node.isEditable}" +
                            "}",
                    )
                }
            }
            for (i in 0 until node.childCount) {
                node.getChild(i)?.let { walk(it, depth + 1) }
            }
        }
        walk(root, 0)
        return "[${items.joinToString(",")}]"
    }

    // ---- fast screen loop ---------------------------------------------------
    //
    // The slow part of phone automation is the model turn between actions, not
    // the actions. These run a whole sequence on-device, polling the
    // accessibility tree every ~150 ms, and return one compact trace.

    private fun labelOf(node: AccessibilityNodeInfo): String =
        (node.text ?: node.contentDescription)?.toString()
            ?.replace('\n', ' ')?.trim().orEmpty()

    private fun walkAll(root: AccessibilityNodeInfo, visit: (AccessibilityNodeInfo) -> Boolean) {
        var stopped = false
        fun walk(node: AccessibilityNodeInfo, depth: Int) {
            if (stopped || depth > 40) return
            if (!visit(node)) {
                stopped = true
                return
            }
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                walk(child, depth + 1)
                if (stopped) return
            }
        }
        walk(root, 0)
    }

    /** First node whose label contains [query], with its bounds. Null on a miss. */
    private fun firstMatch(query: String, root: AccessibilityNodeInfo? = rootInActiveWindow):
        AccessibilityNodeInfo? {
        val needle = query.lowercase()
        if (root == null) return null
        var hit: AccessibilityNodeInfo? = null
        walkAll(root) { node ->
            val label = labelOf(node)
            if (label.isNotEmpty() && label.lowercase().contains(needle)) {
                val rect = android.graphics.Rect()
                node.getBoundsInScreen(rect)
                if (rect.width() > 0 && rect.height() > 0) {
                    hit = node
                    return@walkAll false
                }
            }
            true
        }
        return hit
    }

    private fun boundsJson(node: AccessibilityNodeInfo): String {
        val rect = android.graphics.Rect()
        node.getBoundsInScreen(rect)
        return "[${rect.left},${rect.top},${rect.right},${rect.bottom}]"
    }

    private fun matchJson(node: AccessibilityNodeInfo): String =
        "{" +
            "\"text\":" + org.json.JSONObject.quote(labelOf(node).take(80)) + "," +
            "\"class\":\"" + (node.className?.toString()?.substringAfterLast('.') ?: "") + "\"," +
            "\"bounds\":" + boundsJson(node) + "," +
            "\"clickable\":${node.isClickable}," +
            "\"editable\":${node.isEditable}" +
            "}"

    /** Scrolls the current list until the label exists. One call, no model turn.
     *  Reports the truth at the end: "end":true means the list refused further
     *  scrolling (canScroll + revision check), false means the swipe budget
     *  ran out while the list could still move. */
    fun scrollTo(query: String, maxSwipes: Int, forward: Boolean): String {
        val started = System.currentTimeMillis()
        val limit = maxSwipes.coerceIn(1, 30)
        var swipes = 0
        var endReached = false
        while (true) {
            val hit = firstMatch(query)
            if (hit != null) {
                return "{\"found\":true,\"swipes\":$swipes,\"end\":false," +
                    "\"elapsedMs\":${System.currentTimeMillis() - started}," +
                    "\"match\":${matchJson(hit)}}"
            }
            if (endReached || swipes >= limit) break
            val before = screenHash()
            val scrolled = scrollActiveContainer(forward)
            swipes++
            // Let the fling settle before reading the tree again.
            Thread.sleep(160L)
            if (!scrolled || screenHash() == before) {
                if (!canAnyScroll(forward)) {
                    endReached = true
                    break
                }
            }
        }
        return "{\"found\":false,\"swipes\":$swipes,\"end\":$endReached," +
            "\"elapsedMs\":${System.currentTimeMillis() - started}}"
    }

    private fun scrollAction(forward: Boolean): AccessibilityNodeInfo.AccessibilityAction =
        if (forward) AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD
        else AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD

    /** Finds the biggest scrollable container and scrolls it by one page. */
    private fun scrollActiveContainer(forward: Boolean): Boolean {
        val root = rootInActiveWindow ?: return false
        val action = scrollAction(forward)
        var best: AccessibilityNodeInfo? = null
        var bestArea = 0
        walkAll(root) { node ->
            if (node.isScrollable && node.actionList.any { it.id == action.id }) {
                val rect = android.graphics.Rect()
                node.getBoundsInScreen(rect)
                val area = rect.width() * rect.height()
                if (area > bestArea) {
                    bestArea = area
                    best = node
                }
            }
            true
        }
        val node = best
        if (node != null) return node.performAction(action.id)
        val (w, h) = realScreenSize()
        val x = w * 0.5f
        return if (forward) swipe(x, h * 0.74f, x, h * 0.30f, 260)
        else swipe(x, h * 0.30f, x, h * 0.74f, 260)
    }

    private fun canAnyScroll(forward: Boolean): Boolean {
        val root = rootInActiveWindow ?: return false
        val action = scrollAction(forward)
        var can = false
        walkAll(root) { node ->
            if (node.isScrollable && node.actionList.any { it.id == action.id }) {
                can = true
                return@walkAll false
            }
            true
        }
        return can
    }

    // ---- numbered capture and ref actions -----------------------------------
    //
    // The compact read-act protocol. captureUi walks the tree once and emits
    // raw element records plus the resolved AccessibilityNodeInfo references
    // (kept here in a small id-keyed cache, 60 s TTL). The Dart side numbers
    // and formats them (n3 Button "Search"), resolves each ref against a
    // fresh capture right before the step, and calls back with the capture id
    // and the element's path so the action lands on the live node.

    private class NodeCapture(
        val id: Long,
        val at: Long,
        val nodes: List<AccessibilityNodeInfo>,
    )

    private val captureCache = ArrayDeque<NodeCapture>()
    private var captureCounter = 0L

    private fun rememberCapture(id: Long, nodes: List<AccessibilityNodeInfo>) {
        synchronized(captureCache) {
            captureCache.addFirst(NodeCapture(id, System.currentTimeMillis(), nodes))
            while (captureCache.size > 3) captureCache.removeLast()
            val cutoff = System.currentTimeMillis() - 60_000
            while (captureCache.isNotEmpty() && captureCache.last().at < cutoff) {
                captureCache.removeLast()
            }
        }
    }

    private fun cachedCapture(id: Long): NodeCapture? = synchronized(captureCache) {
        captureCache.firstOrNull { it.id == id }
    }

    private fun cleanRaw(cs: CharSequence?): String {
        if (cs == null) return ""
        val s = cs.toString().replace('\n', ' ').trim()
        return if (s.length > 90) s.take(90) else s
    }

    /** Text + description + hint when they differ; the live check before acting. */
    private fun mergedLiveLabel(node: AccessibilityNodeInfo): String {
        val parts = LinkedHashSet<String>()
        for (p in listOf(cleanRaw(node.text), cleanRaw(node.contentDescription), cleanRaw(node.hintText))) {
            if (p.isNotEmpty()) parts.add(p)
        }
        return parts.joinToString(" · ")
    }

    fun captureUi(maxNodes: Int): Map<String, Any?> {
        showIndicator()
        val root = rootInActiveWindow ?: return mapOf(
            "ok" to false,
            "reason" to "No active window. The screen may be locked or a secure window is in front.",
        )
        val size = realScreenSize()
        val id = ++captureCounter
        val cap = maxNodes.coerceIn(50, 900)
        val records = ArrayList<Map<String, Any?>>(cap)
        val held = ArrayList<AccessibilityNodeInfo>(cap)
        var visited = 0

        fun emit(node: AccessibilityNodeInfo, path: String, ancestor: String, depth: Int) {
            visited++
            if (depth > 45 || records.size >= cap || visited > cap * 20) return
            var f = 0
            if (node.isClickable) f = f or 1
            if (node.isLongClickable) f = f or 2
            if (node.isEditable) f = f or 4
            if (node.isCheckable) f = f or 8
            if (node.isChecked) f = f or 16
            if (node.isScrollable) f = f or 32
            if (node.isSelected) f = f or 64
            if (node.isEnabled) f = f or 128
            if (node.isPassword) f = f or 256
            if (node.isFocused) f = f or 512
            // Note: no isExpanded() exists in the a11y API on this SDK range
            // (getExpandedState() is API 36, flagged); bit 1024 stays reserved.
            val rect = android.graphics.Rect()
            node.getBoundsInScreen(rect)
            held.add(node)
            records.add(
                linkedMapOf(
                    "p" to path,
                    "c" to (node.className?.toString() ?: "android.view.View"),
                    "t" to cleanRaw(node.text),
                    "d" to cleanRaw(node.contentDescription),
                    "h" to cleanRaw(node.hintText),
                    "r" to (node.viewIdResourceName ?: ""),
                    "b" to listOf(rect.left, rect.top, rect.right, rect.bottom),
                    "f" to f,
                    "x" to ancestor,
                )
            )
            val own = mergedLiveLabel(node)
            val childAncestor = if (own.isNotEmpty()) own else ancestor
            for (i in 0 until node.childCount) {
                if (records.size >= cap) break
                val child = node.getChild(i) ?: continue
                emit(child, "$path/$i", childAncestor, depth + 1)
            }
        }

        emit(root, "", "", 0)
        rememberCapture(id, held)

        val overlays = ArrayList<String>()
        var ime = false
        try {
            for (w in windows) {
                // The IME window is listed while it is on screen; presence is
                // the signal (AccessibilityWindowInfo has no isVisible()).
                if (w.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                    ime = true
                    continue
                }
                if (w.isActive) continue
                val pkg = w.root?.packageName?.toString() ?: continue
                overlays.add("$pkg ${windowTypeName(w.type)}")
            }
        } catch (_: Throwable) {
        }
        return mapOf(
            "ok" to true,
            "id" to id,
            "package" to (root.packageName?.toString() ?: ""),
            "window" to (root.className?.toString()?.substringAfterLast('.') ?: "Window"),
            "width" to size.first,
            "height" to size.second,
            "ime" to ime,
            "overlays" to overlays,
            "nodes" to records,
        )
    }

    private fun windowTypeName(type: Int): String = when (type) {
        AccessibilityWindowInfo.TYPE_APPLICATION -> "app"
        AccessibilityWindowInfo.TYPE_INPUT_METHOD -> "ime"
        AccessibilityWindowInfo.TYPE_SYSTEM -> "system"
        AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> "overlay"
        else -> "window"
    }

    /**
     * Acts on the element the Dart resolver matched in capture [captureId].
     * The node comes from the capture cache (refreshed), or by walking the
     * recorded child path; the label is verified against [expected] so a
     * mid-flight screen change cannot retarget the action.
     */
    fun actOnUi(
        action: String,
        captureId: Long,
        ref: Int,
        path: String,
        expected: String,
        text: String,
        clear: Boolean,
        forward: Boolean,
    ): Map<String, Any?> {
        showIndicator()
        val root = rootInActiveWindow ?: return mapOf(
            "ok" to false,
            "reason" to "No active window. The screen may be locked or a secure window is in front.",
        )
        val node = nodeFor(captureId, ref, path, root)
            ?: return mapOf("ok" to false, "reason" to "the target left the live tree")
        val live = mergedLiveLabel(node)
        if (expected.isNotEmpty() && live.isNotEmpty() &&
            !live.contains(expected, ignoreCase = true) &&
            !expected.contains(live, ignoreCase = true)
        ) {
            return mapOf("ok" to false, "reason" to "the target now reads \"$live\"")
        }
        if (!node.isEnabled) return mapOf("ok" to false, "reason" to "the target is disabled")
        val rect = android.graphics.Rect()
        node.getBoundsInScreen(rect)
        if (rect.isEmpty) return mapOf("ok" to false, "reason" to "the target is not visible on screen")
        when (action) {
            "tap", "toggle" -> {
                val ok = tapNode(node)
                var detail = if (ok) "tapped \"${live.take(60)}\"" else "tap refused"
                if (ok && action == "toggle") {
                    val checkable = findCheckableNear(node)
                    if (checkable != null) {
                        checkable.refresh()
                        detail = "toggled \"${live.take(40)}\", now " +
                            if (checkable.isChecked) "on" else "off"
                    }
                }
                return mapOf("ok" to ok, "detail" to detail)
            }

            "longPress" -> {
                val ok = longClickNode(node)
                return mapOf(
                    "ok" to ok,
                    "detail" to if (ok) "held \"${live.take(60)}\"" else "long press refused",
                )
            }

            "type" -> return setNodeText(node, text, clear)
            "scroll" -> return scrollNode(node, forward)
            else -> return mapOf("ok" to false, "reason" to "unknown action \"$action\"")
        }
    }

    private fun nodeFor(
        captureId: Long,
        ref: Int,
        path: String,
        root: AccessibilityNodeInfo,
    ): AccessibilityNodeInfo? {
        val capture = cachedCapture(captureId)
        if (capture != null && ref in capture.nodes.indices) {
            val node = capture.nodes[ref]
            if (node.refresh()) return node
        }
        if (path.isEmpty()) return root
        var current: AccessibilityNodeInfo = root
        for (part in path.split('/')) {
            val index = part.toIntOrNull() ?: return null
            if (index < 0) return null
            val child = current.getChild(index) ?: return null
            current = child
        }
        return current
    }

    private fun findCheckableNear(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isCheckable) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            if (child.isCheckable) return child
        }
        var current = node.parent
        var depth = 0
        while (current != null && depth < 3) {
            if (current.isCheckable) return current
            current = current.parent
            depth++
        }
        return null
    }

    private fun longClickNode(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth < 6) {
            if (current.isLongClickable || current.isClickable) {
                if (current.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)) return true
                if (current.isLongClickable) break
            }
            current = current.parent
            depth++
        }
        val rect = android.graphics.Rect()
        node.getBoundsInScreen(rect)
        return longPress(rect.exactCenterX(), rect.exactCenterY())
    }

    private fun setNodeText(node: AccessibilityNodeInfo, text: String, clear: Boolean): Map<String, Any?> {
        var target = node
        if (!target.isEditable) {
            // The ref often points at the labelled container; the editable is inside.
            var found: AccessibilityNodeInfo? = null
            fun dig(n: AccessibilityNodeInfo, depth: Int) {
                if (found != null || depth > 2) return
                if (n.isEditable) {
                    found = n
                    return
                }
                for (i in 0 until n.childCount) {
                    val child = n.getChild(i) ?: continue
                    dig(child, depth + 1)
                    if (found != null) return
                }
            }
            dig(target, 0)
            val editable = found
            if (editable != null) target = editable
            else return mapOf("ok" to false, "reason" to "the target is not a text field")
        }
        // Focus first: many fields only commit the change while focused.
        target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        if (clear) {
            target.performAction(
                AccessibilityNodeInfo.ACTION_SET_TEXT,
                Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
                },
            )
        }
        val ok = target.performAction(
            AccessibilityNodeInfo.ACTION_SET_TEXT,
            Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            },
        )
        return mapOf(
            "ok" to ok,
            "detail" to if (ok) "typed ${text.length} char(s) into \"${labelOf(target).take(40)}\""
            else "typing refused",
        )
    }

    private fun canScrollMore(node: AccessibilityNodeInfo, forward: Boolean): Boolean {
        val action = scrollAction(forward)
        if (!node.refresh()) return false
        if (node.isScrollable && node.actionList.any { it.id == action.id }) return true
        var current = node.parent
        var depth = 0
        while (current != null && depth < 5) {
            if (current.isScrollable && current.actionList.any { it.id == action.id }) return true
            current = current.parent
            depth++
        }
        return false
    }

    /** Scrolls the node (or its nearest scrollable container) by one page. */
    private fun scrollNode(node: AccessibilityNodeInfo, forward: Boolean): Map<String, Any?> {
        val action = scrollAction(forward)
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth < 6) {
            if (current.isScrollable && current.actionList.any { it.id == action.id }) {
                val scrolled = current.performAction(action.id)
                val canMore = canScrollMore(current, forward)
                return mapOf(
                    "ok" to scrolled,
                    "detail" to if (scrolled) {
                        "scrolled ${if (forward) "forward" else "back"}" +
                            (if (canMore) "" else " — reached the end")
                    } else "already at the ${if (forward) "end" else "start"}",
                )
            }
            current = current.parent
            depth++
        }
        // No scroll container action: gesture inside the element's bounds.
        val rect = android.graphics.Rect()
        node.getBoundsInScreen(rect)
        if (rect.isEmpty) return mapOf("ok" to false, "reason" to "the target is not visible")
        val (w, h) = realScreenSize()
        val x = rect.exactCenterX().coerceIn(4f, w - 4f)
        val up = rect.height() * 0.3f
        val y1 = (rect.centerY() + up).coerceAtMost(h - 4f)
        val y2 = (rect.centerY() - up).coerceAtLeast(4f)
        val ok = if (forward) swipe(x, y1, x, y2, 300) else swipe(x, y2, x, y1, 300)
        return mapOf(
            "ok" to ok,
            "detail" to if (ok) "gesture-scrolled ${if (forward) "forward" else "back"}"
            else "scroll refused",
        )
    }

    /** Finds a label and taps it semantically (click action, not a pixel). */
    fun tapUiText(text: String, index: Int): Map<String, Any?> {
        showIndicator()
        val root = rootInActiveWindow ?: return mapOf("ok" to false, "reason" to "No active window")
        val hits = ArrayList<AccessibilityNodeInfo>()
        val needle = text.lowercase()
        walkAll(root) { node ->
            val label = labelOf(node)
            if (label.isNotEmpty() && label.lowercase().contains(needle)) {
                val rect = android.graphics.Rect()
                node.getBoundsInScreen(rect)
                if (rect.width() > 0 && rect.height() > 0) hits.add(node)
            }
            hits.size < 20
        }
        if (hits.isEmpty()) return mapOf("ok" to false, "reason" to "nothing on screen says \"$text\"")
        val pick = index.coerceIn(0, hits.size - 1)
        val node = hits[pick]
        val ok = tapNode(node)
        return mapOf(
            "ok" to ok,
            "matches" to hits.size,
            "detail" to if (ok) {
                "tapped \"${labelOf(node).take(60)}\" (semantic tap, match ${pick + 1} of ${hits.size})"
            } else "tap refused",
        )
    }

    /** Waits for a label to appear, polling the tree instead of screenshotting. */
    fun waitFor(query: String, timeoutMs: Int): String {
        val started = System.currentTimeMillis()
        val deadline = started + timeoutMs.coerceIn(200, 30000)
        while (System.currentTimeMillis() < deadline) {
            val hit = firstMatch(query)
            if (hit != null) {
                return "{\"found\":true,\"elapsedMs\":${System.currentTimeMillis() - started}," +
                    "\"match\":${matchJson(hit)}}"
            }
            Thread.sleep(150L)
        }
        return "{\"found\":false,\"elapsedMs\":${System.currentTimeMillis() - started}}"
    }

    /** Cheap revision of the visible tree: text plus bounds, hashed. */
    fun screenHash(): String {
        val root = rootInActiveWindow ?: return "none"
        var hash = 0x811c9dc5L
        var nodes = 0
        walkAll(root) { node ->
            val label = labelOf(node)
            if (label.isNotEmpty()) {
                val rect = android.graphics.Rect()
                node.getBoundsInScreen(rect)
                val text = "$label@${rect.left},${rect.top},${rect.right},${rect.bottom};"
                for (unit in text.toCharArray()) {
                    hash = ((hash xor unit.code.toLong()) * 0x01000193L) and 0xFFFFFFFFL
                }
                nodes++
            }
            true
        }
        return "${hash.toString(16)}:$nodes"
    }

    private fun tapNode(node: AccessibilityNodeInfo): Boolean {
        // Prefer the accessibility action: works on nodes the raw gesture would miss.
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth < 6) {
            if (current.isClickable) {
                if (current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                break
            }
            current = current.parent
            depth++
        }
        val rect = android.graphics.Rect()
        node.getBoundsInScreen(rect)
        return tap(rect.exactCenterX(), rect.exactCenterY())
    }

    /**
     * Runs a JSON array of steps on-device and returns a trace. Supported ops:
     * tapText, tap, scrollTo, waitFor, type, swipe, press, sleep, find.
     * Stops at the first failing step unless that step sets "optional": true.
     */
    fun runSteps(stepsJson: String): String {
        val started = System.currentTimeMillis()
        val steps: org.json.JSONArray = try {
            org.json.JSONArray(stepsJson)
        } catch (e: Throwable) {
            return "{\"ok\":false,\"error\":\"steps must be a JSON array\"}"
        }
        val trace = ArrayList<String>()
        var failed = false
        for (index in 0 until steps.length()) {
            val step = steps.optJSONObject(index) ?: continue
            val op = step.optString("op", "").trim()
            val stepStart = System.currentTimeMillis()
            var ok = false
            var detail = ""
            when (op) {
                "tapText" -> {
                    val text = step.optString("text")
                    val indexInPage = step.optInt("index", 0)
                    val hits = ArrayList<AccessibilityNodeInfo>()
                    val needle = text.lowercase()
                    walkAll(rootInActiveWindow ?: return "{\"ok\":false,\"error\":\"no window\"}") { node ->
                        val label = labelOf(node)
                        if (label.isNotEmpty() && label.lowercase().contains(needle)) {
                            val rect = android.graphics.Rect()
                            node.getBoundsInScreen(rect)
                            if (rect.width() > 0 && rect.height() > 0) hits.add(node)
                        }
                        hits.size < 20
                    }
                    if (hits.isEmpty()) {
                        detail = "nothing says \"$text\""
                    } else {
                        val node = hits[indexInPage.coerceIn(0, hits.size - 1)]
                        ok = tapNode(node)
                        detail = if (ok) "tapped ${labelOf(node).take(60)}" else "tap refused"
                    }
                }

                "tap" -> {
                    ok = tap(
                        step.optDouble("x", -1.0).toFloat(),
                        step.optDouble("y", -1.0).toFloat(),
                    )
                    detail = if (ok) "tapped" else "tap refused"
                }

                "scrollTo" -> {
                    val result = scrollTo(
                        step.optString("text"),
                        step.optInt("maxSwipes", 6),
                        step.optString("direction", "forward") != "back",
                    )
                    ok = result.contains("\"found\":true")
                    detail = result
                }

                "waitFor" -> {
                    val result = waitFor(
                        step.optString("text"),
                        step.optInt("timeoutMs", 4000),
                    )
                    ok = result.contains("\"found\":true")
                    detail = result
                }

                "type" -> {
                    val result = typeText(
                        step.optString("text"),
                        step.optBoolean("submit", false),
                    )
                    ok = result["ok"] == true
                    detail = if (ok) "typed" else (result["reason"]?.toString() ?: "type failed")
                }

                "swipe" -> {
                    ok = swipe(
                        step.optDouble("x1", 0.0).toFloat(),
                        step.optDouble("y1", 0.0).toFloat(),
                        step.optDouble("x2", 0.0).toFloat(),
                        step.optDouble("y2", 0.0).toFloat(),
                        step.optLong("durationMs", 300),
                    )
                    detail = if (ok) "swiped" else "swipe refused"
                }

                "press" -> {
                    ok = pressKey(step.optString("key", "back"))
                    detail = "pressed ${step.optString("key", "back")}"
                }

                "sleep" -> {
                    Thread.sleep(step.optLong("ms", 500).coerceIn(0, 20000))
                    ok = true
                    detail = "slept"
                }

                "find" -> {
                    val hit = firstMatch(step.optString("text"))
                    ok = hit != null
                    detail = hit?.let { matchJson(it) } ?: "not found"
                }

                else -> detail = "unknown op \"$op\""
            }
            val ms = System.currentTimeMillis() - stepStart
            trace.add(
                "{" +
                    "\"step\":${index + 1}," +
                    "\"op\":" + org.json.JSONObject.quote(op) + "," +
                    "\"ok\":$ok," +
                    "\"ms\":$ms," +
                    "\"detail\":" + org.json.JSONObject.quote(detail.take(400)) +
                    "}",
            )
            if (!ok && !step.optBoolean("optional", false)) {
                failed = true
                break
            }
        }
        return "{\"ok\":${!failed},\"steps\":${trace.size}," +
            "\"totalMs\":${System.currentTimeMillis() - started}," +
            "\"trace\":[${trace.joinToString(",")}]}"
    }

    // ---- input -------------------------------------------------------------

    fun tap(x: Float, y: Float): Boolean {
        showIndicator()
        if (stopRect?.contains(x.toInt(), y.toInt()) == true) return false
        val path = Path().apply { moveTo(x, y) }
        return dispatch(path, 60)
    }

    fun longPress(x: Float, y: Float): Boolean {
        showIndicator()
        if (stopRect?.contains(x.toInt(), y.toInt()) == true) return false
        val path = Path().apply { moveTo(x, y) }
        return dispatch(path, 650)
    }

    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): Boolean {
        showIndicator()
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        return dispatch(path, durationMs.coerceIn(80, 4000))
    }

    private fun dispatch(path: Path, ms: Long): Boolean {
        val stroke = GestureDescription.StrokeDescription(path, 0, ms)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val latch = CountDownLatch(1)
        var completed = false
        val callback = object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                completed = true
                latch.countDown()
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                completed = false
                latch.countDown()
            }
        }
        val issued = dispatchGesture(gesture, callback, null)
        if (!issued) return false
        // Wait for the gesture to land so the next screen_ui read is not stale.
        latch.await(8, TimeUnit.SECONDS)
        return completed
    }

    fun typeText(text: String, submit: Boolean): Map<String, Any?> {
        showIndicator()
        val root = rootInActiveWindow
            ?: return mapOf("ok" to false, "reason" to "No active window")
        // Only a focused field, never the first editable on the screen: typing
        // into a field the model never chose is worse than an honest miss.
        val node = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (node == null || !node.isEditable) {
            return mapOf(
                "ok" to false,
                "reason" to "No text field has focus. Tap the field first (or use a ui_do type ref), then type.",
            )
        }
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        var submitted = false
        if (submit && Build.VERSION.SDK_INT >= 30) {
            submitted = node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        }
        return mapOf("ok" to ok, "submitted" to submitted)
    }

    fun pressKey(key: String): Boolean = run {
        showIndicator()
        when (key.lowercase()) {
        "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
        "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
        "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
        "notifications" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
        "enter" -> {
            val node = focusedEditable()
            node != null && Build.VERSION.SDK_INT >= 30 &&
                node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        }
        "delete" -> backspace()
        else -> false
        }
    }

    private fun focusedEditable(): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        // Focused field only: no first-editable fallback, same rule as typeText.
        val focus = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        return if (focus != null && focus.isEditable) focus else null
    }

    private fun backspace(): Boolean {
        val node = focusedEditable() ?: return false
        if (node.isPassword) return false
        val current = node.text?.toString() ?: ""
        if (current.isEmpty()) return false
        val next = current.dropLast(1)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, next)
        }
        return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    // ---- screenshot --------------------------------------------------------

    fun screenshot(maxPx: Int, quality: Int): Map<String, Any?> {
        showIndicator()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            throw IllegalStateException("Screenshots need Android 11 or newer. Use screen_ui instead.")
        }
        val bmp = capture() ?: throw IllegalStateException("Screenshot failed. Make sure the screen is on and the device is unlocked.")
        return try {
            ImageOps.encodeBitmap(bmp, maxPx, quality)
        } finally {
            bmp.recycle()
        }
    }

    private fun capture(): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val latch = CountDownLatch(1)
        val delivered = java.util.concurrent.atomic.AtomicBoolean(false)
        var result: Bitmap? = null
        takeScreenshot(
            Display.DEFAULT_DISPLAY,
            mainExecutor,
            object : TakeScreenshotCallback {
                override fun onSuccess(screenshot: ScreenshotResult) {
                    val buffer = screenshot.hardwareBuffer
                    try {
                        if (!delivered.compareAndSet(false, true)) return
                        val wrapped = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                        result = wrapped?.copy(Bitmap.Config.ARGB_8888, false)
                    } catch (_: Throwable) {
                        result = null
                    } finally {
                        buffer.close()
                        latch.countDown()
                    }
                }

                override fun onFailure(errorCode: Int) {
                    delivered.set(true)
                    latch.countDown()
                }
            },
        )
        if (!latch.await(8, TimeUnit.SECONDS)) {
            // Mark it delivered so a late bitmap is not assigned after we return.
            delivered.set(true)
        }
        return result
    }

    companion object {
        @Volatile
        var instance: A11yService? = null
            private set

        /** Called from the Stop button on the pill, wired by MainActivity. */
        @Volatile
        var onStopRequested: (() -> Unit)? = null

        /**
         * True while a run owns the screen. MIUI tears the service down and
         * rebinds it every few seconds, so the overlay request must survive a
         * null instance: the flag is replayed in onServiceConnected.
         */
        @Volatile
        private var overlayVisible = false

        fun connected(): Boolean = instance != null

        /**
         * [active] = a run started or ended. Starting no longer raises the pill:
         * a chat-only answer must not paint a screen-control frame. Ending
         * clears it. The pill itself is raised by the first gesture.
         */
        fun setRunActive(active: Boolean) {
            if (active) {
                instance?.armIndicator()
                return
            }
            overlayVisible = false
            instance?.hideIndicator()
        }

        internal fun runIsActive(): Boolean = overlayVisible

        /** Replay the overlay after a rebind, without a new gesture. */
        internal fun restoreIfRunning(service: A11yService) {
            if (overlayVisible) service.showIndicator()
        }
    }
}
