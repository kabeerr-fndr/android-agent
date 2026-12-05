package app.androidagent.runtime

import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import app.androidagent.confirm.ConfirmHost
import app.androidagent.confirm.ConfirmRequest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Handles taps on notification buttons: approve or cancel a confirmation, or reply to the agent. */
class NotificationActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            ACTION_APPROVE, ACTION_DECLINE -> {
                val id = intent.getIntExtra(EXTRA_ID, -1)
                Notifier.cancelConfirm(context, id)
                val answer = pending.remove(id)
                if (answer != null) answer(intent.action == ACTION_APPROVE)
                else if (intent.action == ACTION_APPROVE) {
                    Notifier.result(context, "Expired", "That request had already stopped, so nothing was done. Ask again if you still want it.")
                }
            }
            ACTION_REPLY -> {
                val text = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(Notifier.KEY_REPLY)?.toString()?.trim()
                if (text.isNullOrEmpty()) return
                val runtime = AgentRuntime.get(context)
                if (!runtime.submit(text)) {
                    Notifier.result(context, text, "I'm still working on the last request. Try again in a moment.")
                } else {
                    // Swap the answer notification for progress, so the reply box stops spinning.
                    Notifier.show(context, Notifier.PROGRESS_ID, Notifier.progress(context, text, "Thinking"))
                }
            }
        }
    }

    companion object {
        const val ACTION_APPROVE = "app.androidagent.APPROVE"
        const val ACTION_DECLINE = "app.androidagent.DECLINE"
        const val ACTION_REPLY = "app.androidagent.REPLY"
        const val EXTRA_ID = "id"

        internal val pending = ConcurrentHashMap<Int, (Boolean) -> Unit>()
        internal val ids = AtomicInteger(1)
    }
}

/** Asks for confirmation with a heads-up notification, for when the user isn't looking at the screen. */
class NotificationConfirmHost(private val context: Context) : ConfirmHost {
    override val timeoutSeconds: Long = 15 * 60
    override val available: Boolean get() = Notifier.canNotify(context, ask = true)

    override fun show(request: ConfirmRequest, answer: (Boolean) -> Unit, dismiss: ConfirmHost.Handle) {
        val id = NotificationActionReceiver.ids.getAndIncrement()
        NotificationActionReceiver.pending[id] = answer
        Notifier.confirm(context, id, request)
        dismiss.onDismiss = {
            NotificationActionReceiver.pending.remove(id)
            Notifier.cancelConfirm(context, id)
        }
    }
}
