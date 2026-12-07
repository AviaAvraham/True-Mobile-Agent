// Dart - lib/core/perm_flow.dart - what a grant button does on a tap
//
// The Settings permission rows must never dead-end. On MIUI the system's
// All files page renders its toggle as on from a revoked state and tapping
// it writes a UID-level deny (verified on MIUI 13), so a tap decides between
// three moves before touching anything: nothing (already granted), the
// in-app privileged grant through the Shizuku shell, or the system's own
// page / dialog. When the system hand-off comes back still missing, an
// explain sheet says what is off, the path to try by hand, and the adb
// line that works.
//
// Pure and host-tested: the screen injects every device call.

enum PermKind { allFiles, screenControl, media, notifications, calendar }

extension PermKindText on PermKind {
  String get label => switch (this) {
        PermKind.allFiles => 'All files access',
        PermKind.screenControl => 'Screen control',
        PermKind.media => 'Photos and video',
        PermKind.notifications => 'Notifications',
        PermKind.calendar => 'Calendar (read-only)',
      };

  /// True when the system hand-off is a Settings page the user walks to and
  /// back from; false when it is the in-app runtime-permission dialog.
  bool get opensSettingsPage =>
      this == PermKind.allFiles || this == PermKind.screenControl;
}

enum GrantPath { alreadyGranted, shizuku, settingsPage, systemDialog }

/// The move for one tap: fresh state first (the row may be stale), then the
/// in-app privileged grant, then the system's own page or dialog.
GrantPath decideGrantPath({
  required PermKind kind,
  required bool granted,
  required bool shizukuReady,
}) {
  if (granted) return GrantPath.alreadyGranted;
  if (shizukuReady) return GrantPath.shizuku;
  return kind.opensSettingsPage
      ? GrantPath.settingsPage
      : GrantPath.systemDialog;
}

/// What the in-app privileged attempt reported back.
class InAppGrant {
  const InAppGrant({required this.granted, this.detail = ''});
  final bool granted;
  final String detail;
}

enum GrantOutcome { alreadyGranted, grantedInApp, refusedInApp, systemOpened }

class GrantResult {
  const GrantResult(this.outcome, {this.detail = ''});
  final GrantOutcome outcome;
  final String detail;
}

/// One tap on a grant row, end to end. The caller injects the device calls,
/// so the decision order is testable on the host.
Future<GrantResult> attemptGrant({
  required bool shizukuReady,
  required Future<bool> Function() readGranted,
  required Future<InAppGrant> Function() grantInApp,
  required Future<void> Function() openSystem,
}) async {
  if (await readGranted()) {
    return const GrantResult(GrantOutcome.alreadyGranted);
  }
  if (shizukuReady) {
    final attempt = await grantInApp();
    if (attempt.granted) {
      return const GrantResult(GrantOutcome.grantedInApp);
    }
    return GrantResult(GrantOutcome.refusedInApp, detail: attempt.detail);
  }
  await openSystem();
  return const GrantResult(GrantOutcome.systemOpened);
}

/// What the row owes the user after the system hand-off closes: on resume
/// from the Settings page, or when the runtime dialog's answer arrives.
enum ReturnVerdict { none, granted, stillMissing }

ReturnVerdict verdictOnReturn({PermKind? pending, required bool nowGranted}) {
  if (pending == null) return ReturnVerdict.none;
  return nowGranted ? ReturnVerdict.granted : ReturnVerdict.stillMissing;
}

/// Copy for the fallback sheet. Every row explains itself the same way:
/// what is off, the path to try by hand, the adb line that works.
class PermExplain {
  const PermExplain({
    required this.title,
    required this.body,
    required this.byHand,
    required this.adb,
  });

  final String title;
  final String body;
  final String byHand;
  final String adb;
}

PermExplain explainFor(PermKind kind, {String package = 'com.mobileagent'}) {
  final component = '$package/$package.A11yService';
  const refusedDialog =
      'The system dialog was refused or never appeared, and Android will not '
      're-ask on its own. Reset it from the app permission page below, or '
      'run the adb line from a connected computer.';
  return switch (kind) {
    PermKind.allFiles => PermExplain(
        title: 'All files access is still off',
        body: 'MIUI\'s All files page is broken for this: it shows its toggle '
            'as on while the permission is off, and tapping it writes a deny. '
            'With Shizuku running, the grant button fixes this in one tap. '
            'Otherwise run the adb line below.',
        byHand: 'No Settings page on MIUI accepts this toggle. On other ROMs: '
            'Settings > Apps > Special app access > All files access > '
            'Mobile Agent.',
        adb: 'adb shell appops set --uid $package MANAGE_EXTERNAL_STORAGE '
            'default && adb shell appops set $package '
            'MANAGE_EXTERNAL_STORAGE allow',
      ),
    PermKind.screenControl => PermExplain(
        title: 'Screen control is still off',
        body: 'Accessibility is switched on from MIUI\'s list of downloaded '
            'services. Open the path below, find Mobile Agent screen control '
            'and allow it; MIUI shows a rebind warning that must be '
            'confirmed.',
        byHand: 'Settings > Additional settings > Accessibility > Downloaded '
            'apps > Mobile Agent screen control',
        adb: 'adb shell settings put secure enabled_accessibility_services '
            '$component && adb shell settings put secure accessibility_enabled 1',
      ),
    PermKind.media => PermExplain(
        title: 'Photos and video is still off',
        body: refusedDialog,
        byHand:
            'Settings > Apps > Manage apps > Mobile Agent > App permissions',
        adb: 'adb shell pm grant $package android.permission.READ_MEDIA_IMAGES',
      ),
    PermKind.notifications => PermExplain(
        title: 'Notifications are still off',
        body: refusedDialog,
        byHand: 'Settings > Apps > Manage apps > Mobile Agent > Notifications',
        adb:
            'adb shell pm grant $package android.permission.POST_NOTIFICATIONS',
      ),
    PermKind.calendar => PermExplain(
        title: 'Calendar is still off',
        body: refusedDialog,
        byHand:
            'Settings > Apps > Manage apps > Mobile Agent > App permissions',
        adb: 'adb shell pm grant $package android.permission.READ_CALENDAR',
      ),
  };
}
