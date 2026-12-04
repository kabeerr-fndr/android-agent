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
            row.addView(button(if (connected) "Reconnect" else "Connect") { connect(s) })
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
        if (servers.none { it.id == "gmail" }) col.addView(button("Add Gmail") { addGmail() })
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

    private fun addGmail() {
        val id = field("OAuth client ID (…apps.googleusercontent.com)")
        val secret = field("OAuth client secret", password = true)
        AlertDialog.Builder(this)
            .setTitle("Add Gmail")
            .setMessage("Gmail uses Google's official MCP server. It needs an OAuth client from your Google Cloud project " +
                "(type: Desktop app). The agent can search, read and draft email; it can't send.")
            .setView(form(id, secret))
            .setPositiveButton("Save and connect") { _, _ ->
                val clientId = id.text.toString().trim()
                if (clientId.isEmpty()) return@setPositiveButton
                val server = McpPresets.gmail(clientId)
                client.store.save(server)
                client.store.setClientSecret(server.id, secret.text.toString().trim())
                connect(server)
            }
            .setNeutralButton("Setup guide") { _, _ ->
                startActivity(Intent(Intent.ACTION_VIEW,
                    Uri.parse("https://developers.google.com/workspace/gmail/api/guides/configure-mcp-server")))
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
