// Kotlin - MainActivity.kt - Android/Flutter bridge entry point
package com.mobileagent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import androidx.core.content.ContextCompat
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel
import kotlin.concurrent.thread

class MainActivity : FlutterActivity() {

    private companion object {
        const val CHANNEL = "mobileagent/device"
    }

    private var channel: MethodChannel? = null
    private var receiverRegistered = false

    /** The notification's Stop action lands here and is forwarded to Dart. */
    private val stopReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ConfirmReceiver.ACTION_CONFIRM ->
                    channel?.invokeMethod("confirmAnswer", intent.getBooleanExtra("allow", false))
                else -> channel?.invokeMethod("controlStopped", null)
            }
        }
    }

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        val methodChannel = MethodChannel(flutterEngine.dartExecutor.binaryMessenger, CHANNEL)
        channel = methodChannel
        // The overlay's Stop button lives in the accessibility service; route it
        // back to Dart so the run is cancelled the same way the app's own stop is.
        A11yService.onStopRequested = {
            runOnUiThread { methodChannel.invokeMethod("controlStopped", null) }
        }
        methodChannel.setMethodCallHandler { call, result ->
                val args = call.arguments as? Map<*, *> ?: emptyMap<String, Any?>()
                if (DeviceBridge.handleAsync(this, call.method, args, result)) {
                    return@setMethodCallHandler
                }
                if (DeviceBridge.isBlocking(call.method)) {
                    thread(name = "agent-bridge") {
                        try {
                            val out = DeviceBridge.handle(this, call.method, args)
                            runOnUiThread { result.success(out) }
                        } catch (t: Throwable) {
                            runOnUiThread { result.error("device_error", t.message ?: t.javaClass.simpleName, null) }
                        }
                    }
                } else {
                    try {
                        result.success(DeviceBridge.handle(this, call.method, args))
                    } catch (t: Throwable) {
                        result.error("device_error", t.message ?: t.javaClass.simpleName, null)
                    }
                }
            }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Android's AutofillManager sees the word "phone" in the composer hint
        // and offers the user's phone number on the keyboard strip. Nothing in
        // this app is an autofill form.
        window.decorView.importantForAutofill =
            android.view.View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        DeviceBridge.attach(this)
        val filter = IntentFilter(AgentRunService.ACTION_STOP)
        filter.addAction(ConfirmReceiver.ACTION_CONFIRM)
        try {
            // NOT_EXPORTED on every API level: on 12 and below a plain runtime
            // receiver is exported, and this one answers approval prompts.
            ContextCompat.registerReceiver(
                this,
                stopReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            receiverRegistered = true
        } catch (_: Throwable) {
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        DeviceBridge.deliverPick(
            requestCode,
            if (resultCode == RESULT_OK) data?.data else null,
        )
        super.onActivityResult(requestCode, resultCode, data)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        DeviceBridge.deliverAudioPermission(requestCode, grantResults)
        // The Settings permission rows wait on this push to close their grant
        // loop: an answered dialog must end in a refreshed row or the explain
        // sheet, never a silent "grant" button again.
        when (requestCode) {
            DeviceBridge.REQUEST_NOTIFICATIONS,
            DeviceBridge.REQUEST_MEDIA,
            DeviceBridge.REQUEST_CALENDAR,
            -> channel?.invokeMethod(
                "permissionResult",
                grantResults.firstOrNull() ==
                    android.content.pm.PackageManager.PERMISSION_GRANTED,
            )
        }
    }

    override fun onDestroy() {
        if (receiverRegistered) {
            try {
                unregisterReceiver(stopReceiver)
            } catch (_: Throwable) {
            }
            receiverRegistered = false
        }
        A11yService.onStopRequested = null
        channel = null
        DeviceBridge.detach(this)
        super.onDestroy()
    }
}
