// Kotlin - RoutineReceiver.kt - one alarm per routine, rescheduled at the next local occurrence
package com.mobileagent

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import java.util.Calendar

class RoutineReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra("id") ?: return
        val prompt = intent.getStringExtra("prompt") ?: return
        val daily = intent.getBooleanExtra("daily", true)
        val hour = intent.getIntExtra("hour", 7)
        val minute = intent.getIntExtra("minute", 0)
        PromptReceiver.store(context, prompt)
        PromptReceiver.notify(context, prompt)
        if (daily) {
            // Next local occurrence, not "now + 24h": that drifts and misbehaves at DST.
            val cal = Calendar.getInstance()
            cal.set(Calendar.HOUR_OF_DAY, hour)
            cal.set(Calendar.MINUTE, minute)
            cal.set(Calendar.SECOND, 0)
            cal.set(Calendar.MILLISECOND, 0)
            if (cal.timeInMillis <= System.currentTimeMillis()) {
                cal.add(Calendar.DAY_OF_YEAR, 1)
            }
            Routines.schedule(context, id, cal.timeInMillis, prompt, true, hour, minute)
        }
    }
}

object Routines {

    private fun pending(
        context: Context,
        id: String,
        prompt: String,
        daily: Boolean,
        hour: Int,
        minute: Int,
    ): PendingIntent {
        val intent = Intent(context, RoutineReceiver::class.java)
            .putExtra("id", id)
            .putExtra("prompt", prompt)
            .putExtra("daily", daily)
            .putExtra("hour", hour)
            .putExtra("minute", minute)
        return PendingIntent.getBroadcast(
            context,
            id.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    fun schedule(
        context: Context,
        id: String,
        atMillis: Long,
        prompt: String,
        daily: Boolean,
        hour: Int,
        minute: Int,
    ): Boolean {
        val manager = context.getSystemService(AlarmManager::class.java) ?: return false
        val pending = pending(context, id, prompt, daily, hour, minute)
        return try {
            val exact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || manager.canScheduleExactAlarms()
            if (exact) {
                manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMillis, pending)
            } else {
                // Without the exact-alarm permission Android may delay by minutes;
                // better than failing to schedule at all.
                manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMillis, pending)
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun cancel(context: Context, id: String) {
        val manager = context.getSystemService(AlarmManager::class.java) ?: return
        try {
            manager.cancel(pending(context, id, "", false, 0, 0))
        } catch (_: Throwable) {
        }
    }
}
