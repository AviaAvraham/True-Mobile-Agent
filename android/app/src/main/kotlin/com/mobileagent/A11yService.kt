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
        // Cold start can probe permissions before the service binds; let the
        // app refresh so the "screen control disconnected" banner clears.
        try {
            com.mobileagent.app.MobileAgentApp.container(this).events.onPermissionsChanged()
        } catch (_: Throwable) {
        }
    }

    override fun onDestroy() {
        // Drop the view only. hideIndicator() would also clear the
        // companion replay flags (overlayVisible/suppressed), and MIUI
        // destroys and rebinds this service mid-session — every
        // `uiautomator dump` does it — so clearing them here made the
        // bar vanish for good on the first rebind instead of being
        // replayed by restoreIfRunning on the next bind.
        removeBarViewOnly()
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // The window changed under a live session (the agent opened another
        // app, a sheet came up, the keyboard moved the composer): the auto
        // dock has to follow, or it ends up sitting on the new screen's
        // bottom buttons. A dragged bar (barBottomY >= 0) never moves here.
        if (event == null || !controlSession || statusBarView == null || barBottomY >= 0) return
        val type = event.eventType
        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            type != AccessibilityEvent.TYPE_WINDOWS_CHANGED
        ) {
            return
        }
        scheduleAutoRedock()
    }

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

    // Written on the main thread (bar lifecycle), read on bridge threads
    // (gesture stop-rect check): volatile so a gesture never races a stale
    // null and lands on the bar.
    @Volatile
    private var statusBarView: android.view.View? = null
    private var stopButtonView: android.view.View? = null
    private var statusView: android.widget.TextView? = null
    private var recentView: android.widget.TextView? = null
    @Volatile
    private var stopRect: android.graphics.Rect? = null
    private var barParamsField: WindowManager.LayoutParams? = null
    private var barLayoutListener:
        android.view.ViewTreeObserver.OnGlobalLayoutListener? = null
    @Volatile
    private var controlSession = false
    /** Set on hide so a late/parallel tool cannot raise the overlay again. */
    @Volatile
    private var suppressed = false

    /** One injected gesture at a time; see [dispatch]. */
    private val dispatchBusy =
        java.util.concurrent.atomic.AtomicBoolean(false)

    @Volatile
    private var dispatchStartedAtMs = 0L

    private val ui = android.os.Handler(android.os.Looper.getMainLooper())

    /** True while a delayed auto-redock is queued; coalesces event storms. */
    private var autoDockScheduled = false

    @Volatile
    private var lastAutoDockAtMs = 0L

    /** One interactive node found by the bottom-chrome scan. */
    private class ChromeNode(
        val rect: android.graphics.Rect,
        val inScroll: Boolean,
        val editable: Boolean,
    )

    /** Clear the stop suppression; the pill appears on the first real gesture. */
    fun armIndicator() {
        suppressed = false
        // Do NOT show the overlay here: a chat-only answer never touches the
        // screen, and an orange frame for a reply nobody asked to control is
        // noise. showIndicator() is called by every gesture instead.
    }

    fun startControlSession() {
        suppressed = false
        controlSession = true
        sessionWanted = true
        synchronized(recentActions) { recentActions.clear() }
        barX = -1
        barBottomY = -1
        showIndicator("Screen control on")
    }

    fun stopControlSession(bringToFront: Boolean = true) {
        val wasActive = controlSession
        val wasRequested = clearControlSessionRequest()
        controlSession = false
        overlayVisible = false
        hideIndicator()
        if ((wasActive || wasRequested) && bringToFront) bringAppFront(this)
    }

    private fun recordRecent(label: String) {
        val t = label.trim()
        if (t.isEmpty() || t == "Mobile Agent is working") return
        val text: String
        synchronized(recentActions) {
            if (recentActions.firstOrNull() == t) return
            recentActions.addFirst(t)
            while (recentActions.size > 2) recentActions.removeLast()
            text = recentActions.joinToString("\n") { "• $it" }
        }
        // Callers run on the bridge thread; the views belong to the main
        // thread. Touching them here threw CalledFromWrongThreadException
        // and aborted the drive call mid-sequence.
        ui.post {
            recentView?.text = text
            recentView?.visibility = android.view.View.VISIBLE
        }
    }

    /**
     * Top edge (screen px) of the active window's bottom chrome: the band of
     * interactive elements anchored at the bottom of the app window (a chat
     * composer, a tab bar, a dialog's buttons, a bottom toolbar). This is
     * the line the bar must never cross in its default position.
     *
     * The scan takes the bottommost interactive row, then grows the band
     * upward only across rows that touch it and are fixed chrome rather
     * than scrolled content: a row outside any scroll container (the field
     * above the composer buttons, a stacked dialog button, a mini-player
     * above a tab bar), an editable, or several controls side by side.
     * A single full-width row inside a scroll container stops the growth,
     * so a list's rows do not pull the band up the whole screen; the
     * bottom row itself is still protected.
     *
     * Returns -1 when the window was read and has no bottom chrome (the
     * lowest interactive element ends above the lower half of the screen,
     * or there is none), and -2 when the window cannot be read yet (no
     * active window mid-transition) so callers keep the current spot
     * instead of jumping to a fallback. When the keyboard is the active
     * window, the keyboard's top edge is the chrome top.
     */
    private fun bottomChromeTopY(screenW: Int, screenH: Int): Int {
        try {
            try {
                val active = windows.firstOrNull { it.isActive }
                if (active != null &&
                    active.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD
                ) {
                    val root = rootInActiveWindow ?: return -2
                    val r = android.graphics.Rect()
                    root.getBoundsInScreen(r)
                    return if (r.top > 0) r.top else -2
                }
            } catch (_: Throwable) {
            }
            val root = rootInActiveWindow ?: return -2
            val candidates = ArrayList<ChromeNode>()

            fun walk(node: AccessibilityNodeInfo, inScroll: Boolean, depth: Int) {
                if (depth > 45) return
                val scrollHere = inScroll || node.isScrollable
                if (node.isEnabled &&
                    (node.isClickable || node.isEditable ||
                        node.isLongClickable || node.isCheckable)
                ) {
                    val r = android.graphics.Rect()
                    node.getBoundsInScreen(r)
                    if (!r.isEmpty && r.height() in dp(20)..(screenH * 2 / 5)) {
                        candidates.add(ChromeNode(r, scrollHere, node.isEditable))
                    }
                }
                for (i in 0 until node.childCount) {
                    val child = node.getChild(i) ?: continue
                    walk(child, scrollHere, depth + 1)
                }
            }
            walk(root, false, 0)
            if (candidates.isEmpty()) return -1
            val bottomEdge = candidates.maxOf { it.rect.bottom }
            if (bottomEdge < screenH * 45 / 100) return -1
            val rowTol = dp(24)
            var clusterTop = candidates
                .filter { it.rect.bottom >= bottomEdge - rowTol }
                .minOf { it.rect.top }
            var guard = 0
            while (guard++ < 3) {
                val above = candidates.filter {
                    it.rect.bottom >= clusterTop - rowTol &&
                        it.rect.bottom <= clusterTop + rowTol &&
                        it.rect.top < clusterTop - dp(12)
                }
                if (above.isEmpty()) break
                // Narrow rows are popups/menus anchored to a control (the
                // attach menu above the composer): climbing them makes the
                // bar jump up when a menu opens and strand it there when
                // the menu closes without a window-state event. Fixed
                // chrome rows (composer field, mini-player, stacked dialog
                // buttons) span most of the screen width.
                val span = above.maxOf { it.rect.right } - above.minOf { it.rect.left }
                if (span < screenW * 60 / 100) break
                val sideBySide = above.size >= 2 &&
                    above.maxOf { it.rect.centerX() } -
                    above.minOf { it.rect.centerX() } > screenW * 15 / 100
                if (!sideBySide && above.none { it.editable } &&
                    above.all { it.inScroll }
                ) {
                    break
                }
                val newTop = above.minOf { it.rect.top }
                if (bottomEdge - newTop > dp(220)) break
                clusterTop = newTop
            }
            return clusterTop
        } catch (_: Throwable) {
            return -2
        }
    }

    /**
     * params.y (distance from the screen bottom, Gravity.BOTTOM) for the
     * auto dock: the bar's bottom edge sits [dp] above the bottom chrome's
     * top edge, or just above the screen bottom when the window has no
     * bottom chrome. Null when the active window cannot be read yet.
     * [barBottomY] in the companion is the on/off switch: -1 = auto,
     * >= 0 = the user dragged the bar here and it stays put.
     */
    private fun autoDockBottomY(screenW: Int, screenH: Int, barHeight: Int): Int? {
        val top = bottomChromeTopY(screenW, screenH)
        if (top == -2) return null
        val desiredBottom = if (top >= 0) top - dp(8) else screenH - dp(12)
        val maxY = (screenH - barHeight - dp(24)).coerceAtLeast(0)
        return (screenH - desiredBottom).coerceIn(0, maxY)
    }

    /** Move the bar to the auto-dock spot for the current window. UI thread. */
    private fun redockIfAuto() {
        if (!controlSession || barBottomY >= 0) return
        val bar = statusBarView ?: return
        val params = barParamsField ?: return
        val now = System.currentTimeMillis()
        if (now - lastAutoDockAtMs < 350) return
        lastAutoDockAtMs = now
        val size = realScreenSize()
        // Rotation keeps this activity running: a width frozen at creation
        // can exceed the new display width. Correct it here too.
        val wantW = (size.first - dp(24)).coerceAtLeast(dp(160))
        var layoutDirty = false
        if (params.width != wantW) {
            params.width = wantW
            params.x = params.x.coerceIn(0, (size.first - wantW).coerceAtLeast(0))
            layoutDirty = true
        }
        val barH = if (bar.height > 0) bar.height else dp(72)
        val desired = autoDockBottomY(size.first, size.second, barH) ?: return
        if (!layoutDirty && kotlin.math.abs(desired - params.y) <= dp(4)) return
        params.y = desired
        try {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            wm.updateViewLayout(bar, params)
            bar.post { updateOverlayRect(bar) }
        } catch (t: Throwable) {
            android.util.Log.e("MobileAgent", "control bar redock failed: ${t.message}", t)
        }
    }

    private fun scheduleAutoRedock() {
        if (autoDockScheduled) return
        autoDockScheduled = true
        // Delay so the new window's tree has settled before it is scanned.
        ui.postDelayed({
            autoDockScheduled = false
            redockIfAuto()
        }, 600)
    }

    /**
     * Bottom status bar, one touchable window:
     * - full-width slim bar. Its DEFAULT position is auto-docked just above
     *   the active window's bottom chrome (see [bottomChromeTopY]), never
     *   flush with the screen bottom: flush only missed the app's buttons
     *   while the system nav inset happened to be taller than the bar, and
     *   covered the composer/tab bar on gesture-nav devices where it is
     *   not. Docking above the chrome covers a strip of scrolled content
     *   instead of controls, and the dock follows the window until the
     *   user drags the bar, which fixes the position for the session;
     * - the whole bar is the drag handle (every child shares the handler)
     *   and carries the Stop button at its trailing end: a tap there stops,
     *   anywhere else is drag-only. No pause state exists;
     * - [stopRect] tracks the whole bar so agent taps/swipes never land on
     *   it. The drag position persists in the companion across MIUI
     *   rebinds, which otherwise recreate the overlay at the default spot
     *   mid-drag and make a successful drag look like it never happened.
     *   The bar is only up during an explicit screen-control session
     *   (start_screen_control).
     */
    fun showIndicator(label: String = "Mobile Agent is working") {
        if (suppressed || !controlSession) return
        overlayVisible = true
        ui.post {
            // Re-check at execution time: hide/stop may have landed between
            // the call-time check and this post, and a queued show must not
            // resurrect the bar after hideIndicator removed it (nor run on a
            // superseded service instance after a rebind).
            if (suppressed || !controlSession || instance !== this) return@post
            if (statusBarView != null) {
                statusView?.text = label
                recordRecent(label)
                // A gesture on a new screen is a show call too: keep the
                // auto dock glued above that screen's bottom chrome.
                redockIfAuto()
                return@post
            }
            val screenSize = realScreenSize()
            val barWidth = (screenSize.first - dp(24)).coerceAtLeast(dp(160))
            if (barX < 0) barX = dp(12)
            // barBottomY < 0 is the auto dock, recomputed from the active
            // window below; >= 0 is a position the user dragged to (and
            // restored across a rebind), which is used as-is.
            val initialBottomY = if (barBottomY >= 0) {
                barBottomY
            } else {
                autoDockBottomY(screenSize.first, screenSize.second, dp(72)) ?: dp(12)
            }
            lastAutoDockAtMs = System.currentTimeMillis()

            val status = android.widget.TextView(this).apply {
                text = label
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setTextColor(Color.parseColor("#E9EBF0"))
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                isClickable = false
                isFocusable = false
            }
            val recent = android.widget.TextView(this).apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                setTextColor(Color.parseColor("#FF9AA5B5"))
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
                visibility = android.view.View.GONE
                setPadding(0, dp(1), 0, 0)
                isClickable = false
                isFocusable = false
            }
            val texts = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
                )
                addView(status)
                addView(recent)
            }
            val stop = android.widget.TextView(this).apply {
                text = "■ Stop"
                contentDescription = "Stop screen control"
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor("#FFFFD9D2"))
                setPadding(dp(12), 0, dp(12), 0)
                background = GradientDrawable().apply {
                    cornerRadius = dp(12).toFloat()
                    setColor(Color.parseColor("#FFB3261E"))
                    setStroke(dp(1), Color.parseColor("#FFFF8A3D"))
                }
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, dp(44),
                ).apply { marginStart = dp(8) }
                isClickable = false
                isFocusable = false
            }
            val bar = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(6), dp(8), dp(6))
                background = GradientDrawable().apply {
                    cornerRadius = dp(18).toFloat()
                    setColor(Color.parseColor("#E6171B23"))
                    setStroke(dp(1), Color.parseColor("#FFFF8A3D"))
                }
                addView(texts)
                addView(stop)
            }
            val params = WindowManager.LayoutParams(
                barWidth,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                // NOT_TOUCH_MODAL keeps touches outside the bar going to the
                // app below; without it the bar window is touch-modal and
                // swallows every agent tap on the rest of the screen.
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            ).apply {
                // LEFT (absolute), not START: x stays a plain left offset
                // in RTL locales too, matching the stopRect math.
                gravity = Gravity.BOTTOM or Gravity.LEFT
                x = barX.coerceIn(0, (screenSize.first - barWidth).coerceAtLeast(0))
                y = initialBottomY.coerceIn(
                    0, (screenSize.second - dp(56)).coerceAtLeast(0),
                )
            }
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val touchSlop = android.view.ViewConfiguration.get(this).scaledTouchSlop
            var downX = 0f
            var downY = 0f
            var startX = 0
            var startBottomY = 0
            var dragging = false
            // One handler on the root and every child. A root-only listener
            // never sees touches a child consumes, and local (non-raw)
            // coords shrink as the window follows the finger, cancelling
            // the drag — both are how bottom-bar drags died before.
            val onTouch = android.view.View.OnTouchListener { v, ev ->
                when (ev.action) {
                    android.view.MotionEvent.ACTION_DOWN -> {
                        downX = ev.rawX
                        downY = ev.rawY
                        startX = params.x
                        startBottomY = params.y
                        dragging = false
                        true
                    }
                    android.view.MotionEvent.ACTION_MOVE -> {
                        val dx = ev.rawX - downX
                        val dy = ev.rawY - downY
                        if (!dragging &&
                            kotlin.math.abs(dx) + kotlin.math.abs(dy) > touchSlop
                        ) {
                            dragging = true
                        }
                        if (dragging) {
                            // Recompute per move: the activity survives
                            // rotation, and size/width captured at creation
                            // would clamp to the old orientation.
                            val curSize = realScreenSize()
                            val curBarW =
                                (curSize.first - dp(24)).coerceAtLeast(dp(160))
                            if (params.width != curBarW) params.width = curBarW
                            params.x = (startX + dx.toInt())
                                .coerceIn(0, (curSize.first - curBarW).coerceAtLeast(0))
                            // Gravity.BOTTOM: y grows upward from the screen
                            // bottom, so an upward finger (dy < 0) raises it.
                            val barH = if (bar.height > 0) bar.height else dp(56)
                            params.y = (startBottomY - dy.toInt())
                                .coerceIn(0, (curSize.second - barH).coerceAtLeast(0))
                            barX = params.x
                            barBottomY = params.y
                            try {
                                wm.updateViewLayout(bar, params)
                            } catch (t: Throwable) {
                                android.util.Log.e(
                                    "MobileAgent", "control bar drag failed: ${t.message}", t,
                                )
                            }
                            if (bar.height > 0) {
                                stopRect = android.graphics.Rect(
                                    params.x,
                                    curSize.second - params.y - bar.height,
                                    params.x + curBarW,
                                    curSize.second - params.y,
                                )
                            }
                        }
                        true
                    }
                    android.view.MotionEvent.ACTION_UP -> {
                        if (!dragging && v === stop) {
                            onStopRequested?.invoke()
                            stopControlSession()
                        }
                        dragging = false
                        true
                    }
                    android.view.MotionEvent.ACTION_CANCEL -> {
                        dragging = false
                        true
                    }
                    else -> true
                }
            }
            bar.setOnTouchListener(onTouch)
            texts.setOnTouchListener(onTouch)
            status.setOnTouchListener(onTouch)
            recent.setOnTouchListener(onTouch)
            stop.setOnTouchListener(onTouch)

            try {
                wm.addView(bar, params)
                statusBarView = bar
                statusView = status
                recentView = recent
                stopButtonView = stop
                barParamsField = params
                val layoutListener =
                    android.view.ViewTreeObserver.OnGlobalLayoutListener {
                        updateOverlayRect(bar)
                    }
                barLayoutListener = layoutListener
                bar.viewTreeObserver.addOnGlobalLayoutListener(layoutListener)
                bar.post { updateOverlayRect(bar) }
                recordRecent(label)
                // A rebind replay recreates the views mid-session: put the
                // surviving recent-actions feed back on screen (the label
                // above is the generic one recordRecent filters out).
                synchronized(recentActions) {
                    if (recentActions.isNotEmpty()) {
                        recent.text = recentActions.joinToString("\n") { "• $it" }
                        recent.visibility = android.view.View.VISIBLE
                    }
                }
            } catch (t: Throwable) {
                android.util.Log.e("MobileAgent", "control bar failed: ${t.message}", t)
                // The companion must not keep believing the bar is up: with
                // overlayVisible stuck true a rebind would replay a bar that
                // never attaches, and the user loses the Stop affordance
                // silently. (Dart learns via the next gesture failing.)
                overlayVisible = false
                try {
                    wm.removeView(bar)
                } catch (_: Throwable) {
                }
                statusBarView = null
                statusView = null
                recentView = null
                stopButtonView = null
                barParamsField = null
                barLayoutListener = null
                stopRect = null
            }
        }
    }

    /** The agent must never tap the bar: [stopRect] always covers all of it. */
    private fun updateOverlayRect(bar: android.view.View) {
        if (bar.width <= 0 || bar.height <= 0) return
        val r = android.graphics.Rect()
        if (bar.getGlobalVisibleRect(r)) stopRect = r
    }

    fun hideIndicator() {
        suppressed = true
        overlayVisible = false
        removeBarViewOnly()
    }

    /** Remove the bar window without touching session/replay intent. */
    private fun removeBarViewOnly() {
        ui.post {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val bar = statusBarView
            val layoutListener = barLayoutListener
            statusBarView = null
            statusView = null
            recentView = null
            stopButtonView = null
            barParamsField = null
            barLayoutListener = null
            stopRect = null
            if (bar != null) {
                if (layoutListener != null) {
                    try {
                        bar.viewTreeObserver.removeOnGlobalLayoutListener(layoutListener)
                    } catch (_: Throwable) {
                    }
                }
                try {
                    wm.removeView(bar)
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

    // Bridge calls run one thread per call; a plain counter can mint
    // duplicate ids and cachedCapture would return the wrong node list.
    private val captureCounter =
        java.util.concurrent.atomic.AtomicLong(0)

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

    private val whitespaceRun = Regex("\\s+")

    private fun cleanRaw(cs: CharSequence?): String {
        if (cs == null) return ""
        // Collapse whitespace runs exactly like Dart's mergeLabel does: the
        // expected-label verification compares against Dart-normalized text.
        val s = cs.toString().replace(whitespaceRun, " ").trim()
        return if (s.length > 90) s.take(90) else s
    }

    /** Dart truncates merged labels at 80 chars with an ellipsis and
     * collapses whitespace; normalize both sides identically before the
     * containment check, comparing on the common (pre-ellipsis) prefix. */
    private fun normalizeForMatch(s: String): String =
        s.replace(whitespaceRun, " ").trim().removeSuffix("…").trimEnd()
            .lowercase()

    private fun labelsMatch(expected: String, live: String): Boolean {
        val e = normalizeForMatch(expected)
        val l = normalizeForMatch(live)
        if (e.isEmpty() || l.isEmpty()) return true
        return l.contains(e) || e.contains(l)
    }

    /** Text + description + hint when they differ; the live check before acting. */
    private fun mergedLiveLabel(node: AccessibilityNodeInfo): String {
        val parts = LinkedHashSet<String>()
        for (p in listOf(cleanRaw(node.text), cleanRaw(node.contentDescription), cleanRaw(node.hintText))) {
            if (p.isNotEmpty()) parts.add(p)
        }
        return parts.joinToString(" · ")
    }

    fun captureUi(maxNodes: Int, changedFrom: String = ""): Map<String, Any?> {
        showIndicator()
        // MIUI's accessibility tree lags the pixels after a tap: the
        // post-action capture can still describe the previous screen for
        // ~1s (screenshots are already current). With [changedFrom] (the
        // hash taken before the action) wait until the tree actually
        // differs from it. Either way the capture then needs two confirming
        // stable samples ~180 ms apart: a slow emulator can hold one
        // mid-transition frame for longer than a 120 ms poll. Bounded: a
        // screen that genuinely did not change is returned as-is.
        val startedAt = System.currentTimeMillis()
        val changeDeadline = startedAt + 2000
        val deadline = startedAt + 2600
        var lastHash = screenHash()
        var stableSamples = 0
        var sawChange = changedFrom.isEmpty()
        val stableNeeded = 2
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(180)
            val h = screenHash()
            if (h == lastHash) {
                stableSamples++
            } else {
                stableSamples = 0
                lastHash = h
            }
            if (!sawChange && h != changedFrom) sawChange = true
            if (sawChange && stableSamples >= stableNeeded) break
            if (!sawChange && System.currentTimeMillis() >= changeDeadline) break
        }
        val root = rootInActiveWindow ?: return mapOf(
            "ok" to false,
            "reason" to "No active window. The screen may be locked or a secure window is in front.",
        )
        val size = realScreenSize()
        val id = captureCounter.incrementAndGet()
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
                // Our own TYPE_ACCESSIBILITY_OVERLAY bar is not a foreign
                // overlay; listing it made every snapshot report one.
                if (pkg == packageName) continue
                overlays.add("$pkg ${windowTypeName(w.type)}")
            }
        } catch (_: Throwable) {
        }
        return mapOf(
            "ok" to true,
            "id" to id,
            "hash" to lastHash,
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
        if (!controlSession) {
            return mapOf(
                "ok" to false,
                "reason" to "Screen control session not started. Call start_screen_control first.",
            )
        }
        showIndicator()
        val root = rootInActiveWindow ?: return mapOf(
            "ok" to false,
            "reason" to "No active window. The screen may be locked or a secure window is in front.",
        )
        val node = nodeFor(captureId, ref, path, root)
            ?: return mapOf("ok" to false, "reason" to "the target left the live tree")
        val live = mergedLiveLabel(node)
        if (expected.isNotEmpty() && live.isNotEmpty() &&
            !labelsMatch(expected, live)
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
                recordRecent(detail)
                return mapOf("ok" to ok, "detail" to detail)
            }

            "longPress" -> {
                val ok = longClickNode(node)
                val detail = if (ok) "held \"${live.take(60)}\"" else "long press refused"
                recordRecent(detail)
                return mapOf("ok" to ok, "detail" to detail)
            }

            "type" -> {
                recordRecent("Typing")
                return setNodeText(node, text, clear)
            }
            "scroll" -> {
                recordRecent("Scrolling")
                return scrollNode(node, forward)
            }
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
            if (ok) recordRecent(detail)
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

    /**
     * showIndicator posts bar creation to the main thread; the first gesture
     * after a session start or a MIUI rebind can otherwise be injected
     * before stopRect exists and land on the bar (swallowed, or stopping the
     * run if it hits Stop). Give the post a brief window to lay out; if no
     * bar materializes (add failed), proceed — there is nothing to hit.
     */
    private fun awaitBarReady() {
        if (stopRect != null) return
        // Wait for the layout pass that sets stopRect: dispatching a gesture
        // while the overlay window is still being added/laid out can lose the
        // tap on both MIUI and slow emulators.
        val deadline = System.currentTimeMillis() + 800
        while (System.currentTimeMillis() < deadline) {
            if (stopRect != null) return
            if (suppressed || !controlSession) return
            Thread.sleep(10)
        }
    }

    fun tap(x: Float, y: Float): Boolean {
        if (!controlSession) return false
        showIndicator()
        awaitBarReady()
        if (stopRect?.contains(x.toInt(), y.toInt()) == true) return false
        val path = Path().apply { moveTo(x, y) }
        return dispatch(path, 60)
    }

    fun longPress(x: Float, y: Float): Boolean {
        if (!controlSession) return false
        showIndicator()
        awaitBarReady()
        if (stopRect?.contains(x.toInt(), y.toInt()) == true) return false
        val path = Path().apply { moveTo(x, y) }
        return dispatch(path, 650)
    }

    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long): Boolean {
        if (!controlSession) return false
        showIndicator()
        awaitBarReady()
        // A swipe starting on the bar would drag it (or tap-stop on a short
        // stroke); refuse like taps instead of letting the agent move it.
        if (stopRect?.contains(x1.toInt(), y1.toInt()) == true) return false
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        return dispatch(path, durationMs.coerceIn(80, 4000))
    }

    private fun dispatch(path: Path, ms: Long): Boolean {
        // One gesture in flight at a time: after a timeout the previous
        // gesture may still be landing, and injecting another would
        // interrupt/race it. A lost callback cannot wedge the session —
        // the busy flag is stolen after 5s.
        val now = System.currentTimeMillis()
        if (dispatchBusy.get() && now - dispatchStartedAtMs < 5000) return false
        dispatchBusy.set(true)
        dispatchStartedAtMs = now
        val stroke = GestureDescription.StrokeDescription(path, 0, ms)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val latch = CountDownLatch(1)
        var completed = false
        val callback = object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                completed = true
                dispatchBusy.set(false)
                latch.countDown()
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                completed = false
                dispatchBusy.set(false)
                latch.countDown()
            }
        }
        val issued = dispatchGesture(gesture, callback, null)
        if (!issued) {
            dispatchBusy.set(false)
            return false
        }
        // Wait for the gesture to land so the next screen_ui read is not stale.
        latch.await(8, TimeUnit.SECONDS)
        return completed
    }

    fun typeText(text: String, submit: Boolean): Map<String, Any?> {
        if (!controlSession) {
            return mapOf(
                "ok" to false,
                "reason" to "Screen control session not started. Call start_screen_control first.",
            )
        }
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
        if (!controlSession) return false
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
        // Hand-off under a lock: a callback landing after the timeout must
        // recycle its copy instead of leaking it (or assigning a result the
        // caller already gave up on).
        val lock = Any()
        var result: Bitmap? = null
        var timedOut = false
        takeScreenshot(
            Display.DEFAULT_DISPLAY,
            mainExecutor,
            object : TakeScreenshotCallback {
                override fun onSuccess(screenshot: ScreenshotResult) {
                    val buffer = screenshot.hardwareBuffer
                    try {
                        val wrapped =
                            Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                        val copy = wrapped?.copy(Bitmap.Config.ARGB_8888, false)
                        wrapped?.recycle()
                        if (copy != null) {
                            synchronized(lock) {
                                if (timedOut) copy.recycle() else result = copy
                            }
                        }
                    } catch (_: Throwable) {
                    } finally {
                        buffer.close()
                        latch.countDown()
                    }
                }

                override fun onFailure(errorCode: Int) {
                    latch.countDown()
                }
            },
        )
        if (!latch.await(8, TimeUnit.SECONDS)) {
            synchronized(lock) { timedOut = true }
        }
        return synchronized(lock) { result }
    }

    companion object {
        @Volatile
        var instance: A11yService? = null
            private set

        /** Called from the Stop button on the pill, wired by AppContainer. */
        @Volatile
        var onStopRequested: (() -> Unit)? = null

        /** Wired by AppContainer to the host Activity's foreground state. */
        @Volatile
        var isAppInForeground: () -> Boolean = { false }

        /**
         * True while a run owns the screen. MIUI tears the service down and
         * rebinds it every few seconds, so the overlay request must survive a
         * null instance: the flag is replayed in onServiceConnected.
         */
        @Volatile
        private var overlayVisible = false

        /** Session intent survives rebinds (instance is recreated). */
        @Volatile
        private var sessionWanted = false

        /** Recent-actions feed: survives rebinds (instance is recreated). */
        private val recentActions = ArrayDeque<String>()

        /** Dragged bar x (px); -1 = the default 12dp side margin. */
        @Volatile
        private var barX = -1

        /**
         * Bar offset from the screen bottom (px). -1 = auto dock just above
         * the active window's bottom chrome (recomputed per window);
         * >= 0 = a spot the user dragged to, kept for the rest of the
         * session and replayed across rebinds.
         */

        @Volatile
        private var barBottomY = -1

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

        /**
         * Records a screen-control request even with no live instance (MIUI
         * rebind gap) so [restoreIfRunning] replays it on the next bind.
         * Returns whether a live instance took the session now; the caller
         * must not report success when this is false.
         */
        internal fun requestControlSession(): Boolean {
            sessionWanted = true
            overlayVisible = true
            val svc = instance ?: return false
            svc.startControlSession()
            return true
        }

        /** Drops a recorded session request; true when one was pending. */
        internal fun clearControlSessionRequest(): Boolean {
            val had = sessionWanted
            sessionWanted = false
            if (had) overlayVisible = false
            return had
        }

        internal fun bringAppFront(ctx: android.content.Context) {
            // Already visible: launching again would spawn a duplicate activity
            // instance (and disturb ActivityScenario-driven tests).
            if (isAppInForeground()) return
            try {
                val launch = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)
                val intent = (launch ?: android.content.Intent(ctx, MainActivity::class.java)).apply {
                    addFlags(
                        android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                            android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP,
                    )
                }
                ctx.startActivity(intent)
            } catch (_: Throwable) {
            }
        }

        /** Replay the overlay after a rebind, without a new gesture. */
        internal fun restoreIfRunning(service: A11yService) {
            if (sessionWanted && overlayVisible) {
                service.controlSession = true
                service.showIndicator()
            }
        }
    }
}
