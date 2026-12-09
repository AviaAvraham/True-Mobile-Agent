// Dart - test/perm_flow_test.dart - grant-button decisions and sheet copy
//
// Host-only. The Settings permission rows delegate every device call into
// perm_flow.dart, so the decision order (re-check, system, explain)
// and the fallback copy are testable here without a bridge. The dead end
// these rows guard against is real: MIUI's All files page shows its toggle
// as on from a revoked state and tapping it writes a UID-level deny.
import 'package:flutter_test/flutter_test.dart';
import 'package:mobile_agent/core/perm_flow.dart';

void main() {
  group('decideGrantPath', () {
    test('a granted permission never opens anything', () {
      for (final kind in PermKind.values) {
        expect(
          decideGrantPath(kind: kind, granted: true),
          GrantPath.alreadyGranted,
        );
      }
    });

    test(
        'Settings pages for all files and screen control, the runtime '
        'dialog for the rest', () {
      expect(decideGrantPath(kind: PermKind.allFiles, granted: false),
          GrantPath.settingsPage);
      expect(decideGrantPath(kind: PermKind.screenControl, granted: false),
          GrantPath.settingsPage);
      expect(decideGrantPath(kind: PermKind.media, granted: false),
          GrantPath.systemDialog);
      expect(decideGrantPath(kind: PermKind.notifications, granted: false),
          GrantPath.systemDialog);
      expect(decideGrantPath(kind: PermKind.calendar, granted: false),
          GrantPath.systemDialog);
    });
  });

  group('attemptGrant', () {
    test('re-reads the state first and touches nothing when granted',
        () async {
      var reads = 0;
      var opens = 0;
      final result = await attemptGrant(
        readGranted: () async {
          reads++;
          return true;
        },
        openSystem: () async {
          opens++;
        },
      );
      expect(result.outcome, GrantOutcome.alreadyGranted);
      expect(reads, 1);
      expect(opens, 0);
    });

    test('hands off to the system when not granted', () async {
      final opened = <String>[];
      final result = await attemptGrant(
        readGranted: () async => false,
        openSystem: () async => opened.add('settings'),
      );
      expect(result.outcome, GrantOutcome.systemOpened);
      expect(opened, ['settings']);
    });
  });

  group('verdictOnReturn', () {
    test('nothing pending: nothing to report', () {
      expect(
        verdictOnReturn(pending: null, nowGranted: true),
        ReturnVerdict.none,
      );
      expect(
        verdictOnReturn(pending: null, nowGranted: false),
        ReturnVerdict.none,
      );
    });

    test('a resumed grant that succeeded reports success', () {
      expect(
        verdictOnReturn(pending: PermKind.allFiles, nowGranted: true),
        ReturnVerdict.granted,
      );
    });

    test('a resumed grant that dead-ended gets the explain sheet', () {
      expect(
        verdictOnReturn(pending: PermKind.allFiles, nowGranted: false),
        ReturnVerdict.stillMissing,
      );
      expect(
        verdictOnReturn(pending: PermKind.screenControl, nowGranted: false),
        ReturnVerdict.stillMissing,
      );
    });
  });

  group('verdictOnDialogAnswer', () {
    test('a granted state wins whatever the push said', () {
      expect(
        verdictOnDialogAnswer(pushGranted: true, nowGranted: true),
        ReturnVerdict.granted,
      );
      expect(
        verdictOnDialogAnswer(pushGranted: false, nowGranted: true),
        ReturnVerdict.granted,
      );
    });

    test(
        'a "granted" push whose state has not landed reports nothing: the '
        'poll and the resume stay armed', () {
      expect(
        verdictOnDialogAnswer(pushGranted: true, nowGranted: false),
        ReturnVerdict.none,
      );
    });

    test('a denied push with a still-missing state ends in the sheet', () {
      expect(
        verdictOnDialogAnswer(pushGranted: false, nowGranted: false),
        ReturnVerdict.stillMissing,
      );
    });
  });

  group('explainFor', () {
    test('all files: says the MIUI page is broken and clears the uid trap', () {
      final explain = explainFor(PermKind.allFiles);
      expect(explain.title, 'All files access is still off');
      expect(explain.body, contains('deny'));
      expect(
        explain.adb,
        contains(
            'adb shell appops set --uid com.mobileagent MANAGE_EXTERNAL_STORAGE default'),
      );
      expect(
        explain.adb,
        contains(
            'adb shell appops set com.mobileagent MANAGE_EXTERNAL_STORAGE allow'),
      );
    });

    test(
        'screen control: the downloaded-services path and the '
        'secure-settings lines', () {
      final explain = explainFor(PermKind.screenControl);
      expect(explain.title, 'Screen control is still off');
      expect(explain.byHand, contains('Downloaded'));
      expect(
        explain.adb,
        contains('adb shell settings put secure enabled_accessibility_services '
            'com.mobileagent/com.mobileagent.A11yService'),
      );
      expect(explain.adb,
          contains('adb shell settings put secure accessibility_enabled 1'));
    });

    test('runtime rows each name their exact adb grant', () {
      expect(explainFor(PermKind.media).adb,
          'adb shell pm grant com.mobileagent android.permission.READ_MEDIA_IMAGES');
      expect(
          explainFor(PermKind.notifications).adb,
          'adb shell pm grant com.mobileagent '
          'android.permission.POST_NOTIFICATIONS');
      expect(explainFor(PermKind.calendar).adb,
          'adb shell pm grant com.mobileagent android.permission.READ_CALENDAR');
    });

    test('a refused dialog is explained for the runtime rows', () {
      for (final kind in [
        PermKind.media,
        PermKind.notifications,
        PermKind.calendar,
      ]) {
        expect(explainFor(kind).body, contains('refused'));
        expect(explainFor(kind).body, contains('re-ask'));
      }
    });

    test(
        'every row: a title naming the permission, a by-hand path, an adb '
        'line', () {
      final titles = {
        PermKind.allFiles: 'All files access is still off',
        PermKind.screenControl: 'Screen control is still off',
        PermKind.media: 'Photos and video is still off',
        PermKind.notifications: 'Notifications are still off',
        PermKind.calendar: 'Calendar is still off',
      };
      for (final kind in PermKind.values) {
        final explain = explainFor(kind);
        expect(explain.title, titles[kind]);
        expect(explain.body, isNotEmpty);
        expect(explain.byHand, isNotEmpty);
        expect(explain.adb, startsWith('adb shell '));
      }
    });

    test('the copy follows a non-default package', () {
      final explain = explainFor(PermKind.allFiles, package: 'com.other.app');
      expect(explain.adb, contains('com.other.app'));
      expect(
        explainFor(PermKind.screenControl, package: 'com.other.app').adb,
        contains('com.other.app/com.other.app.A11yService'),
      );
    });
  });

  group('PermKind routing', () {
    test('labels match the row titles the settings screen renders', () {
      expect(PermKind.allFiles.label, 'All files access');
      expect(PermKind.screenControl.label, 'Screen control');
      expect(PermKind.media.label, 'Photos and video');
      expect(PermKind.notifications.label, 'Notifications');
      expect(PermKind.calendar.label, 'Calendar (read-only)');
    });

    test('only all files and screen control walk to a Settings page', () {
      expect(PermKind.allFiles.opensSettingsPage, isTrue);
      expect(PermKind.screenControl.opensSettingsPage, isTrue);
      expect(PermKind.media.opensSettingsPage, isFalse);
      expect(PermKind.notifications.opensSettingsPage, isFalse);
      expect(PermKind.calendar.opensSettingsPage, isFalse);
    });
  });
}
