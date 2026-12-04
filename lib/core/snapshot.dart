// Dart - lib/core/snapshot.dart - numbered screen refs: parse, format, resolve
//
// The read-act protocol for screen work. The Kotlin bridge walks the
// accessibility tree once and returns raw element records (captureUi); this
// file normalises them into numbered elements (n3 Button "Search"), formats
// the compact text the model reads, resolves refs against a fresh capture
// before every action, and keeps the process-wide snapshot cache (one live
// snapshot, 60 s TTL, replaced by the next one).
import 'dart:convert';

// Raw flag bits, mirrored from A11yService.captureUi.
const int kFlagClickable = 1;
const int kFlagLongClickable = 2;
const int kFlagEditable = 4;
const int kFlagCheckable = 8;
const int kFlagChecked = 16;
const int kFlagScrollable = 32;
const int kFlagSelected = 64;
const int kFlagEnabled = 128;
const int kFlagPassword = 256;
const int kFlagFocused = 512;
const int kFlagExpanded = 1024;

const int kInteractiveMask = kFlagClickable |
    kFlagLongClickable |
    kFlagEditable |
    kFlagCheckable |
    kFlagScrollable;

// ---- raw record -------------------------------------------------------------

class RawNode {
  const RawNode({
    required this.index,
    required this.path,
    required this.cls,
    required this.text,
    required this.desc,
    required this.hint,
    required this.resId,
    required this.bounds,
    required this.flags,
    required this.ancestor,
  });

  /// Position in the bridge's node list; what uiAct addresses.
  final int index;
  final List<int> path;
  final String cls;
  final String text;
  final String desc;
  final String hint;
  final String resId;
  final List<int> bounds;
  final int flags;

  /// Nearest labelled ancestor, from the bridge walk.
  final String ancestor;
}

// ---- normalised element -----------------------------------------------------

class ScreenElement {
  const ScreenElement({
    required this.ref,
    required this.role,
    required this.label,
    required this.context,
    required this.resId,
    required this.index,
    required this.path,
    required this.bounds,
    required this.flags,
    required this.ancestor,
  });

  final int ref;

  /// Normalised role: Button/Edit/Switch/Checkbox/Tab/Slider/List/Item/…
  final String role;

  /// Text + description + hint merged when they differ.
  final String label;

  /// Distinguishing ancestor label for repeated labels, or #2, #3, …
  final String context;
  final String resId;

  /// Index in the bridge capture (what uiAct wants).
  final int index;
  final List<int> path;
  final List<int> bounds;
  final int flags;
  final String ancestor;

  bool get interactive => flags & kInteractiveMask != 0;
  bool get enabled => flags & kFlagEnabled != 0;
  bool get editable => flags & kFlagEditable != 0;
  bool get visible => bounds.length >= 4 && bounds[2] > bounds[0] && bounds[3] > bounds[1];

  ScreenElement withContext(String value) => ScreenElement(
        ref: ref,
        role: role,
        label: label,
        context: value,
        resId: resId,
        index: index,
        path: path,
        bounds: bounds,
        flags: flags,
        ancestor: ancestor,
      );
}

// ---- snapshot ----------------------------------------------------------------

class ScreenSnapshot {
  const ScreenSnapshot({
    required this.id,
    required this.pkg,
    required this.window,
    required this.width,
    required this.height,
    required this.imeOpen,
    required this.overlays,
    required this.elements,
    required this.createdAt,
  });

  final String id;
  final String pkg;
  final String window;
  final int width;
  final int height;
  final bool imeOpen;
  final List<String> overlays;
  final List<ScreenElement> elements;
  final DateTime createdAt;

  ScreenElement? byRef(String ref) {
    final n = int.tryParse(ref.startsWith('n') ? ref.substring(1) : ref);
    if (n == null) return null;
    for (final e in elements) {
      if (e.ref == n) return e;
    }
    return null;
  }

  bool get expired => DateTime.now().difference(createdAt) > const Duration(seconds: 60);
}

// ---- snapshot cache ----------------------------------------------------------

/// One live snapshot per process: a newer capture replaces it, 60 s expires it.
class SnapshotCache {
  SnapshotCache._();
  static int _counter = 100;
  static ScreenSnapshot? _last;

  static String nextId() => 'n${_counter = _counter + 1}';

  static ScreenSnapshot put(ScreenSnapshot snapshot) {
    _last = snapshot;
    return snapshot;
  }

  static ScreenSnapshot? last() => (_last?.expired ?? true) ? null : _last;

  /// The cached snapshot when [id] matches (n42 or 42 both accepted).
  static ScreenSnapshot? take(String? id) {
    final cached = last();
    if (cached == null) return null;
    if (id == null) return cached;
    return sameId(cached, id) ? cached : null;
  }

  static bool sameId(ScreenSnapshot snapshot, String id) {
    final wanted = id.trim().toLowerCase();
    return wanted == snapshot.id.toLowerCase() ||
        wanted == snapshot.id.substring(1);
  }

  /// Test hook: drop the cached snapshot.
  static void resetForTest() => _last = null;
}

// ---- parsing ------------------------------------------------------------------

/// Parses the bridge capture into the element list the model sees.
ScreenSnapshot snapshotFromCapture(
  Map<String, dynamic> raw, {
  required String displayId,
  DateTime? createdAt,
}) {
  final rawNodes = <RawNode>[];
  final nodes = (raw['nodes'] as List? ?? const []);
  for (var i = 0; i < nodes.length; i++) {
    final m = Map<String, dynamic>.from(nodes[i] as Map);
    final pathText = (m['p'] ?? '') as String;
    rawNodes.add(RawNode(
      index: i,
      path: [
        for (final part in pathText.split('/'))
          if (part.isNotEmpty) int.tryParse(part) ?? -1,
      ],
      cls: (m['c'] ?? '') as String,
      text: (m['t'] ?? '') as String,
      desc: (m['d'] ?? '') as String,
      hint: (m['h'] ?? '') as String,
      resId: (m['r'] ?? '') as String,
      bounds: [
        for (final b in (m['b'] as List? ?? const [])) (b as num).toInt(),
      ],
      flags: (m['f'] ?? 0) as int,
      ancestor: (m['x'] ?? '') as String,
    ));
  }
  return ScreenSnapshot(
    id: displayId,
    pkg: (raw['package'] ?? '') as String,
    window: (raw['window'] ?? 'Window') as String,
    width: (raw['width'] ?? 0) as int,
    height: (raw['height'] ?? 0) as int,
    imeOpen: raw['ime'] == true,
    overlays: [
      for (final w in (raw['overlays'] as List? ?? const [])) w as String,
    ],
    elements: _normalize(rawNodes),
    createdAt: createdAt ?? DateTime.now(),
  );
}

String mergeLabel(String text, String desc, String hint) {
  final parts = <String>[];
  for (final raw in [text, desc, hint]) {
    final s = raw.trim().replaceAll(RegExp(r'\s+'), ' ');
    if (s.isEmpty) continue;
    if (!parts.any((p) => p.toLowerCase() == s.toLowerCase())) parts.add(s);
  }
  var merged = parts.join(' · ');
  if (merged.length > 80) merged = '${merged.substring(0, 79)}…';
  return merged;
}

const _containerClasses = {
  'View',
  'ViewGroup',
  'FrameLayout',
  'LinearLayout',
  'RelativeLayout',
  'ConstraintLayout',
  'ComposeView',
  'AndroidComposeView',
  'FlutterView',
  'ReactViewGroup',
};

/// Normalises a widget class (+ flags) into the short role vocabulary.
String roleOf(String cls, int flags) {
  final c = cls.substring(cls.lastIndexOf('.') + 1);
  if (flags & kFlagEditable != 0 ||
      c == 'EditText' ||
      c == 'TextInputEditText' ||
      c == 'AutoCompleteTextView') {
    return 'Edit';
  }
  switch (c) {
    case 'Button':
    case 'ImageButton':
    case 'MaterialButton':
    case 'Chip':
      return 'Button';
    case 'CheckBox':
      return 'Checkbox';
    case 'CheckedTextView':
      return 'Checkbox';
    case 'Switch':
    case 'SwitchCompat':
      return 'Switch';
    case 'RadioButton':
      return 'Radio';
    case 'SeekBar':
    case 'Slider':
      return 'Slider';
    case 'TabView':
    case 'TabWidget':
      return 'Tab';
    case 'RecyclerView':
    case 'ListView':
    case 'GridView':
    case 'ScrollView':
    case 'NestedScrollView':
    case 'ViewPager':
    case 'ViewPager2':
      return 'List';
    case 'ImageView':
      return 'Image';
    case 'WebView':
      return 'WebView';
    case 'TextView':
      return 'Text';
  }
  // Generic containers: a clickable one is a button-shaped target; anything
  // scrollable reads as a list.
  if ((flags & kFlagClickable != 0) && _containerClasses.contains(c)) {
    return 'Button';
  }
  if (flags & kFlagScrollable != 0) return 'List';
  if (flags & kFlagCheckable != 0) return 'Checkbox';
  return c.isEmpty ? 'View' : c;
}

List<ScreenElement> _normalize(List<RawNode> nodes) {
  final out = <ScreenElement>[];
  for (var i = 0; i < nodes.length; i++) {
    final n = nodes[i];
    final role = roleOf(n.cls, n.flags);
    var label = mergeLabel(n.text, n.desc, n.hint);
    // An interactive container with no own label borrows its children's text
    // (list rows, compose rows): the walk is depth-first, so descendants
    // follow contiguously.
    if (label.isEmpty && n.flags & kInteractiveMask != 0) {
      label = _descendantLabel(nodes, i, n);
    }
    final interactive = n.flags & kInteractiveMask != 0;
    if (label.isEmpty && !interactive) continue; // decorative
    if (n.bounds.length < 4 ||
        n.bounds[2] <= n.bounds[0] ||
        n.bounds[3] <= n.bounds[1]) {
      continue; // not visible
    }
    out.add(ScreenElement(
      ref: out.length,
      role: role,
      label: label,
      context: '',
      resId: n.resId,
      index: n.index,
      path: n.path,
      bounds: n.bounds,
      flags: n.flags,
      ancestor: n.ancestor,
    ));
  }
  _addDistinguishingContext(out);
  return out;
}

String _descendantLabel(List<RawNode> nodes, int start, RawNode parent) {
  final picked = <String>[];
  var total = 0;
  for (var j = start + 1; j < nodes.length && picked.length < 2; j++) {
    final n = nodes[j];
    if (n.path.length <= parent.path.length) break; // walked past the subtree
    var inside = true;
    for (var d = 0; d < parent.path.length; d++) {
      if (d >= n.path.length || n.path[d] != parent.path[d]) {
        inside = false;
        break;
      }
    }
    if (!inside) break;
    final l = mergeLabel(n.text, n.desc, n.hint);
    if (l.isEmpty || picked.any((p) => p.toLowerCase() == l.toLowerCase())) {
      continue;
    }
    if (total + l.length > 60) break;
    picked.add(l);
    total += l.length;
  }
  return picked.join(' · ');
}

void _addDistinguishingContext(List<ScreenElement> elements) {
  final groups = <String, List<ScreenElement>>{};
  for (final e in elements) {
    groups.putIfAbsent('${e.role}|${e.label}', () => []).add(e);
  }
  for (final group in groups.values) {
    if (group.length < 2) continue;
    for (var i = 0; i < group.length; i++) {
      final anc = group[i].ancestor;
      final unique =
          anc.isNotEmpty && group.where((m) => m.ancestor == anc).length == 1;
      final element = group[i];
      final replacement = unique ? anc : '#${i + 1}';
      if (element.context != replacement) {
        final at = elements.indexOf(element);
        elements[at] = element.withContext(replacement);
      }
    }
  }
}

// ---- formatting ---------------------------------------------------------------

String _flagText(int flags) {
  final out = <String>[];
  if (flags & kFlagChecked != 0) out.add('checked');
  if (flags & kFlagSelected != 0) out.add('selected');
  if (flags & kFlagExpanded != 0) out.add('expanded');
  if (flags & kFlagScrollable != 0) out.add('scrollable');
  if (flags & kFlagPassword != 0) out.add('password');
  if (flags & kFlagFocused != 0) out.add('focused');
  if (flags & kFlagEnabled == 0) {
    out.add('disabled');
  } else if (out.isEmpty) {
    out.add('enabled');
  }
  return out.join(',');
}

String _labelColumn(ScreenElement e) {
  var label = '"${e.label}"';
  if (e.context.isNotEmpty) {
    label = e.context.startsWith('#')
        ? '$label ${e.context}'
        : '$label (in "${e.context}")';
  }
  if (label.length > 38) return '${label.substring(0, 35)}…';
  return label.padRight(38);
}

String elementLine(ScreenElement e, {bool withBounds = false}) {
  final id = e.resId.isEmpty
      ? ''.padRight(15)
      : '${'id=${e.resId.split('/').last}'.padRight(14)} ';
  final bounds = withBounds
      ? ' [${e.bounds[0]},${e.bounds[1]}][${e.bounds[2]},${e.bounds[3]}]'
      : '';
  return "${'n${e.ref}'.padRight(4)}"
      " ${e.role.padRight(9)}"
      " ${_labelColumn(e)}"
      " $id"
      "${_flagText(e.flags)}"
      "$bounds";
}

int _utf8Length(String s) => utf8.encode(s).length;

/// Renders the compact snapshot text. Stops before the byte budget without
/// ever cutting mid-line; the header then says truncated=true and the hint
/// names the ref to continue from.
String formatSnapshot(
  ScreenSnapshot snapshot, {
  bool bounds = false,
  String? after,
  int byteBudget = 8192,
}) {
  final start = (after != null ? int.tryParse(after.replaceFirst('n', '')) : null) ?? -1;
  final rest = snapshot.elements.where((e) => e.ref > start).toList();

  ScreenElement? focused;
  for (final e in snapshot.elements) {
    if (e.flags & kFlagFocused != 0) {
      focused = e;
      break;
    }
  }

  final header =
      'screen ${snapshot.id} ${snapshot.pkg} ${snapshot.width}x${snapshot.height} '
      'window=${snapshot.window} focus=${focused == null ? 'none' : 'n${focused.ref}'} '
      'ime=${snapshot.imeOpen ? 'open' : 'closed'} truncated=';
  final overlays = snapshot.overlays.isEmpty
      ? ''
      : 'overlays: ${snapshot.overlays.join(', ')}\n';

  // The header, overlay line and the possible truncation hint all count
  // against the budget so the final text never exceeds it.
  var used = _utf8Length('${header}false\n$overlays');
  const hintBytes = 64;

  final body = StringBuffer();
  var truncated = false;
  var lastEmitted = start;
  for (final e in rest) {
    final line = '${elementLine(e, withBounds: bounds)}\n';
    final cost = _utf8Length(line);
    if (used + cost + hintBytes > byteBudget) {
      truncated = true;
      break;
    }
    body.write(line);
    used += cost;
    lastEmitted = e.ref;
  }

  var hint = '';
  if (truncated) {
    hint = '[truncated after n$lastEmitted — call ui_snapshot with '
        'after="n$lastEmitted" for the rest]\n';
  }
  return '$header${truncated ? 'true' : 'false'}\n$overlays$body$hint';
}

// ---- ref resolution ------------------------------------------------------------

class ResolveFailure {
  const ResolveFailure(this.kind, this.message, {this.candidates = const []});

  /// STALE_TARGET, AMBIGUOUS_TARGET or TARGET_DISABLED.
  final String kind;
  final String message;

  /// Formatted candidate lines from the fresh capture.
  final List<String> candidates;
}

class ResolvedTarget {
  const ResolvedTarget(this.element, this.fresh);
  final ScreenElement element;
  final ScreenSnapshot fresh;
}

/// Resolves a snapshot ref against a fresh capture. Order:
/// 1. unique match on resource id + role + label;
/// 2. label (+ ancestor context refinement, relaxed role);
/// 3. same child path, only if the ancestor fingerprints still match and the
///    label is unchanged;
/// then the target must be visible and enabled for the action. Duplicates are
/// ambiguous and renames are stale — the path never rescues a changed label.
Object resolveRef(
  ScreenSnapshot snapshot,
  ScreenSnapshot fresh,
  String refStr, {
  bool requireEditable = false,
}) {
  final el = snapshot.byRef(refStr);
  if (el == null) {
    return ResolveFailure(
      'STALE_TARGET',
      'there is no $refStr in snapshot ${snapshot.id}',
    );
  }

  List<ScreenElement> sameLabel({bool role = true, bool id = true}) => [
        for (final e in fresh.elements)
          if (e.visible &&
              e.label == el.label &&
              (!role || e.role == el.role) &&
              (!id || (el.resId.isNotEmpty && e.resId == el.resId)))
            e,
      ];

  List<ScreenElement> refineByContext(List<ScreenElement> candidates) {
    if (candidates.length < 2) return candidates;
    final context = el.context;
    if (context.startsWith('#')) {
      final ordinal = int.tryParse(context.substring(1));
      if (ordinal != null && ordinal >= 1 && ordinal <= candidates.length) {
        return [candidates[ordinal - 1]];
      }
      return candidates;
    }
    if (context.isEmpty) return candidates;
    final withContext = [
      for (final e in candidates)
        if (e.context == context || e.ancestor == context) e,
    ];
    return withContext.isEmpty ? candidates : withContext;
  }

  Object gate(ScreenElement match) {
    if (!match.enabled) {
      return ResolveFailure(
        'TARGET_DISABLED',
        '"${el.label}" ($refStr) is disabled',
        candidates: _candidateLines(fresh, el),
      );
    }
    if (requireEditable && !match.editable) {
      return ResolveFailure(
        'TARGET_NOT_EDITABLE',
        '"${el.label}" ($refStr) is a ${match.role}, not a text field',
        candidates: _candidateLines(fresh, el),
      );
    }
    return ResolvedTarget(match, fresh);
  }

  Object ambiguous(List<ScreenElement> matches) => ResolveFailure(
        'AMBIGUOUS_TARGET',
        '"${el.label}" now appears ${matches.length} times on screen',
        candidates: [
          for (final m in matches) elementLine(m),
        ],
      );

  for (final attempt in [
    sameLabel(role: true, id: true),
    sameLabel(role: true, id: false),
    sameLabel(role: false, id: false),
  ]) {
    final refined = refineByContext(attempt);
    if (refined.length == 1) return gate(refined.single);
    if (refined.length > 1) return ambiguous(refined);
  }

  // Child path, ancestors intact and label unchanged.
  final byPath = [
    for (final e in fresh.elements)
      if (_samePath(e.path, el.path)) e,
  ];
  if (byPath.length == 1 &&
      byPath.single.label == el.label &&
      byPath.single.ancestor == el.ancestor) {
    return gate(byPath.single);
  }

  return ResolveFailure(
    'STALE_TARGET',
    '"${el.label}" ($refStr) is gone from the live screen',
    candidates: _candidateLines(fresh, el),
  );
}

bool _samePath(List<int> a, List<int> b) {
  if (a.length != b.length) return false;
  for (var i = 0; i < a.length; i++) {
    if (a[i] != b[i]) return false;
  }
  return true;
}

List<String> _candidateLines(ScreenSnapshot fresh, ScreenElement el) {
  final needle = el.label.toLowerCase();
  final similar = <ScreenElement>[];
  for (final e in fresh.elements) {
    if (e.label.toLowerCase().contains(needle) ||
        (needle.isNotEmpty && e.role == el.role && e.label.isEmpty)) {
      similar.add(e);
    }
    if (similar.length >= 15) break;
  }
  if (similar.isEmpty) return const [];
  return [for (final e in similar) elementLine(e)];
}
