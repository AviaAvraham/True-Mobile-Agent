// Dart - lib/main.dart - app entry, root routing, confirmation host
import 'dart:async';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';

import 'core/bridge.dart';
import 'core/mcp_oauth.dart';
import 'state/app_state.dart';
import 'ui/chat_screen.dart';
import 'ui/orientation_lock.dart';
import 'ui/route_observer.dart';
import 'ui/setup_screen.dart';
import 'ui/theme.dart';
import 'ui/widgets.dart';

Future<void> main() async {
  WidgetsFlutterBinding.ensureInitialized();
  await appOrientation.apply();
  final state = await AppState.boot();
  runApp(MobileAgentApp(state: state));
}

class MobileAgentApp extends StatelessWidget {
  const MobileAgentApp({super.key, required this.state});

  final AppState state;

  @override
  Widget build(BuildContext context) {
    // The scope must sit above MaterialApp: pushed routes are siblings of
    // `home`, so a scope inside it would be missing on Settings/Browser.
    return AppScope(
      state: state,
      child: AnimatedBuilder(
        animation: state,
        builder: (context, _) => MaterialApp(
          title: 'Mobile Agent',
          debugShowCheckedModeBanner: false,
          theme: buildAppTheme(),
          navigatorObservers: [routeObserver],
          home: const RootView(),
        ),
      ),
    );
  }
}

class RootView extends StatefulWidget {
  const RootView({super.key});

  @override
  State<RootView> createState() => _RootViewState();
}

/// Reads one int field off a native event's argument map.
int? _eventInt(Object? arguments, String key) =>
    arguments is Map && arguments[key] is num
        ? (arguments[key] as num).toInt()
        : null;

/// Reads one string field off a native event's argument map.
String _eventString(Object? arguments, String key) =>
    arguments is Map && arguments[key] is String ? arguments[key] as String : '';

class _RootViewState extends State<RootView> with WidgetsBindingObserver {
  bool _dialogOpen = false;
  bool _askedNotifications = false;
  BuildContext? _dialogContext;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    unawaited(appOrientation.apply());
    // Native pushes (overlay Stop, shade confirm answers, permission
    // results) land here, on the always-mounted root — ChatScreen can be
    // unmounted (setup flow, route replace) while a run still waits on an
    // answer, and a lost confirmAnswer strands the run until the timeout.
    MethodChannel('mobileagent/device').setMethodCallHandler((call) async {
      final app = AppScope.read(context);
      switch (call.method) {
        case 'controlStopped':
          await app.stop();
        case 'confirmAnswer':
          app.answerConfirm(call.arguments == true);
        case 'permissionResult':
          app.permDialogAnswered(call.arguments == true);
        case 'permissionsChanged':
          app.permStateChanged();
        case 'oauthRedirect':
          final uri = call.arguments as String?;
          if (uri != null) {
            McpOAuth.deliverRedirect(uri);
          }
        case 'termuxStarted':
          final jobId = _eventInt(call.arguments, 'jobId');
          if (jobId != null) app.onTermuxStarted(jobId);
        case 'termuxOutput':
          final jobId = _eventInt(call.arguments, 'jobId');
          final delta = _eventString(call.arguments, 'delta');
          if (jobId != null && delta.isNotEmpty) {
            app.onTermuxOutput(jobId, delta);
          }
        case 'termuxDone':
          final jobId = _eventInt(call.arguments, 'jobId');
          if (jobId != null) {
            final args = call.arguments is Map
                ? Map<String, dynamic>.from(call.arguments as Map)
                : const <String, dynamic>{};
            unawaited(app.onTermuxDone(jobId, args));
          }
      }
      return null;
    });
    // A deep link that cold-started the app landed before the handler
    // above existed; pull it once now that pushes can land.
    unawaited(() async {
      try {
        final uri = await Device.takeOAuthRedirect();
        if (uri != null) {
          McpOAuth.deliverRedirect(uri);
        }
      } catch (_) {}
    }());
  }

  @override
  void dispose() {
    MethodChannel('mobileagent/device').setMethodCallHandler(null);
    WidgetsBinding.instance.removeObserver(this);
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed) {
      unawaited(appOrientation.apply());
      final app = AppScope.read(context);
      app.refresh();
    }
  }

  @override
  Widget build(BuildContext context) {
    final app = AppScope.of(context);

    if (!_askedNotifications && app.settings.onboarded) {
      _askedNotifications = true;
      WidgetsBinding.instance.addPostFrameCallback((_) async {
        if (!mounted) return;
        try {
          await Device.requestNotifications();
        } catch (_) {}
      });
    }

    _hostConfirm(app);

    // A dialog whose operation was cancelled out from under it must go away.
    if (_dialogOpen && app.pending == null && _dialogContext != null) {
      final stale = _dialogContext!;
      _dialogContext = null;
      _dialogOpen = false;
      WidgetsBinding.instance.addPostFrameCallback((_) {
        if (stale.mounted) Navigator.of(stale).pop<String?>(null);
      });
    }

    return app.settings.onboarded ? const ChatScreen() : const SetupScreen();
  }

  void _hostConfirm(AppState app) {
    final pending = app.pending;
    if (pending == null || _dialogOpen) return;
    _dialogOpen = true;
    WidgetsBinding.instance.addPostFrameCallback((_) async {
      if (!mounted) {
        _dialogOpen = false;
        return;
      }
      // The request may already have been answered, timed out or stopped
      // while this frame was queued: never show a dialog for a dead ask.
      if (!identical(app.pending, pending) || pending.completer.isCompleted) {
        _dialogOpen = false;
        return;
      }
      final answer = await showDialog<String?>(
        context: context,
        barrierDismissible: false,
        builder: (dialogContext) {
          _dialogContext = dialogContext;
          final options = pending.options;
          if (options == null) {
            return AlertDialog(
              backgroundColor: kPanel,
              title: Text(pending.title,
                  style: const TextStyle(fontSize: 16, color: kText)),
              content: Text(
                pending.body,
                style:
                    const TextStyle(fontSize: 13.5, color: kDim, height: 1.45),
              ),
              actions: [
                TextButton(
                  onPressed: () =>
                      Navigator.of(dialogContext).pop<String?>('deny'),
                  style: TextButton.styleFrom(foregroundColor: kDim),
                  child: const Text('Cancel'),
                ),
                FilledButton(
                  onPressed: () =>
                      Navigator.of(dialogContext).pop<String?>('allow'),
                  style: FilledButton.styleFrom(
                      backgroundColor: kDanger, foregroundColor: Colors.black),
                  child: const Text('Allow'),
                ),
              ],
            );
          }
          return AlertDialog(
            backgroundColor: kPanel,
            title: Text(pending.title,
                style: const TextStyle(fontSize: 16, color: kText)),
            content: SingleChildScrollView(
              child: Column(
                mainAxisSize: MainAxisSize.min,
                crossAxisAlignment: CrossAxisAlignment.stretch,
                children: [
                  MarkdownView(pending.body, color: kDim),
                  const SizedBox(height: 12),
                  for (final o in options)
                    Padding(
                      padding: const EdgeInsets.only(bottom: 8),
                      child: o.value == 'DENY_ONCE'
                          ? OutlinedButton(
                              onPressed: () => Navigator.of(dialogContext)
                                  .pop<String?>(o.value),
                              style: OutlinedButton.styleFrom(
                                  foregroundColor: kDanger),
                              child: Text(o.label),
                            )
                          : FilledButton(
                              onPressed: () => Navigator.of(dialogContext)
                                  .pop<String?>(o.value),
                              style: FilledButton.styleFrom(
                                  backgroundColor: kAccent,
                                  foregroundColor: Colors.black),
                              child: Text(o.label),
                            ),
                    ),
                ],
              ),
            ),
            actions: [
              TextButton(
                onPressed: () =>
                    Navigator.of(dialogContext).pop<String?>(null),
                style: TextButton.styleFrom(foregroundColor: kDim),
                child: const Text('Cancel'),
              ),
            ],
          );
        },
      );
      _dialogOpen = false;
      _dialogContext = null;
      if (!mounted) return;
      // Never let this answer travel to a different operation's request.
      if (identical(app.pending, pending)) {
        app.answerPending(answer);
      }
    });
  }
}
