// Kotlin - MainActivity.kt - Android/Flutter bridge entry point
package com.mobileagent

import android.app.AppOpsManager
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

    companion object {
        const val CHANNEL = "mobileagent/device"

        /** OAuth deep link that arrived before Dart was listening. */
        @Volatile
        private var pendingOAuthRedirect: String? = null

        /** True while this activity is resumed (confirm dialog visible). */
        @Volatile
        var isInForeground: Boolean = false

        fun consumePendingOAuthRedirect(): String? {
            val uri = pendingOAuthRedirect
            pendingOAuthRedirect = null
            return uri
        }
    }

    private var channel: MethodChannel? = null
    private var receiverRegistered = false

    /** Own-permission appop watch; nulled when it could not be armed. */
    private var appOps: AppOpsManager? = null
    private var permWatcher: AppOpsManager.OnOpChangedListener? = null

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
        // Streamed Termux jobs push started/output/done from poller and
        // broadcast threads; hop to the UI thread like every channel push.
        // The field (not the local) is captured so a destroyed engine is not
        // invoked after onDestroy nulled it.
        TermuxBridge.onJobEvent = { method, args ->
            runOnUiThread { channel?.invokeMethod(method, args) }
        }
        methodChannel.setMethodCallHandler { call, result ->
                val args = call.arguments as? Map<*, *> ?: emptyMap<String, Any?>()
                if (DeviceBridge.handleAsync(this, call.method, args, result)) {
                    return@setMethodCallHandler
                }
                if (DeviceBridge.isBlocking(call.method)) {
                    // One thread per call, not a shared executor: a streamed
                    // runCommand whose caller detached (it may outlive its
                    // timeout by minutes) occupies its own thread and can
                    // never starve the other bridge calls.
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
        captureOAuthRedirect(intent)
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
        watchOwnPermissionOps()
    }

    /** Google Android OAuth lands here via the manifest scheme filter. */
    private fun captureOAuthRedirect(intent: Intent?) {
        val uri = intent?.data?.toString() ?: return
        if (!uri.startsWith("com.googleusercontent.apps.")) return
        pendingOAuthRedirect = uri
        channel?.invokeMethod("oauthRedirect", uri)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        captureOAuthRedirect(intent)
    }

    /**
     * The Settings permission rows' own trigger, straight from the state
     * source: runtime permissions are appop-backed, and a normal app may
     * watch its own ops. The runtime dialog's answer, a `pm grant` from a
     * computer, a revoke and MIUI's gallery-style hand-offs all change the
     * op mode, so this fires exactly when the platform commits the new
     * state — no timer guessing at it. Android offers no public broadcast
     * for "my permission state changed"; PackageManager's permissions
     * listener is signature-permission system API, this one is not.
     */
    private fun watchOwnPermissionOps() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val ops = linkedSetOf<String>()
        for (perm in listOf(
            // The rows' runtime permissions and their appop-backed
            // special accesses. permissionToOp maps each; an unmapped name
            // is skipped.
            "android.permission.READ_MEDIA_IMAGES",
            "android.permission.READ_EXTERNAL_STORAGE",
            "android.permission.POST_NOTIFICATIONS",
            "android.permission.READ_CALENDAR",
            "android.permission.MANAGE_EXTERNAL_STORAGE",
        )) {
            val op = try {
                AppOpsManager.permissionToOp(perm)
            } catch (_: Throwable) {
                null
            }
            if (op != null) ops.add(op)
        }
        if (ops.isEmpty()) return
        val watcher = AppOpsManager.OnOpChangedListener { _, _ ->
            // Binder-thread callback: the channel push must leave from the
            // UI thread.
            runOnUiThread { channel?.invokeMethod("permissionsChanged", null) }
        }
        val aom = try {
            getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        } catch (_: Throwable) {
            return
        }
        try {
            for (op in ops) aom.startWatchingMode(op, packageName, watcher)
            appOps = aom
            permWatcher = watcher
        } catch (_: Throwable) {
            // No watcher: the dialog push and the resume still resolve rows.
            // Unregister whatever registered before the failure —
            // stopWatchingMode drops every op for this listener, and a
            // partial registration would otherwise leak (holding the
            // activity) with permWatcher never set for onDestroy.
            try {
                aom.stopWatchingMode(watcher)
            } catch (_: Throwable) {
            }
            permWatcher = null
        }
    }

    override fun onResume() {
        super.onResume()
        isInForeground = true
    }

    override fun onPause() {
        isInForeground = false
        super.onPause()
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
                // The media request bundles images/video/audio: the row is
                // satisfied when any of them was granted (order varies).
                grantResults.any {
                    it == android.content.pm.PackageManager.PERMISSION_GRANTED
                },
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
        permWatcher?.let {
            try {
                appOps?.stopWatchingMode(it)
            } catch (_: Throwable) {
            }
        }
        permWatcher = null
        appOps = null
        A11yService.onStopRequested = null
        TermuxBridge.onJobEvent = null
        channel = null
        DeviceBridge.detach(this)
        super.onDestroy()
    }
}
