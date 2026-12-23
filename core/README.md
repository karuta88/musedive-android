# core

Created: 2026-12-16

Purpose: everything that can be decided without Android, in plain Kotlin on the JVM, so it is unit-tested on a
Mac with `./gradlew :core:test`. No `android.*` imports (`NoAndroidImportsTest` checks this).

Package `gg.neighbor.musedive.core` (see `docs/DESIGN.md` sections 3 to 5):

| Path | Contents |
|---|---|
| `GadgetIdentity.kt` | The name and model id this phone registers with Muse |
| `muse/` | Port of the Muse Gadget SDK protocol (via MuseDive for iPhone's Swift port) |
| `muse/MuseProto.kt`, `MuseEnvelopes.kt` | Protobuf wire helpers; Header, ApplicationRequest/Response, BodyChunk, Reset, ServiceFrame, ServiceRequest/Response |
| `muse/MuseNoiseFrame.kt` | Noise chunk split and reassembly (limits, expiry, poisoning) |
| `muse/MuseCrypto.kt` | SHA-256, HMAC, HKDF, AES-GCM (JCA); X25519 and P-256 point checks (Bouncy Castle); P-256 ECDH (JCA) |
| `muse/MuseCipherState.kt`, `MuseNoiseHandshake.kt` | `Noise_XX_25519_AESGCM_SHA256` cipher/symmetric state and the gadget's initiator |
| `muse/MuseTransport.kt`, `MuseControl.kt`, `MuseJson.kt` | Streams over Noise; u32-LE JSON control framing; sorted-key JSON helpers |
| `muse/MuseHosts.kt`, `MusePairingRecord.kt` | Protocol server list; the pairing record (same JSON keys as the iPhone's file); VM selection |
| `muse/MuseBleFraming.kt`, `MusePairingSession.kt` | BLE chunking; pairing protocol v5 (community, `confirm_app`) |
| `muse/MuseVoice.kt` | Voice note body, chat ack/rows, turn bookkeeping, end-of-speech detection |
| `link/GadgetSession.kt`, `SideStreams.kt` | One gadget connection: handshake, `link.register`, `link.invoke` → `link.result`, uploads and reply streams |
| `link/GadgetConnection.kt` | `/fetch_vms`, token refresh, VM choice, reconnect with backoff |
| `link/GadgetTools.kt`, `DeviceGuide.kt` | `commands_v2` (same names and parameters as the iPhone, plus `chat.send_text`) and the `device.guide` Markdown |
| `link/MuseApi.kt`, `LinkResult.kt`, `UploadForm.kt` | REST requests and replies, register params; result budget; `/fs/upload` body |
| `link/VoiceTurn.kt` | A spoken or written turn over the session (`/chat/subscribe`, `/chat/stream`) |
| `link/TurnSlot.kt` | One turn at a time, the owner first; what Pause and Stop end, speech included |
| `link/TextTurn.kt`, `ToolCalls.kt` | `chat.send_text`: what its caller is told, and when; Muse's tool calls on the link |
| `link/LinkInterfaces.kt` | What the app implements: `LinkSocket`, `LinkSocketFactory`, `MuseHttp` |
| `pairing/PairingFile.kt` | Import of the Mac script's `muse-pairing.json` |
| `pairing/PairingCheck.kt` | Checks a pairing with Muse before it is saved; keeps tokens rotated during the check |
| `pairing/PairingResponder.kt` | BLE setup message handling (the Mac script's logic without Bluetooth) |
| `plan/PilotPlan.kt`, `PlanText.kt` | The `ADVPILOT 1` plan language (parser and canonical text) |
| `plan/PlanExecutor.kt`, `RunReport.kt` | Runs a plan against `PhoneActions`; outcomes, reasons and failure texts |
| `command/PhoneActions.kt` | What the app implements: screen snapshot, gestures, global actions, apps, screenshots, text fields |
| `command/PhoneDispatcher.kt` | Tool name → command; not-ready, pause and blocked-app guards (any visible window); one action at a time (`CommandGate.kt`) |
| `command/ActionCommands.kt`, `TypeCommand.kt`, `ScreenCommands.kt` | tap, key, swipe, back, home, open; type; screen, capture, health |
| `command/ActionResults.kt`, `Settle.kt` | The shared action result (texts, settled, screen_changed); waiting for a still screen |
| `command/ScreenItems.kt`, `ScreenText.kt` | `texts` entries (order, caps, password redaction, change signature); label matching |
| `command/TextInsert.kt`, `TextTyper.kt` | Typing methods and their fallback order, read-back check |
| `command/KeyMap.kt`, `Geometry.kt`, `Params.kt` | Key names; swipe geometry and app-name matching; parameter reading |
| `command/ScrollPick.kt` | Which scrollable view an up/down scroll moves (never a sideways pager) |
| `command/CommandTrace.kt` | Last commands for the Details screen (name, result code, duration; no screen text) |
| `cue/WorkCue.kt`, `FinishNotice.kt` | When "Muse is working…" and "Done ✓" show; talk-press rules; the finished message |

Tests under `src/test/` reuse the iPhone app's vectors (SDK `link_pairing_v5.json`, `vm-select-v1.json`, voice and
plan cases) plus published vectors: RFC 7748, RFC 5869, NIST GCM, and cacophony's `Noise_XX_25519_AESGCM_SHA256`.
All tokens in tests are fake. `FakeMuseVm` (tests) plays the Muse VM end of a link in memory, and `FakePhone`
(tests) a phone screen for the command and plan tests.
