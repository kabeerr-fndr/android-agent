package app.androidagent.runtime

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log

/**
 * Keeps the app alive while a request runs, so it finishes with the app closed or the phone locked.
 * Shows the request's progress as an ongoing notification with a Stop button.
 */
class AgentService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CATCH_UP -> {
                val runtime = AgentRuntime.get(this)
                if (runtime.busy) {
                    // A request is already running in this service: keep its notification, just say so.
                    startForegroundSafely(Notifier.progress(this, runtime.currentRequest().orEmpty(), runtime.status))
                    return START_NOT_STICKY
                }
                // From the widget. Show something right away; the runtime replaces it when the run starts.
                startForegroundSafely(Notifier.progress(this, AgentRuntime.CATCH_UP_REQUEST, "Starting"))
                if (!AgentRuntime.get(this).submit(AgentRuntime.CATCH_UP_REQUEST)) stopSelf()
            }
            ACTION_STOP -> {
                AgentRuntime.get(this).stop()
            }
            else -> {
                val request = intent?.getStringExtra(EXTRA_REQUEST).orEmpty()
                startForegroundSafely(Notifier.progress(this, request, intent?.getStringExtra(EXTRA_STATUS) ?: "Working"))
            }
        }
        return START_NOT_STICKY
    }

    private fun startForegroundSafely(notification: android.app.Notification) {
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(Notifier.PROGRESS_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(Notifier.PROGRESS_ID, notification)
            }
        } catch (e: Exception) {
            // Android refused (app in the background). Stop, or it kills the app for not going foreground in time;
            // the request still runs while the process lives.
            Log.w(TAG, "couldn't go foreground", e)
            stopSelf()
        }
    }

    companion object {
        private const val TAG = "AgentService"
        const val ACTION_CATCH_UP = "app.androidagent.CATCH_UP"
        const val ACTION_STOP = "app.androidagent.STOP"
        private const val EXTRA_REQUEST = "request"
        private const val EXTRA_STATUS = "status"

        fun start(context: Context, request: String) {
            try {
                context.startForegroundService(Intent(context, AgentService::class.java).putExtra(EXTRA_REQUEST, request))
            } catch (e: Exception) {
                Log.w(TAG, "couldn't start", e)
            }
        }

        /** Updates the progress notification without restarting the service. */
        fun update(context: Context, request: String, status: String) {
            Notifier.show(context, Notifier.PROGRESS_ID, Notifier.progress(context, request, status))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, AgentService::class.java))
        }
    }
}
