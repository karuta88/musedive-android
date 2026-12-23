// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.core.link

import gg.neighbor.musedive.core.muse.MuseApplicationResponse
import gg.neighbor.musedive.core.muse.MuseControlFraming
import gg.neighbor.musedive.core.muse.MuseReset
import gg.neighbor.musedive.core.muse.MuseResetCode
import gg.neighbor.musedive.core.muse.MuseServiceFrame
import gg.neighbor.musedive.core.muse.MuseServiceFrame.Payload
import gg.neighbor.musedive.core.muse.boolean
import gg.neighbor.musedive.core.muse.obj
import gg.neighbor.musedive.core.muse.string
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject

class GadgetSessionTest {
    private val params = MuseApi.registerParams("gadget-abc123", "0.1.0")

    private fun TestScope.start(
        vm: FakeMuseVm,
        onInvoke: suspend (String, JsonObject) -> JsonObject = { c, _ -> LinkResult.ok(buildJsonObject { put("ran", JsonPrimitive(c)) }) },
    ): Pair<GadgetSession, kotlinx.coroutines.Deferred<GadgetSession.Outcome>> {
        val session = GadgetSession(vm.socket, params, onInvoke, newId = { "reg-1" })
        return session to async { session.run() }
    }

    private suspend fun FakeMuseVm.ackRegister() = sendControl(buildJsonObject {
        put("id", JsonPrimitive("reg-1"))
        put("ok", JsonPrimitive(true))
    })

    private fun invoke(id: String, command: String, params: JsonObject = JsonObject(emptyMap())) = buildJsonObject {
        put("method", JsonPrimitive("link.invoke"))
        put("id", JsonPrimitive(id))
        put("command", JsonPrimitive(command))
        put("params", params)
    }

    @Test
    fun registersAsMuseDiveAndroidWithTheIphoneToolNames() = runTest {
        val vm = FakeMuseVm(backgroundScope)
        val (session, run) = start(vm)
        val register = vm.control.receive()
        assertEquals("link.register", register.string("method"))
        assertEquals("req", register.string("type"))
        val p = register.obj("params")!!
        assertEquals("MuseDive Android", p.string("display_name"))
        assertEquals("gadget-abc123", p.string("node_id"))
        assertEquals("linux", p.string("platform"))
        assertEquals("gadget", p.string("device_family"))
        assertEquals("musedive-android", p.string("model_id"))
        assertEquals("MuseDive Android", p.obj("metadata")!!.string("model_name"))
        assertEquals(false, p.boolean("is_wakeup_supported"))
        assertEquals(GadgetToolsTest.IPHONE_TOOLS + GadgetToolsTest.ANDROID_EXTRA_TOOLS, p.obj("commands_v2")!!.keys)
        assertFalse(session.isRegistered)
        vm.ackRegister()
        vm.sendControl(buildJsonObject { put("event", JsonPrimitive("link.unpaired")) })
        assertEquals(GadgetSession.Outcome.Unpaired, run.await())
    }

    @Test
    fun invokesAreAnsweredWithLinkResult() = runTest {
        val vm = FakeMuseVm(backgroundScope)
        val seen = mutableListOf<Pair<String, JsonObject>>()
        val (session, run) = start(vm) { c, p -> seen += c to p; LinkResult.ok(buildJsonObject { put("n", JsonPrimitive(1)) }) }
        vm.control.receive()
        vm.ackRegister()
        vm.sendControl(invoke("inv-1", "phone.tap", buildJsonObject { put("label", JsonPrimitive("設定")) }))
        val result = vm.control.receive()
        assertEquals("link.result", result.string("method"))
        assertEquals("inv-1", result.string("id"))
        assertEquals(true, result.boolean("ok"))
        assertEquals("1", result.obj("payload")!!["n"].toString())
        assertEquals("phone.tap", seen.single().first)
        assertEquals("設定", seen.single().second.string("label"))
        assertTrue(session.isRegistered)
        vm.hangUp()
        assertTrue(run.await() is GadgetSession.Outcome.Closed)
    }

    @Test
    fun invokesStartInTheOrderMuseSentThem() = runTest {
        val vm = FakeMuseVm(backgroundScope)
        val started = mutableListOf<String>()
        val gate = CompletableDeferred<Unit>()
        val (_, run) = start(vm) { c, _ -> started += c; gate.await(); LinkResult.ok(JsonObject(emptyMap())) }
        vm.control.receive()
        vm.ackRegister()
        vm.sendFrame(MuseServiceFrame(vm.controlStreamId, Payload.Body(gg.neighbor.musedive.core.muse.MuseBodyChunk(
            MuseControlFraming.encode(invoke("a", "phone.home")) + MuseControlFraming.encode(invoke("b", "phone.back")) +
                MuseControlFraming.encode(invoke("c", "phone.screen")), false))))
        vm.sendControl(invoke("d", "device.health"))
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("phone.home", "phone.back", "phone.screen", "device.health"), started)
        gate.complete(Unit)
        assertEquals(setOf("a", "b", "c", "d"), List(4) { vm.control.receive().string("id") }.toSet())
        vm.hangUp()
        run.await()
    }

    @Test
    fun deviceGuideIsAnsweredByTheSession() = runTest {
        val vm = FakeMuseVm(backgroundScope)
        var calls = 0
        val (_, run) = start(vm) { _, _ -> calls++; LinkResult.ok(JsonObject(emptyMap())) }
        vm.control.receive()
        vm.ackRegister()
        vm.sendControl(invoke("g", "device.guide"))
        val result = vm.control.receive()
        assertEquals("markdown", result.obj("payload")!!.string("format"))
        assertTrue(result.obj("payload")!!.string("guide")!!.startsWith("# MuseDive Android Controller"))
        assertEquals(0, calls)
        vm.sendControl(buildJsonObject { put("method", JsonPrimitive("link.invoke")); put("id", JsonPrimitive("x")); put("command", JsonPrimitive(3)) })
        val bad = vm.control.receive()
        assertEquals("command must be a string", bad.string("error"))
        vm.hangUp()
        run.await()
    }

    @Test
    fun anOversizedImageIsDroppedAndAnOversizedResultBecomesAnError() = runTest {
        val vm = FakeMuseVm(backgroundScope)
        val (_, run) = start(vm) { c, _ ->
            when (c) {
                "phone.screen" -> LinkResult.ok(buildJsonObject {
                    put("data_base64", JsonPrimitive("A".repeat(300_000)))
                    put("texts", JsonPrimitive("kept"))
                })
                else -> LinkResult.ok(buildJsonObject { put("texts", JsonPrimitive("B".repeat(300_000))) })
            }
        }
        vm.control.receive()
        vm.ackRegister()
        vm.sendControl(invoke("s", "phone.screen"))
        val slim = vm.control.receive().obj("payload")!!
        assertNull(slim["data_base64"])
        assertEquals("exceeded_256kb_budget", slim.string("image_omitted"))
        assertEquals("kept", slim.string("texts"))
        vm.sendControl(invoke("t", "phone.tap"))
        val refused = vm.control.receive()
        assertEquals("t", refused.string("id"))
        assertEquals(false, refused.boolean("ok"))
        vm.hangUp()
        run.await()
    }

    @Test
    fun registrationRefusedOrControlForbiddenEndsAsForbidden() = runTest {
        val refused = FakeMuseVm(backgroundScope)
        val (_, run1) = start(refused)
        refused.control.receive()
        refused.sendControl(buildJsonObject { put("id", JsonPrimitive("reg-1")); put("error", JsonPrimitive("no")) })
        assertEquals(GadgetSession.Outcome.Forbidden, run1.await())

        val forbidden = FakeMuseVm(backgroundScope)
        val (_, run2) = start(forbidden)
        forbidden.control.receive()
        forbidden.sendFrame(MuseServiceFrame(forbidden.controlStreamId, Payload.Response(MuseApplicationResponse(403))))
        assertEquals(GadgetSession.Outcome.Forbidden, run2.await())
    }

    @Test
    fun aResetControlStreamClosesTheSession() = runTest {
        val vm = FakeMuseVm(backgroundScope)
        val (_, run) = start(vm)
        vm.control.receive()
        vm.sendFrame(MuseServiceFrame(vm.controlStreamId, Payload.Reset(MuseReset(MuseResetCode.TIMEOUT, "idle"))))
        assertEquals(GadgetSession.Outcome.Closed("stream reset: idle"), run.await())
    }

    @Test
    fun refusedUpgradesMapToAuthRejectedAndForbidden() = runTest {
        assertEquals(GadgetSession.Outcome.AuthRejected, start(FakeMuseVm(backgroundScope, upgradeStatus = 401)).second.await())
        assertEquals(GadgetSession.Outcome.Forbidden, start(FakeMuseVm(backgroundScope, upgradeStatus = 403)).second.await())
        val other = start(FakeMuseVm(backgroundScope, upgradeStatus = 502)).second.await()
        assertTrue(other is GadgetSession.Outcome.Closed && "HTTP 502" in other.reason)
    }

    @Test
    fun aRefusalThatSendingMeetsFirstKeepsItsStatus() = runTest {
        for ((status, outcome) in listOf(401 to GadgetSession.Outcome.AuthRejected, 403 to GadgetSession.Outcome.Forbidden)) {
            val refused = object : LinkSocket {
                override suspend fun send(bytes: ByteArray) = throw LinkClosedException("send failed")
                override suspend fun receive(): ByteArray = throw LinkClosedException("refused", status)
                override fun close() = Unit
            }
            assertEquals(outcome, GadgetSession(refused, params, { _, _ -> LinkResult.ok(JsonObject(emptyMap())) }).run())
        }
    }

    @Test
    fun uploadsGoOnTheirOwnStreamAndWaitForTheReply() = runTest {
        val vm = FakeMuseVm(backgroundScope)
        val (session, run) = start(vm)
        vm.control.receive()
        vm.ackRegister()
        val upload = async { session.uploadFile("gadget-data/android-screen.jpg", byteArrayOf(1, 2, 3), "screen.jpg", "image/jpeg") }
        val req = vm.requests.receive()
        assertEquals("/fs/upload", req.request.path)
        assertTrue(req.request.endBody)
        assertTrue(req.request.headers.single().value.startsWith("multipart/form-data; boundary=musedive-"))
        assertTrue("name=\"path\"\r\n\r\ngadget-data/android-screen.jpg" in req.request.body.decodeToString())
        vm.sendFrame(MuseServiceFrame(req.streamId, Payload.Response(MuseApplicationResponse(201, endBody = true))))
        assertTrue(upload.await())

        val unanswered = async { session.request("GET", "/nothing", timeoutMs = 8_000) }
        vm.requests.receive()
        assertNull(unanswered.await(), "no reply within the wait")
        vm.hangUp()
        run.await()
    }

    @Test
    fun aStreamDeliversFramesUntilClosed() = runTest {
        val vm = FakeMuseVm(backgroundScope)
        val (session, run) = start(vm)
        vm.control.receive()
        vm.ackRegister()
        val got = mutableListOf<String>()
        val sid = session.openStream("POST", "/chat/subscribe", "{}".encodeToByteArray()) { f ->
            (f.payload as? Payload.Response)?.let { got += it.response.body.decodeToString() }
        }!!
        assertEquals("/chat/subscribe", vm.requests.receive().request.path)
        vm.sendFrame(MuseServiceFrame(sid, Payload.Response(MuseApplicationResponse(200, body = "row\n".encodeToByteArray()))))
        testScheduler.advanceUntilIdle()
        session.closeStream(sid, "turn over")
        assertEquals(sid, vm.resets.receive())
        assertEquals(listOf("row\n"), got)
        vm.hangUp()
        run.await()
        assertTrue(GadgetTools.commands["phone.run"]!!.jsonObject.containsKey("required"))
    }
}
