// Kotlin - MainActivity.kt - Compose host activity wiring the AppContainer
package com.mobileagent

import android.app.AppOpsManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.lifecycle.lifecycleScope
import com.mobileagent.app.MobileAgentApp
import com.mobileagent.platform.ActivityResultLaunchers
import com.mobileagent.ui.AppNoticeState
import com.mobileagent.ui.AppNoticeTone
import com.mobileagent.ui.LocalUiBridge
import com.mobileagent.ui.ProvideAppNotice
import com.mobileagent.ui.RootView
import com.mobileagent.ui.UiBridge
import com.mobileagent.ui.appOrientation
import com.mobileagent.ui.theme.AppPalette
import com.mobileagent.ui.theme.AppTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private lateinit var container: com.mobileagent.app.AppContainer
    private var appOps: AppOpsManager? = null
    private var permWatcher: AppOpsManager.OnOpChangedListener? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        container = MobileAgentApp.container(this)
        // Android's AutofillManager sees the word "phone" in the composer hint
        // and offers the user's phone number on the keyboard strip.
        window.decorView.importantForAutofill =
            android.view.View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        // Launchers must be registered before the Activity reaches STARTED.
        val launchers = ActivityResultLaunchers(this, container.gateway)
        container.gateway.attach(this, launchers)
        // Cold start from the OAuth redirect deep link.
        container.onOAuthIntent(intent)
        watchOwnPermissionOps()
        appOrientation.bindActivity(this)
        val appState = container.appState
        lifecycleScope.launch { appState.load() }
        val noticeState = AppNoticeState()
        val bridge = UiBridge(
            openExternalUrl = { url ->
                lifecycleScope.launch {
                    try {
                        container.facade.openExternalUrl(url)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        noticeState.show("Could not open that link", tone = AppNoticeTone.ERROR)
                    }
                }
            },
            toast = { text ->
                lifecycleScope.launch {
                    try {
                        container.facade.toast(text)
                    } catch (_: Throwable) {
                    }
                }
            },
            requestAllFiles = {
                lifecycleScope.launch {
                    try {
                        container.facade.requestAllFiles()
                    } catch (_: Throwable) {
                    }
                }
            },
            openAccessibilitySettings = { container.facade.openAccessibilitySettings() },
            requestAllFilesSuspend = { container.facade.requestAllFiles() },
            requestMedia = { container.facade.requestMedia() },
            requestNotifications = { container.facade.requestNotifications() },
            requestCalendar = { container.facade.requestCalendar() },
            pickImage = { source -> container.facade.pickImage(source, 1400) },
            pickFile = { container.facade.pickFile() },
            encodeImage = { path, maxPx -> container.facade.encodeImage(path, maxPx) },
            currentLocation = { container.facade.currentLocation() },
            speech = { container.facade.speech() },
            runSteps = { steps -> container.facade.runSteps(steps) },
            openApp = { pkg -> container.facade.openApp(pkg) },
        )
        setContent {
            CompositionLocalProvider(LocalUiBridge provides bridge) {
                AppTheme {
                    Surface(Modifier.fillMaxSize(), color = AppPalette.ink) {
                        ProvideAppNotice(state = noticeState) {
                            RootView(appState)
                        }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // Warm start from the OAuth redirect deep link.
        container.onOAuthIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        // Foreground flag + AppEvents.resumes for the MCP OAuth resume watcher.
        // The refresh-on-return + orientation reapply live in RootView's
        // lifecycle observer (Dart didChangeAppLifecycleState); the initial
        // refresh rides on load().
        container.onActivityResumed()
    }

    override fun onPause() {
        super.onPause()
        container.onActivityPaused()
    }

    override fun onDestroy() {
        permWatcher?.let {
            try {
                appOps?.stopWatchingMode(it)
            } catch (_: Throwable) {
            }
        }
        permWatcher = null
        appOps = null
        appOrientation.clearActivity()
        container.gateway.detach(this)
        super.onDestroy()
    }

    /**
     * Own-permission appop watch; nulled when it could not be armed. The
     * op-mode change fires exactly when the platform commits a grant/revoke
     * from the dialog, `pm grant`, or a MIUI hand-off; the event bus carries
     * it to the Compose layer.
     */
    private fun watchOwnPermissionOps() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val ops = linkedSetOf<String>()
        for (perm in listOf(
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
            container.gateway.onPermissionsChanged()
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
            // Unregister whatever registered before the failure.
            try {
                aom.stopWatchingMode(watcher)
            } catch (_: Throwable) {
            }
            permWatcher = null
        }
    }
}
