// Kotlin - ui/PermissionsSheet.kt - shared permission mode + permission rows
// Ported from lib/ui/chat_screen.dart `_showPermissions` and the permission
// card in lib/ui/settings_screen.dart (Phase 7b; Settings 7c reuses the rows).
package com.mobileagent.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
                    .clickable { onPick(mode) }
                    .semantics { role = Role.Button }
                    .padding(horizontal = 18.dp, vertical = 10.dp)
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

/** Combined permission sheet content: mode rows first, status rows below. */
@Composable
fun PermissionSheetContent(
    settings: Settings,
    allFiles: Boolean,
    screenControl: Boolean,
    mediaAccess: Boolean,
    calendarAccess: Boolean,
    notificationsAllowed: Boolean,
    onPickMode: (PermissionMode) -> Unit,
    onGrant: (PermKind) -> Unit,
    modifier: Modifier = Modifier,
    onRefresh: () -> Unit = {},
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .testTag("permission_sheet"),
    ) {
        Spacer(Modifier.height(4.dp))
        PermissionModeSection(current = settings.permissionMode, onPick = onPickMode)
        PermissionsStatusSection(
            allFiles = allFiles,
            screenControl = screenControl,
            mediaAccess = mediaAccess,
            calendarAccess = calendarAccess,
            notificationsAllowed = notificationsAllowed,
            onGrant = onGrant,
            onRefresh = onRefresh,
            modifier = Modifier.padding(horizontal = 8.dp),
        )
    }
}

/** Bottom-sheet style modal host for the shared permission sheet. */
@Composable
fun PermissionSheetDialog(
    settings: Settings,
    allFiles: Boolean,
    screenControl: Boolean,
    mediaAccess: Boolean,
    calendarAccess: Boolean,
    notificationsAllowed: Boolean,
    onPickMode: (PermissionMode) -> Unit,
    onGrant: (PermKind) -> Unit,
    onRefresh: () -> Unit,
    onDismiss: () -> Unit,
) {
    Box(modifier = Modifier.fillMaxSize()) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.15f)
                .background(androidx.compose.ui.graphics.Color.Black.copy(alpha = 0.45f))
                .clickable(onClick = onDismiss)
                .testTag("sheet_scrim"),
        )
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .fillMaxHeight(0.85f)
                .background(AppPalette.panel, RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp)),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 10.dp, bottom = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier
                        .size(width = 36.dp, height = 4.dp)
                        .background(AppPalette.line, RoundedCornerShape(2.dp)),
                )
            }
            PermissionSheetContent(
                settings = settings,
                allFiles = allFiles,
                screenControl = screenControl,
                mediaAccess = mediaAccess,
                calendarAccess = calendarAccess,
                notificationsAllowed = notificationsAllowed,
                onPickMode = onPickMode,
                onGrant = onGrant,
                onRefresh = onRefresh,
                modifier = Modifier.weight(1f),
            )
        }
    }
}
