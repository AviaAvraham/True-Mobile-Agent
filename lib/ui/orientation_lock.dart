// Dart - lib/ui/orientation_lock.dart - portrait lock with route exemptions
import 'dart:async' show unawaited;

import 'package:flutter/widgets.dart';
import 'package:flutter/services.dart';

import 'route_observer.dart';

/// Default orientations everywhere outside the internal browser.
const List<DeviceOrientation> kPortraitOrientations = [
  DeviceOrientation.portraitUp,
];

/// Orientations allowed while a rotation-exempt screen (such as BrowserScreen)
/// is active. Passing these three explicit values maps to Android's
/// SCREEN_ORIENTATION_USER, which overrides the manifest portrait lock while
/// respecting the system auto-rotate toggle and avoiding upside-down portrait.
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
/// Screens wrapped in [AllowRotation] register an opaque token while visible
/// and release it on route cover, pop, or dispose. Lifecycle resumes re-apply
/// [activeOrientations] so returning from external landscape activities cannot
/// leave portrait screens sideways.
class OrientationLock {
  OrientationLock({OrientationSetter? setter})
      : _setter = setter ?? SystemChrome.setPreferredOrientations;

  final OrientationSetter _setter;
  final Set<Object> _unlockTokens = <Object>{};

  bool get isRotationAllowed => _unlockTokens.isNotEmpty;

  List<DeviceOrientation> get activeOrientations =>
      isRotationAllowed ? kBrowserOrientations : kPortraitOrientations;

  /// Applies the currently active orientation policy unconditionally.
  Future<void> apply() async {
    try {
      await _setter(activeOrientations);
    } catch (_) {}
  }

  /// Allows rotation while [token] is active. Idempotent per token.
  Future<void> unlock(Object token) {
    final wasAllowed = isRotationAllowed;
    _unlockTokens.add(token);
    if (wasAllowed != isRotationAllowed) return apply();
    return Future<void>.value();
  }

  /// Releases [token] and restores portrait lock once no tokens remain.
  /// Idempotent per token.
  Future<void> lock(Object token) {
    final wasAllowed = isRotationAllowed;
    _unlockTokens.remove(token);
    if (wasAllowed != isRotationAllowed) return apply();
    return Future<void>.value();
  }

  @visibleForTesting
  void reset() => _unlockTokens.clear();
}

/// App-wide orientation policy controller.
final OrientationLock appOrientation = OrientationLock();

/// Allows device rotation while its enclosing [PageRoute] is the active route,
/// restoring the portrait lock immediately when covered, popped, or disposed.
class AllowRotation extends StatefulWidget {
  const AllowRotation({super.key, required this.child});

  final Widget child;

  @override
  State<AllowRotation> createState() => _AllowRotationState();
}

class _AllowRotationState extends State<AllowRotation> with RouteAware {
  final Object _token = Object();
  PageRoute<dynamic>? _subscribedRoute;

  @override
  void initState() {
    super.initState();
    unawaited(appOrientation.unlock(_token));
  }

  @override
  void didChangeDependencies() {
    super.didChangeDependencies();
    final route = ModalRoute.of(context);
    if (route is PageRoute<dynamic> && route != _subscribedRoute) {
      if (_subscribedRoute != null) {
        routeObserver.unsubscribe(this);
      }
      _subscribedRoute = route;
      routeObserver.subscribe(this, route);
    }
  }

  @override
  void didPush() {
    unawaited(appOrientation.unlock(_token));
  }

  @override
  void didPushNext() {
    unawaited(appOrientation.lock(_token));
  }

  @override
  void didPopNext() {
    unawaited(appOrientation.unlock(_token));
  }

  @override
  void didPop() {
    unawaited(appOrientation.lock(_token));
  }

  @override
  void dispose() {
    routeObserver.unsubscribe(this);
    _subscribedRoute = null;
    unawaited(appOrientation.lock(_token));
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => widget.child;
}
