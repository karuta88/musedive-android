// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.core.link

import gg.neighbor.musedive.core.muse.MuseApplicationResponse
import gg.neighbor.musedive.core.muse.MuseBodyChunk
import gg.neighbor.musedive.core.muse.MuseServiceFrame
import gg.neighbor.musedive.core.muse.MuseServiceFrame.Payload
import gg.neighbor.musedive.core.muse.boolean
import gg.neighbor.musedive.core.muse.string
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/** One turn at a time, the owner first, and what Pause and Stop end. */
@OptIn(ExperimentalCoroutinesApi::class)
class TurnSlotTest {
    private val chat = UUID.randomUUID()

    /** Speaks until stopped, once its engine is [ready]. */
    private class FakeVoice(val ready: CompletableDeferred<Unit> = CompletableDeferred(Unit)) : TurnSlot.Voice {
        val said = mutableListOf<String>()
        override val speaking = MutableStateFlow(false)
        override suspend fun speak(text: String) {
            ready.await()
            said += text
            speaking.value = true
        }
        override fun stop() {
            speaking.value = false
        }
    }

    private inner class Rig(val scope: TestScope, val vm: FakeMuseVm, val session: GadgetSession, val voice: FakeVoice) {
        var idle = 0
        val back = mutableListOf<String>()
        val slot = TurnSlot(scope.backgroundScope, voice) { idle++ }

        /** A written turn, run as the app runs it. */
        fun write(text: String, byOwner: Boolean): TextTurn {
            val turn = TurnSlot.Turn()
            val next = TextTurn(session, chat, "gadget-1", text, {}, { slot.say(turn, it) {} }, { scope.testScheduler.currentTime })
            assertNull(slot.begin(turn, next, byOwner, ended = { next.takeBack()?.let(back::add) }) {
                next.run()
                slot.museDone(turn)
                slot.speechEnds()
            })
            return next
        }

        /** A spoken turn, from the recorded note on, run as the app runs it. */
        fun speak(): TurnSlot.Turn {
            val turn = TurnSlot.Turn()
            assertNull(slot.begin(turn, null, byOwner = true) {
                VoiceTurn(session, {}, { slot.say(turn, it) {} }, { scope.testScheduler.currentTime }).run(chat, "gadget-1", ShortArray(160))
                slot.museDone(turn)
                slot.speechEnds()
            })
            return turn
        }

        /** Muse opens the chat and takes the message; the result is the stream its replies come on. */
        suspend fun take(): Long {
            val opened = vm.requests.receive().streamId
            vm.sendFrame(MuseServiceFrame(opened, Payload.Response(MuseApplicationResponse(200))))
            val ack = """{"result":{"message_id":"m1","session_id":"$chat","is_thread":true}}"""
            vm.sendFrame(MuseServiceFrame(vm.requests.receive().streamId,
                Payload.Response(MuseApplicationResponse(200, body = ack.encodeToByteArray(), endBody = true))))
            return opened
        }

        /** Muse takes the message and answers it. */
        suspend fun answer(reply: String) = reply(take(), reply)

        suspend fun reply(opened: Long, reply: String) {
            val row = """{"type":"event","event":"message.assistant","session_id":"$chat","payload":""" +
                """{"message_id":"a1","reply_to_message_id":"m1","display_text":"$reply"}}"""
            vm.sendFrame(MuseServiceFrame(opened, Payload.Body(MuseBodyChunk((row + "\n").encodeToByteArray(), false))))
        }
    }

    private suspend fun TestScope.rig(voice: FakeVoice = FakeVoice()): Rig {
        val vm = FakeMuseVm(backgroundScope)
        val session = GadgetSession(vm.socket, MuseApi.registerParams("gadget-1", "0.1.0"),
            { _, _ -> LinkResult.ok(JsonObject(emptyMap())) }, newId = { "reg" })
        backgroundScope.launch { session.run() }
        vm.control.receive()
        vm.sendControl(buildJsonObject { put("id", JsonPrimitive("reg")); put("ok", JsonPrimitive(true)) })
        delay(1)
        return Rig(this, vm, session, voice)
    }

    @Test
    fun typedWordsComeBackWhenTheirTurnIsCutShortBeforeMuseHasThem() = runTest {
        val rig = rig()
        rig.write("止めるまで", byOwner = true)
        rig.vm.requests.receive() // The chat is still being opened: the message has not gone up.
        rig.slot.stop()
        runCurrent()
        assertEquals(listOf("止めるまで"), rig.back, "Pause or Stop")

        rig.write("話すまで", byOwner = true)
        rig.vm.requests.receive()
        rig.slot.begin(TurnSlot.Turn(), null, byOwner = true) { awaitCancellation() }
        runCurrent()
        assertEquals("話すまで", rig.back.last(), "a talk press")

        rig.write("すぐ止める", byOwner = true)
        rig.slot.stop()
        runCurrent()
        assertEquals("すぐ止める", rig.back.last(), "stopped before the turn even ran")
        assertEquals(3, rig.back.size, "each once")
    }

    @Test
    fun wordsMuseHasDoNotComeBack() = runTest {
        val rig = rig()
        rig.write("メモを開いて", byOwner = true)
        rig.answer("開きます。")
        delay(1_000)
        rig.slot.stop()
        runCurrent()
        assertTrue(rig.back.isEmpty(), "sent again, the task could be done twice")
    }

    @Test
    fun stopSilencesATurnThatIsOnlySpokenAnyMore() = runTest {
        val rig = rig()
        val turn = rig.write("天気は？", byOwner = false)
        val result = async { turn.result() }
        rig.answer("長い返事です。")

        assertEquals(true, result.await().boolean("ok"))
        assertTrue(rig.voice.speaking.value, "the caller has its result while the phone still speaks")
        delay(60_000)
        assertEquals(0, rig.idle)

        rig.slot.stop()
        runCurrent()
        assertFalse(rig.voice.speaking.value)
        assertEquals(1, rig.idle, "the turn is over")
        assertEquals(true, turn.result().boolean("ok"), "what the caller was told stays")
    }

    @Test
    fun aSpokenTurnWaitingForMuseStaysQuietAfterStop() = runTest {
        val rig = rig()
        val turn = rig.speak()
        val opened = rig.take()
        delay(1_000)
        assertEquals(0, rig.idle, "it waits for Muse's answer")

        rig.slot.stop()
        assertEquals(1, rig.idle, "at once: the next talk press starts a new turn")
        var shown = false
        assertFalse(rig.slot.say(turn, "間に合わなかった返事") { shown = true })
        rig.reply(opened, "遅れて来た返事")
        delay(1_000)
        assertFalse(shown)
        assertTrue(rig.voice.said.isEmpty())
        assertEquals(1, rig.idle)
        assertNull(rig.slot.begin(TurnSlot.Turn(), null, byOwner = false) {}, "it keeps no other out")
    }

    @Test
    fun aReplyWaitingForTheSpeechEngineIsNotSpokenAfterStop() = runTest {
        val rig = rig(FakeVoice(ready = CompletableDeferred()))
        rig.write("メモを開いて", byOwner = true)
        rig.answer("開きました。")
        delay(1_000)
        rig.slot.stop()
        rig.voice.ready.complete(Unit)
        delay(1_000)
        assertTrue(rig.voice.said.isEmpty())
    }

    @Test
    fun museWaitsForItsTurnAndTheOwnerDoesNot() = runTest {
        val rig = rig()
        val first = rig.write("一つ目", byOwner = false)
        assertEquals("a text turn is already in progress", rig.slot.begin(TurnSlot.Turn(), null, byOwner = false) {})
        rig.slot.begin(TurnSlot.Turn(), null, byOwner = true) { awaitCancellation() }
        assertEquals("interrupted: the owner started another turn", first.result().string("error"))
        assertEquals("a voice turn is already in progress", rig.slot.begin(TurnSlot.Turn(), null, byOwner = false) {})

        val spoken = TurnSlot.Turn()
        rig.slot.begin(spoken, null, byOwner = true) { awaitCancellation() }
        rig.slot.museDone(spoken)
        assertNull(rig.slot.begin(TurnSlot.Turn(), null, byOwner = false) {}, "only speech is left of the one before")
    }
}
