package app.androidagent

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.text.format.DateUtils
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import app.androidagent.store.Store

/** Shows how reliable each action actually is, from the on-device action log and user ratings. */
class StatsActivity : Activity() {

    override fun onResume() {
        super.onResume()
        val store = Store.get(this)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 2, pad, pad)
            setBackgroundColor(Color.WHITE)
        }
        fun line(text: String, size: Float = 14f, bold: Boolean = false, color: String = "#1F1F1F") {
            col.addView(TextView(this).apply {
                this.text = text
                textSize = size
                setTextColor(Color.parseColor(color))
                if (bold) setTypeface(typeface, Typeface.BOLD)
                setPadding(0, pad / 4, 0, pad / 4)
            })
        }

        line("Action reliability", 22f, bold = true)
        val tasks = store.taskStats()
        line("Requests: ${tasks.total}. Rated by you: ${tasks.rated}, of which worked: ${tasks.worked}" +
            (if (tasks.rated > 0) " (${tasks.worked * 100 / tasks.rated}%)." else "."))
        line("Verified: a check after the action confirmed it. Dispatched: Android accepted it, effect not confirmed. " +
            "Failed: it couldn't be done.", 12f, color = "#777777")

        val stats = store.toolStats()
        if (stats.isEmpty()) line("No actions yet.", color = "#777777")
        stats.forEach { s ->
            val pct = { n: Int -> if (s.total == 0) 0 else n * 100 / s.total }
            line(s.tool, 16f, bold = true)
            line("${s.total} runs · ${pct(s.verified)}% verified · ${pct(s.dispatched)}% dispatched · " +
                "${pct(s.failed)}% failed · avg ${s.avgMs} ms")
        }

        line("Recent actions", 18f, bold = true)
        store.recentActions().forEach { a ->
            val ago = DateUtils.getRelativeTimeSpanString(a.createdAt)
            line("$ago · ${a.tool} · ${a.status.lowercase()}\n${a.detail.take(140)}", 12f,
                color = if (a.status == "FAILED") "#B3261E" else "#444444")
        }
        setContentView(ScrollView(this).apply { addView(col) })
    }
}
