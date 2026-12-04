package app.androidagent.llm

import android.content.Context
import app.androidagent.auth.ChatGptAuth
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Minimal streaming client for POST /v1/responses.
 *
 * The Sign in with ChatGPT route rejects some request fields and documents the tool format only loosely,
 * so the client adapts: when the server names an unsupported field it drops that field and retries, and if
 * plain function tools are rejected it switches to grouping them in a namespace. The working shape is saved.
 */
class ResponsesClient(context: Context, private val auth: ChatGptAuth) {
    private val prefs = context.applicationContext.getSharedPreferences("llm", Context.MODE_PRIVATE)

    class Result(val outputItems: List<JSONObject>, val text: String)

    class ApiException(message: String, val code: String? = null) : Exception(message)

    var model: String?
        get() = prefs.getString("model", null)
        set(value) = prefs.edit().putString("model", value).apply()

    private var useNamespace: Boolean
        get() = prefs.getBoolean("tools_namespace", false)
        set(value) = prefs.edit().putBoolean("tools_namespace", value).apply()

    private var droppedFields: Set<String>
        get() = prefs.getStringSet("dropped_fields", emptySet()) ?: emptySet()
        set(value) = prefs.edit().putStringSet("dropped_fields", value).apply()

    /** Models available to this account, best first. */
    fun listModels(): List<String> {
        val conn = open("https://api.openai.com/v1/models", "GET")
        val status = conn.responseCode
        val body = (if (status in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
        if (status !in 200..299) throw ApiException("Model list failed ($status): ${body.take(300)}")
        val json = JSONObject(body)
        json.optJSONArray("models")?.let { arr ->
            return (0 until arr.length()).map { arr.getJSONObject(it) }
                .filter { it.optString("visibility", "list") == "list" }
                .map { it.getString("slug") }
        }
        val data = json.optJSONArray("data") ?: return emptyList()
        val skip = listOf("audio", "realtime", "image", "tts", "transcribe", "embedding", "search", "moderation", "instruct")
        return (0 until data.length()).map { data.getJSONObject(it).getString("id") }
            .filter { id -> id.startsWith("gpt-") && skip.none { id.contains(it) } }
            .sortedDescending()
    }

    fun ensureModel(): String {
        model?.let { return it }
        val first = listModels().firstOrNull() ?: throw ApiException("No models are available to this account.")
        model = first
        return first
    }

    fun create(
        instructions: String,
        input: JSONArray,
        tools: List<JSONObject>,
        onTextDelta: (String) -> Unit = {},
    ): Result {
        var attempts = 0
        while (true) {
            attempts++
            val body = buildBody(instructions, input, tools)
            try {
                return stream(body, onTextDelta)
            } catch (e: ApiException) {
                if (attempts >= 4) throw e
                val param = e.code?.substringAfter("param=", "")?.takeIf { it.isNotBlank() }
                when {
                    param != null && param.startsWith("tools") && !useNamespace -> useNamespace = true
                    param != null && param in OPTIONAL_FIELDS -> droppedFields = droppedFields + param
                    e.code?.startsWith("auth") == true -> auth.forceExpire()
                    else -> throw e
                }
            }
        }
    }

    private fun buildBody(instructions: String, input: JSONArray, tools: List<JSONObject>): JSONObject {
        val body = JSONObject()
            .put("model", ensureModel())
            .put("instructions", instructions)
            .put("input", input)
            .put("store", false)
            .put("stream", true)
        if (tools.isNotEmpty()) {
            if (useNamespace) {
                body.put("tools", JSONArray().put(JSONObject()
                    .put("type", "namespace")
                    .put("name", "phone")
                    .put("description", "Tools that act on the user's Android phone.")
                    .put("tools", JSONArray(tools))))
            } else {
                body.put("tools", JSONArray(tools))
            }
        }
        val dropped = droppedFields
        if ("parallel_tool_calls" !in dropped) body.put("parallel_tool_calls", false)
        if ("reasoning" !in dropped) body.put("reasoning", JSONObject().put("effort", "low"))
        return body
    }

    private fun open(url: String, method: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 20_000
            readTimeout = 120_000
            setRequestProperty("Authorization", "Bearer ${auth.bearerToken()}")
            setRequestProperty("Accept", if (method == "POST") "text/event-stream" else "application/json")
        }

    private fun stream(body: JSONObject, onTextDelta: (String) -> Unit): Result {
        val conn = open("https://api.openai.com/v1/responses", "POST").apply {
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
        }
        conn.outputStream.use { it.write(body.toString().toByteArray()) }
        val status = conn.responseCode
        if (status !in 200..299) {
            val text = conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
            throw errorFrom(status, text)
        }

        val items = mutableListOf<JSONObject>()
        val text = StringBuilder()
        var completed: JSONObject? = null
        conn.inputStream.bufferedReader().useLines { lines ->
            for (line in lines) {
                if (!line.startsWith("data:")) continue
                val data = line.removePrefix("data:").trim()
                if (data.isEmpty() || data == "[DONE]") continue
                val event = try { JSONObject(data) } catch (_: Exception) { continue }
                when (event.optString("type")) {
                    "response.output_text.delta" -> {
                        val d = event.optString("delta")
                        text.append(d)
                        onTextDelta(d)
                    }
                    "response.output_item.done" -> event.optJSONObject("item")?.let { items += it }
                    "response.completed" -> completed = event.optJSONObject("response") ?: JSONObject()
                    "response.failed", "response.incomplete" -> {
                        val err = event.optJSONObject("response")?.optJSONObject("error")
                            ?: event.optJSONObject("response")?.optJSONObject("incomplete_details")
                        throw ApiException(
                            "Request ${event.optString("type").substringAfter('.')}: ${err?.optString("message") ?: err}",
                            err?.let { codeOf(it) },
                        )
                    }
                    "error" -> {
                        val err = event.optJSONObject("error") ?: event
                        throw ApiException("Error: ${err.optString("message")}", codeOf(err))
                    }
                }
            }
        }
        val done = completed ?: throw ApiException("The response ended before it completed.")
        val output = done.optJSONArray("output")
        val finalItems = if (output != null && output.length() > 0) {
            (0 until output.length()).map { output.getJSONObject(it) }
        } else {
            items
        }
        return Result(finalItems, text.toString())
    }

    private fun codeOf(err: JSONObject): String? {
        val code = err.optString("code").takeIf { it.isNotBlank() && it != "null" }
        val param = err.optString("param").takeIf { it.isNotBlank() && it != "null" }
        return listOfNotNull(code, param?.let { "param=$it" }).joinToString(" ").ifBlank { null }
    }

    private fun errorFrom(status: Int, text: String): ApiException {
        val json = try { JSONObject(text) } catch (_: Exception) { null }
        val err = json?.optJSONObject("error")
        val message = err?.optString("message") ?: json?.optString("detail") ?: text.take(300)
        val code = err?.let { codeOf(it) }
        val friendly = when {
            code?.contains("usage_limit_exceeded") == true ->
                "Your ChatGPT plan usage limit is reached. Check ChatGPT Settings > Usage."
            code?.contains("user_not_eligible") == true ->
                "This ChatGPT account can't use its plan here. Plan usage needs ChatGPT Plus or Pro."
            status == 401 -> "Not authorized ($message)."
            else -> "API error $status: $message"
        }
        return ApiException(friendly, if (status == 401) "auth" else code)
    }

    companion object {
        private val OPTIONAL_FIELDS = setOf("reasoning", "parallel_tool_calls", "reasoning.effort")
    }
}
