// Dart - lib/ui/chat_screen.dart - the main conversation
import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/rendering.dart' show ScrollDirection;
import 'package:image_picker/image_picker.dart';

import '../core/bridge.dart';
import '../core/location.dart';
import '../core/models.dart';
import '../core/settings.dart';
import '../state/app_state.dart';
import 'anchored_menu.dart';
import 'browser_screen.dart';
import 'model_sheet.dart';
import 'settings_screen.dart';
import 'theme.dart';
import 'usage_screen.dart';
import 'widgets.dart';

/// The status the agent loop sets while run_command executes — the tool
/// name with underscores as spaces (agent.dart's setStatus). Its group
/// header already shows the live state (spinner, title, elapsed), so no
/// trailing status row renders for it. Keep in sync if the tool is renamed.
const _runCommandStatus = 'run command';

class ChatScreen extends StatefulWidget {
  const ChatScreen({super.key});

  @override
  State<ChatScreen> createState() => _ChatScreenState();
}

class _ChatScreenState extends State<ChatScreen> {
  final TextEditingController _input = TextEditingController();
  final ScrollController _scroll = ScrollController();
  final FocusNode _focus = FocusNode();
  final GlobalKey<ScaffoldState> _scaffoldKey = GlobalKey<ScaffoldState>();
  final GlobalKey<AutoFollowScrollState> _followKey =
      GlobalKey<AutoFollowScrollState>();
  final List<Attachment> _pending = [];
  bool _picking = false;

  /// The attach popup is open, so its button reads ✕ instead of +.
  bool _attachOpen = false;

  /// Keyboard intent around menus/drawer: opening or closing them moves
  /// focus in this subtree, and the framework's focus restoration tends to
  /// land back on the composer — popping the keyboard up on a field the
  /// user was not typing in. Record whether the field had focus before the
  /// excursion; if it did not, drop focus again once the transition settles
  /// (a tap into the field bumps the token and cancels the drop).
  bool _drawerHadFocus = false;
  bool _menuHadFocus = false;
  int _focusGuardToken = 0;

  /// Explicit user-intent focus (insert, edit, suggestion): cancels any
  /// pending keyboard-drop from a menu/drawer excursion.
  void _requestComposerFocus() {
    _focusGuardToken++;
    _focus.requestFocus();
  }

  void _dropKeyboardFocusSoon() {
    final token = ++_focusGuardToken;
    Future<void>.delayed(const Duration(milliseconds: 350), () {
      if (mounted && token == _focusGuardToken) _focus.unfocus();
    });
  }

  /// A native recognition pass is in flight; the mic shows a spinner.
  bool _dictating = false;

  /// Message being rewritten. Non-null turns the composer into an editor.
  String? _editingId;
  bool _showJump = false;

  /// Composer drafts kept per thread id: switching chats stashes the text
  /// and attachments instead of leaking them into the other conversation.
  String? _draftThreadId;
  final Map<String, ({String text, List<Attachment> pending})> _drafts = {};

  @override
  void initState() {
    super.initState();
    // Native pushes (overlay Stop, shade confirms, permission results) are
    // owned by RootView's channel handler: this screen can be unmounted
    // while a run still waits on an answer.
    _scroll.addListener(() {
      if (!_scroll.hasClients) return;
      final atBottom = _scroll.position.pixels >=
          _scroll.position.maxScrollExtent - AutoFollowScroll.endThreshold;
      final showJump = !atBottom && _scroll.position.maxScrollExtent > 240;
      if (showJump != _showJump && mounted) {
        setState(() => _showJump = showJump);
      }
    });
    _input.addListener(() => setState(() {}));
  }

  @override
  void dispose() {
    _input.dispose();
    _scroll.dispose();
    _focus.dispose();
    super.dispose();
  }

  void _scrollToEnd() => _followKey.currentState?.scrollToEnd();

  Future<void> _pickImage(ImageSource source) async {
    if (_picking) return;
    setState(() => _picking = true);
    try {
      final picked =
          await ImagePicker().pickImage(source: source, maxWidth: 2400);
      if (picked == null) return;
      final encoded = await Device.encodeImage(picked.path, maxPx: 1400);
      final base64 = encoded['base64'] as String? ?? '';
      if (base64.isEmpty) return;
      setState(
          () => _pending.add(Attachment(base64: base64, label: picked.name)));
    } catch (e) {
      if (!mounted) return;
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(content: Text('Could not attach image: $e')),
      );
    } finally {
      if (mounted) setState(() => _picking = false);
    }
  }

  /// Any file through the system picker. Images become attachments; everything
  /// else is handed to the agent as a path it can read.
  Future<void> _pickFile() async {
    if (_picking) return;
    setState(() => _picking = true);
    try {
      final picked = await Device.pickFile();
      if (picked == null) return;
      final path = picked['path'] as String? ?? '';
      final mime = picked['mime'] as String? ?? '';
      if (path.isEmpty) return;
      if (mime.startsWith('image/')) {
        final encoded = await Device.encodeImage(path, maxPx: 1400);
        final base64 = encoded['base64'] as String? ?? '';
        if (base64.isEmpty) return;
        setState(() => _pending
            .add(Attachment(base64: base64, label: picked['name'] as String?)));
      } else {
        setState(() {
          final needsSpace =
              _input.text.isNotEmpty && !_input.text.endsWith(' ');
          _input.text = '${_input.text}${needsSpace ? ' ' : ''}$path ';
          _input.selection =
              TextSelection.collapsed(offset: _input.text.length);
        });
      }
    } catch (e) {
      if (!mounted) return;
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(content: Text('Could not attach file: $e')),
      );
    } finally {
      if (mounted) setState(() => _picking = false);
    }
  }

  /// Anchored popup beside the "+" button, over the keyboard. The button turns
  /// into ✕ for as long as the menu is up.
  Future<void> _attachMenu(BuildContext anchor) async {
    if (_picking || _attachOpen) return;
    final hadFocus = _focus.hasFocus;
    setState(() => _attachOpen = true);
    String? choice;
    try {
      const itemHeight = 44.0;
      const menuHeight = 4 * itemHeight + 16;
      final position = anchoredMenuRect(
        context: context,
        anchor: anchor,
        menuHeight: menuHeight,
      );
      if (position == null) return;
      choice = await showMenu<String>(
        context: context,
        position: position,
        color: kPanelHi,
        elevation: 8,
        shape: RoundedRectangleBorder(
          borderRadius: BorderRadius.circular(12),
          side: const BorderSide(color: kLine),
        ),
        constraints: const BoxConstraints(minWidth: 168),
        items: [
          _attachItem('camera', Icons.photo_camera_outlined, 'Camera'),
          _attachItem('photos', Icons.photo_library_outlined, 'Photos'),
          _attachItem('files', Icons.folder_open_outlined, 'Files'),
          _attachItem('location', Icons.near_me_outlined, 'Location'),
        ],
      );
    } finally {
      if (mounted) setState(() => _attachOpen = false);
      if (!hadFocus) _dropKeyboardFocusSoon();
    }
    if (!mounted || choice == null) return;
    switch (choice) {
      case 'camera':
        await _pickImage(ImageSource.camera);
        break;
      case 'photos':
        await _pickImage(ImageSource.gallery);
        break;
      case 'files':
        await _pickFile();
        break;
      case 'location':
        await _attachLocation();
        break;
    }
  }

  /// Explicit label: popup rows reach the accessibility tree without their text
  /// on this build, so a dump-based test sees blank items otherwise.
  PopupMenuItem<String> _attachItem(String value, IconData icon, String label) {
    return PopupMenuItem<String>(
      value: value,
      height: 44,
      child: Semantics(
        label: label,
        excludeSemantics: true,
        child: Row(
          children: [
            Icon(icon, size: 18, color: kDim),
            const SizedBox(width: 12),
            Text(label, style: TextStyle(fontSize: 13.5, color: kText)),
          ],
        ),
      ),
    );
  }

  /// Current coordinates from the native bridge, dropped into the composer as
  /// text the model can use (and the user can open).
  Future<void> _attachLocation() async {
    try {
      final fix = await Device.currentLocation();
      final lat = (fix['lat'] as num?)?.toDouble();
      final lon = (fix['lon'] as num?)?.toDouble();
      if (lat == null || lon == null) {
        throw DeviceException('The bridge returned no coordinates.');
      }
      _insertText(formatLocationSnippet(lat, lon));
    } catch (e) {
      if (!mounted) return;
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(content: Text('Could not get the location: $e')),
      );
    }
  }

  void _insertText(String text) {
    final needsBreak = _input.text.isNotEmpty && !_input.text.endsWith('\n');
    _input.text = '${_input.text}${needsBreak ? '\n' : ''}$text';
    _input.selection = TextSelection.collapsed(offset: _input.text.length);
    _requestComposerFocus();
  }

  /// Raw replacement of the current selection, used by dictation: the
  /// transcript lands exactly where the caret was.
  void _insertAtCursor(String text) {
    if (text.isEmpty) return;
    final value = _input.value;
    final current = value.text;
    final selection = value.selection;
    final start = selection.isValid ? selection.start : current.length;
    final end = selection.isValid ? selection.end : current.length;
    _input.value = TextEditingValue(
      text: current.replaceRange(start, end, text),
      selection: TextSelection.collapsed(offset: start + text.length),
    );
    _requestComposerFocus();
  }

  /// One utterance through the system recogniser. The bridge asks for
  /// RECORD_AUDIO itself; a refusal or a missing service throws and only the
  /// snackbar changes.
  Future<void> _dictate() async {
    if (_dictating) return;
    setState(() => _dictating = true);
    try {
      final transcript = await Device.listen();
      if (!mounted) return;
      _insertAtCursor(transcript);
    } catch (e) {
      if (!mounted) return;
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(content: Text('Could not dictate: $e')),
      );
    } finally {
      if (mounted) setState(() => _dictating = false);
    }
  }

  void _startEdit(AppState app, ChatMessage message) {
    if (app.running) {
      Device.toast('Stop the run before editing an earlier message.')
          .catchError((_) {});
      return;
    }
    // Only user messages reach this point (the call site never passes a
    // reply): a reply is not editable history.
    setState(() {
      _editingId = message.id;
      _pending
        ..clear()
        ..addAll(message.images);
    });
    _input.text = message.text;
    _input.selection = TextSelection.collapsed(offset: _input.text.length);
    _requestComposerFocus();
    _scrollToEnd();
  }

  void _cancelEdit() {
    setState(() => _editingId = null);
    _input.clear();
    _focus.unfocus();
  }

  void _send(AppState app) {
    final text = _input.text;
    if (text.trim().isEmpty && _pending.isEmpty) return;
    final images = List<Attachment>.of(_pending);
    final editing = _editingId;
    _input.clear();
    setState(() {
      _pending.clear();
      _editingId = null;
    });
    // Queueing a follow-up mid-run keeps the keyboard up for the next one;
    // a fresh send drops it.
    if (!app.running) _focus.unfocus();
    if (editing != null) {
      app.editMessage(editing, text, images: images);
      return;
    }
    if (app.running) {
      // Queue instead of refusing: the send button works while a run is live.
      app.queue(text, images: images);
    } else {
      app.send(text, images: images);
    }
  }

  void _useSuggestion(String text) {
    _input.text = text;
    _input.selection = TextSelection.collapsed(offset: text.length);
    _requestComposerFocus();
  }

  @override
  Widget build(BuildContext context) {
    final app = AppScope.of(context);
    final showBanner = !app.allFiles || !app.screenControl;
    // Thread switched under the composer: stash this chat's draft, restore
    // the incoming chat's (applied post-frame, controllers dislike build-time
    // mutation loops).
    final threadId = app.thread.id;
    if (_draftThreadId == null) {
      _draftThreadId = threadId;
    } else if (_draftThreadId != threadId) {
      final fromId = _draftThreadId!;
      final stashText = _input.text;
      final stashPending = List<Attachment>.of(_pending);
      _draftThreadId = threadId;
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (!mounted) return;
        _drafts[fromId] = (text: stashText, pending: stashPending);
        final draft = _drafts[threadId];
        _input.text = draft?.text ?? '';
        _input.selection =
            TextSelection.collapsed(offset: _input.text.length);
        setState(() {
          _pending
            ..clear()
            ..addAll(draft?.pending ?? const []);
          _editingId = null;
        });
      });
    }
    final entries = splitTranscript(app.messages);
    // One engine runs at a time; its status row, stop button and back guard
    // belong only to the thread that owns it, never to an idle chat the user
    // switched to while it keeps running.
    final viewingRun = app.viewingRun;
    final showRunStatus = viewingRun && app.status != _runCommandStatus;

    return PopScope(
      canPop: !viewingRun,
      onPopInvokedWithResult: (didPop, _) {
        if (didPop) return;
        Device.toast('Agent is running. Use Home, or stop the run first.')
            .catchError((_) {});
      },
      child: Scaffold(
        key: _scaffoldKey,
        resizeToAvoidBottomInset: true,
        drawer: _ThreadsDrawer(app: app),
        onDrawerChanged: (opened) {
          if (opened) {
            _drawerHadFocus = _focus.hasFocus;
            if (!_drawerHadFocus) _dropKeyboardFocusSoon();
          } else if (!_drawerHadFocus) {
            _dropKeyboardFocusSoon();
          }
        },
        // Flutter's own DrawerController tracks the finger and settles by
        // distance or velocity. Widening its edge region to the screen makes
        // that native drag available anywhere without a second gesture arena.
        drawerEdgeDragWidth: MediaQuery.sizeOf(context).width,
        appBar: _appBar(app),
        body: Column(
          children: [
            if (showBanner) _PermissionBanner(app: app),
            Expanded(
              child: Stack(
                children: [
                  if (app.messages.isEmpty)
                    EmptyHero(onSuggestion: _useSuggestion)
                  else
                    Positioned.fill(
                      child: AutoFollowScroll(
                        key: _followKey,
                        controller: _scroll,
                        conversationId: app.thread.id,
                        contentSize: transcriptContentSize(app.messages) +
                            (showRunStatus ? 28 : 0),
                        // Flat chronological entries: user bubbles, answer
                        // bodies, thinking blocks and collapsed tool runs
                        // interleave the way they happened.
                        child: ListView.builder(
                          controller: _scroll,
                          padding: const EdgeInsets.fromLTRB(14, 12, 14, 8),
                          // Live status ("thinking" / current tool) rides as
                          // the trailing transcript row, inline with the
                          // text — not pinned above the composer. A live
                          // run_command's group header already carries the
                          // state (spinner + title + elapsed), so its status
                          // row is dropped instead of saying it twice.
                          itemCount: entries.length + (showRunStatus ? 1 : 0),
                          itemBuilder: (context, index) {
                            if (index >= entries.length) {
                              return _StatusLine(status: app.status);
                            }
                            final entry = entries[index];
                            switch (entry.kind) {
                              case TranscriptEntryKind.user:
                                return MessageView(
                                  key: ValueKey(entry.id),
                                  message: entry.message!,
                                  // Only user messages are editable
                                  // history; a reply never gets the pencil.
                                  onEdit: (m) => _startEdit(app, m),
                                );
                              case TranscriptEntryKind.body:
                                return MessageView(
                                  key: ValueKey(entry.id),
                                  message: entry.message!,
                                  showUsage: app.settings.showToolDetails &&
                                      entry.isLastBodyOfTurn,
                                  showCopy: entry.isLastBodyOfTurn,
                                );
                              case TranscriptEntryKind.thinking:
                                return ThinkingInline(
                                  key: ValueKey('think-${entry.id}'),
                                  message: entry.message!,
                                );
                              case TranscriptEntryKind.tools:
                                return ToolActivityGroup(
                                  key: ValueKey('tools-${entry.id}'),
                                  calls: entry.tools,
                                  onBackgroundCommand: (jobId) =>
                                      app.backgroundCommand(jobId),
                                );
                            }
                          },
                        ),
                      ),
                    ),
                  if (_showJump && app.messages.isNotEmpty)
                    Positioned(
                      right: 14,
                      bottom: 10,
                      child: _JumpToBottom(
                        onTap: () {
                          _scrollToEnd();
                          setState(() => _showJump = false);
                        },
                      ),
                    ),
                ],
              ),
            ),
            if (app.pendingExternalPrompt != null)
              _ExternalPromptBanner(app: app),
            _composer(app),
          ],
        ),
      ),
    );
  }

  /// Flutter's popup rows reach the accessibility tree without their text on
  /// this build, so TalkBack (and any dump-based test) sees five blank items.
  /// Give each row an explicit label.
  Widget _menuLabel(String text) => Semantics(
        label: text,
        excludeSemantics: true,
        child: Text(text),
      );

  PreferredSizeWidget _appBar(AppState app) {
    return AppBar(
      titleSpacing: 14,
      title: Row(
        children: [
          Container(
            width: 30,
            height: 30,
            decoration: BoxDecoration(
              color: kPanel,
              borderRadius: BorderRadius.circular(9),
              border: Border.all(color: kLine),
            ),
            child: Icon(Icons.auto_awesome, size: 16, color: kAccent),
          ),
          SizedBox(width: 10),
          Expanded(
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              mainAxisAlignment: MainAxisAlignment.center,
              children: [
                Text(
                  app.thread.title == 'New chat'
                      ? 'Mobile Agent'
                      : app.thread.title,
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                  style: TextStyle(
                      fontSize: 15.5,
                      fontWeight: FontWeight.w600,
                      color: kText),
                ),
                Text(
                  modelDisplayName(app.catalog, app.settings.model),
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                  style: kMono.copyWith(fontSize: 10.5, color: kDim),
                ),
              ],
            ),
          ),
        ],
      ),
      actions: [
        IconButton(
          tooltip: 'New chat',
          onPressed: app.viewingRun ? null : app.newChat,
          icon: Icon(Icons.add_comment_outlined, size: 19),
        ),
        PopupMenuButton<String>(
          tooltip: 'More',
          icon: Icon(Icons.more_vert, size: 20),
          color: kPanelHi,
          onOpened: () => _menuHadFocus = _focus.hasFocus,
          onCanceled: () {
            if (!_menuHadFocus) _dropKeyboardFocusSoon();
          },
          onSelected: (value) {
            if (!_menuHadFocus) _dropKeyboardFocusSoon();
            switch (value) {
              case 'threads':
                _showThreads(app);
                break;
              case 'settings':
                Navigator.of(context).push(
                  MaterialPageRoute<void>(builder: (_) => SettingsScreen()),
                );
                break;
              case 'usage':
                Navigator.of(context).push(
                  MaterialPageRoute<void>(
                    builder: (_) => UsageScreen(settings: app.settings),
                  ),
                );
                break;
              case 'browser':
                _openBrowser(app);
                break;
              case 'permissions':
                _showPermissions(app);
                break;
              case 'new':
                app.newChat();
                break;
            }
          },
          itemBuilder: (_) => [
            PopupMenuItem(value: 'threads', child: _menuLabel('Chats')),
            PopupMenuItem(value: 'new', child: _menuLabel('New chat')),
            PopupMenuItem(value: 'browser', child: _menuLabel('Browser')),
            PopupMenuItem(
              value: 'permissions',
              child: _menuLabel(
                  'Permissions: ${app.settings.permissionMode.label}'),
            ),
            PopupMenuItem(value: 'settings', child: _menuLabel('Settings')),
            PopupMenuItem(value: 'usage', child: _menuLabel('Usage')),
          ],
        ),
        SizedBox(width: 4),
      ],
    );
  }

  Widget _composer(AppState app) {
    return Container(
      decoration: BoxDecoration(
        color: kInk,
        border: Border(top: BorderSide(color: kLine)),
      ),
      child: SafeArea(
        top: false,
        child: Padding(
          padding: EdgeInsets.fromLTRB(12, 9, 12, 9),
          child: Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              if (_editingId != null)
                Padding(
                  padding: const EdgeInsets.only(bottom: 8),
                  child: Row(
                    children: [
                      Icon(Icons.edit_outlined, size: 14, color: kAccent),
                      const SizedBox(width: 7),
                      Expanded(
                        child: Text(
                          'Editing an earlier message. Sending replaces it and '
                          'continues from there.',
                          style: TextStyle(fontSize: 11.5, color: kDim),
                        ),
                      ),
                      InkWell(
                        borderRadius: BorderRadius.circular(12),
                        onTap: _cancelEdit,
                        child: Padding(
                          padding: const EdgeInsets.all(3),
                          child: Icon(Icons.close, size: 15, color: kDim),
                        ),
                      ),
                    ],
                  ),
                ),
              if (_pending.isNotEmpty)
                Padding(
                  padding: EdgeInsets.only(bottom: 8),
                  child: Wrap(
                    runSpacing: 8,
                    children: [
                      for (var i = 0; i < _pending.length; i++)
                        Padding(
                          padding: EdgeInsets.only(right: 8),
                          child: Stack(
                            clipBehavior: Clip.none,
                            children: [
                              AttachmentThumb(
                                  attachment: _pending[i], size: 54),
                              Positioned(
                                right: -6,
                                top: -6,
                                child: InkWell(
                                  onTap: () =>
                                      setState(() => _pending.removeAt(i)),
                                  child: Container(
                                    padding: EdgeInsets.all(2),
                                    decoration: BoxDecoration(
                                        color: kInk, shape: BoxShape.circle),
                                    child: Icon(Icons.close,
                                        size: 13, color: kDim),
                                  ),
                                ),
                              ),
                            ],
                          ),
                        ),
                    ],
                  ),
                ),
              if (app.queued.isNotEmpty)
                Padding(
                  padding: const EdgeInsets.only(bottom: 8),
                  child: Wrap(
                    spacing: 6,
                    runSpacing: 6,
                    children: [
                      for (var i = 0; i < app.queued.length; i++)
                        InputChip(
                          label: Text(
                            app.queued[i].text.isEmpty
                                ? 'image'
                                : app.queued[i].text,
                            maxLines: 1,
                            overflow: TextOverflow.ellipsis,
                            style:
                                const TextStyle(fontSize: 11.5, color: kText),
                          ),
                          backgroundColor: kPanelHi,
                          side: const BorderSide(color: kLine),
                          deleteIconColor: kDim,
                          onDeleted: () => app.cancelQueued(i),
                        ),
                    ],
                  ),
                ),
              ComposerCard(
                controller: _input,
                focusNode: _focus,
                onFieldTap: () => _focusGuardToken++,
                attach: Builder(
                  builder: (anchor) => AttachButton(
                    open: _attachOpen,
                    busy: _picking,
                    onTap: () => _attachMenu(anchor),
                  ),
                ),
                chips: Row(
                  children: [
                    Flexible(
                      child: PermissionChip(
                        mode: app.settings.permissionMode,
                        onTap: () => _showPermissions(app),
                      ),
                    ),
                    const SizedBox(width: 6),
                    Flexible(
                      child: ModelChip(
                        model:
                            modelDisplayName(app.catalog, app.settings.model),
                        onTap: () => _pickModel(app),
                      ),
                    ),
                  ],
                ),
                running: app.viewingRun,
                hasAttachments: _pending.isNotEmpty,
                listening: _dictating,
                onMic: _dictate,
                onSend: () => _send(app),
                onStop: app.stop,
              ),
            ],
          ),
        ),
      ),
    );
  }

  Future<void> _pickModel(AppState app) async {
    await showModelSheet(context, app: app);
  }

  Future<void> _showPermissions(AppState app) async {
    final chosen = await showModalBottomSheet<PermissionMode>(
      context: context,
      backgroundColor: kPanel,
      showDragHandle: true,
      builder: (sheet) => SafeArea(
        child: AnimatedBuilder(
          animation: app,
          builder: (context, _) => SingleChildScrollView(
            child: Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              Padding(
                padding: const EdgeInsets.fromLTRB(18, 0, 18, 6),
                child: Align(
                  alignment: AlignmentDirectional.centerStart,
                  child: Text('Permission mode',
                      style: TextStyle(
                          fontSize: 16,
                          fontWeight: FontWeight.w600,
                          color: kText)),
                ),
              ),
              for (final mode in PermissionMode.values)
                ListTile(
                  title: Text(mode.label,
                      style: TextStyle(
                          fontSize: 14,
                          color: mode == app.settings.permissionMode
                              ? kAccent
                              : kText)),
                  subtitle: Text(mode.detail,
                      style: TextStyle(fontSize: 11.5, color: kDim)),
                  trailing: mode == app.settings.permissionMode
                      ? Icon(Icons.check_circle, size: 18, color: kAccent)
                      : const SizedBox(width: 18),
                  onTap: () => Navigator.of(sheet).pop(mode),
                ),
              const SizedBox(height: 10),
              Padding(
                padding: const EdgeInsets.fromLTRB(18, 0, 18, 14),
                child: Text(
                  'The agent cannot change this from inside a run. Writes stay '
                  'governed by the write switch in Settings.',
                  style: TextStyle(fontSize: 11, color: kDim, height: 1.4),
                ),
              ),
            ],
            ),
          ),
        ),
      ),
    );
    if (chosen == null || !mounted) return;
    if (chosen == app.settings.permissionMode) return;
    await app.updateSettings(app.settings.copyWith(permissionMode: chosen));
  }

  Future<void> _openBrowser(AppState app) async {
    final url = await Navigator.of(context).push<String>(
      MaterialPageRoute(builder: (_) => BrowserScreen()),
    );
    if (url == null || url.isEmpty || !mounted) return;
    setState(() {
      _input.text =
          'Using your own browser, open $url and tell me what matters on it.';
      _input.selection = TextSelection.collapsed(offset: _input.text.length);
    });
  }

  void _showThreads(AppState app) {
    showModalBottomSheet<void>(
      context: context,
      backgroundColor: kPanel,
      showDragHandle: true,
      builder: (sheetContext) {
        return AnimatedBuilder(
          animation: app,
          builder: (context, _) {
            final threads = app.threads;
            return SafeArea(
              child: Column(
                mainAxisSize: MainAxisSize.min,
                children: [
                  Padding(
                    padding: EdgeInsets.fromLTRB(18, 0, 18, 8),
                    child: Align(
                      alignment: AlignmentDirectional.centerStart,
                      child: Text('Chats',
                          style: TextStyle(
                              fontSize: 16, fontWeight: FontWeight.w600)),
                    ),
                  ),
                  if (threads.isEmpty)
                    Padding(
                      padding: EdgeInsets.all(24),
                      child: Text('No saved chats yet.',
                          style: TextStyle(color: kDim)),
                    )
                  else
                    Flexible(
                      child: ListView.builder(
                        shrinkWrap: true,
                        itemCount: threads.length,
                        itemBuilder: (context, index) {
                          final thread = threads[index];
                          final active = thread.id == app.thread.id;
                          return ListTile(
                            title: Text(
                              thread.title,
                              maxLines: 1,
                              overflow: TextOverflow.ellipsis,
                              style: TextStyle(
                                fontSize: 14.5,
                                color: active ? kAccent : kText,
                              ),
                            ),
                            subtitle: Text(
                              '${thread.count} messages · ${_relative(thread.updatedAt)}',
                              style: TextStyle(fontSize: 11.5, color: kDim),
                            ),
                            trailing: IconButton(
                              icon: Icon(Icons.delete_outline, size: 18),
                              onPressed: () => _confirmDeleteThread(context, app, thread.id, thread.title),
                            ),
                            onTap: () {
                              app.openThread(thread.id);
                              Navigator.of(sheetContext).pop();
                            },
                          );
                        },
                      ),
                    ),
                ],
              ),
            );
          },
        );
      },
    );
  }

  String _relative(DateTime time) {
    final diff = DateTime.now().difference(time);
    if (diff.inMinutes < 1) return 'now';
    if (diff.inMinutes < 60) return '${diff.inMinutes}m ago';
    if (diff.inHours < 24) return '${diff.inHours}h ago';
    return '${diff.inDays}d ago';
  }
}

/// The "+" control at the leading edge of the composer. Reads ✕ while its
/// popup is open, so the same spot closes it.
class AttachButton extends StatelessWidget {
  const AttachButton({
    super.key,
    required this.open,
    required this.busy,
    required this.onTap,
  });

  final bool open;
  final bool busy;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    return Semantics(
      button: true,
      label: open ? 'Close attach menu' : 'Attach',
      child: InkWell(
        borderRadius: BorderRadius.circular(20),
        onTap: busy ? null : onTap,
        child: SizedBox(
          width: 36,
          height: 36,
          child: Center(
            child: busy
                ? SizedBox(
                    width: 16,
                    height: 16,
                    child: CircularProgressIndicator(
                        strokeWidth: 1.4, color: kAccent),
                  )
                : Icon(
                    open ? Icons.close : Icons.add,
                    size: open ? 19 : 23,
                    color: kDim,
                  ),
          ),
        ),
      ),
    );
  }
}

/// A stable composer tree: the field always occupies the same slot above one
/// controls row — `+ · permission · model · spacer · mic · send`. The chips
/// are permanent residents of that row, never focus- or text-conditional.
/// Typing only changes values and the send state; it never re-parents the
/// EditableText or tears down its IME connection.
class ComposerCard extends StatelessWidget {
  const ComposerCard({
    super.key,
    required this.controller,
    required this.focusNode,
    required this.attach,
    required this.chips,
    required this.running,
    required this.hasAttachments,
    required this.onSend,
    required this.onStop,
    required this.onMic,
    this.onFieldTap,
    this.listening = false,
  });

  final TextEditingController controller;
  final FocusNode focusNode;

  /// The "+" control; it is its own widget because it owns an anchor context.
  final Widget attach;

  /// Permission and model chips, always present in the controls row.
  final Widget chips;

  final bool running;
  final bool hasAttachments;
  final bool listening;
  final VoidCallback onMic;
  final VoidCallback onSend;
  final VoidCallback onStop;

  /// Bumps the owner's focus guard: an explicit tap into the field cancels
  /// any pending keyboard-drop scheduled by a menu/drawer excursion.
  final VoidCallback? onFieldTap;

  @override
  Widget build(BuildContext context) {
    return Container(
      decoration: BoxDecoration(
        color: kPanel,
        borderRadius: BorderRadius.circular(22),
        border: Border.all(color: kLine),
      ),
      padding: const EdgeInsets.fromLTRB(6, 3, 7, 3),
      child: ValueListenableBuilder<TextEditingValue>(
        valueListenable: controller,
        builder: (context, value, _) {
          final hasText = value.text.trim().isNotEmpty;
          final hasContent = hasText || hasAttachments;
          final stopping = running && !hasContent;
          final canSend = running || hasContent;

          return Column(
            mainAxisSize: MainAxisSize.min,
            children: [
              Padding(
                padding: const EdgeInsets.fromLTRB(10, 4, 10, 0),
                child: TextField(
                  controller: controller,
                  focusNode: focusNode,
                  onTap: onFieldTap,
                  minLines: 1,
                  maxLines: 5,
                  textCapitalization: TextCapitalization.sentences,
                  style: TextStyle(fontSize: 15, color: kText),
                  decoration: const InputDecoration(
                    filled: false,
                    border: InputBorder.none,
                    enabledBorder: InputBorder.none,
                    focusedBorder: InputBorder.none,
                    hintText: 'Message',
                    contentPadding: EdgeInsets.symmetric(vertical: 10),
                  ),
                ),
              ),
              Padding(
                padding: const EdgeInsets.fromLTRB(2, 0, 2, 6),
                child: Row(
                  crossAxisAlignment: CrossAxisAlignment.center,
                  children: [
                    attach,
                    const SizedBox(width: 6),
                    Expanded(child: chips),
                    const SizedBox(width: 6),
                    MicButton(
                      listening: listening,
                      onTap: listening ? null : onMic,
                    ),
                    const SizedBox(width: 2),
                    SendButton(
                      stopping: stopping,
                      enabled: canSend || stopping,
                      running: running,
                      onSend: onSend,
                      onStop: onStop,
                    ),
                  ],
                ),
              ),
            ],
          );
        },
      ),
    );
  }
}

/// Dictation. Lights up while the native recogniser is working.
class MicButton extends StatelessWidget {
  const MicButton({super.key, required this.onTap, this.listening = false});

  final VoidCallback? onTap;
  final bool listening;

  @override
  Widget build(BuildContext context) {
    return Semantics(
      button: true,
      label: listening ? 'Listening' : 'Dictate',
      child: InkWell(
        borderRadius: BorderRadius.circular(20),
        onTap: onTap,
        child: SizedBox(
          width: 38,
          height: 46,
          child: Center(
            child: listening
                ? SizedBox(
                    width: 16,
                    height: 16,
                    child: CircularProgressIndicator(
                        strokeWidth: 1.4, color: kAccent),
                  )
                : const Icon(Icons.mic_none, size: 22, color: kDim),
          ),
        ),
      ),
    );
  }
}

/// The primary control: a 46dp rounded square. Enabled send fills with the
/// accent and carries the near-black glyph; disabled it dims to the light
/// neutral fill (a dark fill like kPanelHi is too close to ink for the glyph
/// to read), and during a run with an empty field it becomes the soft
/// danger stop square. Only the enabled colours differ from the at-rest
/// reference; size and radius never change.
class SendButton extends StatelessWidget {
  const SendButton({
    super.key,
    required this.stopping,
    required this.enabled,
    required this.running,
    required this.onSend,
    required this.onStop,
  });

  /// Light neutral fill; the dark arrow needs ~9:1 against it.
  static const Color fill = Color(0xFFE7E9EF);

  /// Glyph colour on the accent fill, the app's convention for text on
  /// accent (see the provider chips in Settings).
  static const Color onAccent = Color(0xFF170C03);

  final bool stopping;
  final bool enabled;
  final bool running;
  final VoidCallback onSend;
  final VoidCallback onStop;

  @override
  Widget build(BuildContext context) {
    return SizedBox(
      width: 46,
      height: 46,
      child: Semantics(
        button: true,
        label: stopping
            ? 'Stop run'
            : (running ? 'Queue message' : 'Send message'),
        child: IconButton(
          tooltip: stopping ? 'Stop' : 'Send',
          onPressed: stopping ? onStop : (enabled ? onSend : null),
          icon: Icon(
            stopping ? Icons.stop_rounded : Icons.arrow_upward_rounded,
            size: 23,
          ),
          style: IconButton.styleFrom(
            backgroundColor: stopping ? kDangerSoft : kAccent,
            foregroundColor: stopping ? kDanger : onAccent,
            disabledBackgroundColor: fill.withValues(alpha: 0.34),
            disabledForegroundColor: kInk.withValues(alpha: 0.55),
            shape: RoundedRectangleBorder(
              borderRadius: BorderRadius.circular(16),
            ),
            padding: EdgeInsets.zero,
          ),
        ),
      ),
    );
  }
}

/// Current permission mode in the composer ("Manual ∨"). Opens the same sheet
/// as the overflow-menu entry — one sheet, one behaviour.
class PermissionChip extends StatelessWidget {
  const PermissionChip({super.key, required this.mode, required this.onTap});

  final PermissionMode mode;
  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    final chipColor = switch (mode) {
      PermissionMode.manual => kWarn,
      PermissionMode.auto => kAccent,
      PermissionMode.unrestricted => kDanger,
    };
    return Semantics(
      button: true,
      label: 'Permission mode: ${mode.label}',
      child: InkWell(
        borderRadius: BorderRadius.circular(20),
        onTap: onTap,
        child: Container(
          padding: const EdgeInsets.symmetric(horizontal: 9, vertical: 6),
          decoration: BoxDecoration(
            color: chipColor.withValues(alpha: 0.16),
            borderRadius: BorderRadius.circular(20),
            border: Border.all(color: chipColor.withValues(alpha: 0.6)),
          ),
          child: Row(
            mainAxisSize: MainAxisSize.min,
            children: [
              Flexible(
                child: Text(
                  mode.label,
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                  style: kMono.copyWith(fontSize: 11, color: chipColor),
                ),
              ),
              Icon(Icons.arrow_drop_down, size: 16, color: chipColor),
            ],
          ),
        ),
      ),
    );
  }
}

class _ThreadsDrawer extends StatelessWidget {
  const _ThreadsDrawer({required this.app});

  final AppState app;

  @override
  Widget build(BuildContext context) {
    final threads = app.threads;
    return Drawer(
      backgroundColor: kPanel,
      child: SafeArea(
        child: Column(
          children: [
            Padding(
              padding: const EdgeInsets.fromLTRB(16, 12, 12, 8),
              child: Row(
                children: [
                  Icon(Icons.auto_awesome, size: 16, color: kAccent),
                  const SizedBox(width: 8),
                  const Expanded(
                    child: Text(
                      'Chats',
                      style: TextStyle(
                          fontSize: 16,
                          fontWeight: FontWeight.w600,
                          color: kText),
                    ),
                  ),
                  IconButton(
                    tooltip: 'New chat',
                    icon: const Icon(Icons.add_comment_outlined, size: 18),
                    onPressed: () {
                      app.newChat();
                      Navigator.of(context).pop();
                    },
                  ),
                ],
              ),
            ),
            const Divider(height: 1, color: kLine),
            Expanded(
              child: threads.isEmpty
                  ? const Center(
                      child: Text('No saved chats yet.',
                          style: TextStyle(color: kDim)),
                    )
                  : ListView.builder(
                      itemCount: threads.length,
                      itemBuilder: (context, index) {
                        final thread = threads[index];
                        final active = thread.id == app.thread.id;
                        return ListTile(
                          selected: active,
                          selectedTileColor: kAccentSoft,
                          title: Text(
                            thread.title,
                            maxLines: 1,
                            overflow: TextOverflow.ellipsis,
                            style: TextStyle(
                              fontSize: 13.5,
                              color: active ? kAccent : kText,
                            ),
                          ),
                          subtitle: Text(
                            '${thread.count} messages',
                            style: kMono.copyWith(fontSize: 10, color: kDim),
                          ),
                          trailing: IconButton(
                            icon: const Icon(Icons.delete_outline, size: 16),
                            onPressed: () => _confirmDeleteThread(context, app, thread.id, thread.title),
                          ),
                          onTap: () {
                            app.openThread(thread.id);
                            Navigator.of(context).pop();
                          },
                        );
                      },
                    ),
            ),
            const Divider(height: 1, color: kLine),
            ListTile(
              leading: const Icon(Icons.settings_outlined, size: 18),
              title: const Text('Settings', style: TextStyle(fontSize: 13.5)),
              onTap: () {
                Navigator.of(context).pop();
                Navigator.of(context).push(
                  MaterialPageRoute<void>(
                      builder: (_) => const SettingsScreen()),
                );
              },
            ),
          ],
        ),
      ),
    );
  }
}

/// A cheap revision of visible transcript content. Streaming changes increase
/// it; status-only rebuilds do not, so they cannot trigger auto-follow.
int transcriptContentSize(List<ChatMessage> messages) {
  var size = messages.length;
  for (final message in messages) {
    size += message.text.length + message.reasoning.length;
    size += message.toolArgs?.length ?? 0;
    for (final call in message.toolCalls) {
      size += call.arguments.length;
    }
  }
  return size;
}

/// Keeps a transcript pinned only while the user is at its end. Content changes
/// schedule a post-frame jump; rebuilding by itself never scrolls. Any upward
/// user drag drops follow immediately, and only returning within 32 px of the
/// end arms it again.
class AutoFollowScroll extends StatefulWidget {
  const AutoFollowScroll({
    super.key,
    required this.controller,
    required this.conversationId,
    required this.contentSize,
    required this.child,
  });

  static const double endThreshold = 32;

  final ScrollController controller;
  final Object conversationId;
  final int contentSize;
  final Widget child;

  @override
  State<AutoFollowScroll> createState() => AutoFollowScrollState();
}

class AutoFollowScrollState extends State<AutoFollowScroll> {
  bool _follow = true;
  bool _scheduled = false;
  double? _viewport;

  bool get _atEnd {
    if (!widget.controller.hasClients) return false;
    final position = widget.controller.position;
    return position.pixels >=
        position.maxScrollExtent - AutoFollowScroll.endThreshold;
  }

  @override
  void initState() {
    super.initState();
    _scheduleScroll();
  }

  @override
  void didUpdateWidget(AutoFollowScroll oldWidget) {
    super.didUpdateWidget(oldWidget);
    final changedConversation =
        oldWidget.conversationId != widget.conversationId;
    if (changedConversation) {
      _follow = true;
      _scheduleScroll();
      return;
    }
    if (widget.contentSize <= oldWidget.contentSize) return;
    if (!widget.controller.hasClients) {
      _scheduleScroll();
      return;
    }
    // Content grew while the view was no longer pinned at the end — the user
    // expanded a tool run or scrolled inside one. Do not yank them back down;
    // follow only continues when they were still at the end before growth.
    if (!_atEnd && !_scheduled) {
      _follow = false;
      return;
    }
    _scheduleScroll();
  }

  /// The composer's keyboard resizes the viewport instead of the content.
  /// Shrinking it adds scroll extent without any user drag; a follow-armed
  /// transcript stays pinned through the resize and for the next token.
  bool _onScrollMetrics(ScrollMetricsNotification notification) {
    if (notification.depth != 0) return false;
    final viewport = notification.metrics.viewportDimension;
    final previous = _viewport;
    _viewport = viewport;
    if (previous != null && viewport != previous && _follow) {
      _scheduleScroll();
    }
    return false;
  }

  void scrollToEnd() {
    _follow = true;
    _scheduleScroll();
  }

  void _scheduleScroll() {
    if (!_follow || _scheduled) return;
    _scheduled = true;
    WidgetsBinding.instance.addPostFrameCallback((_) {
      _scheduled = false;
      if (!mounted || !_follow || !widget.controller.hasClients) return;
      final position = widget.controller.position;
      final target = position.maxScrollExtent;
      if ((target - position.pixels).abs() < 1) return;
      // Streaming rebuilds would continually restart an animation.
      widget.controller.jumpTo(target);
    });
  }

  bool _onScrollNotification(ScrollNotification notification) {
    if (notification is UserScrollNotification &&
        notification.direction == ScrollDirection.reverse) {
      _follow = false;
    }
    if (notification is ScrollUpdateNotification &&
        notification.dragDetails != null) {
      final delta = notification.scrollDelta ?? 0;
      if (delta < 0) _follow = false;
      if (delta > 0 && _atEnd) _follow = true;
    }
    if (notification is ScrollEndNotification && _atEnd) {
      _follow = true;
    }
    return false;
  }

  @override
  Widget build(BuildContext context) {
    return NotificationListener<ScrollMetricsNotification>(
      onNotification: _onScrollMetrics,
      child: NotificationListener<ScrollNotification>(
        onNotification: _onScrollNotification,
        child: widget.child,
      ),
    );
  }
}

class _JumpToBottom extends StatelessWidget {
  const _JumpToBottom({required this.onTap});

  final VoidCallback onTap;

  @override
  Widget build(BuildContext context) {
    return Material(
      color: kPanelHi,
      elevation: 4,
      shadowColor: Colors.black54,
      shape: StadiumBorder(side: BorderSide(color: kLine)),
      child: InkWell(
        customBorder: const StadiumBorder(),
        onTap: onTap,
        child: Padding(
          padding: const EdgeInsets.symmetric(horizontal: 12, vertical: 8),
          child: Row(
            mainAxisSize: MainAxisSize.min,
            children: [
              Icon(Icons.arrow_downward_rounded, size: 15, color: kAccent),
              const SizedBox(width: 6),
              Text('latest', style: kMono.copyWith(fontSize: 11, color: kText)),
            ],
          ),
        ),
      ),
    );
  }
}

/// Live run status as a transcript row: spinner + what the agent is doing
/// now (`thinking`, a tool name, `rate limited · …`), inline at the end of
/// the conversation instead of pinned above the composer.
class _StatusLine extends StatelessWidget {
  const _StatusLine({required this.status});
  final String? status;

  @override
  Widget build(BuildContext context) {
    return Container(
      padding: const EdgeInsets.fromLTRB(2, 6, 2, 2),
      child: Row(
        children: [
          SizedBox(
            width: 11,
            height: 11,
            child: CircularProgressIndicator(strokeWidth: 1.3, color: kAccent),
          ),
          SizedBox(width: 9),
          Text(
            status ?? 'working',
            style: kMono.copyWith(fontSize: 11, color: kDim),
          ),
        ],
      ),
    );
  }
}

/// A prompt arrived from outside the app (Tasker/adb/another app). It never
/// runs on its own: the user reads it here and taps Run or Discard.
class _ExternalPromptBanner extends StatelessWidget {
  const _ExternalPromptBanner({required this.app});

  final AppState app;

  @override
  Widget build(BuildContext context) {
    final prompt = app.pendingExternalPrompt ?? '';
    return Material(
      color: kPanel,
      child: Container(
        width: double.infinity,
        padding: const EdgeInsets.fromLTRB(16, 9, 8, 9),
        decoration: const BoxDecoration(
          border: Border(bottom: BorderSide(color: kLine)),
        ),
        child: Row(
          children: [
            Icon(Icons.input_rounded, size: 15, color: kAccent),
            const SizedBox(width: 9),
            Expanded(
              child: Text(
                'External prompt: $prompt',
                maxLines: 2,
                overflow: TextOverflow.ellipsis,
                style: const TextStyle(fontSize: 13, color: kText),
              ),
            ),
            TextButton(
              onPressed: app.dismissExternalPrompt,
              child: const Text('Discard',
                  style: TextStyle(fontSize: 13, color: kDim)),
            ),
            FilledButton(
              onPressed: app.runExternalPrompt,
              style: FilledButton.styleFrom(
                  backgroundColor: kAccent, foregroundColor: Colors.black),
              child: const Text('Run', style: TextStyle(fontSize: 13)),
            ),
          ],
        ),
      ),
    );
  }
}

/// Deleting a thread is irreversible; confirm before the trash tap lands.
Future<void> _confirmDeleteThread(
    BuildContext context, AppState app, String id, String title) async {
  final ok = await showDialog<bool>(
    context: context,
    builder: (dialog) => AlertDialog(
      backgroundColor: kPanel,
      title: const Text('Delete this chat?',
          style: TextStyle(fontSize: 16, color: kText)),
      content: Text('"$title" and its messages will be gone for good.',
          style: const TextStyle(fontSize: 13.5, color: kDim, height: 1.45)),
      actions: [
        TextButton(
          onPressed: () => Navigator.of(dialog).pop(false),
          style: TextButton.styleFrom(foregroundColor: kDim),
          child: const Text('Cancel'),
        ),
        FilledButton(
          onPressed: () => Navigator.of(dialog).pop(true),
          style: FilledButton.styleFrom(
              backgroundColor: kDanger, foregroundColor: Colors.black),
          child: const Text('Delete'),
        ),
      ],
    ),
  );
  if (ok == true) await app.deleteThread(id);
}

class _PermissionBanner extends StatelessWidget {
  const _PermissionBanner({required this.app});

  final AppState app;

  @override
  Widget build(BuildContext context) {
    final bits = <String>[
      if (!app.allFiles) 'files off',
      if (!app.screenControl) 'screen control disconnected',
    ];
    return Material(
      color: kPanel,
      child: InkWell(
        onTap: () {
          // Route by what is actually missing: All-files opens its system
          // page; screen control repairs the binding.
          if (!app.allFiles) {
            unawaited(Device.requestAllFiles());
          } else {
            unawaited(app.repairScreenControl());
          }
        },
        child: Container(
          width: double.infinity,
          padding: EdgeInsets.symmetric(horizontal: 16, vertical: 9),
          decoration: BoxDecoration(
            border: Border(bottom: BorderSide(color: kLine)),
          ),
          child: Row(
            children: [
              Icon(Icons.info_outline, size: 15, color: kAccent),
              SizedBox(width: 9),
              Expanded(
                child: Text(
                  'Limited access: ${bits.join(' · ')}. Tap to grant.',
                  style: TextStyle(fontSize: 12, color: kDim),
                ),
              ),
              Icon(Icons.chevron_right, size: 16, color: kDim),
            ],
          ),
        ),
      ),
    );
  }
}
