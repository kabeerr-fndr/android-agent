package app.androidagent.mcp

import android.content.Context
import android.net.Uri
import android.util.Log
import app.androidagent.auth.ChatGptAuth
import app.androidagent.auth.LoopbackOAuth
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger

/**
 * Minimal MCP client over Streamable HTTP (JSON-RPC 2.0), with OAuth 2.1 sign-in per server.
 * Supports discovery (RFC 9728 / RFC 8414) and dynamic client registration when the server offers them,
 * or fixed endpoints and a user-supplied client for providers like Google.
 */
class McpClient(context: Context) {
    private val app = context.applicationContext
    val store = McpServerStore(app)
    private val ids = AtomicInteger(1)
    private val sessions = mutableMapOf<String, String>()
    private val initialized = mutableSetOf<String>()

    class McpException(message: String) : Exception(message)

    // --- OAuth ---

    private data class AuthEndpoints(val authorize: String, val token: String, val register: String?, val scopes: String?)

    private fun discover(server: McpServer): AuthEndpoints {
        if (server.authorizeUrl != null && server.tokenUrl != null) {
            return AuthEndpoints(server.authorizeUrl, server.tokenUrl, null, server.scopes)
        }
        val u = Uri.parse(server.url)
        val origin = "${u.scheme}://${u.authority}"
        val prm = listOf("$origin/.well-known/oauth-protected-resource${u.path.orEmpty()}", "$origin/.well-known/oauth-protected-resource")
            .firstNotNullOfOrNull { getJson(it) }
        val issuer = prm?.optJSONArray("authorization_servers")?.optString(0)?.takeIf { it.isNotBlank() } ?: origin
        val iu = Uri.parse(issuer)
        val iOrigin = "${iu.scheme}://${iu.authority}"
        val ipath = iu.path.orEmpty().trimEnd('/')
        val meta = listOf(
            "$iOrigin/.well-known/oauth-authorization-server$ipath",
            "$iOrigin/.well-known/openid-configuration$ipath",
            "$issuer/.well-known/openid-configuration",
        ).firstNotNullOfOrNull { getJson(it) } ?: throw McpException("This server doesn't publish OAuth details. Add a client ID manually.")
        val scopes = server.scopes ?: prm?.optJSONArray("scopes_supported")?.let { arr ->
            (0 until arr.length()).joinToString(" ") { arr.getString(it) }
        }
        return AuthEndpoints(
            meta.getString("authorization_endpoint"),
            meta.getString("token_endpoint"),
            meta.optString("registration_endpoint").takeIf { it.isNotBlank() },
            scopes,
        )
    }

    private fun register(endpoint: String, redirectUri: String): String {
        val body = JSONObject()
            .put("client_name", "Android Agent")
            .put("redirect_uris", JSONArray().put(redirectUri))
            .put("grant_types", JSONArray().put("authorization_code").put("refresh_token"))
            .put("response_types", JSONArray().put("code"))
            .put("token_endpoint_auth_method", "none")
        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 20_000
            readTimeout = 30_000
            setRequestProperty("Content-Type", "application/json")
        }
        conn.outputStream.use { it.write(body.toString().toByteArray()) }
        val status = conn.responseCode
        val text = (if (status in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
        if (status !in 200..299) throw McpException("Client registration failed ($status): ${text.take(200)}")
        return JSONObject(text).getString("client_id")
    }

    /** Opens the browser to connect [server]. [onDone] gets null on success, or an error message. */
    fun connect(server: McpServer, onDone: (String?) -> Unit) {
        if (server.authHeader != null) {
            Thread {
                onDone(try { refreshTools(server.id); null } catch (e: Exception) { "Couldn't connect: ${e.message}" })
            }.start()
            return
        }
        Thread {
            val endpoints = try { discover(server) } catch (e: Exception) { return@Thread onDone(e.message) }
            val pkce = LoopbackOAuth.pkce()
            var clientId = server.clientId
            LoopbackOAuth.authorize(
                app, pkce, "/callback",
                buildAuthorizeUrl = { redirectUri ->
                    if (clientId == null) {
                        clientId = endpoints.register?.let { register(it, redirectUri) }
                            ?: throw McpException("This server needs a client ID.")
                        store.setRegisteredClientId(server.id, clientId)
                    }
                    Uri.parse(endpoints.authorize).buildUpon().apply {
                        appendQueryParameter("response_type", "code")
                        appendQueryParameter("client_id", clientId)
                        appendQueryParameter("redirect_uri", redirectUri)
                        appendQueryParameter("state", pkce.state)
                        appendQueryParameter("code_challenge", pkce.challenge)
                        appendQueryParameter("code_challenge_method", "S256")
                        endpoints.scopes?.let { appendQueryParameter("scope", it) }
                        if (server.sendResource) appendQueryParameter("resource", server.url)
                        server.extraAuthParams.forEach { (k, v) -> appendQueryParameter(k, v) }
                    }.build()
                },
                onCode = { code, redirectUri ->
                    val form = mutableMapOf(
                        "grant_type" to "authorization_code",
                        "client_id" to clientId!!,
                        "code" to code,
                        "code_verifier" to pkce.verifier,
                        "redirect_uri" to redirectUri,
                    )
                    store.clientSecret(server.id)?.let { form["client_secret"] = it }
                    if (server.sendResource) form["resource"] = server.url
                    val (status, json) = ChatGptAuth.postForm(endpoints.token, form)
                    if (status != 200 || json?.has("access_token") != true) {
                        "Token exchange failed ($status): ${json?.optString("error_description")?.ifBlank { json.optString("error") } ?: ""}"
                    } else {
                        store.saveTokens(server.id, json)
                        store.secure.put(store.key(server.id, "token_url"), endpoints.token)
                        try {
                            refreshTools(server.id)
                            null
                        } catch (e: Exception) {
                            "Connected, but listing tools failed: ${e.message}"
                        }
                    }
                },
                onDone = onDone,
            )
        }.start()
    }

    private fun bearer(server: McpServer): String? {
        val access = store.accessToken(server.id) ?: return null
        if (System.currentTimeMillis() < store.expiresAt(server.id) - 60_000) return access
        return refresh(server) ?: access
    }

    @Synchronized
    private fun refresh(server: McpServer): String? {
        val refresh = store.refreshToken(server.id) ?: return null
        val tokenUrl = server.tokenUrl ?: store.secure.get(store.key(server.id, "token_url")) ?: return null
        val clientId = server.clientId ?: store.registeredClientId(server.id) ?: return null
        val form = mutableMapOf("grant_type" to "refresh_token", "refresh_token" to refresh, "client_id" to clientId)
        store.clientSecret(server.id)?.let { form["client_secret"] = it }
        if (server.sendResource) form["resource"] = server.url
        val (status, json) = try { ChatGptAuth.postForm(tokenUrl, form) } catch (e: Exception) { return null }
        if (status != 200 || json?.has("access_token") != true) {
            Log.w(TAG, "Refresh failed for ${server.name}: $status $json")
            return null
        }
        store.saveTokens(server.id, json)
        return json.getString("access_token")
    }

    // --- JSON-RPC over Streamable HTTP ---

    private fun rpc(server: McpServer, method: String, params: JSONObject?, notification: Boolean = false, retried: Boolean = false): JSONObject? {
        val id = ids.getAndIncrement()
        val msg = JSONObject().put("jsonrpc", "2.0").put("method", method)
        if (!notification) msg.put("id", id)
        if (params != null) msg.put("params", params)

        val conn = (URL(server.url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 20_000
            readTimeout = 60_000
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Accept", "application/json, text/event-stream")
            setRequestProperty("MCP-Protocol-Version", PROTOCOL)
            if (server.authHeader != null) {
                store.staticToken(server.id)?.let { token ->
                    val value = if (server.authHeader.equals("Authorization", true) && !token.startsWith("Bearer ")) "Bearer $token" else token
                    setRequestProperty(server.authHeader, value)
                }
            } else {
                bearer(server)?.let { setRequestProperty("Authorization", "Bearer $it") }
            }
            sessions[server.id]?.let { setRequestProperty("Mcp-Session-Id", it) }
        }
        conn.outputStream.use { it.write(msg.toString().toByteArray()) }
        val status = conn.responseCode
        conn.getHeaderField("Mcp-Session-Id")?.let { sessions[server.id] = it }

        if (status == 401 && server.authHeader != null) throw McpException("${server.name} rejected the key or token.")
        if (status == 401 && !retried) {
            store.secure.put(store.key(server.id, "expires"), "0")
            if (refresh(server) != null) return rpc(server, method, params, notification, retried = true)
            throw McpException("${server.name} needs to be reconnected.")
        }
        if (status == 404 && sessions.containsKey(server.id) && !retried) {
            sessions.remove(server.id)
            initialized.remove(server.id)
            ensureInitialized(server)
            return rpc(server, method, params, notification, retried = true)
        }
        if (notification) return null
        if (status !in 200..299) {
            val text = conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
            throw McpException("${server.name} error $status: ${text.take(300)}")
        }

        val type = conn.contentType.orEmpty()
        val response: JSONObject = if (type.startsWith("text/event-stream")) {
            var found: JSONObject? = null
            conn.inputStream.bufferedReader().useLines { lines ->
                for (line in lines) {
                    if (!line.startsWith("data:")) continue
                    val obj = try { JSONObject(line.removePrefix("data:").trim()) } catch (_: Exception) { continue }
                    if (obj.optInt("id", -1) == id && (obj.has("result") || obj.has("error"))) {
                        found = obj
                        break
                    }
                }
            }
            found ?: throw McpException("${server.name} closed the stream without a response.")
        } else {
            JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
        }
        response.optJSONObject("error")?.let { throw McpException("${server.name}: ${it.optString("message")}") }
        return response.optJSONObject("result") ?: JSONObject()
    }

    @Synchronized
    private fun ensureInitialized(server: McpServer) {
        if (server.id in initialized) return
        rpc(server, "initialize", JSONObject()
            .put("protocolVersion", PROTOCOL)
            .put("capabilities", JSONObject())
            .put("clientInfo", JSONObject().put("name", "android-agent").put("version", "0.2.0")))
        rpc(server, "notifications/initialized", null, notification = true)
        initialized += server.id
    }

    /** Fetches the server's tools and caches them on the server entry. */
    fun refreshTools(serverId: String): Int {
        val server = store.get(serverId) ?: throw McpException("Unknown connector.")
        ensureInitialized(server)
        val tools = JSONArray()
        var cursor: String? = null
        do {
            val result = rpc(server, "tools/list", cursor?.let { JSONObject().put("cursor", it) }) ?: JSONObject()
            result.optJSONArray("tools")?.let { arr -> for (i in 0 until arr.length()) tools.put(arr.getJSONObject(i)) }
            cursor = result.optString("nextCursor").takeIf { it.isNotBlank() && it != "null" }
        } while (cursor != null)
        store.save(server.copy(tools = tools))
        return tools.length()
    }

    /** Calls a tool and returns (isError, text). */
    fun callTool(serverId: String, tool: String, arguments: JSONObject): Pair<Boolean, String> {
        val server = store.get(serverId) ?: throw McpException("Unknown connector.")
        ensureInitialized(server)
        val result = rpc(server, "tools/call", JSONObject().put("name", tool).put("arguments", arguments)) ?: JSONObject()
        val content = result.optJSONArray("content") ?: JSONArray()
        val text = (0 until content.length()).joinToString("\n") { i ->
            val c = content.getJSONObject(i)
            when (c.optString("type")) {
                "text" -> c.optString("text")
                "resource" -> c.optJSONObject("resource")?.optString("text").orEmpty()
                else -> "[${c.optString("type")} content]"
            }
        }.ifBlank { result.optJSONObject("structuredContent")?.toString().orEmpty() }
        return result.optBoolean("isError", false) to text.take(12_000)
    }

    fun disconnect(serverId: String) {
        listOf("access", "refresh", "expires").forEach { store.secure.put(store.key(serverId, it), null) }
        sessions.remove(serverId)
        initialized.remove(serverId)
    }

    private fun getJson(url: String): JSONObject? = try {
        val (status, json) = ChatGptAuth.get(url)
        if (status == 200 && json != null && !json.has("raw")) json else null
    } catch (_: Exception) {
        null
    }

    companion object {
        private const val TAG = "McpClient"
        private const val PROTOCOL = "2025-06-18"
    }
}
