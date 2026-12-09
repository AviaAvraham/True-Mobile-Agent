// Kotlin - ConfirmReceiver.kt - approve or reject a pending action from the shade
package com.mobileagent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

class ConfirmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val allow = intent.getBooleanExtra("allow", false)
        // The answer is being delivered: take the ongoing notification down
        // with it instead of leaving a stale Allow/Deny pair in the shade.
        ConfirmNotifier.cancel(context)
        val forward = Intent(ACTION_CONFIRM)
            .setPackage(context.packageName)
            .putExtra("allow", allow)
        context.sendBroadcast(forward)
    }

    companion object {
        const val ACTION_CONFIRM = "com.mobileagent.CONFIRM"
    }
}

object ConfirmNotifier {
    private const val CHANNEL = "agent_confirm"
    private const val ID = 78

    fun notify(context: Context, title: String, body: String) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (manager.getNotificationChannel(CHANNEL) == null) {
                manager.createNotificationChannel(
                    NotificationChannel(CHANNEL, "Agent approvals", NotificationManager.IMPORTANCE_HIGH),
                )
            }
        }
        fun action(allow: Boolean, label: String): Notification.Action {
            val intent = Intent(context, ConfirmReceiver::class.java)
                .putExtra("allow", allow)
            val pending = PendingIntent.getBroadcast(
                context,
                if (allow) 1 else 2,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            return Notification.Action.Builder(null, label, pending).build()
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(context, CHANNEL)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(context)
        }
        manager.notify(
            ID,
            builder
                .setContentTitle(title)
                .setContentText(body.take(120))
                .setStyle(Notification.BigTextStyle().bigText(body))
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setOngoing(true)
                .setAutoCancel(false)
                .addAction(action(false, "Deny"))
                .addAction(action(true, "Allow"))
                .build(),
        )
    }

    fun cancel(context: Context) {
        context.getSystemService(NotificationManager::class.java)?.cancel(ID)
    }
}
