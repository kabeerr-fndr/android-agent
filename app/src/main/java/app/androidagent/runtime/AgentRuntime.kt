package app.androidagent.runtime

import android.app.KeyguardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import app.androidagent.a11y.AgentAccessibilityService
import app.androidagent.agent.Agent
import app.androidagent.auth.ChatGptAuth
import app.androidagent.confirm.Confirmations
import app.androidagent.llm.ResponsesClient
import app.androidagent.mcp.McpClient
import app.androidagent.mcp.McpTools
import app.androidagent.routes.AppLinks
import app.androidagent.routes.RouteTools
import app.androidagent.store.Store
import app.androidagent.tools.BackgroundTools
import app.androidagent.tools.PhoneTools
import app.androidagent.widget.AgentWidget

/**
 * The agent, owned by the app rather than a screen. Requests run inside [AgentService], so they keep going
 * when the app is closed or the phone is locked. Screens and the widget observe it; when nobody is looking,
 * results, questions and confirmations arrive as notifications.
 */
class AgentRuntime private constructor(context: Context) {

    interface Observer {
        fun onStart(request: String, fromVoice: Boolean) {}
        fun onStep(text: String) {}
        fun onAnswer(taskId: String?, text: String, fromVoice: Boolean) {}
        fun onError(taskId: String?, text: String) {}
    }

    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    val store: Store = Store.get(app)
    val auth = ChatGptAuth(app)
    val llm = ResponsesClient(app, auth)
    val agent: Agent

    private val observers = mutableListOf<Observer>()

    @Volatile var busy = false
        private set
    @Volatile var status: String = ""
        private set
    @Volatile private var current: String? = null

    /** Set by the main screen while it's on screen. */
    @Volatile var uiVisible = false

    init {
        val phoneTools = PhoneTools(app, store)
        val background = BackgroundTools(app, store)
        val mcpTools = McpTools(McpClient(app))
        val fastTools = listOf(AppLinks.tool(app), RouteTools.tool(app, store))
        agent = Agent(llm, { background.all + phoneTools.all + fastTools + mcpTools.tools() }, store)
        Confirmations.notifications = NotificationConfirmHost(app)
        Confirmations.userLooking = ::userLooking
    }

    fun addObserver(o: Observer) = synchronized(observers) { if (o !in observers) observers += o }
    fun removeObserver(o: Observer) = synchronized(observers) { observers -= o }
    private fun each(block: (Observer) -> Unit) {
        val list = synchronized(observers) { observers.toList() }
        main.post { list.forEach(block) }
    }

    /** True when the screen is on and unlocked, so an on-screen card can be seen. */
    fun userLooking(): Boolean {
        val pm = app.getSystemService(PowerManager::class.java)
        val km = app.getSystemService(KeyguardManager::class.java)
        return pm.isInteractive && !km.isKeyguardLocked
    }

    /**
     * Runs a request in the background. Returns false if one is already running or the user isn't signed in.
     * [fromVoice]: answer and confirm by voice when the user is looking.
     */
    @Synchronized
    fun submit(request: String, fromVoice: Boolean = false): Boolean {
        if (busy) return false
        if (!auth.isSignedIn) {
            Notifier.result(app, request, "Sign in to Android Agent first.")
            return false
        }
        busy = true
        agent.prepare()
        current = request
        status = "Thinking"
        Confirmations.voiceEnabled = fromVoice
        AgentService.start(app, request)
        each { it.onStart(request, fromVoice) }
        AgentWidget.update(app)
        Thread({ run(request, fromVoice) }, "agent").start()
        return true
    }

    private fun run(request: String, fromVoice: Boolean) {
        agent.run(request, object : Agent.Listener {
            override fun onStep(text: String) {
                status = text
                AgentService.update(app, request, text)
                AgentWidget.update(app)
                each { it.onStep(text) }
                if (!uiVisible) main.post {
                    AgentAccessibilityService.instance?.overlay?.let { o ->
                        if (userLooking()) o.showStatus(text) { stop() }
                    }
                }
            }

            override fun onAnswer(text: String) = finish(text, error = false)
            override fun onError(text: String) = finish(text, error = true)

            private fun finish(text: String, error: Boolean) {
                val taskId = agent.lastTaskId
                synchronized(this@AgentRuntime) {
                    busy = false
                    current = null
                    status = ""
                    AgentService.stop(app)
                }
                main.post { AgentAccessibilityService.instance?.overlay?.hideStatus() }
                if (CATCH_UP_REQUEST == request && !error) {
                    app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                        .putString("briefing", text).putLong("briefing_at", System.currentTimeMillis()).apply()
                }
                app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .putString("last_request", request).putString("last_answer", text).apply()
                AgentWidget.update(app)
                // Nobody's looking at the app: the answer (or the agent's question) comes as a notification you can reply to.
                if (!uiVisible || !userLooking()) Notifier.result(app, request, text)
                if (error) each { it.onError(taskId, text) } else each { it.onAnswer(taskId, text, fromVoice) }
            }
        })
    }

    fun stop() {
        agent.stop()
        status = "Stopping"
        AgentWidget.update(app)
    }

    fun currentRequest(): String? = current

    companion object {
        const val PREFS = "runtime"
        const val CATCH_UP_REQUEST = "Anything urgent? Catch me up."

        @Volatile private var instance: AgentRuntime? = null
        fun get(context: Context): AgentRuntime =
            instance ?: synchronized(this) { instance ?: AgentRuntime(context).also { instance = it } }
    }
}
