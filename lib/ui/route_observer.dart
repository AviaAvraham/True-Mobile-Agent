// Dart - lib/ui/route_observer.dart - route focus events, app-wide
import 'package:flutter/material.dart';

/// One observer for the whole app. Screens that re-read state when they
/// become the focused route again subscribe to this; MaterialApp reports
/// through it.
final RouteObserver<PageRoute<dynamic>> routeObserver =
    RouteObserver<PageRoute<dynamic>>();
