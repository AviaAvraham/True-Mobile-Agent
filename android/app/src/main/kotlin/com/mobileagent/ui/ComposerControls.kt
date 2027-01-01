// Kotlin - ui/ComposerControls.kt - composer card + attach/mic/send/permission controls
// Ported from lib/ui/chat_screen.dart (AttachButton, ComposerCard, MicButton,
// SendButton, PermissionChip) for Phase 7b.
package com.mobileagent.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mobileagent.model.PermissionMode
import com.mobileagent.ui.theme.AppPalette

/** Visual values for the primary control; exposed so the enabled/disabled
 * colours are testable without reading Material internals. */
data class SendButtonStyle(val background: Color, val foreground: Color)

const val SEND_BUTTON_SIZE_DP = 46
const val SEND_BUTTON_RADIUS_DP = 16

fun sendButtonStyle(stopping: Boolean, enabled: Boolean): SendButtonStyle = when {
    stopping -> SendButtonStyle(AppPalette.dangerSoft, AppPalette.danger)
    enabled -> SendButtonStyle(AppPalette.accent, AppPalette.onAccent)
    else -> SendButtonStyle(
        AppPalette.sendFill.copy(alpha = 0.34f),
        AppPalette.ink.copy(alpha = 0.55f),
    )
}

fun audioModeButtonStyle(active: Boolean): SendButtonStyle =
    if (active) {
        SendButtonStyle(AppPalette.accent, AppPalette.onAccent)
    } else {
        SendButtonStyle(AppPalette.panelHi, AppPalette.text)
    }

/** The "+" control at the leading edge of the composer. Reads ✕ while its
 * popup is open, so the same spot closes it. */
@Composable
fun AttachButton(
    open: Boolean,
    busy: Boolean,
    onTap: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .size(36.dp)
            .clip(RoundedCornerShape(20.dp))
            .clickable(enabled = !busy, onClick = onTap)
            .semantics {
                contentDescription = if (open) "Close attach menu" else "Attach"
                role = Role.Button
            }
            .testTag("attach_button"),
        contentAlignment = Alignment.Center,
    ) {
        if (busy) {
            AppSpinner(
                modifier = Modifier.testTag("attach_spinner"),
                size = 16.dp,
                strokeWidth = 1.4.dp,
            )
        } else {
            AppIcon(
                icon = if (open) AppIcons.Close else AppIcons.Add,
                contentDescription = null,
                size = if (open) 19.dp else 23.dp,
                tint = AppPalette.dim,
                modifier = Modifier.testTag(if (open) "attach_icon_close" else "attach_icon_add"),
            )
        }
    }
}

/** Dictation. Lights up while the native recogniser is working. */
@Composable
fun MicButton(
    onTap: (() -> Unit)?,
    modifier: Modifier = Modifier,
    listening: Boolean = false,
) {
    Box(
        modifier = modifier
            .size(width = 38.dp, height = 46.dp)
            .clip(RoundedCornerShape(20.dp))
            .clickable(enabled = onTap != null, onClick = { onTap?.invoke() })
            .semantics {
                contentDescription = if (listening) "Listening" else "Dictate"
                role = Role.Button
            }
            .testTag("mic_button"),
        contentAlignment = Alignment.Center,
    ) {
        if (listening) {
            AppSpinner(
                modifier = Modifier.testTag("mic_spinner"),
                size = 16.dp,
                strokeWidth = 1.4.dp,
            )
        } else {
            AppIcon(
                icon = AppIcons.Mic,
                contentDescription = null,
                size = 22.dp,
                tint = AppPalette.dim,
            )
        }
    }
}

/** The send/stop square (46dp). Enabled send fills with the accent; a live
 * run with an empty field becomes the soft danger stop square. When idle and
 * empty, [ComposerCard] swaps this slot to [AudioModeButton]. */
@Composable
fun SendButton(
    stopping: Boolean,
    enabled: Boolean,
    running: Boolean,
    onSend: () -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val label = when {
        stopping -> "Stop run"
        running -> "Queue message"
        else -> "Send message"
    }
    val tag = if (stopping) "stop_button" else "send_button"
    val style = sendButtonStyle(stopping, enabled)
    val canClick = stopping || enabled
    Box(
        modifier = modifier
            .size(SEND_BUTTON_SIZE_DP.dp)
            .clip(RoundedCornerShape(SEND_BUTTON_RADIUS_DP.dp))
            .background(style.background)
            .clickable(enabled = canClick) { if (stopping) onStop() else onSend() }
            .semantics {
                contentDescription = label
                role = Role.Button
                if (!canClick) disabled()
            }
            .testTag(tag),
        contentAlignment = Alignment.Center,
    ) {
        AppIcon(
            icon = if (stopping) AppIcons.Stop else AppIcons.ArrowUp,
            contentDescription = null,
            size = 23.dp,
            tint = style.foreground,
        )
    }
}

@Composable
fun AudioModeButton(
    active: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val style = audioModeButtonStyle(active)
    val bg = if (enabled) style.background else style.background.copy(alpha = 0.45f)
    val fg = if (enabled) style.foreground else style.foreground.copy(alpha = 0.45f)
    val label = if (active) "Exit audio mode" else "Audio mode"
    Box(
        modifier = modifier
            .size(SEND_BUTTON_SIZE_DP.dp)
            .clip(RoundedCornerShape(SEND_BUTTON_RADIUS_DP.dp))
            .background(bg)
            .clickable(enabled = enabled, onClick = onToggle)
            .semantics {
                contentDescription = label
                role = Role.Button
                if (!enabled) disabled()
            }
            .testTag("audio_mode_button"),
        contentAlignment = Alignment.Center,
    ) {
        AppIcon(
            icon = AppIcons.VoiceChat,
            contentDescription = null,
            size = 22.dp,
            tint = fg,
        )
    }
}

/** Current permission mode in the composer ("Manual ∨"). Tapping opens the
 * permission-mode sheet. */
@Composable
fun PermissionChip(
    mode: PermissionMode,
    onTap: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val chipColor = when (mode) {
        PermissionMode.MANUAL -> AppPalette.warn
        PermissionMode.AUTO -> AppPalette.accent
        PermissionMode.UNRESTRICTED -> AppPalette.danger
    }
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(20.dp))
            .background(chipColor.copy(alpha = 0.16f), RoundedCornerShape(20.dp))
            .border(1.dp, chipColor.copy(alpha = 0.6f), RoundedCornerShape(20.dp))
            .clickable(onClick = onTap)
            .semantics {
                contentDescription = "Permission mode: ${mode.label}"
                role = Role.Button
            }
            .padding(horizontal = 9.dp, vertical = 6.dp)
            .testTag("permission_chip"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = mode.label,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = AppPalette.mono(size = 11f, color = chipColor),
            modifier = Modifier.weight(1f, fill = false),
        )
        AppIcon(
            icon = AppIcons.ArrowDropDown,
            contentDescription = null,
            size = 16.dp,
            tint = chipColor,
        )
    }
}

/**
 * A stable composer tree: the field always occupies the same slot above one
 * controls row (`+ · permission · model · spacer · mic · primary`), where the
 * 46dp primary slot switches between [AudioModeButton] (idle + empty),
 * [SendButton] (has text/attachments), and Stop (running + empty). The chips
 * are permanent residents of that row, never focus- or text-conditional.
 */
@Composable
fun ComposerCard(
    value: androidx.compose.ui.text.input.TextFieldValue,
    onValueChange: (androidx.compose.ui.text.input.TextFieldValue) -> Unit,
    focusRequester: FocusRequester,
    attach: @Composable () -> Unit,
    chips: @Composable RowScope.() -> Unit,
    running: Boolean,
    hasAttachments: Boolean,
    onMic: () -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
    listening: Boolean = false,
    audioMode: Boolean = false,
    onToggleAudioMode: () -> Unit = {},
) {
    val hasText = value.text.trim().isNotEmpty()
    val hasContent = hasText || hasAttachments
    val stopping = running && !hasContent
    val showAudioMode = !running && !hasContent
    val canSend = running || hasContent
    val shape = RoundedCornerShape(22.dp)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(AppPalette.panel, shape)
            .border(1.dp, AppPalette.line, shape)
            .padding(start = 6.dp, top = 3.dp, end = 7.dp, bottom = 3.dp)
            .testTag("composer_card"),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 10.dp, top = 4.dp, end = 10.dp),
        ) {
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                modifier = Modifier
                    .fillMaxWidth()
                    .focusRequester(focusRequester)
                    .testTag("chat_input")
                    .semantics { contentDescription = "Message" },
                textStyle = TextStyle(fontSize = 15.sp, color = AppPalette.text),
                cursorBrush = SolidColor(AppPalette.accent),
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                minLines = 1,
                maxLines = 5,
                decorationBox = { inner ->
                    Box(
                        modifier = Modifier.padding(vertical = 10.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        if (value.text.isEmpty()) {
                            Text(
                                text = "Message",
                                style = TextStyle(fontSize = 15.sp, color = AppPalette.dim),
                                modifier = Modifier.testTag("chat_input_hint"),
                            )
                        }
                        inner()
                    }
                },
            )
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 2.dp, end = 2.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            attach()
            Spacer(Modifier.width(6.dp))
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                content = chips,
            )
            Spacer(Modifier.width(6.dp))
            MicButton(
                listening = listening,
                onTap = if (listening || audioMode) null else onMic,
            )
            Spacer(Modifier.width(2.dp))
            if (showAudioMode) {
                AudioModeButton(
                    active = audioMode,
                    enabled = !listening,
                    onToggle = onToggleAudioMode,
                )
            } else {
                SendButton(
                    stopping = stopping,
                    enabled = canSend || stopping,
                    running = running,
                    onSend = onSend,
                    onStop = onStop,
                )
            }
        }
    }
}
