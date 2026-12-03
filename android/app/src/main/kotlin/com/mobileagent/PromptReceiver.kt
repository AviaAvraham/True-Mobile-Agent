// Kotlin - PromptReceiver.kt - prompts from alarms, Tasker, IFTTT or adb
//
//   adb shell am broadcast -a com.mobileagent.RUN_PROMPT --es prompt "check the weather"
//
// The prompt is stored and a notification asks the user to open the app; the app
// drains it on resume. Nothing runs silently in the background.
package com.mobileagent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

class PromptReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val prompt = intent.getStringExtra("prompt")?.trim().orEmpty()
        if (prompt.isEmpty()) return
        store(context, prompt)
        notify(context, prompt)
    }

    companion object {
        private const val PREFS = "mobile_agent_bridge"
        private const val KEY_PROMPT = "pending_prompt"
        private const val CHANNEL = "automation_prompts"

        fun store(context: Context, prompt: String) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_PROMPT, prompt.take(2000))
                .apply()
        }

        fun notify(context: Context, prompt: String) {
            if (prompt.isEmpty()) return
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                if (manager.getNotificationChannel(CHANNEL) == null) {
                    manager.createNotificationChannel(
                        NotificationChannel(
                            CHANNEL,
                            "Automation prompts",
                            NotificationManager.IMPORTANCE_DEFAULT,
                        ),
                    )
                }
            }
            val open = PendingIntent.getActivity(
                context,
                7,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(context, CHANNEL)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(context)
            }
            manager.notify(
                77,
                builder
                    .setContentTitle("A prompt is waiting")
                    .setContentText(prompt.take(90))
                    .setSmallIcon(android.R.drawable.stat_notify_chat)
                    .setAutoCancel(true)
                    .setContentIntent(open)
                    .build(),
            )
        }

        fun take(context: Context): String? {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val value = prefs.getString(KEY_PROMPT, null)
            if (value != null) prefs.edit().remove(KEY_PROMPT).apply()
            return value
        }
    }
}
