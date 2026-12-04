package app.androidagent

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import app.androidagent.mcp.McpClient
import app.androidagent.mcp.McpPresets
import app.androidagent.mcp.McpServer
import kotlin.concurrent.thread

/** Add, connect and manage MCP connectors. */
class ConnectorsActivity : Activity() {

    private lateinit var client: McpClient
    private var status: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        client = McpClient(this)
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun render() {
        val store = client.store
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(32), dp(16), dp(16))
            setBackgroundColor(Color.WHITE)
        }
        fun text(t: String, size: Float = 14f, bold: Boolean = false, color: Int = Color.parseColor("#1F1F1F")) =
            TextView(this).apply {
                text = t
                textSize = size
                setTextColor(color)
                if (bold) setTypeface(typeface, Typeface.BOLD)
                setPadding(0, dp(4), 0, dp(4))
            }.also { col.addView(it) }
        fun button(label: String, onClick: () -> Unit) = Button(this).apply {
            text = label
            isAllCaps = false
            setOnClickListener { onClick() }
        }

        text("Connectors", 22f, bold = true)
        text("Connect online services so the agent can use them directly, without tapping through screens. " +
            "Calendar, WhatsApp and Uber work without a connector.", 13f, color = Color.GRAY)
        if (status.isNotBlank()) text(status, 13f, color = Color.parseColor("#0B57D0"))

        val servers = store.all()
        if (servers.isEmpty()) text("No connectors yet.", color = Color.GRAY)
        servers.forEach { s ->
            val connected = store.isConnected(s.id)
            text(s.name, 17f, bold = true)
            text(when {
                !connected -> "Not connected"
                !s.enabled -> "Connected, turned off"
                else -> "Connected · ${s.tools.length()} tools"
            } + "\n${s.url}", 12f, color = Color.GRAY)
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(button(if (connected) "Reconnect" else "Connect") {
                if (s.authHeader != null) askToken(s) else connect(s)
            })
            if (connected) {
                row.addView(button(if (s.enabled) "Turn off" else "Turn on") {
                    store.save(s.copy(enabled = !s.enabled)); render()
                })
                row.addView(button("Refresh") { refreshTools(s) })
            }
            row.addView(button("Remove") {
                AlertDialog.Builder(this).setMessage("Remove ${s.name}?")
                    .setPositiveButton("Remove") { _, _ -> client.disconnect(s.id); store.remove(s.id); render() }
                    .setNegativeButton("Cancel", null).show()
            })
            col.addView(row)
        }

        text("Add a connector", 17f, bold = true)
        val ids = servers.map { it.id }.toSet()
        if ("gmail" !in ids) col.addView(button("Add Gmail") { addGoogle("gmail") })
        if ("drive" !in ids) col.addView(button("Add Google Drive") { addGoogle("drive") })
        if ("maps" !in ids) col.addView(button("Add Google Maps") { askToken(McpPresets.maps()) })
        if ("notion" !in ids) col.addView(button("Add Notion") { McpPresets.notion().let { client.store.save(it); connect(it) } })
        if ("github" !in ids) col.addView(button("Add GitHub") { askToken(McpPresets.github()) })
        if ("slack" !in ids) col.addView(button("Add Slack") { addSlack() })
        text("Zomato's MCP server only accepts approved apps for now, so food orders go through the Zomato app.", 12f, color = Color.GRAY)
        col.addView(button("Add another MCP server") { addCustom() })

        setContentView(ScrollView(this).apply { addView(col) })
    }

    private fun field(hint: String, password: Boolean = false) = EditText(this).apply {
        this.hint = hint
        inputType = if (password) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
    }

    private fun form(vararg fields: EditText) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(8), dp(20), 0)
        fields.forEach { addView(it) }
    }

    /** Gmail and Drive share one Google Cloud OAuth client, so the second one reuses the first one's client. */
    private fun addGoogle(which: String) {
        val store = client.store
        val existing = store.all().firstOrNull { it.authorizeUrl == McpPresets.GOOGLE_AUTHORIZE && it.clientId != null }
        fun save(clientId: String, secret: String?) {
            val server = if (which == "drive") McpPresets.drive(clientId) else McpPresets.gmail(clientId)
            store.save(server)
            store.setClientSecret(server.id, secret)
            connect(server)
        }
        if (existing != null) {
            save(existing.clientId!!, store.clientSecret(existing.id))
            return
        }
        val id = field("OAuth client ID (…apps.googleusercontent.com)")
        val secret = field("OAuth client secret", password = true)
        val label = if (which == "drive") "Google Drive" else "Gmail"
        val can = if (which == "drive") "search and read your Drive files" else "search, read and draft email; it can't send"
        AlertDialog.Builder(this)
            .setTitle("Add $label")
            .setMessage("$label uses Google's official MCP server. It needs an OAuth client from your Google Cloud project " +
                "(type: Desktop app), with the $label API and MCP server turned on. The agent can $can.")
            .setView(form(id, secret))
            .setPositiveButton("Save and connect") { _, _ ->
                val clientId = id.text.toString().trim()
                if (clientId.isNotEmpty()) save(clientId, secret.text.toString().trim())
            }
            .setNeutralButton("Setup guide") { _, _ ->
                startActivity(Intent(Intent.ACTION_VIEW,
                    Uri.parse("https://developers.google.com/workspace/gmail/api/guides/configure-mcp-server")))
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Servers that take an API key or personal access token instead of a browser sign-in. */
    private fun askToken(server: McpServer) {
        val maps = server.id == "maps"
        val token = field(if (maps) "Google Maps API key" else "Personal access token", password = true)
        AlertDialog.Builder(this)
            .setTitle(server.name)
            .setMessage(if (maps) "Create an API key in Google Cloud with the Maps Grounding Lite API enabled. " +
                "Google bills Maps usage to that project." else
                "Create a fine-grained personal access token on GitHub (Settings > Developer settings) with the repositories and permissions you want the agent to use.")
            .setView(form(token))
            .setPositiveButton("Save and connect") { _, _ ->
                val t = token.text.toString().trim()
                if (t.isEmpty()) return@setPositiveButton
                client.store.save(server)
                client.store.setStaticToken(server.id, t)
                status = "Connecting ${server.name}…"
                render()
                client.connect(server) { error -> runOnUiThread { status = error ?: "${server.name} connected."; render() } }
            }
            .setNeutralButton("How to get one") { _, _ ->
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(if (maps)
                    "https://developers.google.com/maps/ai/grounding-lite" else "https://github.com/settings/personal-access-tokens/new")))
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun addSlack() {
        val id = field("Slack app client ID")
        val secret = field("Slack app client secret", password = true)
        AlertDialog.Builder(this)
            .setTitle("Add Slack")
            .setMessage("Slack's MCP server only works with registered Slack apps. Create one at api.slack.com/apps, " +
                "add the redirect URL http://127.0.0.1 and the MCP scopes, then paste its client ID and secret.")
            .setView(form(id, secret))
            .setPositiveButton("Save and connect") { _, _ ->
                val clientId = id.text.toString().trim()
                if (clientId.isEmpty()) return@setPositiveButton
                val server = McpPresets.slack(clientId)
                client.store.save(server)
                client.store.setClientSecret(server.id, secret.text.toString().trim())
                connect(server)
            }
            .setNeutralButton("Setup guide") { _, _ ->
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://docs.slack.dev/ai/mcp-server")))
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun addCustom() {
        val name = field("Name, e.g. Notion")
        val url = field("Server URL (https://…/mcp)")
        val clientId = field("Client ID (optional)")
        val secret = field("Client secret (optional)", password = true)
        AlertDialog.Builder(this)
            .setTitle("Add MCP server")
            .setMessage("Remote MCP servers over HTTPS. Leave the client ID empty if the server supports automatic registration.")
            .setView(form(name, url, clientId, secret))
            .setPositiveButton("Save and connect") { _, _ ->
                val u = url.text.toString().trim()
                if (!u.startsWith("https://")) { status = "The URL must start with https://"; render(); return@setPositiveButton }
                val server = McpServer(
                    id = McpServer.newId(),
                    name = name.text.toString().trim().ifEmpty { Uri.parse(u).host ?: "Connector" },
                    url = u,
                    clientId = clientId.text.toString().trim().ifEmpty { null },
                )
                client.store.save(server)
                client.store.setClientSecret(server.id, secret.text.toString().trim())
                connect(server)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun connect(server: McpServer) {
        status = "Opening ${server.name} sign-in in your browser…"
        render()
        client.connect(server) { error ->
            runOnUiThread {
                status = error ?: "${server.name} connected."
                render()
            }
        }
    }

    private fun refreshTools(server: McpServer) {
        status = "Refreshing ${server.name}…"
        render()
        thread {
            val msg = try { "${server.name}: ${client.refreshTools(server.id)} tools." } catch (e: Exception) { e.message ?: "Failed." }
            runOnUiThread { status = msg; render() }
        }
    }
}
