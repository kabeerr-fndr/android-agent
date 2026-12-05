package app.androidagent.mcp

import app.androidagent.confirm.ConfirmRequest
import app.androidagent.store.ActionStatus
import app.androidagent.tools.Tool
import app.androidagent.tools.ToolResult
import org.json.JSONObject

/** Exposes the tools of every enabled, connected MCP server as function tools for the model. */
class McpTools(private val client: McpClient) {

    /**
     * Uses the server's own hints when it gives them: read-only tools never ask, destructive ones always do.
     * Without hints, tools whose names send, delete, publish or pay ask.
     */
    private fun needsConfirmation(tool: JSONObject): Boolean {
        val hints = tool.optJSONObject("annotations")
        if (hints?.optBoolean("readOnlyHint") == true) return false
        if (hints?.optBoolean("destructiveHint") == true) return true
        return RISKY.containsMatchIn(tool.optString("name"))
    }

    private fun humanize(name: String) = name.replace(Regex("[_-]+"), " ").trim().replaceFirstChar { it.uppercase() }

    private fun summarize(args: JSONObject): String = args.keys().asSequence().joinToString("\n") { k ->
        val v = args.opt(k)?.toString().orEmpty()
        "${humanize(k)}: ${if (v.length > 300) v.take(300) + "…" else v}"
    }.ifBlank { "No details." }

    fun tools(): List<Tool> {
        val store = client.store
        return store.all().filter { it.enabled && store.isConnected(it.id) }.flatMap { server ->
            val prefix = "mcp_" + server.id.replace(Regex("[^A-Za-z0-9]"), "") + "__"
            (0 until server.tools.length()).map { i ->
                val t = server.tools.getJSONObject(i)
                val toolName = t.getString("name")
                val schema = (t.optJSONObject("inputSchema") ?: JSONObject()).let { s ->
                    JSONObject(s.toString()).apply {
                        remove("\$schema")
                        if (!has("type")) put("type", "object")
                        if (!has("properties")) put("properties", JSONObject())
                    }
                }
                Tool(
                    name = (prefix + toolName.replace(Regex("[^A-Za-z0-9_-]"), "_")).take(64),
                    description = "[${server.name}] " + t.optString("description").take(900),
                    parameters = schema,
                    confirm = if (needsConfirmation(t)) { args ->
                        ConfirmRequest("${server.name}: ${humanize(toolName)}?", summarize(args), "Go ahead")
                    } else null,
                ) { args ->
                    try {
                        val (isError, text) = client.callTool(server.id, toolName, args)
                        ToolResult(if (isError) ActionStatus.FAILED else ActionStatus.VERIFIED, text.ifBlank { "Done." })
                    } catch (e: Exception) {
                        ToolResult(ActionStatus.FAILED, "${server.name} error: ${e.message}")
                    }
                }
            }
        }
    }

    companion object {
        private val RISKY = Regex("(^|[_-])(send|delete|remove|trash|post|publish|merge|pay|transfer|invite|share|archive|close|" +
            "cancel|reply|forward|update|create_event|move|revoke|kick|ban)", RegexOption.IGNORE_CASE)
    }
}
