# TODO — from the 2026-12-02 handoff

Source: the app's chat thread plus `Documents/mobile-agent-handoff-2026-12-02.md` (items 1–19 with
corrections at 09:15 and 10:20). Corrections override the numbered item they name.
Status: `[x]` verified on device, `[~]` built and unit-tested but not yet verified on the phone,
`[ ]` not started.
## Open

1. [x] **Free models**: the picker now lists chat-capable models only. `/models` also returns 3
   decision and 3 embedding models that cannot answer a completion; they are excluded. Counts are
   exact (`N of M · F free` in the header, per-section counts sum to N). Models that train on data
   (`go.training`) are shown with a TRAINS badge and a "needs allow training in Console privacy"
   subtitle, because this workspace gets a 400 for them until that setting is on. Verified against
   the live endpoint: `iceman-contributor-free` and `beam-contributor` are the only free ones, and
   both are training-gated here.
   **Console free models are deliberately not offered**: the Console `/v1/models` lists 70 entries
   including `deepseek-v4.1-flash-free`, `big-pickle`, `tidepool-alpha-free`, `seaglass-alpha-free`,
   `iceman-free`, `flint-40b-free`, `hy4-flash-free`, `mimo-v2.6-flash-free`,
   `nemotron-3.5-lightning-free`, `nemotron-3.5-super-vl-free`. A live call with this key returns
   429 `FreeUsageLimitError: Free models work in OpenCode` — they only run inside OpenCode, so a row
   here would be dead. Console paid models on the same key return 402 (no Console credits), while
   the Go endpoint answers 200. Settings now says this in one line.
2. [x] **Effort selector**: per-model reasoning effort, stored in `effortByModel` and sent as
   `reasoning_effort`; a provider that rejects it is retried once without it. The composer no longer
   carries it: the model sheet prints the level as trailing text only on models that advertise one,
   and tapping that text opens an anchored Max / High / Low / Default menu (Default clears the
   override). See the 2026-12-03 section.
3. [x] **Thinking collapses, tools stay**: reasoning now arrives on its own channel
   (`reasoning_content`), streams into one collapsed `thinking` block per turn; tool calls stay
   individual rows. No `agent` label.
4. [x] **Orange selection bar**: the selected model row is a clipped `Material` inside the list
   viewport instead of `selectedTileColor`, so nothing paints outside the list.
5. [~] **Spec-driven tests**: `tools/ui-tests.ps1` drives the real UI over adb with assertions
   written from the requirements. Unit tests cover settings, path safety, permissions and schemas.
6. [~] **Pencil edit** on user messages: fills the composer, sending replaces that message, marks it
   `edited`, drops the answers that followed and runs again. Replies get copy only — no pencil, they
   are not editable history. The action row now sits at the end of the message: under the bubble or
   markdown body, right-aligned, and omitted entirely when there is nothing to show.
7. [x] **"+" attachment picker**: Camera / Photos / Files / Location, as an anchored popup over the
   keyboard (`showMenu`), not a bottom sheet. Files go through the system document picker
   (`pickFile` in the bridge); images attach, other files land in the composer as a path. Location
   asks for the runtime permission, takes one fix through `current_location` and inserts
   `Location: <lat>, <lon>` plus a maps link.
8. [~] **Permission modes**: manual / auto / unrestricted, in the composer menu and in Settings.
   Applied to `run_command`, file writes, deletes and moves. Auto calls `glm-5.3-flash` as a
   SAFE/RISKY classifier with a 12 s cap and a regex fallback; verdicts are cached per command. The
   agent cannot change the mode.
9. [x] **Self test** now covers file write+read, `ui_find`, web DOM, permission mode and (in auto) a
   live classifier verdict, in addition to the old plumbing checks.
10. [x] **Overlay lifecycle**: the pill/frame/stop square appear only when the agent actually touches
    the screen (tap, swipe, type, read, app launch) — a chat-only answer shows no overlay. The
    overlay is replayed after a MIUI rebind and torn down on stop (gone 346 ms after the tap).
    Replaces the earlier arm-at-run-start behaviour, which painted the frame for plain replies.
11. [~] **Self-abort**: opening another chat no longer cancels the run; the run keeps its own thread.
12. [~] **Drawer drag**: Flutter's native `DrawerController` now owns a screen-wide drag region,
    so the drawer follows every horizontal update and snaps open/closed by distance or velocity.
    The old release-only 250 px/s fling recogniser is gone. Vertical drags still scroll, taps still
    work, and a left drag on the open drawer closes it. See the six-bug section below for evidence.
13. [~] **Stop/queue/send**: one 54dp primary control at the right edge (OpenCode style) — stop
    square while a run owns an empty field, send/queue arrow otherwise, accent for send and ink for
    stop. Queue injection as a bubble is covered by item 16.
14. [x] **"+" at the leading edge** of the composer; it reads ✕ while its popup is open.
15. [~] **configure_agent**: `RuntimeConfig.write` copies the map before `addAll`.
16. [~] **Queue injection**: a message sent during a run is delivered after the current tool batch,
    before the next model request, as a normal user bubble; X still discards it.
17. [x] **Calendar, phase 1**: `CalendarContract.Instances`, read-only, `calendar_upcoming` /
    `calendar_search`, `READ_CALENDAR` requested from Settings. No OAuth.
    - [ ] phase 2: OAuth (Google Cloud project, installed-app client, AppAuth) for writes, Gmail,
      Drive, GitHub. Tokens encrypted at rest, revocable, never shown to the model.
    - [ ] calendar writes through the same permission-mode gate.
18. [~] **Latency rule** in the system prompt: first call acts, two exploratory calls max, no
    re-reading known state, no announcing. Plus `ui_find`, `ui_tap_text`, `tap_sequence`,
    `web_click_text` so a step is one call instead of dump-then-reason.
19. [x] **Jump-to-bottom**: floating `latest` pill above the composer, only when scrolled away and
    the transcript is long.

## Screen speed (asked 2026-12-02, revised)

The cost was never the tap, it was the model turn between taps. The fix keeps the model out of
the loop:
- `ui_do(steps)` runs a JSON step list entirely in the accessibility service — tapText, scrollTo,
  waitFor, type, tap, swipe, press, sleep, find — stops at the first miss, returns a per-step trace
  with milliseconds. One model turn for a whole flow.
- `ui_scroll_to(text)` swipes until a label exists (~160 ms settle per screen) and returns its
  bounds; `ui_wait_for(text)` polls the tree every 150 ms after an action; `ui_hash` gives a
  revision of the visible tree so "did anything change" needs no dump.
- `screen_ui`, `ui_find`, `ui_tap_text`, `ui_hash` remain for the look-first cases.
- The composer's effort setting matters too: `high`/`max` add reasoning seconds to every turn.
  Default (`auto`) is the fast setting; the picker stores it per model.
- Settings → Screen loop → Measure times a find+swipe+find sequence in the bridge and shows the
  round trip. Purely local, no model call.
- OCR rejected: Android's accessibility tree already carries text and bounds, and it is what taps
  use. An OCR pass would be slower than the tree, cannot tap, and only helps canvas/game screens
  that expose no text at all. If that case shows up, add a tree-empty fallback then, not a second
  text source now.

## Loop detection (asked 2026-12-02)
Run-wide, not per batch:
- identical call + identical arguments: nudge at 3, stop at 6;
- identical call returning byte-identical output: nudge at 2, stop at 4;
- `screen_ui`/`screenshot` unchanged across reads: nudge at 2, stop at 4;
- A-B-A-B or A-B-C-A-B-C oscillation: nudge, stop after three warnings.
Nudges are injected as system messages after the tool batch (never between an assistant tool_calls
message and its results), the queued user message is injected first, and every stop names the exact
loop.

## User-reported bugs (2 Dec, while away)

- **Overlay on send**: fixed. Nothing touches the screen for a plain answer, so no frame/pill; the
  marker appears on the first tap/swipe/read/launch. Verified on the device mid-run.
- **Composer autocompletes to a phone number**: fixed. The field was a single-line text input, so
  the IME offered phone numbers and contact completions. It is now
  `keyboardType: multiline`, `textInputAction: newline`, `autofillHints: []`; send is the button
  (Enter inserts a line break).
- **Not enough test coverage**: raised to 151 host tests, including a new `test/llm_wire_test.dart`
  for request shape (`reasoning_effort` sent only when configured, retry without it on a 400 that
  names it), the 402 message, `/models` parsing (chat/free/training/effort levels, non-chat
  exclusion) and the reasoning channel of the stream accumulator.

## Verification on the phone (old device, 192.168.7.16:41027)

Verified 2026-12-02: install + calendar grant; `self_test` 11/11; `calendar_upcoming` returned 59
events; model sheet shows `29 of 29 · 2 free`, chat-only rows, TRAINS badges, search field clear of
the nav bar, effort chips persisting to the composer (`high`); Free filter reports exactly 2 rows and
its header agrees; `+` offers Camera / Gallery / Files; jump-to-bottom pill; collapsed `thinking`
block; permission sheet opens and persists "Permissions: Auto".

Black-box suite (`tools/ui-tests.ps1`, old phone, first layout): **8/8, exit 0** — Composer,
MessageActions, SessionsDrawer, ModelSheet, OverlayLifecycle, Queue, JumpToBottom, AttachPicker.

## Tests

Two layers, both in the repo:

- `test/` - 180 Dart tests, host-only, no device:
  `core_test.dart` (wire format, paths, config, settings),
  `safety_test.dart` (dangerous commands, permission gate decisions, config cannot raise the gate,
  storage guards), `tools_test.dart` (file tools, `ui_do` validation, html, run_command gating,
  macros, routines, memory), `persistence_test.dart` (settings migration, RuntimeConfig, ThreadStore
  pruning, memory, thread serialization), `widgets_test.dart` (message actions row at the end of the
  message, copy-only replies, thinking collapse, edited label, ToolRow, chips), `composer_test.dart`
  (attach, permission chip, effort popover, composer-at-rest card), `llm_wire_test.dart` (request
  shaping and /models parsing), `drawer_drag_test.dart` (drawer opens on a fling from anywhere,
  vertical scroll keeps priority, taps are not swallowed), `agent_loop_test.dart` +
  `support/fake_llm.dart` (an in-process OpenAI-compatible server: loop guards, fallback, context
  trimming, queue injection, confirm gate).
- `tools/ui-cases/*.case.ps1` + `tools/ui-suite.ps1` — ten black-box device cases, one per
  requirement area, assertions derived from the spec, every tap derived from a dump. Run:
  `.\tools\ui-suite.ps1 -Serial <device>`; `-Filter 'models,drawer'`.

Measured: Settings → Screen loop → Measure reports **4 steps · 504 ms in the bridge · 518 ms round
trip** for a find + swipe + find sequence.

Per-area suite state: 6 of 10 cases pass on the old phone; the other four reach their feature but
their dump locators lose text inside Flutter modal sheets on this MIUI build (bounds present, labels
gone). Harness limitation, not an app defect — the monolithic suite still passes 8/8.

Defects the tests found and fixed: duplicate chats in the drawer when `.json` was listed before
`.meta`; popup menu rows reaching the accessibility tree with no text (five blank TalkBack buttons);
permission rows not announcing their state; the model chip and composer buttons exposing no label;
`resolvePath` producing `/C:/...` on a Windows host.

Rebind churn: unresolved. A clean probe (12 drawer open/close cycles) produced no `fixAccessibility`
call and no `A11yService` destroy, reads were `enabled=true connected=true`. The test agent still saw
a 3–4 s destroy/bind cadence during the overlay case on the same build, so something app-driven may
still toggle in that flow; it no longer breaks the overlay (the `runActive` replay covers the gap).
Next lead: log which call site toggles (`refresh` vs `repairScreenControl`) during a run start/stop.

Still to exercise on the phone: pencil edit → send, queue injection as a visible bubble, auto
classifier verdict, overlay teardown on all four exits.

## Composer aligned with the OpenCode app (2026-12-03)

Reference: the three OpenCode Android shots (composer, model sheet, effort popover). The composer is
now a single row: `+` (? while its popup is up) | `Manual ?` | model chip | spacer | 54dp send/stop.

- **Attach** is an anchored `showMenu` beside the button, over the keyboard, instead of a bottom
  sheet. Camera / Photos / Files / Location. Location uses the new `current_location` bridge method:
  `LocationManager`, asks for the runtime permission itself and waits up to 7 s for one fix, falls
  back to a last-known position under 60 s old, and the composer receives
  `Location: <lat>, <lon>` plus `https://maps.google.com/?q=<lat>,<lon>`. `ACCESS_FINE/COARSE_LOCATION`
  are in the manifest and `tools/grant-permissions.ps1` grants them.
- **Permission mode** moved into the composer as `PermissionChip` (current mode + caret). It opens
  the existing `_showPermissions` sheet, which is also still on the overflow menu: one sheet, one
  behaviour.
- **Effort** left the composer. The model sheet prints trailing effort text only when the model's
  `/models` entry advertises levels; tapping it opens an anchored radio menu, Max / High / Low /
  Default, ticked on the stored value, and Default removes that model's override. The provider/id
  subtitle appears only on the selected row. `EffortChip` stays as a reusable control (still tested).
- The composer TextField was not touched: plain, no keyboardType/textInputAction/autofill overrides.

Tests: **165** host tests, all passing (`flutter analyze` clean). New `test/composer_test.dart` (+12):
attach label +/? and busy spinner, permission chip per mode, location snippet shape, trailing effort
only on effort-capable rows, selected-only subtitle, popover pick / Default clearing / dismissal,
Max-above-Low order, `Settings.withEffort` per-model storage.

Build/install (measured): `flutter build apk --debug --target-platform android-arm64` ->
92,169,292 bytes (34.8 s first build, 18.8 s incremental), copied to `dist\mobile-agent-debug.apk`,
SHA-256 `6905a397d59936659f016f89fb3a50b1d2026e8d826e87e5eb30aeee2ead778d`. Installed and
re-granted on both devices, and the installed `base.apk` hash equals dist on both:
- `192.168.7.4:5555` (main phone): live checks — Max/High/Low/Default order, `High` persisted on the
  row, `Default` cleared it, Location wrote real coordinates (32.44371, 34.92846) with the maps link,
  no RenderFlex overflow in logcat.
- `192.168.7.16:41027` (Poco X3 Pro): Attach / Permission mode / Model / Send all present in the
  composer row, no overflow.

`build\` deleted after copying the APK (5.2 GB free afterwards).

## Composer at rest, dictation, model rows without stars (2026-12-03)

Reference: `target-empty-composer-1.jpg` — one rounded outlined card holding
`+ | Message | mic | send square`.

- **Composer** (`lib/ui/chat_screen.dart`): the card is now a public `ComposerCard`
  (controller-driven `ValueListenableBuilder`, so it also reacts without the screen). Empty row is
  exactly the reference, one line, vertically centred: `AttachButton` (+ / ✕ while its popup is
  open), `Expanded(TextField)`, `MicButton`, `SendButton`. The field is still plain: `minLines 1`,
  `maxLines 5`, hint `Message`, no `keyboardType` / `textInputAction` / autofill / suggestion
  overrides (only the existing `textCapitalization`).
- **Chips hidden at rest**: `PermissionChip` and the model chip live in a second row that only
  exists while `text.trim().isNotEmpty`; typing reveals them, clearing removes them, and send is
  enabled from the first character. Attachments alone also enable send.
- **Send square restored**: 46dp, radius 16, light neutral fill `#E7E9EF` with a `kInk` up arrow
  (~9:1). `kPanelHi` was rejected here: on this dark card a dark glyph measured 1.2:1 (invisible),
  so the fill is the reference's light-grey role rather than the constant. Disabled = the same fill
  at 34% with a 55% ink arrow; during a run with an empty field it becomes `kDangerSoft` /
  `kDanger` with the existing stop wiring. The 54dp accent/black square is gone.
- **Dictation**: `Device.listen()` → bridge method `speech` → Kotlin `SpeechRecognizer`
  (`DeviceBridge.speech`, added to `blockingMethods`). It asks for `RECORD_AUDIO` itself (new
  permission in the manifest and in `tools/grant-permissions.ps1`), creates the recogniser on the
  main looper, shows "Listening…" and collects the best transcript, then returns it. The composer
  inserts it at the caret (`_insertAtCursor`, replaces the selection). `MicButton` shows a spinner
  while the call is in flight. Any failure — refused permission, no service, no speech, timeout —
  throws, and the composer only shows `Could not dictate: …` without touching the text.
- **Model sheet** (`lib/ui/model_sheet.dart`): the favourite star `IconButton` and the trailing
  circled tick are gone from `ModelRow` (its `favorite` / `onFavorite` params were removed), so the
  trailing slot is the effort text or nothing. The Favourites section went with its only control:
  sections are Recent + provider. Stored `favoriteModels` is untouched — no migration, no deletion;
  it is simply no longer surfaced.

Tests: **180** host tests, all passing (`flutter analyze` clean). This change added five composer-card
tests in `test/composer_test.dart` (165 -> 170): empty row is +/field/mic/send with no chips and no
send action, typing
reveals the chips and enables send, clearing hides them again, a live run with an empty field shows
and fires the stop square, and a model row carries neither star nor tick (only the effort text).
The plain-field constraints are asserted in the first of them (`Message`, 1/5 lines, null
`textInputAction`, empty `autofillHints`, default `autocorrect`/`enableSuggestions`). The other ten
come from the concurrent drawer-drag work (`test/drawer_drag_test.dart` and new `widgets_test.dart`
cases) that landed in the same tree.

Build/install (measured): `flutter build apk --debug --target-platform android-arm64` (18 s
incremental), copied to `dist\mobile-agent-debug.apk`, 77,434,659 bytes, SHA-256
`D0D94751520A0D1130693C5362F958BAF27D7BDB8791D97832A39D3FE8F320AD`. Installed on the old phone
`192.168.7.16:41027` and verified there: `tools/grant-permissions.ps1 -Serial 192.168.7.16:41027`
(all files granted, a11y enabled and bound), and the pulled `base.apk` hash equals `dist`
(`D0D94751…F320AD`). The main phone `192.168.7.4:5555` was offline for the final pass and was
skipped: same APK had been installed and hash-verified there before it dropped, no further install
or verification was attempted. `build\` deleted after copying (5.1 GB free).

Device notes: the at-rest composer was checked on the main phone — `+`, `Message`, mic and the send
square on one line inside the outlined card, no chips; typing "hello" revealed `Auto` + the model
chip underneath and enabled send. Both phones expose Google's recognition service
(`com.google.android.as/…AiAiSpeechRecognitionService` as default), but the main phone's offline
language pack is not downloaded: the first `SpeechRecognizer` session makes the system offer the
model download (`…languagepack.ui.DownloadActivity`). With speech services absent the call throws
and only the snackbar appears.

## Focus-driven composer state, send colours, typing layout, pretty names (2026-12-03)

Four changes, all in the composer and the model labels:

- **Extended state follows focus** (`lib/ui/chat_screen.dart`): `ComposerCard` listens to the
  existing `_focus` node (`ListenableBuilder` around the controller-driven
  `ValueListenableBuilder`, so the card still reacts without the screen). The permission and model
  chips appear when `hasText || _focus.hasFocus`: keyboard up counts before the first keystroke,
  and unfocus with an empty field hides them again. Focused but empty keeps the one-line reference
  row with the chips appearing underneath it.
- **Enabled send = accent** (`lib/ui/chat_screen.dart`): with something to send the square fills
  with `kAccent` and the glyph becomes the near-black `Color(0xFF170C03)` (the app's
  text-on-accent convention, same as the provider chips in Settings). Disabled/empty stays the
  dimmed light neutral (`SendButton.fill` #E7E9EF at 34% with the 55% ink arrow) — note the spec
  called this fill `kPanelHi`, but literal `kPanelHi` (#1B1E24) is the dark panel colour already
  rejected for this button for contrast; the light neutral is what ships. Stop state (run live,
  empty field) untouched. Size 46 / radius 16 untouched.
- **Controls drop below once typing starts** (`lib/ui/chat_screen.dart`): with text the field owns
  its own lines (1→5, full card width), then the chips, then a controls row pinned to the bottom of
  the card — `+` left, spacer, mic, send. The text never flows inline with the controls. The
  `TextField` stays plain: no keyboardType / textInputAction / autofill / suggestion overrides,
  hint exactly `Message`.
- **Pretty model names everywhere user-facing**: new `modelDisplayName(catalog, id)` in
  `lib/core/models.dart` (provider's `/models` name, id only as the last-resort fallback for
  custom/unknown ids). Call sites: the app-bar subtitle and the composer `ModelChip` (was raw id);
  `ModelRow`'s selected-row subtitle in `lib/ui/model_sheet.dart` now prints the provider display
  name ("OpenCode Go" via `ProviderPreset.label`, training rows append the allow-training warning)
  instead of the id; the Settings test-connection snackbar and the Settings model picker list show
  `ModelInfo.label` (picker taps still return the raw id to the Model field; search matches both
  name and id). Queue bubbles, tool rows and the permission sheet print no ids and were left alone;
  all id *lookups* (selection, recents, effort overrides) are untouched.

Tests: **186** host tests, all passing (`flutter analyze` clean). Seven new/updated in
`test/composer_test.dart`: focus reveals chips + row intact / unfocus hides, enabled-send-accent
vs empty-neutral (resolved `IconButton` style colours, plus pinned 46dp / radius 16), typing pins
+ mic send on one row below the full-width field with chips between, pretty-name chip never prints
the raw id, provider subtitle + training-row warning tests, and a `modelDisplayName` unit test.
The old "provider/id subtitle" test became the provider-subtitle test.

Build/install (measured): `flutter build apk --debug --target-platform android-arm64` (48.9 s),
copied to `dist\mobile-agent-debug.apk`, 77,438,227 bytes, SHA-256
`5279F085CC82DB55E21648F78A275E9C5C27B26A9F37B0C4D7B6AE535586686E`. Installed on
`192.168.7.16:41027` (Poco X3 Pro) with `tools/grant-permissions.ps1 -Serial <device>` re-run
(all files granted, a11y enabled and bound), and the on-device `base.apk` sha256 equals dist.
**The main phone `192.168.7.4:5555` was skipped this round — it went offline mid-job** (still
visible to adb but out of scope per the scope change; no install, no grant, no hash there).
`build\` deleted after copying (4.1 GB free).

## Message actions + drawer drag (2026-12-03)

- **Action rows moved to the end of the message** (`lib/ui/widgets.dart`, `MessageView`): the
  user row (edited label, pencil, copy) sits just under the bubble, aligned to its trailing edge;
  the assistant row sits under the markdown body, right-aligned. Rows are omitted entirely when
  there is nothing to show, so image-only messages have no gap. Same subtle look: 14 px icons,
  4 px padding, `kDim`.
- **Replies are copy-only**: the pencil is gone from assistant messages, `_startEdit` no longer has
  a reply branch, and the call site in `chat_screen.dart` passes `onEdit` only when
  `message.role == Role.user`.
- **Drawer drag** (`lib/ui/chat_screen.dart`): replaced the 64dp left-edge anchor with a
  `DrawerDragSurface` wrapping the body column - a rightward fling faster than 250 px/s starting
  anywhere on the chat surface opens the drawer. It registers only an `onHorizontalDragEnd`, so
  vertical drags still win the arena for the transcript scroll, and taps on message actions and the
  composer are never claimed. A leftward fling on the open drawer still closes it through Flutter's
  own drawer gesture. `grep -r HorizontalDrag lib` confirms this is the only horizontal-drag
  handler in the app.
- Tests: **180** host tests, all green (`flutter analyze` clean). New `test/drawer_drag_test.dart`
  (+6): mid-surface and left-edge flings both open, leftward does nothing, slow drags stay under the
  threshold, a vertical fling scrolls without opening, taps pass through. `test/widgets_test.dart`
  updated: assistant copy-only, action-row geometry (action row centre below the body centre,
  compared with `getCenter()`), image-only row omission.
- Build/install (measured): `flutter build apk --debug --target-platform android-arm64` ->
  77,434,611 bytes (53.5 s), copied to `dist\mobile-agent-debug.apk`, SHA-256
  `CE2340FED7BEE0D9A6163483628FCC0A3E7141CA6670738F9A52B5461B118BDD`.
- Installed on the old phone `192.168.7.16:41027` only - the main phone `192.168.7.4:5555` was
  reported going offline and was skipped by scope decision. Grant script re-run there (all files
  granted, a11y enabled and bound); the installed `base.apk` hash equals `dist` exactly.
- `build\` deleted after copying (4.0 GB free).

## Six reported interaction bugs (2026-12-03)

1. [x] **First character closed the keyboard** (`lib/ui/chat_screen.dart`): `ComposerCard` used two
   layouts and re-parented the `TextField` as soon as text appeared. The field now has one stable
   slot above one controls row for the whole session. Host test `first character keeps the field
   element and focus node alive` asserts identical field/EditableText elements and focus node, with
   focus retained. On `192.168.7.4:5555`, `mInputShown=true` before and after entering the first
   letter; screenshots are in `%TEMP%\opencode\mobile-agent-verification\main-keyboard-*.png`.
2. [x] **Permission/model chips were not aligned with + and send** (same file): the single bottom
   row is now `+ · permission · model · spacer · mic · send`; chips are present when focused or
   non-empty. Host test `+ both chips mic and send share one row below the field` checks centres
   and order. The device dump put every control's centre at y=1536.5 after typing.
3. [~] **Dictation** (`DeviceBridge.kt`, `MainActivity.kt`): removed the recognition latch and the
   worker-thread result wait. A session now owns the pending `MethodChannel.Result`; permission,
   recognition and handler callbacks complete it, and timeout cancels/destroys the recogniser.
   The suspected main-thread deadlock was not literally present in this snapshot (the old call ran
   on `agent-bridge`), but the blocking lifecycle is gone. Device logcat showed
   `speech request timeoutMs=15000`, `ready for speech`, and `speech began`, proving the async call
   reached Google's service. No spoken transcript was obtained in this unattended pass: after 15 s
   the exact result was `Speech recognition timed out. Nothing was heard.` The attempted device
   audio fixture could not play (`tinyplay: cannot open device 0 for card 0`). This item is not
   marked transcript-verified.
4. [x] **Drawer only reacted after a fast fling** (`lib/ui/chat_screen.dart`): the custom end-only
   recogniser was removed. `Scaffold.drawerEdgeDragWidth` is now the screen width, letting Flutter's
   native `DrawerController` track each update and settle by distance/velocity. Eight drawer tests
   cover slow tracking, distance opening, flings, vertical scroll, taps and left-close. A real 1.2 s
   mid-surface drag showed a partially opened drawer at 500 ms and fully open on release; a left
   drag closed it.
5. [x] **Could not scroll up while thinking** (`lib/ui/chat_screen.dart`): `_scrollToEnd()` is no
   longer called from `build()`. `AutoFollowScroll` reacts only to conversation changes or an
   increased content revision, and an upward user drag disables follow immediately. During a live
   `Stop run`/`thinking` state, a drag moved the transcript and the `latest` pill appeared.
6. [x] **Streaming/near-bottom snapping** (same file): follow uses a 32 px end threshold, not 180 px;
   unrelated rebuilds do nothing, and follow rearms only after returning to the end. Host tests in
   `test/auto_follow_test.dart` cover streamed tokens while reading, the former 32–180 px snap zone,
   and rearming. Two device frames 700 ms apart while the run continued had zero pixel differences
   throughout the transcript (`ImageChops` bbox `None`); only the thinking spinner changed.

Tests: **192 host tests, all passing; `flutter analyze` clean.** Final APK:
`dist\mobile-agent-debug.apk`, 77,509,892 bytes, SHA-256
`F3BACBB0C76AC6D2557D948C1E91875C1520B666D36CC75CC3B8F383D83B6B82`.
Installed on `192.168.7.4:5555`, grant script re-run (all files granted, a11y enabled and bound),
and its installed `base.apk` SHA-256 matches dist exactly. `build\` was deleted after copying.

Device limitation: `192.168.7.16:41027` repeatedly refused adb connections (also the previously
used ports), so its mandatory install, grant, hash check and live checks remain blocked. The checks
above were run on the responding `192.168.7.4:5555`; no Poco success is claimed.

## One collapsible turn summary (2026-12-03)

Replaces the per-call transcript spam — one `ToolRow` per call plus one `thinking` block per
assistant message — with a single collapsible summary per assistant turn.

- **Grouping** (`lib/ui/widgets.dart`): `splitTranscript` walks the message list and emits either a
  user bubble or a `TurnGroup` holding every assistant + tool message between two user messages
  (group id = the turn's first message, stable while the turn grows). `chat_screen.dart` renders the
  list from those entries; `transcriptContentSize`, auto-follow, the composer, model sheet, drawer
  and the bridge are untouched. `MessageView` keeps user/assistant rendering; `ToolRow` and
  `_ThinkingBlock` are gone, replaced by `TurnSummary`.
- **Header**: `Used 12 tools, 8 commands, 2 thoughts`, 13 px `kDim` with the numbers in `kText`,
  sentence case, zero categories dropped, singulars correct (`1 command`, `1 thought`), trailing
  chevron, whole 28 px row tappable. Counts by kind: `tools` = non-shell calls, `commands` =
  `run_command`, `thoughts` = reasoning blocks. Nothing is called a "tool" that is not one; a
  turn with three shell calls and two reasoning blocks reads `Used 3 commands, 2 thoughts`.
- **Panel** (expanded): one inset container — radius 14, `kPanel`, 14 px horizontal gutters, 8 px
  vertical padding, no dividers. Rows 32 px, single line: 16 px glyph in `kDim` (`build_outlined` /
  `terminal` / `psychology_outlined` — Material has no brain glyph), 10 px gap, medium-weight kind
  label, then a 12 px mono preview (command line / tool name + one-line args / first line of
  reasoning) pre-truncated at a fixed 64-character budget with pixel ellipsis as backup, so the
  ellipsis column lines up. Subagents do not exist in this app; nothing renders for them.
- **Live**: while tools run the header reads `Running · 1 command` with a spinner where `Used`
  sits, the panel stays open and the active row's glyph becomes the spinner. The first answer token
  collapses the panel for the rest of the turn; finished or historical turns start collapsed.
  Expanded/collapsed is remembered per group id in a process-wide map, so it survives rebuilds,
  list reshuffles and remounts, and two turns never share state.
- **Failures**: a failed call keeps its row, glyph and label turn `kDanger`, the label gains
  `failed`, and the header appends `· 1 failed` so collapsing never hides a failure.
- **Detail**: tapping a row opens its full output in place — the lifted `ToolOutputBlock` (the old
  ToolRow expanded rendering, now capped at ~40% of screen height and scrolling inside), reused by
  every row; thoughts show their full reasoning with no args line. The answer text, images, usage
  line and streaming cursor render exactly as before through the shared `_AssistantBody`.
- **Accessibility**: the header exposes one button labelled
  `Used 1 tool, 1 command, 1 thought, collapsed` (state word flips on tap), rows are buttons labelled
  `Command: sleep 8`, both wired with `onTap` so TalkBack activates them.

Tests: **205 host tests, all passing (`flutter analyze` clean; was 192).** New
`test/turn_summary_test.dart` (+16): header line counts by kind, zero-drop, singulars, failed
suffix and `Running` prefix; `splitTranscript` grouping; the fixed preview budget; widget coverage
of all three kinds with their icons, live `Running` header with two spinners, collapse on the first
answer token (and staying collapsed after the run), per-group-id persistence across unmount/remount,
one-line rows at 220 px with no overflow, row detail reusing `ToolOutputBlock`, the thought detail
without args, the failed row's danger label, and the semantics buttons. `test/widgets_test.dart`
dropped the three `ToolRow` cases and the thinking-block case (superseded), and gained a
MessageView-does-not-render-reasoning case.

Build/install (measured): `flutter build apk --debug --target-platform android-arm64` (64.9 s),
copied to `dist\mobile-agent-debug.apk`, 77,451,779 bytes, SHA-256
`CF5F85AB801E72BCD63DE993B4FDC63CBAC17D076AFA6A8D00C071C83B534752`. Installed on both phones
(`192.168.7.4:5555`, `192.168.7.16:38869`) with `tools/grant-permissions.ps1 -Serial <device>`
re-run on each; the installed `base.apk` SHA-256 equals dist on both. `build\` deleted after
copying (1.6 GB free).

Verified live on the Poco (`192.168.7.16:38869`, forced portrait for the captures, restored after):
- A stored failed shell turn rendered `Used 1 command, 1 thought · 1 failed, collapsed`; expanding it
  showed the 32 dp rows — a `Thought` row with a 64-char ellipsized preview and a red
  `Command failed` row — over a `kPanel` (20,22,26) panel; the failed glyph measured `kDanger`
  (730 red pixels), the thought glyph `kDim` (489 samples). Tapping again collapsed it.
- A fresh run (`list_dir` + `echo`) finished as `Used 1 tool, 1 command, collapsed`; a second
  ("think step by step" + `list_dir` + `echo`) finished as `Used 1 tool, 1 command, 1 thought,
  collapsed` — all three categories in one header from a real model turn.
- Mid-run capture during `run_command sleep 8`: header `Running · 1 command, expanded`, panel open,
  the active row's glyph a spinner (this phone's runtime accent is green via `agent-config.json`,
  40 arc pixels), status line `run command`; on completion the header flipped to
  `Used 1 command, collapsed` and the answer appeared below it. Tapping the header, then the
  `Command: sleep 8` row, opened the detail mono block (background sampled `kInk` 10,11,13 against
  the `kPanel` panel).
- The permission-gate dialog (`Run in Termux?`) still interrupted `run_command` twice in Manual
  mode and was allowed manually both times; no overlay or scroll regressions appeared during the
  runs.

## Usage screen + turn-header token totals (2026-12-03)

- **Quota model and fetch** (`lib/core/usage.dart`): `GoUsage` (rolling / weekly / monthly
  percent, reset instant, status) parsed from `GET https://opencode.ai/inference/go/v1/usage`.
  The endpoint is derived from the chat base (`…/openai/v1` -> `…/v1/usage`) and reuses
  `Settings.effectiveApiKey` — nothing is hardcoded. The fetch fails soft: 10 s timeout, non-200,
  bad JSON and socket errors all return a one-line reason, never an exception. A 60 s process
  cache (keyed on base + key) means reopening the screen does not re-hit the endpoint;
  pull-to-refresh passes `force`.
- **Usage screen** (`lib/ui/usage_screen.dart`): reachable from the chat overflow menu
  (`Usage`) and from Settings next to the provider row (`Usage` beside `Test`). Three rows —
  `Rolling`, `Weekly`, `Monthly` — each with a right-aligned percent, a 6 px rounded track
  (`kPanelHi` track, accent fill) and a `kDim` mono 11 subtitle: `resets in 27m` under an hour,
  `resets in 6h` under a day, `resets Mon 07 Dec` beyond. Fill (and the percent text) flips to
  `kDanger` at 75% and above. Pull-to-refresh plus an `Updated HH:mm` line; a failed refresh
  keeps the last data and adds the reason. Non-opencode providers get one explanation line and
  no bars — zeros are never invented.
- **Turn-header tokens** (`lib/ui/widgets.dart`): `TurnSummary`'s header appends
  `· 4.2k in / 900 out` — the sum of the turn's assistant messages — whenever any response
  carried usage; `formatTokens` compacts (`999`, `4.2k`, `1.3M`). The segment is omitted
  entirely without usage data. The per-message usage line under answers (Settings → show usage)
  is untouched: it shows per-response detail, the header the turn total — no duplicated
  totals.
- No cost/currency figures anywhere: the provider's `/models` payload has no reliable pricing.

Tests: **222 host tests, all passing (`flutter analyze` clean; was 205).** New
`test/usage_test.dart` (+12, endpoint served by a local HTTP server): URL derivation from the
chat base, percent parsing + clamping, bearer-key header, non-200 / bad JSON / timeout -> failed
result, reset-label hours vs weekday, threshold colour at 74/75/90, the 60 s cache (repeats
without a hit, expires, force bypasses), and screen coverage through a fetch seam (three windows
with subtitles and the Updated line, 75% recolour, `Usage unavailable` + reason, non-opencode
one-liner with no bars, pull-to-refresh forcing a second fetch). `test/turn_summary_test.dart`
(+5): header token segment placement and omission, `formatTokens` magnitudes, turn-summed
widget case.

Build/install (measured): `flutter build apk --debug --target-platform android-arm64` (56.6 s),
copied to `dist\mobile-agent-debug.apk`, 77,467,051 bytes, SHA-256
`9DF322E734456CEF873B2F8D134E74AB999ECC67528F30B652E3636ADB25CCE9`. Installed on both phones
(`192.168.7.4:5555`, `192.168.7.16:38869`, the mdns-advertised Poco port) with
`tools/grant-permissions.ps1 -Serial <device>` re-run on each; the installed `base.apk` SHA-256
equals dist on both. `build\` deleted after copying (1.75 GB free).

Verified live on the Poco (`192.168.7.16:38869`, `am start` + overflow tap-through): the Usage
screen renders the three windows from the real endpoint — `Rolling 46% resets in 27m`,
`Weekly 77% resets Mon 07 Dec`, `Monthly 41% resets Tue 22 Dec` — with `Updated 21:08` under
them and the weekly bar in the danger colour at 77%. The same device's stored chat shows the
turn-header token segment already working on real turns: `Used 1 thought · 16.9k in / 95 out,
collapsed` and `Used 1 command · 33.9k in / 72 out, collapsed`. Capture:
`%TEMP%\opencode\usage_screen_final.png`.

## Prompt-cache accounting (2026-12-03)

Measured first against the live Go endpoint with the app's own key: on a stable
`x-opencode-session`, the second identical 1,532-token request reports
`prompt_tokens_details.cached_tokens 1408` and `opencode.list_cost 0.00002582` (vs 0.0002328
uncached). Caching is automatic and keyed to the session — the app already sends
`runThread.id` and appends history, so the only thing breaking it was our own trimming.

- **Parse it** (`lib/core/models.dart`): `Usage` gains `cached`, `reasoning`, `listCost`,
  `allowance` — all optional, 0 defaults, so old persisted messages deserialize unchanged.
  `fromJson` reads `prompt_tokens_details.cached_tokens`,
  `completion_tokens_details.reasoning_tokens` and the `opencode` block (`list_cost`,
  `allowance`) plus the persisted shorthand; `toJson` persists the new fields only when
  non-zero. `cachePercentOf` (and `Usage.cachePercent`) gives the whole-percent cache share,
  0 when nothing was cached, capped at 100. The wire shape is otherwise untouched.
- **Show it** (`lib/ui/widgets.dart`): the turn header appends `· 16.9k in (15.4k cached) /
  95 out` — the cached segment only when the turn actually served from the cache, cost never
  in the header. The per-reply usage line (Settings → show usage) gains `· 92% cached` when
  applicable. The Usage screen (`lib/ui/usage_screen.dart`) gains one summary card above the
  three quota bars — `This device`, then `214k in · 198k cached (93%) · 12.4k out`, plus
  `list cost $0.0431` when any turn billed — summed by `storedDeviceUsage` over every stored
  thread (`lib/core/usage.dart`), pure disk, no network call, hidden when nothing is stored.
  A `deviceUsage` seam mirrors the fetch seam for tests.
- **Stop breaking the cache** (`lib/core/agent.dart` `_prepare`): the trim no longer rewrites
  the head into a `[Earlier messages were trimmed…]` placeholder — that invalidated the whole
  cached prefix on every trim. It now drops whole messages from the oldest end only, leaving
  every survivor byte-identical and prepending nothing; the image prune drops the oldest image
  messages entirely instead of mutating them. Same thresholds (700k/200, 400k/200 after the
  image pass, 60-message tail, 400k hard budget). The guarantees that survive every cut: the
  system prompt, the latest user turn and the newest tool result (with the assistant that
  called it — the hard-budget walk carries that tail even when it alone busts the budget).
  The first user message lost its special protection: with drop-oldest it is the *latest*
  user turn that must survive, and that is what the model answers anyway. `repairWire` and
  the loop are otherwise untouched.

Tests: **234 host tests, all passing (`flutter analyze` clean; was 222).** New:
`Usage.fromJson` with and without the detail/opencode blocks (+round trip), `cachePercentOf`
maths (92% for 1408/1532, 93% for 198k/214k, 100% when equal or over, 0 when empty), header
string with/without the cached segment and with cached == prompt, turn-summed cached widget
case, per-reply `· 80% cached` line, `storedDeviceUsage` summation over a real ThreadStore
(broken file skipped), device-card rendering above the bars and its omissions, and the
rewritten context-trimming group — byte-identical survivors compared as exact maps
(forward-matching encodings, interior gaps allowed only for image messages), budget respected,
oldest image message dropped whole (its text goes too), and the hard-budget floor keeping the
latest user turn.

Build/install (measured): `flutter build apk --debug --target-platform android-arm64` (65.1 s),
copied to `dist\mobile-agent-debug.apk`, 77,476,535 bytes, SHA-256
`CBE7CD31DDDD529D9278DC435CA36C5156DC1E9A5D218CE6E84E2CF5F5D36D2A`. Installed on both phones
(`192.168.7.4:5555`, `192.168.7.16:38869`) with `tools/grant-permissions.ps1 -Serial <device>`
re-run on each (all files granted, a11y enabled and bound on both); the pulled installed
`base.apk` SHA-256 equals dist on both. `build\` deleted after copying (1.32 GB free).

Verified live on the Poco (`192.168.7.16:38869`, portrait forced for the captures,
auto-rotate restored after): two short prompts in an existing thread — the second
(`list your Downloads folder`) ran one tool and one shell command through the Manual
permission gate, and its finished header reads exactly
`Used 1 tool, 1 command, 2 thoughts · 37.6k in (7.3k cached) / 571 out, collapsed`
(cached tokens recorded on a real reply, the cached segment present). The Usage screen's
device card on the same phone reads `This device · 2.3M in · 7.3k cached · 24.4k out` plus
`list cost $0.0075` above the three bars — honest numbers, since only turns sent after this
build carry cached counts (older persisted messages predate the field; the 0.3% share rounds
to no percent). Captures:
`%TEMP%\opencode\mobile-agent-verification\cached-header.png`,
`%TEMP%\opencode\mobile-agent-verification\usage-device-card.png`.

## Numbered refs and ui_do (2026-12-04)

Status: `[~]`. `ui_snapshot` with numbered refs, `ui_do` taking those refs, five accessibility
fixes, composer chips always visible. 266 host tests passing (was 234), `flutter analyze` clean.
Built and installed on both phones with the installed APK hash matching the build. The session
stopped at the Go weekly usage limit (429) before the phone proofs.

Remaining:

1. [ ] **Phone proofs on the Poco**: the one-call 4-step batch through `ui_do`, and the stale-ref
   error. Sending prompts by broadcast does not work on MIUI; use `tools/send-prompt.ps1`, which
   types into the composer and taps send.
2. [ ] **Timing measurement**: median of 5 runs.
3. [ ] **Logcat check** for the accessibility states.


## Bugs and open tasks:
- Improve the UI aesthetics, both within the app itself and when the agent is controlling the screen.
- On the chat screen, remove items from the top-right corner: New Chat, and from the three-dot menu remove New Chat, existing chats (including the Chats submenu they open), Settings, and Usage.
- Move Usage directly to the top of Settings, making it immediately visible rather than hidden behind a button.
- Add an indicator showing token usage, and compact from a certain threshold onward.
- Speech-to-text is completely broken. Fix it.
- Opening and closing the chat menu triggers the keyboard. Bug.
- If possible, make model selection in Settings and model selection from the chat open the same menu.
- I've made changes to screen control. Test how they work and whether they're sufficiently fast and accurate.