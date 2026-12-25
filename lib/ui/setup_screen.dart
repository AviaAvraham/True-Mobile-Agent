// Dart - lib/ui/setup_screen.dart - first run: what this thing needs to work
import 'package:flutter/material.dart';

import '../core/bridge.dart';
import '../state/app_state.dart';
import 'settings_screen.dart';
import 'theme.dart';
import 'widgets.dart';

class SetupScreen extends StatelessWidget {
  const SetupScreen({super.key});

  @override
  Widget build(BuildContext context) {
    final app = AppScope.of(context);
    final keyOk = app.settings.hasKey;

    return Scaffold(
      body: SafeArea(
        child: ListView(
          padding: EdgeInsets.fromLTRB(18, 28, 18, 28),
          children: [
            Container(
              width: 46,
              height: 46,
              decoration: BoxDecoration(
                color: kPanel,
                borderRadius: BorderRadius.circular(14),
                border: Border.all(color: kLine),
              ),
              child: Icon(Icons.auto_awesome, color: kAccent, size: 22),
            ),
            SizedBox(height: 18),
            Text(
              'Your phone, with an agent in it.',
              style: TextStyle(
                  fontSize: 23,
                  fontWeight: FontWeight.w700,
                  height: 1.2,
                  color: kText),
            ),
            SizedBox(height: 8),
            Text(
              'It reads and writes files, looks at photos, and drives the screen. '
              'Bring your own model key. Nothing is proxied through a server.',
              style: TextStyle(fontSize: 13.5, color: kDim, height: 1.55),
            ),
            SizedBox(height: 24),
            _Step(
              index: '01',
              title: 'Connect a model',
              body:
                  'Any OpenAI-compatible endpoint: OpenRouter, OpenAI, Groq, Together, '
                  'a local server. Paste the base URL and the key.',
              done: keyOk,
              actionLabel: keyOk ? 'Configured · edit' : 'Open settings',
              onAction: () => Navigator.of(context).push(
                MaterialPageRoute<void>(builder: (_) => SettingsScreen()),
              ),
            ),
            _Step(
              index: '02',
              title: 'All files access',
              body:
                  'Lets the agent browse, read, edit and delete anything you can see in a file manager.',
              done: app.allFiles,
              actionLabel: app.allFiles ? 'Granted' : 'Grant',
              onAction: app.allFiles
                  ? null
                  : () async {
                      try {
                        await Device.requestAllFiles();
                      } catch (e) {
                        if (!context.mounted) return;
                        showAppSnackBar(
                          context,
                          'Grant failed: $e',
                          tone: AppSnackTone.error,
                        );
                      }
                    },
            ),
            _Step(
              index: '03',
              title: 'Screen control',
              body:
                  'Accessibility permission. Reads the UI tree, taps, swipes and types in other apps.',
              done: app.screenControl,
              actionLabel: app.screenControl ? 'Granted' : 'Grant',
              onAction: app.screenControl
                  ? null
                  : () async {
                      try {
                        await Device.openAccessibilitySettings();
                      } catch (e) {
                        if (!context.mounted) return;
                        showAppSnackBar(
                          context,
                          'Grant failed: $e',
                          tone: AppSnackTone.error,
                        );
                      }
                    },
            ),
            _Step(
              index: '04',
              title: 'Photos and notifications',
              body:
                  'Optional. Photos makes the gallery listing complete; notifications keep long runs visible.',
              done: app.mediaAccess && app.notificationsAllowed,
              actionLabel: (app.mediaAccess && app.notificationsAllowed)
                  ? 'Granted'
                  : 'Grant',
              onAction: () async {
                try {
                  await Device.requestMedia();
                  await Device.requestNotifications();
                } catch (e) {
                  if (!context.mounted) return;
                  showAppSnackBar(
                    context,
                    'Grant failed: $e',
                    tone: AppSnackTone.error,
                  );
                }
              },
            ),
            SizedBox(height: 16),
            FilledButton(
              onPressed: () =>
                  app.updateSettings(app.settings.copyWith(onboarded: true)),
              style: FilledButton.styleFrom(
                backgroundColor: kAccent,
                foregroundColor: Color(0xFF170C03),
                minimumSize: Size.fromHeight(48),
                shape: RoundedRectangleBorder(
                    borderRadius: BorderRadius.circular(14)),
              ),
              child:
                  Text('Start', style: TextStyle(fontWeight: FontWeight.w600)),
            ),
            SizedBox(height: 10),
            TextButton(
              onPressed: () =>
                  app.updateSettings(app.settings.copyWith(onboarded: true)),
              style: TextButton.styleFrom(foregroundColor: kDim),
              child: Text('Skip setup', style: TextStyle(fontSize: 13)),
            ),
          ],
        ),
      ),
    );
  }
}

class _Step extends StatelessWidget {
  const _Step({
    required this.index,
    required this.title,
    required this.body,
    required this.done,
    required this.actionLabel,
    required this.onAction,
  });

  final String index;
  final String title;
  final String body;
  final bool done;
  final String actionLabel;
  final VoidCallback? onAction;

  @override
  Widget build(BuildContext context) {
    return Container(
      margin: EdgeInsets.only(bottom: 12),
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
              Text(index,
                  style: kMono.copyWith(
                      color: kAccent, fontSize: 11, letterSpacing: 1)),
              SizedBox(width: 8),
              Expanded(
                child: Text(
                  title,
                  style: TextStyle(
                      fontSize: 14.5,
                      fontWeight: FontWeight.w600,
                      color: kText),
                ),
              ),
              Icon(
                done ? Icons.check_circle : Icons.radio_button_unchecked,
                size: 16,
                color: done ? kOk : kDim,
              ),
            ],
          ),
          SizedBox(height: 6),
          Text(body,
              style: TextStyle(fontSize: 12.5, color: kDim, height: 1.5)),
          SizedBox(height: 4),
          Align(
            alignment: AlignmentDirectional.centerEnd,
            child: TextButton(
              onPressed: onAction,
              style: TextButton.styleFrom(
                foregroundColor: kAccent,
                padding: EdgeInsets.symmetric(horizontal: 8),
                minimumSize: Size(0, 32),
              ),
              child: Text(actionLabel, style: TextStyle(fontSize: 12.5)),
            ),
          ),
        ],
      ),
    );
  }
}
