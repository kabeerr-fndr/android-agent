package app.androidagent.confirm

import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** What the agent is about to do, shown to the user before it happens. */
data class ConfirmRequest(
    /** Short question, spoken aloud: "Send a WhatsApp message to Kabir?" */
    val title: String,
    /** Exact details: recipient, text, amount. */
    val details: String,
    /** Label of the approve button: "Send", "Pay", "Call", "Delete". */
    val action: String,
)

enum class ConfirmResult { APPROVED, DECLINED, TIMED_OUT, UNAVAILABLE }

/**
 * Something that can put a confirmation in front of the user: the screen overlay (works over any app) or
 * the main screen. [show] is called on the main thread and must call [answer] exactly once.
 */
interface ConfirmHost {
    /** How long to wait for an answer. Notifications wait longer: the user may be away from the phone. */
    val timeoutSeconds: Long get() = 90

    /** False when this host can't reach the user right now (e.g. notifications are turned off). */
    val available: Boolean get() = true

    fun show(request: ConfirmRequest, answer: (Boolean) -> Unit, dismiss: Handle)

    /** Lets the caller take the card down when it times out or the run is stopped. */
    class Handle {
        @Volatile var onDismiss: (() -> Unit)? = null
    }
}

/** Optional voice side of a confirmation: speak the question, then listen for yes or no. */
interface ConfirmVoice {
    /** Called on the main thread. Calls [heard] with true/false when the user says yes/no; never calls it otherwise. */
    fun ask(question: String, heard: (Boolean) -> Unit)
    fun stop()
}

/**
 * Risky actions pause here until the user approves them. This is enforced in code, not left to the model:
 * a tool with a confirmation can't run until the user taps or says yes.
 */
object Confirmations {
    private const val TAG = "Confirm"

    private val main = Handler(Looper.getMainLooper())
    private val hosts = mutableListOf<ConfirmHost>()
    @Volatile var voice: ConfirmVoice? = null
    /** Speak and listen for the answer. On while the user is talking to the agent, off for typed requests. */
    @Volatile var voiceEnabled = false
    private val pending = AtomicReference<CountDownLatch?>(null)
    @Volatile private var cancelPending: (() -> Unit)? = null

    /** The screen overlay from the accessibility service. Preferred: it shows over whatever app is open. */
    @Volatile var overlay: ConfirmHost? = null

    /** Heads-up notification, for when the screen is off or locked. */
    @Volatile var notifications: ConfirmHost? = null
    /** Whether the user can see an on-screen card right now (screen on and unlocked). */
    @Volatile var userLooking: () -> Boolean = { true }

    /** Fallback hosts (the main screen while it's open); the latest registered wins. */
    @Synchronized fun register(host: ConfirmHost) { hosts.remove(host); hosts.add(host) }
    @Synchronized fun unregister(host: ConfirmHost) { hosts.remove(host) }
    @Synchronized private fun currentHost(): ConfirmHost? =
        (if (!userLooking()) notifications else hosts.lastOrNull() ?: overlay ?: notifications)?.takeIf { it.available }

    /** Blocks the calling (agent) thread until the user answers. Never call from the main thread. */
    fun ask(request: ConfirmRequest): ConfirmResult {
        check(Looper.myLooper() != Looper.getMainLooper()) { "Confirmations.ask blocks; call it off the main thread" }
        val host = currentHost() ?: return ConfirmResult.UNAVAILABLE
        // Speak only when the question is on screen: never out loud from a pocket.
        val speak = voiceEnabled && host !== notifications
        val latch = CountDownLatch(1)
        val result = AtomicReference<ConfirmResult?>(null)
        val handle = ConfirmHost.Handle()
        fun finish(r: ConfirmResult) {
            if (!result.compareAndSet(null, r)) return // the first answer wins
            latch.countDown()
            main.post {
                voice?.stop()
                handle.onDismiss?.invoke()
            }
        }
        pending.set(latch)
        cancelPending = { finish(ConfirmResult.DECLINED) }
        main.post {
            host.show(request, { ok -> finish(if (ok) ConfirmResult.APPROVED else ConfirmResult.DECLINED) }, handle)
            if (speak) voice?.ask("${request.title} Say yes or no.") { ok ->
                finish(if (ok) ConfirmResult.APPROVED else ConfirmResult.DECLINED)
            }
        }
        if (!latch.await(host.timeoutSeconds, TimeUnit.SECONDS)) finish(ConfirmResult.TIMED_OUT)
        pending.set(null)
        cancelPending = null
        val answer = result.get() ?: ConfirmResult.TIMED_OUT
        Log.i(TAG, "${request.title} -> $answer")
        return answer
    }

    /** Declines whatever is waiting, e.g. when the user stops the run. */
    fun cancel() {
        cancelPending?.invoke()
    }

    private val YES = setOf("yes", "yeah", "yep", "yup", "sure", "ok", "okay", "confirm", "do it", "go ahead", "send", "send it",
        "pay", "call", "haan", "han", "ha", "haa", "ji", "theek hai", "thik hai", "kar do", "bhej do", "correct", "right")
    private val NO = setOf("no", "nope", "nah", "cancel", "stop", "don't", "dont", "do not", "wait", "nahi", "nahin", "mat",
        "ruko", "rehne do", "never mind", "nevermind")

    /** Parses a spoken answer. Null when it's neither a clear yes nor a clear no. */
    fun parseYesNo(spoken: String): Boolean? {
        val t = spoken.lowercase().replace(Regex("[^\\p{L}\\p{N}' ]"), " ").replace(Regex("\\s+"), " ").trim()
        if (t.isEmpty()) return null
        fun has(words: Set<String>) = words.any { w -> t == w || t.startsWith("$w ") || t.endsWith(" $w") || t.contains(" $w ") }
        val no = has(NO)
        val yes = has(YES)
        return when {
            no -> false // "no, don't send" or "yes... no wait" both mean no
            yes -> true
            else -> null
        }
    }
}
