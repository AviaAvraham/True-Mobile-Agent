# Automation and privileged shell: the plan

Two features, deliberately kept apart. Both live in this app; neither justifies a second APK.

## 1. Privileged shell (Shizuku / root / self-ADB)

Our accessibility path covers normal apps, but not system dialogs, some OEM screens, or anything
needing shell identity (`pm install`, `appops`, `settings put`, `uiautomator dump` at full fidelity,
`logcat`, `am force-stop`).

Three backends, in order of preference:

1. **Shizuku** (`moe.shizuku.privileged.api`) — a supported Binder API. If the user has Shizuku
   running (started once over ADB or root), we bind and run commands as the shell user.
   Costs: `dev.rikka.shizuku:api` + `:provider`, one provider entry, a runtime permission prompt.
   This is the stable option and the one to ship first.
2. **Root** — detect `su`; run commands through it. Simplest, but a minority of devices.
3. **Self-ADB** — the AndCode trick: `NsdManager` finds `_adb-tls-connect._tcp`, `adb pair` with the
   6-digit code, `adb connect localhost:<port>`, then `adb shell`. Works with no extra app and no
   root, but needs Wireless debugging left on, breaks on some OEM updates, and re-connects on a
   30 s loop. Ship it later, as a fallback, never as the default.

Contract: one `shell` tool that reports which backend answered, and a capability flag in
`device_info` (`shizuku`, `root`, `termux`). Refuse to pretend: no backend, no shell.

## 2. Routines (Tasker-shaped, agent-powered)

A routine is a trigger plus an agent prompt. Not a workflow editor — the model is the workflow.

```json
{
  "id": "morning",
  "name": "Morning brief",
  "trigger": { "type": "daily", "at": "07:00" },
  "prompt": "Check the weather and my calendar, summarise in 5 lines.",
  "enabled": true
}
```

**Triggers, phased:**
- Phase 1: daily time, interval, charger connected, boot, wifi network joined.
- Phase 2: notification from a chosen app (needs `NotificationListenerService`), screen unlocked,
  battery threshold.
- Phase 3: geofence (needs background location — the permission cost is why it is last).

**Actions:** run a prompt through the normal agent, run a Termux command, open a URL, post a
notification. All existing tools are available to the run, so "action" is just "ask the agent".

**The hard part is not the triggers, it is running the agent with the app closed.** Flutter's engine
lives in the activity; a routine firing at 07:00 needs either:
- a **cached headless FlutterEngine** in a foreground service (the real answer: `MobileAgentApp`
  keeps an engine in `FlutterEngineCache`, the service starts it, the agent runs, results go to a
  notification) — a few days of work and the main risk; or
- a **notification-first** model: the alarm posts "routine ready", tapping runs it. Cheap, honest,
  and good enough for v1 while the headless engine is built.

Start with notification-first, then headless.

**Interop now, cheap:** `PromptReceiver` already accepts

```
adb shell am broadcast -a com.mobileagent.RUN_PROMPT --es prompt "check the weather"
```

so Tasker, IFTTT, MacroDroid, Home Assistant or Shortcuts can drive us today, with all their
triggers, without us building a trigger engine. The reverse direction (we fire a Tasker task) is an
intent away when needed.

**Policy note:** background execution plus automation is legitimate, but Play review wants the
foreground service type declared, a user-visible notification while running, and no hidden
scheduling. We already do the first two.

## What ships first

1. Shizuku detection (done) → Shizuku `shell` backend (paused; see the note at the end).
2. Routines v1: daily/interval/charger/boot triggers, notification-first execution, storage in prefs,
   a Routines screen.
3. Headless engine for true background runs.

## Shipped so far

- **Routines v1**: `add_routine`, `list_routines`, `remove_routine` — daily prompts scheduled with
  `AlarmManager.setExactAndAllowWhileIdle` (inexact fallback without the exact-alarm permission).
  At the set time a notification appears; opening the app drains the stored prompt and runs it.
  Verified on device: alarm registered, fired on time, prompt stored, notification posted.
- **Macros**: `save_macro` / `run_macro` / `list_macros` / `delete_macro`. The engine records every
  tool call that succeeded during a run; `save_macro` writes that sequence to `macros.json`;
  `run_macro` replays it without the model deciding anything, stopping at the first failing step.
- **External prompts**: `PromptReceiver` accepts `com.mobileagent.RUN_PROMPT` with a `prompt` extra,
  stores it and posts a notification. Tasker, IFTTT, MacroDroid, Home Assistant or adb can drive the
  app today.

  ```
  adb shell am broadcast -n com.mobileagent/.PromptReceiver \
      -a com.mobileagent.RUN_PROMPT --es prompt 'check the weather'
  ```

  The component must be explicit: Android blocks implicit broadcasts to manifest receivers.

## Why self-ADB is paused

Wireless-debugging pairing (find `_adb-tls-connect._tcp`, `adb pair`, reconnect loop) buys shell
identity for a handful of cases accessibility cannot reach: system dialogs, some OEM screens,
`pm install`, `appops`. That is a lot of moving parts — ports change, pairing expires, OEM builds
break the loop — for a small slice of tasks. Accessibility plus Termux covers the rest.

Shizuku is the only version of this worth building: a supported Binder API, one permission prompt,
no pairing. It stays on the list for people who already run it; it is not a dependency for anyone
else.
