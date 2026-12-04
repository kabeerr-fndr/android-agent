package app.androidagent.mcp

import android.content.Context
import app.androidagent.store.SecurePrefs
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** A remote MCP server the user has added. Secrets (client secret, tokens) live in [SecurePrefs], not here. */
data class McpServer(
    val id: String,
    val name: String,
    val url: String,
    val clientId: String? = null,
    val scopes: String? = null,
    /** Fixed OAuth endpoints, for providers without discovery or dynamic registration (Google). */
    val authorizeUrl: String? = null,
    val tokenUrl: String? = null,
    /** Extra authorize parameters, e.g. access_type=offline for Google. */
    val extraAuthParams: Map<String, String> = emptyMap(),
    /** Send the RFC 8707 resource parameter. Google rejects unknown resources, so presets can turn it off. */
    val sendResource: Boolean = true,
    /** Header for API-key or personal-token servers (no OAuth), e.g. "X-Goog-Api-Key" or "Authorization". */
    val authHeader: String? = null,
    val enabled: Boolean = true,
    /** Cached tools/list result. */
    val tools: JSONArray = JSONArray(),
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("name", name).put("url", url)
        .put("clientId", clientId).put("scopes", scopes)
        .put("authorizeUrl", authorizeUrl).put("tokenUrl", tokenUrl)
        .put("extraAuthParams", JSONObject(extraAuthParams))
        .put("sendResource", sendResource).put("authHeader", authHeader).put("enabled", enabled)
        .put("tools", tools)

    companion object {
        fun fromJson(j: JSONObject): McpServer {
            val extra = j.optJSONObject("extraAuthParams") ?: JSONObject()
            return McpServer(
                id = j.getString("id"),
                name = j.getString("name"),
                url = j.getString("url"),
                clientId = j.optString("clientId").takeIf { it.isNotBlank() && it != "null" },
                scopes = j.optString("scopes").takeIf { it.isNotBlank() && it != "null" },
                authorizeUrl = j.optString("authorizeUrl").takeIf { it.isNotBlank() && it != "null" },
                tokenUrl = j.optString("tokenUrl").takeIf { it.isNotBlank() && it != "null" },
                extraAuthParams = extra.keys().asSequence().associateWith { extra.getString(it) },
                sendResource = j.optBoolean("sendResource", true),
                authHeader = j.optString("authHeader").takeIf { it.isNotBlank() && it != "null" },
                enabled = j.optBoolean("enabled", true),
                tools = j.optJSONArray("tools") ?: JSONArray(),
            )
        }

        fun newId(): String = UUID.randomUUID().toString().take(8)
    }
}

class McpServerStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("mcp", Context.MODE_PRIVATE)
    val secure = SecurePrefs(context.applicationContext)

    @Synchronized
    fun all(): List<McpServer> {
        val arr = JSONArray(prefs.getString("servers", "[]"))
        return (0 until arr.length()).map { McpServer.fromJson(arr.getJSONObject(it)) }
    }

    @Synchronized
    fun save(server: McpServer) {
        val list = all().filter { it.id != server.id } + server
        prefs.edit().putString("servers", JSONArray(list.map { it.toJson() }).toString()).apply()
    }

    @Synchronized
    fun remove(id: String) {
        prefs.edit().putString("servers", JSONArray(all().filter { it.id != id }.map { it.toJson() }).toString()).apply()
        listOf("secret", "access", "refresh", "expires", "client", "token", "token_url").forEach { secure.put(key(id, it), null) }
    }

    fun get(id: String): McpServer? = all().firstOrNull { it.id == id }

    fun key(id: String, what: String) = "mcp_${id}_$what"

    fun clientSecret(id: String): String? = secure.get(key(id, "secret"))
    fun setClientSecret(id: String, value: String?) = secure.put(key(id, "secret"), value?.takeIf { it.isNotBlank() })

    /** Client id issued through dynamic registration, when the server supports it. */
    fun registeredClientId(id: String): String? = secure.get(key(id, "client"))
    fun setRegisteredClientId(id: String, value: String?) = secure.put(key(id, "client"), value)

    fun accessToken(id: String): String? = secure.get(key(id, "access"))
    fun refreshToken(id: String): String? = secure.get(key(id, "refresh"))
    fun expiresAt(id: String): Long = secure.get(key(id, "expires"))?.toLongOrNull() ?: 0

    fun saveTokens(id: String, json: JSONObject) {
        secure.put(key(id, "access"), json.getString("access_token"))
        json.optString("refresh_token").takeIf { it.isNotBlank() }?.let { secure.put(key(id, "refresh"), it) }
        val expiresIn = json.optLong("expires_in", 3600)
        secure.put(key(id, "expires"), (System.currentTimeMillis() + expiresIn * 1000).toString())
    }

    /** API key or personal token for [McpServer.authHeader] servers. */
    fun staticToken(id: String): String? = secure.get(key(id, "token"))
    fun setStaticToken(id: String, value: String?) = secure.put(key(id, "token"), value?.takeIf { it.isNotBlank() })

    fun isConnected(id: String): Boolean = accessToken(id) != null || staticToken(id) != null
}

object McpPresets {
    const val GOOGLE_AUTHORIZE = "https://accounts.google.com/o/oauth2/v2/auth"
    const val GOOGLE_TOKEN = "https://oauth2.googleapis.com/token"

    private const val GMAIL_SCOPES =
        "https://www.googleapis.com/auth/gmail.readonly https://www.googleapis.com/auth/gmail.compose"
    private const val DRIVE_SCOPES =
        "https://www.googleapis.com/auth/drive.readonly https://www.googleapis.com/auth/drive.file"

    private fun google(id: String, name: String, url: String, clientId: String, scopes: String) = McpServer(
        id = id, name = name, url = url, clientId = clientId, scopes = scopes,
        authorizeUrl = GOOGLE_AUTHORIZE, tokenUrl = GOOGLE_TOKEN,
        extraAuthParams = mapOf("access_type" to "offline", "prompt" to "consent"),
        sendResource = false,
    )

    /** Google's official Gmail MCP server. Needs the user's own Google Cloud OAuth client (Desktop app type). */
    fun gmail(clientId: String) = google("gmail", "Gmail", "https://gmailmcp.googleapis.com/mcp/v1", clientId, GMAIL_SCOPES)

    /** Google's official Drive MCP server, on the same Google Cloud OAuth client as Gmail. */
    fun drive(clientId: String) = google("drive", "Google Drive", "https://drivemcp.googleapis.com/mcp/v1", clientId, DRIVE_SCOPES)

    /** Google Maps Grounding Lite: places, routes and weather. Uses an API key with billing enabled. */
    fun maps() = McpServer(id = "maps", name = "Google Maps", url = "https://mapstools.googleapis.com/mcp",
        authHeader = "X-Goog-Api-Key", sendResource = false)

    /** Notion's hosted MCP server. Signs in through Notion with automatic client registration. */
    fun notion() = McpServer(id = "notion", name = "Notion", url = "https://mcp.notion.com/mcp")

    /** GitHub's hosted MCP server, with a personal access token. */
    fun github() = McpServer(id = "github", name = "GitHub", url = "https://api.githubcopilot.com/mcp/",
        authHeader = "Authorization", sendResource = false)

    /** Slack's hosted MCP server. Slack only accepts pre-registered apps, so it needs a Slack app's client ID and secret. */
    fun slack(clientId: String) = McpServer(id = "slack", name = "Slack", url = "https://mcp.slack.com/mcp", clientId = clientId)
}
