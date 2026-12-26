// Kotlin - app/StopBroadcastReceiver.kt - app-scoped stop/confirm broadcast receiver
package com.mobileagent.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.mobileagent.ConfirmReceiver

/**
 * Registered by [AppContainer] for the whole process, not by an Activity:
 * the shade's Stop / Allow actions and AgentRunService's stop broadcast must
 * still land after the Activity is destroyed.
 */
class StopBroadcastReceiver(private val events: AppEvents) : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
        when (intent?.action) {
            ConfirmReceiver.ACTION_CONFIRM ->
                events.onConfirmBroadcast(intent.getBooleanExtra("allow", false))
            else -> events.onStopRequested()
        }
    }
}
