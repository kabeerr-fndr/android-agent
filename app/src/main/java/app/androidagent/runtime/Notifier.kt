package app.androidagent.runtime

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import app.androidagent.MainActivity
import app.androidagent.R
import app.androidagent.confirm.ConfirmRequest

/**
 * Every notification the agent posts:
 *  - progress: ongoing while a request runs, with Stop;
 *  - result: the answer when the app isn't on screen, with a reply box to continue the conversation;
 *  - confirm: approve or cancel a risky action, popping up and lighting the screen;
 *  - unlock: a screen step is waiting for the phone to be unlocked.
 */
object Notifier {
    const val PROGRESS_ID = 10
    private const val RESULT_ID = 11
    private const val UNLOCK_ID = 12
    private const val CONFIRM_BASE = 1000

    private const val CH_PROGRESS = "agent_progress"
    private const val CH_RESULT = "agent_result"
    private const val CH_ASK = "agent_ask"

    const val KEY_REPLY = "reply"

    private fun channels(context: Context): NotificationManager {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_PROGRESS, "Working on a request", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CH_RESULT, "Answers", NotificationManager.IMPORTANCE_DEFAULT))
        nm.createNotificationChannel(NotificationChannel(CH_ASK, "Needs your OK", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "When the agent needs you to approve something or unlock the phone"
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        })
        return nm
    }

    /** Whether notifications can reach the user; [ask]: the "Needs your OK" channel specifically. */
    fun canNotify(context: Context, ask: Boolean = false): Boolean {
        if (context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return false
        val nm = channels(context)
        if (!nm.areNotificationsEnabled()) return false
        return !ask || nm.getNotificationChannel(CH_ASK)?.importance != NotificationManager.IMPORTANCE_NONE
    }

    fun show(context: Context, id: Int, n: Notification) {
        if (context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        channels(context).notify(id, n)
    }

    private fun openApp(context: Context, requestCode: Int = 0): PendingIntent = PendingIntent.getActivity(context, requestCode,
        Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT), PendingIntent.FLAG_IMMUTABLE)

    private fun broadcast(context: Context, action: String, requestCode: Int, mutable: Boolean = false, extras: Intent.() -> Unit = {}) =
        PendingIntent.getBroadcast(context, requestCode,
            Intent(context, NotificationActionReceiver::class.java).setAction(action).apply(extras),
            (if (mutable) PendingIntent.FLAG_MUTABLE else PendingIntent.FLAG_IMMUTABLE) or PendingIntent.FLAG_UPDATE_CURRENT)

    fun progress(context: Context, request: String, status: String): Notification {
        channels(context)
        val stop = PendingIntent.getService(context, 1, Intent(context, AgentService::class.java).setAction(AgentService.ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(context, CH_PROGRESS)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle(request.ifBlank { "Working" }.take(80))
            .setContentText(status)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openApp(context))
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .build()
    }

    /** The answer, with a reply box: replying runs the next request, so the agent can ask you things this way. */
    fun result(context: Context, request: String, answer: String) {
        cancel(context, UNLOCK_ID)
        val reply = Notification.Action.Builder(
            Icon.createWithResource(context, R.drawable.ic_launcher), "Reply",
            broadcast(context, NotificationActionReceiver.ACTION_REPLY, 2, mutable = true),
        ).addRemoteInput(RemoteInput.Builder(KEY_REPLY).setLabel("Reply to Android Agent").build()).build()
        val question = answer.trimEnd().endsWith("?")
        show(context, RESULT_ID, Notification.Builder(context, if (question) CH_ASK else CH_RESULT)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle(if (question) "Android Agent needs your answer" else request.take(80))
            .setContentText(answer)
            .setStyle(Notification.BigTextStyle().bigText(answer))
            .setCategory(if (question) Notification.CATEGORY_REMINDER else Notification.CATEGORY_STATUS)
            .setAutoCancel(true)
            .setContentIntent(openApp(context, 3))
            .addAction(reply)
            .build())
    }

    /** Approve or cancel. Approving from the lock screen needs the user's fingerprint or PIN. */
    fun confirm(context: Context, id: Int, request: ConfirmRequest) {
        val approve = Notification.Action.Builder(null, request.action,
            broadcast(context, NotificationActionReceiver.ACTION_APPROVE, CONFIRM_BASE + id * 2) { putExtra(NotificationActionReceiver.EXTRA_ID, id) })
            .setAuthenticationRequired(true)
            .build()
        val cancel = Notification.Action.Builder(null, "Cancel",
            broadcast(context, NotificationActionReceiver.ACTION_DECLINE, CONFIRM_BASE + id * 2 + 1) { putExtra(NotificationActionReceiver.EXTRA_ID, id) })
            .build()
        show(context, CONFIRM_BASE + id, Notification.Builder(context, CH_ASK)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle(request.title)
            .setContentText(request.details)
            .setStyle(Notification.BigTextStyle().bigText(request.details))
            .setCategory(Notification.CATEGORY_REMINDER)
            .setOngoing(true)
            .setContentIntent(openApp(context, 4))
            .addAction(cancel)
            .addAction(approve)
            .build())
    }

    fun cancelConfirm(context: Context, id: Int) = cancel(context, CONFIRM_BASE + id)

    /** A screen step is waiting: the phone is locked. */
    fun unlock(context: Context, request: String?) {
        show(context, UNLOCK_ID, Notification.Builder(context, CH_ASK)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("Unlock to finish")
            .setContentText((request?.let { "“${it.take(60)}” needs " } ?: "The next step needs ") +
                "the screen for a few seconds. Unlock and it'll continue.")
            .setCategory(Notification.CATEGORY_REMINDER)
            .setAutoCancel(true)
            .setContentIntent(openApp(context, 5))
            .build())
    }

    fun cancelUnlock(context: Context) = cancel(context, UNLOCK_ID)

    private fun cancel(context: Context, id: Int) = context.getSystemService(NotificationManager::class.java).cancel(id)
}
