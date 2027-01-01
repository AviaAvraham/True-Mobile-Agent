// Kotlin - ui/PermissionsSheet.kt - shared permission mode + permission rows
// Ported from lib/ui/chat_screen.dart `_showPermissions` and the permission
// card in lib/ui/settings_screen.dart (Phase 7b; Settings 7c reuses the rows).
package com.mobileagent.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mobileagent.agent.PermKind
import com.mobileagent.model.PermissionMode
import com.mobileagent.model.Settings
import com.mobileagent.ui.theme.AppPalette

/** Radio-style rows for the three permission modes + the Dart footnote. */
@Composable
fun PermissionModeSection(
    current: PermissionMode,
    onPick: (PermissionMode) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth().testTag("permission_mode_section")) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 18.dp, end = 18.dp, bottom = 6.dp),
        ) {
            Text(
                text = "Permission mode",
                style = TextStyle(
                    fontSize = 16.sp,
                    fontWeight = FontWeight.W600,
                    color = AppPalette.text,
                ),
            )
        }
        for (mode in PermissionMode.entries) {
            val selected = mode == current
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 72.dp)
                    .clickable { onPick(mode) }
                    .semantics { role = Role.Button }
                    .padding(horizontal = 16.dp)
                    .testTag("permission_mode_${mode.wire}"),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = mode.label,
                        style = TextStyle(
                            fontSize = 14.sp,
                            color = if (selected) AppPalette.accent else AppPalette.text,
                        ),
                    )
                    Text(
                        text = mode.detail,
                        style = TextStyle(fontSize = 11.5.sp, color = AppPalette.dim),
                    )
                }
                if (selected) {
                    AppIcon(
                        icon = AppIcons.CheckCircle,
                        contentDescription = "selected permission mode",
                        size = 18.dp,
                        tint = AppPalette.accent,
                    )
                } else {
                    Spacer(Modifier.width(18.dp))
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        Text(
            text = "The agent cannot change this from inside a run. Writes stay " +
                "governed by the write switch in Settings.",
            style = TextStyle(
                fontSize = 11.sp,
                color = AppPalette.dim,
                lineHeight = (11 * 1.4f).sp,
            ),
            modifier = Modifier.padding(start = 18.dp, end = 18.dp, bottom = 14.dp),
        )
    }
}

/** The five permission status rows from Settings' Permissions card (reused by
 * the chat sheet now and Settings in 7c). */
@Composable
fun PermissionsStatusSection(
    allFiles: Boolean,
    screenControl: Boolean,
    mediaAccess: Boolean,
    calendarAccess: Boolean,
    notificationsAllowed: Boolean,
    onGrant: (PermKind) -> Unit,
    modifier: Modifier = Modifier,
    onRefresh: () -> Unit = {},
) {
    SectionCard(
        title = "Permissions",
        modifier = modifier,
        trailing = {
            Box(
                modifier = Modifier
                    .clickable(onClick = onRefresh)
                    .semantics { role = Role.Button }
                    .padding(horizontal = 6.dp, vertical = 4.dp)
                    .testTag("permission_refresh"),
            ) {
                Text(
                    text = "Refresh",
                    style = TextStyle(fontSize = 12.5.sp, color = AppPalette.accent),
                )
            }
        },
    ) {
        PermRow(
            label = "All files access",
            ok = allFiles,
            actionLabel = if (allFiles) "granted" else "grant",
            onAction = { onGrant(PermKind.ALL_FILES) },
            modifier = Modifier.testTag("perm_row_all_files"),
            detail = "Read and write anywhere in shared storage",
        )
        PermRow(
            label = "Screen control",
            ok = screenControl,
            actionLabel = if (screenControl) "granted" else "grant",
            onAction = { onGrant(PermKind.SCREEN_CONTROL) },
            modifier = Modifier.testTag("perm_row_screen_control"),
            detail = "Read the screen, tap, swipe, type in other apps",
        )
        PermRow(
            label = "Photos and video",
            ok = mediaAccess,
            actionLabel = if (mediaAccess) "granted" else "grant",
            onAction = { onGrant(PermKind.MEDIA) },
            modifier = Modifier.testTag("perm_row_media"),
            detail = "Used for list_media; file paths work without it",
        )
        PermRow(
            label = "Calendar (read-only)",
            ok = calendarAccess,
            actionLabel = if (calendarAccess) "granted" else "grant",
            onAction = { onGrant(PermKind.CALENDAR) },
            modifier = Modifier.testTag("perm_row_calendar"),
            detail = "calendar read/write; no OAuth",
        )
        PermRow(
            label = "Notifications",
            ok = notificationsAllowed,
            actionLabel = if (notificationsAllowed) "granted" else "grant",
            onAction = { onGrant(PermKind.NOTIFICATIONS) },
            modifier = Modifier.testTag("perm_row_notifications"),
            detail = "Keeps long runs alive and visible",
        )
    }
}

/** Chat permission sheet content: mode rows and the Dart footnote only.
 * Status rows and the Refresh action live in Settings' Permissions card. */
@Composable
fun PermissionSheetContent(
    settings: Settings,
    onPickMode: (PermissionMode) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .testTag("permission_sheet"),
    ) {
        PermissionModeSection(current = settings.permissionMode, onPick = onPickMode)
    }
}

/** Bottom-sheet style modal host for the permission mode picker: scrim behind
 * a content-height sheet, matching Dart's showModalBottomSheet. */
@Composable
fun PermissionSheetDialog(
    settings: Settings,
    onPickMode: (PermissionMode) -> Unit,
    onDismiss: () -> Unit,
) {
    Box(modifier = Modifier.fillMaxSize()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(androidx.compose.ui.graphics.Color(0x8A000000))
                .clickable(onClick = onDismiss)
                .testTag("sheet_scrim"),
        )
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .pointerInput(Unit) { detectTapGestures { } }
                .background(AppPalette.panel, RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp)),
        ) {
            // Material 3 modal bottom-sheet drag handle, same as Flutter's
            // showDragHandle: 32x4, onSurfaceVariant @ 40%, 16dp above/below.
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 16.dp),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier
                        .size(width = 32.dp, height = 4.dp)
                        .background(
                            androidx.compose.ui.graphics.Color(0xFFCAC4D0).copy(alpha = 0.4f),
                            RoundedCornerShape(2.dp),
                        ),
                )
            }
            PermissionSheetContent(
                settings = settings,
                onPickMode = onPickMode,
                modifier = Modifier.navigationBarsPadding(),
            )
        }
    }
}
