# MuseDive for Android

[日本語](README.ja.md)

Talk to Muse and let it use your Android phone. MuseDive registers the phone with your own Muse as a gadget
("MuseDive Android") and carries out Muse's `phone.*` commands through an Android accessibility service: it reads
the on-screen text, taps, swipes, types (Japanese and emoji included) and opens apps.

**[Get MuseDive for Android on GitHub Releases](https://github.com/notef-neighbor/musedive-android/releases)** · [Design](docs/DESIGN.md) · [Tools](docs/API-REFERENCE.md)

This independent community project requires your own Muse. No ESP32 board is needed. To pair with Muse on the same phone, use a trusted Mac and USB cable once. See [Pair with Muse](#pair-with-muse). The app is under development. Check the active screen before asking Muse to perform sensitive actions.

**Privacy.** When requested, screen content, screenshots and voice input can be sent to your Muse on Meta's servers. The latest uploaded screen image stays in your Muse until replaced. Exclude sensitive apps in Details. Pause in the notification or disable MuseDive in Android accessibility settings to stop control. Keep pairing files and SDK tokens private.

## Build from source

For the animated avatar, install Android NDK 27.2.12479018 and see [avatar](avatar/README.md). The debug APK and the published APK have different signing keys. Switching between them requires a fresh install and pairing.

Requirements: JDK 17 or newer (`JAVA_HOME` set, or `java` on `PATH`), Android SDK with platform android-36
(`local.properties` with `sdk.dir=…`, or `ANDROID_HOME`).

```sh
./gradlew test assembleDebug
```

The APK is `app/build/outputs/apk/debug/app-debug.apk`. The wrapper downloads its pinned Gradle version; dependency
versions are pinned in `gradle/libs.versions.toml`.

## Install

For the signed build, download the APK from Releases, compare its SHA-256 against the release checksum, then open the APK on your phone. The following debug instructions are for developers.

Android 8.0 (API 26) or later. Screenshots for Muse need Android 11, the keyboard-independent typing method
Android 13.

- With a USB cable and developer options on: `adb install -r app/build/outputs/apk/debug/app-debug.apk`.
- Or copy the APK to the phone and open it (allow "Install unknown apps" for the file manager when asked).

On Android 13 and later, an app installed outside Google Play cannot turn on its accessibility service until you
allow it: Settings › Apps › MuseDive › ⋮ › **Allow restricted settings**. The setup screen says so at that step.

## Set up (in the app)

1. **Welcome**.
2. **What MuseDive reads, and why**: read it and tap **Agree** (nothing is turned on before this).
3. **Accessibility**: turn on MuseDive in Settings › Accessibility.
4. **Microphone** and 5. **Notifications**: allow both.
6. **Keep running in the background**: choose "Don't optimise" / "Unrestricted" for MuseDive.
7. **Pair with Muse** (next section).
8. **Your Muse avatar**. Tap Muse to talk or hold to hide without disconnecting. Drag to either side to
   leave just the face visible. Tap the face to restore it. The **MUSE** Quick Settings tile and the home
   screen switch show or hide Muse without starting the microphone. You can also talk using the notification,
   the optional accessibility shortcut or the digital assistant.
9. **Start**: the link starts and stays on, with a notification showing its state, **Talk**, **Pause** and
   **Quit** (and **Stop** while Muse is working).

Press the talk button, speak, and Muse acts on the phone; the screen you are on stays as it is. When Muse finishes
you get "Muse" with its last answer, or "Done ✓". **Details** shows each setup item, the pairing, the last
commands (name, result and how long each took; never screen text) and the list of apps MuseDive must never read or touch.

**Asking in writing.** On the app's home screen, type the task into **Ask Muse in writing** and tap **Send**; no microphone is needed. Muse uses the apps as it does for a spoken request, speaks its replies and shows them on the screen. Text that could not be sent comes back to the field.

**Asking from another chat.** From another Muse chat you can hand this dedicated chat a task as text (`chat.send_text`): in the Muse app, ask for example "use `chat.send_text` on MuseDive Android to send: open Notes and write milk". The Muse on the phone operates the apps, speaks its replies, and the result goes back to the chat you asked from. A talk press, **Pause** or **Stop** ends it at any time.

New voice requests share one dedicated Muse side chat on this installation. Restarting the app or reconnecting keeps the same chat. Clearing app data or reinstalling starts a new one. Existing main chat messages stay where they are.

## Pair with Muse

**Muse on this phone.** Connect the phone to a trusted Mac by USB for the first setup. Follow the [Mac relay instructions](mac-relay/README.md) to register through Muse on this phone without transferring a pairing file.

**Pairing file (works today).** The pairing script lives in MuseDive for iPhone's repository,
[github.com/notef-neighbor/musedive-iphone](https://github.com/notef-neighbor/musedive-iphone). It needs a Mac
with Bluetooth and `swiftc` (Xcode or the Xcode Command Line Tools: `xcode-select --install`). In a clone of that
repository:

```sh
git clone https://github.com/notef-neighbor/musedive-iphone.git && cd musedive-iphone
bash Scripts/muse-pair.sh --token-file /path/to/sdk-token --out ~/muse-pairing-android.json
```

Add the gadget in the Muse app when the script asks, then copy the file to the phone (for example
`adb push ~/muse-pairing-android.json /sdcard/Download/`) and choose it in **Pair with Muse › Choose pairing file**.
MuseDive checks it with Muse, keeps it encrypted with the Android Keystore and offers to delete the copy. Use a
new file for this phone: reusing the iPhone's file makes the two phones keep pushing each other off Muse. Never
commit or share the file; it holds Muse tokens.

**Bluetooth (built, untested).** When the Muse app runs on another phone or tablet: paste your Muse SDK token,
tap **Start Bluetooth pairing**, then add a gadget in the Muse app on the other device.

## Tests

```sh
./gradlew test                       # protocol, commands, plans and cues on the JVM
ANDROID_SERIAL=emulator-5554 ./gradlew :app:connectedDebugAndroidTest   # on an emulator (android-35 image)
```

The instrumented tests turn on the accessibility service themselves and drive a debug-only test screen: reading
texts and bounds, password fields, taps, typing Japanese and emoji, Enter, swipes, keys, screenshots, plans,
opening apps and Home. Run them on an emulator, not on your own phone (they change accessibility settings).

## Layout

See [docs/STRUCTURE.md](docs/STRUCTURE.md).

## License

Apache License 2.0 ([LICENSE](LICENSE)). Parts are translated from Meta's Muse Gadget SDK; see [NOTICE](NOTICE)
and [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
