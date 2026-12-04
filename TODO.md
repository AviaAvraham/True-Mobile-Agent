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
- [ ] Opening and closing the chat menu triggers the keyboard. Bug.
- [ ] If possible, make model selection in Settings and model selection from the chat open the same menu.
- [ ] I've made changes to screen control. Test how they work and whether they're sufficiently fast and accurate.

## Finish numbered refs and ui_do

Code, tests and install are done; the run stopped at the Go weekly limit.

- [ ] Phone proofs on the Poco: the one-call 4-step batch through `ui_do`, and the stale-ref error.
  Broadcast prompts don't work on MIUI; use `tools/send-prompt.ps1`.
- [ ] Timing: median of 5 runs.
- [ ] Logcat check for the accessibility states.

## Verify on the phone

- [~] Pencil edit → send: replaces the message, marks it edited, drops later answers, runs again.
- [~] Queue injection: a message sent mid-run shows as a user bubble after the current tool batch.
- [~] Permission modes: a live verdict from the auto-mode classifier.
- [~] Overlay teardown on all four exits.
- [~] Self-abort: opening another chat doesn't cancel the run.
- [~] Stop/send control while a run is live.
- [~] `configure_agent`: `RuntimeConfig.write` copies the map before `addAll`.
- [~] Latency rule in the system prompt, plus `ui_find`, `ui_tap_text`, `tap_sequence`, `web_click_text`.
- [~] Per-area UI suite: 6 of 10 cases pass; the other 4 lose text inside Flutter modal sheets on
  MIUI (harness issue, not the app).

## Known issues

- [ ] Accessibility rebind churn: a 3–4 s destroy/bind cadence during the overlay case. Next step:
  log which call site toggles it (`refresh` vs `repairScreenControl`) at run start and stop.

## Later

- [ ] Calendar phase 2: OAuth (Google Cloud project, installed-app client, AppAuth) for writes,
  Gmail, Drive, GitHub. Tokens encrypted at rest, revocable, never shown to the model.
- [ ] Calendar writes through the permission-mode gate.
