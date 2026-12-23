// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.core.link

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * The iPhone tool surface must stay identical to MuseDive for iPhone's `MuseBridge.registeredCommands()` so the
 * same Muse instructions work on both phones. The iPhone table below is copied from the iPhone app (names,
 * parameter names, types, required or optional, timeouts); Android-only additions live in their own table.
 */
class GadgetToolsTest {
    companion object {
        val IPHONE_TOOLS = setOf(
            "camera.capture", "phone.screen", "phone.tap", "phone.type", "phone.key", "phone.swipe", "phone.open",
            "phone.home", "phone.back", "phone.run", "device.health", "device.guide",
        )

        /** Android-only additions on top of the iPhone surface. */
        val ANDROID_EXTRA_TOOLS = setOf("chat.send_text")

        private val ANDROID_EXTRA_PARAMS: Map<String, Triple<Map<String, String>, Map<String, String>, Int>> = mapOf(
            "chat.send_text" to Triple(mapOf("text" to "string"), emptyMap(), 120000),
        )

        private val IPHONE_PARAMS: Map<String, Triple<Map<String, String>, Map<String, String>, Int>> = mapOf(
            "camera.capture" to Triple(emptyMap(), mapOf("quality" to "number"), 30000),
            "phone.screen" to Triple(emptyMap(), mapOf("include_image" to "boolean", "upload" to "boolean"), 30000),
            "phone.tap" to Triple(emptyMap(), mapOf("x" to "number", "y" to "number", "label" to "string", "index" to "integer",
                "double" to "boolean", "long_press_ms" to "integer", "wait_s" to "number"), 45000),
            "phone.type" to Triple(mapOf("text" to "string"), mapOf("x" to "number", "y" to "number", "label" to "string",
                "index" to "number", "enter" to "boolean", "clear" to "boolean", "refocus" to "boolean", "method" to "string"), 60000),
            "phone.key" to Triple(mapOf("key" to "string"), emptyMap(), 15000),
            "phone.swipe" to Triple(emptyMap(), mapOf("direction" to "string", "from_x" to "number", "from_y" to "number",
                "to_x" to "number", "to_y" to "number", "speed" to "integer"), 30000),
            "phone.open" to Triple(mapOf("name" to "string"), emptyMap(), 45000),
            "phone.home" to Triple(emptyMap(), emptyMap(), 30000),
            "phone.back" to Triple(emptyMap(), emptyMap(), 20000),
            "phone.run" to Triple(mapOf("plan" to "string"), emptyMap(), 120000),
            "device.health" to Triple(emptyMap(), emptyMap(), 15000),
            "device.guide" to Triple(emptyMap(), emptyMap(), 15000),
        )
    }

    private fun types(section: JsonObject?) =
        section.orEmpty().mapValues { it.value.jsonObject["type"]!!.jsonPrimitive.content }

    @Test
    fun namesParametersAndTimeoutsMatchTheIphone() {
        assertEquals(IPHONE_TOOLS + ANDROID_EXTRA_TOOLS, GadgetTools.names)
        for ((name, spec) in IPHONE_PARAMS + ANDROID_EXTRA_PARAMS) {
            val tool = GadgetTools.commands[name]!!.jsonObject
            assertEquals(spec.first, types(tool["required"]?.jsonObject), "$name required")
            assertEquals(spec.second, types(tool["optional"]?.jsonObject), "$name optional")
            assertEquals(spec.third / 1000.0, GadgetTools.timeoutSeconds(name), "$name timeout")
            assertTrue(tool["description"]!!.jsonPrimitive.content.isNotBlank())
        }
        assertEquals(null, GadgetTools.timeoutSeconds("phone.unknown"))
    }

    @Test
    fun descriptionsSpeakOfAndroidNotIphoneMechanics() {
        val text = GadgetTools.commands.toString()
        for (ios in listOf("ESP32", "HID board", "Spotlight", "ScreenCaptureKit", "iPhone MuseDive", "OCR texts", "logical points")) {
            assertFalse(ios in text, "no '$ios' in the Android tool descriptions")
        }
        assertTrue("dp" in text)
        assertTrue("gadget-data/android-screen.jpg" in text)
    }

    @Test
    fun guideIsTheAndroidController() {
        val guide = DeviceGuide.text
        assertTrue(guide.startsWith("# MuseDive Android Controller\n"))
        for (ios in listOf("ESP32", "ScreenCaptureKit", "AssistiveTouch", "iPhone", "390 x 844")) assertFalse(ios in guide, ios)
        assertTrue("Observe -> Act -> Verify" in guide)
        assertTrue("lock screen" in guide)
    }
}
