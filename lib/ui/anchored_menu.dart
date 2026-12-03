// Dart - lib/ui/anchored_menu.dart - popup placement beside a composer control
import 'package:flutter/widgets.dart';

/// Rect for a [showMenu] popup that grows upward from [anchor], aligned to the
/// anchor's leading edge. Falls back to opening downward when there is not
/// enough room above, and null when the anchor is not laid out yet.
RelativeRect? anchoredMenuRect({
  required BuildContext context,
  required BuildContext anchor,
  required double menuHeight,
  double gap = 4,
}) {
  final overlay = Navigator.of(context).overlay?.context.findRenderObject();
  final box = anchor.findRenderObject();
  if (overlay is! RenderBox || box is! RenderBox || !box.attached) return null;
  final topLeft = box.localToGlobal(Offset.zero, ancestor: overlay);
  final above = topLeft.dy - menuHeight;
  final top = above >= 8 ? above : topLeft.dy + box.size.height + gap;
  return RelativeRect.fromLTRB(
    topLeft.dx,
    top,
    overlay.size.width - topLeft.dx,
    0,
  );
}
