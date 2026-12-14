// Kotlin - AgentRunService.kt - keeps the process alive while the agent works
package com.mobileagent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager

class AgentRunService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            sendBroadcast(Intent(ACTION_STOP).setPackage(packageName))
            stopSelf()
            return START_NOT_STICKY
        }
        val title = intent?.getStringExtra("title") ?: "Working on your phone"
        startForeground(NOTIFICATION_ID, notification(this, title))
        acquireWakeLock()
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        releaseWakeLock()
        super.onDestroy()
    }

    /**
     * Partial wake lock: the run must keep executing with the screen off or
     * the user in another app — Doze would otherwise suspend the process
     * between tool calls and a tab-out mid-run could stall a command for
     * minutes. The 12h acquire timeout is leak safety, not the expected
     * lifetime; onDestroy releases the lock while held.
     */
    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            wakeLock = pm
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mobileagent:run")
                .apply {
                    setReferenceCounted(false)
                    acquire(12L * 60L * 60L * 1000L)
                }
        } catch (_: Throwable) {
            // No lock: the run still works, it just may nap with the screen.
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Throwable) {
        }
        wakeLock = null
    }

    companion object {
        private const val CHANNEL_ID = "agent_runs"
        private const val NOTIFICATION_ID = 42
        const val ACTION_STOP = "com.mobileagent.STOP"

        /**
         * True between the startRun and stopRun bridge calls. Detached Termux
         * jobs hold the service open past stopRun; the last job's delivery may
         * only stop the service when no agent run owns it.
         */
        @Volatile
        private var runActive = false

        fun setRunActive(active: Boolean) {
            runActive = active
        }

        fun isRunActive(): Boolean = runActive

        fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            if (manager.getNotificationChannel(CHANNEL_ID) != null) return
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Agent runs",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Shown while the on-device agent is working"
                setShowBadge(false)
            }
            manager.createNotificationChannel(channel)
        }

        private fun notification(context: Context, title: String): Notification {
            val open = PendingIntent.getActivity(
                context,
                0,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(context, CHANNEL_ID)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(context)
            }
            return builder
                .setContentTitle("Mobile Agent")
                .setContentText(title)
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setOngoing(true)
                .setContentIntent(open)
                .addAction(
                    Notification.Action.Builder(
                        null,
                        "Stop",
                        PendingIntent.getService(
                            context,
                            1,
                            Intent(context, AgentRunService::class.java).setAction(ACTION_STOP),
                            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                        ),
                    ).build(),
                )
                .build()
        }

        fun start(context: Context, title: String) {
            val intent = Intent(context, AgentRunService::class.java).putExtra("title", title)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, AgentRunService::class.java))
        }
    }
}
