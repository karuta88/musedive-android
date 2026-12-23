// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.core.muse

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray

/** Port of MuseDive for iPhone's Tests/MuseVoiceTests.swift. */
class MuseVoiceTest {
    private val chat = java.util.UUID.randomUUID()
    @Test fun dedicatedChatRequiresMatchingThread() {
        assertNull(MuseChatAck.parse("""{"message_id":"m","is_thread":false,"session_id":"$chat"}""".encodeToByteArray(), chat))
        assertNull(MuseChatAck.parse("""{"message_id":"m","is_thread":true,"session_id":"other"}""".encodeToByteArray(), chat))
        assertNull(MuseChatRow.parse("""{"type":"event","session_id":"$chat","payload":{"session_id":"other"}}""", chat))
        assertNull(MuseChatRow.parse("""{"type":"event","payload":{}}""", chat))
    }

    @Test
    fun voiceNoteBodyCarriesA16kMonoWav() {
        val pcm = shortArrayOf(0, 1000, -1000, 32767, -32768, 7)
        val json = MuseJson.parseObject(MuseVoiceNote.body(chat, "gadget-000000", pcm))!!
        assertEquals(chat.toString(), json.string("session_id"))
        assertEquals("gadget-000000", json.string("node_id"))
        assertEquals("", json.string("message"))
        assertEquals("text", json.string("output_modality"))
        assertEquals("mcu-wearable", json.string("device"))
        val item = json["items"]!!.jsonArray.single() as JsonObject
        assertEquals("file", item.string("type"))
        assertEquals("audio/wav", item.string("mime_type"))
        assertEquals("voice_note.wav", item.string("filename"))
        val wav = Base64.getDecoder().decode(item.string("data_base64"))
        assertEquals(44 + pcm.size * 2, wav.size)
        assertEquals("RIFF", wav.copyOfRange(0, 4).decodeToString())
        assertEquals("WAVEfmt ", wav.copyOfRange(8, 16).decodeToString())
        val le = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(1, le.getShort(20).toInt(), "PCM")
        assertEquals(1, le.getShort(22).toInt(), "mono")
        assertEquals(16000, le.getInt(24))
        assertEquals(32000, le.getInt(28))
        assertEquals(16, le.getShort(34).toInt())
        assertEquals(pcm.size * 2, le.getInt(40))
        assertEquals(36 + pcm.size * 2, le.getInt(4))
        assertEquals(32767, le.getShort(44 + 6).toInt())
        assertEquals(-32768, le.getShort(44 + 8).toInt())
        assertNotNull(MuseJson.parseObject(MuseVoiceNote.body(chat, "a\"b\\c", ShortArray(0))), "quotes still make valid JSON")
    }

    @Test
    fun textMessageBodyCarriesTheTextAndNoFile() {
        val json = MuseJson.parseObject(MuseTextMessage.body(chat, "gadget-000000", "メモを開いて"))!!
        assertEquals(chat.toString(), json.string("session_id"))
        assertEquals("gadget-000000", json.string("node_id"))
        assertEquals("メモを開いて", json.string("message"))
        assertEquals("text", json.string("output_modality"))
        assertEquals("mcu-wearable", json.string("device"))
        assertFalse("items" in json, "Muse reads only the items of a request that has them")
    }

    @Test
    fun ackParsing() {
        assertEquals(MuseChatAck("m1", "p0"), MuseChatAck.parse("""{"result":{"message_id":"m1","reply_to_message_id":"p0"}}""".encodeToByteArray()))
        assertEquals(MuseChatAck("m2", ""), MuseChatAck.parse("""{"message_id":"m2"}""".encodeToByteArray()))
        assertNull(MuseChatAck.parse("""{"result":{}}""".encodeToByteArray()))
        assertNull(MuseChatAck.parse("not json".encodeToByteArray()))
    }

    @Test
    fun rowParsing() {
        val assistant = row("""{"type":"event","seq":12,"payload":{"event":"message.assistant","message_id":"a1","reply_to_message_id":"m1","display_text":"はい、開きます。","text":"raw","display_text_ready":true}}""")!!
        assertEquals(MuseChatRow("message.assistant", "a1", "m1", "はい、開きます。", true), assistant)
        assertEquals("m1", row("""{"type":"event","payload":{"event_name":"message.assistant","id":"a2","parent_message_id":"m1","content":"c"}}""")?.replyTo)
        assertEquals(true, row("""{"type":"event","payload":{"event":"message.assistant","id":"a2","content":"c"}}""")?.ready)
        assertEquals(false, row("""{"type":"event","payload":{"event":"message.assistant","id":"a2","display_text_ready":false}}""")?.ready)
        assertNull(row("""{"type":"keepalive"}"""))
        val outside = row("""{"type":"event","seq":3,"event":"delta.text_append","payload":{"message_id":"d9","text":"や"}}""")!!
        assertEquals(MuseChatRow("delta.text_append", "d9", "", "や"), outside)
        assertNull(row("garbage"))
    }

    @Test
    fun followingOneTurn() {
        val turn = MuseChatTurn()
        assertNull(turn.accept(row("""{"type":"event","payload":{"event":"message.assistant","message_id":"x","reply_to_message_id":"zz","display_text":"他の会話"}}""")!!))
        assertEquals(emptyList(), turn.acknowledged(MuseChatAck("m1", "p0")))
        assertNull(turn.accept(row("""{"type":"event","payload":{"event":"message.user","message_id":"m1","text":"メモを開いて\n[file:audio/wav x]"}}""")!!))
        assertEquals("メモを開いて", turn.heard)
        assertNull(turn.accept(row("""{"type":"event","payload":{"event":"message.assistant","message_id":"a1","reply_to_message_id":"m1","display_text":"途中","display_text_ready":false}}""")!!))
        val done = """{"type":"event","payload":{"event":"message.assistant","message_id":"a1","reply_to_message_id":"m1","display_text":"メモを開きます。","display_text_ready":true}}"""
        assertEquals("メモを開きます。", turn.accept(row(done)!!))
        assertNull(turn.accept(row(done)!!), "the same message twice is spoken once")
        assertNull(turn.accept(row("""{"type":"event","payload":{"event":"message.assistant","message_id":"a2","reply_to_message_id":"other","display_text":"別の話"}}""")!!))
        assertEquals("書きました。", turn.accept(row("""{"type":"event","payload":{"event":"message.assistant","message_id":"a3","display_text":"書きました。"}}""")!!))
        assertEquals(listOf("メモを開きます。", "書きました。"), turn.replies)

        assertNull(turn.accept(row("""{"type":"event","payload":{"event":"delta.message_start","message_id":"d1","reply_to_message_id":"m1"}}""")!!))
        assertNull(turn.accept(row("""{"type":"event","payload":{"event":"delta.text_append","message_id":"d1","text":"今日は"}}""")!!))
        assertNull(turn.accept(row("""{"type":"event","payload":{"event":"delta.text_append","message_id":"d1","text":"日曜日です。"}}""")!!))
        assertEquals("今日は日曜日です。", turn.accept(row("""{"type":"event","payload":{"event":"delta.message_done","message_id":"d1"}}""")!!))
        assertNull(turn.accept(row("""{"type":"event","payload":{"event":"message.assistant","message_id":"d1","reply_to_message_id":"m1","display_text":"今日は日曜日です。"}}""")!!))
        assertNull(turn.accept(row("""{"type":"event","payload":{"event":"delta.message_start","message_id":"d2","reply_to_message_id":"elsewhere"}}""")!!))
        assertNull(turn.accept(row("""{"type":"event","payload":{"event":"delta.text_append","message_id":"d2","text":"x"}}""")!!))
        assertNull(turn.accept(row("""{"type":"event","payload":{"event":"delta.message_done","message_id":"d2"}}""")!!))

        val quick = MuseChatTurn()
        quick.accept(row("""{"type":"event","payload":{"event":"delta.message_start","message_id":"q1","reply_to_message_id":"n1"}}""")!!)
        quick.accept(row("""{"type":"event","payload":{"event":"delta.text_append","message_id":"q1","text":"はい。"}}""")!!)
        quick.accept(row("""{"type":"event","payload":{"event":"delta.message_done","message_id":"q1"}}""")!!)
        assertEquals(listOf("はい。"), quick.acknowledged(MuseChatAck("n1", "")))
    }

    @Test
    fun workingFollowsRepliesToolCallsAndMusesReports() {
        fun MuseChatTurn.see(event: String, fields: String) = accept(row("""{"type":"event","event":"$event","payload":{$fields}}""")!!)
        val plain = MuseChatTurn()
        plain.acknowledged(MuseChatAck("m1", "p0"))
        plain.see("agent.status", """"activity_code":"online"""")
        assertTrue(plain.working, "idle before the first answer is not the end")
        plain.see("message.assistant", """"message_id":"a1","reply_to_message_id":"m1","display_text":"開きます。"""")
        assertFalse(plain.working)
        plain.acting()
        assertTrue(plain.working, "a tool call after a reply: more is to come")
        plain.see("message.assistant", """"message_id":"a2","reply_to_message_id":"m1","display_text":"開きました。"""")
        assertFalse(plain.working)

        val reported = MuseChatTurn()
        reported.acknowledged(MuseChatAck("m1", "p0"))
        reported.see("agent.status", """"activity_code":"thinking"""")
        reported.see("message.assistant", """"message_id":"a1","reply_to_message_id":"m1","display_text":"調べます。"""")
        assertTrue(reported.working, "Muse says it is still thinking")
        reported.see("agent.status", """"activity_code":"idle","reply_to_message_id":"someone-else"""")
        assertTrue(reported.working, "another request's report")
        reported.see("agent.status", """"activity_code":"idle"""")
        assertFalse(reported.working)
        reported.see("task.status", """"task_id":"t1","status":"running"""")
        reported.see("task.status", """"task_id":"t0","status":"completed"""")
        reported.see("agent.status", """"activity_code":"idle"""")
        assertTrue(reported.working, "its own task still runs")
        reported.see("task.status", """"task_id":"t1","status":"failed"""")
        assertFalse(reported.working)
    }

    private fun tone(peak: Int) = ShortArray(1600) { (peak * sin(it * 0.08)).toInt().toShort() }

    @Test
    fun quietAndroidSpeechTriggersAndEnds() {
        val vad = VoiceEndDetector(16000)
        repeat(5) { vad.feed(tone(70)) }
        repeat(4) { assertFalse(vad.feed(tone(480))) }
        assertTrue(vad.heardSpeech)
        repeat(11) { assertFalse(vad.feed(tone(70))) }
        assertTrue(vad.feed(tone(70)))
    }

    @Test
    fun aSingleTapDoesNotSendTheRecording() {
        val vad = VoiceEndDetector(16000)
        vad.feed(tone(12000))
        repeat(15) { vad.feed(tone(100)) }
        assertFalse(vad.heardSpeech)
    }

    @Test
    fun backgroundLevelRaisesTheThresholdAndAllowsTheTurnToEnd() {
        val vad = VoiceEndDetector(16000)
        repeat(10) { vad.feed(tone(290)) }
        repeat(5) { vad.feed(tone(480)) }
        assertFalse(vad.heardSpeech)
        repeat(4) { vad.feed(tone(1000)) }
        assertTrue(vad.heardSpeech)
        repeat(11) { assertFalse(vad.feed(tone(480))) }
        assertTrue(vad.feed(tone(480)))
    }

    @Test
    fun quietSpeechCanBeginImmediately() {
        val vad = VoiceEndDetector(16000)
        repeat(2) { vad.feed(tone(480)) }
        assertTrue(vad.heardSpeech)
    }

    @Test
    fun endOfSpeech() {
        val vad = VoiceEndDetector(16000)
        val silence = ShortArray(1600)
        val speech = ShortArray(1600) { (8000 * sin(it * 0.3)).toInt().toShort() }
        repeat(20) { assertFalse(vad.feed(silence), "silence before speaking never ends the turn") }
        assertFalse(vad.heardSpeech)
        repeat(10) { assertFalse(vad.feed(speech)) }
        assertTrue(vad.heardSpeech)
        var ended = false
        var tenths = 0
        while (!ended && tenths < 40) { ended = vad.feed(silence); tenths++ }
        assertTrue(ended)
        assertTrue(tenths in 10..16, "after about 1.2 s of silence ($tenths tenths)")

        val quietRoom = VoiceEndDetector(16000)
        val hum = ShortArray(1600) { (300 * sin(it * 0.05)).toInt().toShort() }
        repeat(30) { quietRoom.feed(hum) }
        assertFalse(quietRoom.heardSpeech)

        val longTalk = VoiceEndDetector(16000)
        var stopped = false
        repeat(300) { if (!stopped) stopped = longTalk.feed(speech) }
        assertTrue(stopped, "a turn ends at the length limit however long one talks")
    }

    private fun row(s: String) = MuseChatRow.parse(s)
}
