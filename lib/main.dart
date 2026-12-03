// Dart - lib/main.dart - app entry, root routing, confirmation host
import 'package:flutter/material.dart';

import 'core/bridge.dart';
import 'state/app_state.dart';
import 'ui/chat_screen.dart';
import 'ui/setup_screen.dart';
import 'ui/theme.dart';

Future<void> main() async {
  WidgetsFlutterBinding.ensureInitialized();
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

class _RootViewState extends State<RootView> with WidgetsBindingObserver {
  bool _dialogOpen = false;
  bool _askedNotifications = false;
  BuildContext? _dialogContext;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed) {
      AppScope.read(context).refresh();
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
        if (stale.mounted) Navigator.of(stale).pop(false);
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
      final allow = await showDialog<bool>(
        context: context,
        barrierDismissible: false,
        builder: (dialogContext) {
          _dialogContext = dialogContext;
          return AlertDialog(
            backgroundColor: kPanel,
            title: Text(pending.title,
                style: const TextStyle(fontSize: 16, color: kText)),
            content: Text(
              pending.body,
              style: const TextStyle(fontSize: 13.5, color: kDim, height: 1.45),
            ),
            actions: [
              TextButton(
                onPressed: () => Navigator.of(dialogContext).pop(false),
                style: TextButton.styleFrom(foregroundColor: kDim),
                child: const Text('Cancel'),
              ),
              FilledButton(
                onPressed: () => Navigator.of(dialogContext).pop(true),
                style: FilledButton.styleFrom(
                    backgroundColor: kDanger, foregroundColor: Colors.black),
                child: const Text('Allow'),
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
        app.answerConfirm(allow == true);
      }
    });
  }
}
