// Dart - lib/ui/orientation_lock.dart - portrait lock with route exemptions
import 'package:flutter/foundation.dart' show visibleForTesting;
import 'package:flutter/services.dart';

/// Default orientations everywhere outside the internal browser.
const List<DeviceOrientation> kPortraitOrientations = [
  DeviceOrientation.portraitUp,
];

/// Orientations allowed while the internal browser is active. Using the three
/// explicit values maps to Android's SCREEN_ORIENTATION_USER, which overrides
/// the manifest portrait lock while still respecting the system auto-rotate
/// setting (and avoiding upside-down portrait on phones).
const List<DeviceOrientation> kBrowserOrientations = [
  DeviceOrientation.portraitUp,
  DeviceOrientation.landscapeLeft,
  DeviceOrientation.landscapeRight,
];

typedef OrientationSetter = Future<void> Function(
  List<DeviceOrientation> orientations,
);

/// Single source of truth for the app's preferred orientation policy.
///
/// Screens that allow rotation (currently [BrowserScreen]) register an opaque
/// token while active and release it on route cover, pop, or dispose. Any
/// lifecycle resume re-applies [activeOrientations] so returning from external
/// landscape activities cannot leave non-browser screens sideways.
class OrientationLock {
  OrientationLock({OrientationSetter? setter})
      : _setter = setter ?? SystemChrome.setPreferredOrientations;

  final OrientationSetter _setter;
  final Set<Object> _unlockTokens = <Object>{};
  Future<void>? _inFlight;

  bool get isRotationAllowed => _unlockTokens.isNotEmpty;

  List<DeviceOrientation> get activeOrientations =>
      isRotationAllowed ? kBrowserOrientations : kPortraitOrientations;

  /// Applies the currently active orientation policy unconditionally,
  /// serialized so a delayed earlier call cannot land after a newer one.
  Future<void> apply() {
    final target = activeOrientations;
    Future<void> invoke() async {
      try {
        await _setter(target);
      } catch (_) {}
    }

    final previous = _inFlight;
    final run = previous == null ? invoke() : previous.then((_) => invoke());
    _inFlight = run;
    run.whenComplete(() {
      if (identical(_inFlight, run)) _inFlight = null;
    });
    return run;
  }

  /// Allows rotation while [token] is active. Idempotent per token.
  Future<void> unlock(Object token) {
    final wasAllowed = isRotationAllowed;
    _unlockTokens.add(token);
    if (wasAllowed != isRotationAllowed) return apply();
    return _inFlight ?? Future<void>.value();
  }

  /// Releases [token] and restores portrait lock once no tokens remain.
  /// Idempotent per token.
  Future<void> lock(Object token) {
    final wasAllowed = isRotationAllowed;
    _unlockTokens.remove(token);
    if (wasAllowed != isRotationAllowed) return apply();
    return _inFlight ?? Future<void>.value();
  }

  @visibleForTesting
  void reset() {
    _unlockTokens.clear();
    _inFlight = null;
  }
}

/// App-wide orientation policy controller.
final OrientationLock appOrientation = OrientationLock();
