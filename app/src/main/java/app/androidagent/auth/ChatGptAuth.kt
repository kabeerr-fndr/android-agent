package app.androidagent.auth

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Base64
import android.util.Log
import app.androidagent.store.SecurePrefs
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import kotlin.concurrent.thread

/**
 * Sign in with ChatGPT (open-source flow): OAuth 2.0 + PKCE with a loopback redirect on 127.0.0.1.
 * See https://developers.openai.com/siwc/token-sharing-open-source/sign-in
 *
 * Also supports a plain OpenAI API key as a fallback credential.
 */
class ChatGptAuth(context: Context) {
    private val app = context.applicationContext
    private val secure = SecurePrefs(app)
    private val prefs = app.getSharedPreferences("auth", Context.MODE_PRIVATE)
    private val lock = Any()

    @Volatile private var server: ServerSocket? = null

    val isSignedIn: Boolean get() = secure.get(K_REFRESH) != null || apiKey != null

    var apiKey: String?
        get() = secure.get(K_API_KEY)?.takeIf { it.isNotBlank() }
        set(value) = secure.put(K_API_KEY, value?.trim()?.takeIf { it.isNotBlank() })

    val accountLabel: String?
        get() = when {
            secure.get(K_REFRESH) != null -> prefs.getString(K_EMAIL, null) ?: "ChatGPT account"
            apiKey != null -> "API key"
            else -> null
        }

    /** Stable, non-identifying id for this install, required by the authorize request. */
    private val hostId: String
        get() = prefs.getString(K_HOST_ID, null) ?: ("urn:uuid:" + UUID.randomUUID()).also {
            prefs.edit().putString(K_HOST_ID, it).apply()
        }

    /**
     * Starts the loopback listener and opens the authorize page in the system browser.
     * [onDone] runs on a background thread with null on success or an error message.
     */
    fun startSignIn(onDone: (String?) -> Unit) {
        stopServer()
        val verifier = randomUrlSafe(48)
        val challenge = b64url(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
        val state = randomUrlSafe(24)
        val nonce = randomUrlSafe(24)

        val socket = openLoopback() ?: return onDone("Could not open a local port for sign-in.")
        server = socket
        SignInService.start(app)
        val redirectUri = "http://127.0.0.1:${socket.localPort}/auth/callback"
        val savedClientId = prefs.getString(K_CLIENT_ID, null)

        val params = linkedMapOf(
            "response_type" to "code",
            "client_id" to (savedClientId ?: "dynamic_agent_client"),
            "redirect_uri" to redirectUri,
            "scope" to SCOPE,
            "resource" to RESOURCE,
            "state" to state,
            "nonce" to nonce,
            "code_challenge" to challenge,
            "code_challenge_method" to "S256",
            "ext_agent_host_id" to hostId,
        )
        if (savedClientId == null) params["agent_name_hint"] = "Android Agent"
        secure.get(K_ID_TOKEN)?.let { params["id_token_hint"] = it }

        thread(name = "siwc-loopback") {
            try {
                socket.soTimeout = 10 * 60 * 1000
                while (true) {
                    val client = socket.accept()
                    client.use { c ->
                        val requestLine = c.getInputStream().bufferedReader().readLine() ?: return@use
                        val target = requestLine.split(" ").getOrNull(1) ?: return@use
                        val uri = Uri.parse("http://127.0.0.1$target")
                        Log.i(TAG, "Loopback request: ${uri.path} params=${uri.queryParameterNames}")
                        if (uri.path != "/auth/callback") {
                            respond(c.getOutputStream(), 404, "Not found")
                            return@use
                        }
                        val error = uri.getQueryParameter("error")
                        val result: String? = when {
                            error != null -> "Sign-in failed: $error ${uri.getQueryParameter("error_description") ?: ""}".trim()
                            uri.getQueryParameter("state") != state -> "Sign-in failed: state mismatch."
                            else -> {
                                val issued = uri.getQueryParameter("client_id") ?: savedClientId
                                if (issued == null || issued == "dynamic_agent_client") {
                                    "Sign-in failed: no client ID was issued."
                                } else {
                                    exchangeCode(uri.getQueryParameter("code").orEmpty(), verifier, redirectUri, issued, nonce)
                                }
                            }
                        }
                        Log.i(TAG, "Sign-in result: ${result ?: "ok"}")
                        respond(c.getOutputStream(), 200, if (result == null) "Signed in. You can return to Android Agent." else result)
                        stopServer()
                        onDone(result)
                        return@thread
                    }
                }
            } catch (e: IOException) {
                Log.w(TAG, "Loopback listener stopped", e)
                if (server != null) onDone("Sign-in stopped: ${e.message}")
            } finally {
                stopServer()
            }
        }

        val url = Uri.parse(AUTHORIZE_URL).buildUpon().apply {
            params.forEach { (k, v) -> appendQueryParameter(k, v) }
        }.build()
        Log.i(TAG, "Listening on $redirectUri")
        app.startActivity(Intent(Intent.ACTION_VIEW, url).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun openLoopback(): ServerSocket? {
        for (port in listOf(1455, 1456, 1457, 0)) {
            try {
                return ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port))
                }
            } catch (_: IOException) {
            }
        }
        return null
    }

    private fun stopServer() {
        val s = server ?: return
        server = null
        try { s.close() } catch (_: IOException) {}
        SignInService.stop(app)
    }

    private fun respond(out: java.io.OutputStream, code: Int, message: String) {
        val html = """<!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1">
            |<title>Android Agent</title></head><body style="font-family:sans-serif;padding:32px">
            |<h2>${escapeHtml(message)}</h2>
            |<p><a href="intent://signed-in#Intent;scheme=androidagent;package=app.androidagent;end"
            |style="font-size:18px">Return to Android Agent</a></p></body></html>""".trimMargin()
        val body = html.toByteArray()
        val status = if (code == 200) "200 OK" else "404 Not Found"
        out.write(("HTTP/1.1 $status\r\nContent-Type: text/html; charset=utf-8\r\n" +
            "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n").toByteArray())
        out.write(body)
        out.flush()
    }

    /** Returns null on success or an error message. */
    private fun exchangeCode(code: String, verifier: String, redirectUri: String, clientId: String, nonce: String): String? {
        val (status, json) = postForm(TOKEN_URL, mapOf(
            "grant_type" to "authorization_code",
            "client_id" to clientId,
            "code" to code,
            "code_verifier" to verifier,
            "redirect_uri" to redirectUri,
            "resource" to RESOURCE,
        ))
        if (status != 200 || json == null) return "Token exchange failed ($status): ${json ?: ""}"
        val scope = json.optString("scope")
        if (!scope.split(" ").contains("chatgpt.tokens.use.direct")) {
            return "Your account did not grant ChatGPT plan usage. Plan usage needs ChatGPT Plus or Pro."
        }
        val idToken = json.optString("id_token")
        val claims = jwtClaims(idToken)
        if (claims != null && claims.optString("nonce", nonce) != nonce) return "Sign-in failed: nonce mismatch."

        synchronized(lock) {
            prefs.edit()
                .putString(K_CLIENT_ID, clientId)
                .putString(K_EMAIL, claims?.optString("email")?.takeIf { it.isNotBlank() })
                .apply()
            saveTokens(json)
            if (idToken.isNotBlank()) secure.put(K_ID_TOKEN, idToken)
        }
        return null
    }

    private fun saveTokens(json: JSONObject) {
        secure.put(K_ACCESS, json.getString("access_token"))
        json.optString("refresh_token").takeIf { it.isNotBlank() }?.let { secure.put(K_REFRESH, it) }
        val expiresIn = json.optLong("expires_in", 3600)
        prefs.edit().putLong(K_EXPIRES_AT, System.currentTimeMillis() + expiresIn * 1000).apply()
    }

    /** A bearer token for api.openai.com, refreshing the ChatGPT token when needed. */
    fun bearerToken(): String {
        synchronized(lock) {
            val refresh = secure.get(K_REFRESH)
            if (refresh == null) return apiKey ?: throw AuthException("Not signed in.")
            val access = secure.get(K_ACCESS)
            val expiresAt = prefs.getLong(K_EXPIRES_AT, 0)
            if (access != null && System.currentTimeMillis() < expiresAt - 60_000) return access

            val clientId = prefs.getString(K_CLIENT_ID, null) ?: throw AuthException("Missing client ID. Sign in again.")
            val (status, json) = postForm(TOKEN_URL, mapOf(
                "grant_type" to "refresh_token",
                "client_id" to clientId,
                "refresh_token" to refresh,
                "resource" to RESOURCE,
            ))
            if (status == 200 && json != null) {
                saveTokens(json)
                return json.getString("access_token")
            }
            val err = json?.optString("error").orEmpty()
            if (status in 400..401) {
                clearTokens()
                throw AuthException("Your ChatGPT session expired ($err). Sign in again.")
            }
            throw AuthException("Could not refresh the ChatGPT session ($status $err).")
        }
    }

    fun forceExpire() {
        prefs.edit().putLong(K_EXPIRES_AT, 0).apply()
    }

    fun signOut() {
        val refresh = secure.get(K_REFRESH)
        val clientId = prefs.getString(K_CLIENT_ID, null)
        clearTokens()
        apiKey = null
        if (refresh != null && clientId != null) {
            thread {
                try {
                    val (_, config) = get("https://auth.openai.com/.well-known/openid-configuration")
                    val endpoint = config?.optString("revocation_endpoint")?.takeIf { it.isNotBlank() } ?: return@thread
                    postForm(endpoint, mapOf(
                        "token" to refresh,
                        "token_type_hint" to "refresh_token",
                        "client_id" to clientId,
                    ))
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun clearTokens() {
        secure.put(K_ACCESS, null)
        secure.put(K_REFRESH, null)
        prefs.edit().remove(K_EXPIRES_AT).remove(K_EMAIL).apply()
    }

    class AuthException(message: String) : Exception(message)

    companion object {
        private const val TAG = "SignIn"
        const val AUTHORIZE_URL = "https://auth.openai.com/api/accounts/authorize"
        const val TOKEN_URL = "https://auth.openai.com/api/accounts/oauth/token"
        const val RESOURCE = "https://api.openai.com/v1"
        const val SCOPE = "openid profile email offline_access resource.invoke chatgpt.tokens.use.direct"

        private const val K_HOST_ID = "host_id"
        private const val K_CLIENT_ID = "client_id"
        private const val K_EMAIL = "email"
        private const val K_EXPIRES_AT = "expires_at"
        private const val K_ACCESS = "access_token"
        private const val K_REFRESH = "refresh_token"
        private const val K_ID_TOKEN = "id_token"
        private const val K_API_KEY = "api_key"

        private val random = SecureRandom()

        private fun b64url(bytes: ByteArray) =
            Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)

        private fun randomUrlSafe(n: Int) = b64url(ByteArray(n).also { random.nextBytes(it) })

        private fun escapeHtml(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

        private fun jwtClaims(jwt: String): JSONObject? = try {
            JSONObject(String(Base64.decode(jwt.split(".")[1], Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)))
        } catch (_: Exception) {
            null
        }

        fun postForm(url: String, form: Map<String, String>): Pair<Int, JSONObject?> {
            val body = form.entries.joinToString("&") {
                URLEncoder.encode(it.key, "UTF-8") + "=" + URLEncoder.encode(it.value, "UTF-8")
            }
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 20_000
                readTimeout = 30_000
                setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                setRequestProperty("Accept", "application/json")
            }
            conn.outputStream.use { it.write(body.toByteArray()) }
            return readJson(conn)
        }

        fun get(url: String): Pair<Int, JSONObject?> {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 20_000
                readTimeout = 30_000
            }
            return readJson(conn)
        }

        private fun readJson(conn: HttpURLConnection): Pair<Int, JSONObject?> {
            val status = conn.responseCode
            val text = (if (status in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
            return status to try { if (text.isBlank()) JSONObject() else JSONObject(text) } catch (_: Exception) {
                JSONObject().put("raw", text.take(500))
            }
        }
    }
}
