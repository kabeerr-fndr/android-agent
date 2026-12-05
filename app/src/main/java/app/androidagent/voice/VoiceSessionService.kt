package app.androidagent.voice

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import app.androidagent.MainActivity

/**
 * Keeps the microphone usable while the agent works in other apps during a voice conversation, so it can hear
 * spoken confirmations and follow-ups. Android only allows background mic use from a foreground service like
 * this one, started while the app is on screen. It shows a notification the whole time.
 */
class VoiceSessionService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Voice conversation", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT), PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Android Agent is in a voice conversation")
            .setContentText("It can hear you while it works. Tap to open.")
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        try {
            startForeground(2, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            running = true
        } catch (e: Exception) {
            running = false
            // Started while the app wasn't visible: Android refuses. Voice still works while the app is open.
            Log.w("VoiceSession", "couldn't start", e)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        running = false
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "voice_session"
        @Volatile private var running = false

        fun start(context: Context) {
            if (running) return
            try {
                context.startForegroundService(Intent(context, VoiceSessionService::class.java))
            } catch (e: Exception) {
                Log.w("VoiceSession", "couldn't start", e)
            }
        }

        fun stop(context: Context) {
            running = false
            context.stopService(Intent(context, VoiceSessionService::class.java))
        }
    }
}
