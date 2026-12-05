package app.androidagent.agent

import android.os.Build
import android.util.Log
import app.androidagent.confirm.ConfirmResult
import app.androidagent.confirm.Confirmations
import app.androidagent.llm.ResponsesClient
import app.androidagent.routes.RouteRecorder
import app.androidagent.routes.RouteRunner
import app.androidagent.store.ActionStatus
import app.androidagent.store.Store
import app.androidagent.tools.Tool
import org.json.JSONArray
import org.json.JSONObject
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID

/** Runs one request at a time: model call, tool calls, repeat, until the model answers in text. */
class Agent(
    private val llm: ResponsesClient,
    /** Tools available for this request: phone tools plus connected MCP connectors. */
    private val tools: () -> List<Tool>,
    private val store: Store,
) {
    interface Listener {
        fun onStep(text: String)
        fun onAnswer(text: String)
        fun onError(text: String)
    }

    /** Conversation so far, sent in full on every request (the route keeps no server-side state). */
    private val history = mutableListOf<JSONObject>()

    @Volatile var cancelled = false
        private set

    var lastTaskId: String? = null
        private set
    private var lastRequest: String? = null
    private var recorder = RouteRecorder()

    /** Stops the current run, including a confirmation that's waiting for an answer. */
    fun stop() {
        cancelled = true
        Confirmations.cancel()
    }

    /**
     * Saves the last request's screen steps as a route, after the user said it worked.
     * Returns a short note for the user, or null when there was nothing worth saving.
     */
    fun saveRoute(context: android.content.Context, taskId: String): String? {
        if (taskId != lastTaskId || recorder.usedRoute) return null
        val request = lastRequest ?: return null
        val (steps, params) = recorder.build(context, request) ?: return null
        val first = steps.getJSONObject(0)
        val pkg = first.optString("pkg").ifBlank { null }
        val app = pkg?.let {
            try { context.packageManager.getApplicationLabel(context.packageManager.getApplicationInfo(it, 0)).toString() }
            catch (_: Exception) { it }
        } ?: first.optString("target").substringBefore('_').replaceFirstChar { it.uppercase() }
        store.addRoute(request, pkg ?: first.optString("target"), app, steps.toString(), params.toString())
        recorder = RouteRecorder()
        return "Saved as a route, so next time it'll be faster."
    }

    fun reset() = history.clear()

    /** Clears a previous Stop. Called when a request is accepted, so a Stop pressed right after still counts. */
    fun prepare() {
        cancelled = false
    }

    fun run(request: String, listener: Listener) {
        val taskId = UUID.randomUUID().toString()
        lastTaskId = taskId
        lastRequest = request
        recorder = RouteRecorder()
        store.startTask(taskId, request)
        Log.i(TAG, "request: $request")
        history += JSONObject().put("role", "user").put("content", request)
        trimHistory()

        try {
            val available = tools()
            val schemas = available.map { it.schema() }
            for (step in 1..MAX_STEPS) {
                if (cancelled) {
                    store.finishTask(taskId, "cancelled")
                    listener.onAnswer("Stopped.")
                    return
                }
                compactOldScreens()
                val result = llm.create(instructions(available), JSONArray(history), schemas)
                val calls = mutableListOf<JSONObject>()
                var answer = ""
                for (item in result.outputItems) {
                    when (item.optString("type")) {
                        "function_call" -> {
                            calls += item
                            history += JSONObject(item.toString()).apply { remove("id"); remove("status") }
                        }
                        "message" -> {
                            val text = messageText(item)
                            if (text.isNotBlank()) {
                                answer += text
                                history += JSONObject().put("role", "assistant").put("content", text)
                            }
                        }
                    }
                }
                if (calls.isEmpty()) {
                    val final = answer.ifBlank { result.text }.ifBlank { "Done." }
                    Log.i(TAG, "answer: $final")
                    store.finishTask(taskId, "answered")
                    listener.onAnswer(final)
                    return
                }
                for (call in calls) {
                    if (cancelled) break
                    val output = execute(taskId, call, available, listener)
                    history += JSONObject()
                        .put("type", "function_call_output")
                        .put("call_id", call.getString("call_id"))
                        .put("output", output)
                }
            }
            store.finishTask(taskId, "step_limit")
            listener.onAnswer("I stopped after $MAX_STEPS steps without finishing. Try a more specific request.")
        } catch (e: Exception) {
            Log.w(TAG, "run failed", e)
            store.finishTask(taskId, "error: ${e.message}")
            listener.onError(e.message ?: e.toString())
        }
    }

    private fun execute(taskId: String, call: JSONObject, available: List<Tool>, listener: Listener): String {
        val name = call.optString("name")
        val argsText = call.optString("arguments", "{}")
        val tool = available.firstOrNull { it.name == name }
        val started = System.currentTimeMillis()
        if (tool == null) {
            store.logAction(taskId, name, argsText, ActionStatus.FAILED, "unknown tool", 0)
            return "Unknown tool $name."
        }
        Log.i(TAG, "tool $name $argsText")
        listener.onStep(describe(name, argsText))
        val args = try { JSONObject(argsText) } catch (_: Exception) { JSONObject() }
        // If building the card fails, still ask with a plain card: a risky tool never runs unconfirmed.
        val request = try { tool.confirm?.invoke(args) } catch (_: Exception) {
            app.androidagent.confirm.ConfirmRequest("Allow ${describe(name, argsText)}?", argsText.take(500), "Allow")
        }
        if (request != null) {
            listener.onStep("Waiting for your OK")
            val answer = Confirmations.ask(request)
            if (answer != ConfirmResult.APPROVED) {
                val why = when (answer) {
                    ConfirmResult.DECLINED -> "The user said no. Don't do it or retry it; ask what they'd like instead."
                    ConfirmResult.TIMED_OUT -> "The user didn't answer the confirmation, so it wasn't done. Tell them."
                    else -> "Couldn't ask the user to confirm (screen control is off and the app isn't open), so it wasn't done."
                }
                store.logAction(taskId, name, argsText, ActionStatus.DECLINED, answer.name.lowercase(), System.currentTimeMillis() - started)
                return "[declined] $why"
            }
        }
        recorder.before(name, args)
        val result = try {
            tool.run(args)
        } catch (e: Exception) {
            app.androidagent.tools.ToolResult(ActionStatus.FAILED, "Error: ${e.message}")
        }
        recorder.after(result.status)
        Log.i(TAG, "result $name ${result.status}: ${result.output.take(300).replace('\n', ' ')}")
        store.logAction(taskId, name, argsText, result.status, result.output.lineSequence().first(),
            System.currentTimeMillis() - started)
        return "[${result.status.name.lowercase()}] ${result.output}"
    }

    private fun describe(name: String, args: String): String {
        val a = try { JSONObject(args) } catch (_: Exception) { JSONObject() }
        return when (name) {
            "open_app" -> "Opening ${a.optString("name")}"
            "read_screen" -> "Reading the screen"
            "tap" -> "Tapping"
            "type_text" -> "Typing"
            "scroll" -> "Scrolling"
            "press" -> "Pressing ${a.optString("button")}"
            "wait" -> "Waiting"
            "remember" -> "Remembering that"
            "run_route" -> "Replaying a saved route"
            "app_action" -> "Opening ${a.optString("target").replace('_', ' ')}"
            "recall" -> "Checking memory"
            else -> name.replace('_', ' ').replaceFirstChar { it.uppercase() }
        }
    }

    private fun messageText(item: JSONObject): String {
        val content = item.optJSONArray("content") ?: return item.optString("content")
        return (0 until content.length()).joinToString("") {
            val part = content.getJSONObject(it)
            if (part.optString("type") in setOf("output_text", "text")) part.optString("text") else ""
        }
    }

    /** Screen dumps are large and go stale; keep only the two most recent in full. */
    private fun compactOldScreens() {
        val outputs = history.filter { it.optString("type") == "function_call_output" }
        outputs.dropLast(2).forEach { item ->
            val out = item.optString("output")
            if (out.length > 600) item.put("output", out.lineSequence().first() + " (older screen omitted)")
        }
    }

    /** Keeps requests small: drop the oldest turns, never splitting a call from its output. */
    private fun trimHistory() {
        while (history.size > MAX_HISTORY_ITEMS) {
            history.removeAt(0)
            while (history.isNotEmpty() && history[0].optString("type") == "function_call_output") history.removeAt(0)
        }
    }

    private fun instructions(available: List<Tool>): String {
        val now = ZonedDateTime.now().format(DateTimeFormatter.ofPattern("EEEE d MMMM yyyy, HH:mm z"))
        // Multi-line values keep the template's indent, so trimIndent() still strips it evenly.
        val pad = "\n            "
        val memories = store.memories(limit = 40).joinToString(pad) { "- ${it.text}" }.ifBlank { "(none yet)" }
        val routes = RouteRunner.describe(store).replace("\n", pad)
        return """
            You are Android Agent, a voice assistant that acts on the user's Android phone (${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}).
            Now: $now.

            How to act:
            - Work in the background whenever possible: the user may have closed the app or locked the phone. Background tools (catch_up, send_sms, reply_to_notification, calendar, alarms, media, memory, connectors) never touch the screen. Screen steps wait for the phone to be unlocked, so use them only when there's no background way.
            - For "anything urgent?", "catch me up" or "what did I miss": call catch_up (and search Gmail for unread important mail if connected). Lead with what needs action or a reply, then anything time-sensitive today, then a one-line rest. Mention who and what, briefly.
            - To reply to a message: reply_to_notification with its reply key when there is one. For WhatsApp otherwise use whatsapp_message with the person's name (it replies through their notification when one is showing). For texts use send_sms.
            - If you need something from the user to continue, ask one short question as your answer. They can reply from the notification.
            - Prefer direct tools (set_alarm, set_timer, call, compose_sms, whatsapp_message, navigate, open_url, web_search, etc.) over screen control. They are faster and more reliable.
            - For WhatsApp messages always use find_contact then whatsapp_message. Only fall back to screen control if that fails.
            - When using screen control, don't give up after one tap: check the new screen, and if it isn't what you expected, press back and try another element.
            - For anything else, use open_app, then read the screen and use tap, type_text, scroll and press. Element ids change after every screen change, so use the ids from the latest screen text.
            - Tool results start with [verified], [dispatched], [failed] or [declined]. Dispatched means Android accepted it but the effect wasn't confirmed. If something failed, try another way once, then tell the user.
            - Risky actions (sending, calling, paying, deleting, posting, tapping Send or Buy) show the user a confirmation card automatically. Don't ask for confirmation in chat first: call the tool with the exact final content and the card asks them. A [declined] result means they said no: stop and don't retry. Pass the person's name to call and whatsapp_message so the card shows who it's for.
            - Never enter passwords, payment details or one-time codes. Ask the user to do it.
            - Save lasting facts and preferences the user shares with remember. Use recall when a request depends on something about the user.

            How to answer:
            - Your answers are spoken aloud. Keep them to one or two short sentences, in plain words, with no markdown, lists or emoji.
            - Report what you did and anything the user still needs to do.

            Saved routes (screen flows that worked before; replay with run_route when a request matches one, changing the values):
            $routes
            - For searches and profiles in Spotify, YouTube, Instagram, Telegram, X, Play Store, Amazon, Flipkart and Maps, use app_action instead of opening the app and tapping.

            Connected services: ${connectedServices(available)}
            - Use connector tools (names starting with mcp_) for email and other online services when they are connected. They are reliable and work in the background.
            - Gmail connector tools can search, read and draft email, but not send it. After drafting, tell the user the draft is in Gmail.
            - For calendar questions use calendar_events and calendar_add_event (they work on the phone's synced calendars).
            - For rides, use uber_ride. It opens Uber with the destination set; the user picks the ride and confirms the fare.
            - For "what did X say", "any new messages" or summaries of recent messages, use read_notifications first. To reply, use reply_to_notification with the key it returned.
            - For "where am I" or anything near the user, use get_location.
            - For UPI payments use upi_pay. The user picks their UPI app and enters their own PIN; never say the payment is done until they confirm it.
            - For food, use zomato to open a search. The user picks the order and pays themselves. Never place or pay for an order.
            - Google Maps, Drive, Notion, GitHub and Slack connector tools, when connected, are better than screen control for those services.

            What you know about the user:
            $memories
        """.trimIndent()
    }

    private fun connectedServices(available: List<Tool>): String =
        available.mapNotNull { t -> Regex("^\\[([^\\]]+)\\]").find(t.description)?.groupValues?.get(1)?.takeIf { t.name.startsWith("mcp_") } }
            .distinct().joinToString(", ").ifBlank { "none" }

    companion object {
        private const val TAG = "Agent"
        private const val MAX_STEPS = 25
        private const val MAX_HISTORY_ITEMS = 60
    }
}
