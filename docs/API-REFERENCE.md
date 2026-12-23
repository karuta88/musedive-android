# API reference: the tools MuseDive Android offers Muse

Created: 2026-12-16

MuseDive has no server of its own. It connects out to the owner's Muse VM as the gadget "MuseDive Android" and
registers the tools below (`link.register`, `commands_v2`, defined in
`core/src/main/kotlin/gg/neighbor/musedive/core/link/GadgetTools.kt`). Muse calls them with `link.invoke`; the phone
answers with `link.result`.

- **Authentication**: the gadget link itself (Noise XX handshake with the pairing record's node key and access
  token). There is no other way in: no exported activity, service or broadcast accepts commands.
- **Compatibility**: names, parameter names, defaults and timeouts are those of MuseDive for iPhone, so Muse
  instructions written for the iPhone keep working. Android-only additions are optional result keys and one
  extra tool, `chat.send_text`. No breaking change so far.
- **Coordinates** are dp with (0, 0) at the top-left of the whole display (status bar included).
- **Result shape**: `{"ok": true, "payload": {…}}` or `{"ok": false, "error": "…", "payload": {…}}`. Results stay
  inside Muse's 256 KiB control budget (`LinkResult`).

## Errors common to every phone tool

| Error | When |
|---|---|
| `Android not ready: turn on MuseDive in Settings > Accessibility` | The accessibility service is off |
| `paused by the owner` | Pause is on (home screen or notification), or the owner has not agreed to the disclosure |
| `blocked by the owner's settings` | An app on screen (any window, e.g. either half of a split screen) is on the owner's blocked list. Release builds also treat MuseDive's own screens as blocked. `phone.home`, `phone.back` and `phone.open` still work to leave |
| `another phone action is still running (queue timeout)` | An earlier action did not finish in time |
| `stopped by the owner` | The owner pressed Stop while the command ran or waited |

## Action result (shared)

`phone.tap`, `phone.type`, `phone.key`, `phone.swipe`, `phone.back`, `phone.home`, `phone.open` and `phone.run`
wait until the screen settles, then add:

| Key | Meaning |
|---|---|
| `texts` | Screen texts, see `phone.screen` |
| `settled` | `true` when the screen went still, `false` when the 2.5 s cap ended the wait |
| `screen_changed` | Whether the visible texts or their bounds changed (when known) |
| `keyboard_visible` | `true` while an on-screen keyboard shows |

## Tools

### `phone.screen` (30 s)

Params: `include_image` (boolean, default true), `upload` (boolean, default true).

Payload: `width`, `height` (dp); `texts`: a list of `{text, x, y, w, h}` (x, y = centre to tap, w, h = size), top
to bottom then left to right, at most 300 entries of at most 200 characters. Optional keys appear only when true:
`editable`, `focused`, `checked`, `selected`, `hint`, `password`. A password field is always
`{"text": "[password field]", "password": true, …}`. With an image (Android 11+): `format: "jpeg-base64"`,
`data_base64` (longest side 768 px) unless `include_image` is false, and `vm_image_path:
"gadget-data/android-screen.jpg"` when uploaded (as on the iPhone, `upload` works without `include_image`, which keeps
the result small); when no image could be made, `image_unavailable` gives the reason and the texts still come back.
The uploaded screenshot stays in the VM until the next one replaces it.

```json
{"ok": true, "payload": {"width": 411, "height": 914, "texts": [
  {"text": "Search", "x": 205, "y": 120, "w": 300, "h": 48, "editable": true, "hint": true}]}}
```

### `camera.capture` (30 s)

Params: `quality` (number 0.3–0.85, default 0.65). Payload: `format`, `data_base64`, `width`, `height` (pixels,
longest side 768 as on the iPhone). When the JPEG would not fit the 256 KiB budget, quality and then size go down
until it does (at most about 190 KB). Android 11 or later.

### `phone.tap` (45 s)

Params: `x`, `y` (dp) or `label` (+ `index`, default 0); `double`; `long_press_ms` (100–2000); `wait_s` (0.1–5,
fixed wait instead of settling). Payload: `tapped_x`, `tapped_y`, `confirmed_pointer: true`, `width`, `height`,
`via` (`click_action` or `gesture`) + action result. Errors: `phone.tap requires x and y, or label`,
`label not found on screen: <label>`.

### `phone.type` (60 s)

Params: `text` (required, any Unicode); `x`, `y` or `label` (+ `index`) to tap the field first; `enter`; `clear`;
`refocus` (accepted, ignored); `method`: `auto` (default: `set_text`, then `paste`, then `ime` until verified),
`set_text`, `paste`, `ime` (Android 13+). iPhone names map: `keyboard_ext` → `set_text`, `clipboard_hop` →
`paste`, `hid` and `romaji` → `ime`.

Payload: `requested_method`, `method`, `length`, `committed` (the field reads back the text), `enter_sent` (when
asked), `tapped_x`/`tapped_y` (when tapped) + action result. Failures add `stage`: `focus`, `insert`, `verify` or
`enter`. Password fields are typed into but never read back (`committed` then comes from the field's length).
A password field that already holds text is never set as a whole (it reads as dots): the text goes in at the caret
with `paste` or `ime`, and if neither works the error asks to retype the whole password with `clear: true`.

### `phone.key` (15 s)

Param: `key`. Names: `enter`/`return`, `backspace`/`delete`, `tab`, `space`, `up`/`down`/`left`/`right`,
`ctrl+a`/`ctrl+c`/`ctrl+x`/`ctrl+v` (`cmd+` too), `esc`/`back`, `home`, `recents`, `notifications`,
`quick_settings`, `power`, `lock`, `screenshot`. Payload: `key`, `via` + action result. Others fail with
`unsupported key on Android: <key>` and the list of names.

### `phone.swipe` (30 s)

Params: `direction` (`down`, `up`, `left`, `right`) or `from_x`, `from_y`, `to_x`, `to_y`; `speed` (1–40, default
12). Payload: action result. Error: `unknown direction: <direction> (use down, up, left, right)`.

### `phone.back` (20 s), `phone.home` (30 s)

No params. `phone.home` adds `outcome` (`verified` or `not_verified`) and `reason` (`ok` or `homeNotReached`).

### `phone.open` (45 s)

Param: `name` (launcher label as shown on this phone, or package name). Payload: `opened`, `package`, `outcome`,
`reason` + action result. Errors: `could not open <name>: appNotFound` with up to 5 similar app names;
`could not open <name>: appNotOpened` when the app did not come to the front within 8 s.

### `phone.run` (120 s)

Param: `plan`, the `ADVPILOT 1` … `END` plan language of the iPhone (up to 16 steps: `HOME`, `OPEN`, `TAP`, `SEE`,
`BACK`, `SCROLL UP|DOWN`, `WAIT`, `TYPE`, `ENTER`, alternatives with `|`). Payload: `outcome`, `reason`,
`failed_step` + action result; failures use the iPhone's `RunReport` texts. Before every step and every look at
the screen the plan checks the owner's settings: a pause, or a blocked app on screen (also one that `OPEN` would
launch), stops it with reason `policy`.

### `device.health` (15 s)

Payload: `ready`, `platform: "android"`, `sdk_int`, `accessibility_enabled`, `screen_sharing` (same as
`accessibility_enabled`, for iPhone-trained prompts), `screenshot_supported`, `ime_access`, `muse_connected`,
`paused`, `screen_width`, `screen_height`.

### `device.guide` (15 s)

Payload: `format: "markdown"`, `guide`: how to see and operate apps on this phone (`core/link/DeviceGuide.kt`).

### `chat.send_text` (120 s, Android only)

Gives a task in writing to the Muse in this phone's own MuseDive chat, the chat a spoken turn goes to. That Muse
operates the phone with the tools above; its replies are spoken and shown on the phone and returned to the caller.
Param: `text` (required, sent as written, up to 2000 characters).

| Payload | Meaning |
|---|---|
| `sent` | Muse has the message, or may have it. Never send it again when this is true: the task could be done twice |
| `finished` | Muse said its last word. False when it was still working as the time ran out (or was stopped, or stayed silent) |
| `reply_count`, `replies` | Each finished reply so far, in order |

- **When it answers**: 4 s after Muse's last word. A reply is not the last word while phone tools run or were called
  after it, or while Muse reports the task as running (`agent.status`, `task.status`). After 60 s without any sign
  from Muse the turn is given up. The answer always leaves within 110 s, before the 120 s timeout; a longer job then
  has `finished: false` and goes on, and its later replies are only spoken and shown (followed for 5 minutes).
- **Not queued**: it runs beside the phone-command queue, because the turn's Muse calls `phone.*` while it answers.
- **One turn at a time**: it is refused while another turn waits for Muse. It is meant for other chats; from inside the
  MuseDive chat Muse should call the phone tools directly.
- **The owner comes first**: a talk press, a message typed on the home screen, Pause or Stop ends the turn at once, its
  speech included. The accessibility service is not needed
  to send, but the phone tools the turn uses check it, the blocked apps and the pause as always.

| Error | When |
|---|---|
| `chat.send_text requires text`, `chat.send_text text is too long (max 2000 characters)` | Nothing was sent |
| `paused by the owner`, `MuseDive is not connected to Muse` | Nothing was sent |
| `a voice turn is already in progress`, `a text turn is already in progress` | Nothing was sent; try again later |
| `stopped by the owner`, `interrupted: the owner started another turn` | The turn was ended early (with payload) |
| `chat.send_text failed: <why>` | The chat could not be opened, or Muse refused or did not confirm the message (with payload) |
