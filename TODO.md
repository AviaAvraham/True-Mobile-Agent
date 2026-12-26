# TODO

Open work only. History, test counts, APK hashes and device evidence: `docs/worklog.md`.
Status: `[ ]` not started, `[~]` built and unit-tested but not yet verified on the phone.
When an item is done, delete it here and add the evidence to the work log.

## Bugs and open tasks

- [ ] Improve the UI aesthetics, both within the app itself and when the agent is controlling the screen.
- [ ] On the chat screen, remove items from the top-right corner: New Chat, and from the three-dot menu remove New Chat, existing chats (including the Chats submenu they open), Settings, and Usage.
- [ ] Move Usage directly to the top of Settings, making it immediately visible rather than hidden behind a button.
- [ ] Add an indicator showing token usage, and compact from a certain threshold onward.
- [ ] Speech-to-text is completely broken. Fix it.
  Last known state: the async rewrite reached Google's recogniser but never returned a transcript;
  the main phone's offline language pack was not downloaded.
- [ ] If possible, make model selection in Settings and model selection from the chat open the same menu.
- [ ] I've made changes to screen control. Test how they work and whether they're sufficiently fast and accurate.
- [ ] After a backgrounded command completes mid-run, the model may poll/wait
  instead of ending its turn (seen on Poco 2026-12-14, "still waiting for the
  background loop", step 9+). Make the `[background command] finished` note
  terminal ("final, do not wait for it") and/or teach the prompt.
- [ ] Verify the streamed-command preview on the main phone (needs Termux
  storage access there too, else the tail silently stays empty).

## Finish numbered refs and ui_do

Code, tests and install are done; the run stopped at the Go weekly limit.

- [ ] Phone proofs on the Poco: the one-call 4-step batch through `ui_do`, and the stale-ref error
  (now covered by `ScreenRefsTest` in the instrumentation suite).
- [ ] Timing: median of 5 runs.
- [ ] Logcat check for the accessibility states.

## Verify on the phone

- [x] Permission grant flow (2026-12-07, Poco 192.168.7.16): Settings → Permissions →
  All files → grant opens MIUI's All-files page (a dead end: from a revoked state the
  page renders its toggle on, and tapping it writes a UID-level deny while the package
  op stays default). Returning to the app now raises the explain sheet with the
  copyable `appops set --uid … default && appops set … allow` line; the row stays
  honest while the permission is off. The media row's runtime dialog closes its loop
  through the native answer push (row flipped to granted within 2 s of the answer).
  The adb lines in the explain sheets are the supported fallback.
- [~] Pencil edit → send: replaces the message, marks it edited, drops later answers, runs again.
- [~] Queue injection: a message sent mid-run shows as a user bubble after the current tool batch.
- [~] Permission modes: a live verdict from the auto-mode classifier.
- [~] Overlay teardown on all four exits.
- [~] Self-abort: opening another chat doesn't cancel the run.
- [~] Stop/send control while a run is live.
- [~] `configure_agent`: `RuntimeConfig.write` copies the map before `addAll`.
- [~] Latency rule in the system prompt, plus `ui_find`, `ui_tap_text`, `tap_sequence`, `web_click_text`.
- [~] Per-area UI suite: the PowerShell cases were replaced by the Kotlin instrumentation suite
  (41 tests, `docs/testing.md`).

## Known issues

- [ ] Accessibility rebind churn: a 3–4 s destroy/bind cadence during the overlay case. Next step:
  log which call site toggles it (`refresh` vs `repairScreenControl`) at run start and stop.

## Later

- [~] MCP OAuth sign-in built (guided Client ID setup + PKCE loopback sign-in, refresh
  tokens stored on-device, never shown to the model); needs one live proof with a real
  Google Cloud project.
- [ ] Calendar writes through the permission-mode gate.
- [ ] PR #38 review follow-ups: share one OkHttpClient from AppContainer (and replace the
  unstructured `CoroutineScope(Dispatchers.IO).launch` in `ioCancellable`); cancel the losing
  `detach.await()` coroutine in `ShellTools` after the race settles; move `effectiveSettings()`
  / `load()` / `refreshMemory()` disk reads off the main thread; switch `ModelSheet` list to
  `LazyColumn` for 300+ model providers; narrow `proguard-rules.pro` beyond
  `-keep class com.mobileagent.**`; harden `prepare-emulator.sh` (preserve other accessibility
  services, fail when permissions are missing).
- Self-update was deliberately removed (2026-12-09; it was never pushed). Installs go
  through Android Studio/adb. Don't re-add an update feed without a real release
  signing key — the old one signed with the debug key.
