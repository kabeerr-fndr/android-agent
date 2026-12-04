package app.androidagent.mcp

import app.androidagent.store.ActionStatus
import app.androidagent.tools.Tool
import app.androidagent.tools.ToolResult
import org.json.JSONObject

/** Exposes the tools of every enabled, connected MCP server as function tools for the model. */
class McpTools(private val client: McpClient) {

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
}
