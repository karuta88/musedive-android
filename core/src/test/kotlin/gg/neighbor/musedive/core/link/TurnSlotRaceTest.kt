// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.core.link

import gg.neighbor.musedive.core.muse.MuseApplicationResponse
import gg.neighbor.musedive.core.muse.MuseBodyChunk
import gg.neighbor.musedive.core.muse.MuseServiceFrame
import gg.neighbor.musedive.core.muse.MuseServiceFrame.Payload
import gg.neighbor.musedive.core.muse.string
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * Muse's reply arrives on the link's thread, in the middle of a frame its [VoiceTurn] guards, while the owner ends the
 * turn on another thread. On real threads, because each side waits for a lock.
 */
class TurnSlotRaceTest {
    private val chat = UUID.randomUUID()

    private object Silent : TurnSlot.Voice {
        override val speaking = MutableStateFlow(false)
        override suspend fun speak(text: String) = Unit
        override fun stop() = Unit
    }

    @Test
    fun stoppingWhileAReplyArrivesDoesNotLockUp() = race("stopped by the owner") { it.stop() }

    @Test
    fun aNewTurnWhileAReplyArrivesDoesNotLockUp() = race("interrupted: the owner started another turn") {
        it.begin(TurnSlot.Turn(), null, byOwner = true) { awaitCancellation() }
    }

    /** [end] runs on its own thread from the moment the reply is being handed over. */
    private fun race(reason: String, end: (TurnSlot) -> Unit) = runBlocking {
        // Threads of its own: if this locks up, the test fails instead of starving the others of theirs.
        val pool = Executors.newCachedThreadPool { work -> Thread(work).apply { isDaemon = true } }
        val scope = CoroutineScope(SupervisorJob() + pool.asCoroutineDispatcher())
        try {
            val vm = FakeMuseVm(scope)
            val session = GadgetSession(vm.socket, MuseApi.registerParams("gadget-1", "0.1.0"),
                { _, _ -> LinkResult.ok(JsonObject(emptyMap())) }, newId = { "reg" })
            scope.launch { session.run() }
            vm.control.receive()
            vm.sendControl(buildJsonObject { put("id", JsonPrimitive("reg")); put("ok", JsonPrimitive(true)) })
            while (!session.isRegistered) delay(5)

            val slot = TurnSlot(scope, Silent) {}
            val turn = TurnSlot.Turn()
            val ended = CompletableDeferred<Unit>()
            val said = CompletableDeferred<Boolean>()
            val text = TextTurn(session, chat, "gadget-1", "メモを開いて", {}, onReply = { reply ->
                val other = thread(isDaemon = true) {
                    end(slot)
                    ended.complete(Unit)
                }
                // Until the other side has what it needs of the slot and waits for this turn, or is through.
                val limit = System.nanoTime() + 5_000_000_000
                while (other.isAlive && other.state != Thread.State.BLOCKED && System.nanoTime() < limit) Thread.sleep(1)
                said.complete(slot.say(turn, reply) {})
            })
            slot.begin(turn, text, byOwner = true) { text.run() }
            answer(vm)

            assertEquals(false, withTimeoutOrNull(5_000) { said.await() }, "the reply is handed over, and nobody waits for it")
            assertNotNull(withTimeoutOrNull(5_000) { ended.await() }, "the owner's side gets through")
            assertEquals(reason, text.result().string("error"))
        } finally {
            scope.cancel()
            pool.shutdown()
        }
    }

    private suspend fun answer(vm: FakeMuseVm) {
        val opened = vm.requests.receive().streamId
        vm.sendFrame(MuseServiceFrame(opened, Payload.Response(MuseApplicationResponse(200))))
        val ack = """{"result":{"message_id":"m1","session_id":"$chat","is_thread":true}}"""
        vm.sendFrame(MuseServiceFrame(vm.requests.receive().streamId,
            Payload.Response(MuseApplicationResponse(200, body = ack.encodeToByteArray(), endBody = true))))
        val row = """{"type":"event","event":"message.assistant","session_id":"$chat","payload":""" +
            """{"message_id":"a1","reply_to_message_id":"m1","display_text":"開きます。"}}"""
        vm.sendFrame(MuseServiceFrame(opened, Payload.Body(MuseBodyChunk((row + "\n").encodeToByteArray(), false))))
    }
}
