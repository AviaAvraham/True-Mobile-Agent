// Kotlin - ui/Widgets.kt - shared visual pieces (ported from lib/ui/widgets.dart)
@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package com.mobileagent.ui

import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.mobileagent.model.Attachment
import com.mobileagent.model.ChatMessage
import com.mobileagent.model.Role as MsgRole
import com.mobileagent.model.Settings
import com.mobileagent.model.Usage
import com.mobileagent.model.canMoveToBackground
import com.mobileagent.model.commandTitleFromArgs
import com.mobileagent.model.formatElapsed
import com.mobileagent.model.isRunningText
import com.mobileagent.ui.theme.AppPalette
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.Instant

/** Expanded/collapsed choice the user made by tapping an inline activity or
 * thinking line, keyed by entry id so it survives rebuilds and remounts. */
object TurnPanelState {
    private val forced = mutableStateMapOf<String, Boolean>()

    fun isExpanded(key: String): Boolean = forced[key] ?: false

    fun toggle(key: String) {
        forced[key] = !isExpanded(key)
    }

    fun clearForTests() {
        forced.clear()
    }
}

@Composable
fun AppSpinner(
    modifier: Modifier = Modifier,
    size: Dp = 12.dp,
    strokeWidth: Dp = 1.3.dp,
    color: Color = AppPalette.accent,
) {
    CircularProgressIndicator(
        modifier = modifier.size(size),
        color = color,
        strokeWidth = strokeWidth,
    )
}

@Composable
fun AppIcon(
    icon: ImageVector,
    contentDescription: String?,
    modifier: Modifier = Modifier,
    size: Dp = 16.dp,
    tint: Color = AppPalette.dim,
) {
    Icon(
        imageVector = icon,
        contentDescription = contentDescription,
        modifier = modifier.size(size),
        tint = tint,
    )
}

@Composable
fun IconAction(
    icon: ImageVector,
    tooltip: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = 14.dp,
    padding: Dp = 10.dp,
    tint: Color = AppPalette.dim,
    enabled: Boolean = true,
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .semantics {
                contentDescription = tooltip
                role = Role.Button
            }
            .padding(padding),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(size),
            tint = if (enabled) tint else tint.copy(alpha = 0.4f),
        )
    }
}

@Composable
fun MessageView(
    message: ChatMessage,
    modifier: Modifier = Modifier,
    showUsage: Boolean = false,
    showCopy: Boolean = true,
    onEdit: ((ChatMessage) -> Unit)? = null,
    onCopy: ((String) -> Unit)? = null,
) {
    val clipboard = LocalClipboardManager.current
    val copy: (String) -> Unit = onCopy ?: { text -> clipboard.setText(AnnotatedString(text)) }
    val tag = when (message.role) {
        MsgRole.USER -> "message_user"
        MsgRole.ASSISTANT -> "message_assistant"
        else -> null
    }
    val wrapper = if (tag != null) modifier.fillMaxWidth().testTag(tag) else modifier
    when (message.role) {
        MsgRole.USER -> UserBubble(message, onEdit, copy, wrapper)
        MsgRole.ASSISTANT -> {
            if (message.text.startsWith("[background command]")) {
                Box(wrapper) { AppNote(message.text) }
            } else {
                Box(wrapper) {
                    AssistantBody(message, showUsage, showCopy, copy)
                }
            }
        }
        MsgRole.SYSTEM, MsgRole.TOOL -> Box(wrapper) {}
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun UserBubble(
    message: ChatMessage,
    onEdit: ((ChatMessage) -> Unit)?,
    onCopy: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val hasText = message.text.trim().isNotEmpty()
    Column(
        modifier = modifier.padding(start = 36.dp, bottom = 12.dp),
        horizontalAlignment = Alignment.End,
    ) {
        Column(
            modifier = Modifier
                .background(AppPalette.accentSoft, RoundedCornerShape(16.dp))
                .border(
                    1.dp,
                    AppPalette.accent.copy(alpha = 0.35f),
                    RoundedCornerShape(16.dp),
                )
                .padding(horizontal = 13.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.End,
        ) {
            if (message.images.isNotEmpty()) {
                FlowRow(
                    modifier = Modifier.padding(bottom = if (hasText) 8.dp else 0.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    for (image in message.images) AttachmentThumb(attachment = image)
                }
            }
            if (hasText) {
                SelectionContainer {
                    Text(
                        text = message.text,
                        style = TextStyle(
                            color = AppPalette.text,
                            fontSize = 15.5.sp,
                            lineHeight = (15.5 * 1.4f).sp,
                        ),
                    )
                }
            }
        }
        if (hasText || message.edited) {
            Row(
                modifier = Modifier.padding(top = 2.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (message.edited) {
                    Text(
                        text = "edited",
                        modifier = Modifier.padding(end = 6.dp),
                        style = AppPalette.mono(size = 9.5f, color = AppPalette.dim),
                    )
                }
                if (hasText && onEdit != null) {
                    IconAction(
                        icon = AppIcons.Edit,
                        tooltip = "Edit and resend",
                        onClick = { onEdit(message) },
                    )
                }
                if (hasText) {
                    IconAction(
                        icon = AppIcons.Copy,
                        tooltip = "Copy",
                        onClick = { onCopy(message.text) },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AssistantBody(
    message: ChatMessage,
    showUsage: Boolean,
    showCopy: Boolean,
    onCopy: (String) -> Unit,
) {
    val text = message.text
    val streaming = message.streaming
    val showActions = showCopy && text.isNotEmpty() && !streaming
    Column(
        modifier = Modifier.padding(bottom = 14.dp, end = 8.dp),
        horizontalAlignment = Alignment.Start,
    ) {
        if (text.isNotEmpty()) {
            MarkdownView(
                text = text,
                color = if (message.isError) AppPalette.danger else AppPalette.text,
            )
        }
        if (streaming) {
            Box(Modifier.padding(top = 4.dp)) { BlinkingCursor() }
        }
        val attachments = message.images
        if (attachments.isNotEmpty()) {
            FlowRow(
                modifier = Modifier.padding(top = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                for (image in attachments) AttachmentThumb(attachment = image, size = 120.dp)
            }
        }
        val usage: Usage? = message.usage
        if (showUsage && usage != null && usage.total > 0) {
            val cached = if (usage.cached > 0) {
                " (${formatTokens(usage.cached)} cached)"
            } else {
                ""
            }
            Text(
                text = "${formatTokens(usage.prompt)} in$cached / ${formatTokens(usage.completion)} out",
                modifier = Modifier.padding(top = 6.dp),
                style = AppPalette.mono(size = 10f, color = AppPalette.dim),
            )
        }
        if (showActions) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                IconAction(
                    icon = AppIcons.Copy,
                    tooltip = "Copy",
                    onClick = { onCopy(message.text) },
                )
            }
        }
    }
}

@Composable
private fun AppNote(text: String) {
    Row(
        modifier = Modifier
            .padding(bottom = 10.dp, end = 8.dp)
            .testTag("app_note"),
        verticalAlignment = Alignment.Top,
    ) {
        Box(Modifier.padding(top = 1.dp)) {
            AppIcon(
                icon = AppIcons.Note,
                contentDescription = null,
                size = 13.dp,
                tint = AppPalette.dim,
                modifier = Modifier.testTag("app_note_icon"),
            )
        }
        Spacer(Modifier.width(7.dp))
        Text(
            text = text,
            style = AppPalette.mono(size = 11.5f, color = AppPalette.dim, lineHeight = 1.4f),
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun BlinkingCursor() {
    val transition = rememberInfiniteTransition(label = "cursor")
    val alpha by transition.animateFloat(
        initialValue = 1f,
        targetValue = 0f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 700, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "cursorAlpha",
    )
    Box(
        modifier = Modifier
            .width(8.dp)
            .height(15.dp)
            .background(AppPalette.accent.copy(alpha = alpha)),
    )
}

@Composable
fun ToolOutputBlock(
    message: ChatMessage,
    text: String? = null,
    args: String? = message.toolArgs,
    maxHeight: Dp? = null,
    modifier: Modifier = Modifier,
) {
    val output = text ?: message.text
    val argLine = args
    val running = isRunningText(output)
    val display = if (running) stripLiveMarker(output) else output
    val showOutput = display.trim().isNotEmpty()
    val showArgs = argLine != null && argLine.isNotEmpty() && argLine != "{}"
    // Dart capped expanded tool output at 40% of the screen height.
    val cap = maxHeight ?: (LocalConfiguration.current.screenHeightDp * 0.4f).dp
    val shape = RoundedCornerShape(10.dp)
    Box(
        modifier = modifier
            .padding(top = 2.dp, bottom = 6.dp)
            .fillMaxWidth()
            .background(AppPalette.ink, shape)
            .border(1.dp, AppPalette.line, shape)
            .padding(10.dp)
            .testTag("tool_output_block"),
    ) {
        Column(
            modifier = Modifier
                .heightIn(max = cap)
                .verticalScroll(rememberScrollState()),
        ) {
            if (showArgs) {
                Text(
                    text = "args  $argLine",
                    style = AppPalette.mono(size = 11f, color = AppPalette.dim),
                )
                Spacer(Modifier.height(8.dp))
            }
            if (showOutput) {
                Text(
                    text = display,
                    style = AppPalette.mono(
                        size = 11.5f,
                        color = if (message.isError) AppPalette.danger else AppPalette.text,
                    ),
                )
            }
        }
    }
}

@Composable
fun ThinkingInline(message: ChatMessage, modifier: Modifier = Modifier) {
    val key = "think:${message.id}"
    var expanded by remember(key) { mutableStateOf(TurnPanelState.isExpanded(key)) }
    val streaming = message.streaming
    val preview = budget(oneLine(message.reasoning.split('\n').first()))
    val label = "Thought: $preview, ${if (expanded) "expanded" else "collapsed"}"
    val toggle = {
        TurnPanelState.toggle(key)
        expanded = TurnPanelState.isExpanded(key)
    }
    Column(
        modifier = modifier.padding(bottom = 10.dp, end = 8.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = toggle)
                .semantics(mergeDescendants = true) {
                    contentDescription = label
                    role = Role.Button
                }
                .heightIn(min = 32.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(16.dp), contentAlignment = Alignment.Center) {
                if (streaming) {
                    AppSpinner(size = 16.dp)
                } else {
                    AppIcon(
                        icon = AppIcons.Thought,
                        contentDescription = null,
                        size = 16.dp,
                        tint = AppPalette.dim,
                    )
                }
            }
            Spacer(Modifier.width(10.dp))
            Text(
                text = "Thought",
                style = TextStyle(
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.W600,
                    color = AppPalette.text,
                ),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = preview,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
                style = AppPalette.mono(size = 12f, color = AppPalette.dim),
                modifier = Modifier.weight(1f),
            )
        }
        if (expanded) {
            ToolOutputBlock(
                message = message,
                text = message.reasoning,
                args = "",
            )
        }
    }
}

@Composable
fun ToolActivityGroup(
    calls: List<ChatMessage>,
    modifier: Modifier = Modifier,
    onBackgroundCommand: ((Int) -> Unit)? = null,
    clock: () -> Instant = { Instant.now() },
) {
    if (calls.isEmpty()) return
    val key = "tools:${calls.first().id}"
    var expanded by remember(key) { mutableStateOf(TurnPanelState.isExpanded(key)) }
    val openRows = remember { mutableStateMapOf<Int, Boolean>() }
    val activities = toolActivities(calls)
    var tools = 0
    var commands = 0
    var failed = 0
    for (a in activities) {
        if (a.kind == TurnActivityKind.COMMAND) commands++ else tools++
        if (a.failed) failed++
    }
    val liveCommand = activities.firstOrNull {
        it.kind == TurnActivityKind.COMMAND && isRunningText(it.message.text)
    }
    val liveTitle = liveCommand?.let { commandTitleFromArgs(it.message.toolArgs) }
    val liveLatestLine = liveCommand?.let { lastOutputLine(it.message.text) }
    val line = toolGroupLine(tools = tools, commands = commands, failed = failed)
    val live = calls.any { isRunningText(it.text) }
    val useLiveHeader = liveCommand != null && !expanded && liveTitle != null
    val headerLabel = if (useLiveHeader) {
        if (liveLatestLine == null) liveTitle!! else "$liveTitle · $liveLatestLine"
    } else {
        line
    }
    val toggle = {
        TurnPanelState.toggle(key)
        expanded = TurnPanelState.isExpanded(key)
    }
    val accent = AppPalette.accent
    val headerText = buildAnnotatedString {
        if (useLiveHeader) {
            withStyle(SpanStyle(color = AppPalette.text, fontWeight = FontWeight.W600)) {
                append(liveTitle ?: "")
            }
            if (liveLatestLine != null) {
                append(" · ")
                append(liveLatestLine)
            }
        } else {
            append(toolGroupLine(tools = tools, commands = commands))
        }
        if (failed > 0) {
            append(" · ")
            withStyle(SpanStyle(color = AppPalette.danger)) { append("$failed") }
            append(" failed")
        }
    }
    Column(modifier = modifier.padding(bottom = 10.dp, end = 8.dp)) {
        Row(
            modifier = Modifier.heightIn(min = 28.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(6.dp))
                    .clickable(onClick = toggle)
                    .semantics(mergeDescendants = true) {
                        contentDescription = "$headerLabel, ${if (expanded) "expanded" else "collapsed"}"
                        role = Role.Button
                    }
                    .testTag("tool_group_header"),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.size(12.dp), contentAlignment = Alignment.Center) {
                    if (live) AppSpinner(size = 12.dp)
                }
                Spacer(Modifier.width(8.dp))
                Text(
                    text = headerText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = TextStyle(fontSize = 13.sp, color = AppPalette.dim),
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(4.dp))
                AppIcon(
                    icon = if (expanded) AppIcons.ExpandMore else AppIcons.ChevronRight,
                    contentDescription = null,
                    size = 16.dp,
                    tint = AppPalette.dim,
                )
            }
            if (liveCommand != null && !expanded) {
                Box(Modifier.padding(start = 2.dp)) {
                    LiveCommandBadge(
                        message = liveCommand.message,
                        onBackgroundCommand = onBackgroundCommand,
                        clock = clock,
                    )
                }
            }
        }
        if (expanded) {
            Column(
                modifier = Modifier
                    .padding(top = 6.dp)
                    .fillMaxWidth()
                    .background(AppPalette.panel, RoundedCornerShape(14.dp))
                    .padding(horizontal = 14.dp, vertical = 8.dp),
            ) {
                for ((index, activity) in activities.withIndex()) {
                    TurnActivityRow(
                        activity = activity,
                        open = openRows[index] == true,
                        onToggle = { openRows[index] = !(openRows[index] ?: false) },
                        onBackgroundCommand = onBackgroundCommand,
                        clock = clock,
                    )
                }
            }
        }
    }
}

@Composable
private fun LiveCommandBadge(
    message: ChatMessage,
    onBackgroundCommand: ((Int) -> Unit)?,
    clock: () -> Instant = { Instant.now() },
) {
    if (!isRunningText(message.text)) return
    var now by remember { mutableStateOf(clock()) }
    // Output deltas change message.text every few hundred ms; keying the
    // ticker on the text would cancel/restart it forever and freeze elapsed
    // time + the Move-to-background button. Tick on the row id only and read
    // the latest message state inside the loop.
    val latest by rememberUpdatedState(message)
    LaunchedEffect(message.id) {
        while (isRunningText(latest.text)) {
            delay(1000)
            now = clock()
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            text = formatElapsed(message.createdAt, now),
            style = AppPalette.mono(size = 11f, color = AppPalette.dim),
        )
        if (canMoveToBackground(message, now)) {
            Box(Modifier.padding(start = 2.dp)) {
                Box(
                    modifier = Modifier
                        .size(30.dp)
                        .clip(CircleShape)
                        .clickable {
                            message.toolJobId?.let { onBackgroundCommand?.invoke(it) }
                        }
                        .semantics {
                            contentDescription = "Move to background"
                            role = Role.Button
                        }
                        .testTag("background_command_button"),
                    contentAlignment = Alignment.Center,
                ) {
                    AppIcon(
                        icon = AppIcons.Archive,
                        contentDescription = null,
                        size = 15.dp,
                        tint = AppPalette.dim,
                    )
                }
            }
        }
    }
}

/** Presentation values for one activity row (pure seam for style tests). */
data class ActivityPresentation(
    val label: String,
    val headingColor: Color,
    val previewColor: Color,
    val outputColor: Color,
    val iconColor: Color,
)

fun activityPresentation(activity: TurnActivity): ActivityPresentation {
    val failed = activity.failed
    return ActivityPresentation(
        label = if (failed) "${activity.heading} failed" else activity.heading,
        headingColor = if (failed) AppPalette.danger else AppPalette.text,
        previewColor = AppPalette.dim,
        outputColor = if (failed) AppPalette.danger else AppPalette.text,
        iconColor = if (failed) AppPalette.danger else AppPalette.dim,
    )
}

@Composable
private fun TurnActivityRow(
    activity: TurnActivity,
    open: Boolean,
    onToggle: () -> Unit,
    onBackgroundCommand: ((Int) -> Unit)?,
    clock: () -> Instant = { Instant.now() },
) {
    val message = activity.message
    val failed = activity.failed
    val running = activity.running
    val presentation = activityPresentation(activity)
    val label = presentation.label
    val isThought = activity.kind == TurnActivityKind.THOUGHT
    val isCommand = activity.kind == TurnActivityKind.COMMAND
    val command = if (isCommand) activity.command else null
    val preview = if (command != null) oneLine(command) else activity.preview
    val semanticsPreview = command ?: preview
    val icon: @Composable (Modifier) -> Unit = { mod ->
        Box(mod.size(16.dp), contentAlignment = Alignment.Center) {
            if (running) {
                AppSpinner(size = 16.dp)
            } else {
                val vector = when (activity.kind) {
                    TurnActivityKind.TOOL -> AppIcons.Build
                    TurnActivityKind.COMMAND -> AppIcons.Terminal
                    TurnActivityKind.THOUGHT -> AppIcons.Thought
                }
                AppIcon(
                    icon = vector,
                    contentDescription = null,
                    size = 16.dp,
                    tint = presentation.iconColor,
                    modifier = Modifier.testTag("activity_icon_${activity.kind.name}"),
                )
            }
        }
    }
    Column {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(onClick = onToggle)
                    .semantics(mergeDescendants = true) {
                        contentDescription = "$label: $semanticsPreview"
                        role = Role.Button
                    }
                    .heightIn(min = 32.dp),
                verticalArrangement = Arrangement.Center,
            ) {
                if (command != null) {
                    Column {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            icon(Modifier)
                            Spacer(Modifier.width(10.dp))
                            Text(
                                text = label,
                                style = TextStyle(
                                    fontSize = 12.5.sp,
                                    fontWeight = FontWeight.W600,
                                    color = presentation.headingColor,
                                ),
                                modifier = Modifier.weight(1f).testTag("command_row_title"),
                            )
                        }
                        Text(
                            text = preview,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                            style = AppPalette.mono(size = 12f, color = presentation.previewColor),
                            modifier = Modifier.padding(start = 26.dp, top = 2.dp, bottom = 4.dp).testTag("command_row_command"),
                        )
                    }
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        icon(Modifier)
                        Spacer(Modifier.width(10.dp))
                        Text(
                            text = label,
                            style = TextStyle(
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.W600,
                                color = presentation.headingColor,
                            ),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = preview,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                            style = AppPalette.mono(size = 12f, color = presentation.previewColor),
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
            LiveCommandBadge(
                message = message,
                onBackgroundCommand = onBackgroundCommand,
                clock = clock,
            )
        }
        if (open) {
            ToolOutputBlock(
                message = message,
                text = if (isThought) message.reasoning else null,
                args = if (isThought || isCommand) "" else message.toolArgs,
            )
        }
    }
}

@Composable
fun AttachmentThumb(
    attachment: Attachment,
    modifier: Modifier = Modifier,
    size: Dp = 84.dp,
) {
    val bitmap: ImageBitmap? = remember(attachment.base64) {
        if (attachment.base64.isEmpty()) {
            null
        } else {
            try {
                val bytes = Base64.decode(attachment.base64, Base64.DEFAULT)
                if (bytes.isEmpty()) null else {
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
                }
            } catch (_: Throwable) {
                null
            }
        }
    }
    var previewOpen by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(10.dp)
    if (bitmap == null) {
        Box(
            modifier = modifier
                .size(size)
                .background(AppPalette.panelHi, shape)
                .border(1.dp, AppPalette.line, shape)
                .testTag("attachment_thumb"),
            contentAlignment = Alignment.Center,
        ) {
            AppIcon(
                icon = AppIcons.BrokenImage,
                contentDescription = "Image unavailable",
                size = 18.dp,
                tint = AppPalette.dim,
            )
        }
    } else {
        Image(
            bitmap = bitmap,
            contentDescription = attachment.label ?: "Image attachment",
            contentScale = ContentScale.Crop,
            modifier = modifier
                .size(size)
                .clip(shape)
                .clickable { previewOpen = true }
                .testTag("attachment_thumb"),
        )
        if (previewOpen) {
            // Dart's attachment preview was an InteractiveViewer: pinch to
            // zoom and drag to pan, tap to dismiss.
            var scale by remember { mutableStateOf(1f) }
            var offset by remember { mutableStateOf(Offset.Zero) }
            Dialog(onDismissRequest = { previewOpen = false }) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.92f))
                        .pointerInput(Unit) {
                            detectTransformGestures { _, pan, zoom, _ ->
                                val next = (scale * zoom).coerceIn(1f, 5f)
                                scale = next
                                offset = if (next > 1f) offset + pan else Offset.Zero
                            }
                        }
                        .clickable { previewOpen = false },
                    contentAlignment = Alignment.Center,
                ) {
                    Image(
                        bitmap = bitmap,
                        contentDescription = attachment.label ?: "Image attachment",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxWidth()
                            .graphicsLayer {
                                scaleX = scale
                                scaleY = scale
                                translationX = offset.x
                                translationY = offset.y
                            },
                    )
                }
            }
        }
    }
}

@Composable
fun EmptyHero(
    onSuggestion: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(
                modifier = Modifier
                    .size(56.dp)
                    .background(AppPalette.panel, RoundedCornerShape(16.dp))
                    .border(1.dp, AppPalette.line, RoundedCornerShape(16.dp)),
                contentAlignment = Alignment.Center,
            ) {
                AppIcon(
                    icon = AppIcons.Sparkles,
                    contentDescription = null,
                    size = 26.dp,
                    tint = AppPalette.accent,
                )
            }
            Spacer(Modifier.height(18.dp))
            Text(
                text = "What should I do on your phone?",
                style = TextStyle(
                    fontSize = 19.sp,
                    fontWeight = FontWeight.W600,
                    color = AppPalette.text,
                ),
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = "Files, photos, apps, the screen itself.\nI can look, and I can act.",
                style = TextStyle(
                    fontSize = 13.5.sp,
                    color = AppPalette.dim,
                    lineHeight = (13.5 * 1.5f).sp,
                ),
            )
            Spacer(Modifier.height(26.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (suggestion in EMPTY_HERO_SUGGESTIONS) {
                    Box(
                        modifier = Modifier
                            .background(AppPalette.panel, RoundedCornerShape(20.dp))
                            .border(1.dp, AppPalette.line, RoundedCornerShape(20.dp))
                            .clickable { onSuggestion(suggestion) }
                            .padding(horizontal = 13.dp, vertical = 9.dp),
                    ) {
                        Text(
                            text = suggestion,
                            style = TextStyle(fontSize = 12.5.sp, color = AppPalette.text),
                        )
                    }
                }
            }
        }
    }
}

val EMPTY_HERO_SUGGESTIONS: List<String> = listOf(
    "What is in my Downloads folder?",
    "Find my latest screenshot and tell me what it shows",
    "Clean up duplicates in DCIM",
    "Open WhatsApp and message the first chat",
)

@Composable
fun SectionCard(
    title: String,
    modifier: Modifier = Modifier,
    trailing: (@Composable () -> Unit)? = null,
    children: @Composable () -> Unit,
) {
    val shape = RoundedCornerShape(18.dp)
    Column(
        modifier = modifier
            .padding(bottom = 14.dp)
            .fillMaxWidth()
            .shadow(14.dp, shape, ambientColor = Color(0x33000000), spotColor = Color(0x33000000))
            .background(AppPalette.panel, shape)
            .border(1.dp, AppPalette.line, shape)
            .padding(16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = title.uppercase(),
                style = AppPalette.mono(
                    size = 10.5f,
                    color = AppPalette.dim,
                    letterSpacing = 1.1f,
                ),
                modifier = Modifier.weight(1f),
            )
            trailing?.invoke()
        }
        Spacer(Modifier.height(12.dp))
        children()
    }
}

@Composable
fun PermRow(
    label: String,
    ok: Boolean,
    actionLabel: String,
    onAction: () -> Unit,
    modifier: Modifier = Modifier,
    detail: String? = null,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(bottom = 10.dp)
            .semantics { contentDescription = "$label: ${if (ok) "granted" else "not granted"}" },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AppIcon(
            icon = if (ok) AppIcons.CheckCircle else AppIcons.RadioUnchecked,
            contentDescription = null,
            size = 16.dp,
            tint = if (ok) AppPalette.ok else AppPalette.warn,
        )
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(text = label, style = TextStyle(fontSize = 14.sp, color = AppPalette.text))
            if (detail != null) {
                Text(
                    text = detail,
                    style = TextStyle(fontSize = 11.5.sp, color = AppPalette.dim),
                )
            }
        }
        Box(
            modifier = Modifier
                .clickable(onClick = onAction)
                .semantics { role = Role.Button }
                .padding(horizontal = 8.dp, vertical = 6.dp),
        ) {
            Text(
                text = actionLabel,
                style = TextStyle(
                    fontSize = 12.5.sp,
                    color = if (ok) AppPalette.dim else AppPalette.accent,
                ),
            )
        }
    }
}

@Composable
fun ModelChip(
    model: String,
    onTap: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .widthIn(max = 126.dp)
            .clip(RoundedCornerShape(20.dp))
            .clickable(onClick = onTap)
            .semantics {
                contentDescription = "Model: $model"
                role = Role.Button
            }
            .background(AppPalette.panelHi, RoundedCornerShape(20.dp))
            .border(1.dp, AppPalette.line, RoundedCornerShape(20.dp))
            .padding(horizontal = 10.dp, vertical = 6.dp)
            .testTag("model_chip"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AppIcon(
            icon = AppIcons.Memory,
            contentDescription = null,
            size = 13.dp,
            tint = AppPalette.dim,
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = modelChipLabel(model),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = AppPalette.mono(size = 11f, color = AppPalette.text),
            modifier = Modifier.weight(1f, fill = false),
        )
        AppIcon(
            icon = AppIcons.ArrowDropDown,
            contentDescription = null,
            size = 15.dp,
            tint = AppPalette.dim,
        )
    }
}

@Composable
fun EffortChip(
    settings: Settings,
    model: com.mobileagent.model.ModelInfo?,
    onChanged: (String?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val info = model ?: return
    if (info.efforts.isEmpty()) return
    val current = settings.effortFor(info.id) ?: ""
    val label = if (current.isEmpty()) "auto" else current
    val levels = listOf("") + info.efforts
    val index = levels.indexOf(current)
    val next = levels[(index + 1) % levels.size]
    Row(
        modifier = modifier
            .padding(start = 6.dp)
            .clip(RoundedCornerShape(20.dp))
            .clickable { onChanged(next.ifEmpty { null }) }
            .background(AppPalette.panelHi, RoundedCornerShape(20.dp))
            .border(1.dp, AppPalette.line, RoundedCornerShape(20.dp))
            .padding(horizontal = 9.dp, vertical = 6.dp)
            .testTag("effort_chip"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AppIcon(
            icon = AppIcons.Tune,
            contentDescription = null,
            size = 12.dp,
            tint = AppPalette.dim,
        )
        Spacer(Modifier.width(5.dp))
        Text(
            text = label,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = AppPalette.mono(size = 11f, color = AppPalette.text),
        )
    }
}

// ---- floating bottom notices ------------------------------------------------

private const val APP_NOTICE_FADE_MS = 160
const val APP_NOTICE_COPY_DURATION_MS = 900L

enum class AppNoticeTone {
    INFO,
    SUCCESS,
    ERROR;

    val dotColor: Color
        get() = when (this) {
            INFO -> AppPalette.accent
            SUCCESS -> AppPalette.ok
            ERROR -> AppPalette.danger
        }

    val borderColor: Color
        get() = when (this) {
            INFO -> AppPalette.line
            SUCCESS -> AppPalette.ok.copy(alpha = 0.45f)
            ERROR -> AppPalette.danger.copy(alpha = 0.55f)
        }

    val defaultDurationMs: Long
        get() = when (this) {
            ERROR -> 6_000L
            INFO, SUCCESS -> 4_000L
        }
}

data class AppNoticeEntry(
    val id: Long,
    val message: String,
    val tone: AppNoticeTone,
    val durationMs: Long,
)

class AppNoticeState {
    private var seq = 0L

    var entry by mutableStateOf<AppNoticeEntry?>(null)
        private set

    var visible by mutableStateOf(false)
        private set

    fun show(
        message: String,
        tone: AppNoticeTone = AppNoticeTone.INFO,
        durationMs: Long = tone.defaultDurationMs,
    ) {
        seq += 1L
        entry = AppNoticeEntry(
            id = seq,
            message = message,
            tone = tone,
            durationMs = durationMs.coerceAtLeast(100L),
        )
        visible = true
    }

    fun dismiss() {
        visible = false
    }
}

val LocalAppNotice = compositionLocalOf<AppNoticeState?> { null }

@Composable
fun rememberAppNoticeState(): AppNoticeState = remember { AppNoticeState() }

/**
 * Provides a shared [AppNoticeState] and renders the floating bottom notice
 * banner above [content] (including in-tree sheets and overlays within the
 * activity window). Idempotent when nested so screens work standalone in tests
 * while sharing a single root host under [RootView].
 */
@Composable
fun ProvideAppNotice(
    state: AppNoticeState? = null,
    content: @Composable () -> Unit,
) {
    val existing = LocalAppNotice.current
    if (existing != null && state == null) {
        content()
        return
    }
    val hostState = state ?: rememberAppNoticeState()
    CompositionLocalProvider(LocalAppNotice provides hostState) {
        Box(modifier = Modifier.fillMaxSize()) {
            content()
            AppNoticeHost(
                state = hostState,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .imePadding()
                    .navigationBarsPadding()
                    .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
            )
        }
    }
}

@Composable
fun AppNoticeHost(
    state: AppNoticeState,
    modifier: Modifier = Modifier,
) {
    val current = state.entry
    LaunchedEffect(current?.id, state.visible) {
        if (current != null && state.visible) {
            delay(current.durationMs)
            state.dismiss()
        }
    }
    AnimatedVisibility(
        visible = state.visible && current != null,
        modifier = modifier,
        enter = fadeIn(animationSpec = tween(APP_NOTICE_FADE_MS)),
        exit = fadeOut(animationSpec = tween(APP_NOTICE_FADE_MS)),
    ) {
        val active = current ?: return@AnimatedVisibility
        val shape = RoundedCornerShape(14.dp)
        Row(
            modifier = Modifier
                .widthIn(max = 520.dp)
                .fillMaxWidth()
                .defaultMinSize(minHeight = 48.dp)
                .shadow(elevation = 8.dp, shape = shape)
                .clip(shape)
                .background(AppPalette.panelHi, shape)
                .border(1.dp, active.tone.borderColor, shape)
                .semantics {
                    liveRegion = if (active.tone == AppNoticeTone.ERROR) {
                        LiveRegionMode.Assertive
                    } else {
                        LiveRegionMode.Polite
                    }
                }
                .pointerInput(active.id) {
                    var dragY = 0f
                    detectVerticalDragGestures(
                        onDragStart = { dragY = 0f },
                        onVerticalDrag = { change, dragAmount ->
                            dragY += dragAmount
                            if (dragY > 20.dp.toPx()) {
                                change.consume()
                                state.dismiss()
                            }
                        },
                    )
                }
                .clickable(
                    enabled = state.visible,
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClickLabel = "Dismiss",
                    role = Role.Button,
                    onClick = { state.dismiss() },
                )
                .padding(horizontal = 14.dp, vertical = 12.dp)
                .testTag("app_notice"),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .background(active.tone.dotColor, CircleShape)
                    .testTag("app_notice_dot"),
            )
            Spacer(Modifier.width(10.dp))
            Text(
                text = active.message,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
                style = TextStyle(
                    fontSize = 13.sp,
                    lineHeight = (13 * 1.35f).sp,
                    color = AppPalette.text,
                ),
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(10.dp))
            AppIcon(
                icon = AppIcons.Close,
                contentDescription = null,
                size = 16.dp,
                tint = AppPalette.dim,
            )
        }
    }
}

internal fun openLinkErrorNotice(error: Throwable): String =
    error.message?.trim()?.takeIf { it.isNotEmpty() } ?: "Could not open that link"

internal fun launchOpenExternalUrl(
    scope: CoroutineScope,
    notices: AppNoticeState,
    url: String,
    opener: suspend (String) -> Unit,
) {
    scope.launch {
        try {
            opener(url)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            notices.show(openLinkErrorNotice(e), tone = AppNoticeTone.ERROR)
        }
    }
}
