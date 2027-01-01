// Kotlin - ui/ChatScreen.kt - main conversation (Phase 7b: full composer row,
// attach menu, dictation, per-thread drafts, permission + model sheets)
package com.mobileagent.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mobileagent.agent.AppState
import com.mobileagent.agent.AudioModePhase
import com.mobileagent.agent.ChatState
import com.mobileagent.agent.PermKind
import com.mobileagent.model.Attachment
import com.mobileagent.model.ChatMessage
import com.mobileagent.model.ModelInfo
import com.mobileagent.model.PermissionMode
import com.mobileagent.model.Settings
import com.mobileagent.model.ThreadMeta
import com.mobileagent.model.formatLocationSnippet
import com.mobileagent.model.modelDisplayName
import com.mobileagent.ui.theme.AppPalette
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private const val RUN_COMMAND_STATUS = "run command"

@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun ChatScreen(
    appState: AppState,
    modifier: Modifier = Modifier,
    active: Boolean = true,
    onOpenSettings: () -> Unit = {},
) {
    val state by appState.state.collectAsState()
    val settings by appState.settings.collectAsState()
    val catalog by appState.catalog.collectAsState()
    val allFiles by appState.allFiles.collectAsState()
    val screenControl by appState.screenControl.collectAsState()
    val mediaAccess by appState.mediaAccess.collectAsState()
    val calendarAccess by appState.calendarAccess.collectAsState()
    val notificationsAllowed by appState.notificationsAllowed.collectAsState()
    val externalPrompt by appState.pendingExternalPrompt.collectAsState()
    val speakingMessageId by appState.speakingMessageId.collectAsState()
    val audioMode by appState.audioMode.collectAsState()
    val audioPhase by appState.audioPhase.collectAsState()
    val scope = rememberCoroutineScope()
    val drawerState = rememberAppDrawerState()
    val bridge = LocalUiBridge.current

    BackHandler(enabled = active && drawerState.isOpen) { drawerState.close() }

    ChatContent(
        state = state,
        modifier = modifier,
        active = active,
        settings = settings,
        catalog = catalog,
        allFiles = allFiles,
        screenControl = screenControl,
        mediaAccess = mediaAccess,
        calendarAccess = calendarAccess,
        notificationsAllowed = notificationsAllowed,
        pendingExternalPrompt = externalPrompt,
        speakingMessageId = speakingMessageId,
        audioMode = audioMode,
        audioPhase = audioPhase,
        onSend = { text, images -> scope.launch { appState.send(text, images) } },
        onStop = { appState.stop() },
        onToggleSpeak = { msg -> appState.toggleSpeakMessage(msg.id, msg.text) },
        onToggleAudioMode = { appState.toggleAudioMode() },
        onExitAudioMode = { appState.stopAudioMode() },
        onQueue = { text, images -> appState.queue(text, images) },
        onEditMessage = { id, text, images ->
            scope.launch { appState.editMessage(id, text, images) }
        },
        onNewChat = { appState.newChat() },
        onOpenThread = { id -> appState.openThread(id) },
        onDeleteThread = { id -> scope.launch { appState.deleteThread(id) } },
        onCancelQueued = { index -> appState.cancelQueued(index) },
        onBackgroundCommand = { jobId -> appState.backgroundCommand(jobId) },
        onOpenSettings = onOpenSettings,
        onDismissExternalPrompt = { appState.dismissExternalPrompt() },
        onRunExternalPrompt = { appState.runExternalPrompt() },
        onGrantAllFiles = { bridge.requestAllFiles() },
        onRepairScreenControl = { scope.launch { appState.repairScreenControl() } },
        onPermissionModeChange = { mode ->
            scope.launch { appState.updateSettings(settings.copyWith(permissionMode = mode)) }
        },
        onRefreshPermissions = { scope.launch { appState.refreshPermissions() } },
        appState = appState,
        drawerState = drawerState,
    )
}

@OptIn(ExperimentalComposeUiApi::class, ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ChatContent(
    state: ChatState,
    onSend: (String, List<Attachment>) -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
    active: Boolean = true,
    settings: Settings = Settings(),
    catalog: List<ModelInfo> = emptyList(),
    allFiles: Boolean = true,
    screenControl: Boolean = true,
    mediaAccess: Boolean = false,
    calendarAccess: Boolean = false,
    notificationsAllowed: Boolean = false,
    pendingExternalPrompt: String? = null,
    speakingMessageId: String? = null,
    audioMode: Boolean = false,
    audioPhase: AudioModePhase = AudioModePhase.OFF,
    onQueue: (String, List<Attachment>) -> Unit = { _, _ -> },
    onToggleSpeak: suspend (ChatMessage) -> Unit = {},
    onToggleAudioMode: () -> Unit = {},
    onExitAudioMode: () -> Unit = {},
    onEditMessage: (String, String, List<Attachment>) -> Unit = { _, _, _ -> },
    onNewChat: () -> Unit = {},
    onOpenThread: (String) -> Unit = {},
    onDeleteThread: (String) -> Unit = {},
    onCancelQueued: (Int) -> Unit = {},
    onBackgroundCommand: (Int) -> Unit = {},
    onOpenSettings: () -> Unit = {},
    onDismissExternalPrompt: () -> Unit = {},
    onRunExternalPrompt: () -> Unit = {},
    onGrantAllFiles: () -> Unit = {},
    onRepairScreenControl: () -> Unit = {},
    onPermissionModeChange: (PermissionMode) -> Unit = {},
    onRefreshPermissions: () -> Unit = {},
    appState: AppState? = null,
    drawerState: AppDrawerState = rememberAppDrawerState(),
) = ProvideAppNotice {
    val bridge = LocalUiBridge.current
    val clipboard = LocalClipboardManager.current
    val focusManager = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    val notices = LocalAppNotice.current!!
    val listState = rememberLazyListState()
    val density = LocalDensity.current
    val thresholdPx = with(density) { 32.dp.toPx() }
    val minRangePx = with(density) { 240.dp.toPx() }

    var input by remember { mutableStateOf(TextFieldValue("")) }
    var pending by remember { mutableStateOf<List<Attachment>>(emptyList()) }
    var editingId by remember { mutableStateOf<String?>(null) }
    var showPermissions by remember { mutableStateOf(false) }
    var showModelSheet by remember { mutableStateOf(false) }
    var attachOpen by remember { mutableStateOf(false) }
    var picking by remember { mutableStateOf(false) }
    var dictating by remember { mutableStateOf(false) }
    var draftThreadId by remember { mutableStateOf(state.threadId) }
    val drafts = remember { mutableStateMapOf<String, Pair<String, List<Attachment>>>() }
    val focusRequester = remember { FocusRequester() }

    val viewingRun = state.viewingRun
    val showBanner = !allFiles || !screenControl
    val entries = remember(state.messages) { splitTranscript(state.messages) }
    val showRunStatus = viewingRun && state.status != RUN_COMMAND_STATUS
    val contentSize = transcriptContentSize(state.messages) + if (showRunStatus) 28 else 0
    val showJump by remember(listState) {
        derivedStateOf { shouldShowJumpPill(listState, thresholdPx, minRangePx) }
    }

    // Stash/restore composer drafts when the thread switches under the screen.
    LaunchedEffect(state.threadId) {
        if (draftThreadId != state.threadId) {
            val fromId = draftThreadId
            drafts[fromId] = input.text to pending
            val draft = drafts[state.threadId]
            val text = draft?.first ?: ""
            input = TextFieldValue(text, selection = TextRange(text.length))
            pending = draft?.second ?: emptyList()
            editingId = null
            draftThreadId = state.threadId
        }
    }

    BackHandler(enabled = active && viewingRun && !drawerState.isOpen) {
        bridge.toast("Agent is running. Use Home, or stop the run first.")
    }
    BackHandler(enabled = active && (showPermissions || showModelSheet)) {
        if (showPermissions) showPermissions = false else showModelSheet = false
    }

    fun notice(message: String, tone: AppNoticeTone = AppNoticeTone.ERROR) {
        notices.show(message, tone = tone)
    }

    LaunchedEffect(appState) {
        appState?.audioNotices?.collect { event ->
            notices.show(
                event.message,
                tone = if (event.isError) AppNoticeTone.ERROR else AppNoticeTone.INFO,
            )
        }
    }

    fun runBridge(block: suspend () -> Unit) {
        scope.launch {
            try {
                block()
                onRefreshPermissions()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                notice("Grant failed: ${e.message ?: e}")
            }
        }
    }

    val copyText: (String) -> Unit = { text ->
        clipboard.setText(AnnotatedString(text))
        notices.show("Copied", durationMs = APP_NOTICE_COPY_DURATION_MS)
    }

    val speakOrStop: (ChatMessage) -> Unit = { message ->
        scope.launch {
            try {
                onToggleSpeak(message)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                notice("Could not speak: ${e.message ?: e}")
            }
        }
    }

    val startEdit: (ChatMessage) -> Unit = { message ->
        if (state.running) {
            bridge.toast("Stop the run before editing an earlier message.")
        } else {
            if (audioMode) onExitAudioMode()
            editingId = message.id
            pending = message.images
            input = TextFieldValue(message.text, selection = TextRange(message.text.length))
            focusRequester.requestFocus()
        }
    }
    val cancelEdit = {
        editingId = null
        input = TextFieldValue("")
        pending = emptyList()
        focusManager.clearFocus()
    }

    fun insertAtCursor(text: String) {
        if (text.isEmpty()) return
        val current = input
        val start = current.selection.start.coerceIn(0, current.text.length)
        val end = current.selection.end.coerceIn(start, current.text.length)
        val next = current.text.replaceRange(start, end, text)
        input = TextFieldValue(next, selection = TextRange(start + text.length))
        focusRequester.requestFocus()
    }

    fun appendLocation(text: String) {
        val current = input.text
        val needsBreak = current.isNotEmpty() && !current.endsWith("\n")
        val next = "$current${if (needsBreak) "\n" else ""}$text"
        input = TextFieldValue(next, selection = TextRange(next.length))
        focusRequester.requestFocus()
    }

    fun attachImage(source: String) {
        if (picking) return
        scope.launch {
            picking = true
            try {
                val picked = bridge.pickImage(source) ?: return@launch
                val base64 = picked["base64"] as? String ?: ""
                if (base64.isEmpty()) return@launch
                pending = pending + Attachment(
                    base64 = base64,
                    mime = (picked["mime"] as? String) ?: "image/jpeg",
                    label = picked["name"] as? String,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                notice("Could not attach image: ${e.message ?: e}")
            } finally {
                picking = false
            }
        }
    }

    fun attachFile() {
        if (picking) return
        scope.launch {
            picking = true
            try {
                val picked = bridge.pickFile() ?: return@launch
                val path = picked["path"] as? String ?: ""
                val mime = picked["mime"] as? String ?: ""
                if (path.isEmpty()) return@launch
                if (mime.startsWith("image/")) {
                    val encoded = bridge.encodeImage(path, 1400)
                    val base64 = encoded["base64"] as? String ?: ""
                    if (base64.isEmpty()) return@launch
                    pending = pending + Attachment(
                        base64 = base64,
                        mime = mime,
                        label = picked["name"] as? String,
                    )
                } else {
                    val current = input.text
                    val needsSpace = current.isNotEmpty() && !current.endsWith(" ")
                    val next = "$current${if (needsSpace) " " else ""}$path "
                    input = TextFieldValue(next, selection = TextRange(next.length))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                notice("Could not attach file: ${e.message ?: e}")
            } finally {
                picking = false
            }
        }
    }

    fun attachLocation() {
        scope.launch {
            try {
                val fix = bridge.currentLocation()
                val lat = (fix["lat"] as? Number)?.toDouble()
                val lon = (fix["lon"] as? Number)?.toDouble()
                if (lat == null || lon == null) {
                    throw IllegalStateException("The bridge returned no coordinates.")
                }
                appendLocation(formatLocationSnippet(lat, lon))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                notice("Could not get the location: ${e.message ?: e}")
            }
        }
    }

    fun dictate() {
        if (dictating) return
        scope.launch {
            dictating = true
            try {
                val transcript = bridge.speech()
                insertAtCursor(transcript)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                notice("Could not dictate: ${e.message ?: e}")
            } finally {
                dictating = false
            }
        }
    }

    val sendOrQueue = {
        val sendNow = input.text.trim().isNotEmpty() || pending.isNotEmpty()
        if (sendNow) {
            val text = input.text
            val images = pending
            val editing = editingId
            input = TextFieldValue("")
            pending = emptyList()
            editingId = null
            // Queueing a follow-up mid-run keeps the keyboard up for the next one;
            // a fresh send drops it.
            if (!viewingRun) focusManager.clearFocus()
            when {
                editing != null -> onEditMessage(editing, text, images)
                viewingRun -> onQueue(text, images)
                else -> onSend(text, images)
            }
        }
    }

    val attachItems = listOf(
        Triple("camera", AppIcons.Camera, "Camera"),
        Triple("photos", AppIcons.PhotoLibrary, "Photos"),
        Triple("files", AppIcons.Folder, "Files"),
        Triple("location", AppIcons.NearMe, "Location"),
    )

    AppDrawerLayout(
        state = drawerState,
        drawerContent = {
            ThreadsDrawer(
                state = state,
                onNewChat = {
                    onNewChat()
                    drawerState.close()
                },
                onOpenThread = { id ->
                    onOpenThread(id)
                    drawerState.close()
                },
                onDeleteThread = { id -> onDeleteThread(id) },
                onOpenSettings = {
                    drawerState.close()
                    onOpenSettings()
                },
            )
        },
        modifier = modifier
            .fillMaxSize()
            .testTag("chat_root")
            .semantics { testTagsAsResourceId = true },
    ) {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = AppPalette.ink,
            topBar = {
                ChatTopBar(
                    state = state,
                    settings = settings,
                    catalog = catalog,
                    onNewChat = onNewChat,
                    onChats = { drawerState.open() },
                )
            },
        ) { padding ->
            Column(
                modifier = Modifier
                    .padding(padding)
                    .fillMaxSize()
                    .imePadding(),
            ) {
                if (showBanner) {
                    PermissionBanner(
                        allFiles = allFiles,
                        screenControl = screenControl,
                        onTap = {
                            if (!allFiles) onGrantAllFiles() else onRepairScreenControl()
                        },
                    )
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                ) {
                    if (state.messages.isEmpty()) {
                        EmptyHero(
                            onSuggestion = { suggestion ->
                                input = TextFieldValue(suggestion, selection = TextRange(suggestion.length))
                                focusRequester.requestFocus()
                            },
                        )
                    } else {
                        AutoFollowScroll(
                            listState = listState,
                            conversationId = state.threadId,
                            contentSize = contentSize,
                            modifier = Modifier.fillMaxSize(),
                        ) {
                            LazyColumn(
                                state = listState,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .testTag("message_list"),
                                contentPadding = PaddingValues(
                                    start = 14.dp,
                                    top = 12.dp,
                                    end = 14.dp,
                                    bottom = 8.dp,
                                ),
                            ) {
                                items(
                                    items = entries,
                                    key = { entry -> "${entry.kind}:${entry.id}" },
                                ) { entry ->
                                    when (entry.kind) {
                                        TranscriptEntryKind.USER -> MessageView(
                                            message = entry.message!!,
                                            onEdit = { msg -> startEdit(msg) },
                                            onCopy = copyText,
                                        )
                                        TranscriptEntryKind.BODY -> {
                                            val bodyMessage = entry.message!!
                                            MessageView(
                                                message = bodyMessage,
                                                showUsage = settings.showToolDetails &&
                                                    entry.isLastBodyOfTurn,
                                                showCopy = entry.isLastBodyOfTurn,
                                                isSpeaking = speakingMessageId == bodyMessage.id,
                                                onCopy = copyText,
                                                onSpeak = speakOrStop,
                                            )
                                        }
                                        TranscriptEntryKind.THINKING -> ThinkingInline(
                                            message = entry.message!!,
                                        )
                                        TranscriptEntryKind.TOOLS -> ToolActivityGroup(
                                            calls = entry.tools,
                                            onBackgroundCommand = onBackgroundCommand,
                                        )
                                    }
                                }
                                if (showRunStatus) {
                                    item(key = "status") {
                                        StatusLine(state.status)
                                    }
                                }
                            }
                        }
                    }
                    if (showJump && state.messages.isNotEmpty()) {
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(end = 14.dp, bottom = 10.dp),
                        ) {
                            JumpToBottom(
                                onTap = {
                                    scope.launch {
                                        val total = listState.layoutInfo.totalItemsCount
                                        if (total > 0) {
                                            listState.scrollToItem(total - 1, Int.MAX_VALUE)
                                        }
                                    }
                                },
                            )
                        }
                    }
                }
                if (pendingExternalPrompt != null) {
                    ExternalPromptBanner(
                        prompt = pendingExternalPrompt,
                        onDiscard = onDismissExternalPrompt,
                        onRun = onRunExternalPrompt,
                    )
                }
                Composer(
                    editingId = editingId,
                    pending = pending,
                    onRemovePending = { index ->
                        pending = pending.filterIndexed { i, _ -> i != index }
                    },
                    onCancelEdit = cancelEdit,
                    onCancelQueued = onCancelQueued,
                    state = state,
                    input = input,
                    onInputChange = { input = it },
                    attachOpen = attachOpen,
                    onAttachOpen = { attachOpen = it },
                    picking = picking,
                    attachItems = attachItems,
                    onAttach = { value ->
                        when (value) {
                            "camera" -> attachImage("camera")
                            "photos" -> attachImage("photos")
                            "files" -> attachFile()
                            "location" -> attachLocation()
                        }
                    },
                    dictating = dictating,
                    onDictate = { dictate() },
                    settings = settings,
                    catalog = catalog,
                    onPermissionTap = { showPermissions = true },
                    onModelTap = { showModelSheet = true },
                    focusRequester = focusRequester,
                    onSendOrQueue = sendOrQueue,
                    onStop = onStop,
                    audioMode = audioMode,
                    audioPhase = audioPhase,
                    onToggleAudioMode = onToggleAudioMode,
                    onExitAudioMode = onExitAudioMode,
                )
            }
        }
    }

    if (showPermissions) {
        PermissionSheetDialog(
            settings = settings,
            allFiles = allFiles,
            screenControl = screenControl,
            mediaAccess = mediaAccess,
            calendarAccess = calendarAccess,
            notificationsAllowed = notificationsAllowed,
            onPickMode = { mode ->
                showPermissions = false
                if (mode != settings.permissionMode) onPermissionModeChange(mode)
            },
            onGrant = { kind ->
                when (kind) {
                    PermKind.ALL_FILES ->
                        if (!allFiles) runBridge { bridge.requestAllFilesSuspend() }
                        else onRefreshPermissions()
                    PermKind.SCREEN_CONTROL ->
                        if (!screenControl) runBridge { bridge.openAccessibilitySettings() }
                        else onRepairScreenControl()
                    PermKind.MEDIA ->
                        if (!mediaAccess) runBridge { bridge.requestMedia() }
                        else onRefreshPermissions()
                    PermKind.NOTIFICATIONS ->
                        if (!notificationsAllowed) runBridge { bridge.requestNotifications() }
                        else onRefreshPermissions()
                    PermKind.CALENDAR ->
                        if (!calendarAccess) runBridge { bridge.requestCalendar() }
                        else onRefreshPermissions()
                }
            },
            onRefresh = onRefreshPermissions,
            onDismiss = { showPermissions = false },
        )
    }
    if (showModelSheet && appState != null) {
        ModelSheetDialog(
            appState = appState,
            onDismiss = { showModelSheet = false },
        )
    }
}

@Composable
private fun ChatTopBar(
    state: ChatState,
    settings: Settings,
    catalog: List<ModelInfo>,
    onNewChat: () -> Unit,
    onChats: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(AppPalette.ink)
            .statusBarsPadding(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp)
                .padding(start = 2.dp, end = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconAction(
                icon = Icons.Filled.Menu,
                tooltip = "Open navigation menu",
                onClick = onChats,
                size = 20.dp,
                padding = 12.dp,
            )
            Box(
                modifier = Modifier
                    .size(30.dp)
                    .background(AppPalette.panel, RoundedCornerShape(9.dp))
                    .border(1.dp, AppPalette.line, RoundedCornerShape(9.dp)),
                contentAlignment = Alignment.Center,
            ) {
                AppIcon(
                    icon = AppIcons.Sparkles,
                    contentDescription = null,
                    size = 16.dp,
                    tint = AppPalette.accent,
                )
            }
            Spacer(Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (state.title == "New chat") "Mobile Agent" else state.title,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = TextStyle(
                        fontSize = 15.5.sp,
                        fontWeight = FontWeight.W600,
                        color = AppPalette.text,
                    ),
                )
                Text(
                    text = modelDisplayName(catalog, settings.model),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = AppPalette.mono(size = 10.5f, color = AppPalette.dim),
                )
            }
            IconAction(
                icon = AppIcons.ChatPlus,
                tooltip = "New chat",
                onClick = onNewChat,
                enabled = !state.viewingRun,
                size = 19.dp,
                padding = 9.dp,
            )
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(AppPalette.line))
    }
}

@Composable
private fun PermissionBanner(
    allFiles: Boolean,
    screenControl: Boolean,
    onTap: () -> Unit,
) {
    val bits = buildList {
        if (!allFiles) add("files off")
        if (!screenControl) add("screen control disconnected")
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(AppPalette.panel)
            .clickable(onClick = onTap)
            .testTag("permission_banner"),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AppIcon(
                icon = AppIcons.Info,
                contentDescription = null,
                size = 15.dp,
                tint = AppPalette.accent,
            )
            Spacer(Modifier.width(9.dp))
            Text(
                text = "Limited access: ${bits.joinToString(" · ")}. Tap to grant.",
                style = TextStyle(fontSize = 12.sp, color = AppPalette.dim),
                modifier = Modifier.weight(1f),
            )
            AppIcon(
                icon = AppIcons.ChevronRight,
                contentDescription = null,
                size = 16.dp,
                tint = AppPalette.dim,
            )
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(AppPalette.line))
    }
}

@Composable
private fun ExternalPromptBanner(
    prompt: String,
    onDiscard: () -> Unit,
    onRun: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(AppPalette.panel)
            .testTag("external_prompt_banner"),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, top = 9.dp, end = 8.dp, bottom = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AppIcon(
                icon = AppIcons.InputArrow,
                contentDescription = null,
                size = 15.dp,
                tint = AppPalette.accent,
            )
            Spacer(Modifier.width(9.dp))
            Text(
                text = "External prompt: $prompt",
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                style = TextStyle(fontSize = 13.sp, color = AppPalette.text),
                modifier = Modifier.weight(1f),
            )
            Box(
                modifier = Modifier
                    .clickable(onClick = onDiscard)
                    .semantics { role = Role.Button }
                    .padding(horizontal = 10.dp, vertical = 8.dp),
            ) {
                Text(
                    text = "Discard",
                    style = TextStyle(fontSize = 13.sp, color = AppPalette.dim),
                )
            }
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .background(AppPalette.accent)
                    .clickable(onClick = onRun)
                    .semantics { role = Role.Button }
                    .padding(horizontal = 14.dp, vertical = 8.dp),
            ) {
                Text(
                    text = "Run",
                    style = TextStyle(fontSize = 13.sp, color = Color.Black),
                )
            }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(AppPalette.line))
    }
}

@Composable
private fun StatusLine(status: String?) {
    Row(
        modifier = Modifier
            .padding(start = 2.dp, top = 6.dp, end = 2.dp, bottom = 2.dp)
            .testTag("status_text"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AppSpinner(size = 11.dp)
        Spacer(Modifier.width(9.dp))
        Text(
            text = status ?: "working",
            style = AppPalette.mono(size = 11f, color = AppPalette.dim),
        )
    }
}

@Composable
private fun JumpToBottom(onTap: () -> Unit) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(AppPalette.panelHi)
            .border(1.dp, AppPalette.line, RoundedCornerShape(50))
            .clickable(onClick = onTap)
            .semantics {
                contentDescription = "Jump to latest"
                role = Role.Button
            }
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .testTag("jump_to_bottom"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AppIcon(
            icon = AppIcons.ArrowDown,
            contentDescription = null,
            size = 15.dp,
            tint = AppPalette.accent,
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = "latest",
            style = AppPalette.mono(size = 11f, color = AppPalette.text),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Composer(
    editingId: String?,
    pending: List<Attachment>,
    onRemovePending: (Int) -> Unit,
    onCancelEdit: () -> Unit,
    onCancelQueued: (Int) -> Unit,
    state: ChatState,
    input: TextFieldValue,
    onInputChange: (TextFieldValue) -> Unit,
    attachOpen: Boolean,
    onAttachOpen: (Boolean) -> Unit,
    picking: Boolean,
    attachItems: List<Triple<String, androidx.compose.ui.graphics.vector.ImageVector, String>>,
    onAttach: (String) -> Unit,
    dictating: Boolean,
    onDictate: () -> Unit,
    settings: Settings,
    catalog: List<ModelInfo>,
    onPermissionTap: () -> Unit,
    onModelTap: () -> Unit,
    focusRequester: FocusRequester,
    onSendOrQueue: () -> Unit,
    onStop: () -> Unit,
    audioMode: Boolean = false,
    audioPhase: AudioModePhase = AudioModePhase.OFF,
    onToggleAudioMode: () -> Unit = {},
    onExitAudioMode: () -> Unit = {},
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(AppPalette.ink)
            .navigationBarsPadding(),
    ) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(AppPalette.line))
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, top = 9.dp, end = 12.dp, bottom = 9.dp),
        ) {
            if (audioMode) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 8.dp)
                        .defaultMinSize(minHeight = 48.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(AppPalette.accentSoft)
                        .border(1.dp, AppPalette.accent.copy(alpha = 0.45f), RoundedCornerShape(14.dp))
                        .padding(start = 12.dp, end = 4.dp)
                        .testTag("audio_mode_bar"),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    AppIcon(
                        icon = AppIcons.VoiceChat,
                        contentDescription = null,
                        size = 16.dp,
                        tint = AppPalette.accent,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = when (audioPhase) {
                            AudioModePhase.LISTENING -> "Audio mode · Listening…"
                            AudioModePhase.SPEAKING -> "Audio mode · Speaking…"
                            AudioModePhase.WORKING -> "Audio mode · Working…"
                            AudioModePhase.OFF -> "Audio mode"
                        },
                        style = AppPalette.mono(size = 11.5f, color = AppPalette.text),
                        modifier = Modifier
                            .weight(1f)
                            .semantics { liveRegion = LiveRegionMode.Polite },
                    )
                    IconAction(
                        icon = AppIcons.Close,
                        tooltip = "Exit audio mode",
                        onClick = onExitAudioMode,
                        size = 16.dp,
                        padding = 14.dp,
                        tint = AppPalette.text,
                        modifier = Modifier
                            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                            .testTag("audio_mode_close"),
                    )
                }
            }
            if (editingId != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 8.dp)
                        .testTag("edit_banner"),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    AppIcon(
                        icon = AppIcons.Edit,
                        contentDescription = null,
                        size = 14.dp,
                        tint = AppPalette.accent,
                    )
                    Spacer(Modifier.width(7.dp))
                    Text(
                        text = "Editing an earlier message. Sending replaces it and continues from there.",
                        style = TextStyle(fontSize = 11.5.sp, color = AppPalette.dim),
                        modifier = Modifier.weight(1f),
                    )
                    IconAction(
                        icon = AppIcons.Close,
                        tooltip = "Cancel edit",
                        onClick = onCancelEdit,
                        size = 15.dp,
                        padding = 3.dp,
                    )
                }
            }
            if (pending.isNotEmpty()) {
                FlowRow(
                    modifier = Modifier.padding(bottom = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    for ((index, attachment) in pending.withIndex()) {
                        Box(modifier = Modifier.testTag("pending_attachment_$index")) {
                            AttachmentThumb(attachment = attachment, size = 54.dp)
                            Box(
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .size(20.dp)
                                    .clip(CircleShape)
                                    .background(AppPalette.ink)
                                    .clickable { onRemovePending(index) }
                                    .semantics {
                                        contentDescription = "Remove attachment"
                                        role = Role.Button
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                AppIcon(
                                    icon = AppIcons.Close,
                                    contentDescription = null,
                                    size = 13.dp,
                                    tint = AppPalette.dim,
                                )
                            }
                        }
                    }
                }
            }
            if (state.queued.isNotEmpty()) {
                FlowRow(
                    modifier = Modifier.padding(bottom = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    for ((index, queued) in state.queued.withIndex()) {
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .background(AppPalette.panelHi)
                                .border(1.dp, AppPalette.line, RoundedCornerShape(10.dp))
                                .padding(start = 10.dp, end = 4.dp, top = 6.dp, bottom = 6.dp)
                                .testTag("queued_chip_$index"),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = queued.text.ifEmpty { "image" },
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                style = TextStyle(fontSize = 11.5.sp, color = AppPalette.text),
                                modifier = Modifier.widthIn(max = 180.dp),
                            )
                            Spacer(Modifier.width(4.dp))
                            Box(
                                modifier = Modifier
                                    .size(20.dp)
                                    .clip(CircleShape)
                                    .clickable { onCancelQueued(index) }
                                    .semantics {
                                        contentDescription = "Remove queued message"
                                        role = Role.Button
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                AppIcon(
                                    icon = AppIcons.Close,
                                    contentDescription = null,
                                    size = 12.dp,
                                    tint = AppPalette.dim,
                                )
                            }
                        }
                    }
                }
            }
            ComposerCard(
                value = input,
                onValueChange = onInputChange,
                focusRequester = focusRequester,
                attach = {
                    Box {
                        AttachButton(
                            open = attachOpen,
                            busy = picking,
                            onTap = {
                                if (!picking && !attachOpen) onAttachOpen(true)
                            },
                        )
                        DropdownMenu(
                            expanded = attachOpen,
                            onDismissRequest = { onAttachOpen(false) },
                            modifier = Modifier
                                .background(AppPalette.panelHi)
                                .testTag("attach_menu"),
                        ) {
                            for ((value, icon, label) in attachItems) {
                                DropdownMenuItem(
                                    text = {
                                        Row(
                                            modifier = Modifier.semantics { contentDescription = label },
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            AppIcon(
                                                icon = icon,
                                                contentDescription = null,
                                                size = 18.dp,
                                                tint = AppPalette.dim,
                                            )
                                            Spacer(Modifier.width(12.dp))
                                            Text(
                                                text = label,
                                                style = TextStyle(fontSize = 13.5.sp, color = AppPalette.text),
                                            )
                                        }
                                    },
                                    onClick = {
                                        onAttachOpen(false)
                                        onAttach(value)
                                    },
                                    modifier = Modifier.testTag("attach_$value"),
                                )
                            }
                        }
                    }
                },
                chips = {
                    PermissionChip(
                        mode = settings.permissionMode,
                        onTap = onPermissionTap,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Spacer(Modifier.width(6.dp))
                    ModelChip(
                        model = modelDisplayName(catalog, settings.model),
                        onTap = onModelTap,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                },
                running = state.viewingRun,
                hasAttachments = pending.isNotEmpty(),
                listening = dictating,
                audioMode = audioMode,
                onMic = onDictate,
                onSend = onSendOrQueue,
                onStop = onStop,
                onToggleAudioMode = onToggleAudioMode,
            )
        }
    }
}

@Composable
private fun ThreadsDrawer(
    state: ChatState,
    onNewChat: () -> Unit,
    onOpenThread: (String) -> Unit,
    onDeleteThread: (String) -> Unit,
    onOpenSettings: () -> Unit,
) {
    var deleteTarget by remember { mutableStateOf<ThreadMeta?>(null) }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(AppPalette.panel)
            .navigationBarsPadding(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, top = 12.dp, end = 12.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AppIcon(
                icon = AppIcons.Sparkles,
                contentDescription = null,
                size = 16.dp,
                tint = AppPalette.accent,
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = "Chats",
                style = TextStyle(
                    fontSize = 16.sp,
                    fontWeight = FontWeight.W600,
                    color = AppPalette.text,
                ),
                modifier = Modifier.weight(1f),
            )
            IconAction(
                icon = AppIcons.ChatPlus,
                tooltip = "New chat",
                onClick = onNewChat,
                size = 18.dp,
                padding = 9.dp,
            )
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(AppPalette.line))
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            if (state.threads.isEmpty()) {
                Text(
                    text = "No saved chats yet.",
                    style = TextStyle(color = AppPalette.dim),
                    modifier = Modifier.align(Alignment.Center),
                )
            } else {
                LazyColumn(modifier = Modifier.fillMaxSize()) {
                    items(state.threads, key = { it.id }) { thread ->
                        val active = thread.id == state.threadId
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(if (active) AppPalette.accentSoft else Color.Transparent)
                                .clickable { onOpenThread(thread.id) }
                                .padding(start = 16.dp, top = 8.dp, end = 4.dp, bottom = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = thread.title,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    style = TextStyle(
                                        fontSize = 13.5.sp,
                                        color = if (active) AppPalette.accent else AppPalette.text,
                                    ),
                                )
                                Text(
                                    text = "${thread.count} messages",
                                    style = AppPalette.mono(size = 10f, color = AppPalette.dim),
                                )
                            }
                            IconAction(
                                icon = AppIcons.Delete,
                                tooltip = "Delete chat",
                                onClick = { deleteTarget = thread },
                                size = 16.dp,
                                padding = 10.dp,
                            )
                        }
                    }
                }
            }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(AppPalette.line))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onOpenSettings)
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AppIcon(
                icon = AppIcons.Settings,
                contentDescription = null,
                size = 18.dp,
                tint = AppPalette.dim,
            )
            Spacer(Modifier.width(12.dp))
            Text(
                text = "Settings",
                style = TextStyle(fontSize = 13.5.sp, color = AppPalette.text),
            )
        }
    }
    val target = deleteTarget
    if (target != null) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { deleteTarget = null },
            containerColor = AppPalette.panel,
            title = {
                Text(
                    text = "Delete this chat?",
                    style = TextStyle(fontSize = 16.sp, color = AppPalette.text),
                )
            },
            text = {
                Text(
                    text = "\"${target.title}\" and its messages will be gone for good.",
                    style = TextStyle(
                        fontSize = 13.5.sp,
                        color = AppPalette.dim,
                        lineHeight = (13.5 * 1.45f).sp,
                    ),
                )
            },
            confirmButton = {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .background(AppPalette.danger)
                        .clickable {
                            val id = target.id
                            deleteTarget = null
                            onDeleteThread(id)
                        }
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                ) {
                    Text(
                        text = "Delete",
                        style = TextStyle(fontSize = 13.5.sp, color = Color.Black),
                    )
                }
            },
            dismissButton = {
                Box(
                    modifier = Modifier
                        .clickable { deleteTarget = null }
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                ) {
                    Text(
                        text = "Cancel",
                        style = TextStyle(fontSize = 13.sp, color = AppPalette.dim),
                    )
                }
            },
        )
    }
}
