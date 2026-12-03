// Dart - lib/ui/widgets.dart - shared visual pieces
import 'dart:convert';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_markdown/flutter_markdown.dart';

import '../core/models.dart';
import 'theme.dart';

class MarkdownView extends StatelessWidget {
  const MarkdownView(this.text, {super.key, this.color = kText});

  final String text;
  final Color color;

  @override
  Widget build(BuildContext context) {
    return MarkdownBody(
      data: text,
      selectable: true,
      styleSheet: MarkdownStyleSheet.fromTheme(Theme.of(context)).copyWith(
        p: TextStyle(color: color, fontSize: 15.5, height: 1.45),
        strong: TextStyle(color: color, fontWeight: FontWeight.w700),
        em: TextStyle(color: color, fontStyle: FontStyle.italic),
        h1: TextStyle(
            color: color,
            fontSize: 20,
            fontWeight: FontWeight.w700,
            height: 1.3),
        h2: TextStyle(
            color: color,
            fontSize: 17.5,
            fontWeight: FontWeight.w700,
            height: 1.3),
        h3: TextStyle(
            color: color,
            fontSize: 16,
            fontWeight: FontWeight.w600,
            height: 1.3),
        listBullet: TextStyle(color: color, fontSize: 15.5, height: 1.45),
        listIndent: 18,
        blockSpacing: 8,
        code: TextStyle(
          fontFamily: 'monospace',
          fontSize: 13,
          color: kAccent,
          backgroundColor: kPanelHi,
        ),
        codeblockPadding: EdgeInsets.all(12),
        codeblockDecoration: BoxDecoration(
          color: kPanelHi,
          borderRadius: BorderRadius.circular(10),
          border: Border.all(color: kLine),
        ),
        blockquoteDecoration: BoxDecoration(
          border: Border(left: BorderSide(color: kAccent, width: 2)),
        ),
        blockquotePadding: EdgeInsets.only(left: 10),
        a: TextStyle(color: kAccent, decoration: TextDecoration.underline),
        horizontalRuleDecoration: BoxDecoration(
          border: Border(top: BorderSide(color: kLine)),
        ),
      ),
    );
  }
}

class ToolRow extends StatefulWidget {
  const ToolRow({super.key, required this.message});

  final ChatMessage message;

  @override
  State<ToolRow> createState() => _ToolRowState();
}

class _ToolRowState extends State<ToolRow> {
  bool _open = false;

  @override
  Widget build(BuildContext context) {
    final message = widget.message;
    final running = message.text == 'running…';
    final accent = message.isError ? kDanger : kDim;
    final summary = running
        ? 'running'
        : (message.text.split('\n').first.length > 64
            ? '${message.text.split('\n').first.substring(0, 64)}...'
            : message.text.split('\n').first);

    return Padding(
      padding: EdgeInsets.only(bottom: 6),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          InkWell(
            borderRadius: BorderRadius.circular(10),
            onTap: () => setState(() => _open = !_open),
            child: Container(
              padding: EdgeInsets.symmetric(horizontal: 10, vertical: 8),
              decoration: BoxDecoration(
                color: kPanel,
                borderRadius: BorderRadius.circular(10),
                border: Border.all(
                  color:
                      message.isError ? kDanger.withValues(alpha: 0.45) : kLine,
                ),
              ),
              child: Row(
                children: [
                  if (running)
                    SizedBox(
                      width: 11,
                      height: 11,
                      child: CircularProgressIndicator(
                          strokeWidth: 1.3, color: kAccent),
                    )
                  else
                    Icon(
                      message.isError ? Icons.error_outline : Icons.terminal,
                      size: 14,
                      color: accent,
                    ),
                  SizedBox(width: 9),
                  Text(
                    message.toolName ?? 'tool',
                    style: kMono.copyWith(
                        color: kText,
                        fontSize: 12.5,
                        fontWeight: FontWeight.w600),
                  ),
                  SizedBox(width: 8),
                  Expanded(
                    child: Text(
                      summary,
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                      style: kMono.copyWith(fontSize: 11, color: accent),
                    ),
                  ),
                  Icon(
                    _open ? Icons.keyboard_arrow_up : Icons.keyboard_arrow_down,
                    size: 16,
                    color: kDim,
                  ),
                ],
              ),
            ),
          ),
          if (_open)
            Container(
              margin: EdgeInsets.only(top: 4),
              padding: EdgeInsets.all(10),
              width: double.infinity,
              decoration: BoxDecoration(
                color: kInk,
                borderRadius: BorderRadius.circular(10),
                border: Border.all(color: kLine),
              ),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  if ((message.toolArgs ?? '').isNotEmpty &&
                      message.toolArgs != '{}')
                    Text(
                      'args  ${message.toolArgs}',
                      style: kMono.copyWith(color: kDim, fontSize: 11),
                    ),
                  if ((message.toolArgs ?? '').isNotEmpty &&
                      message.toolArgs != '{}')
                    SizedBox(height: 8),
                  if (!running)
                    Text(
                      message.text,
                      style: kMono.copyWith(
                        color: message.isError ? kDanger : kText,
                        fontSize: 11.5,
                      ),
                    ),
                ],
              ),
            ),
        ],
      ),
    );
  }
}

class AttachmentThumb extends StatefulWidget {
  const AttachmentThumb({super.key, required this.attachment, this.size = 84});

  final Attachment attachment;
  final double size;

  @override
  State<AttachmentThumb> createState() => _AttachmentThumbState();
}

class _AttachmentThumbState extends State<AttachmentThumb> {
  Uint8List? _bytes;
  String? _decodedFrom;

  Uint8List? _decode() {
    if (_decodedFrom == widget.attachment.base64) return _bytes;
    _decodedFrom = widget.attachment.base64;
    try {
      final bytes = base64Decode(widget.attachment.base64);
      _bytes = bytes.isEmpty ? null : bytes;
    } catch (_) {
      _bytes = null;
    }
    return _bytes;
  }

  void _open(Uint8List bytes) {
    showDialog<void>(
      context: context,
      barrierColor: Colors.black.withValues(alpha: 0.92),
      builder: (dialogContext) => GestureDetector(
        onTap: () => Navigator.of(dialogContext).pop(),
        child: InteractiveViewer(
          child: Center(child: Image.memory(bytes, fit: BoxFit.contain)),
        ),
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    final size = widget.size;
    final bytes = _decode();
    if (bytes == null) {
      return Container(
        width: size,
        height: size,
        decoration: BoxDecoration(
          color: kPanelHi,
          borderRadius: BorderRadius.circular(10),
          border: Border.all(color: kLine),
        ),
        child: Icon(Icons.broken_image_outlined, color: kDim, size: 18),
      );
    }
    return GestureDetector(
      onTap: () => _open(bytes),
      child: ClipRRect(
        borderRadius: BorderRadius.circular(10),
        child: Image.memory(
          bytes,
          width: size,
          height: size,
          fit: BoxFit.cover,
          gaplessPlayback: true,
          errorBuilder: (_, __, ___) => Container(
            width: size,
            height: size,
            color: kPanelHi,
            child: Icon(Icons.broken_image_outlined, color: kDim, size: 18),
          ),
        ),
      ),
    );
  }
}

class MessageView extends StatelessWidget {
  const MessageView({
    super.key,
    required this.message,
    this.showUsage = false,
    this.onEdit,
  });

  final ChatMessage message;
  final bool showUsage;

  /// Pencil action for a user message: the host fills the composer.
  final ValueChanged<ChatMessage>? onEdit;

  @override
  Widget build(BuildContext context) {
    switch (message.role) {
      case Role.tool:
        return ToolRow(message: message);
      case Role.user:
        return _user(context);
      case Role.assistant:
        return _assistant(context);
      case Role.system:
        return SizedBox.shrink();
    }
  }

  void _copy(BuildContext context, String text) {
    Clipboard.setData(ClipboardData(text: text));
    ScaffoldMessenger.maybeOf(context)?.showSnackBar(
      SnackBar(content: Text('Copied'), duration: Duration(milliseconds: 900)),
    );
  }

  Widget _user(BuildContext context) {
    final hasText = message.text.trim().isNotEmpty;
    return Padding(
      padding: EdgeInsets.only(bottom: 12, left: 36),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.end,
        mainAxisSize: MainAxisSize.min,
        children: [
          Align(
            alignment: AlignmentDirectional.centerEnd,
            child: Container(
              padding: EdgeInsets.symmetric(horizontal: 13, vertical: 10),
              decoration: BoxDecoration(
                color: kAccentSoft,
                borderRadius: BorderRadius.circular(16),
                border: Border.all(color: kAccent.withValues(alpha: 0.35)),
              ),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.end,
                mainAxisSize: MainAxisSize.min,
                children: [
                  if (message.images.isNotEmpty)
                    Padding(
                      padding: EdgeInsets.only(bottom: hasText ? 8 : 0),
                      child: Wrap(
                        spacing: 6,
                        runSpacing: 6,
                        children: [
                          for (final image in message.images)
                            AttachmentThumb(attachment: image),
                        ],
                      ),
                    ),
                  if (hasText)
                    SelectableText(
                      message.text,
                      style:
                          TextStyle(color: kText, fontSize: 15.5, height: 1.4),
                    ),
                ],
              ),
            ),
          ),
          // Action row at the end of the message: just under the bubble,
          // aligned to its trailing edge, pencil then copy. Omitted entirely
          // when there is nothing to show (image-only, nothing edited or
          // copyable).
          if (hasText || message.edited)
            Padding(
              padding: const EdgeInsetsDirectional.only(top: 2, end: 4),
              child: Row(
                mainAxisSize: MainAxisSize.min,
                children: [
                  if (message.edited)
                    Padding(
                      padding: const EdgeInsetsDirectional.only(end: 6),
                      child: Text(
                        'edited',
                        style: kMono.copyWith(fontSize: 9.5, color: kDim),
                      ),
                    ),
                  if (hasText && onEdit != null)
                    _iconButton(
                      icon: Icons.edit_outlined,
                      tooltip: 'Edit and resend',
                      onTap: () => onEdit!.call(message),
                    ),
                  if (hasText)
                    _iconButton(
                      icon: Icons.copy_rounded,
                      tooltip: 'Copy',
                      onTap: () => _copy(context, message.text),
                    ),
                ],
              ),
            ),
        ],
      ),
    );
  }

  Widget _iconButton({
    required IconData icon,
    required String tooltip,
    required VoidCallback onTap,
  }) {
    return Tooltip(
      message: tooltip,
      child: InkWell(
        borderRadius: BorderRadius.circular(6),
        onTap: onTap,
        child: Padding(
          padding: const EdgeInsets.all(4),
          child: Icon(icon, size: 14, color: kDim),
        ),
      ),
    );
  }

  Widget _assistant(BuildContext context) {
    final text = message.text;
    final streaming = message.streaming;
    final reasoning = message.reasoning.trim();
    final body = text;
    final showThinking = reasoning.isNotEmpty || (streaming && body.isEmpty);
    final showActions = body.isNotEmpty && !streaming;
    return Padding(
      padding: EdgeInsets.only(bottom: 14, right: 8),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          if (showThinking)
            Row(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Expanded(
                  child: _ThinkingBlock(
                    reasoning: reasoning,
                    fallback: body,
                    streaming: streaming,
                    isError: message.isError,
                  ),
                ),
              ],
            ),
          if (body.isNotEmpty)
            Padding(
              padding: EdgeInsets.only(top: showThinking ? 2 : 0),
              child: DefaultTextStyle(
                style: TextStyle(color: message.isError ? kDanger : kText),
                child: MarkdownView(body),
              ),
            ),
          if (streaming)
            Padding(
              padding: EdgeInsets.only(top: 4),
              child: _BlinkingCursor(),
            ),
          if (message.images.isNotEmpty)
            Padding(
              padding: EdgeInsets.only(top: 8),
              child: Wrap(
                spacing: 6,
                runSpacing: 6,
                children: [
                  for (final image in message.images)
                    AttachmentThumb(attachment: image, size: 120),
                ],
              ),
            ),
          if (showUsage && message.usage != null && message.usage!.total > 0)
            Padding(
              padding: EdgeInsets.only(top: 6),
              child: Text(
                '${message.usage!.prompt} in · ${message.usage!.completion} out tokens',
                style: kMono.copyWith(fontSize: 10, color: kDim),
              ),
            ),
          // Copy-only action row at the end of the reply. A reply is not
          // editable history, so it never gets the pencil.
          if (showActions)
            Align(
              alignment: AlignmentDirectional.centerEnd,
              child: Row(
                mainAxisSize: MainAxisSize.min,
                children: [
                  _iconButton(
                    icon: Icons.copy_rounded,
                    tooltip: 'Copy',
                    onTap: () => _copy(context, message.text),
                  ),
                ],
              ),
            ),
        ],
      ),
    );
  }
}

class _ThinkingBlock extends StatefulWidget {
  const _ThinkingBlock({
    required this.reasoning,
    required this.fallback,
    required this.streaming,
    required this.isError,
  });

  /// The model's reasoning channel, when the provider exposes one.
  final String reasoning;

  /// Old-style thinking: assistant text when no reasoning channel exists.
  final String fallback;
  final bool streaming;
  final bool isError;

  @override
  State<_ThinkingBlock> createState() => _ThinkingBlockState();
}

class _ThinkingBlockState extends State<_ThinkingBlock> {
  bool _open = false;

  @override
  Widget build(BuildContext context) {
    final text = widget.reasoning.isNotEmpty ? widget.reasoning : widget.fallback;
    final label = widget.streaming ? 'thinking…' : 'thinking';
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        InkWell(
          borderRadius: BorderRadius.circular(6),
          onTap: () => setState(() => _open = !_open),
          child: Padding(
            padding: EdgeInsets.symmetric(vertical: 4),
            child: Row(
              mainAxisSize: MainAxisSize.min,
              children: [
                Icon(_open ? Icons.expand_more : Icons.chevron_right,
                    size: 15, color: kDim),
                SizedBox(width: 4),
                Text(
                  label,
                  style: kMono.copyWith(fontSize: 10.5, color: kDim),
                ),
              ],
            ),
          ),
        ),
        if (_open && text.isNotEmpty)
          Padding(
            padding: EdgeInsetsDirectional.only(start: 19, bottom: 4),
            child: DefaultTextStyle(
              style: TextStyle(
                  color: widget.isError ? kDanger : kDim, fontSize: 13),
              child: MarkdownView(text, color: kDim),
            ),
          ),
      ],
    );
  }
}

class _BlinkingCursor extends StatefulWidget {
  const _BlinkingCursor();

  @override
  State<_BlinkingCursor> createState() => _BlinkingCursorState();
}

class _BlinkingCursorState extends State<_BlinkingCursor>
    with SingleTickerProviderStateMixin {
  late final AnimationController _controller = AnimationController(
    vsync: this,
    duration: Duration(milliseconds: 700),
  )..repeat(reverse: true);

  @override
  void dispose() {
    _controller.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    return FadeTransition(
      opacity: _controller,
      child: Container(width: 8, height: 15, color: kAccent),
    );
  }
}

class EmptyHero extends StatelessWidget {
  const EmptyHero({super.key, required this.onSuggestion});

  final ValueChanged<String> onSuggestion;

  static const suggestions = <String>[
    'What is in my Downloads folder?',
    'Find my latest screenshot and tell me what it shows',
    'Clean up duplicates in DCIM',
    'Open WhatsApp and message the first chat',
  ];

  @override
  Widget build(BuildContext context) {
    return Center(
      child: SingleChildScrollView(
        padding: EdgeInsets.symmetric(horizontal: 24, vertical: 32),
        child: Column(
          mainAxisAlignment: MainAxisAlignment.center,
          children: [
            Container(
              width: 56,
              height: 56,
              decoration: BoxDecoration(
                border: Border.all(color: kLine),
                borderRadius: BorderRadius.circular(16),
                color: kPanel,
              ),
              child: Icon(Icons.auto_awesome, color: kAccent, size: 26),
            ),
            SizedBox(height: 18),
            Text(
              'What should I do on your phone?',
              textAlign: TextAlign.center,
              style: TextStyle(
                  fontSize: 19, fontWeight: FontWeight.w600, color: kText),
            ),
            SizedBox(height: 8),
            Text(
              'Files, photos, apps, the screen itself.\nI can look, and I can act.',
              textAlign: TextAlign.center,
              style: TextStyle(fontSize: 13.5, color: kDim, height: 1.5),
            ),
            SizedBox(height: 26),
            Wrap(
              spacing: 8,
              runSpacing: 8,
              alignment: WrapAlignment.center,
              children: [
                for (final suggestion in suggestions)
                  InkWell(
                    borderRadius: BorderRadius.circular(20),
                    onTap: () => onSuggestion(suggestion),
                    child: Container(
                      padding:
                          EdgeInsets.symmetric(horizontal: 13, vertical: 9),
                      decoration: BoxDecoration(
                        color: kPanel,
                        borderRadius: BorderRadius.circular(20),
                        border: Border.all(color: kLine),
                      ),
                      child: Text(
                        suggestion,
                        style: TextStyle(fontSize: 12.5, color: kText),
                      ),
                    ),
                  ),
              ],
            ),
          ],
        ),
      ),
    );
  }
}

class SectionCard extends StatelessWidget {
  const SectionCard(
      {super.key, required this.title, required this.children, this.trailing});

  final String title;
  final List<Widget> children;
  final Widget? trailing;

  @override
  Widget build(BuildContext context) {
    return Container(
      width: double.infinity,
      margin: EdgeInsets.only(bottom: 14),
      padding: EdgeInsets.all(14),
      decoration: BoxDecoration(
        color: kPanel,
        borderRadius: BorderRadius.circular(16),
        border: Border.all(color: kLine),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Row(
            children: [
              Expanded(
                child: Text(
                  title.toUpperCase(),
                  style: kMono.copyWith(
                      fontSize: 10.5, color: kDim, letterSpacing: 1.1),
                ),
              ),
              if (trailing != null) trailing!,
            ],
          ),
          SizedBox(height: 12),
          ...children,
        ],
      ),
    );
  }
}

class PermRow extends StatelessWidget {
  const PermRow({
    super.key,
    required this.label,
    required this.ok,
    required this.actionLabel,
    required this.onAction,
    this.detail,
  });

  final String label;
  final bool ok;
  final String actionLabel;
  final VoidCallback onAction;
  final String? detail;

  @override
  Widget build(BuildContext context) {
    return Semantics(
      container: true,
      label: '$label: ${ok ? 'granted' : 'not granted'}',
      child: Padding(
        padding: EdgeInsets.only(bottom: 10),
        child: Row(
          children: [
            Icon(
              ok ? Icons.check_circle : Icons.radio_button_unchecked,
              size: 16,
              color: ok ? kOk : kDim,
            ),
            SizedBox(width: 10),
            Expanded(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text(label, style: TextStyle(fontSize: 14, color: kText)),
                  if (detail != null)
                    Text(detail!, style: TextStyle(fontSize: 11.5, color: kDim)),
                ],
              ),
            ),
            TextButton(
              onPressed: onAction,
              style: TextButton.styleFrom(
                foregroundColor: ok ? kDim : kAccent,
                padding: EdgeInsets.symmetric(horizontal: 8),
                minimumSize: Size(0, 32),
              ),
              child: Text(actionLabel, style: TextStyle(fontSize: 12.5)),
            ),
          ],
        ),
      ),
    );
  }
}
