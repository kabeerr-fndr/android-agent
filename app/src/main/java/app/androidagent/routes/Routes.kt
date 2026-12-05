package app.androidagent.routes

import android.content.Context
import android.content.Intent
import app.androidagent.a11y.AgentAccessibilityService
import app.androidagent.confirm.ConfirmResult
import app.androidagent.confirm.Confirmations
import app.androidagent.store.ActionStatus
import app.androidagent.store.Store
import app.androidagent.tools.PhoneTools
import app.androidagent.tools.ToolResult
import org.json.JSONArray
import org.json.JSONObject

/**
 * Saved routes: screen flows that worked once (the user said "yes, it worked"), recorded with element
 * selectors instead of screen ids, so the next similar request replays them without a model call per step.
 *
 * Step formats (JSON):
 *   {"op":"open","pkg":"com.instagram.android"}
 *   {"op":"link","target":"spotify_search","query":"{query1}"}
 *   {"op":"tap","sel":{"vid":"row_send","label":"Send","cls":"Button"}}
 *   {"op":"type","sel":{...},"text":"{text1}"}
 *   {"op":"scroll","forward":true}
 *   {"op":"press","button":"back"}
 * Strings may contain {param} placeholders, filled in from run_route's values.
 */
class RouteRecorder {
    private data class Rec(val step: JSONObject, val pkg: String?)

    private val steps = mutableListOf<Rec>()
    private var pending: Rec? = null
    var usedRoute = false
        private set

    private val a11y get() = AgentAccessibilityService.instance

    /** Called before a tool runs, so selectors are captured from the screen the model saw. */
    fun before(tool: String, args: JSONObject) {
        pending = null
        val s = a11y
        val step = when (tool) {
            "open_app" -> JSONObject().put("op", "open").put("name", args.optString("name"))
            "app_action" -> JSONObject().put("op", "link").put("target", args.optString("target")).put("query", args.optString("query"))
            "tap" -> s?.selectorOf(args.optInt("id"))?.let { JSONObject().put("op", "tap").put("sel", it) }
            "type_text" -> s?.selectorOf(args.optInt("id"))?.let {
                JSONObject().put("op", "type").put("sel", it).put("text", args.optString("text"))
            }
            "scroll" -> JSONObject().put("op", "scroll").put("forward", args.optString("direction") != "up")
            "press" -> JSONObject().put("op", "press").put("button", args.optString("button"))
            "run_route" -> { usedRoute = true; null }
            else -> null
        } ?: return
        pending = Rec(step, s?.foregroundPackage)
    }

    /** Called after the tool ran. Only steps that didn't fail are kept. */
    fun after(status: ActionStatus) {
        val p = pending ?: return
        pending = null
        if (status == ActionStatus.FAILED || status == ActionStatus.DECLINED) return
        if (p.step.optString("op") == "open") {
            // Record the package that actually opened.
            a11y?.foregroundPackage?.let { p.step.put("pkg", it) }
        }
        steps += p
    }

    /**
     * Turns the recording into a route: drops detours (a tap undone by back), merges repeated typing into one
     * field, and turns typed text, search queries and tapped names from the request into parameters.
     */
    fun build(context: Context, request: String): Pair<JSONArray, JSONArray>? {
        val list = steps.map { it.step }.toMutableList()
        // A tap followed straight away by back was a wrong turn.
        var i = 0
        while (i < list.size - 1) {
            if (list[i].optString("op") == "tap" && list[i + 1].optString("op") == "press" && list[i + 1].optString("button") == "back") {
                list.removeAt(i); list.removeAt(i)
                if (i > 0) i--
            } else i++
        }
        // Keep only the last text typed into the same field.
        i = 0
        while (i < list.size - 1) {
            val a = list[i]; val b = list[i + 1]
            if (a.optString("op") == "type" && b.optString("op") == "type" &&
                a.optJSONObject("sel")?.toString() == b.optJSONObject("sel")?.toString()) list.removeAt(i) else i++
        }
        if (list.none { it.optString("op") in setOf("tap", "type") }) return null
        if (list.firstOrNull()?.optString("op") !in setOf("open", "link")) {
            val pkg = steps.firstOrNull { it.pkg != null }?.pkg ?: return null
            if (pkg == context.packageName) return null
            list.add(0, JSONObject().put("op", "open").put("pkg", pkg))
        }
        if (list.size < 2) return null

        val params = JSONArray()
        var texts = 0; var taps = 0; var queries = 0
        val req = request.lowercase()
        for (step in list) {
            when (step.optString("op")) {
                "type" -> {
                    val example = step.optString("text")
                    val name = "text${++texts}"
                    val field = step.optJSONObject("sel")?.let { it.optString("hint").ifBlank { it.optString("label") } }.orEmpty()
                    params.put(JSONObject().put("name", name).put("example", example)
                        .put("about", if (field.isNotBlank()) "text typed into \"${field.take(40)}\"" else "text typed"))
                    step.put("text", "{$name}")
                }
                "link" -> {
                    val example = step.optString("query")
                    if (example.isNotBlank()) {
                        val name = "query${++queries}"
                        params.put(JSONObject().put("name", name).put("example", example).put("about", "search or name for ${step.optString("target")}"))
                        step.put("query", "{$name}")
                    }
                }
                "tap" -> {
                    val sel = step.getJSONObject("sel")
                    val label = sel.optString("label")
                    if (label.length >= 3 && label.length <= 60 && req.contains(label.lowercase())) {
                        val name = "item${++taps}"
                        params.put(JSONObject().put("name", name).put("example", label).put("about", "item to tap by its name"))
                        sel.put("label", "{$name}")
                    }
                }
            }
        }
        return JSONArray(list) to params
    }
}

class RouteRunner(private val context: Context, private val store: Store) {

    private val a11y get() = AgentAccessibilityService.instance

    fun run(routeId: Long, values: JSONObject): ToolResult {
        val s = a11y ?: return ToolResult(ActionStatus.FAILED, PhoneTools.NO_A11Y)
        val route = store.route(routeId) ?: return ToolResult(ActionStatus.FAILED, "No saved route $routeId.")
        if (!app.androidagent.tools.BackgroundTools.awaitScreen(context)) {
            return ToolResult(ActionStatus.FAILED, app.androidagent.tools.BackgroundTools.LOCKED)
        }
        val steps = JSONArray(route.steps)
        val params = JSONArray(route.params)
        val missing = (0 until params.length()).map { params.getJSONObject(it).getString("name") }.filter { !values.has(it) }
        if (missing.isNotEmpty()) return ToolResult(ActionStatus.FAILED, "Missing values for: ${missing.joinToString()}.")
        fun fill(text: String) = Regex("\\{([a-z]+\\d+)\\}").replace(text) { m -> values.optString(m.groupValues[1], m.value) }

        for (i in 0 until steps.length()) {
            val step = steps.getJSONObject(i)
            val err = runStep(s, step, ::fill)
            if (err != null) {
                if (err != DECLINED) store.recordRouteRun(routeId, worked = false)
                return ToolResult(if (err == DECLINED) ActionStatus.DECLINED else ActionStatus.FAILED,
                    (if (err == DECLINED) "The user said no at step ${i + 1}, so the route stopped."
                    else "The route stopped at step ${i + 1} of ${steps.length()}: $err Continue with screen control from here.") +
                        "\n\nScreen now:\n" + s.readScreen())
            }
        }
        store.recordRouteRun(routeId, worked = true)
        return ToolResult(ActionStatus.VERIFIED, "Route finished (${steps.length()} steps). Check the screen to confirm the result.\n\nScreen now:\n" + s.readScreen())
    }

    /** Runs one step. Returns null on success, or what went wrong. */
    private fun runStep(s: AgentAccessibilityService, step: JSONObject, fill: (String) -> String): String? {
        when (step.optString("op")) {
            "open" -> {
                val pkg = step.optString("pkg").ifBlank { return "the route has no app to open." }
                val intent = context.packageManager.getLaunchIntentForPackage(pkg) ?: return "$pkg isn't installed."
                context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                if (!waitFor { s.foregroundPackage == pkg }) return "the app didn't open."
            }
            "link" -> {
                val r = AppLinks.open(context, step.optString("target"), fill(step.optString("query")))
                if (r.status == ActionStatus.FAILED) return r.output
            }
            "tap" -> {
                val sel = JSONObject(step.getJSONObject("sel").toString())
                sel.put("label", fill(sel.optString("label")))
                var node: android.view.accessibility.AccessibilityNodeInfo? = null
                waitFor { node = s.findBySelector(sel, editable = false); node != null }
                val n = node ?: return "couldn't find \"${sel.optString("label").ifBlank { sel.optString("vid") }}\" on screen."
                PhoneTools.riskyTap(s.labelOf(n))?.let { req ->
                    if (Confirmations.ask(req) != ConfirmResult.APPROVED) return DECLINED
                }
                if (!s.tapNode(n)) return "the tap didn't work."
            }
            "type" -> {
                val sel = JSONObject(step.getJSONObject("sel").toString())
                var node: android.view.accessibility.AccessibilityNodeInfo? = null
                waitFor { node = s.findBySelector(sel, editable = true); node != null }
                val n = node ?: return "couldn't find the text field."
                if (!s.setText(n, fill(step.optString("text")))) return "couldn't type into the text field."
            }
            "scroll" -> if (!s.scroll(null, step.optBoolean("forward", true))) return "couldn't scroll."
            "press" -> if (!s.global(step.optString("button"))) return "couldn't press ${step.optString("button")}."
            else -> return "unknown step."
        }
        s.awaitSettle(1500)
        return null
    }

    private fun waitFor(timeoutMs: Long = 5000, check: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (check()) return true
            Thread.sleep(250)
        }
        return check()
    }

    companion object {
        private const val DECLINED = "declined"

        /** The routes the model can choose from, for its instructions. */
        fun describe(store: Store, limit: Int = 12): String {
            val routes = store.routes(limit)
            if (routes.isEmpty()) return "(none yet)"
            return routes.joinToString("\n") { r ->
                val params = JSONArray(r.params)
                val p = (0 until params.length()).joinToString(", ") { i ->
                    val o = params.getJSONObject(i)
                    "${o.getString("name")} = ${o.optString("about")} (was \"${o.optString("example").take(40)}\")"
                }
                "- route ${r.id}: \"${r.request.take(90)}\" in ${r.app}" +
                    (if (p.isNotEmpty()) "; values: $p" else "") + "; worked ${r.ok} of ${r.ok + r.fail}"
            }
        }
    }
}
