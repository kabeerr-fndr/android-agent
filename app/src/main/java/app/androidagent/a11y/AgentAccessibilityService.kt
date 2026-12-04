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

    /** Text snapshot of the active window with numbered elements the model can act on. */
    @Synchronized
    fun readScreen(maxChars: Int = 7000): String {
        nodes.clear()
        val root = rootInActiveWindow ?: return "Screen unavailable (locked, or no window has focus)."
        val sb = StringBuilder("App: ${root.packageName}\n")
        var next = 1
        fun walk(node: AccessibilityNodeInfo, depth: Int) {
            if (sb.length > maxChars) return
            if (!node.isVisibleToUser) return
            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val hint = node.hintText?.toString()?.trim().orEmpty()
            val actionable = node.isClickable || node.isEditable || node.isScrollable || node.isCheckable || node.isLongClickable
            if (actionable || text.isNotEmpty() || desc.isNotEmpty()) {
                val id = next++
                nodes[id] = node
                val role = node.className?.toString()?.substringAfterLast('.') ?: "View"
                val label = listOf(text, desc).filter { it.isNotEmpty() }.distinct().joinToString(" | ").take(120)
                val flags = buildList {
                    if (node.isClickable) add("click")
                    if (node.isEditable) add("edit")
                    if (node.isScrollable) add("scroll")
                    if (node.isCheckable) add(if (node.isChecked) "checked" else "unchecked")
                    if (node.isSelected) add("selected")
                    if (!node.isEnabled) add("disabled")
                }.joinToString(",")
                sb.append("  ".repeat(minOf(depth, 6)))
                    .append("[$id] $role")
                    .append(if (label.isNotEmpty()) " \"$label\"" else "")
                    .append(if (hint.isNotEmpty() && node.isEditable) " hint=\"${hint.take(60)}\"" else "")
                    .append(if (flags.isNotEmpty()) " ($flags)" else "")
                    .append('\n')
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let { walk(it, depth + 1) }
        }
        walk(root, 0)
        if (sb.length > maxChars) sb.append("... (truncated)\n")
        return sb.toString()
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
