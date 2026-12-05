package app.androidagent

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.text.format.DateUtils
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import app.androidagent.store.Store

/** Everything the agent remembers about the user, stored only on this phone. Tap an entry to delete it. */
class MemoryActivity : Activity() {

    override fun onResume() {
        super.onResume()
        render()
    }

    private fun render() {
        val store = Store.get(this)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 2, pad, pad)
            setBackgroundColor(Color.WHITE)
        }
        col.addView(TextView(this).apply {
            text = "Memory"
            textSize = 22f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#1F1F1F"))
        })
        col.addView(TextView(this).apply {
            text = "Stored only on this phone. Tap an entry to delete it."
            textSize = 12f
            setTextColor(Color.GRAY)
        })
        col.addView(Button(this).apply {
            text = "Add a fact"
            isAllCaps = false
            setOnClickListener {
                val field = EditText(this@MemoryActivity)
                AlertDialog.Builder(this@MemoryActivity)
                    .setTitle("Add a fact")
                    .setView(field)
                    .setPositiveButton("Save") { _, _ ->
                        field.text.toString().trim().takeIf { it.isNotEmpty() }?.let { store.addMemory(it, "manual") }
                        render()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
        })
        val items = store.memories()
        if (items.isEmpty()) col.addView(TextView(this).apply { text = "Nothing remembered yet."; setTextColor(Color.GRAY) })
        items.forEach { m ->
            col.addView(TextView(this).apply {
                text = "${m.text}\n${DateUtils.getRelativeTimeSpanString(m.createdAt)} · ${m.source}"
                textSize = 15f
                setTextColor(Color.parseColor("#1F1F1F"))
                setPadding(0, pad / 2, 0, pad / 2)
                setOnClickListener {
                    AlertDialog.Builder(this@MemoryActivity)
                        .setMessage("Delete this memory?")
                        .setPositiveButton("Delete") { _, _ -> store.deleteMemory(m.id); render() }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            })
        }
        col.addView(TextView(this).apply {
            text = "Saved routes"
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#1F1F1F"))
            setPadding(0, pad, 0, 0)
        })
        col.addView(TextView(this).apply {
            text = "Screen flows saved when you said a request worked. The agent replays them instead of tapping step by step. Tap one to delete it."
            textSize = 12f
            setTextColor(Color.GRAY)
        })
        val routes = store.routes()
        if (routes.isEmpty()) col.addView(TextView(this).apply { text = "No saved routes yet."; setTextColor(Color.GRAY) })
        routes.forEach { r ->
            col.addView(TextView(this).apply {
                text = "${r.request}\n${r.app} · worked ${r.ok} of ${r.ok + r.fail} · ${DateUtils.getRelativeTimeSpanString(r.lastUsed)}"
                textSize = 15f
                setTextColor(Color.parseColor("#1F1F1F"))
                setPadding(0, pad / 2, 0, pad / 2)
                setOnClickListener {
                    AlertDialog.Builder(this@MemoryActivity)
                        .setMessage("Delete this route?")
                        .setPositiveButton("Delete") { _, _ -> store.deleteRoute(r.id); render() }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            })
        }
        setContentView(ScrollView(this).apply { addView(col) })
    }
}
