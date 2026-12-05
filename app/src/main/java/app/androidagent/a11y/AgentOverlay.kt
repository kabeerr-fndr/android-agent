package app.androidagent.a11y

import android.accessibilityservice.AccessibilityService
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import app.androidagent.confirm.ConfirmHost
import app.androidagent.confirm.ConfirmRequest

/**
 * Windows the agent draws over other apps through its accessibility service (no extra permission needed):
 * a small status pill with a Stop button while it works, and confirmation cards for risky actions.
 * All methods must run on the main thread.
 */
class AgentOverlay(private val service: AccessibilityService) : ConfirmHost {

    private val wm = service.getSystemService(WindowManager::class.java)
    private var statusView: View? = null
    private var statusText: TextView? = null
    private var cardView: View? = null

    private fun dp(v: Int) = (v * service.resources.displayMetrics.density).toInt()

    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }

    private fun params(width: Int, height: Int, gravity: Int, touchable: Boolean = true) = WindowManager.LayoutParams(
        width, height,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            (if (touchable) 0 else WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE),
        PixelFormat.TRANSLUCENT,
    ).apply { this.gravity = gravity }

    /** Shows or updates the working pill at the top of the screen, over the status bar where apps rarely have controls. */
    fun showStatus(text: String, onStop: () -> Unit) {
        statusText?.let { it.text = text; return }
        val row = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(Color.parseColor("#E61F1F1F"), 18)
            setPadding(dp(14), dp(4), dp(4), dp(4))
        }
        val label = TextView(service).apply {
            this.text = text
            textSize = 13f
            setTextColor(Color.WHITE)
            maxLines = 1
            maxWidth = dp(220)
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        row.addView(label)
        row.addView(Button(service).apply {
            this.text = "Stop"
            isAllCaps = false
            textSize = 13f
            minHeight = 0
            minimumHeight = 0
            setPadding(dp(12), dp(2), dp(12), dp(2))
            setTextColor(Color.parseColor("#1F1F1F"))
            background = rounded(Color.WHITE, 14)
            setOnClickListener { onStop() }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30)).apply { marginStart = dp(10) })
        try {
            wm.addView(row, params(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { y = dp(2) })
            statusView = row
            statusText = label
        } catch (_: Exception) {
            // The overlay is a convenience; the run continues without it.
        }
    }

    fun hideStatus() {
        statusView?.let { runCatching { wm.removeView(it) } }
        statusView = null
        statusText = null
    }

    override fun show(request: ConfirmRequest, answer: (Boolean) -> Unit, dismiss: ConfirmHost.Handle) {
        hideCard()
        var answered = false
        fun reply(ok: Boolean) {
            if (answered) return
            answered = true
            hideCard()
            answer(ok)
        }
        val dim = FrameLayout(service).apply { setBackgroundColor(Color.parseColor("#66000000")) }
        val card = LinearLayout(service).apply {
            orientation = LinearLayout.VERTICAL
            background = rounded(Color.WHITE, 24)
            setPadding(dp(20), dp(20), dp(20), dp(16))
            isClickable = true
        }
        card.addView(TextView(service).apply {
            text = request.title
            textSize = 19f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#1F1F1F"))
        })
        card.addView(TextView(service).apply {
            text = request.details
            textSize = 15f
            maxLines = 14
            ellipsize = android.text.TextUtils.TruncateAt.END
            setTextColor(Color.parseColor("#3C3C3C"))
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        card.addView(TextView(service).apply {
            text = "Tap, or say yes or no."
            textSize = 12f
            setTextColor(Color.GRAY)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) })
        val buttons = LinearLayout(service).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        fun button(label: String, primary: Boolean, onClick: () -> Unit) = Button(service).apply {
            text = label
            isAllCaps = false
            textSize = 16f
            setTextColor(if (primary) Color.WHITE else Color.parseColor("#1F1F1F"))
            background = rounded(if (primary) Color.parseColor("#1F1F1F") else Color.parseColor("#ECECEC"), 22)
            setPadding(dp(22), dp(8), dp(22), dp(8))
            setOnClickListener { onClick() }
        }
        buttons.addView(button("Cancel", false) { reply(false) })
        buttons.addView(button(request.action, true) { reply(true) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(10) })
        card.addView(buttons, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dp(14) })
        dim.addView(card, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM).apply { setMargins(dp(12), 0, dp(12), dp(28)) })
        try {
            wm.addView(dim, params(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.TOP))
            cardView = dim
            dismiss.onDismiss = { answered = true; hideCard() }
        } catch (_: Exception) {
            reply(false)
        }
    }

    private fun hideCard() {
        cardView?.let { runCatching { wm.removeView(it) } }
        cardView = null
    }

    fun destroy() {
        hideStatus()
        hideCard()
    }
}
