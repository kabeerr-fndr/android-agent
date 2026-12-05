package app.androidagent.notify

import android.app.Notification
import android.app.RemoteInput
import android.content.Intent
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import app.androidagent.store.Store

/**
 * Reads incoming notifications (messages from WhatsApp, SMS, Slack and other apps) into the on-device store,
 * and can reply through a notification's own reply action. Nothing leaves the phone unless the agent uses it.
 */
class NotificationReader : NotificationListenerService() {

    override fun onListenerConnected() {
        instance = this
    }

    override fun onListenerDisconnected() {
        if (instance === this) instance = null
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        val n = sbn.notification ?: return
        if (sbn.packageName == packageName) return
        if (sbn.isOngoing || n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        if (n.category in setOf(Notification.CATEGORY_PROGRESS, Notification.CATEGORY_SERVICE, Notification.CATEGORY_TRANSPORT)) return
        val extras = n.extras ?: return
        val title = (extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)
            ?: extras.getCharSequence(Notification.EXTRA_TITLE))?.toString()?.trim().orEmpty()
        val text = latestMessage(extras) ?: extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
            ?: extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
        if (text.isNullOrBlank() && title.isBlank()) return
        val app = try {
            packageManager.getApplicationLabel(packageManager.getApplicationInfo(sbn.packageName, 0)).toString()
        } catch (_: Exception) {
            sbn.packageName
        }
        Store.get(this).addNotification(sbn.key, sbn.packageName, app, title, text.orEmpty().trim().take(2000),
            replyAction(n) != null, sbn.postTime)
    }

    /** For chat notifications, the newest message with its sender, e.g. "Kabir: on my way". */
    private fun latestMessage(extras: Bundle): String? {
        @Suppress("DEPRECATION")
        val msgs = extras.getParcelableArray(Notification.EXTRA_MESSAGES) ?: return null
        val last = msgs.lastOrNull() as? Bundle ?: return null
        val body = last.getCharSequence("text")?.toString() ?: return null
        val sender = last.getCharSequence("sender")?.toString()
        return if (sender.isNullOrBlank()) body else "$sender: $body"
    }

    /** Replies to an active notification. Returns null on success or an error. */
    fun reply(key: String, message: String): String? {
        val sbn = activeNotifications?.firstOrNull { it.key == key }
            ?: return "That notification is no longer showing, so it can't be replied to. Open the app instead."
        val action = replyAction(sbn.notification) ?: return "That notification has no reply button."
        val inputs = action.remoteInputs ?: return "That notification has no reply field."
        val intent = Intent()
        val results = Bundle().apply { inputs.forEach { putCharSequence(it.resultKey, message) } }
        RemoteInput.addResultsToIntent(inputs, intent, results)
        return try {
            action.actionIntent.send(this, 0, intent)
            null
        } catch (e: Exception) {
            "Reply failed: ${e.message}"
        }
    }

    /** Keys of notifications still showing (only those can be replied to). */
    fun activeKeys(): Set<String> = try {
        activeNotifications?.map { it.key }?.toSet().orEmpty()
    } catch (_: Exception) {
        emptySet()
    }

    /**
     * Finds a showing, replyable notification from [app] whose conversation title matches [name], for replying
     * in the background instead of opening the app.
     */
    fun findReplyable(packages: Set<String>, name: String): String? {
        val q = name.trim().lowercase().takeIf { it.length >= 2 } ?: return null
        return try {
            // Exact title only, and only when exactly one chat matches: "Ann" must never reply to "Joanna".
            val matches = activeNotifications?.filter { sbn ->
                if (sbn.packageName !in packages || replyAction(sbn.notification) == null) return@filter false
                val e = sbn.notification.extras
                val title = (e.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE) ?: e.getCharSequence(Notification.EXTRA_TITLE))
                    ?.toString()?.trim()?.lowercase().orEmpty()
                title == q
            }.orEmpty()
            matches.singleOrNull()?.key
        } catch (_: Exception) {
            null
        }
    }

    private fun replyAction(n: Notification): Notification.Action? =
        n.actions?.firstOrNull { a -> a.remoteInputs?.any { it.allowFreeFormInput } == true }

    companion object {
        @Volatile var instance: NotificationReader? = null
            private set
    }
}
