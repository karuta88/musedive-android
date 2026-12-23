# MuseDive for Android: design

Design notes from 2026-12-16. See the [setup guide](../README.md) for current pairing options and controls.

MuseDive for Android lets the owner talk to Muse (Meta's AI) and have Muse operate the phone. The phone registers
with the owner's Muse VM as a **Muse gadget** (Muse Gadget SDK protocol, Noise XX over WebSocket), exposes the same
`phone.*` tools as MuseDive for iPhone, and carries them out **directly through an AccessibilityService** (no ESP32
HID board, no OCR). Reference implementation: MuseDive for iPhone
([github.com/notef-neighbor/musedive-iphone](https://github.com/notef-neighbor/musedive-iphone)).

Contents: 1 Goals · 2 Architecture · 3 Modules · 4 Protocol port · 5 Gadget link · 6 Commands · 7 Accessibility
service · 8 Talking · 9 Cues · 10 Pairing · 11 Onboarding · 12 Service and reconnection · 13 SDK levels ·
14 Dependencies · 15 Testing · 16 Risks · 17 Milestones

## 1. Goals and non-goals

Goals
- Muse sees this phone as **"MuseDive Android"** and can call the same tools, with the same names and parameters, as
  on the iPhone, so the instructions written for MuseDive for iPhone keep working.
- Reading the screen and acting on it are exact (the accessibility tree gives texts and bounds; gestures and node
  actions need no pointer calibration), so Japanese, emoji and multi-line text are typed in one step.
- The owner starts a spoken turn from anywhere without leaving the current screen, hears Muse's reply, and gets a
  short notice when Muse has finished: "Done ✓" / 「できたよ ✓」 or Muse's own last sentence (never 「完了」).
- Nothing leaves the phone except to the owner's own Muse VM, and only when Muse asks for it.

Non-goals (v1)
- No ESP32 board, keyboard extension, AssistiveTouch calibration or screen-share startup: those exist on iOS only
  because iOS gives no direct control.
- No on-device OCR. Apps without an accessibility tree (games, canvas-only views) are reached by screenshot and
  coordinates only (see Risks).
- No operation of the lock screen: the phone must be unlocked for Muse to act.

## 2. Architecture

```
 Owner ──voice──▶ Talk trigger (a11y button / QS tile / notification / Assist)
                     │
                     ▼
            ┌────────────────── app (Android) ───────────────────┐
            │ MuseLinkService (foreground service)                │
            │   OkHttp WebSocket ◀──Noise frames──▶ core.link     │
            │   TalkController: AudioRecord → voice note, TTS     │
            │   WorkNotifier: working / finished notifications    │
            │ PilotAccessibilityService                           │
            │   ScreenTreeReader, GestureDriver, TextEntry,       │
            │   GlobalKeys, AppLauncher, Screenshotter            │
            │ UI: onboarding, home, pairing (Compose)             │
            └───────────────┬────────────────────────────────────┘
                            │ interfaces (PhoneActions, Clock, LinkSocket, MuseHttp)
            ┌───────────────▼────────────── core (pure Kotlin/JVM) ──┐
            │ muse/: protobuf, Noise XX, transport, control framing,  │
            │        pairing v5, BLE framing, VM selection, voice     │
            │ link/: session state machine, tools, guide, backoff     │
            │ command/: gate, payload shapes, settle, key map, swipe  │
            │ plan/: ADVPILOT 1 parser + executor                     │
            │ cue/: WorkCue, FinishNotice                             │
            └─────────────────────────────────────────────────────────┘
                            │ wss://<noise host>/v1/noise  (hosts from the protocol's own allow-list)
                            ▼
                      Owner's Muse VM
```

All decisions that can be made without Android live in `core` and are unit-tested on the JVM. The app module only
adapts Android APIs to core's interfaces.

## 3. Module layout

| Module | Plugin | Depends on | Contents |
|---|---|---|---|
| `:core` | `org.jetbrains.kotlin.jvm` + serialization | coroutines, kotlinx-serialization-json, Bouncy Castle | Muse protocol, link session, command logic, plan language, cues. No `android.*` imports (a test enforces this, as `Scripts/check-project.py` does on iOS). |
| `:app` | `com.android.application` (AGP built-in Kotlin) + Compose compiler | `:core`, OkHttp, Compose | Services, accessibility, audio, Bluetooth, notifications, UI. |

Package plan (files stay around 300 lines; iOS's 1,066-line `MuseNoise.swift` becomes several files). The
file-by-file lists, kept current, are in [core/README.md](../core/README.md) and [app/README.md](../app/README.md).

`core` — `gg.neighbor.musedive.core`
- `muse/` `MuseProto.kt` (varint and field helpers), `MuseEnvelopes.kt` (Header, ApplicationRequest/Response,
  BodyChunk, Reset, ServiceFrame, ServiceRequest/Response), `MuseNoiseFrame.kt` (chunk split and reassembly),
  `MuseCipherState.kt` (CipherState, SymmetricState), `MuseNoiseHandshake.kt` (XX initiator and test responder),
  `MuseNoiseException.kt`, `MuseTransport.kt`, `MuseControl.kt` (u32-LE JSON framing), `MuseCrypto.kt` (X25519,
  P-256 ECDH, AES-GCM, HMAC/HKDF behind one object), `MuseHosts.kt` (constants, allow-lists, `apiRoot`,
  `noiseHost`), `MuseJson.kt`, `MusePairingRecord.kt` (also `MuseVm` and `MuseVmSelector`), `MuseBleFraming.kt`,
  `MusePairingSession.kt`, `MuseVoice.kt` (note body, ack, row, turn and `VoiceEndDetector`).
- `link/` `GadgetSession.kt` (handshake → control stream → `link.register` → invoke loop), `GadgetConnection.kt`
  (backoff, 401 refresh, outcomes), `GadgetTools.kt` (`commands_v2` definitions), `DeviceGuide.kt`, `MuseApi.kt`
  (REST requests and replies), `LinkResult.kt` (result shapes and the 256 KiB budget), `SideStreams.kt`,
  `VoiceTurn.kt`, `TextTurn.kt` and `ToolCalls.kt` (`chat.send_text`), `TurnSlot.kt` (one turn at a time), `UploadForm.kt` (multipart body for `/fs/upload`), `LinkInterfaces.kt` (`LinkSocket`, `MuseHttp`).
- `pairing/` `PairingResponder.kt` (the BLE message state machine of `Scripts/muse-pair.swift`, without
  CoreBluetooth), `PairingFile.kt` (parse and validate an imported file), `PairingCheck.kt` (check a pairing with
  Muse before saving it).
- `command/` (as built) `PhoneActions.kt` (what the app implements), `PhoneDispatcher.kt` (tool name → command,
  guards, gate), `CommandGate.kt` (queue and plan limits), `ScreenText.kt` (fold), `ScreenItems.kt` (`texts`
  entries, ordering, caps, `TreeSignature`), `Settle.kt`, `KeyMap.kt`, `Geometry.kt` (`SwipeGeometry`,
  `AppMatcher`), `TextInsert.kt`, `TextTyper.kt`, `ActionResults.kt` (the shared action result),
  `ActionCommands.kt` (tap, key, swipe, back, home, open), `TypeCommand.kt`, `ScreenCommands.kt` (screen, capture,
  health), `Params.kt`, `CommandTrace.kt`.
- `plan/` `PilotPlan.kt`, `PlanText.kt`, `PlanExecutor.kt`, `RunReport.kt`.
- `cue/` `WorkCue.kt` (with `TalkPhase` and `TalkPress`), `FinishNotice.kt`.

`app` — `gg.neighbor.musedive`
- `a11y/` `PilotAccessibilityService.kt`, `ScreenTreeReader.kt`, `GestureDriver.kt`, `TextEntry.kt`,
  `GlobalKeys.kt`, `AppLauncher.kt`, `Screenshotter.kt`, `AccessibilityPhone.kt` (implements core's
  `PhoneActions`).
- `link/` `MuseLinkService.kt` (foreground service), `OkHttpLink.kt` (socket and HTTP over OkHttp),
  `PairingStore.kt` (Keystore-encrypted record).
- `talk/` `TalkController.kt`, `TalkTrigger.kt`, `VoiceRecorder.kt`, `ReplySpeaker.kt`, `TalkTileService.kt`,
  `TalkActivity.kt` (translucent trampoline, not exported; the manifest's exported `AssistEntry` alias is the
  `ACTION_ASSIST` entry).
- `pairing/` `PairingImport.kt` (Storage Access Framework), `BlePairingPeripheral.kt`.
- `cue/` `Notifications.kt` (channels), `WorkNotifier.kt`, `Tones.kt`.
- `ui/` `MainActivity.kt`, `Onboarding.kt`, `HomeScreen.kt`, `MessageField.kt`, `DetailsScreen.kt`, `PairingScreen.kt`,
  `SetupState.kt`, `Widgets.kt` (Compose).
- `AppPrefs.kt` (pause, blocked apps, disclosure, "should run"), `MuseDiveApp.kt` (shared status).

## 4. Muse protocol port

Source of truth: the iOS Swift port, which is itself a translation of Meta's Apache-2.0 Muse Gadget SDK
(`linux/src/musegadget/`, commit `6a1630e`). Port Swift → Kotlin class by class, keeping names and constants.

| iOS (Swift) | Kotlin (`core`) | Notes |
|---|---|---|
| `MuseBLEConstants`, `MuseServerHosts` | `muse/MuseHosts.kt` | Service/RX/TX UUIDs; default API base and Noise host; allow-lists `https://api.muse.ai`, `https://hatch-api.meta.ai`, `hatch.metaaivm.com`. These are the protocol's own server list, not configuration. |
| `MusePairingRecord` | `muse/MusePairingRecord.kt` | `@Serializable`, snake_case keys exactly as the iOS file: `node_id`, `access_token`, `refresh_token` (required), `username`, `api_url`, `api_url_v2`, `noise_host`, `preferred_vm_id`, `sdk_token` (optional, same defaults). |
| `MuseVM`, `MuseVMSelector` | `muse/MusePairingRecord.kt` | `sessionId`, `select`, `sanitizePreferredVM`. |
| `MuseBLEFraming`, `MuseBLEChunkAssembler` | `muse/MuseBleFraming.kt` | `0xFE` magic, 3-byte header, 160-byte packets, 255 chunks, 8 KiB message. |
| `MuseBase64URL`, `MusePairingSession`, `MusePairingError` | `muse/MusePairingSession.kt` | v5 community pairing (`confirm_app`), transcript, HKDF keys, record nonce/AAD, `encryptStatus` adds `sdk_token` on `pairing_confirmed`. |
| `MuseProto` | `muse/MuseProto.kt` | Over `ByteArray` with an explicit read cursor class instead of `inout Int`. |
| `MuseServiceType`, `MuseResetCode`, `MuseHeader`, `MuseApplicationRequest/Response`, `MuseBodyChunk`, `MuseReset`, `MuseServiceFrame`, `MuseServiceRequest/Response` | `muse/MuseEnvelopes.kt` | Field numbers and wire types unchanged; sealed class for the frame payload. |
| `MuseNoiseFrame`, `MuseNoiseFrameDecoder` | `muse/MuseNoiseFrame.kt` | 65,489-byte chunks, 256 chunks, 16 MiB assembly, 16 pending, 60 s expiry; decoder poisons on any error. The clock is injected for tests. |
| `MuseCipherState`, `MuseNoiseCrypto`, `MuseSymmetricState`, `MuseNoiseXXInitiator`, `MuseNoiseXXResponder` | `muse/MuseCipherState.kt`, `muse/MuseNoiseHandshake.kt`, `muse/MuseCrypto.kt` | `Noise_XX_25519_AESGCM_SHA256`; low-order point rejection; nonce limit 2^53−1. Key generation goes through an injectable `KeySource` so fixed-key test vectors can run. The responder stays test-only. |
| `MuseNoiseTransport` | `muse/MuseTransport.kt` | Stream ids from 1; poisons on failure; rejects request frames from the server. |
| `MuseControlFraming`, `MuseControlDecoder` | `muse/MuseControl.kt` | 256 KiB outbound, 4 MiB inbound. JSON via `kotlinx.serialization.json.JsonObject`; outbound keys sorted like `JSONSerialization.sortedKeys`. |
| `MuseVoiceNote`, `MuseChatAck`, `MuseChatRow`, `MuseChatTurn`, `VoiceEndDetector` | `muse/MuseVoice.kt` | 16 kHz mono WAV in base64, `device: mcu-wearable`, `output_modality: text`. |
| `ActiveNoiseSession`, `MuseBridge` (non-UI parts) | `link/GadgetSession.kt`, `link/GadgetConnection.kt`, `link/GadgetTools.kt`, `link/DeviceGuide.kt` | The Swift session is tied to `URLSessionWebSocketTask`; the Kotlin one runs on a `LinkSocket` interface so the whole session is testable with the test responder. |
| `muse-pair.swift` `handleMessage`/`handleProvision` | `pairing/PairingResponder.kt` | Pure state machine: returns frames to send and a record to verify. |

Crypto mapping: CryptoKit → JCA for SHA-256, HMAC-SHA256, AES-256-GCM and P-256 ECDH (`EC`/`ECDH`, uncompressed
65-byte points decoded by hand); Bouncy Castle's `org.bouncycastle.math.ec.rfc7748.X25519` for X25519, because
JCA X25519 is missing on older Android releases and one code path keeps JVM tests and devices identical. HKDF is
four lines over HMAC, as in the Swift code.

Test vectors to reuse (copied with their attribution header, as `Tests/MuseProtocolTests.swift` does):
- `link_pairing_v5.json` `community_app_v5`: device private key `…0002`, `mobile_pub`, nonces, expected
  `device_pub`, `transcript_hash`, `session_id`, `mobile_tx_key`, `mobile_rx_key`, the `client_finished`
  ciphertext/tag, and the `pairing_confirmed` round trip (its `sdk_token` is the SDK's fake `mgst_testtoken`).
- `vm-select-v1.json`: URL-label match, name is not an id, fallback to default.
- BLE chunk round trip at MTU 23; Noise XX handshake against the responder; transport request on the gadget
  service; 80 KB body splitting into two Noise chunks; response carrying a `link.invoke`.
- `Tests/MuseVoiceTests.swift`: WAV header, request body, ack and row parsing, turn rules, end detection.
- New, not on iOS: RFC 7748 X25519 vectors, and the public Noise test vectors for `Noise_XX_25519_AESGCM_SHA256`
  (fixed keys through `KeySource`), so the handshake is checked against more than our own responder.

Licensing: every ported file starts with the same header as its Swift source, adapted:
`Portions translated from the Muse Gadget SDK (<paths>, commit 6a1630e), Copyright (c) Meta Platforms, Inc. and
affiliates. Licensed under the Apache License, Version 2.0. Modified for MuseDive for Android. See NOTICE and
THIRD_PARTY_NOTICES.md.` Our own files carry `Copyright 2026 notef` and `SPDX-License-Identifier: Apache-2.0`.
`NOTICE` names the SDK; `THIRD_PARTY_NOTICES.md` (added with the first ported file) lists each Kotlin file and its
Swift/SDK origin. Nothing from ESP32 iPhone Agent (MIT) is needed on Android.

## 5. Gadget link

Same sequence as `MuseBridge.connectionLoop` and `ActiveNoiseSession.run`:

1. `GET <apiRoot>/fetch_vms` with `Authorization: Bearer <access_token>`, `X-API-Version: 1.0.0`. On 401,
   `POST <apiRoot>/device_token/refresh` with `Bearer hatch_refresh:<refresh>` and `{device_id, sdk_token?}`; save
   the rotated tokens at once (Keystore store); if refresh fails, show "pair again".
2. Select the VM (`MuseVmSelector.select`, preferred id first).
3. `wss://<noiseHost>/v1/noise?vm_id=<sessionId>` with `Authorization: Bearer <vm_auth_token>`; 4 MiB messages;
   OkHttp `pingInterval(20 s)` replaces the Swift ping task.
4. Noise XX (initiator), then `POST /api/gadget/control` on service `gadget` as an open stream.
5. `link.register` with `node_id`, `display_name: "MuseDive Android"`, `platform: "linux"` (the value the iPhone
   port uses and Muse accepts; see Risks), `version`, `device_family: "gadget"`, `model_id: "musedive-android"`,
   `metadata.model_name: "MuseDive Android"`, `is_wakeup_supported: false`, `commands_v2` (section 6).
6. Loop: `link.invoke` → dispatcher → `link.result` (`ok`, `payload` or `error`). `device.guide` is answered in the
   session. Results over 256 KiB drop `data_base64` and set `image_omitted: "exceeded_256kb_budget"`.
   Invokes are reserved in arrival order before the next frame is read (iOS uses `Task.immediate`; Kotlin uses
   `CoroutineStart.UNDISPATCHED` into the command gate).
7. `link.unpaired`/`node.unpaired` → forget the pairing; 403 → back off; other closes → back off 2 s doubling to
   20 s, reset to 2 s on success or when a new network comes up (`ConnectivityManager.NetworkCallback`).

Side streams on the same session: `POST /fs/upload` (multipart, 8 s wait) for screen JPEGs, and the voice turn's
`/chat/subscribe` + `/chat/stream` (section 8). `User-Agent: musedive-android/<versionName>`.

## 6. Commands

Tool names, parameter names, defaults and `timeout_ms` are copied from `MuseBridge.registeredCommands()`.
Descriptions are rewritten for Android where the iOS text names iOS mechanics (HID, keyboard_ext, Spotlight).

### 6.1 Shared conventions

- **Coordinates are dp** (density-independent pixels) with (0, 0) at the top-left of the full display including
  system bars, the Android counterpart of iOS logical points; typical phones are about 411 × 914. Converted to
  pixels with the display density for gestures.
- **`texts` entries** keep the iOS shape `{text, x, y, w, h}` (x, y = centre to tap; w, h = size; integers),
  ordered top to bottom (rows within 1.5 % of the height) then left to right. Optional Android-only keys appear
  only when true: `editable`, `focused`, `checked`, `selected`, `hint` (the entry is a field's hint text),
  `password` (section 7.3). Existing Muse instructions ignore unknown keys.
- **Action results** (`phone.tap`, `phone.key`, `phone.swipe`, `phone.back`, `phone.open`, `phone.home`,
  `phone.type`, `phone.run`) end like iOS `actionResult`: wait until the screen settles, then return `texts`,
  `settled` and, when known, `screen_changed`. Settling: no window-content/state/scroll accessibility event for
  250 ms, at most 2.5 s, and a screen that shows no event at all is taken as settled after 600 ms (iOS
  `ActionSettle` values, to be re-measured on real phones). `screen_changed` compares a
  signature of the visible texts and bounds before and after (`TreeSignature`).
- **Errors** keep the iOS strings where the case exists (`label not found on screen: X`, `phone.tap requires x and
  y, or label`, `unknown direction: …`, `could not open X: appNotFound`, plan failure texts from `RunReport`).
- **Queueing**: `CommandGate` runs one phone action at a time; a call waits at most
  `PhoneCommand.queueLimit(timeout, command)` with an Android table of longest runs, and is dropped if Muse
  disconnects while it waits (`another phone action is still running (queue timeout)`).
- **Not ready**: when the accessibility service is off, every `phone.*` and `camera.capture` call fails with
  `Android not ready: turn on MuseDive in Settings > Accessibility` and `device.health` says why.

### 6.2 Tool table

| Tool (timeout) | Params (same as iOS) | Android implementation | Result payload |
|---|---|---|---|
| `phone.screen` (30 s) | `include_image` (true), `upload` (true) | `ScreenTreeReader` over all interactive windows; JPEG from `takeScreenshot` (API 30+), longest side 768 px, quality 0.62; upload to `gadget-data/android-screen.jpg` | `width`, `height` (dp), `texts`; with image: `format: "jpeg-base64"`, `data_base64`; `vm_image_path` when uploaded; `image_unavailable: <reason>` when no image could be made (API < 30, secure window, rate limit) — texts still returned, `ok: true` |
| `camera.capture` (30 s) | `quality` 0.3–0.85 (0.65) | `takeScreenshot`, no tree read | `format`, `data_base64`; fails on API < 30 or a secure window |
| `phone.tap` (45 s) | `x`, `y` or `label` + `index`; `double`; `long_press_ms` 100–2000; `wait_s` 0.1–5 | Label: fold-match (exact first, then contains, iOS rules) over `texts`; `ACTION_CLICK` / `ACTION_LONG_CLICK` on the node or its nearest clickable ancestor when that ancestor contains the point, else a `dispatchGesture` tap (50 ms stroke; double = two strokes 100 ms apart; long press = one stroke of `long_press_ms`). Coordinates: gesture, clamped 2 dp inside the screen | `tapped_x`, `tapped_y`, `confirmed_pointer: true` (kept for compatibility: the touch was delivered), `width`, `height`, `via: "click_action" \| "gesture"`, + action result |
| `phone.type` (60 s) | `text` (required); `x`,`y` or `label` + `index` to tap first; `enter`; `clear`; `refocus`; `method` | Section 6.3 | `method`, `requested_method`, `length`, `committed`, `enter_sent` (when asked), `tapped_x`/`tapped_y` (when tapped), + action result; failures add `payload.stage` (`focus`, `insert`, `verify`, `enter`) |
| `phone.key` (15 s) | `key` (name or combo joined by `+`) | `KeyMap` (section 6.4) | `key`, `via`, + action result |
| `phone.swipe` (30 s) | `direction` or `from_x`,`from_y`,`to_x`,`to_y`; `speed` 1–40 (12) | `SwipeGeometry` keeps the iOS geometry (`down` = finger from 68 % to 32 % of the height at mid-width, `left` = 80 % → 20 %, …), one `dispatchGesture` stroke; duration = 3600 / speed ms, clamped 90–1500 (12 → 300 ms) | action result |
| `phone.back` (20 s) | — | `GLOBAL_ACTION_BACK` | action result |
| `phone.home` (30 s) | — | `GLOBAL_ACTION_HOME`; verified when the active window belongs to the default launcher (`ACTION_MAIN`/`CATEGORY_HOME` resolve) | `outcome` (`verified`/`not_verified`), `reason` (`ok`/`homeNotReached`), + action result |
| `phone.open` (45 s) | `name` | `AppMatcher` over launcher activities (`<queries>` for `MAIN`/`LAUNCHER`, no `QUERY_ALL_PACKAGES`): folded exact label, then package name, then unique contains; launched with `startActivity` from the accessibility service (exempt from background-launch limits); verified when a window of that package becomes active (8 s) | `opened`, `package`, `outcome`, `reason`, + action result; failure `could not open X: appNotFound` + up to 5 closest labels, or `appNotOpened` |
| `phone.run` (120 s) | `plan` (`ADVPILOT 1` … `END`) | `PlanText.parse` ported verbatim; `PlanExecutor` ported with Android steps (6.5) | `outcome`, `reason`, `failed_step`, + action result; failure text from `RunReport.failureText` |
| `device.health` (15 s) | — | Local state | `ready`, `platform: "android"`, `sdk_int`, `accessibility_enabled`, `screen_sharing` (= can read the screen, for iOS-trained prompts), `screenshot_supported`, `ime_access` (API 33 input method available), `muse_connected`, `screen_width`, `screen_height` |
| `device.guide` (15 s) | — | Answered by the session | `format: "markdown"`, `guide`: Android version of `deviceGuide` (Observe → Act → Verify, dp coordinates, typing, no lock screen) |

### 6.3 `phone.type`

1. Focus: with `label` or `x`,`y`, tap first (as `phone.tap`, `focus: true`, no settle wait beyond 2.5 s). Then
   take the input-focused node (`findFocus(FOCUS_INPUT)`); fail with stage `focus` if none is editable.
2. Insert, by method. `auto` (default) tries `set_text` → `paste` → `ime` until one is verified:
   - `set_text`: `TextInsert` computes the new value as iOS typing would leave it: replace the selection (or insert
     at the caret) in the current text, treating hint text as empty (`isShowingHintText`); `clear: true` replaces
     everything. `ACTION_SET_TEXT`, then `ACTION_SET_SELECTION` to put the caret after the insertion.
   - `paste`: put the text on the clipboard marked sensitive (`ClipDescription.EXTRA_IS_SENSITIVE`, API 33) and
     `ACTION_PASTE`; with `clear`, select all first. The previous clip cannot be restored (background apps cannot
     read the clipboard), which the onboarding text says.
   - `ime` (API 33+): `AccessibilityService.getInputMethod().currentInputConnection.commitText`, which works with any
     keyboard, Compose and most WebViews.
   - iOS method names map so old instructions still work: `keyboard_ext` → `set_text`, `clipboard_hop` → `paste`,
     `hid`/`romaji` → `ime` (or `set_text` below API 33). `refocus` is accepted and ignored (no app hop on Android).
3. Verify: re-read the node; `committed: true` when its text now equals (`set_text`) or contains (`paste`, `ime`)
   the expected value. Unlike iOS there is no fuzzy OCR match; a mismatch is stage `verify`.
4. Enter, only after a verified insert: the field's own `ACTION_IME_ENTER` (API 30+, runs its Send/Search/Next
   action, `via: "ime_enter_action"`) when the field offers it, else an input-method `KEYCODE_ENTER` key event
   (API 33+, `via: "ime_key"`); otherwise `enter_sent: false` with the hint `tap the send button`. (As built: the
   field's action comes first because it works without a keyboard on screen.)

### 6.4 `phone.key`

| Key names | Android |
|---|---|
| `enter`, `return` | as `phone.type` step 4 |
| `backspace`, `delete` | API 33: input-method `KEYCODE_DEL`; else `set_text` without the character before the caret |
| `tab`, `space` | API 33: input-method key event; else focus next / `set_text` |
| `up`, `down`, `left`, `right` | API 33: input-method D-pad keys; else left/right move the caret (`ACTION_NEXT/PREVIOUS_AT_MOVEMENT_GRANULARITY`), up/down unsupported |
| `cmd+a`/`ctrl+a`, `cmd+c`, `cmd+x`, `cmd+v` (and `ctrl+`) | `ACTION_SET_SELECTION` (all), `ACTION_COPY`, `ACTION_CUT`, `ACTION_PASTE` |
| `esc`, `escape`, `back` | `GLOBAL_ACTION_BACK` |
| `home`, `cmd+h` | `GLOBAL_ACTION_HOME` |
| `recents`, `app_switcher` | `GLOBAL_ACTION_RECENTS` |
| `notifications`, `quick_settings` | `GLOBAL_ACTION_NOTIFICATIONS`, `GLOBAL_ACTION_QUICK_SETTINGS` |
| `power`, `lock`, `screenshot` | `GLOBAL_ACTION_POWER_DIALOG`, `GLOBAL_ACTION_LOCK_SCREEN` (28), `GLOBAL_ACTION_TAKE_SCREENSHOT` (28) |
| anything else (`cmd+space`, volume, …) | error `unsupported key on Android: <key>` listing the supported names |

### 6.5 `phone.run`

Plan text, limits (16 steps, 4 alternatives, 40-character labels, WAIT 0.2–5 s) and `RunReport` reasons are
identical, so a plan written for the iPhone parses the same. Steps on Android: `HOME` and `OPEN` as the tools;
`TAP` = exact folded label (alternatives allowed), waiting up to 3 s for it, `labelAmbiguous` when several match,
then click as `phone.tap`; `SEE` = wait for a label (`notSeen`); `BACK`; `SCROLL UP|DOWN` =
`ACTION_SCROLL_BACKWARD/FORWARD` on the largest visible scrollable node, else the swipe gesture; `WAIT`; `TYPE` =
`phone.type` `auto` (Unicode allowed on Android; the parser still rejects control characters); `ENTER`. Every step
waits for the screen to settle and checks its effect before the next one, as the iOS executor does; reasons that
cannot happen on Android (`pointerNotConfirmed`, `captureLost`) are never produced. The executor runs against
core's `PhoneActions` interface, so it is tested with fakes.

## 7. Accessibility service

### 7.1 Configuration (`res/xml/accessibility_service_config.xml`)

- Events: `typeWindowStateChanged|typeWindowContentChanged|typeWindowsChanged|typeViewScrolled|typeViewFocused`,
  `notificationTimeout` 100 ms. Events are only counted and time-stamped for settling; their text is not read.
- Flags: `flagRetrieveInteractiveWindows`, `flagIncludeNotImportantViews`, `flagRequestAccessibilityButton`,
  `flagInputMethodEditor` (API 33). Capabilities: `canRetrieveWindowContent`, `canPerformGestures`,
  `canTakeScreenshot` (API 30). `isAccessibilityTool="false"` (MuseDive is not an assistive tool for disabilities,
  and must say so on Play).
- `android:description` and `android:summary` restate the disclosure of section 11.

### 7.2 What it reads

Only when a Muse command needs it: the windows returned by `getWindows()` (applications, system UI such as the
notification shade, dialogs), including MuseDive's own windows (as built: so Muse can see and use them, and the
debug test target in the same package stays readable), skipping accessibility overlays and the keyboard window (reported only as
`keyboard_visible`). Per node: `text`, else `contentDescription`; for empty editable fields the hint text
(`hint: true`); `getBoundsInScreen` clipped to its window and the display; state flags in 6.1. Zero-size,
invisible (`isVisibleToUser == false`) and duplicate nodes (a parent repeating its child's text over the same
area) are dropped. At most 300 entries and 200 characters per entry, so a result stays well inside Muse's 256 KiB
control budget. Screenshots only when `phone.screen` asks for an image or `camera.capture` is called.

### 7.3 Privacy and security rules

- Password fields (`isPassword`) are never read: the entry becomes `{"text": "[password field]", "password": true,
  …bounds}` so Muse can tap the field but never sees its content; `phone.type` may still type into it when Muse
  asks (the owner's request).
- Nothing read from the screen is stored, logged or sent anywhere except in the `link.result` to the owner's Muse
  VM for the command that asked. Logs follow iOS `CommandTrace`: command name, outcome code, timing; never screen
  text, typed text, app names or coordinates. Release builds log nothing else.
- Windows with `FLAG_SECURE`: the system already blocks screenshots (we return `image_unavailable:
  secure_window`). The accessibility tree of a secure window is still readable and Android gives no flag to detect
  it, so the owner can list apps MuseDive must never read or act in (`Settings → Blocked apps`); commands on such
  a screen fail with `blocked by the owner's settings`. Suggested defaults during onboarding: the device's password
  manager and banking apps the owner picks.
- A "Pause" switch (home screen and notification action) makes every command fail with
  `paused by the owner` without disconnecting.
- While Muse is acting, the ongoing notification says so and offers **Stop**, which empties the command gate.
- No analytics, crash reporting or third-party SDKs. `allowBackup="false"` and `dataExtractionRules` exclude all
  app data, so pairing tokens never reach cloud backups or device transfer.

## 8. Talking to Muse

### 8.1 Triggers (chosen)

| Trigger | Why | How |
|---|---|---|
| **Floating Muse** (primary) | Talk without leaving the current app | Tap to talk, hold to hide, drag to an edge to tuck away. Tap the tucked face to restore it. |
| **Accessibility button / shortcut** (optional) | The Android counterpart of the AssistiveTouch round button: always on screen, works over any app, needs no extra permission | `AccessibilityButtonController` callback in `PilotAccessibilityService` (API 26; floating button on gesture navigation, nav-bar button otherwise; the owner may choose the volume-key shortcut instead) |
| **MUSE Quick Settings tile** | Show or hide the avatar without starting a voice turn or stopping the link | `TalkTileService`; `StatusBarManager.requestAddTileService` offers it in onboarding (API 33) |
| **Notification action "Talk"** | Always present while ready | Action on the foreground-service notification |
| **Assist app** (optional) | Long-press power/home, familiar | The exported `AssistEntry` alias of `TalkActivity` handles `android.intent.action.ASSIST` (it acts only while MuseDive holds the assistant role and the link has not been quit); the owner picks MuseDive in Settings → Default apps → Digital assistant (the assistant role cannot be requested by dialog). Whether an `ACTION_ASSIST` activity alone qualifies is checked on the emulator first; if a full `VoiceInteractionService` is required, this trigger moves to a later milestone. |
| **Text field on the home screen** | Asking where speaking is no option; needs no microphone | `MessageField`; starts a written turn (8.4) |

Press rules follow the iPhone's round button (it stays on the current screen, one press): idle → start
listening; listening → send now; Muse working → start another turn ("say more"), without stopping Muse's work;
speaking → stop speaking and listen.

### 8.2 Microphone in the background

Android only lets a foreground service use the microphone if it was started while the app was visible. So:
- The owner presses **Start** in the app; `MuseLinkService` starts with types `specialUse|microphone`. From then on
  every trigger records directly inside the service: the screen stays as it is.
- After a reboot or process death the link restarts from `PilotAccessibilityService.onServiceConnected` (exempt
  from background-start limits) with `specialUse` only. The next trigger then goes through `TalkActivity`, a
  translucent activity (accessibility services, tiles, notifications and Assist may all launch activities), which
  re-promotes the service to include `microphone`, starts recording and finishes at once, so the app below shows
  again.

### 8.3 A turn

1. Start cue (short tone, ongoing notification "Listening…"), audio focus `GAIN_TRANSIENT_EXCLUSIVE`.
2. `AudioRecord`, `VOICE_RECOGNITION` source, 16 kHz mono PCM16; the first 300 ms are dropped so the start tone is
   not sent (iOS drops 0.4 s). `VoiceEndDetector` ends the note after 1.2 s of quiet following speech, or at 20 s;
   its speech level (700) is retuned on the emulator and listed as a tunable.
3. The first voice turn saves a random UUID v4 in app preferences. All triggers reuse it as the
   `session_id` of both `/chat/subscribe` and `/chat/stream`, across reconnects and restarts.
   On a 404 the first note creates the side chat, then only the subscription is retried.
   An acknowledgement must confirm the same thread. Only events for that thread can be spoken.
   There is no unscoped retry. Clearing app data or reinstalling loses the identifier.
4. Each finished reply is spoken with `TextToSpeech` (Japanese voice when the text contains kana/kanji, else the
   device locale; markdown stripped with `FinishNotice.message` rules) with `GAIN_TRANSIENT_MAY_DUCK`.
5. The turn ends 4 s after the last reply or 60 s without one (`replyTimeout`, `settleAfterReply`). Muse's
   `phone.*` calls during the turn run normally; recording never overlaps them.

### 8.4 A written turn

`chat.send_text` (Android only) lets a Muse in another chat hand this phone's chat a task in writing. `TextTurn` sends
it over the same session and side chat as a spoken turn, without the microphone; the replies are spoken, shown and
returned. Differences from 8.3:
- It ends when Muse is done, not 4 s after its first reply: "opening it now" is followed by minutes of tool calls, and
  the caller needs the outcome. `VoiceTurn` watches the link's tool calls (`ToolCalls`) and Muse's `agent.status` and
  `task.status` rows, as the SDK's `MuseTurn` does.
- The caller hears back within the tool's timeout in any case; the turn goes on without it.
- There is one turn at a time (`TurnSlot`). The owner's talk press ends a written turn, also when only its speech is
  left. Pause and Stop end any turn, spoken or written: listening stops without sending, and a reply that comes later
  is neither shown nor spoken.

The owner starts the same turn from the home screen's text field. It takes the place of the turn before, as a talk
press does. The field shows while the link runs, and can send once the link is up. Words that never reached Muse come
back to the field (`AppStatus.unsent`), also when Pause, Stop or a new turn cut theirs short; when Muse may have them, a notice says so and sending again is left to the owner.
With the keyboard open, the large Stop key at the bottom (it ends the link) is hidden, so it is not hit by mistake.

## 9. Working and finished cues

Port `WorkCue` (6 s quiet between jobs, 2.5 s reply grace, 30 s longest wait) and `FinishNotice` (140-character
one-line message):
- First `phone.*` of a job → ongoing silent notification "Muse is working…" / 「Muse が操作中…」 with Stop.
- Job finished → the ongoing notice is replaced by a result notification on a sound channel: title "Muse" with
  Muse's last reply when it said something after its last job, else "Done ✓" / 「できたよ ✓」 or "Stopped ✕" /
  「とまったよ ✕」, body "Muse finished on your phone" / 「Muse の操作がおわりました」. Never 「完了」.
- MuseDive in the foreground → in-app banner and sound instead of a notification. While listening → no cue.
- Channels: `talk` (low, silent, ongoing), `result` (default importance, short sound), `link` (min, the
  foreground-service notification). Strings in `values/` and `values-ja/`.

## 10. Pairing

Pairing yields a `MusePairingRecord`. It is stored as JSON encrypted with an AES-256-GCM key in the Android
Keystore (`PairingStore`), never in plain files, logs or backups. One record per phone: **an iPhone's pairing file
must not be reused** (same `node_id` and rotating refresh token would knock the other phone off); onboarding and
the import screen say so.

### 10.1 File import (implemented first)

- Source: `Scripts/muse-pair.sh` on a Mac (Mac advertises, the owner's Muse app pairs, the script writes
  `muse-pairing.json`), the same format and flow as for the iPhone, run with a separate output file for Android.
- `ACTION_OPEN_DOCUMENT` (`application/json`, `*/*`), read once, `PairingFile.parse`: required keys non-empty,
  hosts in the allow-list (otherwise rejected, not silently replaced), `preferred_vm_id` sanitised, size ≤ 16 KiB.
- Verify with `GET /fetch_vms` (and refresh on 401) before saving; show the VM name only.
- Then offer to delete the source document (`DocumentsContract.deleteDocument` when the provider supports it) and
  remind the owner to delete copies elsewhere.

### 10.2 BLE peripheral pairing (when the Muse app runs on another device)

Design ported from `Scripts/muse-pair.swift`; all message handling sits in `core/pairing/PairingResponder` and is
tested with the v5 vectors.
- Owner pastes their SDK token (`mgst_…`, entered in the app, stored with the record, never shown again).
- Identity per pairing: `node_id = gadget-<6 hex>`, `mac = 02:ad:70:xx:xx:xx` (locally administered, random),
  `device_id = hatch-link:<mac>`, firmware `version` = app version.
- `BluetoothGattServer`: service `7fdd3d1c-…240c`, RX `4d593029-…9b01` (write, write without response, prepared
  writes appended by offset), TX `d75dc4ca-…5b6c` (read, notify, CCCD). Notifications are sent one at a time on
  `onNotificationSent`, chunked by `MuseBleFraming` at the negotiated MTU (`onMtuChanged`, capped at 185).
- `BluetoothLeAdvertiser`: connectable, the 128-bit service UUID in the advertisement, the device name in the scan
  response. Android cannot advertise a custom local name like macOS's `MG-mac` without renaming the whole phone
  (see Risks).
- Messages: `pairing_client_hello` → `pairing_ready`; `pairing_encrypted` → decrypt → `pairing_client_finished` →
  `pairing_confirmed` (with `sdk_token`); `get_device_info`; encrypted `wifi_scan` → one fake network;
  `provision_v2` → validate tokens and hosts → verify `/fetch_vms` → save → `auth_ok`. Plaintext sensitive actions
  are refused exactly as the Mac script does.
- Permissions: `BLUETOOTH_ADVERTISE` + `BLUETOOTH_CONNECT` (API 31+), `BLUETOOTH`/`BLUETOOTH_ADMIN`
  (`maxSdkVersion="30"`). Advertising stops on success, cancel, or after 10 minutes.
- A phone cannot pair with a Muse app running on itself over BLE (it cannot connect to its own advertisement), which
  is why 10.1 exists.

## 11. Onboarding

One screen per step, each skippable later from Settings; progress is computed from live state (as iOS
`SetupProgress`), not stored flags.

1. **Welcome**: what MuseDive does, in two sentences.
2. **Disclosure (Google Play prominent disclosure)**, shown before any settings screen: what is collected (text
   and positions of what is on screen, screenshots when Muse asks, text you ask it to type), why (so Muse can do
   what you ask on your phone), where it goes (only your own Muse, only for the command that needs it; nothing is
   stored or shared; password fields are never read), and how to stop (Pause, Stop, turn the service off).
   Buttons **Agree** / **Not now**; no accessibility step without Agree.
3. **Accessibility**: open the service's details screen where available, else Settings → Accessibility; detect
   enabling via `AccessibilityManager`. For sideloaded installs on Android 13+, explain "Allow restricted
   settings" (App info → ⋮) first, since the switch is greyed out until then.
4. **Microphone** (`RECORD_AUDIO`).
5. **Notifications** (`POST_NOTIFICATIONS`, API 33+).
6. **Battery**: explain, then open `ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS` (no special permission); link to
   help for vendors with extra killers.
7. **Pairing**: import a file (10.1) or pair with Muse on another device (10.2).
8. **Talk button**: show the accessibility-button setting, offer the QS tile, optionally the Assist app.
9. **Start**: starts `MuseLinkService` from the foreground (8.2) and shows "Ready — Muse can use this phone".

## 12. Foreground service and reconnection

- `MuseLinkService` runs while the owner has pressed Start: it holds the gadget session, the talk controller and
  the command gate. Type `specialUse` (subtype property: "keeps the owner's Muse gadget link open so Muse can
  operate the phone on request") plus `microphone` (8.2). `dataSync` is avoided because Android 15 limits it to 6 h
  a day; `connectedDevice` does not fit a cloud link.
- Its notification shows the state (connecting / ready / Muse working / paused) with **Talk**, **Pause** and
  **Stop** actions.
- Reconnection per section 5, plus: network regained → reconnect now; Muse said unpaired → stop and ask to pair;
  token refresh failed → stop and ask to pair. The accessibility service restarts the link after reboot if it was
  running before (stored "should run" flag), without the microphone type until the next visible start.
- The accessibility service and the link service share one process; the dispatcher reaches the service through a
  process-wide holder that is cleared in `onUnbind`/`onDestroy`.

## 13. SDK levels

- **targetSdk 36** (owner's choice). Implications handled: edge-to-edge always on (Compose insets), predictive back,
  foreground-service type rules (34+), restricted settings for sideloads (33+).
- **minSdk 26** (Android 8.0). It is the lowest level where the core features need no workaround: notification
  channels and `startForegroundService` (26), continued gesture strokes and the accessibility button (26),
  `dispatchGesture` (24), hint-text detection (26), JCA P-256 ECDH, and BLE advertising (21). Going lower would lose
  the accessibility button and channels; going to 30 for screenshots would drop many still-used phones for a
  feature that is optional. Gated features: `takeScreenshot` (30), `ACTION_IME_ENTER` (30), accessibility input
  method and D-pad global actions (33), `POST_NOTIFICATIONS` and tile prompt (33), `BLUETOOTH_ADVERTISE` (31).
- **compileSdk 36** for now, so the project builds with the android-35/36 platforms; current AndroidX/OkHttp releases
  need compileSdk 37, so the catalog pins the newest releases that compile against 36 (see the catalog comment).
  Moving to compileSdk 37 later does not change targetSdk.

## 14. Dependencies (kept few)

| Library | Where | Why |
|---|---|---|
| kotlinx-coroutines | core, app | Session, gate, timeouts |
| kotlinx-serialization-json | core | Pairing record and dynamic JSON payloads |
| Bouncy Castle `bcprov-jdk18on` | core | X25519 and the P-256 curve parameters for point checks (R8 strips the rest in release) |
| OkHttp | app | WebSocket + HTTPS (`fetch_vms`, refresh) |
| Compose BOM, material3, activity-compose | app | UI |
| kotlin-test, JUnit Jupiter, coroutines-test | tests | Unit tests |

Deliberately not used: AppCompat, Hilt/Dagger, Retrofit, Room, Firebase or any analytics/crash SDK,
`androidx.security:security-crypto` (deprecated; the Keystore is used directly), ML Kit. Versions are pinned in
`gradle/libs.versions.toml`; the wrapper pins Gradle 9.6.1 with its SHA-256 (AGP 9.5 needs Gradle 9.6+).

## 15. Testing

- `./gradlew test`: core unit tests, written before the code they cover — protocol vectors (section 4), session
  against the in-memory Noise responder (register, invoke, result, size budget, unpaired, reset), pairing responder,
  `PlanText` (port of `PlanTextTests`), executor with fake phone/screen, `TextInsert`, `KeyMap`, `SwipeGeometry`,
  `ScreenItems` ordering/caps/password redaction, `AppMatcher`, `CommandGate`, `WorkCue`, `FinishNotice`, and a
  guard that `core` has no `android.*` import.
- Emulator only (android-35 image; never a real phone from automation): instrumented tests drive a debug-only
  test-target activity (fields, buttons, a list, a password field) through the real accessibility service, which is
  enabled with `adb shell settings put secure enabled_accessibility_services`. As built, the tests call
  `PhoneDispatcher` in the test process directly (no exported entry point accepts commands):
  `ANDROID_SERIAL=<emulator> ./gradlew :app:connectedDebugAndroidTest`.
- Muse itself: a JVM smoke client (like `Scripts/MuseSmoke.swift`) can be added later to run the session against
  the real VM from a Mac with an Android pairing file; that needs the owner's go-ahead.

## 16. Open risks

1. **Google Play policy**: the Accessibility API policy requires the prominent disclosure (planned) and, in recent
   versions, forbids using the API to autonomously initiate, plan and execute actions. MuseDive acts on the owner's
   spoken request, but review may still refuse it. Plan for GitHub releases/sideloading first; check the policy
   text before any Play submission.
2. **Restricted settings** on sideloaded installs (Android 13+) add a confusing step; covered in onboarding.
3. **`link.register` values**: `platform: "linux"` and a new `model_id` are untested with Muse for Android; if Muse
   rejects them, fall back to the iPhone's accepted values except the name.
4. **BLE pairing**: the Muse app's scanner may filter on a local name (`MuseGadget…`/`MG-…`) that Android cannot set
   without renaming the phone; OEM GATT-server quirks; cannot be tested on the emulator. Needs a real-device test
   with the owner's approval. File import does not depend on it.
5. **Text entry coverage**: `ACTION_SET_TEXT` behaves differently in Compose, WebView, Flutter and React Native
   fields; the paste and input-method fallbacks cover most, games and canvas views none.
6. **Apps without an accessibility tree** give empty `texts`; Muse must fall back to images and coordinates.
   On-device OCR (e.g. ML Kit) would add a large dependency; deferred.
7. **Secure screens**: their text is readable through accessibility; mitigated only by the owner's block list.
8. **Background limits**: vendor battery managers may still kill the service; the microphone needs the visible
   start described in 8.2.
9. **Screenshots**: API 30+ only and rate-limited by the system; `phone.screen` degrades to texts.
10. **Shared pairing**: reusing the iPhone's pairing file would make the two phones fight over one node; the app
    can only warn.
11. **Tuned values** copied from iOS (settle 250 ms/2.5 s, speech level 700, quiet 1.2 s, WorkCue timings) need
    re-measuring on Android.
12. **Assist trigger**: the digital-assistant setting may list only apps with a `VoiceInteractionService`
    (8.1); the other three triggers do not depend on it.
13. **Toolchain**: `./gradlew` needs a JDK 17 or newer (`JAVA_HOME`, or `java` on `PATH`; README).

## 17. Milestones

1. `core/muse`: protocol port with all vectors green.
2. `core/link` + app link: pairing file import, Keystore store, foreground service, `device.health`,
   `device.guide`, reconnection.
3. Accessibility service: `phone.screen`, `camera.capture`, `phone.tap`, `phone.swipe`, `phone.back`,
   `phone.home`, `phone.open`, `phone.key`, `phone.type`; emulator tests.
4. `phone.run` executor.
5. Talking: triggers, recording, voice turn, TTS, cues.
6. BLE peripheral pairing.
7. Onboarding polish, Japanese strings, `docs/API-REFERENCE.md` for the tools, `THIRD_PARTY_NOTICES.md`.
