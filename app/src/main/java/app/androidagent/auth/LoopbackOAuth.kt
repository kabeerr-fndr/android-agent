package app.androidagent.auth

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Base64
import android.util.Log
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.security.MessageDigest
import java.security.SecureRandom
import kotlin.concurrent.thread

/**
 * Browser-based OAuth with PKCE and a loopback redirect on 127.0.0.1, for connectors.
 * Opens the system browser, waits for the callback, and hands the code to [onCode] on a background thread.
 */
object LoopbackOAuth {
    private const val TAG = "LoopbackOAuth"
    private val random = SecureRandom()

    @Volatile private var server: ServerSocket? = null

    class Pkce(val verifier: String, val challenge: String, val state: String)

    fun pkce(): Pkce {
        val verifier = urlSafe(48)
        val challenge = b64url(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
        return Pkce(verifier, challenge, urlSafe(24))
    }

    /**
     * [buildAuthorizeUrl] receives the redirect URI and returns the authorize URL to open.
     * [onCode] receives (code, redirectUri) and returns null on success or an error message.
     * [onDone] gets the final result (null on success).
     */
    fun authorize(
        context: Context,
        pkce: Pkce,
        path: String,
        buildAuthorizeUrl: (redirectUri: String) -> Uri,
        onCode: (code: String, redirectUri: String) -> String?,
        onDone: (String?) -> Unit,
    ) {
        val app = context.applicationContext
        stop(app)
        val socket = open() ?: return onDone("Could not open a local port for sign-in.")
        server = socket
        SignInService.start(app)
        val redirectUri = "http://127.0.0.1:${socket.localPort}$path"

        thread(name = "oauth-loopback") {
            try {
                socket.soTimeout = 10 * 60 * 1000
                while (true) {
                    val client = socket.accept()
                    client.use { c ->
                        val target = c.getInputStream().bufferedReader().readLine()?.split(" ")?.getOrNull(1) ?: return@use
                        val uri = Uri.parse("http://127.0.0.1$target")
                        if (uri.path != path) {
                            respond(c.getOutputStream(), "Not found")
                            return@use
                        }
                        val error = uri.getQueryParameter("error")
                        val result = when {
                            error != null -> "Sign-in failed: $error ${uri.getQueryParameter("error_description").orEmpty()}".trim()
                            uri.getQueryParameter("state") != pkce.state -> "Sign-in failed: state mismatch."
                            else -> try {
                                onCode(uri.getQueryParameter("code").orEmpty(), redirectUri)
                            } catch (e: Exception) {
                                "Sign-in failed: ${e.message}"
                            }
                        }
                        Log.i(TAG, "Callback handled: ${result ?: "ok"}")
                        respond(c.getOutputStream(), result ?: "Connected. You can return to Android Agent.")
                        stop(app)
                        onDone(result)
                        return@thread
                    }
                }
            } catch (e: IOException) {
                if (server != null) onDone("Sign-in stopped: ${e.message}")
            } finally {
                stop(app)
            }
        }

        val url = try {
            buildAuthorizeUrl(redirectUri)
        } catch (e: Exception) {
            stop(app)
            return onDone(e.message ?: "Sign-in failed.")
        }
        app.startActivity(Intent(Intent.ACTION_VIEW, url).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun open(): ServerSocket? {
        for (port in listOf(1456, 1457, 1458, 0)) {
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

    private fun stop(context: Context) {
        val s = server ?: return
        server = null
        try { s.close() } catch (_: IOException) {}
        SignInService.stop(context)
    }

    private fun respond(out: OutputStream, message: String) {
        val safe = message.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        val body = ("<!doctype html><html><head><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">" +
            "<title>Android Agent</title></head><body style=\"font-family:sans-serif;padding:32px\"><h2>$safe</h2>" +
            "<p><a href=\"intent://connected#Intent;scheme=androidagent;package=app.androidagent;end\" style=\"font-size:18px\">" +
            "Return to Android Agent</a></p></body></html>").toByteArray()
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${body.size}\r\n" +
            "Connection: close\r\n\r\n").toByteArray())
        out.write(body)
        out.flush()
    }

    private fun b64url(bytes: ByteArray) = Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    private fun urlSafe(n: Int) = b64url(ByteArray(n).also { random.nextBytes(it) })
}
