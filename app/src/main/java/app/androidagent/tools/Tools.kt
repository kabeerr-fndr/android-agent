package app.androidagent.tools

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.provider.Settings
import android.view.KeyEvent
import app.androidagent.a11y.AgentAccessibilityService
import app.androidagent.confirm.ConfirmRequest
import app.androidagent.notify.NotificationReader
import app.androidagent.store.ActionStatus
import app.androidagent.store.Store
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeParseException

/** Outcome of one tool call: what the model sees, and how the reliability log records it. */
data class ToolResult(val status: ActionStatus, val output: String)

class Tool(
    val name: String,
    val description: String,
    val parameters: JSONObject,
    /** For risky actions: what to ask the user before [run]. Null (or a null result) means no confirmation. */
    val confirm: ((JSONObject) -> ConfirmRequest?)? = null,
    val run: (JSONObject) -> ToolResult,
) {
    fun schema(): JSONObject = JSONObject()
        .put("type", "function")
        .put("name", name)
        .put("description", description)
        .put("parameters", parameters)
}

/** Builds a JSON-schema object: params("name" to str("desc"), ...). Every listed param is required. */
private fun params(vararg props: Pair<String, JSONObject>, optional: Set<String> = emptySet()): JSONObject {
    val p = JSONObject()
    props.forEach { (k, v) -> p.put(k, v) }
    return JSONObject().put("type", "object").put("properties", p)
        .put("required", JSONArray(props.map { it.first }.filter { it !in optional }))
        .put("additionalProperties", false)
}

private fun str(desc: String) = JSONObject().put("type", "string").put("description", desc)
private fun int(desc: String) = JSONObject().put("type", "integer").put("description", desc)
private fun bool(desc: String) = JSONObject().put("type", "boolean").put("description", desc)
private fun enumOf(desc: String, vararg values: String) =
    JSONObject().put("type", "string").put("description", desc).put("enum", JSONArray(values.toList()))

class PhoneTools(private val context: Context, private val store: Store) {

    private val a11y: AgentAccessibilityService? get() = AgentAccessibilityService.instance

    val all: List<Tool> = listOf(
        Tool("open_app", "Open an installed app by its name, e.g. 'WhatsApp', 'Spotify', 'Camera'.",
            params("name" to str("App name as shown on the home screen"))) { a -> openApp(a.getString("name")) },

        Tool("set_alarm", "Set an alarm in the clock app.",
            params("hour" to int("0-23"), "minute" to int("0-59"), "label" to str("Optional label"),
                optional = setOf("label"))) { a ->
            startIntent(Intent(AlarmClock.ACTION_SET_ALARM)
                .putExtra(AlarmClock.EXTRA_HOUR, a.getInt("hour"))
                .putExtra(AlarmClock.EXTRA_MINUTES, a.getInt("minute"))
                .putExtra(AlarmClock.EXTRA_MESSAGE, a.optString("label", ""))
                .putExtra(AlarmClock.EXTRA_SKIP_UI, true), "Alarm set for %02d:%02d.".format(a.getInt("hour"), a.getInt("minute")))
        },

        Tool("set_timer", "Start a countdown timer.",
            params("seconds" to int("Duration in seconds"), "label" to str("Optional label"), optional = setOf("label"))) { a ->
            startIntent(Intent(AlarmClock.ACTION_SET_TIMER)
                .putExtra(AlarmClock.EXTRA_LENGTH, a.getInt("seconds"))
                .putExtra(AlarmClock.EXTRA_MESSAGE, a.optString("label", ""))
                .putExtra(AlarmClock.EXTRA_SKIP_UI, true), "Timer started for ${a.getInt("seconds")} seconds.")
        },

        Tool("find_contact", "Look up phone numbers and emails for a contact by name.",
            params("name" to str("Contact name or part of it"))) { a -> findContact(a.getString("name")) },

        Tool("call", "Place a phone call. Use find_contact first if you only have a name.",
            params("number" to str("Phone number"), "name" to str("Who is being called, if known"), optional = setOf("name")),
            confirm = { a ->
                val who = a.optString("name").takeIf { it.isNotBlank() }
                ConfirmRequest("Call ${who ?: a.getString("number")}?", listOfNotNull(who, a.getString("number")).joinToString("\n"), "Call")
            }) { a -> call(a.getString("number")) },

        Tool("compose_sms", "Open the messaging app with a text message filled in. The user, or a tap on the send button, sends it.",
            params("number" to str("Phone number"), "body" to str("Message text"))) { a ->
            startIntent(Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:" + Uri.encode(a.getString("number"))))
                .putExtra("sms_body", a.getString("body")), "Message composer opened.", expectUi = true)
        },

        Tool("whatsapp_message",
            "Send a WhatsApp message to a phone number. Opens the chat with the text filled in, and taps Send when send is true. " +
                "Use find_contact first to get the number. Much more reliable than navigating WhatsApp by screen.",
            params("number" to str("Phone number, with country code if known"), "text" to str("Message text"),
                "send" to bool("true to send it, false to only fill it in"),
                "name" to str("Recipient's name, if known"), optional = setOf("name")),
            confirm = { a ->
                if (!a.getBoolean("send")) null else {
                    val who = a.optString("name").takeIf { it.isNotBlank() } ?: a.getString("number")
                    ConfirmRequest("Send a WhatsApp message to $who?", "\u201C${a.getString("text")}\u201D\n\nTo ${a.getString("number")}", "Send")
                }
            }) { a ->
            whatsappMessage(a.getString("number"), a.getString("text"), a.getBoolean("send"), a.optString("name").takeIf { it.isNotBlank() })
        },

        Tool("compose_email", "Open the email app with a draft filled in.",
            params("to" to str("Recipient email"), "subject" to str("Subject"), "body" to str("Body"))) { a ->
            val uri = Uri.parse("mailto:" + Uri.encode(a.getString("to")) +
                "?subject=" + Uri.encode(a.getString("subject")) + "&body=" + Uri.encode(a.getString("body")))
            startIntent(Intent(Intent.ACTION_SENDTO, uri), "Email draft opened.", expectUi = true)
        },

        Tool("open_url", "Open a web page or an app link (https, whatsapp://, spotify:, etc.).",
            params("url" to str("Full URL"))) { a ->
            startIntent(Intent(Intent.ACTION_VIEW, Uri.parse(a.getString("url"))), "Opened ${a.getString("url")}.", expectUi = true)
        },

        Tool("web_search", "Search the web and show results to the user.",
            params("query" to str("Search query"))) { a ->
            val i = Intent(Intent.ACTION_WEB_SEARCH).putExtra("query", a.getString("query"))
            val r = startIntent(i, "Searching for \"${a.getString("query")}\".", expectUi = true)
            if (r.status != ActionStatus.FAILED) r
            else startIntent(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=" + Uri.encode(a.getString("query")))),
                "Searching for \"${a.getString("query")}\".", expectUi = true)
        },

        Tool("navigate", "Start navigation or show a place on the map.",
            params("destination" to str("Address or place name"),
                "mode" to enumOf("How to travel, or 'show' to only show it", "drive", "walk", "bike", "transit", "show"))) { a ->
            val dest = Uri.encode(a.getString("destination"))
            val uri = when (a.getString("mode")) {
                "show" -> "geo:0,0?q=$dest"
                "walk" -> "google.navigation:q=$dest&mode=w"
                "bike" -> "google.navigation:q=$dest&mode=b"
                "transit" -> "https://www.google.com/maps/dir/?api=1&destination=$dest&travelmode=transit"
                else -> "google.navigation:q=$dest&mode=d"
            }
            startIntent(Intent(Intent.ACTION_VIEW, Uri.parse(uri)), "Opened maps for ${a.getString("destination")}.", expectUi = true)
        },

        Tool("calendar_events", "List events from the phone's calendars (including synced Google calendars) in a time range.",
            params("start" to str("Local start time, ISO like 2026-12-05T00:00"), "end" to str("Local end time, ISO"),
                "query" to str("Optional text to match in title, location or description"), optional = setOf("query"))) { a ->
            calendarEvents(a.getString("start"), a.getString("end"), a.optString("query").takeIf { it.isNotBlank() })
        },

        Tool("calendar_add_event", "Add an event directly to the user's main calendar.",
            params("title" to str("Event title"), "start" to str("Local start time, ISO like 2026-12-05T15:00"),
                "end" to str("Local end time, ISO. Defaults to one hour after start"), "location" to str("Optional location"),
                "description" to str("Optional notes"), "all_day" to bool("true for an all-day event"),
                optional = setOf("end", "location", "description", "all_day"))) { a -> calendarAdd(a) },

        Tool("calendar_delete_event", "Delete a calendar event by the id from calendar_events.",
            params("event_id" to int("Event id")),
            confirm = { a -> ConfirmRequest("Delete this event?", eventSummary(a.getLong("event_id")), "Delete") }) { a ->
            calendarDelete(a.getLong("event_id"))
        },

        Tool("uber_ride", "Open Uber with the pickup and destination filled in. The user chooses the ride type and confirms the fare.",
            params("destination" to str("Destination address or place name"),
                "pickup" to str("Optional pickup address. Defaults to current location"), optional = setOf("pickup"))) { a ->
            uberRide(a.getString("destination"), a.optString("pickup").takeIf { it.isNotBlank() })
        },

        Tool("read_notifications", "Read recent notifications on this phone (messages from WhatsApp, SMS, Slack, email and other apps). " +
            "Each entry has a key for reply_to_notification.",
            params("app" to str("Optional app name to filter, e.g. WhatsApp"), "query" to str("Optional text to search for"),
                "hours" to int("How far back to look, in hours. Default 24"), optional = setOf("app", "query", "hours"))) { a ->
            readNotifications(a.optString("app").takeIf { it.isNotBlank() }, a.optString("query").takeIf { it.isNotBlank() },
                a.optInt("hours", 24))
        },

        Tool("reply_to_notification", "Reply to a message notification through its reply button, without opening the app. " +
            "Only works while the notification is still showing.",
            params("key" to str("Notification key from read_notifications"), "text" to str("Reply text")),
            confirm = { a ->
                val n = store.notificationByKey(a.getString("key"))
                ConfirmRequest("Reply to ${n?.title?.ifBlank { null } ?: "this message"}${n?.let { " on ${it.app}" }.orEmpty()}?",
                    "\u201C${a.getString("text")}\u201D", "Send")
            }) { a ->
            val reader = NotificationReader.instance
                ?: return@Tool ToolResult(ActionStatus.FAILED, NO_NOTIF)
            val err = reader.reply(a.getString("key"), a.getString("text"))
            if (err == null) ToolResult(ActionStatus.DISPATCHED, "Reply sent through the notification.")
            else ToolResult(ActionStatus.FAILED, err)
        },

        Tool("get_location", "Get the phone's current location and address.", params()) { _ -> location() },

        Tool("upi_pay", "Open a UPI app with a payment filled in. The user reviews it and enters their UPI PIN to pay; nothing is paid without that.",
            params("upi_id" to str("Payee UPI ID (VPA), like name@okbank"), "name" to str("Payee name"),
                "amount" to str("Amount in rupees, like 250 or 250.50"), "note" to str("Optional payment note"),
                optional = setOf("note")),
            confirm = { a ->
                ConfirmRequest("Pay \u20B9${a.getString("amount")} to ${a.getString("name")}?",
                    listOfNotNull(a.getString("upi_id"), a.optString("note").takeIf { it.isNotBlank() }).joinToString("\n") +
                        "\n\nYou'll enter your UPI PIN in your payment app.", "Continue")
            }) { a -> upiPay(a.getString("upi_id"), a.getString("name"), a.getString("amount"), a.optString("note")) },

        Tool("zomato", "Open Zomato, optionally searching for a dish or restaurant. Use screen control after this to browse; " +
            "the user places and pays for the order themselves.",
            params("search" to str("Optional dish or restaurant to search for"), optional = setOf("search"))) { a ->
            zomato(a.optString("search").takeIf { it.isNotBlank() })
        },

        Tool("open_settings", "Open a system settings page.",
            params("page" to enumOf("Settings page", "main", "wifi", "bluetooth", "display", "sound", "battery",
                "location", "airplane", "apps", "accessibility", "notifications", "internet"))) { a -> openSettings(a.getString("page")) },

        Tool("flashlight", "Turn the flashlight on or off.",
            params("on" to bool("true to turn on"))) { a -> flashlight(a.getBoolean("on")) },

        Tool("media", "Control media playback or volume.",
            params("action" to enumOf("Media action", "play", "pause", "next", "previous", "volume_up", "volume_down", "mute"))) { a ->
            media(a.getString("action"))
        },

        Tool("read_screen", "Read what is currently on screen. Elements have [ids] for tap, type_text and scroll.",
            params()) { _ -> readScreen() },

        Tool("tap", "Tap a screen element by its [id] from the latest read_screen.",
            params("id" to int("Element id")),
            confirm = { a -> riskyTap(a11y?.labelOf(a.getInt("id"))) }) { a -> uiAction("tap") { it.tap(a.getInt("id")) } },

        Tool("type_text", "Replace the text in an editable element.",
            params("id" to int("Editable element id"), "text" to str("Text to enter"))) { a -> typeText(a.getInt("id"), a.getString("text")) },

        Tool("scroll", "Scroll the screen or a scrollable element.",
            params("direction" to enumOf("Direction", "down", "up"), "id" to int("Optional scrollable element id"),
                optional = setOf("id"))) { a ->
            uiAction("scroll") { it.scroll(if (a.has("id")) a.getInt("id") else null, a.getString("direction") == "down") }
        },

        Tool("press", "Press a system button.",
            params("button" to enumOf("Button", "back", "home", "recents", "notifications", "quick_settings"))) { a ->
            uiAction("press") { it.global(a.getString("button")) }
        },

        Tool("wait", "Wait for the screen to load, up to 5 seconds.",
            params("seconds" to int("1-5"))) { a ->
            Thread.sleep(a.getInt("seconds").coerceIn(1, 5) * 1000L)
            if (a11y != null) ToolResult(ActionStatus.VERIFIED, readScreenText()) else ToolResult(ActionStatus.VERIFIED, "Waited.")
        },

        Tool("remember", "Save a lasting fact or preference about the user to on-device memory.",
            params("fact" to str("The fact, as one clear sentence"))) { a ->
            store.addMemory(a.getString("fact"), "conversation")
            ToolResult(ActionStatus.VERIFIED, "Saved.")
        },

        Tool("recall", "Search on-device memory for facts about the user.",
            params("query" to str("What to look for"))) { a ->
            val hits = store.memories(a.getString("query"), 20)
            ToolResult(ActionStatus.VERIFIED,
                if (hits.isEmpty()) "Nothing found." else hits.joinToString("\n") { "- ${it.text}" })
        },
    )

    fun byName(name: String): Tool? = all.firstOrNull { it.name == name }

    // --- implementations ---

    private fun launchableApps(): List<Pair<String, String>> {
        val pm = context.packageManager
        val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return pm.queryIntentActivities(main, 0).map { it.loadLabel(pm).toString() to it.activityInfo.packageName }
    }

    private fun openApp(name: String): ToolResult {
        val apps = launchableApps()
        val q = name.trim().lowercase()
        val match = apps.firstOrNull { it.first.lowercase() == q }
            ?: apps.firstOrNull { it.first.lowercase().startsWith(q) }
            ?: apps.firstOrNull { it.first.lowercase().contains(q) }
            ?: apps.firstOrNull { q.contains(it.first.lowercase()) && it.first.length > 2 }
            ?: return ToolResult(ActionStatus.FAILED,
                "No app named \"$name\". Installed apps include: " + apps.map { it.first }.sorted().take(80).joinToString(", "))
        val intent = context.packageManager.getLaunchIntentForPackage(match.second)
            ?: return ToolResult(ActionStatus.FAILED, "${match.first} can't be launched.")
        return startIntent(intent, "Opened ${match.first}.", expectPackage = match.second, expectUi = true)
    }

    private fun startIntent(
        intent: Intent, success: String, expectPackage: String? = null, expectUi: Boolean = false,
    ): ToolResult {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (expectUi && !BackgroundTools.awaitScreen(context)) return ToolResult(ActionStatus.FAILED, BackgroundTools.LOCKED)
        return try {
            context.startActivity(intent)
            val service = a11y
            if (!expectUi || service == null) return ToolResult(ActionStatus.DISPATCHED, success)
            service.awaitSettle()
            val fg = service.foregroundPackage
            val choosers = setOf("android", "com.android.intentresolver")
            val status = if (if (expectPackage != null) fg == expectPackage
                    else fg != null && fg != context.packageName && fg !in choosers)
                ActionStatus.VERIFIED else ActionStatus.DISPATCHED
            ToolResult(status, "$success\n\n${readScreenText()}")
        } catch (e: ActivityNotFoundException) {
            ToolResult(ActionStatus.FAILED, "No app on this phone can handle that.")
        } catch (e: SecurityException) {
            ToolResult(ActionStatus.FAILED, "Android blocked it: ${e.message}")
        }
    }

    /** Digits with country code, as WhatsApp links expect. */
    private fun internationalDigits(number: String): String {
        val trimmed = number.trim()
        var digits = trimmed.filter { it.isDigit() }
        if (trimmed.startsWith("+")) return digits
        if (digits.startsWith("00")) return digits.drop(2)
        val iso = (context.getSystemService(android.telephony.TelephonyManager::class.java)?.networkCountryIso
            ?.takeIf { it.isNotBlank() } ?: java.util.Locale.getDefault().country).lowercase()
        val code = COUNTRY_CODES[iso] ?: return digits
        if (digits.startsWith("0")) digits = digits.drop(1)
        return if (digits.startsWith(code) && digits.length > 10) digits else code + digits
    }

    private fun whatsappMessage(number: String, text: String, send: Boolean, name: String?): ToolResult {
        val pkg = listOf("com.whatsapp", "com.whatsapp.w4b").firstOrNull {
            context.packageManager.getLaunchIntentForPackage(it) != null
        } ?: return ToolResult(ActionStatus.FAILED, "WhatsApp isn't installed.")
        val digits = internationalDigits(number)
        // Background path first: reply through their notification if one is showing. WhatsApp never opens.
        if (send && !name.isNullOrBlank()) {
            val reader = NotificationReader.instance
            val key = reader?.findReplyable(setOf("com.whatsapp", "com.whatsapp.w4b"), name)
            if (reader != null && key != null && reader.reply(key, text) == null) {
                return ToolResult(ActionStatus.DISPATCHED, "Sent to $name in the background, through their WhatsApp notification.")
            }
        }
        if (!BackgroundTools.awaitScreen(context)) return ToolResult(ActionStatus.FAILED, BackgroundTools.LOCKED)
        val uri = Uri.parse("https://api.whatsapp.com/send?phone=$digits&text=" + Uri.encode(text))
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, uri).setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: ActivityNotFoundException) {
            return ToolResult(ActionStatus.FAILED, "WhatsApp couldn't open the chat.")
        }
        val s = a11y ?: return ToolResult(ActionStatus.DISPATCHED,
            "Opened the WhatsApp chat with +$digits and the message filled in. Screen control is off, so the user has to tap Send.")
        var sendButton: android.view.accessibility.AccessibilityNodeInfo? = null
        val deadline = System.currentTimeMillis() + 6000
        while (System.currentTimeMillis() < deadline) {
            s.awaitSettle(800)
            sendButton = s.findClickable(listOf("send", "send_btn"), listOf("Send"))
            if (sendButton != null) break
        }
        if (sendButton == null) {
            return ToolResult(ActionStatus.FAILED,
                "The WhatsApp chat didn't open as expected (it may be locked, or +$digits isn't on WhatsApp). Screen now:\n" + s.readScreen())
        }
        if (!send) return ToolResult(ActionStatus.VERIFIED, "WhatsApp chat with +$digits is open with the message filled in, not sent.")
        if (!sendButton.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)) {
            return ToolResult(ActionStatus.FAILED, "Couldn't tap Send. Screen now:\n" + s.readScreen())
        }
        s.awaitSettle(1500)
        val screen = s.readScreen()
        val stillFilled = screen.contains(text.take(40)) && s.findClickable(listOf("send", "send_btn"), listOf("Send")) != null &&
            screen.lines().any { it.contains("#entry") && it.contains(text.take(20)) }
        return if (stillFilled) ToolResult(ActionStatus.DISPATCHED, "Tapped Send, but the text is still in the box. Screen now:\n$screen")
        else ToolResult(ActionStatus.VERIFIED, "Sent the WhatsApp message to +$digits.")
    }

    private fun findContact(name: String): ToolResult {
        if (context.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return ToolResult(ActionStatus.FAILED, "Contacts permission not granted. Ask the user to allow it in the app.")
        }
        val out = linkedMapOf<String, MutableSet<String>>()
        context.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER),
            "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ?", arrayOf("%$name%"), null,
        )?.use { c -> while (c.moveToNext()) out.getOrPut(c.getString(0)) { mutableSetOf() } += "phone ${c.getString(1)}" }
        context.contentResolver.query(
            ContactsContract.CommonDataKinds.Email.CONTENT_URI,
            arrayOf(ContactsContract.CommonDataKinds.Email.DISPLAY_NAME_PRIMARY, ContactsContract.CommonDataKinds.Email.ADDRESS),
            "${ContactsContract.CommonDataKinds.Email.DISPLAY_NAME_PRIMARY} LIKE ?", arrayOf("%$name%"), null,
        )?.use { c -> while (c.moveToNext()) out.getOrPut(c.getString(0)) { mutableSetOf() } += "email ${c.getString(1)}" }
        if (out.isEmpty()) return ToolResult(ActionStatus.FAILED, "No contact matches \"$name\".")
        return ToolResult(ActionStatus.VERIFIED, out.entries.take(10).joinToString("\n") { "${it.key}: ${it.value.joinToString(", ")}" })
    }

    private fun call(number: String): ToolResult {
        val canCall = context.checkSelfPermission(Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED
        val action = if (canCall) Intent.ACTION_CALL else Intent.ACTION_DIAL
        return startIntent(Intent(action, Uri.parse("tel:" + Uri.encode(number))),
            if (canCall) "Calling $number." else "Dialer opened with $number (call permission not granted).", expectUi = true)
    }

    private fun localMillis(s: String): Long? = try {
        LocalDateTime.parse(s.trim().removeSuffix("Z")).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    } catch (_: DateTimeParseException) {
        try { java.time.LocalDate.parse(s.trim()).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli() }
        catch (_: DateTimeParseException) { null }
    }

    private fun fmt(ms: Long, allDay: Boolean = false): String {
        val zone = if (allDay) ZoneId.of("UTC") else ZoneId.systemDefault()
        val dt = java.time.Instant.ofEpochMilli(ms).atZone(zone)
        return if (allDay) dt.toLocalDate().toString() + " (all day)" else dt.toLocalDateTime().toString().take(16)
    }

    private fun calendarEvents(start: String, end: String, query: String?): ToolResult {
        if (context.checkSelfPermission(Manifest.permission.READ_CALENDAR) != PackageManager.PERMISSION_GRANTED) {
            return ToolResult(ActionStatus.FAILED, "Calendar permission not granted. Ask the user to allow it in the app.")
        }
        val from = localMillis(start) ?: return ToolResult(ActionStatus.FAILED, "Bad start time: $start")
        val to = localMillis(end) ?: return ToolResult(ActionStatus.FAILED, "Bad end time: $end")
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon()
            .appendPath(from.toString()).appendPath(to.toString()).build()
        val cols = arrayOf(
            CalendarContract.Instances.EVENT_ID, CalendarContract.Instances.TITLE, CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.END, CalendarContract.Instances.ALL_DAY, CalendarContract.Instances.EVENT_LOCATION,
            CalendarContract.Instances.DESCRIPTION, CalendarContract.Instances.CALENDAR_DISPLAY_NAME,
        )
        val out = mutableListOf<String>()
        context.contentResolver.query(uri, cols, null, null, "${CalendarContract.Instances.BEGIN} ASC")?.use { c ->
            while (c.moveToNext() && out.size < 60) {
                val title = c.getString(1).orEmpty()
                val loc = c.getString(5).orEmpty()
                val desc = c.getString(6).orEmpty()
                if (query != null && listOf(title, loc, desc).none { it.contains(query, ignoreCase = true) }) continue
                val allDay = c.getInt(4) == 1
                out += "id ${c.getLong(0)}: $title, ${fmt(c.getLong(2), allDay)}" +
                    (if (!allDay) " to ${fmt(c.getLong(3))}" else "") +
                    (if (loc.isNotBlank()) ", at $loc" else "") + " [${c.getString(7).orEmpty()}]"
            }
        }
        return ToolResult(ActionStatus.VERIFIED, if (out.isEmpty()) "No events in that range." else out.joinToString("\n"))
    }

    /** The calendar new events go to: the primary synced Google calendar if there is one, else any writable one. */
    private fun defaultCalendarId(): Long? {
        val cols = arrayOf(CalendarContract.Calendars._ID, CalendarContract.Calendars.IS_PRIMARY, CalendarContract.Calendars.ACCOUNT_TYPE)
        val sel = "${CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL} >= ${CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR} AND " +
            "${CalendarContract.Calendars.VISIBLE} = 1"
        val rows = mutableListOf<Triple<Long, Boolean, String>>()
        context.contentResolver.query(CalendarContract.Calendars.CONTENT_URI, cols, sel, null, null)?.use { c ->
            while (c.moveToNext()) rows += Triple(c.getLong(0), c.getInt(1) == 1, c.getString(2).orEmpty())
        }
        return (rows.firstOrNull { it.second && it.third == "com.google" } ?: rows.firstOrNull { it.second }
            ?: rows.firstOrNull { it.third == "com.google" } ?: rows.firstOrNull())?.first
    }

    private fun calendarAdd(a: JSONObject): ToolResult {
        val allDay = a.optBoolean("all_day", false)
        val start = localMillis(a.getString("start")) ?: return ToolResult(ActionStatus.FAILED, "Bad start time: ${a.getString("start")}")
        val end = a.optString("end").takeIf { it.isNotBlank() }?.let { localMillis(it) } ?: (start + if (allDay) 86_400_000 else 3_600_000)
        if (context.checkSelfPermission(Manifest.permission.WRITE_CALENDAR) != PackageManager.PERMISSION_GRANTED) {
            val i = Intent(Intent.ACTION_INSERT, CalendarContract.Events.CONTENT_URI)
                .putExtra(CalendarContract.Events.TITLE, a.getString("title"))
                .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, start)
                .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, end)
            return startIntent(i, "Calendar permission not granted, so I opened the event for the user to save.", expectUi = true)
        }
        val calId = defaultCalendarId() ?: return ToolResult(ActionStatus.FAILED, "No writable calendar on this phone.")
        val values = android.content.ContentValues().apply {
            put(CalendarContract.Events.CALENDAR_ID, calId)
            put(CalendarContract.Events.TITLE, a.getString("title"))
            a.optString("location").takeIf { it.isNotBlank() }?.let { put(CalendarContract.Events.EVENT_LOCATION, it) }
            a.optString("description").takeIf { it.isNotBlank() }?.let { put(CalendarContract.Events.DESCRIPTION, it) }
            if (allDay) {
                val day = java.time.Instant.ofEpochMilli(start).atZone(ZoneId.systemDefault()).toLocalDate()
                val utcStart = day.atStartOfDay(ZoneId.of("UTC")).toInstant().toEpochMilli()
                put(CalendarContract.Events.DTSTART, utcStart)
                put(CalendarContract.Events.DTEND, utcStart + 86_400_000)
                put(CalendarContract.Events.ALL_DAY, 1)
                put(CalendarContract.Events.EVENT_TIMEZONE, "UTC")
            } else {
                put(CalendarContract.Events.DTSTART, start)
                put(CalendarContract.Events.DTEND, end)
                put(CalendarContract.Events.EVENT_TIMEZONE, ZoneId.systemDefault().id)
            }
        }
        val uri = try {
            context.contentResolver.insert(CalendarContract.Events.CONTENT_URI, values)
        } catch (e: Exception) {
            return ToolResult(ActionStatus.FAILED, "Couldn't add the event: ${e.message}")
        } ?: return ToolResult(ActionStatus.FAILED, "Couldn't add the event.")
        return ToolResult(ActionStatus.VERIFIED, "Added \"${a.getString("title")}\" on ${fmt(start)} (event id ${uri.lastPathSegment}).")
    }

    private fun calendarDelete(eventId: Long): ToolResult {
        if (context.checkSelfPermission(Manifest.permission.WRITE_CALENDAR) != PackageManager.PERMISSION_GRANTED) {
            return ToolResult(ActionStatus.FAILED, "Calendar permission not granted.")
        }
        val rows = context.contentResolver.delete(
            android.content.ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, eventId), null, null)
        return if (rows > 0) ToolResult(ActionStatus.VERIFIED, "Deleted event $eventId.")
        else ToolResult(ActionStatus.FAILED, "No event with id $eventId.")
    }

    private fun readNotifications(app: String?, query: String?, hours: Int): ToolResult {
        if (NotificationReader.instance == null) return ToolResult(ActionStatus.FAILED, NO_NOTIF)
        val since = System.currentTimeMillis() - hours.coerceIn(1, 168) * 3_600_000L
        val rows = store.notifications(app, query, since)
        if (rows.isEmpty()) return ToolResult(ActionStatus.VERIFIED, "No matching notifications in the last $hours hours.")
        return ToolResult(ActionStatus.VERIFIED, rows.joinToString("\n") { r ->
            "${fmt(r.postedAt)} · ${r.app} · ${r.title}: ${r.text.take(300)}" + if (r.canReply) " [key=${r.key}]" else ""
        })
    }

    @Suppress("MissingPermission")
    private fun location(): ToolResult {
        val fine = context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) return ToolResult(ActionStatus.FAILED, "Location permission not granted. Ask the user to allow it in the app.")
        val lm = context.getSystemService(android.location.LocationManager::class.java)
        val provider = listOf(android.location.LocationManager.FUSED_PROVIDER, android.location.LocationManager.GPS_PROVIDER,
            android.location.LocationManager.NETWORK_PROVIDER).firstOrNull { lm.isProviderEnabled(it) }
            ?: return ToolResult(ActionStatus.FAILED, "Location is turned off on the phone.")
        val latch = java.util.concurrent.CountDownLatch(1)
        var loc: android.location.Location? = null
        lm.getCurrentLocation(provider, null, context.mainExecutor) { loc = it; latch.countDown() }
        latch.await(10, java.util.concurrent.TimeUnit.SECONDS)
        val l = loc ?: lm.getLastKnownLocation(provider) ?: return ToolResult(ActionStatus.FAILED, "Couldn't get a location fix.")
        @Suppress("DEPRECATION")
        val address = try {
            android.location.Geocoder(context).getFromLocation(l.latitude, l.longitude, 1)?.firstOrNull()?.getAddressLine(0)
        } catch (_: Exception) { null }
        return ToolResult(ActionStatus.VERIFIED, "Lat ${"%.5f".format(l.latitude)}, lng ${"%.5f".format(l.longitude)} " +
            "(±${l.accuracy.toInt()} m)" + (address?.let { ". Address: $it" } ?: ""))
    }

    private fun upiPay(vpa: String, name: String, amount: String, note: String?): ToolResult {
        val id = vpa.trim()
        if (!Regex("^[A-Za-z0-9._-]{2,256}@[A-Za-z][A-Za-z0-9.-]{1,63}$").matches(id)) {
            return ToolResult(ActionStatus.FAILED, "\"$vpa\" isn't a valid UPI ID.")
        }
        val amt = amount.trim().toBigDecimalOrNull()?.setScale(2, java.math.RoundingMode.HALF_UP)
            ?: return ToolResult(ActionStatus.FAILED, "\"$amount\" isn't a valid amount.")
        if (amt.signum() <= 0) return ToolResult(ActionStatus.FAILED, "The amount must be more than zero.")
        val uri = Uri.Builder().scheme("upi").authority("pay")
            .appendQueryParameter("pa", id)
            .appendQueryParameter("pn", name.trim())
            .appendQueryParameter("am", amt.toPlainString())
            .appendQueryParameter("cu", "INR")
            .apply { note?.takeIf { it.isNotBlank() }?.let { appendQueryParameter("tn", it.take(50)) } }
            .build()
        val chooser = Intent.createChooser(Intent(Intent.ACTION_VIEW, uri), "Pay ₹${amt.toPlainString()} with")
        return startIntent(chooser, "Opened UPI payment of ₹${amt.toPlainString()} to $name ($id). " +
            "The user picks their UPI app, checks the details and enters their PIN. If the app refuses, the user can pay from it manually.",
            expectUi = true)
    }

    private fun zomato(search: String?): ToolResult {
        val pkg = "com.application.zomato"
        val installed = context.packageManager.getLaunchIntentForPackage(pkg) != null
        if (!installed) {
            val url = "https://www.zomato.com/" + (search?.let { "search?q=" + Uri.encode(it) } ?: "")
            return startIntent(Intent(Intent.ACTION_VIEW, Uri.parse(url)), "Zomato isn't installed, so I opened zomato.com.", expectUi = true)
        }
        if (search != null) {
            val deep = Intent(Intent.ACTION_VIEW, Uri.parse("zomato://search?q=" + Uri.encode(search))).setPackage(pkg)
            val r = startIntent(deep, "Opened Zomato search for \"$search\".", expectPackage = pkg, expectUi = true)
            if (r.status == ActionStatus.VERIFIED) return r
        }
        val launch = context.packageManager.getLaunchIntentForPackage(pkg)!!
        return startIntent(launch, "Opened Zomato." + (search?.let { " Search for \"$it\" using screen control." } ?: ""),
            expectPackage = pkg, expectUi = true)
    }

    private fun uberRide(destination: String, pickup: String?): ToolResult {
        @Suppress("DEPRECATION")
        fun geocode(q: String): android.location.Address? = try {
            android.location.Geocoder(context).getFromLocationName(q, 1)?.firstOrNull()
        } catch (_: Exception) { null }

        val drop = geocode(destination)
        val b = StringBuilder("action=setPickup")
        if (pickup == null) b.append("&pickup=my_location") else {
            val p = geocode(pickup) ?: return ToolResult(ActionStatus.FAILED, "Couldn't find the pickup \"$pickup\". Ask for a clearer address.")
            b.append("&pickup[latitude]=${p.latitude}&pickup[longitude]=${p.longitude}")
                .append("&pickup[formatted_address]=").append(Uri.encode(pickup))
        }
        if (drop != null) b.append("&dropoff[latitude]=${drop.latitude}&dropoff[longitude]=${drop.longitude}")
        b.append("&dropoff[nickname]=").append(Uri.encode(destination))
            .append("&dropoff[formatted_address]=").append(Uri.encode(drop?.getAddressLine(0) ?: destination))
        val installed = context.packageManager.getLaunchIntentForPackage("com.ubercab") != null
        val uri = Uri.parse(if (installed) "uber://?$b" else "https://m.uber.com/ul/?$b")
        val intent = Intent(Intent.ACTION_VIEW, uri).apply { if (installed) setPackage("com.ubercab") }
        val note = if (drop == null) " (couldn't pin the exact location, so check the destination in Uber)" else ""
        return startIntent(intent, "Opened Uber to $destination$note. The user needs to choose a ride and confirm.",
            expectPackage = if (installed) "com.ubercab" else null, expectUi = true)
    }

    private fun openSettings(page: String): ToolResult {
        val action = when (page) {
            "wifi" -> Settings.ACTION_WIFI_SETTINGS
            "bluetooth" -> Settings.ACTION_BLUETOOTH_SETTINGS
            "display" -> Settings.ACTION_DISPLAY_SETTINGS
            "sound" -> Settings.ACTION_SOUND_SETTINGS
            "battery" -> Intent.ACTION_POWER_USAGE_SUMMARY
            "location" -> Settings.ACTION_LOCATION_SOURCE_SETTINGS
            "airplane" -> Settings.ACTION_AIRPLANE_MODE_SETTINGS
            "apps" -> Settings.ACTION_APPLICATION_SETTINGS
            "accessibility" -> Settings.ACTION_ACCESSIBILITY_SETTINGS
            "notifications" -> Settings.ACTION_ALL_APPS_NOTIFICATION_SETTINGS
            "internet" -> Settings.Panel.ACTION_INTERNET_CONNECTIVITY
            else -> Settings.ACTION_SETTINGS
        }
        return startIntent(Intent(action), "Opened $page settings.", expectUi = true)
    }

    private fun flashlight(on: Boolean): ToolResult = try {
        val cm = context.getSystemService(CameraManager::class.java)
        val id = cm.cameraIdList.firstOrNull { cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true }
            ?: return ToolResult(ActionStatus.FAILED, "No flashlight found.")
        cm.setTorchMode(id, on)
        ToolResult(ActionStatus.VERIFIED, "Flashlight ${if (on) "on" else "off"}.")
    } catch (e: Exception) {
        ToolResult(ActionStatus.FAILED, "Flashlight failed: ${e.message}")
    }

    private fun media(action: String): ToolResult {
        val am = context.getSystemService(AudioManager::class.java)
        fun key(code: Int) {
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
        }
        val wasActive = am.isMusicActive
        when (action) {
            "play" -> key(KeyEvent.KEYCODE_MEDIA_PLAY)
            "pause" -> key(KeyEvent.KEYCODE_MEDIA_PAUSE)
            "next" -> key(KeyEvent.KEYCODE_MEDIA_NEXT)
            "previous" -> key(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
            "volume_up" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
            "volume_down" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
            "mute" -> am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI)
        }
        Thread.sleep(600)
        val verified = when (action) {
            "play" -> am.isMusicActive
            "pause" -> wasActive && !am.isMusicActive
            else -> false
        }
        return ToolResult(if (verified) ActionStatus.VERIFIED else ActionStatus.DISPATCHED, "Sent $action.")
    }

    private fun eventSummary(eventId: Long): String = try {
        context.contentResolver.query(
            android.content.ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, eventId),
            arrayOf(CalendarContract.Events.TITLE, CalendarContract.Events.DTSTART, CalendarContract.Events.ALL_DAY), null, null, null,
        )?.use { c -> if (c.moveToFirst()) "${c.getString(0)}\n${fmt(c.getLong(1), c.getInt(2) == 1)}" else null }
            ?: "Event $eventId"
    } catch (_: SecurityException) {
        "Event $eventId"
    }

    private fun readScreenText(): String = a11y?.readScreen() ?: NO_A11Y

    private fun readScreen(): ToolResult {
        val s = a11y ?: return ToolResult(ActionStatus.FAILED, NO_A11Y)
        if (!BackgroundTools.awaitScreen(context)) return ToolResult(ActionStatus.FAILED, BackgroundTools.LOCKED)
        val text = s.readScreen()
        return ToolResult(if (text.startsWith("Screen unavailable")) ActionStatus.FAILED else ActionStatus.VERIFIED, text)
    }

    private fun uiAction(label: String, action: (AgentAccessibilityService) -> Boolean): ToolResult {
        val s = a11y ?: return ToolResult(ActionStatus.FAILED, NO_A11Y)
        if (!BackgroundTools.awaitScreen(context)) return ToolResult(ActionStatus.FAILED, BackgroundTools.LOCKED)
        val before = s.readScreen()
        if (!action(s)) return ToolResult(ActionStatus.FAILED, "The $label didn't work. Read the screen again; the element ids may have changed.")
        s.awaitSettle()
        val after = s.readScreen()
        val changed = after.replace(Regex("\\[\\d+]"), "") != before.replace(Regex("\\[\\d+]"), "")
        return ToolResult(if (changed) ActionStatus.VERIFIED else ActionStatus.DISPATCHED,
            (if (changed) "Done. Screen now:\n" else "Done, but the screen didn't visibly change. Screen now:\n") + after)
    }

    private fun typeText(id: Int, text: String): ToolResult {
        val s = a11y ?: return ToolResult(ActionStatus.FAILED, NO_A11Y)
        if (!BackgroundTools.awaitScreen(context)) return ToolResult(ActionStatus.FAILED, BackgroundTools.LOCKED)
        if (!s.typeText(id, text)) return ToolResult(ActionStatus.FAILED, "Couldn't type into element $id. Is it editable?")
        s.awaitSettle(1200)
        val actual = s.node(id)?.text?.toString()
        val status = if (actual == text) ActionStatus.VERIFIED else ActionStatus.DISPATCHED
        return ToolResult(status, "Typed. Screen now:\n" + s.readScreen())
    }

    companion object {
        private val RISKY_TAP = Regex(
            "\\b(send|pay|pay now|buy|buy now|place order|order now|checkout|check out|delete|remove|confirm|submit|post|publish|" +
                "book|book now|transfer|unsubscribe|uninstall|sign out|log out|logout|proceed to pay|share|follow|unfollow|block|report)\\b",
            RegexOption.IGNORE_CASE)

        /** Taps on buttons that send, pay, buy, delete or publish need the user's OK, wherever the agent finds them. */
        fun riskyTap(label: String?): ConfirmRequest? {
            val l = label?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val word = RISKY_TAP.find(l)?.value ?: return null
            val app = AgentAccessibilityService.instance?.foregroundAppLabel()
            return ConfirmRequest("Tap \u201C${l.take(60)}\u201D?", "The agent wants to tap \u201C${l.take(200)}\u201D" +
                (app?.let { " in $it" } ?: "") + ".", word.replaceFirstChar { it.uppercase() })
        }

        private val COUNTRY_CODES = mapOf(
            "in" to "91", "us" to "1", "ca" to "1", "gb" to "44", "au" to "61", "ae" to "971", "sg" to "65",
            "de" to "49", "fr" to "33", "it" to "39", "es" to "34", "nl" to "31", "br" to "55", "id" to "62",
            "th" to "66", "my" to "60", "pk" to "92", "bd" to "880", "np" to "977", "lk" to "94", "sa" to "966",
        )
        const val NO_NOTIF = "Notification access is off. Ask the user to turn it on for Android Agent from the app's setup card."
        const val NO_A11Y = "Screen control is off. Ask the user to turn on 'Android Agent actions' in Accessibility settings."
    }
}
