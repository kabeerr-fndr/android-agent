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
            params("number" to str("Phone number"))) { a -> call(a.getString("number")) },

        Tool("compose_sms", "Open the messaging app with a text message filled in. The user, or a tap on the send button, sends it.",
            params("number" to str("Phone number"), "body" to str("Message text"))) { a ->
            startIntent(Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:" + Uri.encode(a.getString("number"))))
                .putExtra("sms_body", a.getString("body")), "Message composer opened.", expectUi = true)
        },

        Tool("whatsapp_message",
            "Send a WhatsApp message to a phone number. Opens the chat with the text filled in, and taps Send when send is true. " +
                "Use find_contact first to get the number. Much more reliable than navigating WhatsApp by screen.",
            params("number" to str("Phone number, with country code if known"), "text" to str("Message text"),
                "send" to bool("true to send it, false to only fill it in"))) { a ->
            whatsappMessage(a.getString("number"), a.getString("text"), a.getBoolean("send"))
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

        Tool("create_calendar_event", "Open the calendar with a new event filled in for the user to save.",
            params("title" to str("Event title"), "start" to str("Local start time, ISO format like 2026-12-05T15:00"),
                "end" to str("Local end time, ISO format"), "location" to str("Optional location"),
                optional = setOf("end", "location"))) { a -> calendarEvent(a) },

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
            params("id" to int("Element id"))) { a -> uiAction("tap") { it.tap(a.getInt("id")) } },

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

    private fun whatsappMessage(number: String, text: String, send: Boolean): ToolResult {
        val pkg = listOf("com.whatsapp", "com.whatsapp.w4b").firstOrNull {
            context.packageManager.getLaunchIntentForPackage(it) != null
        } ?: return ToolResult(ActionStatus.FAILED, "WhatsApp isn't installed.")
        val digits = internationalDigits(number)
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

    private fun calendarEvent(a: JSONObject): ToolResult {
        fun millis(s: String): Long? = try {
            LocalDateTime.parse(s).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        } catch (_: DateTimeParseException) { null }
        val start = millis(a.getString("start")) ?: return ToolResult(ActionStatus.FAILED, "Bad start time: ${a.getString("start")}")
        val end = a.optString("end").takeIf { it.isNotBlank() }?.let { millis(it) } ?: (start + 3_600_000)
        val i = Intent(Intent.ACTION_INSERT, CalendarContract.Events.CONTENT_URI)
            .putExtra(CalendarContract.Events.TITLE, a.getString("title"))
            .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, start)
            .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, end)
        a.optString("location").takeIf { it.isNotBlank() }?.let { i.putExtra(CalendarContract.Events.EVENT_LOCATION, it) }
        return startIntent(i, "Calendar opened with the event filled in. The user needs to save it.", expectUi = true)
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

    private fun readScreenText(): String = a11y?.readScreen() ?: NO_A11Y

    private fun readScreen(): ToolResult {
        val s = a11y ?: return ToolResult(ActionStatus.FAILED, NO_A11Y)
        val text = s.readScreen()
        return ToolResult(if (text.startsWith("Screen unavailable")) ActionStatus.FAILED else ActionStatus.VERIFIED, text)
    }

    private fun uiAction(label: String, action: (AgentAccessibilityService) -> Boolean): ToolResult {
        val s = a11y ?: return ToolResult(ActionStatus.FAILED, NO_A11Y)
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
        if (!s.typeText(id, text)) return ToolResult(ActionStatus.FAILED, "Couldn't type into element $id. Is it editable?")
        s.awaitSettle(1200)
        val actual = s.node(id)?.text?.toString()
        val status = if (actual == text) ActionStatus.VERIFIED else ActionStatus.DISPATCHED
        return ToolResult(status, "Typed. Screen now:\n" + s.readScreen())
    }

    companion object {
        private val COUNTRY_CODES = mapOf(
            "in" to "91", "us" to "1", "ca" to "1", "gb" to "44", "au" to "61", "ae" to "971", "sg" to "65",
            "de" to "49", "fr" to "33", "it" to "39", "es" to "34", "nl" to "31", "br" to "55", "id" to "62",
            "th" to "66", "my" to "60", "pk" to "92", "bd" to "880", "np" to "977", "lk" to "94", "sa" to "966",
        )
        const val NO_A11Y = "Screen control is off. Ask the user to turn on 'Android Agent actions' in Accessibility settings."
    }
}
