package app.androidagent.tools

import android.Manifest
import android.app.Activity
import android.app.KeyguardManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.PowerManager
import android.provider.CalendarContract
import android.telephony.SmsManager
import app.androidagent.confirm.ConfirmRequest
import app.androidagent.notify.NotificationReader
import app.androidagent.runtime.AgentRuntime
import app.androidagent.runtime.Notifier
import app.androidagent.store.ActionStatus
import app.androidagent.store.Store
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Tools that never touch the screen, so they work with the app closed and the phone locked:
 * the catch-up briefing and direct SMS.
 */
class BackgroundTools(private val context: Context, private val store: Store) {

    val all: List<Tool> = listOf(
        Tool("catch_up",
            "Gather what's new for an 'anything urgent?' or 'catch me up' request: recent messages and notifications grouped by " +
                "conversation (with reply keys), and the next 24 hours of calendar events. Works in the background. " +
                "Also check Gmail for unread important mail if a Gmail connector is connected.",
            JSONObject().put("type", "object")
                .put("properties", JSONObject().put("hours", JSONObject().put("type", "integer")
                    .put("description", "How far back to look for messages. Default 12")))
                .put("required", JSONArray()).put("additionalProperties", false),
        ) { a -> catchUp(a.optInt("hours", 12)) },

        Tool("send_sms",
            "Send a text message (SMS) directly, in the background, without opening the messaging app. " +
                "Use find_contact first if you only have a name.",
            JSONObject().put("type", "object")
                .put("properties", JSONObject()
                    .put("number", JSONObject().put("type", "string").put("description", "Phone number"))
                    .put("text", JSONObject().put("type", "string").put("description", "Message text"))
                    .put("name", JSONObject().put("type", "string").put("description", "Recipient's name, if known")))
                .put("required", JSONArray(listOf("number", "text"))).put("additionalProperties", false),
            confirm = { a ->
                val who = a.optString("name").takeIf { it.isNotBlank() } ?: a.getString("number")
                ConfirmRequest("Text $who?", "“${a.getString("text")}”\n\nSMS to ${a.getString("number")}", "Send")
            },
        ) { a -> sendSms(a.getString("number"), a.getString("text")) },
    )

    private fun fmt(ms: Long, allDay: Boolean = false): String {
        val zone = if (allDay) ZoneId.of("UTC") else ZoneId.systemDefault()
        val dt = Instant.ofEpochMilli(ms).atZone(zone)
        return if (allDay) dt.toLocalDate().toString() + " (all day)" else dt.toLocalDateTime().toString().take(16).replace('T', ' ')
    }

    private fun catchUp(hours: Int): ToolResult {
        val sb = StringBuilder()
        val since = System.currentTimeMillis() - hours.coerceIn(1, 72) * 3_600_000L
        if (NotificationReader.instance == null) {
            sb.append("Messages: notification access is off, so messages can't be read. Suggest turning it on.\n")
        } else {
            val rows = store.notifications(null, null, since, limit = 200)
            val active = NotificationReader.instance?.activeKeys().orEmpty()
            // One entry per conversation: newest first, with up to three recent lines.
            val groups = rows.groupBy { it.pkg + "|" + it.title }.values.sortedByDescending { g -> g.maxOf { it.postedAt } }
            sb.append("Messages and notifications from the last $hours hours (${groups.size} conversations):\n")
            groups.take(25).forEach { g ->
                val newest = g.maxByOrNull { it.postedAt }!!
                val lines = g.sortedByDescending { it.postedAt }.take(3).reversed().joinToString(" / ") { it.text.take(160) }
                val replyable = newest.canReply && newest.key in active
                sb.append("- ${fmt(newest.postedAt)} · ${newest.app} · ${newest.title}: $lines")
                    .append(if (g.size > 3) " (+${g.size - 3} more)" else "")
                    .append(if (replyable) " [reply key=${newest.key}]" else "")
                    .append('\n')
            }
        }
        if (context.checkSelfPermission(Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED) {
            val now = System.currentTimeMillis()
            val uri = CalendarContract.Instances.CONTENT_URI.buildUpon()
                .appendPath(now.toString()).appendPath((now + 24 * 3_600_000L).toString()).build()
            val events = mutableListOf<String>()
            context.contentResolver.query(uri, arrayOf(CalendarContract.Instances.TITLE, CalendarContract.Instances.BEGIN,
                CalendarContract.Instances.ALL_DAY, CalendarContract.Instances.EVENT_LOCATION), null, null,
                "${CalendarContract.Instances.BEGIN} ASC")?.use { c ->
                while (c.moveToNext() && events.size < 15) {
                    val loc = c.getString(3).orEmpty()
                    events += "- ${fmt(c.getLong(1), c.getInt(2) == 1)}: ${c.getString(0).orEmpty()}" + if (loc.isNotBlank()) " at $loc" else ""
                }
            }
            sb.append("\nCalendar, next 24 hours:\n").append(if (events.isEmpty()) "- nothing\n" else events.joinToString("\n") + "\n")
        }
        return ToolResult(ActionStatus.VERIFIED, sb.toString().trim())
    }

    private fun sendSms(number: String, text: String): ToolResult {
        if (context.checkSelfPermission(Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) {
            return ToolResult(ActionStatus.FAILED, "SMS permission isn't granted. Use compose_sms instead, or ask the user to allow it.")
        }
        val sms = context.getSystemService(SmsManager::class.java)
            ?: return ToolResult(ActionStatus.FAILED, "This phone can't send SMS.")
        val parts = sms.divideMessage(text)
        val action = "app.androidagent.SMS_SENT.${seq.incrementAndGet()}"
        val latch = CountDownLatch(parts.size)
        val failures = AtomicInteger(0)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                if (resultCode != Activity.RESULT_OK) failures.incrementAndGet()
                latch.countDown()
            }
        }
        context.registerReceiver(receiver, IntentFilter(action), Context.RECEIVER_NOT_EXPORTED)
        try {
            val sent = ArrayList((0 until parts.size).map { i ->
                PendingIntent.getBroadcast(context, i, Intent(action).setPackage(context.packageName), PendingIntent.FLAG_IMMUTABLE)
            })
            sms.sendMultipartTextMessage(number, null, parts, sent, null)
            if (!latch.await(20, TimeUnit.SECONDS)) {
                return ToolResult(ActionStatus.DISPATCHED, "SMS handed to the phone; no delivery report yet.")
            }
            return if (failures.get() == 0) ToolResult(ActionStatus.VERIFIED, "SMS sent to $number.")
            else ToolResult(ActionStatus.FAILED, "The phone couldn't send the SMS (no signal or SMS blocked).")
        } catch (e: Exception) {
            return ToolResult(ActionStatus.FAILED, "SMS failed: ${e.message}")
        } finally {
            runCatching { context.unregisterReceiver(receiver) }
        }
    }

    companion object {
        private val seq = AtomicInteger(0)

        /**
         * Screen steps can't run behind the lock screen. Waits (up to [timeoutMs]) for the user to unlock,
         * showing a notification. Returns true when the screen is usable.
         */
        fun awaitScreen(context: Context, timeoutMs: Long = 5 * 60_000L): Boolean {
            val pm = context.getSystemService(PowerManager::class.java)
            val km = context.getSystemService(KeyguardManager::class.java)
            fun ready() = pm.isInteractive && !km.isKeyguardLocked
            if (ready()) return true
            Notifier.unlock(context, AgentRuntime.get(context).currentRequest())
            // Without notifications the user doesn't know we're waiting, so don't wait long.
            val end = System.currentTimeMillis() + if (Notifier.canNotify(context, ask = true)) timeoutMs else 60_000L
            while (System.currentTimeMillis() < end) {
                if (AgentRuntime.get(context).agent.cancelled) break
                if (ready()) {
                    Notifier.cancelUnlock(context)
                    Thread.sleep(600) // let the home screen settle after unlock
                    return true
                }
                Thread.sleep(500)
            }
            Notifier.cancelUnlock(context)
            return false
        }

        const val LOCKED = "The phone stayed locked, so the screen step couldn't run. Tell the user it'll need the phone unlocked."
    }
}
