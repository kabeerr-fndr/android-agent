package app.androidagent

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.NotificationManager
import android.app.role.RoleManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import app.androidagent.a11y.AgentAccessibilityService
import app.androidagent.confirm.ConfirmHost
import app.androidagent.confirm.ConfirmRequest
import app.androidagent.confirm.ConfirmVoice
import app.androidagent.confirm.Confirmations
import app.androidagent.agent.Agent
import app.androidagent.auth.ChatGptAuth
import app.androidagent.llm.ResponsesClient
import app.androidagent.notify.NotificationReader
import app.androidagent.runtime.AgentRuntime
import app.androidagent.store.Store
import app.androidagent.voice.Voice
import app.androidagent.voice.VoiceSessionService
import app.androidagent.voice.WhisperEngine
import kotlin.concurrent.thread

class MainActivity : Activity() {

    private lateinit var runtime: AgentRuntime
    private lateinit var auth: ChatGptAuth
    private lateinit var llm: ResponsesClient
    private lateinit var agent: Agent
    private lateinit var voice: Voice
    private lateinit var store: Store

    private lateinit var accountView: TextView
    private lateinit var setupBox: LinearLayout
    private lateinit var transcript: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var input: EditText
    private lateinit var micButton: Button
    private lateinit var stopButton: Button
    private lateinit var statusView: TextView

    private val busy: Boolean get() = runtime.busy
    /** The request this screen just sent, so its bubble isn't added twice when the run starts. */
    private var localRequest: String? = null

    /** Mirrors runs from anywhere (this screen, a notification reply, the widget) into the transcript. */
    private val observer = object : AgentRuntime.Observer {
        override fun onStart(request: String, fromVoice: Boolean) {
            if (request != localRequest) addBubble(request, fromUser = true)
            localRequest = null
            showBusy()
        }

        override fun onStep(text: String) {
            setStatus(text)
            addBubble(text, system = true)
        }

        override fun onAnswer(taskId: String?, text: String, fromVoice: Boolean) {
            finishRun()
            addBubble(text)
            taskId?.let { addFeedback(it) }
            if (fromVoice && voiceTurn) speakAnswer(text) else endVoiceSession()
        }

        override fun onError(taskId: String?, text: String) {
            finishRun()
            addBubble(text, system = true)
            taskId?.let { addFeedback(it) }
            endVoiceSession()
            refreshSetup()
        }
    }
    private var speakReplies = true
    /** After a spoken reply, listen again without a tap, until the user goes quiet. */
    private var handsFree = false
    /** The current conversation turn started by voice: answer by voice, confirm by voice. */
    private var voiceTurn = false
    private var visible = false
    private val prefs by lazy { getSharedPreferences("settings", MODE_PRIVATE) }

    /** Fallback confirmation dialog, used while this screen is open and screen control is off. */
    private val dialogHost = object : ConfirmHost {
        override fun show(request: ConfirmRequest, answer: (Boolean) -> Unit, dismiss: ConfirmHost.Handle) {
            var answered = false
            val dialog = AlertDialog.Builder(this@MainActivity)
                .setTitle(request.title)
                .setMessage(request.details)
                .setPositiveButton(request.action) { _, _ -> if (!answered) { answered = true; answer(true) } }
                .setNegativeButton("Cancel") { _, _ -> if (!answered) { answered = true; answer(false) } }
                .setOnCancelListener { if (!answered) { answered = true; answer(false) } }
                .show()
            dismiss.onDismiss = { answered = true; dialog.dismiss() }
        }
    }

    /** Speaks the confirmation question and listens for yes or no, asking once more if the answer is unclear. */
    private val confirmVoice = object : ConfirmVoice {
        override fun ask(question: String, heard: (Boolean) -> Unit) {
            voice.stopListening()
            voice.speak(question) { listenForAnswer(heard, triesLeft = 2) }
        }

        private fun listenForAnswer(heard: (Boolean) -> Unit, triesLeft: Int) {
            voice.listen(object : Voice.Listener {
                override fun onPartial(text: String) = Unit
                override fun onFinal(text: String) {
                    val yes = Confirmations.parseYesNo(text)
                    when {
                        yes != null -> heard(yes)
                        triesLeft > 1 -> voice.speak("Sorry, yes or no?") { listenForAnswer(heard, triesLeft - 1) }
                    }
                }
                override fun onListenError(message: String) {
                    if (triesLeft > 1) listenForAnswer(heard, triesLeft - 1)
                }
            })
        }

        override fun stop() {
            voice.stopSpeaking()
            voice.stopListening()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        runtime = AgentRuntime.get(this)
        store = runtime.store
        auth = runtime.auth
        llm = runtime.llm
        agent = runtime.agent
        voice = Voice(this)
        speakReplies = prefs.getBoolean("speak_replies", true)
        handsFree = prefs.getBoolean("hands_free", false)
        voice.useWhisper = prefs.getBoolean("whisper", false)
        voice.interruptByVoice = prefs.getBoolean("interrupt_by_voice", false)
        if (voice.usingWhisper) WhisperEngine.warmUp(applicationContext)
        Confirmations.voice = confirmVoice
        buildUi()
        runtime.addObserver(observer)
        if (runtime.busy) showBusy()
        requestBasicPermissions()
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        visible = true
        runtime.uiVisible = true
        Confirmations.register(dialogHost)
        AgentAccessibilityService.instance?.overlay?.hideStatus()
        refreshSetup()
    }

    override fun onPause() {
        visible = false
        runtime.uiVisible = false
        Confirmations.unregister(dialogHost)
        super.onPause()
    }

    override fun onDestroy() {
        runtime.removeObserver(observer)
        if (Confirmations.voice === confirmVoice) Confirmations.voice = null
        AgentAccessibilityService.instance?.overlay?.hideStatus()
        VoiceSessionService.stop(this)
        voice.shutdown()
        super.onDestroy()
    }

    private fun handleIntent(intent: Intent?) {
        val wantsListen = intent?.getBooleanExtra(EXTRA_LISTEN, false) == true || intent?.action == Intent.ACTION_ASSIST
        if (wantsListen && auth.isSignedIn) micButton.post { startListening() }
    }

    // --- UI ---

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun pill(color: Int, radius: Int = 22) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }

    private fun button(label: String, primary: Boolean = false, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 15f
        setTextColor(if (primary) Color.WHITE else Color.parseColor("#1F1F1F"))
        background = pill(if (primary) Color.parseColor("#1F1F1F") else Color.parseColor("#ECECEC"))
        setPadding(dp(16), dp(8), dp(16), dp(8))
        setOnClickListener { onClick() }
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
            setPadding(dp(16), dp(36), dp(16), dp(16))
            fitsSystemWindows = true
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(this).apply {
            text = getString(R.string.app_name)
            textSize = 22f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.parseColor("#1F1F1F"))
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        accountView = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.GRAY)
        }
        header.addView(accountView)
        root.addView(header)

        val nav = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun navButton(label: String, onClick: () -> Unit) = button(label, onClick = onClick).also {
            nav.addView(it, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { marginEnd = dp(8) })
        }
        navButton("Reliability") { startActivity(Intent(this, StatsActivity::class.java)) }
        navButton("Connectors") { startActivity(Intent(this, ConnectorsActivity::class.java)) }
        navButton("Memory") { startActivity(Intent(this, MemoryActivity::class.java)) }
        navButton("New chat") { agent.reset(); transcript.removeAllViews(); addBubble("New conversation.", system = true) }
        navButton("Settings") { showSettings() }
        root.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(nav) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })

        setupBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = pill(Color.parseColor("#F4F4F4"), 16)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        root.addView(setupBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dp(12) })

        transcript = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll = ScrollView(this).apply { addView(transcript) }
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(8) })

        statusView = TextView(this).apply {
            textSize = 13f
            setTextColor(Color.GRAY)
            gravity = Gravity.CENTER
        }
        root.addView(statusView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val inputRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        input = EditText(this).apply {
            hint = "Type a request"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = EditorInfo.IME_ACTION_SEND
            setSingleLine()
            setOnEditorActionListener { _, id, _ ->
                if (id == EditorInfo.IME_ACTION_SEND) { submitTyped(); true } else false
            }
        }
        inputRow.addView(input, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        inputRow.addView(button("Send") { submitTyped() })
        root.addView(inputRow)

        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        micButton = button("Tap to talk", primary = true) { toggleListening() }.apply {
            textSize = 18f
            minHeight = dp(64)
        }
        stopButton = button("Stop") { stopEverything() }.apply { visibility = View.GONE }
        controls.addView(micButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        controls.addView(stopButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { marginStart = dp(8) })
        root.addView(controls, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dp(8) })

        setContentView(root)
    }

    private fun refreshSetup() {
        accountView.text = auth.accountLabel ?: "Not signed in"
        setupBox.removeAllViews()
        fun row(text: String, action: String, onClick: () -> Unit) {
            setupBox.addView(TextView(this).apply {
                this.text = text
                textSize = 14f
                setTextColor(Color.parseColor("#1F1F1F"))
            })
            setupBox.addView(button(action, primary = true, onClick = onClick),
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { topMargin = dp(6); bottomMargin = dp(10) })
        }
        if (!auth.isSignedIn) {
            row("Sign in with your ChatGPT Plus or Pro account. Requests use your plan, not API billing.",
                "Sign in with ChatGPT") { signIn() }
            setupBox.addView(button("Use an OpenAI API key instead") { askApiKey() })
        }
        if (AgentAccessibilityService.instance == null) {
            row("Turn on screen control so the agent can tap and type in other apps. " +
                "If Android says the setting is restricted: open App info for Android Agent, tap the menu, then 'Allow restricted settings'.",
                "Open Accessibility settings") { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        }
        val nm = getSystemService(NotificationManager::class.java)
        if (!nm.isNotificationListenerAccessGranted(ComponentName(this, NotificationReader::class.java))) {
            row("Optional: let the agent read and reply to your notifications (WhatsApp, SMS, Slack). " +
                "They stay on this phone for 7 days.",
                "Open notification access") { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
        }
        if (!isDefaultAssistant()) {
            row("Optional: make Android Agent your default assistant to open it with a long press of the power button.",
                "Open default apps") { startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)) }
        }
        setupBox.visibility = if (setupBox.childCount == 0) View.GONE else View.VISIBLE
        if (transcript.childCount == 0 && auth.isSignedIn) {
            addBubble("Ask me to do something on your phone, like \"set a timer for 10 minutes\" or \"open Spotify and play my liked songs\".", system = true)
        }
    }

    private fun isDefaultAssistant(): Boolean {
        val rm = getSystemService(RoleManager::class.java)
        if (rm.isRoleAvailable(RoleManager.ROLE_ASSISTANT) && rm.isRoleHeld(RoleManager.ROLE_ASSISTANT)) return true
        val current = Settings.Secure.getString(contentResolver, "voice_interaction_service") ?: return false
        return ComponentName.unflattenFromString(current)?.packageName == packageName
    }

    private fun addBubble(text: String, fromUser: Boolean = false, system: Boolean = false): TextView {
        val tv = TextView(this).apply {
            this.text = text
            textSize = if (system) 13f else 16f
            setTextColor(when {
                fromUser -> Color.WHITE
                system -> Color.GRAY
                else -> Color.parseColor("#1F1F1F")
            })
            if (!system) {
                background = pill(if (fromUser) Color.parseColor("#1F1F1F") else Color.parseColor("#F0F0F0"), 16)
                setPadding(dp(14), dp(10), dp(14), dp(10))
            }
            setTextIsSelectable(true)
        }
        transcript.addView(tv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(6)
            gravity = if (fromUser) Gravity.END else Gravity.START
        })
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
        return tv
    }

    private fun addFeedback(taskId: String) {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val label = TextView(this).apply {
            text = "Did it work?"
            textSize = 13f
            setTextColor(Color.GRAY)
            setPadding(0, 0, dp(8), 0)
        }
        row.addView(label)
        fun rate(worked: Boolean) {
            store.rateTask(taskId, worked)
            val saved = if (worked) agent.saveRoute(this, taskId) else null
            row.removeAllViews()
            row.addView(TextView(this).apply {
                text = if (worked) "Marked as worked." + (saved?.let { " $it" } ?: "") else "Marked as failed."
                textSize = 13f
                setTextColor(Color.GRAY)
            })
        }
        row.addView(button("Yes") { rate(true) })
        row.addView(button("No") { rate(false) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(6) })
        transcript.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dp(4) })
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun setStatus(text: String) {
        statusView.text = text
    }

    // --- actions ---

    private fun stopEverything() {
        runtime.stop()
        voice.stopSpeaking()
        voice.stopListening()
        voiceTurn = false
        VoiceSessionService.stop(this)
        AgentAccessibilityService.instance?.overlay?.hideStatus()
        setStatus("Stopping")
    }

    private fun requestBasicPermissions() {
        val wanted = arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS, Manifest.permission.READ_CONTACTS, Manifest.permission.CALL_PHONE,
            Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR,
            Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.SEND_SMS)
            .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (wanted.isNotEmpty()) requestPermissions(wanted.toTypedArray(), 1)
    }

    private fun signIn() {
        setStatus("Opening ChatGPT sign-in in your browser")
        auth.startSignIn { error ->
            runOnUiThread {
                if (error == null) {
                    setStatus("Signed in")
                    thread {
                        val model = try { llm.model = null; llm.ensureModel() } catch (e: Exception) { "unknown (${e.message})" }
                        runOnUiThread { addBubble("Signed in. Using model $model.", system = true) }
                    }
                    startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
                } else {
                    setStatus("")
                    addBubble(error, system = true)
                }
                refreshSetup()
            }
        }
    }

    private fun askApiKey() {
        val field = EditText(this).apply {
            hint = "sk-..."
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        AlertDialog.Builder(this)
            .setTitle("OpenAI API key")
            .setMessage("Stored encrypted on this phone only. Usage is billed to the key's account.")
            .setView(field)
            .setPositiveButton("Save") { _, _ ->
                auth.apiKey = field.text.toString()
                llm.model = null
                refreshSetup()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showSettings() {
        val whisperLabel = when {
            !WhisperEngine.supported -> "Speech recognition: phone's recognizer (on-device model not supported here)"
            voice.useWhisper && WhisperEngine.isDownloaded(this) -> "Speech recognition: on-device Whisper"
            else -> "Speech recognition: phone's recognizer. Tap to use on-device Whisper"
        }
        val options = arrayOf(
            "Model: ${llm.model ?: "automatic"}",
            if (speakReplies) "Spoken replies: on" else "Spoken replies: off",
            whisperLabel,
            if (handsFree) "Hands-free conversation: on" else "Hands-free conversation: off",
            if (voice.interruptByVoice) "Interrupt by talking (beta): on" else "Interrupt by talking (beta): off",
            "Hidden screen test (Shizuku, experimental)",
            "Sign out",
        )
        AlertDialog.Builder(this)
            .setTitle("Settings")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> pickModel()
                    1 -> {
                        speakReplies = !speakReplies
                        prefs.edit().putBoolean("speak_replies", speakReplies).apply()
                        setStatus(if (speakReplies) "Spoken replies on" else "Spoken replies off")
                    }
                    2 -> toggleWhisper()
                    3 -> {
                        handsFree = !handsFree
                        prefs.edit().putBoolean("hands_free", handsFree).apply()
                        setStatus(if (handsFree) "Hands-free on: I'll keep listening after each reply until you go quiet" else "Hands-free off")
                    }
                    4 -> {
                        if (!voice.canInterruptByVoice) {
                            setStatus("This phone has no echo cancellation, so interrupting by talking isn't available. Tap the button instead.")
                            return@setItems
                        }
                        voice.interruptByVoice = !voice.interruptByVoice
                        prefs.edit().putBoolean("interrupt_by_voice", voice.interruptByVoice).apply()
                        setStatus(if (voice.interruptByVoice) "Talk over my replies to interrupt" else "Interrupt by talking off. Tap the button to interrupt")
                    }
                    5 -> startActivity(Intent(this, app.androidagent.hidden.HiddenScreenLabActivity::class.java))
                    6 -> { auth.signOut(); llm.model = null; agent.reset(); refreshSetup() }
                }
            }
            .show()
    }

    private fun toggleWhisper() {
        if (!WhisperEngine.supported) {
            setStatus("The on-device speech model needs a 64-bit ARM phone.")
            return
        }
        if (voice.useWhisper && WhisperEngine.isDownloaded(this)) {
            AlertDialog.Builder(this)
                .setMessage("Switch back to the phone's speech recognizer? The downloaded model is kept unless you delete it.")
                .setPositiveButton("Switch") { _, _ -> setWhisper(false) }
                .setNeutralButton("Switch and delete model") { _, _ -> setWhisper(false); WhisperEngine.delete(this) }
                .setNegativeButton("Cancel", null)
                .show()
            return
        }
        if (WhisperEngine.isDownloaded(this)) {
            setWhisper(true)
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Download the speech model?")
            .setMessage("Whisper turns speech into text on this phone, offline, and handles accents and mixed Hindi and English " +
                "better. It's a one-time ${WhisperEngine.MODEL_MB} MB download. Wi-Fi recommended.")
            .setPositiveButton("Download") { _, _ -> downloadWhisper() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun downloadWhisper() {
        val progress = TextView(this).apply {
            text = "Starting…"
            textSize = 15f
            setPadding(dp(24), dp(16), dp(24), dp(8))
        }
        val dialog = AlertDialog.Builder(this).setTitle("Downloading speech model").setView(progress).setCancelable(false).show()
        thread(name = "model-download") {
            val error = WhisperEngine.download(applicationContext) { pct -> runOnUiThread { progress.text = "$pct%" } }
            runOnUiThread {
                dialog.dismiss()
                if (error == null) {
                    setWhisper(true)
                    addBubble("On-device speech model ready.", system = true)
                } else {
                    addBubble(error, system = true)
                }
            }
        }
    }

    private fun setWhisper(on: Boolean) {
        voice.useWhisper = on
        prefs.edit().putBoolean("whisper", on).apply()
        if (on) WhisperEngine.warmUp(applicationContext) else WhisperEngine.releaseAsync()
        setStatus(if (on) "Using on-device Whisper" else "Using the phone's speech recognizer")
    }

    private fun pickModel() {
        setStatus("Loading models")
        thread {
            val models = try { llm.listModels() } catch (e: Exception) {
                runOnUiThread { setStatus(e.message ?: "Couldn't load models") }
                return@thread
            }
            runOnUiThread {
                setStatus("")
                if (models.isEmpty()) { setStatus("No models available"); return@runOnUiThread }
                AlertDialog.Builder(this)
                    .setTitle("Model")
                    .setItems(models.toTypedArray()) { _, i -> llm.model = models[i]; setStatus("Using ${models[i]}") }
                    .show()
            }
        }
    }

    private fun toggleListening() {
        when {
            voice.speaking -> {
                // Tap while the reply is playing: cut it off and listen.
                voice.stopSpeaking()
                startListening()
            }
            voice.listening && voice.usingWhisper -> {
                // Tap while talking: stop recording now and transcribe.
                if (!voice.finishListening()) { voice.stopListening(); idleMic() }
            }
            voice.listening -> {
                voice.stopListening()
                idleMic()
                setStatus("")
                endVoiceSession()
            }
            else -> startListening()
        }
    }

    private fun idleMic() {
        micButton.text = "Tap to talk"
    }

    /** Listener for one spoken request. The bubble appears once speech is heard. [auto]: hands-free follow-up. */
    private fun requestListener(auto: Boolean): Voice.Listener {
        var live: TextView? = null
        fun bubble() = live ?: addBubble("...", fromUser = true).also { live = it }
        return object : Voice.Listener {
            override fun onPartial(text: String) { bubble().text = text }
            override fun onTranscribing() {
                setStatus("Transcribing")
                micButton.text = "Transcribing…"
            }
            override fun onFinal(text: String) {
                bubble().text = text
                idleMic()
                submit(text, bubbleShown = true, fromVoice = true)
            }
            override fun onListenError(message: String) {
                live?.let { transcript.removeView(it) }
                idleMic()
                setStatus(if (auto) "" else message)
                endVoiceSession()
            }
        }
    }

    private fun startListening(auto: Boolean = false) {
        if (busy) return
        if (!auth.isSignedIn) { setStatus("Sign in first."); return }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 2)
            return
        }
        voice.stopSpeaking()
        voiceTurn = true
        if (visible) VoiceSessionService.start(this)
        micButton.text = if (voice.usingWhisper) "Listening... tap when done" else "Listening... tap to cancel"
        setStatus(if (auto) "Listening for a follow-up" else "Listening")
        voice.listen(requestListener(auto))
    }

    /** Ends the voice conversation: releases the background microphone. */
    private fun endVoiceSession() {
        if (busy) return
        voiceTurn = false
        VoiceSessionService.stop(this)
    }

    private fun speakAnswer(text: String) {
        if (!speakReplies) {
            if (handsFree && voiceTurn) startListening(auto = true) else endVoiceSession()
            return
        }
        micButton.text = "Tap to interrupt"
        voice.speak(text,
            interrupt = if (voiceTurn) requestListener(auto = false) else null,
            onInterrupted = {
                micButton.text = if (voice.usingWhisper) "Listening... tap when done" else "Listening... tap to cancel"
                setStatus("Listening")
            },
        ) {
            idleMic()
            if (handsFree && voiceTurn) startListening(auto = true) else endVoiceSession()
        }
    }

    private fun submitTyped() {
        val text = input.text.toString().trim()
        if (text.isEmpty()) return
        input.setText("")
        voiceTurn = false
        submit(text, bubbleShown = false, fromVoice = false)
    }

    private fun submit(text: String, bubbleShown: Boolean, fromVoice: Boolean) {
        if (busy) return
        if (!auth.isSignedIn) { setStatus("Sign in first."); return }
        if (!bubbleShown) addBubble(text, fromUser = true)
        localRequest = text
        if (!runtime.submit(text, fromVoice)) {
            localRequest = null
            setStatus("Still working on the last request.")
        }
    }

    private fun showBusy() {
        stopButton.visibility = View.VISIBLE
        micButton.isEnabled = false
        setStatus(runtime.status.ifBlank { "Thinking" })
    }

    private fun finishRun() {
        AgentAccessibilityService.instance?.overlay?.hideStatus()
        stopButton.visibility = View.GONE
        micButton.isEnabled = true
        setStatus("")
    }

    companion object {
        const val EXTRA_LISTEN = "listen"
    }
}
