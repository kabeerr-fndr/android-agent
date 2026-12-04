package app.androidagent.a11y

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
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

    override fun onServiceConnected() {
        instance = this
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        if (instance === this) instance = null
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
    fun readScreen(maxChars: Int = 7000): String {
        nodes.clear()
        val root = rootInActiveWindow ?: return "Screen unavailable (locked, or no window has focus)."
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
    fun findClickable(viewIds: List<String>, descriptions: List<String>): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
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

    @Synchronized
    fun node(id: Int): AccessibilityNodeInfo? = nodes[id]?.takeIf { it.refresh() }

    fun tap(id: Int): Boolean {
        val n = node(id) ?: return false
        var cur: AccessibilityNodeInfo? = n
        while (cur != null) {
            if (cur.isClickable && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            cur = cur.parent
        }
        val r = Rect().also { n.getBoundsInScreen(it) }
        return gestureTap(r.exactCenterX(), r.exactCenterY())
    }

    fun typeText(id: Int, text: String): Boolean {
        val n = node(id) ?: return false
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
