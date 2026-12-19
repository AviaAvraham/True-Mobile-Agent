// Dart - lib/ui/model_sheet.dart - model picker: recent, provider list
import 'dart:async';
import 'dart:math' as math;

import 'package:flutter/material.dart';

import '../core/models.dart';
import '../core/settings.dart';
import '../state/app_state.dart';
import 'anchored_menu.dart';
import 'theme.dart';

/// Display form of a reasoning level. The stored value stays exactly what the
/// provider reported; only the label is capitalised.
String effortLabel(String? value) {
  if (value == null || value.isEmpty) return 'Default';
  return '${value[0].toUpperCase()}${value.substring(1)}';
}

/// Bottom sheet listing the provider's models. By default applies the choice
/// to the active chat model and updates recents; pass [onSelect] to pick a
/// model for another purpose (such as the Auto-mode classifier) without
/// modifying the active chat model or [Settings.recentModels].
Future<void> showModelSheet(
  BuildContext context, {
  required AppState app,
  String title = 'Select model',
  String? selectedId,
  bool showEffort = true,
  FutureOr<void> Function(ModelInfo model)? onSelect,
}) {
  return showModalBottomSheet<void>(
    context: context,
    isScrollControlled: true,
    backgroundColor: kPanel,
    showDragHandle: true,
    builder: (_) => _ModelSheet(
      app: app,
      title: title,
      selectedId: selectedId,
      showEffort: showEffort,
      onSelect: onSelect,
    ),
  );
}

/// Reasoning levels in the order the reference sheet shows them: strongest
/// first, provider default last. Unknown labels keep the provider's order.
List<String> orderedEfforts(List<String> levels) {
  const known = ['max', 'high', 'medium', 'low', 'minimal'];
  final left = List<String>.of(levels);
  final ordered = <String>[];
  for (final level in known) {
    for (final candidate in levels) {
      if (candidate.toLowerCase() == level) ordered.add(candidate);
    }
    left.removeWhere((candidate) => candidate.toLowerCase() == level);
  }
  return [...ordered, ...left];
}

/// Anchored radio menu for one model's reasoning effort, opened just above the
/// trailing text that triggered it (or below when there is no room above).
/// [current] is the stored value or null when the provider default applies.
/// Picking "Default" reports null, which clears that model's override.
Future<void> showEffortMenu({
  required BuildContext context,
  required BuildContext anchor,
  required List<String> levels,
  required String? current,
  required ValueChanged<String?> onPick,
}) async {
  const itemHeight = 42.0;
  final position = anchoredMenuRect(
    context: context,
    anchor: anchor,
    menuHeight: (levels.length + 1) * itemHeight + 16,
  );
  if (position == null) return;
  final picked = await showMenu<String>(
    context: context,
    position: position,
    color: kPanelHi,
    elevation: 8,
    shape: RoundedRectangleBorder(
      borderRadius: BorderRadius.circular(12),
      side: const BorderSide(color: kLine),
    ),
    constraints: const BoxConstraints(minWidth: 148),
    items: [
      for (final level in orderedEfforts(levels))
        _effortItem(level, current == level),
      _effortItem('', current == null || current.isEmpty),
    ],
  );
  if (picked == null) return;
  onPick(picked.isEmpty ? null : picked);
}


PopupMenuItem<String> _effortItem(String value, bool checked) {
  return PopupMenuItem<String>(
    value: value,
    height: 42,
    child: Row(
      children: [
        Icon(
          checked ? Icons.check_circle : Icons.radio_button_unchecked,
          size: 16,
          color: checked ? kAccent : kDim,
        ),
        const SizedBox(width: 10),
        Text(
          effortLabel(value),
          style: TextStyle(
            fontSize: 13.5,
            color: checked ? kAccent : kText,
          ),
        ),
      ],
    ),
  );
}

class _ModelSheet extends StatefulWidget {
  const _ModelSheet({
    required this.app,
    required this.title,
    this.selectedId,
    required this.showEffort,
    this.onSelect,
  });

  final AppState app;
  final String title;
  final String? selectedId;
  final bool showEffort;
  final FutureOr<void> Function(ModelInfo model)? onSelect;

  @override
  State<_ModelSheet> createState() => _ModelSheetState();
}

class _ModelSheetState extends State<_ModelSheet> {
  final TextEditingController _filter = TextEditingController();
  String _query = '';
  bool _freeOnly = false;

  Settings get _settings => widget.app.settings;
  AppState get _app => widget.app;

  @override
  void initState() {
    super.initState();
    // One catalog for the whole app. Deferred: notifying during the first build
    // would mark the sheet dirty.
    if (_app.catalog.isEmpty) {
      WidgetsBinding.instance.addPostFrameCallback(
        (_) => _app.loadCatalog(force: true),
      );
    }
  }

  @override
  void dispose() {
    _filter.dispose();
    super.dispose();
  }

  /// Chat models only: the provider also lists decision and embedding models,
  /// which cannot answer a chat completion at all.
  List<ModelInfo> get _chatModels =>
      [for (final model in _app.catalog) if (model.chat) model];

  Future<void> _pick(ModelInfo model) async {
    final custom = widget.onSelect;
    if (custom != null) {
      await custom(model);
      if (mounted) Navigator.of(context).pop();
      return;
    }
    final recents = <String>[
      model.id,
      ..._settings.recentModels.where((id) => id != model.id),
    ].take(6).toList();
    await _app.updateSettings(
      _settings.copyWith(model: model.id, recentModels: recents),
    );
    if (mounted) Navigator.of(context).pop();
  }

  Future<void> _setEffort(ModelInfo model, String? level) async {
    await _app.updateSettings(_settings.withEffort(model.id, level));
    if (mounted) setState(() {});
  }

  Future<void> _openEffort(ModelInfo model, BuildContext anchor) async {
    await showEffortMenu(
      context: context,
      anchor: anchor,
      levels: model.efforts,
      current: _settings.effortFor(model.id),
      onPick: (level) => _setEffort(model, level),
    );
  }

  bool _matches(ModelInfo model) {
    if (_freeOnly && !model.free) return false;
    if (_query.isEmpty) return true;
    final q = _query.toLowerCase();
    return model.id.toLowerCase().contains(q) ||
        model.label.toLowerCase().contains(q);
  }

  @override
  Widget build(BuildContext context) {
    final provider = ProviderPreset.byId(_settings.provider);
    // The nav bar / gesture pill owns roughly 24-48dp at the bottom. The sheet
    // does not get that padding from the framework, so the search field used to
    // sit half under the system buttons.
    final systemBottom = MediaQuery.viewPaddingOf(context).bottom;
    final keyboard = MediaQuery.viewInsetsOf(context).bottom;

    return AnimatedBuilder(
      animation: _app,
      builder: (context, _) {
        final all = _chatModels;
        final visible = [for (final model in all) if (_matches(model)) model];
        final seen = <String>{};
        final unique = [
          for (final model in visible)
            if (seen.add(model.id)) model,
        ];
        final freeCount = all.where((model) => model.free).length;
        final byId = {for (final model in unique) model.id: model};
        final recent = [
          for (final id in _settings.recentModels)
            if (byId[id] != null) byId[id]!,
        ];
        final rest = [
          for (final model in unique)
            if (!recent.contains(model)) model,
        ];

        final rows = <Widget>[];
        void section(String title, List<ModelInfo> models) {
          if (models.isEmpty) return;
          rows.add(Padding(
            padding: const EdgeInsets.fromLTRB(18, 14, 18, 4),
            child: Text(
              '$title (${models.length})',
              style: kMono.copyWith(
                  fontSize: 10.5, color: kDim, letterSpacing: 0.4),
            ),
          ));
          for (final model in models) {
            rows.add(_tile(model));
          }
        }

        section('Recent', recent);
        section(provider.label, rest);

        return Padding(
          padding: EdgeInsets.only(bottom: keyboard),
          child: SizedBox(
            height: MediaQuery.of(context).size.height * 0.78,
            child: Column(
              children: [
                Padding(
                  padding: const EdgeInsets.fromLTRB(18, 0, 18, 8),
                  child: Row(
                    children: [
                      Expanded(
                        child: Column(
                          crossAxisAlignment: CrossAxisAlignment.start,
                          children: [
                            Text(
                              widget.title,
                              style: TextStyle(
                                  fontSize: 16,
                                  fontWeight: FontWeight.w600,
                                  color: kText),
                            ),
                            const SizedBox(height: 2),
                            Text(
                              '${unique.length} of ${all.length} · $freeCount free · ${provider.label}',
                              style:
                                  kMono.copyWith(fontSize: 10.5, color: kDim),
                            ),
                          ],
                        ),
                      ),
                      FilterChip(
                        label: Text(
                          _freeOnly ? 'Free ($freeCount)' : 'Free',
                          style: const TextStyle(fontSize: 11),
                        ),
                        selected: _freeOnly,
                        selectedColor: kOk.withValues(alpha: 0.2),
                        checkmarkColor: kOk,
                        side: const BorderSide(color: kLine),
                        backgroundColor: kPanelHi,
                        onSelected: (value) => setState(() => _freeOnly = value),
                      ),
                    ],
                  ),
                ),
                Expanded(
                  child: all.isEmpty
                      ? _loading(context)
                      : unique.isEmpty
                          ? Center(
                              child: Text('No models match.',
                                  style: TextStyle(color: kDim)),
                            )
                          : ListView(
                              // Rows paint their own selected background inside
                              // these bounds; nothing may bleed past the viewport.
                              clipBehavior: Clip.hardEdge,
                              padding: const EdgeInsets.only(bottom: 12),
                              children: rows,
                            ),
                ),
                Container(
                  decoration: BoxDecoration(
                    border: Border(top: BorderSide(color: kLine)),
                  ),
                  padding: EdgeInsets.fromLTRB(
                      16, 8, 16, 10 + math.max(systemBottom, 8)),
                  child: TextField(
                    controller: _filter,
                    textInputAction: TextInputAction.search,
                    onChanged: (value) =>
                        setState(() => _query = value.toLowerCase()),
                    decoration: const InputDecoration(
                      hintText: 'Search models',
                      isDense: true,
                      prefixIcon: Icon(Icons.search, size: 18),
                    ),
                  ),
                ),
              ],
            ),
          ),
        );
      },
    );
  }

  Widget _loading(BuildContext context) {
    final loading = _app.catalogLoading ||
        (_app.catalog.isEmpty && _app.catalogError.isEmpty);
    final message = _app.catalogError.isNotEmpty
        ? _app.catalogError
        : loading
            ? 'Loading models…'
            : 'No chat models available.';
    return Center(
      child: Padding(
        padding: const EdgeInsets.all(24),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            if (loading) ...[
              SizedBox(
                width: 18,
                height: 18,
                child:
                    CircularProgressIndicator(strokeWidth: 1.5, color: kAccent),
              ),
              const SizedBox(height: 12),
            ],
            Text(
              message,
              textAlign: TextAlign.center,
              style: TextStyle(color: kDim, fontSize: 12.5),
            ),
            const SizedBox(height: 10),
            TextButton(
              onPressed: () => _app.loadCatalog(force: true),
              child: Text('Reload', style: TextStyle(color: kAccent)),
            ),
          ],
        ),
      ),
    );
  }

  Widget _tile(ModelInfo model) {
    final selectedId = widget.selectedId ?? _settings.model;
    return ModelRow(
      model: model,
      selected: model.id == selectedId,
      effort: widget.showEffort ? _settings.effortFor(model.id) : null,
      provider: ProviderPreset.byId(_settings.provider).label,
      onTap: () => _pick(model),
      onEffortTap: widget.showEffort
          ? (anchor) => _openEffort(model, anchor)
          : null,
    );
  }
}

/// One row of the picker. Public so the effort rules (trailing text only for
/// effort-capable models, subtitle only on the selected row) are testable
/// without an AppState.
class ModelRow extends StatefulWidget {
  const ModelRow({
    super.key,
    required this.model,
    required this.selected,
    required this.onTap,
    this.effort,
    this.onEffortTap,
    this.provider = '',
  });

  final ModelInfo model;
  final bool selected;

  /// Stored level, or null for the provider default.
  final String? effort;

  /// Provider display name ("OpenCode Go"), printed as the selected row's
  /// subtitle. Raw model ids are lookup-only and never reach the screen.
  final String provider;

  final VoidCallback onTap;

  /// Receives the trailing text's context, which is the popover anchor.
  final ValueChanged<BuildContext>? onEffortTap;

  @override
  State<ModelRow> createState() => _ModelRowState();
}

class _ModelRowState extends State<ModelRow> {
  /// The tappable trailing text, so the popover lands exactly beside it.
  final GlobalKey _effortAnchor = GlobalKey();

  bool get _hasEffort =>
      widget.model.efforts.isNotEmpty && widget.onEffortTap != null;

  @override
  Widget build(BuildContext context) {
    final model = widget.model;
    final selected = widget.selected;
    final provider = widget.provider;
    return Padding(
      padding: const EdgeInsets.symmetric(horizontal: 8, vertical: 1),
      child: Material(
        color: selected ? kAccentSoft : Colors.transparent,
        borderRadius: BorderRadius.circular(12),
        clipBehavior: Clip.antiAlias,
        child: ListTile(
          dense: true,
          selected: selected,
          leading: Container(
            width: 26,
            height: 26,
            alignment: Alignment.center,
            decoration: BoxDecoration(
              color: kPanelHi,
              borderRadius: BorderRadius.circular(7),
              border: Border.all(color: kLine),
            ),
            child: Text(
              model.label.isEmpty
                  ? '?'
                  : model.label.characters.first.toUpperCase(),
              style:
                  kMono.copyWith(fontSize: 11, color: selected ? kAccent : kDim),
            ),
          ),
          title: Row(
            children: [
              Flexible(
                child: Text(
                  model.label,
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                  style: TextStyle(
                    fontSize: 13.5,
                    color: selected ? kAccent : kText,
                    fontWeight: selected ? FontWeight.w600 : FontWeight.w400,
                  ),
                ),
              ),
              if (model.free) _badge('FREE', kOk),
              if (model.training) _badge('TRAINS', kDanger),
            ],
          ),
          // Only the selected row names its provider; the rest stay one line.
          subtitle: selected
              ? Text(
                  model.training
                      ? '$provider · needs "allow training" in Console privacy'
                      : provider,
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                  style: kMono.copyWith(fontSize: 10.5, color: kDim),
                )
              : null,
          // Trailing is the effort text and nothing else: no tick, no star.
          trailing: _hasEffort
              ? Padding(
                  key: _effortAnchor,
                  padding: const EdgeInsets.symmetric(horizontal: 2),
                  child: InkWell(
                    borderRadius: BorderRadius.circular(8),
                    onTap: () {
                      final anchor = _effortAnchor.currentContext;
                      if (anchor != null) widget.onEffortTap!(anchor);
                    },
                    child: Semantics(
                      button: true,
                      label: 'Effort: ${effortLabel(widget.effort)}',
                      excludeSemantics: true,
                      child: Padding(
                        padding: const EdgeInsets.symmetric(
                            horizontal: 4, vertical: 4),
                        child: Row(
                          mainAxisSize: MainAxisSize.min,
                          children: [
                            Text(
                              effortLabel(widget.effort),
                              style: kMono.copyWith(
                                fontSize: 10.5,
                                color: widget.effort == null ? kDim : kAccent,
                              ),
                            ),
                            const SizedBox(width: 2),
                            Icon(Icons.arrow_drop_down, size: 15, color: kDim),
                          ],
                        ),
                      ),
                    ),
                  ),
                )
              : null,
          onTap: widget.onTap,
        ),
      ),
    );
  }

  Widget _badge(String text, Color color) {
    return Padding(
      padding: const EdgeInsetsDirectional.only(start: 8),
      child: Container(
        padding: const EdgeInsets.symmetric(horizontal: 5, vertical: 1),
        decoration: BoxDecoration(
          color: color.withValues(alpha: 0.14),
          borderRadius: BorderRadius.circular(5),
        ),
        child: Text(
          text,
          style:
              TextStyle(fontSize: 8.5, color: color, fontWeight: FontWeight.w700),
        ),
      ),
    );
  }
}

/// The little chip that opens the sheet, styled like a composer control.
class ModelChip extends StatelessWidget {
  const ModelChip({super.key, required this.model, required this.onTap});

  final String model;
  final VoidCallback onTap;

  String get _label {
    final short = model.contains('/') ? model.split('/').last : model;
    return short.length <= 22 ? short : '${short.substring(0, 21)}…';
  }

  @override
  Widget build(BuildContext context) {
    return Semantics(
      button: true,
      label: 'Model: $model',
      child: InkWell(
        borderRadius: BorderRadius.circular(20),
        onTap: onTap,
        child: Container(
          constraints: const BoxConstraints(maxWidth: 126),
          padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 6),
          decoration: BoxDecoration(
            color: kPanelHi,
            borderRadius: BorderRadius.circular(20),
            border: Border.all(color: kLine),
          ),
          child: Row(
            mainAxisSize: MainAxisSize.min,
            children: [
              Icon(Icons.memory, size: 13, color: kDim),
              const SizedBox(width: 6),
              Flexible(
                child: Text(
                  _label,
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                  style: kMono.copyWith(fontSize: 11, color: kText),
                ),
              ),
              Icon(Icons.keyboard_arrow_down, size: 15, color: kDim),
            ],
          ),
        ),
      ),
    );
  }
}

/// Reasoning effort for a model, as a cycling chip. No longer part of the
/// composer (effort lives in the model sheet's row menu), kept as a reusable
/// control and still covered by its own test.
class EffortChip extends StatelessWidget {
  const EffortChip({
    super.key,
    required this.settings,
    required this.model,
    required this.onChanged,
  });

  final Settings settings;
  final ModelInfo? model;
  final ValueChanged<String?> onChanged;

  @override
  Widget build(BuildContext context) {
    final info = model;
    if (info == null || info.efforts.isEmpty) return const SizedBox.shrink();
    final current = settings.effortFor(info.id) ?? '';
    final label = current.isEmpty ? 'auto' : current;
    final levels = <String>['', ...info.efforts];
    final index = levels.indexOf(current);
    return Padding(
      padding: const EdgeInsetsDirectional.only(start: 6),
      child: InkWell(
        borderRadius: BorderRadius.circular(20),
        onTap: () =>
            onChanged(levels[(index + 1) % levels.length].isEmpty
                ? null
                : levels[(index + 1) % levels.length]),
        child: Container(
          padding: const EdgeInsets.symmetric(horizontal: 9, vertical: 6),
          decoration: BoxDecoration(
            color: kPanelHi,
            borderRadius: BorderRadius.circular(20),
            border: Border.all(color: kLine),
          ),
          child: Row(
            mainAxisSize: MainAxisSize.min,
            children: [
              Icon(Icons.tune, size: 12, color: kDim),
              const SizedBox(width: 5),
              Flexible(
                child: Text(
                  label,
                  maxLines: 1,
                  overflow: TextOverflow.ellipsis,
                  style: kMono.copyWith(fontSize: 11, color: kText),
                ),
              ),
            ],
          ),
        ),
      ),
    );
  }
}
