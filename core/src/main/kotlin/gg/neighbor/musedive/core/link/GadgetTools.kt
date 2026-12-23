// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.core.link

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * The tools this phone registers with Muse (`commands_v2`). Names, parameter names, types and timeouts are those
 * of MuseDive for iPhone, so instructions written for the iPhone keep working; descriptions say how Android does it.
 */
object GadgetTools {
    const val SCREEN_UPLOAD_PATH = "gadget-data/android-screen.jpg"
    /** A written turn in this phone's own chat ([TextTurn]); the app answers it outside the phone-command queue. */
    const val SEND_TEXT = "chat.send_text"

    private const val RESULT =
        " Waits for the screen to settle. Returns screen texts, settled and, when known, screen_changed."

    val commands: JsonObject = buildJsonObject {
        tool("camera.capture", "Get a JPEG of the screen for icons or images, without reading texts. Needs Android 11 or later.", 30000,
            optional = { param("quality", "number", "JPEG quality 0.3-0.85 (default 0.65).") })
        tool("phone.screen",
            "Read the screen size in dp and its texts from the accessibility tree: x, y is each text's centre to tap, w, h its size; " +
                "entries may add editable, focused, checked, selected, hint or password. Use include_image=false, upload=false for text. " +
                "Only request a JPEG for icons or images.", 30000,
            optional = {
                param("include_image", "boolean", "Include jpeg-base64 in payload (default true). Android 11 or later; otherwise image_unavailable says why.")
                param("upload", "boolean", "Also upload JPEG to $SCREEN_UPLOAD_PATH (default true).")
            })
        tool("phone.tap", "Tap a point (x, y) in dp or an exact or partial screen text label.$RESULT", 45000,
            optional = {
                param("x", "number", "Horizontal coordinate in dp (0..width, e.g. 0..411).")
                param("y", "number", "Vertical coordinate in dp (0..height, e.g. 0..914).")
                param("label", "string", "Visible text label to locate and tap instead of x,y.")
                param("index", "integer", "0-based match index when multiple labels match (default 0).")
                param("double", "boolean", "Double-tap instead of single tap (default false).")
                param("long_press_ms", "integer", "Long-press duration in ms (100..2000).")
                param("wait_s", "number", "Fixed delay in seconds (0.1-5); omit to wait until the screen settles (recommended).")
            })
        tool("phone.type",
            "Type in the focused field, or give x,y or label with optional index to tap the field first. Use enter=true to type and " +
                "press Enter in one call. Japanese, emoji and newlines go in one step. Returns method, committed (true when the field " +
                "reads back the text), tapped_x and tapped_y when tapped, and enter_sent when Enter was asked. Failures include " +
                "payload.stage (focus, insert, verify or enter). If committed is false, check the field before retrying; if Enter " +
                "failed after committed=true, do not type the text again.$RESULT", 60000,
            required = { param("text", "string", "Exact UTF-8 text to enter (supports Japanese, Kanji, English, spaces, emoji, newlines).") },
            optional = {
                param("x", "number", "Field x in dp, paired with y.")
                param("y", "number", "Field y in dp, paired with x.")
                param("label", "string", "Tap this screen text label before typing.")
                param("index", "number", "Zero-based label match (default 0).")
                param("enter", "boolean", "Press Enter/Return after entering text (default false).")
                param("clear", "boolean", "Replace the field's existing text instead of adding to it (default false).")
                param("refocus", "boolean", "Accepted for iPhone compatibility; ignored on Android.")
                param("method", "string",
                    "auto (default) tries set_text, then paste, then ime until the text is verified. Explicit options are set_text, " +
                        "paste and ime (Android 13 or later). iPhone names map: keyboard_ext to set_text, clipboard_hop to paste, hid and romaji to ime.")
            })
        tool("phone.key", "Press a key or shortcut (e.g. enter, backspace, back, home, recents, notifications, ctrl+a, ctrl+v).$RESULT", 15000,
            required = { param("key", "string", "Key name or modifier combo joined by +.") })
        tool("phone.swipe", "Swipe by direction or from (from_x, from_y) to (to_x, to_y) in dp.$RESULT", 30000,
            optional = {
                param("direction", "string", "Scroll/swipe direction: down, up, left, right.")
                param("from_x", "number", "Start x in dp.")
                param("from_y", "number", "Start y in dp.")
                param("to_x", "number", "End x in dp.")
                param("to_y", "number", "End y in dp.")
                param("speed", "integer", "Gesture speed 1..40 (default 12).")
            })
        tool("phone.open", "Open an installed app by its launcher name or package name.$RESULT", 45000,
            required = {
                param("name", "string",
                    "App name as shown under its icon on this phone, or its package name (e.g. com.android.settings). " +
                        "System apps follow the phone's language (設定 for Settings).")
            })
        tool("phone.home", "Go to the Home screen.$RESULT", 30000)
        tool("phone.back", "Press Android Back.$RESULT", 20000)
        tool("phone.run",
            "Start with ADVPILOT 1, then up to 16 steps, then END. Separate by newlines or semicolons. HOME, OPEN name, TAP exact " +
                "text label only, SEE label, BACK, SCROLL UP or DOWN, WAIT 0.2-5, TYPE text, ENTER. Use | for alternate names or " +
                "labels. Verify the last action with SEE. Returns final screen texts and settled.", 120000,
            required = { param("plan", "string", "ADVPILOT 1 plan text.") })
        tool("device.health",
            "Report Android MuseDive status: the accessibility service, screenshots, input method access, the Muse link and the screen size in dp.", 15000)
        tool("device.guide", "Return the Markdown guide explaining how to see and operate any app on this Android phone.", 15000)
        // Android-only addition (not on iPhone): a written turn into this phone's dedicated Muse chat.
        tool(SEND_TEXT,
            "Give the Muse in this phone's own MuseDive chat a task in writing, as if the owner had spoken it, and wait " +
                "until it is done. That Muse operates the phone's apps with the phone tools; its replies are spoken and " +
                "shown on the phone and returned in payload.replies. finished=false means it is still working: later " +
                "replies are only spoken. Never repeat a message whose result says sent=true, or it may be done twice. " +
                "Only for use from another chat: inside the MuseDive chat, call the phone tools directly.", 120000,
            required = { param("text", "string", "The task or question, sent exactly as written. Up to ${TextTurn.MAX_LENGTH} characters.") })
    }

    val names: Set<String> get() = commands.keys

    fun timeoutSeconds(command: String): Double? =
        commands[command]?.jsonObject?.get("timeout_ms")?.jsonPrimitive?.int?.let { it / 1000.0 }

    private fun JsonObjectBuilder.tool(
        name: String,
        description: String,
        timeoutMs: Int,
        required: JsonObjectBuilder.() -> Unit = {},
        optional: JsonObjectBuilder.() -> Unit = {},
    ) {
        put(name, buildJsonObject {
            put("description", JsonPrimitive(description))
            put("required", buildJsonObject(required))
            put("optional", buildJsonObject(optional))
            put("timeout_ms", JsonPrimitive(timeoutMs))
        })
    }

    private fun JsonObjectBuilder.param(name: String, type: String, description: String) {
        put(name, buildJsonObject {
            put("type", JsonPrimitive(type))
            put("description", JsonPrimitive(description))
        })
    }
}
