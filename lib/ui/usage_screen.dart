// Dart - lib/ui/usage_screen.dart - OpenCode Go quota display
import 'dart:async' show unawaited;

import 'package:flutter/material.dart';

import '../core/settings.dart';
import '../core/store.dart';
import '../core/usage.dart';
import 'theme.dart';
import 'widgets.dart' show formatTokens;

/// Fill colour of a quota bar and its percent: the accent under 75%,
/// danger from 75% up.
Color usageFillColor(int percent) => percent >= 75 ? kDanger : kAccent;

/// Test seam for the screen: production leaves it null and the screen
/// calls [fetchGoUsageCached] itself.
typedef UsageFetcher = Future<GoUsageResult> Function(Settings settings,
    {bool force});

/// Test seam for the device card: production leaves it null and the
/// screen sums the stored threads itself.
typedef DeviceUsageSource = Future<DeviceUsage> Function();

class UsageScreen extends StatefulWidget {
  const UsageScreen({
    super.key,
    required this.settings,
    this.fetcher,
    this.deviceUsage,
  });

  final Settings settings;

  /// Overrides the fetch in tests.
  final UsageFetcher? fetcher;

  /// Overrides the stored-thread totals in tests.
  final DeviceUsageSource? deviceUsage;

  @override
  State<UsageScreen> createState() => _UsageScreenState();
}

class _UsageScreenState extends State<UsageScreen> {
  GoUsage? _usage;
  DeviceUsage? _device;
  String? _error;
  bool _fetching = false;

  /// Only the OpenCode Go provider exposes a quota endpoint; everything
  /// else gets the explanation instead of invented zeros.
  bool get _supported => widget.settings.provider == 'opencode';

  @override
  void initState() {
    super.initState();
    // Post-frame: no setState during mount, and the first build shows
    // the loading state instead of flashing the error view.
    WidgetsBinding.instance.addPostFrameCallback((_) {
      if (!mounted) return;
      // Provider-independent: the device card sums what is already on
      // disk, no network.
      unawaited(_loadDeviceUsage());
      if (_supported) unawaited(_refresh());
    });
  }

  /// The stored-turn totals behind the device card. A store that cannot
  /// be opened (fresh install, missing plugin) just leaves the card off.
  Future<void> _loadDeviceUsage() async {
    final source = widget.deviceUsage;
    try {
      final totals = source != null
          ? await source()
          : await storedDeviceUsage(await ThreadStore.open());
      if (mounted) setState(() => _device = totals);
    } catch (_) {}
  }

  Future<GoUsageResult> _fetch({bool force = false}) {
    final fetcher = widget.fetcher;
    if (fetcher != null) return fetcher(widget.settings, force: force);
    return fetchGoUsageCached(widget.settings, force: force);
  }

  Future<void> _refresh({bool force = false}) async {
    if (!_supported) return;
    setState(() => _fetching = true);
    final result = await _fetch(force: force);
    if (!mounted) return;
    setState(() {
      _fetching = false;
      if (result.usage != null) {
        _usage = result.usage;
        _error = null;
      } else {
        // A failed refresh keeps the last good data visible; the error
        // line below "Updated" says what went wrong.
        _error = result.error;
      }
    });
  }

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(
        title: const Text('Usage'),
        leading: IconButton(
          icon: const Icon(Icons.arrow_back),
          onPressed: () => Navigator.of(context).maybePop(),
        ),
      ),
      body: _supported ? _quotaBody() : _unsupportedBody(),
    );
  }

  Widget _quotaBody() {
    return RefreshIndicator(
      color: kAccent,
      backgroundColor: kPanelHi,
      onRefresh: () => _refresh(force: true),
      child: ListView(
        physics: const AlwaysScrollableScrollPhysics(),
        padding: const EdgeInsets.fromLTRB(14, 8, 14, 24),
        children: [
          if (_usage == null) ...[
            // Device totals are provider-independent: show them even when
            // the quota fetch is unavailable or the provider is unsupported.
            if (_device != null && _device!.turns > 0) ...[
              _DeviceCard(usage: _device!),
              const SizedBox(height: 14),
            ],
            if (_error == null || _fetching) _loading() else _unavailable(),
          ] else ...[
            if (_device != null && _device!.turns > 0) ...[
              _DeviceCard(usage: _device!),
              const SizedBox(height: 14),
            ],
            _UsageRow(label: 'Rolling', window: _usage!.rolling),
            const SizedBox(height: 14),
            _UsageRow(label: 'Weekly', window: _usage!.weekly),
            const SizedBox(height: 14),
            _UsageRow(label: 'Monthly', window: _usage!.monthly),
            const SizedBox(height: 12),
            Text(
              'Updated ${_clockLabel(_usage!.fetchedAt)}',
              style: kMono.copyWith(fontSize: 11, color: kDim),
            ),
            if (_error != null)
              Padding(
                padding: const EdgeInsets.only(top: 4),
                child: Text(
                  'Usage unavailable — $_error',
                  style: kMono.copyWith(fontSize: 11, color: kDanger),
                ),
              ),
          ],
        ],
      ),
    );
  }

  Widget _loading() {
    return Padding(
      padding: const EdgeInsets.only(top: 96),
      child: Center(
        child: SizedBox(
          width: 20,
          height: 20,
          child: CircularProgressIndicator(strokeWidth: 1.5, color: kAccent),
        ),
      ),
    );
  }

  Widget _unavailable() {
    return Padding(
      padding: const EdgeInsets.only(top: 96),
      child: Column(
        children: [
          const Icon(Icons.cloud_off_outlined, size: 28, color: kDim),
          const SizedBox(height: 12),
          const Text(
            'Usage unavailable',
            style: TextStyle(
                fontSize: 15, fontWeight: FontWeight.w600, color: kText),
          ),
          const SizedBox(height: 6),
          Text(
            _error ?? 'Pull down to try again.',
            textAlign: TextAlign.center,
            style: const TextStyle(fontSize: 12.5, color: kDim, height: 1.45),
          ),
        ],
      ),
    );
  }

  Widget _unsupportedBody() {
    final preset = ProviderPreset.byId(widget.settings.provider);
    return Center(
      child: Padding(
        padding: const EdgeInsets.symmetric(horizontal: 32),
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            const Icon(Icons.data_usage_rounded, size: 28, color: kDim),
            const SizedBox(height: 12),
            Text(
              '${preset.label} has no usage endpoint — only OpenCode Go '
              'reports quota.',
              textAlign: TextAlign.center,
              style: const TextStyle(fontSize: 13.5, color: kText, height: 1.45),
            ),
          ],
        ),
      ),
    );
  }
}

/// This device's own totals, summed from the stored threads — what the
/// prompt cache already saved here, with no network call.
class _DeviceCard extends StatelessWidget {
  const _DeviceCard({required this.usage});

  final DeviceUsage usage;

  @override
  Widget build(BuildContext context) {
    return Container(
      width: double.infinity,
      padding: const EdgeInsets.all(14),
      decoration: BoxDecoration(
        color: kPanel,
        borderRadius: BorderRadius.circular(16),
        border: Border.all(color: kLine),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Text(
            'This device',
            style: const TextStyle(
                fontSize: 14, fontWeight: FontWeight.w600, color: kText),
          ),
          const SizedBox(height: 6),
          Text(
            '${formatTokens(usage.prompt)} in · '
            '${formatTokens(usage.cached)} cached'
            '${usage.cachePercent > 0 ? ' (${usage.cachePercent}%)' : ''}'
            ' · ${formatTokens(usage.completion)} out',
            style: kMono.copyWith(fontSize: 11, color: kDim),
          ),
          if (usage.listCost > 0)
            Padding(
              padding: const EdgeInsets.only(top: 4),
              child: Text(
                'list cost \$${usage.listCost.toStringAsFixed(4)}',
                style: kMono.copyWith(fontSize: 11, color: kDim),
              ),
            ),
        ],
      ),
    );
  }
}

/// One quota window: label, right-aligned percentage, a 6 px rounded track
/// and the reset subtitle.
class _UsageRow extends StatelessWidget {
  const _UsageRow({required this.label, required this.window});

  final String label;
  final UsageWindow window;

  @override
  Widget build(BuildContext context) {
    final fill = usageFillColor(window.percent);
    return Container(
      width: double.infinity,
      padding: const EdgeInsets.all(14),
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
              Text(
                label,
                style: const TextStyle(
                    fontSize: 14, fontWeight: FontWeight.w600, color: kText),
              ),
              const Spacer(),
              Text(
                '${window.percent}%',
                style: TextStyle(
                    fontSize: 14, fontWeight: FontWeight.w600, color: fill),
              ),
            ],
          ),
          const SizedBox(height: 10),
          SizedBox(
            height: 6,
            child: LinearProgressIndicator(
              value: window.percent / 100,
              minHeight: 6,
              borderRadius: BorderRadius.circular(3),
              backgroundColor: kPanelHi,
              valueColor: AlwaysStoppedAnimation<Color>(fill),
            ),
          ),
          if (window.resetsAt != null)
            Padding(
              padding: const EdgeInsets.only(top: 8),
              child: Text(
                resetLabel(window.resetsAt!, DateTime.now()),
                style: kMono.copyWith(fontSize: 11, color: kDim),
              ),
            ),
        ],
      ),
    );
  }
}

String _clockLabel(DateTime time) =>
    '${time.hour.toString().padLeft(2, '0')}:'
    '${time.minute.toString().padLeft(2, '0')}';
