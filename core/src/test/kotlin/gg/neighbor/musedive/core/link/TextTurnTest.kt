// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.core.link

import gg.neighbor.musedive.core.muse.MuseApplicationResponse
import gg.neighbor.musedive.core.muse.MuseBodyChunk
import gg.neighbor.musedive.core.muse.MuseServiceFrame
import gg.neighbor.musedive.core.muse.MuseServiceFrame.Payload
import gg.neighbor.musedive.core.muse.boolean
import gg.neighbor.musedive.core.muse.obj
import gg.neighbor.musedive.core.muse.string
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive

/** `chat.send_text`: what its caller hears, and when. */
@OptIn(ExperimentalCoroutinesApi::class)
class TextTurnTest {
    private val chat = UUID.randomUUID()

    private inner class Rig(val scope: TestScope, val vm: FakeMuseVm, val session: GadgetSession) {
        val spoken = mutableListOf<String>()
        val turn = TextTurn(session, chat, "gadget-1", "メモを開いて", {}, { spoken += it }, nowMs = { scope.testScheduler.currentTime })
        private var subscription = 0L

        suspend fun openChat() {
            val request = vm.requests.receive()
            subscription = request.streamId
            vm.sendFrame(MuseServiceFrame(subscription, Payload.Response(MuseApplicationResponse(200))))
        }

        suspend fun answerMessage(status: Int = 200, body: String = """{"result":{"message_id":"m1","session_id":"$chat","is_thread":true}}""") {
            val message = vm.requests.receive()
            assertEquals("/chat/stream", message.request.path)
            vm.sendFrame(MuseServiceFrame(message.streamId, Payload.Response(MuseApplicationResponse(status, body = body.encodeToByteArray(), endBody = true))))
        }

        suspend fun row(event: String, fields: String) = vm.sendFrame(MuseServiceFrame(subscription, Payload.Body(MuseBodyChunk(
            ("""{"type":"event","event":"$event","session_id":"$chat","payload":{$fields}}""" + "\n").encodeToByteArray(), false))))

        suspend fun reply(id: String, text: String) =
            row("message.assistant", """"message_id":"$id","reply_to_message_id":"m1","display_text":"$text"""")
    }

    /** A registered link whose phone commands each take [commandMs]. */
    private suspend fun TestScope.rig(commandMs: Long = 0): Rig {
        val vm = FakeMuseVm(backgroundScope)
        val session = GadgetSession(vm.socket, MuseApi.registerParams("gadget-1", "0.1.0"), { _, _ ->
            delay(commandMs)
            LinkResult.ok(JsonObject(emptyMap()))
        }, newId = { "reg" })
        backgroundScope.launch { session.run() }
        vm.control.receive()
        vm.sendControl(buildJsonObject { put("id", JsonPrimitive("reg")); put("ok", JsonPrimitive(true)) })
        return Rig(this, vm, session)
    }

    private fun replies(result: JsonObject) = result.obj("payload")!!["replies"]!!.jsonArray.map { it.jsonPrimitive.content }

    @Test
    fun theResultWaitsForTheWorkMuseDoesAfterAnnouncingIt() = runTest {
        val rig = rig(commandMs = 12_000)
        backgroundScope.launch { rig.turn.run() }
        val result = async { rig.turn.result() }
        rig.openChat()
        rig.answerMessage()
        rig.reply("a1", "開きます。")
        delay(1_000)
        rig.vm.invoke("phone.open")
        delay(3_000)
        rig.reply("a2", "開きました。")
        val said = testScheduler.currentTime

        assertEquals(true, result.await().boolean("ok"))
        assertEquals(listOf("開きます。", "開きました。"), replies(result.await()))
        assertEquals(true, result.await().obj("payload")!!.boolean("sent"))
        assertEquals(true, result.await().obj("payload")!!.boolean("finished"))
        assertTrue(testScheduler.currentTime - said in 4_000L..4_400L, "ends 4 s after the last word, not after the first")
    }

    @Test
    fun museOwnReportsKeepTheTurnOpenAndEndIt() = runTest {
        val rig = rig()
        backgroundScope.launch { rig.turn.run() }
        val result = async { rig.turn.result() }
        rig.openChat()
        rig.answerMessage()
        rig.row("task.status", """"task_id":"old","status":"completed"""")
        rig.row("task.status", """"task_id":"t1","status":"running"""")
        rig.reply("a1", "調べます。")
        delay(30_000)
        assertFalse(result.isCompleted, "Muse reports a running task: its first reply is not the answer")
        rig.reply("a2", "見つけました。")
        rig.row("task.status", """"task_id":"t1","status":"completed"""")

        assertEquals(listOf("調べます。", "見つけました。"), replies(result.await()))
        assertEquals(true, result.await().obj("payload")!!.boolean("finished"))
    }

    @Test
    fun aLongJobAnswersBeforeMusesTimeoutAndGoesOn() = runTest {
        val rig = rig(commandMs = 150_000)
        val running = backgroundScope.launch { rig.turn.run() }
        val began = testScheduler.currentTime
        val result = async { rig.turn.result() }
        rig.openChat()
        rig.answerMessage()
        rig.reply("a1", "始めます。")
        backgroundScope.launch { rig.vm.invoke("phone.run") }

        val answer = result.await()
        val timeout = (GadgetTools.timeoutSeconds("chat.send_text")!! * 1000).toLong()
        assertTrue(testScheduler.currentTime - began < timeout, "the caller hears back before its call times out")
        assertEquals(true, answer.boolean("ok"))
        assertEquals(true, answer.obj("payload")!!.boolean("sent"))
        assertEquals(false, answer.obj("payload")!!.boolean("finished"))
        assertEquals(listOf("始めます。"), replies(answer))

        delay(45_000)
        rig.reply("a2", "終わりました。")
        running.join()
        assertEquals(listOf("始めます。", "終わりました。"), rig.spoken, "the phone still says how it ended")
    }

    @Test
    fun failuresSayWhetherMuseMayHaveTheMessage() = runTest {
        val refused = rig()
        backgroundScope.launch { refused.turn.run() }
        refused.openChat()
        refused.answerMessage(status = 429, body = "")
        val no = refused.turn.result()
        assertEquals("chat.send_text failed: Muse refused the message (HTTP 429)", no.string("error"))
        assertEquals(false, no.obj("payload")!!.boolean("sent"))

        val silent = rig()
        backgroundScope.launch { silent.turn.run() }
        silent.openChat()
        val unknown = silent.turn.result()
        assertEquals("chat.send_text failed: Muse did not confirm the message", unknown.string("error"))
        assertEquals(true, unknown.obj("payload")!!.boolean("sent"), "it went up: sending it again could do the task twice")
    }

    @Test
    fun aStoppedTurnTellsItsCallerAtOnce() = runTest {
        val rig = rig()
        val running = backgroundScope.launch { rig.turn.run() }
        val result = async { rig.turn.result() }
        rig.openChat()
        rig.answerMessage()
        rig.reply("a1", "開きます。")
        delay(500)
        rig.turn.stopped("stopped by the owner")
        running.cancel()
        rig.turn.stopped("too late")

        assertEquals("stopped by the owner", result.await().string("error"))
        assertEquals(listOf("開きます。"), replies(result.await()))
        assertEquals(true, result.await().obj("payload")!!.boolean("sent"))
    }

    @Test
    fun aLostLinkEndsTheTurnSoTheNextOneCanStart() = runTest {
        val rig = rig()
        val running = backgroundScope.launch { rig.turn.run() }
        rig.openChat()
        rig.answerMessage()
        delay(1_000)
        val lost = testScheduler.currentTime
        rig.vm.hangUp()
        running.join()
        assertTrue(testScheduler.currentTime - lost <= 400, "nothing can arrive on this link any more")
        assertEquals(false, rig.turn.result().obj("payload")!!.boolean("finished"))
    }

    @Test
    fun textMustBeThereAndShortEnough() {
        assertEquals("chat.send_text requires text", TextTurn.problem(""))
        assertEquals("chat.send_text requires text", TextTurn.problem(" \n"))
        assertNull(TextTurn.problem("あ".repeat(TextTurn.MAX_LENGTH)))
        assertEquals("chat.send_text text is too long (max 2000 characters)", TextTurn.problem("あ".repeat(TextTurn.MAX_LENGTH + 1)))
    }
}
