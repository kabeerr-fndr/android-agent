package app.androidagent.a11y

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import app.androidagent.confirm.Confirmations
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Reads the visible screen as compact text and performs taps, typing, scrolling and global actions.
 * Works only on what is currently on screen, and only while the phone is unlocked.
 */
class AgentAccessibilityService : AccessibilityService() {

    @Volatile var lastEventAt: Long = 0
        private set
    @Volatile var foregroundPackage: String? = null
        private set

    private val nodes = mutableMapOf<Int, AccessibilityNodeInfo>()

    /** Status pill and confirmation cards drawn over other apps. Main thread only. */
    var overlay: AgentOverlay? = null
        private set

    override fun onServiceConnected() {
        instance = this
        overlay = AgentOverlay(this).also { Confirmations.overlay = it }
    }

    private fun release() {
        if (instance === this) instance = null
        overlay?.let { if (Confirmations.overlay === it) Confirmations.overlay = null; it.destroy() }
        overlay = null
    }

    override fun onDestroy() {
        release()
        super.onDestroy()
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        release()
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        lastEventAt = System.currentTimeMillis()
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            event.packageName?.toString()?.let { foregroundPackage = it }
        }
    }

    override fun onInterrupt() = Unit

    /**
     * Text snapshot of the active window. Only elements you can act on get an [id]; their label includes the
     * text inside them, so a list row shows up once with its contents. Plain text outside any actionable
     * element is listed without an id.
     */
    @Synchronized
    fun readScreen(maxChars: Int = 7000, displayId: Int = Display.DEFAULT_DISPLAY): String {
        nodes.clear()
        val root = rootOnDisplay(displayId) ?: return "Screen unavailable (locked, or no window has focus)."
        val sb = StringBuilder("App: ${root.packageName}\n")
        var next = 1

        fun ownText(n: AccessibilityNodeInfo): String {
            val text = n.text?.toString()?.trim().orEmpty()
            val desc = n.contentDescription?.toString()?.trim().orEmpty()
            return listOf(text, desc).filter { it.isNotEmpty() }.distinct().joinToString(" | ")
        }

        fun innerText(n: AccessibilityNodeInfo, out: MutableList<String>, depth: Int = 0) {
            if (out.size >= 4 || depth > 6) return
            for (i in 0 until n.childCount) {
                val c = n.getChild(i) ?: continue
                if (!c.isVisibleToUser) continue
                ownText(c).takeIf { it.isNotEmpty() }?.let { out += it }
                if (!c.isClickable) innerText(c, out, depth + 1)
            }
        }

        fun walk(node: AccessibilityNodeInfo, depth: Int, insideActionable: Boolean) {
            if (sb.length > maxChars || !node.isVisibleToUser) return
            val actionable = node.isClickable || node.isEditable || node.isScrollable || node.isCheckable
            val own = ownText(node)
            val indent = "  ".repeat(minOf(depth, 6))
            if (actionable) {
                val id = next++
                nodes[id] = node
                val role = node.className?.toString()?.substringAfterLast('.') ?: "View"
                val viewId = node.viewIdResourceName?.substringAfter(":id/")?.takeIf { it.isNotBlank() }
                val label = own.ifEmpty {
                    if (node.isScrollable) "" else mutableListOf<String>().also { innerText(node, it) }.joinToString(" · ")
                }.take(140)
                val hint = node.hintText?.toString()?.trim().orEmpty()
                val flags = buildList {
                    if (node.isClickable) add("click")
                    if (node.isEditable) add("edit")
                    if (node.isScrollable) add("scroll")
                    if (node.isCheckable) add(if (node.isChecked) "checked" else "unchecked")
                    if (node.isSelected) add("selected")
                    if (!node.isEnabled) add("disabled")
                }.joinToString(",")
                sb.append(indent).append("[$id] $role")
                    .append(if (viewId != null) " #$viewId" else "")
                    .append(if (label.isNotEmpty()) " \"$label\"" else "")
                    .append(if (hint.isNotEmpty() && node.isEditable) " hint=\"${hint.take(60)}\"" else "")
                    .append(" ($flags)\n")
            } else if (own.isNotEmpty() && !insideActionable) {
                sb.append(indent).append("- \"${own.take(160)}\"\n")
            }
            val childInside = insideActionable || (actionable && !node.isScrollable)
            for (i in 0 until node.childCount) node.getChild(i)?.let { walk(it, depth + 1, childInside) }
        }
        walk(root, 0, false)
        if (sb.length > maxChars) sb.append("... (truncated)\n")
        return sb.toString()
    }

    /** Finds a visible clickable element by resource id suffix or content description, without re-reading the screen. */
    fun findClickable(viewIds: List<String>, descriptions: List<String>, displayId: Int = Display.DEFAULT_DISPLAY): AccessibilityNodeInfo? {
        val root = rootOnDisplay(displayId) ?: return null
        fun search(n: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            if (n.isVisibleToUser && n.isEnabled) {
                val vid = n.viewIdResourceName?.substringAfter(":id/")
                val desc = n.contentDescription?.toString()
                if ((vid != null && vid in viewIds) || (desc != null && descriptions.any { desc.equals(it, ignoreCase = true) })) {
                    var cur: AccessibilityNodeInfo? = n
                    while (cur != null && !cur.isClickable) cur = cur.parent
                    if (cur != null) return cur
                }
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { c -> search(c)?.let { return it } }
            return null
        }
        return search(root)
    }

    /**
     * The app window on a display. The main display uses the focused window; other displays (like a hidden
     * virtual one) use their topmost app window, since they never have input focus.
     */
    fun rootOnDisplay(displayId: Int): AccessibilityNodeInfo? {
        if (displayId == Display.DEFAULT_DISPLAY) return rootInActiveWindow
        val windows = try { windowsOnAllDisplays.get(displayId) } catch (_: Exception) { null } ?: return null
        val apps = windows.filter { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION }
        return (apps.firstOrNull { it.isActive } ?: apps.firstOrNull())?.root
    }

    /** Display ids the accessibility service can currently see windows on. */
    fun visibleDisplays(): List<Int> = try {
        val all = windowsOnAllDisplays
        (0 until all.size()).map { all.keyAt(it) }
    } catch (_: Exception) {
        emptyList()
    }

    /** Swipe on a specific display (API 30+), to check gestures reach a hidden display. */
    fun swipeOnDisplay(displayId: Int, x1: Float, y1: Float, x2: Float, y2: Float): Boolean {
        val stroke = GestureDescription.StrokeDescription(Path().apply { moveTo(x1, y1); lineTo(x2, y2) }, 0, 350)
        val latch = CountDownLatch(1)
        var ok = false
        val started = dispatchGesture(GestureDescription.Builder().addStroke(stroke).setDisplayId(displayId).build(),
            object : GestureResultCallback() {
                override fun onCompleted(g: GestureDescription?) { ok = true; latch.countDown() }
                override fun onCancelled(g: GestureDescription?) { latch.countDown() }
            }, null)
        if (!started) return false
        latch.await(2, TimeUnit.SECONDS)
        return ok
    }

    @Synchronized
    fun node(id: Int): AccessibilityNodeInfo? = nodes[id]?.takeIf { it.refresh() }

    /** What an element says: its own text and description, or the text inside it. Used to spot risky taps. */
    fun labelOf(id: Int): String? = node(id)?.let { labelOf(it) }

    fun labelOf(n: AccessibilityNodeInfo): String {
        val own = listOfNotNull(n.text?.toString(), n.contentDescription?.toString()).map { it.trim() }.filter { it.isNotEmpty() }
        if (own.isNotEmpty()) return own.distinct().joinToString(" | ")
        val inner = mutableListOf<String>()
        fun collect(c: AccessibilityNodeInfo, depth: Int) {
            if (inner.size >= 3 || depth > 4) return
            for (i in 0 until c.childCount) {
                val ch = c.getChild(i) ?: continue
                listOfNotNull(ch.text?.toString(), ch.contentDescription?.toString()).map { it.trim() }
                    .filter { it.isNotEmpty() }.forEach { inner += it }
                collect(ch, depth + 1)
                recycle(ch)
            }
        }
        collect(n, 0)
        return inner.distinct().joinToString(" · ").ifEmpty { n.viewIdResourceName?.substringAfter(":id/").orEmpty() }
    }

    fun foregroundAppLabel(): String? = foregroundPackage?.let { pkg ->
        try {
            packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString()
        } catch (_: Exception) {
            null
        }
    }

    /** A stable description of an element, to find it again on a later visit to the same screen. */
    fun selectorOf(id: Int): org.json.JSONObject? {
        val n = node(id) ?: return null
        return org.json.JSONObject()
            .put("vid", n.viewIdResourceName?.substringAfter(":id/").orEmpty())
            .put("label", labelOf(n).take(120))
            .put("hint", n.hintText?.toString()?.take(60).orEmpty())
            .put("cls", n.className?.toString()?.substringAfterLast('.').orEmpty())
    }

    /**
     * Finds the actionable element that best matches a selector from [selectorOf]. The label must match when the
     * selector has one; the view id must match when it has no label.
     */
    fun findBySelector(sel: org.json.JSONObject, editable: Boolean): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        val vid = sel.optString("vid")
        val label = sel.optString("label").lowercase()
        val hint = sel.optString("hint").lowercase()
        val cls = sel.optString("cls")
        var best: AccessibilityNodeInfo? = null
        var bestScore = 0
        val seen = mutableListOf<AccessibilityNodeInfo>()
        fun visit(n: AccessibilityNodeInfo, depth: Int) {
            seen += n
            if (depth > 40 || !n.isVisibleToUser) return
            val ok = if (editable) n.isEditable else (n.isClickable || n.isCheckable)
            if (ok && n.isEnabled) {
                val nVid = n.viewIdResourceName?.substringAfter(":id/").orEmpty()
                val nLabel = labelOf(n).lowercase()
                var score = 0
                val vidMatch = vid.isNotEmpty() && nVid == vid
                val labelMatch = when {
                    label.isEmpty() -> null
                    nLabel == label -> 4
                    nLabel.contains(label) || (nLabel.isNotEmpty() && label.contains(nLabel)) -> 2
                    else -> 0
                }
                if (vidMatch) score += 3
                if (labelMatch != null) score += labelMatch
                if (editable && hint.isNotEmpty() && n.hintText?.toString()?.lowercase() == hint) score += 2
                if (cls.isNotEmpty() && n.className?.toString()?.endsWith(cls) == true) score += 1
                val valid = when {
                    editable -> vidMatch || score >= 2 || label.isEmpty() && vid.isEmpty()
                    labelMatch != null -> labelMatch > 0
                    else -> vidMatch
                }
                if (valid && score > bestScore) { best = n; bestScore = score }
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { visit(it, depth + 1) }
        }
        visit(root, 0)
        seen.forEach { if (it !== best) recycle(it) }
        return best
    }

    /** Android 12 pools node objects and runs out if they aren't returned; Android 13+ ignores this. */
    private fun recycle(n: AccessibilityNodeInfo) {
        @Suppress("DEPRECATION")
        if (android.os.Build.VERSION.SDK_INT < 33) n.recycle()
    }

    fun tap(id: Int): Boolean = node(id)?.let { tapNode(it) } ?: false

    fun tapNode(n: AccessibilityNodeInfo): Boolean {
        var cur: AccessibilityNodeInfo? = n
        while (cur != null) {
            if (cur.isClickable && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            cur = cur.parent
        }
        val r = Rect().also { n.getBoundsInScreen(it) }
        return gestureTap(r.exactCenterX(), r.exactCenterY())
    }

    fun typeText(id: Int, text: String): Boolean = node(id)?.let { setText(it, text) } ?: false

    fun setText(n: AccessibilityNodeInfo, text: String): Boolean {
        if (!n.isFocused) n.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        return n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    fun scroll(id: Int?, forward: Boolean): Boolean {
        val action = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        val target = id?.let { node(it) } ?: findScrollable(rootInActiveWindow)
        if (target != null && target.performAction(action)) return true
        val dm = resources.displayMetrics
        val x = dm.widthPixels / 2f
        val (from, to) = if (forward) dm.heightPixels * 0.75f to dm.heightPixels * 0.3f
        else dm.heightPixels * 0.3f to dm.heightPixels * 0.75f
        return gestureSwipe(x, from, x, to)
    }

    private fun findScrollable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isScrollable && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) findScrollable(node.getChild(i))?.let { return it }
        return null
    }

    fun global(name: String): Boolean {
        val action = when (name) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS
            else -> return false
        }
        return performGlobalAction(action)
    }

    private fun gestureTap(x: Float, y: Float): Boolean =
        dispatch(GestureDescription.StrokeDescription(Path().apply { moveTo(x, y) }, 0, 60))

    private fun gestureSwipe(x1: Float, y1: Float, x2: Float, y2: Float): Boolean =
        dispatch(GestureDescription.StrokeDescription(Path().apply { moveTo(x1, y1); lineTo(x2, y2) }, 0, 350))

    private fun dispatch(stroke: GestureDescription.StrokeDescription): Boolean {
        val latch = CountDownLatch(1)
        var ok = false
        val started = dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(),
            object : GestureResultCallback() {
                override fun onCompleted(g: GestureDescription?) { ok = true; latch.countDown() }
                override fun onCancelled(g: GestureDescription?) { latch.countDown() }
            }, null)
        if (!started) return false
        latch.await(2, TimeUnit.SECONDS)
        return ok
    }

    /** Waits until the screen has been quiet for a moment, up to [timeoutMs]. */
    fun awaitSettle(timeoutMs: Long = 2500) {
        val end = System.currentTimeMillis() + timeoutMs
        Thread.sleep(250)
        while (System.currentTimeMillis() < end) {
            if (System.currentTimeMillis() - lastEventAt > 400) return
            Thread.sleep(100)
        }
    }

    companion object {
        @Volatile var instance: AgentAccessibilityService? = null
            private set
    }
}
