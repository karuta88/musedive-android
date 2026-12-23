# app

Created: 2026-12-16

Purpose: the Android app. It adapts Android APIs (accessibility service, foreground service, audio, Bluetooth,
notifications) to the interfaces in `core` and holds the UI. UI text is English in `res/values/strings.xml` with
the Japanese translation in `res/values-ja/strings.xml`.

Package `gg.neighbor.musedive` under `src/main/kotlin/gg/neighbor/musedive/`:

| Path | Contents |
|---|---|
| `MuseDiveApp.kt` | `Application`: shared prefs, pairing store and live status (link, talk, banner, command trace) |
| `AppPrefs.kt` | Pause, blocked apps, disclosure agreement, "should run" flag |
| `a11y/PilotAccessibilityService.kt` | The accessibility service: event times for settling, accessibility button → talk, link restart after reboot |
| `a11y/AccessibilityPhone.kt` | Implements core's `PhoneActions` with the pieces below |
| `a11y/ScreenTreeReader.kt`, `DisplayInfo.kt` | Windows → `texts` entries (covered items dropped, keyboard only as `keyboard_visible`); display size in dp |
| `a11y/GestureDriver.kt`, `GlobalKeys.kt` | Click actions and gestures; global actions and key names |
| `a11y/TextEntry.kt` | Set text, paste, input-method commit, Enter |
| `a11y/AppLauncher.kt`, `Screenshotter.kt` | Launcher apps and launching; JPEG screenshots (Android 11+) |
| `link/MuseLinkService.kt` | Foreground service: gadget link, reconnection, command dispatcher, talk controller, notification |
| `link/OkHttpLink.kt` | WebSocket and HTTPS for core's link interfaces |
| `link/PairingStore.kt` | Pairing record encrypted with an Android Keystore AES-GCM key |
| `talk/TalkController.kt`, `TalkTrigger.kt` | One turn at a time: spoken (record → Muse → spoken replies) or written (`chat.send_text`); the press rules |
| `talk/VoiceRecorder.kt`, `ReplySpeaker.kt` | Microphone capture with end-of-speech; text-to-speech |
| `talk/TalkActivity.kt`, `TalkTileService.kt` | Invisible, non-exported trampoline that lets the service use the microphone (the exported `AssistEntry` alias is the Assist entry); Quick Settings tile |
| `cue/Notifications.kt`, `WorkNotifier.kt`, `Tones.kt` | Channels and notifications; "Muse is working…" and "Done ✓"; short tones |
| `pairing/PairingImport.kt`, `BlePairingPeripheral.kt` | Pairing file import (checked with Muse first); Bluetooth pairing peripheral |
| `ui/` | Compose screens: `MainActivity.kt`, `Onboarding.kt` (9 steps), `HomeScreen.kt`, `MessageField.kt`, `DetailsScreen.kt`, `PairingScreen.kt`, `SetupState.kt`, `Widgets.kt` |

Other files:

| Path | Contents |
|---|---|
| `src/main/AndroidManifest.xml` | Permissions, services, `<queries>` for launcher apps, home and text-to-speech |
| `src/main/res/xml/accessibility_service_config.xml` | Accessibility service flags and capabilities |
| `src/main/res/xml/data_extraction_rules.xml` | Keeps all app data out of backups and device transfer |
| `src/debug/` | Debug-only `TestTargetActivity` (fields, buttons, a password field, a list) for emulator tests |
| `src/androidTest/` | `AccessibilityCommandsTest`: drives the real accessibility service on an emulator |
