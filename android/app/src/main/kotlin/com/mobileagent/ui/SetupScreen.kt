// Kotlin - ui/SetupScreen.kt - first run: what this thing needs to work
// Ported from lib/ui/setup_screen.dart (Phase 7b).
package com.mobileagent.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mobileagent.agent.AppState
import com.mobileagent.ui.theme.AppPalette
import kotlinx.coroutines.launch

@Composable
fun SetupScreen(
    appState: AppState,
    modifier: Modifier = Modifier,
    onOpenSettings: () -> Unit = {},
) {
    val settings by appState.settings.collectAsState()
    val allFiles by appState.allFiles.collectAsState()
    val screenControl by appState.screenControl.collectAsState()
    val mediaAccess by appState.mediaAccess.collectAsState()
    val notificationsAllowed by appState.notificationsAllowed.collectAsState()
    val bridge = LocalUiBridge.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val keyOk = settings.hasKey

    fun showError(e: Throwable) {
        val message = "Grant failed: ${e.message ?: e}"
        scope.launch {
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(message)
        }
    }

    fun runBridge(block: suspend () -> Unit) {
        scope.launch {
            try {
                block()
            } catch (e: Throwable) {
                showError(e)
            }
        }
    }

    Scaffold(
        modifier = modifier.fillMaxSize().testTag("setup_screen"),
        containerColor = AppPalette.ink,
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { scaffoldPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(scaffoldPadding)
                .statusBarsPadding()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(start = 18.dp, top = 28.dp, end = 18.dp, bottom = 28.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(46.dp)
                    .background(AppPalette.panel, RoundedCornerShape(14.dp))
                    .border(1.dp, AppPalette.line, RoundedCornerShape(14.dp)),
                contentAlignment = Alignment.Center,
            ) {
                AppIcon(
                    icon = AppIcons.Sparkles,
                    contentDescription = null,
                    size = 22.dp,
                    tint = AppPalette.accent,
                )
            }
            Spacer(Modifier.height(18.dp))
            Text(
                text = "Your phone, with an agent in it.",
                style = TextStyle(
                    fontSize = 23.sp,
                    fontWeight = FontWeight.W700,
                    lineHeight = (23 * 1.2f).sp,
                    color = AppPalette.text,
                ),
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = "It reads and writes files, looks at photos, and drives the screen. " +
                    "Bring your own model key. Nothing is proxied through a server.",
                style = TextStyle(
                    fontSize = 13.5.sp,
                    color = AppPalette.dim,
                    lineHeight = (13.5 * 1.55f).sp,
                ),
            )
            Spacer(Modifier.height(24.dp))
            SetupStep(
                index = "01",
                title = "Connect a model",
                body = "Any OpenAI-compatible endpoint: OpenRouter, OpenAI, Groq, Together, " +
                    "a local server. Paste the base URL and the key.",
                done = keyOk,
                actionLabel = if (keyOk) "Configured · edit" else "Open settings",
                onAction = onOpenSettings,
            )
            SetupStep(
                index = "02",
                title = "All files access",
                body = "Lets the agent browse, read, edit and delete anything you can see in a file manager.",
                done = allFiles,
                actionLabel = if (allFiles) "Granted" else "Grant",
                onAction = if (allFiles) null else {
                    { runBridge { bridge.requestAllFilesSuspend() } }
                },
            )
            SetupStep(
                index = "03",
                title = "Screen control",
                body = "Accessibility permission. Reads the UI tree, taps, swipes and types in other apps.",
                done = screenControl,
                actionLabel = if (screenControl) "Granted" else "Grant",
                onAction = if (screenControl) null else {
                    { runBridge { bridge.openAccessibilitySettings() } }
                },
            )
            SetupStep(
                index = "04",
                title = "Photos and notifications",
                body = "Optional. Photos makes the gallery listing complete; notifications keep long runs visible.",
                done = mediaAccess && notificationsAllowed,
                actionLabel = if (mediaAccess && notificationsAllowed) "Granted" else "Grant",
                onAction = {
                    runBridge {
                        bridge.requestMedia()
                        bridge.requestNotifications()
                    }
                },
            )
            Spacer(Modifier.height(16.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(AppPalette.accent)
                    .clickable {
                        scope.launch {
                            appState.updateSettings(appState.settings.value.copyWith(onboarded = true))
                        }
                    }
                    .semantics { role = Role.Button }
                    .testTag("setup_start"),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "Start",
                    style = TextStyle(
                        fontSize = 14.sp,
                        fontWeight = FontWeight.W600,
                        color = AppPalette.onAccent,
                    ),
                )
            }
            Spacer(Modifier.height(10.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        scope.launch {
                            appState.updateSettings(appState.settings.value.copyWith(onboarded = true))
                        }
                    }
                    .semantics { role = Role.Button }
                    .padding(vertical = 10.dp)
                    .testTag("setup_skip"),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "Skip setup",
                    style = TextStyle(fontSize = 13.sp, color = AppPalette.dim),
                )
            }
        }
    }
}

@Composable
private fun SetupStep(
    index: String,
    title: String,
    body: String,
    done: Boolean,
    actionLabel: String,
    onAction: (() -> Unit)?,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 12.dp)
            .background(AppPalette.panel, RoundedCornerShape(16.dp))
            .border(1.dp, AppPalette.line, RoundedCornerShape(16.dp))
            .padding(14.dp)
            .testTag("setup_step_$index"),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = index,
                style = AppPalette.mono(size = 11f, color = AppPalette.accent, letterSpacing = 1f),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = title,
                style = TextStyle(
                    fontSize = 14.5.sp,
                    fontWeight = FontWeight.W600,
                    color = AppPalette.text,
                ),
                modifier = Modifier.weight(1f),
            )
            AppIcon(
                icon = if (done) AppIcons.CheckCircle else AppIcons.RadioUnchecked,
                contentDescription = if (done) "Completed" else "Not completed",
                size = 16.dp,
                tint = if (done) AppPalette.ok else AppPalette.dim,
                modifier = Modifier.testTag("setup_step_icon_$index"),
            )
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = body,
            style = TextStyle(
                fontSize = 12.5.sp,
                color = AppPalette.dim,
                lineHeight = (12.5 * 1.5f).sp,
            ),
        )
        Spacer(Modifier.height(4.dp))
        Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .clickable(enabled = onAction != null) { onAction?.invoke() }
                    .semantics { role = Role.Button }
                    .padding(horizontal = 8.dp, vertical = 7.dp)
                    .testTag("setup_step_action_$index"),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = actionLabel,
                    style = TextStyle(fontSize = 12.5.sp, color = AppPalette.accent),
                )
            }
        }
    }
}
