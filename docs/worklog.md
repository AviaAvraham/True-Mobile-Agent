# Work log — from the 2026-12-02 handoff

History and verification evidence, moved out of `TODO.md` on 2026-12-04. Open work lives in `TODO.md`.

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

## Self-updates: APK channel + behaviour packs (2026-12-05)

Status: `[~]`. Built, unit-tested and release-built; the install path itself needs a phone, and
none was connected for this block.

Two channels:

1. **APK channel.** `lib/core/updater.dart` fetches a JSON manifest (flat or `channels`
   stable/beta), downloads the APK, checks SHA-256 and hands it to Kotlin. `AppUpdater.kt` refuses
   a different package name, a different signing certificate (SHA-256 of the signer, API 26+ path
   handled) and a downgrade, then installs through PackageInstaller or, when `silent` is set and
   `su` exists, `su -c pm install -r`. `MY_PACKAGE_REPLACED` relaunches and posts a notification as
   the background-start fallback. The update URL lives in SharedPreferences
   (`mobile_agent.update.v1`), never in `agent-config.json`, so the model cannot repoint its own
   feed.
2. **Behaviour packs.** `lib/core/packs.dart` fetches JSON from the user's pack URL, caches it at
   `<app support>/agent-pack.json` and applies prompt text, `pack_`-prefixed recipe tools (steps
   over built-in tools only, no recipe recursion), macros and four safe settings. Writes, delete
   confirmation and the permission mode are filtered out at parse time and again when applied.

Verification: `flutter analyze` clean, 283 host tests pass (was 279; added 4 network tests against
a loopback `HttpServer` covering manifest fetch, download reuse, corrupt-download deletion and
public-http refusal). `flutter build apk --debug` and `--release` both succeed. APK inspection:
`com.mobileagent` v1/1.0.0, minSdk 26, receivers `UpdateStatusReceiver` and
`PackageReplacedReceiver` present, release APK signed with the debug certificate
(`aa5a77db…`), matching the debug build, so a debug install can receive the release APK.

Release R8 initially failed on `com.google.android.play.core.splitcompat.SplitCompatApplication`;
`android/app/proguard-rules.pro` now carries `-dontwarn com.google.android.play.core.**` (the app
ships no Play split installs).

Builds copied to `dist/mobile-agent-debug.apk` and `dist/mobile-agent-release.apk`. Docs:
`docs/self-update.md` (manifest formats, build/sign steps, install paths, security model, pack
schema, local http test recipe).

Remaining:

1. [ ] Install build 1, serve build 2 from a LAN `http.server`, and run Check now → Install on the
   Poco (`9472d335`). No device was attached here.
2. [ ] Root silent path and the post-replace relaunch: needs a rooted phone; the fallback
   notification is the only evidence path on stock MIUI.
3. [ ] After any reinstall on MIUI, re-run `tools/grant-permissions.ps1 -Serial <device>`.

## Integration test — screen refs, no model calls (2026-12-07)

Goal: verify screen control without prompting the agent. `integration_test/screen_refs_test.dart`
calls the bridge and the real `ui_snapshot` / `ui_do` tool runners directly (`buildTools()` +
`ToolContext`), on-device via `IntegrationTestWidgetsFlutterBinding`. Zero model calls.

Run it (debug build required for `run-as`):

1. Backup the app data first — the harness **replaces and then uninstalls** `com.mobileagent`
   when the run ends, which deletes threads and settings:
   `adb -s <serial> shell "run-as com.mobileagent tar cf - files" > app-files.tar`
2. `flutter test integration_test -d <serial>`
3. Reinstall, restore, re-bind:
   `adb install -r -t <apk>` then
   `adb -s <serial> shell "run-as com.mobileagent tar xf -" < app-files.tar` then
   `.\tools\grant-permissions.ps1 -Serial <serial>` (the reinstall drops accessibility on MIUI).

Cases: snapshot (header id, 5+ numbered role lines, 8 KB cap, first 15 lines printed) · 3-step
`ui_do` ref batch (tap ref, back, openApp) in one call · stale target (snapshot, switch app,
act on the old ref: expect `STALE_TARGET`/`AMBIGUOUS_TARGET`, `stopped at step 1`, nothing
tapped) · timing (5 runs of a 4-step ref batch, median and p95, reported against the 518 ms
baseline, no failure on the numbers) · text-only path (no image attachments, no base64, short
lines). Guards: skips when the accessibility service is not bound, when Settings is missing,
when no second app can be opened, and when no clean stale target exists; `press home` in
`tearDownAll` restores the launcher.

Status: written and analyze-clean; **not yet green on device**. Blocked attempts on the Poco
(`192.168.7.16:40375`): MIUI intermittently refuses the harness's APK install
(`INSTALL_FAILED_USER_RESTRICTED` — its Install-via-USB confirmation gate), and when an install
did go through it replaced the package, which strips the accessibility binding before the tests
start, so the suite only ever ran in skip mode. The harness also uninstalls
`com.mobileagent` when a run finishes, so the Poco is currently left without the app; restore
it with the backup-and-reinstall step above once an install is approved. One attempt per run
from here, per the standing rule.

## Self-update scrapped; Tools + MCP sections (2026-12-09)

- Self-update and behaviour packs removed end to end (updater, packs, AppUpdater, the
  Shizuku install service, device-admin receiver, Settings → Updates, the update tools).
  The commit was local-only, so it is dropped from history rather than reverted.
- Shizuku survives only as detection: Settings → Tools reports it installed or not, with
  one line on what apps use it for. Termux sits above it, marked Recommended, with its
  setup steps (allow-external-apps) and an Open button.
- Settings → MCP servers: add a custom remote MCP server (URL + optional bearer token)
  or a Google Workspace baseline (Gmail/Drive/Calendar/Docs/Sheets/Slides/Chat/Tasks,
  `/mcp/v1self`). Connect discovers tools over Streamable HTTP; cached tools join the
  agent prefixed `mcp_<server>_<tool>`, non-read-only ones through the confirm gate.
  Google OAuth sign-in is not wired yet — a pasted token works meanwhile.
- Kept the uncommitted permission-row recheck (appop watch, route resume re-read,
  dialog-answer verdict) and fixed its red test copy.
- Host verification: `flutter analyze` clean, `flutter test` 297 passed. No device runs.

## Bug fixes from review (2026-12-09)

- Switches: ON thumb was invisible (widget `activeColor` thumb on the new solid
  accent track) — the theme governs switches now.
- Permission mode: the Settings chip applies instantly (backing out no longer
  silently discards it); Save exits cleanly from category pages; settings are
  re-read every agent step so mid-run changes apply; the classifier got a
  survivable token budget with effort cleared, a 30 s bound, a failure cache
  and logging, and fails closed; `build_apk` goes through the gate.
- Keyboard: opening/closing the attach menu, drawer or overflow menu no longer
  pops the composer keyboard unless the field was focused beforehand.
- `resolvePath` confined to the storage root (sandbox escape to the app's own
  prefs closed); `run_command`/`add_routine` honour allowWrites;
  `remove_routine`/`delete_macro` ask; macros never record refused steps.
- MCP: server `readOnlyHint` no longer skips the gate; pagination capped and
  cycle-guarded; SSE replies matched by id; duplicate wire names suffixed.
  `fetch_url` re-validates every redirect hop against private hosts.
- Host verification: `flutter analyze` clean, `flutter test` 298 passed.
  Deferred from the review: confirm-answer loss hang, thread-switch run races,
  in-flight MCP/Termux calls ignoring Stop, pickFile latch, plaintext prefs.

## MCP OAuth sign-in (2026-12-09)

- Google baselines now sign in properly: one-time guided Client ID paste
  (Desktop-app OAuth client from the user's own Cloud project, no secret),
  browser consent via Custom Tab, loopback redirect caught by an in-app
  HTTP server, PKCE S256 code exchange. Refresh tokens persist on the server
  config; `McpClient` renews expired access tokens transparently and writes
  them back through the store.
- Pasted-token auth remains for custom servers (https, or http on
  loopback/LAN only).
- Host verification: `flutter analyze` clean, `flutter test` 303 passed
  (incl. PKCE RFC 7636 vector + loopback flow test). Live Google proof pending
  a real Client ID.

## Consolidated review fix pass (2026-12-10)

Max-effort Dart + Kotlin reviews folded in. Key items:

- Permissions/classifier: hard-flag floor, cache keyed on full arguments,
  global classifier cooldown, cancel races closed; tool-surface egress and
  mutation gates (fetch_url host+path confirm, web_eval script confirm,
  clipboard set, remember/forget, configure_agent, routine schedule, write
  append) all ask.
- Agent loop: snapshot-id-independent digests, screenshot excluded from
  unchanged-screen detection, nudge counter reset, nudges as user messages
  (some providers reject mid-stream system), live settings re-read.
- App state: external prompts held for an explicit Run/Discard banner (never
  auto-sent, never dropped while running); queue bound to its thread; send/
  edit capture their thread and release the run claim on a mid-prep switch;
  delete tombstones; confirm answers time out fail-closed at 2 min.
- Native-push channel moved to RootView (answers survive ChatScreen
  unmount); confirm host rechecks before showing.
- ui_do: legacy-op argument validation up front (batch fails before step 1,
  not mid-flight); captures wait for the tree to actually change from the
  pre-action hash.
- Prefs encrypted at rest (Keystore AES-GCM bridge, `enc1:` prefix, legacy
  plaintext migrates on save); MCP `isGoogle` is an exact-host match;
  MCP responses capped at 4 MiB.
- Kotlin (Savant list): honest start/stop/show results with session request
  replayed across rebinds and no false "already started"; capture stability
  via changedFrom; label matching normalized like Dart (whitespace, ellipsis
  prefix); location permission requested on the UI thread; stopRect/bar
  visibility volatile with a lay-out wait before gestures; queued
  showIndicator rechecks before resurrecting the bar; bar add failure clears
  the visible flag; drag/redock recompute geometry (rotation-safe);
  typeWindowsChanged subscribed; own overlay excluded from capture overlays;
  atomic capture ids; one gesture in flight; screenshot bitmap handed off
  under a lock; pickFile single-flight, copies into shared storage
  (Download/MobileAgentPicks) so the agent's confined file tools can read
  picks, display-name preserved; fixAccessibility restores on every path and
  verifies; media permission result is any-granted; partial appop watcher
  registrations unregistered on failure; WebAgent close releases page-load
  waiters and creation no longer NPEs; confirm notification cancelled on
  answer; openApp moved off the platform thread.
- Host verification: `flutter analyze` clean, `flutter test` 336 passed
  (was 333; +legacy-step validation, +honest-start, +batch validation).
  Debug APK built: `dist\mobile-agent-debug.apk`, 94,098,150 bytes, SHA-256
  `2A7D096D…`. Installed on the main phone (`192.168.7.4:34651`,
  2511FPC34G, 1268x2756) with `adb install -r` (data preserved) and
  `tools/grant-permissions.ps1` re-run (all files granted, a11y enabled and
  bound); the installed `base.apk` SHA-256 equals dist exactly. On-device
  proofs still owed: self_test rerun, overlay, encrypted-prefs migration
  with real data, picked-file read through file tools.

## Google MCP unified sign-in (2026-12-11)

User's uncommitted fix, synced and verified:

- Bundled Android-type OAuth client (package `com.mobileagent` + debug
  signing SHA-1, secretless PKCE) replaces the guided Desktop-client paste
  as the default; manifest scheme matches the client ID. Desktop clients
  remain as a manual override (ID + secret fields, secret now sent on
  exchange/refresh and stored encrypted).
- Deep-link redirect delivery end to end: manifest intent filter →
  MainActivity capture (cold-start pending slot + `oauthRedirect` push) →
  RootView handler + `takeOAuthRedirect` pull → `McpOAuth.deliverRedirect`
  stream matched on state. Abandoned sign-ins cancel promptly on resume
  (700 ms grace) instead of sitting on Working until timeout.
- One unified Google connect: a single sign-in for the union of preset
  scopes (reused when an existing grant covers them); granted scopes gate
  which presets enable; Settings collapses the eight baselines into one
  "Google Workspace" entry. Saved `/mcp/v1self` configs canonicalize to
  `/mcp/v1` on connect.
- Stateless primary endpoints (`/mcp/v1`, protocol 2026-07-28): no
  initialize handshake or session header; `MCP-Protocol-Version`,
  `Mcp-Method`/`Mcp-Name` mirror headers; per-request `_meta` declares
  form-elicitation capability. Legacy servers keep the session flow.
- Server-driven approval forms: `input_required` results render Google's
  own message/question/options in the confirm dialog (Markdown body,
  server-exact choices); the retry binds the choice with `requestState`.
  One human decision per call: a local gate that already asked conveys
  `ALLOW_ONCE`; otherwise Google's form is the only prompt. System prompt
  tells the agent a denial is final.
- Confirm plumbing generalized to option values (`answerPending`);
  shade Allow/Deny maps to ALLOW_ONCE/DENY_ONCE. Confirm notification now
  posts only while backgrounded.
- Sync verification: `flutter analyze` clean, `flutter test` 341 passed.
  Debug APK rebuilt: `dist\mobile-agent-debug.apk`, SHA-256 `0C40A2CC…`
  (includes the inline status row replacing the pinned bottom line, and the
  local web_eval inert/sensitive split — 343 host tests). Installed on the
  main phone (`7LQO5XVG5PBYFAXK`, 2511FPC34G) with grants re-run; installed
  `base.apk` hash equals dist. Live Google proof still owed on the phone
  (bundled client needs the debug SHA-1 registered).

## Inline transcript rendering (2026-12-11)

- The per-turn `TurnSummary` (whole-turn "Used/Running · N tools, N
  commands, N thoughts" header + panel card) is replaced by flat
  chronological entries: user bubble, assistant body, thinking block, and
  one collapsed muted line per run of consecutive tool calls
  (`+ 5 commands`, `+ 1 command, 1 tool`, `· N failed` suffix), expanded
  on tap to the existing per-call rows. Reasoning renders as its own
  inline "Thinking" line (auto-open while streaming). Usage + copy live
  on the last body segment of each turn; the old per-turn token total in
  the header is gone (per-reply usage line remains).
- `web_eval` gating is local now: inert scripts (arithmetic, DOM reads,
  comparisons) never prompt; identity/network/mutation patterns
  hard-flag into the ask. The Auto classifier no longer judges JS (its
  prompt defined any code execution as RISKY, so everything asked).
- Host verification: `flutter analyze` clean, `flutter test` 335 passed
  (`test/turn_summary_test.dart` rewritten as `inline_transcript_test.dart`).
  Debug APK: `dist\mobile-agent-debug.apk`, SHA-256 `34CF6C6A…`. Installed
  on the main phone (`7LQO5XVG5PBYFAXK`) with grants re-run; installed
  `base.apk` hash equals dist.

## Thinking blocks missing on phone (2026-12-11)

- Symptom: no Thinking blocks in the new inline rendering, just tools.
  Evidence: phone logcat `agent turn … reasoningLen=0` on every turn;
  stored threads since Dec 9 carry zero reasoning characters. The Go
  endpoint probed directly (same UA/tools/stream_options) returns
  `reasoning_content` for qwen3.8-flash, glm-5.3-flash and mimo-v2.6-flash,
  so the phone's selected model/provider — kept in encrypted prefs —
  either emits no reasoning or uses a shape the client did not read.
- Fix: the stream accumulator and whole-response parser now also read
  `reasoning`, `thinking`, and `reasoning_details` text parts
  (`_reasoningTextOf` in llm.dart; string keys win to avoid double-count).
  The agent turn log line now includes the model name. Host: analyze
  clean, 337 tests. If the selected model emits no reasoning in any
  shape, no client can render it — qwen3.8-flash / glm-5.3-flash are
  probe-verified to emit `reasoning_content`.
- Root cause found by probing: the phone's model, muse-ember-1.1-free,
  is a Responses-API model in the provider catalog
  (`recommended_api == 'responses'`). On chat completions it sends
  reasoning ONLY as encrypted `reasoning_details` blobs
  (unreadable); over `/responses` with `reasoning.summary=='auto'` the
  same reasoning arrives as readable summary-text deltas — how the
  OpenCode TUI shows it. Fix: ModelInfo parses `recommended_api`;
  Settings persists the Responses-routed model set on every catalog
  load; LlmClient routes those models over `/responses` (input/instructions
  mapping, function_call items, summary deltas, usage reshape) with
  fallbacks (drop reasoning param on 400, then chat completions) when
  nothing has streamed yet. Live-probed: tool round-trip over
  `/responses` completes. Host: analyze clean, 339 tests.
- Responses transport must stream: the gateway materializes reasoning
  summary text only in streamed responses (non-stream completes with an
  empty summary), so `/responses` requests always stream regardless of
  the Settings streaming toggle. With tools attached the summary stays
  suppressed *unless* the request carries OpenCode's stateless pair —
  `store:false` + `include:["reasoning.encrypted_content"]`
  (`statelessResponses` in open-responses-options.ts) — with which
  summary deltas flow alongside tool calls (live-probed, and the
  completed reasoning item also carries the summary). The transport
  always sends that pair; the accumulator also reads summary text off
  the done reasoning item as a fallback. Routing is catalog-driven per
  model id (not gated on the opencode preset), so custom presets pointing
  at the same gateway align too; a route reject falls back to chat.
- Inline Thinking/tool lines defaulted to auto-open while streaming/
  running, so every step popped open and fought the user's collapse tap.
  Both now default collapsed (the spinner still signals live); only an
  explicit tap opens them, persisted per entry id.

## Dynamic MCP tool loading (2026-12-11)

- A 1+1 prompt cost 86,911 prompt tokens: system (~2k) + built-in schemas
  (~7k, measured) + ~78k of connected Google MCP schemas resent every
  request. MCP schemas are no longer sent upfront.
- New built-in `use_mcp(query, server?)`: searches the cached catalogs
  (name/server/description scoring), returns the top matches' full
  schemas, and activates their wire names in the run's ToolContext. The
  agent loop rebuilds its tool list per step, so activated `mcp_*` tools
  join from the next step; nothing MCP-shaped is in the first request
  beyond `use_mcp` itself. No match returns the available wire names.
  System prompt updated to teach the flow.
- Host: analyze clean, 343 tests (new use_mcp activation/filter cases).
- `configure_agent` removed entirely (systemPrompt/model/maxSteps/vision/
  accent all dropped per user): the agent no longer edits its own runtime
  config. The agent-config.json read path (RuntimeConfig.apply, About
  override listing) stays for hand-edits; the prompt bullet is gone.
- `create_calendar_event`: local CalendarContract insert (primary writable
  calendar, IANA timezone, all-day UTC-midnight convention), gated like
  other writes (confirm ask + allowWrites) and bridged as `calendarInsert`.
  Manifest/grant script now carry WRITE_CALENDAR; Settings calendar row
  requests read+write. Google-heavy calendars stay with MCP via `use_mcp`.
- Calendar choice + delete: `list_calendars` (name/account/primary/
  writable), `create_calendar_event` accepts a `calendar` display name
  (bridge errors list available/writable calendars on mismatch), and
  `delete_calendar_event` deletes by id (search/upcoming results now carry
  `[id N]`; recurring series delete whole). Gated like other destructive
  writes. (All of it then consolidated into one `calendar` tool with an
  `action` parameter — upcoming/search/list/create/delete — per user:
  breaking change, no legacy-name aliases for old macros.)
  `calendar` is mandatory for upcoming/search/create (runtime-enforced,
  since flat schemas can't express per-action required): bridge filters
  reads by calendar id, errors list available names. Delete likewise
  requires it: the bridge verifies the event's calendar matches the named
  one and refuses otherwise.
- Thinking blocks restyled back to the pre-inline Thought row (psychology
  icon, "Thought" label, mono first-line preview, tap expands reasoning
  in ToolOutputBlock) after the separate fancy block was rejected;
  collapsed-by-default unchanged.

## Live command preview, backgrounding, classifier carve-out (2026-12-14)

- Classifier (`c428556`): auto mode no longer prompts on plain package
  installs. The prompt's "run code of unknown origin" RISKY category now
  means fetch-and-execute (curl|sh, fetched scripts/binaries); user-directed
  pip/apt/npm/etc. installs in the user's own Termux env are SAFE. The
  destructive hard-flag floor is unchanged, and every verdict now
  debugPrints to logcat (`permission classifier: SAFE|RISKY (action="…")`).
  Phone proof (Poco, Auto): `pip install packaging` logged SAFE and ran
  with no prompt. (That Termux has no python installed, so the command
  itself failed "pip: command not found" — the gate decision is the proof.)
- Streamed `run_command`: Termux's RUN_COMMAND result only arrives at exit,
  so streamed calls wrap the command `(cmd) 2>&1 | tee -a <log>` into
  `/storage/emulated/0/.mobile-agent-logs/job-<id>.log`; a Kotlin poller
  (400 ms, whole lines) pushes deltas over the device channel and the row
  text becomes `running…\n<tail>` (12k cap), rendered live in the opened
  row. Exit truth stays the pending-intent bundle; the wrap preserves the
  command's own exit via `${PIPESTATUS[0]}` and suppresses tee stderr —
  first cut used `set -o pipefail` and corrupted every streamed exit code
  to 1 when Termux could not write the log (found on device, repaired).
  Preview silently degrades to no-tail when Termux lacks storage access
  (grant via `appops set com.termux MANAGE_EXTERNAL_STORAGE allow`).
- Backgrounding: rows show elapsed (from createdAt, 1 s ticker) and an
  archive button at >=10 s. Tapping it races the bridge future in Dart:
  the tool returns "moved to background" at once, the agent loop continues,
  the row keeps streaming as `running in background…`, and completion
  posts a `command_done` notification ("Command finished, exit N") plus a
  `[background command] finished, exit N` transcript note. AgentRunService
  stays alive while detached jobs pend (refcounted runActive) and now
  holds a PARTIAL_WAKE_LOCK (12 h leak timeout) so screen-off/Doze cannot
  suspend a run. Persisted `ChatMessage.toolJobId` carries the job across
  rebuilds. Phone proofs (Poco, debug APK `EE3E0427…`): 60-tick loop —
  detach tap unblocked the agent mid-loop, completion note + shade
  notification verified; opened row at 45 s shows live tick tail; tab-out
  (Home + screen off + locked, pattern unlock after) — 30-tick run still
  completed exit 0 with no approval dialog.
- Side finding: after a detached job completes mid-run, the model may keep
  polling ("still waiting for the background loop") instead of ending its
  turn; the done-note could state completion is final. Left as a TODO.
- Host: analyze clean, 377 tests (16 new in test/command_jobs_test.dart).
- Follow-up same day: the preview is now always-visible while a command
  runs (collapsed group shows title header + last 3 output lines + elapsed
  + background button; no "running" marker text rendered anywhere), and
  `run_command` takes a mandatory `title` (schema-required + Dart guard).
  Title sources: preview/row heading (parsed from toolArgs), background
  notification body and done-note (`[background command] <title> finished`),
  and the classifier action string (`Termux shell command: <title>: <cmd>`).
  Phone-verified on Poco: collapsed preview at 34 s unread, detach tapped
  from the collapsed preview, classifier log line carries the title, shade
  notification reads "exit 0 · Tick loop test". Host: 389 tests.
- Refinements same day: collapsed live header is a single line
  `<Title> · <latest output line>` + elapsed + background button (no block
  under the header, no "+1 command", no trailing "run command" status);
  command text shows only expanded, capped at 2 lines; opened command rows
  drop the `args {...}` line. Group chevron roles: collapsed ⌄, expanded ›.
  Streamed log files are now `job-<id>-<startMs>.log` — ids restart per
  process, and a still-running orphan Termux loop from a dead app process
  previously interleaved its ticks into the next job's preview tail.
  Phone-verified: collapsed single-line header, expanded ›, opened row
  with monotonic live tail and no args/marker. Host: 391 tests.
- Streamed timeout = backgrounded, not failure. A streamed job that hits
  its timeout keeps running; the tool returns a non-error ack (still
  running, will wake you, do not poll ps/log or re-run), the job is marked
  detached (notification + note on completion), and the prompt teaches the
  mechanism. Root incident (main phone): a 90s timeout on a background-
  throttled 1s loop made the model improvise 8 polling calls and paste the
  full output into its final reply. The completion note now carries NO
  output body (`[background command] <Title> finished, exit N` only; full
  output lives in the tool row) and renders as a dim app-side note row.
  Phone proofs (Poco): forced 15s timeout on a 45-tick loop — ack taken,
  zero polling calls, bodyless titled note; timestamped-gap tests show no
  throttle on Poco in either mode when switching apps (uniform ~1.04s),
  so attached already matches detached there. Main-phone slowdown was
  Termux-side standby throttling (Doze-whitelisted via adb; battery
  "No restrictions" remains the user-side lever). Host: 397 tests.
- Stop is Ctrl-C: aborting a run no longer wipes the queue. `stop()` closes
  the interrupted tool/streams, flags live jobs stopped, then drains the
  oldest queued message for the current thread into a fresh run (the
  token-guarded finally makes double-drain impossible). Deleting a thread
  drops only its own queued entries. Unit-proven; live on Poco the queued
  message survived and executed (`queued-ok`) — synthetic Stop taps kept
  missing the morphing composer button, so stop→drain isolation rests on
  the AppState tests. Host: 400 tests.

## Configurable classifier model (#2, 2026-12-17)

- Added an optional **Classifier model** field + `/models` picker on Settings →
  Model; empty defaults to the active regular model on every provider (dropping
  the hardcoded `ProviderPreset.classifierModel` defaults) and resets
  `PermissionGate` cache/cooldown whenever the effective classifier changes.
  Settings saves are serialized through a queue so overlapping writes land in
  order, including the catalog refresh's stored `responsesModels`.

## Portrait orientation lock outside internal browser (#25, 2026-12-20)

- Locked `MainActivity` (`android:screenOrientation="portrait"`) and Flutter
  startup/resume (`OrientationLock` in `lib/ui/orientation_lock.dart`) to
  `portraitUp`, wrapping `BrowserScreen` in `AllowRotation` (`portraitUp` +
  both landscapes → Android's `SCREEN_ORIENTATION_USER`, respecting Auto-Rotate)
  and restoring portrait immediately on `RouteAware` pop/cover or dispose.
## Loop guard removed; default step cap (2026-12-20)
## Loop guard and step cap removed (2026-12-20)

- Dropped the run's loop detector (identical-call/output counters, A-B-A-B
  oscillation, unchanged-screen stop, nudge messages): it stopped a deliberate
  batch of repeated `wait` calls, and OpenCode's core loop has no repetition
  guard either. A repeated look-up is not treated as a loop; the model's own
  termination and the user's Stop button end runs.
- `maxSteps` default stays 0 = unlimited, as before, and the loop has no hidden
  ceiling: `maxSteps > 0` is the only step limit (the 10000 clamp on runtime
  config remains as config validation). Stop or cancellation ends a run.
  Host: 419 tests.

## Tool-group chevron direction (2026-12-20)

- Collapsed tool-activity groups show a left chevron (`chevron_left`);
  expanded groups show a down chevron (`expand_more`). Test pins both states.

## Drop the `+` prefix on collapsed tool groups (2026-12-20)

- Collapsed tool-activity line now reads `5 commands` / `1 command, 1 tool` /
  `2 tools · 1 failed` without the leading `+ `. Tests updated. Host: 419 tests.

## Tool-group collapsed chevron points right (2026-12-20)

- Reversed the earlier left-pointing collapsed chevron: collapsed tool-activity
  groups show `chevron_right`; expanded show `expand_more` (down). Test updated.

## Simplify Provider model settings (#4, 2026-12-19)

- Removed Model, Fallback models, Temperature, and Max tokens from Settings →
  Model (no migration: chats use provider defaults and no fallbacks), reused
  `showModelSheet` for the classifier picker instead of `_ModelPicker`, and
  invalidated cached `/models` catalogs and Responses-API routing ids on
  provider/base URL/API key changes.

## Dart → Kotlin cutover (2026-12-25)

- Phase 10 cutover: the migration branch became `master`. Removed the Flutter/Dart tree
  (`lib/`, `test/`, `integration_test/`, `pubspec.*`, `.metadata`,
  `analysis_options.yaml`) and the old PowerShell black-box harness
  (`tools/ui-tests.ps1`, `ui-suite.ps1`, `ui-cases/`, `overlay-proof.ps1`,
  `perm-rows-proof.ps1`, `send-prompt.ps1`); kept `tools/grant-permissions.ps1`.
  Promoted `.github/workflows/migration-ci.yml` to `.github/workflows/ci.yml`
  (runs on `master`, strict by default via `E2E_STRICT` || `true`).
  README, `docs/testing.md`, `docs/collaboration.md`, `PUBLISHING.md`,
  `PORTING-IOS.md`, TODO and the GitHub templates now describe the Kotlin app.
- Verification (2026-12-25): phone Poco X3 Pro (Android 13/MIUI 13, real
  accessibility service) ran the full instrumentation suite: `OK (42 tests)`,
  `Time: 220.521` (41 dots; the not-granted calendar copy test assumption-skips
  because calendar permissions are granted). GitHub Actions run `51776398604`
  on commit `ab6704d`, `E2E_STRICT=true`: `unit` (755 tests + lint) and `build`
  green; API 28 smoke 3/3; API 33 and API 34 full suite 42 tests, 0 failures,
  3 assumption skips (1 calendar not-granted + 2 Termux on the emulator).
- Flake fixes that made those gates green: touch clicks wait for stable node
  bounds (IME moves the composer); scripted-turn tests gate the fake LLM with
  latches instead of wall-clock holds; emulator CI enables a hardware keyboard
  and keeps the soft IME closed (headless swiftshader stalls the IME insets
  animation for 10–40 s); `A11yService.captureUi` needs two stable samples
  180 ms apart; `ui_do` re-samples a mid-transition a11y tree before declaring
  a ref stale; harness waits default to 30 s; `E2E_STRICT` defaults to true in
  the workflow.

## Cutover follow-ups (2026-12-25)

- **LTR-only UI:** the Compose port inherited the phone's Hebrew RTL layout
  (Flutter had defaulted to LTR), mirroring the main screen, top bar, composer
  and Settings menus. `AppTheme` now pins `LocalLayoutDirection.Ltr`,
  `AndroidManifest` sets `android:supportsRtl="false"`, `Drawer` is LTR-only,
  and the top-bar hamburger (`Open navigation menu`) that Flutter's `Scaffold`
  added automatically is back. RTL branches removed from Drawer/Message/Attach/
  Composer tests; `AppThemeTest` pins LTR. No locale is forced.
- **Wedge fix:** MIUI wedged `Binding services` when the app toggled the
  accessibility setting while the service was still binding (launch `refresh()`
  repaired immediately because `lastRepairMs` started at 0). `AppState` now
  repairs only after ≥20 s of continuous disconnect (explicit repair ≥10 s),
  `PlatformFacade.fixAccessibility()` returns early when connected, and
  `tools/grant-permissions.ps1` waits for in-flight binds, skips the toggle
  when already bound, and never toggles while `Binding services` is non-empty.
  Verified: install + launch kept `Bound services` present / `Binding services`
  empty for 8 s.
- **Tests:** removed the redundant `CalendarE2eTest` not-granted copy case
  (unit-tested in `CalendarToolsTest`/`PlatformFacadeTest`; it always skipped
  on provisioned devices) → suite is 41 tests; phone `OK (41 tests)`,
  `Time: 217.273`. Targeted phone E2E after the LTR fix: `DrawerE2eTest`,
  `ComposerE2eTest`, `AttachE2eTest` → `OK (8 tests)`, 31 s.
- **Baked key:** gitignored `android/secrets.properties` (BuildConfig) holds
  the OpenCode Go key with `deepseek-v4.1-flash` and no fallbacks;
  `LiveProviderSmokeTest` passed (`pong`). Golden fixtures are forced LF in
  `.gitattributes` so Windows checkouts don't break `SnapshotTest`/
  `PersistenceTest`.
- **Drawer drag:** `AppDrawerLayout`'s `SideEffect` reset `offset` to 0 on
  every recomposition while dragging (flicker / swipe not opening). It now
  only syncs width and open state; phone `DrawerE2eTest` passes. Drag reads
  `offset` in `graphicsLayer` draw lambdas (no chat recomposition per frame),
  catches up the touch-slop distance so the sheet stays under the finger, and
  settles with a 220 ms tween on release/scrim tap.
- **Upstream `f573e73` port:** Settings → Model drops Model, Fallback models,
  Temperature and Max tokens; provider switch sets the preset model; saving
  clears legacy temperature/maxTokens/fallbackModels; classifier picker reuses
  `ModelSheet` (`title`/`selectedId`/`showEffort`/`onSelect`, no effort menu or
  recents write); `AppState` invalidates the catalog and Responses routing ids
  on provider/base URL/key changes with generation-guarded loads; default
  fallback models are empty; agent output-limit copy updated. Unit suite:
  753 tests, 1 skipped (live provider), 0 failures.
- **Test harness / device state:** `AppHarness.close()` restores the device's
  original settings after each test, so an instrumentation run no longer leaves
  the app on the fake provider/key/model (`fake-key`/`fake-model`/loopback URL).
  `seedSettings()` captures the original settings even when a test skips
  `prepareChat()`; `ScriptedChatE2eTest` restores settings and clears its
  endpoint override in teardown. `grant-permissions.ps1` bound check fixed:
  `Bound services:\{\S` matched the empty `{}`; it now requires a non-empty
  bound list before skipping the toggle, and preserves other enabled
  accessibility services when toggling.
- **Review fixes:** `AppState.updateSettings` invalidates the Responses cache,
  catalog and generation synchronously before awaiting the DataStore save;
  explicit `repairScreenControl` throttles at 15 s and never toggles during a
  live run; Test connection fetches `/models` with `cacheResponses=false`;
  settings writes from `persistNow()` use the app scope so Back cannot cancel
  the save. Drawer gesture runs in `PointerEventPass.Initial` and bails on
  consumed changes (no simultaneous scroll + drawer), interrupted settle snaps
  to a consistent state, and pointer loss settles. `PendingConfirm` carries an
  id so the dialog's `answered` guard resets for back-to-back confirmations.
  Catalog assignment and Responses cache update happen under `catalogLock`.
- **SubQ review fixes:** `refresh()` never toggles accessibility automatically
  (explicit repair only, 15 s throttle, never during a run; disconnect timer
  resets on resume); `grant-permissions.ps1` matches the bound service label
  and handles an empty off-list under PowerShell 5.1; `ChatScreen` stays
  mounted under Settings/Usage/Browser so composer drafts/attachments survive
  (back handlers disabled while inactive); Settings Usage button flushes the
  autosave; Setup/ModelSheet/Settings fire-and-forget writes use the app scope;
  `secrets.dart` strings updated to the build-time key; drawer BackHandler
  yields to the drawer while open and scrim/settle share one cancellable job;
  `ModelRow` exposes selected semantics; lint back to the 2 pre-existing
  `MissingPermission` errors; docs test counts corrected (753 unit / 41 E2E).
- **PR #38 review (omergalili):** `MarkdownPerformanceTest` uses looser CI wall-clock
  ceilings (local stays strict); `versionCode` bumped to 4 over master 1.1.1+3; list and
  quote text use `Modifier.weight(1f)` so they wrap; root duplicate `assets/fonts/Inter.ttf`
  removed (OFL moved to `android/app/src/main/assets/fonts/`); master branch protection
  required checks updated to `unit`, `build`, `ui-emulator (API 28/33/34)`; non-blocking
  follow-ups recorded in `TODO.md`.
- **2026-12-28 (#9 / PR #40):** Removed the top-right three-dot menu from `ChatTopBar` and dropped the unreachable human `BrowserScreen` and `OrientationLock` UI (agent `web_*` tools kept intact). Kept the top-right `New chat` button as a 1-tap quick action and kept the left saved-chats drawer (`ThreadsDrawer`).
- **2027-01-01 (#13):** Added an application-scoped on-device `TtsController` (`TextToSpeech` with English locale fallback and transient audio-focus ducking), a Markdown speech cleaner and `BreakIterator` sentence splitter (fenced code blocks speak `"Code block."` while inline code and link labels stay readable), and a speaker toggle button beside Copy on assistant replies.
- **2027-01-02 (#15):** Added conversational Audio Mode in the empty composer primary slot (`VoiceChat` button next to the dictation Mic, switching back to Send when text or attachments are present), an accessible `Audio mode` status bar (`Listening` / `Working` / `Speaking` + `Exit`), incremental sentence streaming into `TtsController`, a concise Audio Mode system-prompt section, two-pass silence auto-exit, and local voice exit phrases (`"stop"`, `"that's all"`, `"I'm done"`).

