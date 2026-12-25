// Kotlin - agent/PermFlow.kt - Phase 4a port of lib/core/perm_flow.dart
//
// What a grant button does on a tap: re-read the real state first, then hand
// off to the system's own page or dialog, then explain the dead end with copy
// that names the path and the adb line. Pure; callers inject the device calls.
package com.mobileagent.agent

enum class PermKind(val label: String, val opensSettingsPage: Boolean) {
    ALL_FILES("All files access", true),
    SCREEN_CONTROL("Screen control", true),
    MEDIA("Photos and video", false),
    NOTIFICATIONS("Notifications", false),
    CALENDAR("Calendar (read-only)", false),
}

enum class GrantPath { ALREADY_GRANTED, SETTINGS_PAGE, SYSTEM_DIALOG }

/** The move for one tap: fresh state first (the row may be stale), then the
 * system's own page or dialog. */
fun decideGrantPath(kind: PermKind, granted: Boolean): GrantPath {
    if (granted) return GrantPath.ALREADY_GRANTED
    return if (kind.opensSettingsPage) GrantPath.SETTINGS_PAGE else GrantPath.SYSTEM_DIALOG
}

enum class GrantOutcome { ALREADY_GRANTED, SYSTEM_OPENED }

data class GrantResult(val outcome: GrantOutcome)

/** One tap on a grant row, end to end. The caller injects the device calls,
 * so the decision order is testable on the host. */
suspend fun attemptGrant(
    readGranted: suspend () -> Boolean,
    openSystem: suspend () -> Unit,
): GrantResult {
    if (readGranted()) return GrantResult(GrantOutcome.ALREADY_GRANTED)
    openSystem()
    return GrantResult(GrantOutcome.SYSTEM_OPENED)
}

/** What the row owes the user after the system hand-off closes: on resume
 * from the Settings page, or when the runtime dialog's answer arrives.
 * NONE also means "no verdict yet": the row keeps waiting. */
enum class ReturnVerdict { NONE, GRANTED, STILL_MISSING }

fun verdictOnReturn(pending: PermKind?, nowGranted: Boolean): ReturnVerdict {
    if (pending == null) return ReturnVerdict.NONE
    return if (nowGranted) ReturnVerdict.GRANTED else ReturnVerdict.STILL_MISSING
}

/**
 * The runtime dialog's own answer plus a fresh state read. The push is
 * only a hint, never the verdict: a "granted" push whose state has not
 * landed yet reports nothing, because MIUI answers its media dialog from
 * a gallery trip and the real grant can trail the push — the appop watch
 * and the resume stay armed instead of raising a premature explain
 * sheet. A denied push with a still-missing state ends in the sheet like
 * any other dead end.
 */
fun verdictOnDialogAnswer(pushGranted: Boolean, nowGranted: Boolean): ReturnVerdict {
    if (nowGranted) return ReturnVerdict.GRANTED
    return if (pushGranted) ReturnVerdict.NONE else ReturnVerdict.STILL_MISSING
}

/** Copy for the fallback sheet. Every row explains itself the same way:
 * what is off, the path to try by hand, the adb line that works. */
data class PermExplain(
    val title: String,
    val body: String,
    val byHand: String,
    val adb: String,
)

fun explainFor(kind: PermKind, packageName: String = "com.mobileagent"): PermExplain {
    val component = "$packageName/$packageName.A11yService"
    val refusedDialog =
        "The system dialog was refused or never appeared, and Android will not " +
            "re-ask on its own. Reset it from the app permission page below, or " +
            "run the adb line from a connected computer."
    return when (kind) {
        PermKind.ALL_FILES -> PermExplain(
            title = "All files access is still off",
            body = "MIUI's All files page is broken for this: it shows its toggle " +
                "as on while the permission is off, and tapping it writes a deny. " +
                "Run the adb line below.",
            byHand = "No Settings page on MIUI accepts this toggle. On other ROMs: " +
                "Settings > Apps > Special app access > All files access > " +
                "Mobile Agent.",
            adb = "adb shell appops set --uid $packageName MANAGE_EXTERNAL_STORAGE " +
                "default && adb shell appops set $packageName " +
                "MANAGE_EXTERNAL_STORAGE allow",
        )

        PermKind.SCREEN_CONTROL -> PermExplain(
            title = "Screen control is still off",
            body = "Accessibility is switched on from MIUI's list of downloaded " +
                "services. Open the path below, find Mobile Agent screen control " +
                "and allow it; MIUI shows a rebind warning that must be " +
                "confirmed.",
            byHand = "Settings > Additional settings > Accessibility > Downloaded " +
                "apps > Mobile Agent screen control",
            adb = "adb shell settings put secure enabled_accessibility_services " +
                "$component && adb shell settings put secure accessibility_enabled 1",
        )

        PermKind.MEDIA -> PermExplain(
            title = "Photos and video is still off",
            body = refusedDialog,
            byHand = "Settings > Apps > Manage apps > Mobile Agent > App permissions",
            adb = "adb shell pm grant $packageName android.permission.READ_MEDIA_IMAGES",
        )

        PermKind.NOTIFICATIONS -> PermExplain(
            title = "Notifications are still off",
            body = refusedDialog,
            byHand = "Settings > Apps > Manage apps > Mobile Agent > Notifications",
            adb = "adb shell pm grant $packageName android.permission.POST_NOTIFICATIONS",
        )

        PermKind.CALENDAR -> PermExplain(
            title = "Calendar is still off",
            body = refusedDialog,
            byHand = "Settings > Apps > Manage apps > Mobile Agent > App permissions",
            adb = "adb shell pm grant $packageName android.permission.READ_CALENDAR",
        )
    }
}

