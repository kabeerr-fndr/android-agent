package app.androidagent.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.text.format.DateUtils
import android.widget.RemoteViews
import app.androidagent.MainActivity
import app.androidagent.R
import app.androidagent.runtime.AgentRuntime
import app.androidagent.runtime.AgentService

/**
 * Home-screen widget: the latest catch-up briefing, live progress while the agent works, and buttons to
 * catch up (runs in the background, no app opens) or ask by voice.
 */
class AgentWidget : AppWidgetProvider() {

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) = update(context)

    companion object {
        fun update(context: Context) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(ComponentName(context, AgentWidget::class.java))
            if (ids.isEmpty()) return
            val views = RemoteViews(context.packageName, R.layout.widget_agent)
            val prefs = context.getSharedPreferences(AgentRuntime.PREFS, Context.MODE_PRIVATE)
            val runtime = AgentRuntime.get(context)

            if (runtime.busy) {
                views.setTextViewText(R.id.widget_status, "Working: ${runtime.status}")
                views.setTextViewText(R.id.widget_body, runtime.currentRequest() ?: "")
            } else {
                val at = prefs.getLong("briefing_at", 0)
                val briefing = prefs.getString("briefing", null)
                if (briefing != null) {
                    views.setTextViewText(R.id.widget_status,
                        "Catch-up · " + DateUtils.getRelativeTimeSpanString(at, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS))
                    views.setTextViewText(R.id.widget_body, briefing)
                } else {
                    views.setTextViewText(R.id.widget_status, "Android Agent")
                    views.setTextViewText(R.id.widget_body, "Tap Catch up to see what needs your attention.")
                }
            }

            val catchUp = PendingIntent.getForegroundService(context, 20,
                Intent(context, AgentService::class.java).setAction(AgentService.ACTION_CATCH_UP), PendingIntent.FLAG_IMMUTABLE)
            val ask = PendingIntent.getActivity(context, 21,
                Intent(context, MainActivity::class.java).putExtra(MainActivity.EXTRA_LISTEN, true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT), PendingIntent.FLAG_IMMUTABLE)
            val open = PendingIntent.getActivity(context, 22,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
                PendingIntent.FLAG_IMMUTABLE)
            views.setOnClickPendingIntent(R.id.widget_catch_up, catchUp)
            views.setOnClickPendingIntent(R.id.widget_ask, ask)
            views.setOnClickPendingIntent(R.id.widget_body, open)
            manager.updateAppWidget(ids, views)
        }
    }
}
