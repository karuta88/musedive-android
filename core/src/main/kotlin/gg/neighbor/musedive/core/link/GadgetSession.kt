// Portions translated from the Muse Gadget SDK (linux/src/musegadget/link_client.py, commit 6a1630e),
// Copyright (c) Meta Platforms, Inc. and affiliates. Licensed under the Apache License, Version 2.0.
// Modified for MuseDive for Android. See NOTICE and THIRD_PARTY_NOTICES.md.
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.core.link

import gg.neighbor.musedive.core.muse.MuseControlDecoder
import gg.neighbor.musedive.core.muse.MuseControlFraming
import gg.neighbor.musedive.core.muse.MuseHeader
import gg.neighbor.musedive.core.muse.MuseNoiseException
import gg.neighbor.musedive.core.muse.MuseNoiseTransport
import gg.neighbor.musedive.core.muse.MuseNoiseXXInitiator
import gg.neighbor.musedive.core.muse.MuseResetCode
import gg.neighbor.musedive.core.muse.MuseServiceFrame
import gg.neighbor.musedive.core.muse.MuseServiceFrame.Payload
import gg.neighbor.musedive.core.muse.MuseServiceType
import gg.neighbor.musedive.core.muse.X25519KeySource
import gg.neighbor.musedive.core.muse.boolean
import gg.neighbor.musedive.core.muse.obj
import gg.neighbor.musedive.core.muse.string
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * One connection to the Muse VM as a gadget: Noise XX handshake, the `/api/gadget/control` stream,
 * `link.register`, then `link.invoke` → `link.result` until the link ends. Other streams on the same session
 * (`/fs/upload`, the voice turn's `/chat/subscribe` and `/chat/stream`) go through [request] and [openStream].
 */
class GadgetSession(
    private val socket: LinkSocket,
    private val registerParams: JsonObject,
    private val onInvoke: suspend (command: String, params: JsonObject) -> JsonObject,
    private val onRegistered: () -> Unit = {},
    private val guide: String = DeviceGuide.text,
    private val keys: X25519KeySource = X25519KeySource.Random,
    private val newId: () -> String = { UUID.randomUUID().toString() },
    private val handshakeTimeoutMs: Long = HANDSHAKE_TIMEOUT_MS,
) {
    sealed class Outcome {
        data class Closed(val reason: String) : Outcome()
        data object AuthRejected : Outcome()
        data object Forbidden : Outcome()
        data object Unpaired : Outcome()
    }

    private val sendLock = Mutex()
    private val controlDecoder = MuseControlDecoder()
    private val sideStreams = SideStreams()
    @Volatile private var transport: MuseNoiseTransport? = null
    private var controlStreamId = 0L
    private var registerId = ""

    @Volatile var isRegistered = false
        private set

    val toolCalls = ToolCalls()

    suspend fun run(): Outcome = coroutineScope {
        val invokes = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext[Job]))
        try {
            handshake() ?: register() ?: readLoop(invokes)
        } finally {
            invokes.coroutineContext[Job]?.cancel()
            close()
        }
    }

    fun close() {
        isRegistered = false
        socket.close()
        sideStreams.closeAll()
    }

    /** One request with a whole body; null when the session ends or no reply comes within [timeoutMs]. */
    suspend fun request(
        method: String,
        path: String,
        body: ByteArray = ByteArray(0),
        service: MuseServiceType = MuseServiceType.DAEMON,
        headers: List<MuseHeader> = emptyList(),
        timeoutMs: Long = 8_000,
    ): HttpReply? {
        val t = transport ?: return null
        var streamId = 0L
        try {
            val pending = sendLock.withLock {
                val opened = t.encryptHttpRequest(method, path, body, service, headers)
                streamId = opened.streamId
                sideStreams.expectReply(streamId).also { opened.frames.forEach { socket.send(it) } }
            }
            return withTimeoutOrNull(timeoutMs) { pending.reply.await() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return null
        } finally {
            sideStreams.forget(streamId)
        }
    }

    /** Opens a stream whose frames go to [onFrame] as they arrive (a reply subscription); null if it could not open. */
    suspend fun openStream(
        method: String,
        path: String,
        body: ByteArray,
        headers: List<MuseHeader> = emptyList(),
        service: MuseServiceType = MuseServiceType.DAEMON,
        onFrame: (MuseServiceFrame) -> Unit,
    ): Long? {
        val t = transport ?: return null
        return try {
            sendLock.withLock {
                val opened = t.encryptHttpRequest(method, path, body, service, headers)
                sideStreams.listen(opened.streamId, onFrame)
                opened.frames.forEach { socket.send(it) }
                opened.streamId
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    suspend fun closeStream(streamId: Long, reason: String, service: MuseServiceType = MuseServiceType.DAEMON) {
        sideStreams.forget(streamId)
        val t = transport ?: return
        runCatching { sendLock.withLock { t.encryptReset(streamId, service, MuseResetCode.CANCELLED, reason).forEach { socket.send(it) } } }
    }

    /** Uploads a file into the owner's Muse VM (`POST /fs/upload`); true when Muse stored it. */
    suspend fun uploadFile(path: String, data: ByteArray, filename: String, mimeType: String): Boolean {
        val form = UploadForm.build(path, data, filename, mimeType)
        val reply = request("POST", "/fs/upload", form.body, MuseServiceType.DAEMON, listOf(MuseHeader("content-type", form.contentType)))
        return reply != null && reply.status in 200..299
    }

    private suspend fun handshake(): Outcome? {
        val initiator = MuseNoiseXXInitiator(keys)
        return try {
            val done = withTimeoutOrNull(handshakeTimeoutMs) {
                initiator.initialize()
                socket.send(initiator.writeMessage1())
                initiator.readMessage2(socket.receive())
                socket.send(initiator.writeMessage3())
                val (send, recv) = initiator.split()
                transport = MuseNoiseTransport(send, recv)
                true
            }
            if (done == null) Outcome.Closed("handshake: no answer from Muse") else null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val status = (e as? LinkClosedException)?.let { it.httpStatus ?: refusalStatus() }
            when (status) {
                401 -> Outcome.AuthRejected
                403 -> Outcome.Forbidden
                else -> Outcome.Closed("handshake: ${status?.let { "HTTP $it " } ?: ""}${e.message}")
            }
        }
    }

    /**
     * The status of a refused upgrade when sending found the socket closed before its first receive did: the
     * refusal arrives with the close, a moment later. Without it a stale VM token would look like a dropped link.
     */
    private suspend fun refusalStatus(): Int? = withTimeoutOrNull(REFUSAL_WAIT_MS) {
        try {
            socket.receive()
            null
        } catch (e: LinkClosedException) {
            e.httpStatus
        }
    }

    private suspend fun register(): Outcome? {
        val t = transport ?: return Outcome.Closed("no transport")
        return try {
            sendLock.withLock {
                val opened = t.startStreamRequest("POST", "/api/gadget/control", MuseServiceType.GADGET)
                controlStreamId = opened.streamId
                opened.frames.forEach { socket.send(it) }
            }
            registerId = newId()
            sendControl(buildJsonObject {
                put("type", JsonPrimitive("req"))
                put("id", JsonPrimitive(registerId))
                put("method", JsonPrimitive("link.register"))
                put("params", registerParams)
            })
            null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Outcome.Closed("register: ${e.message}")
        }
    }

    private suspend fun readLoop(invokes: CoroutineScope): Outcome {
        val t = transport ?: return Outcome.Closed("no transport")
        while (true) {
            val raw = try {
                socket.receive()
            } catch (e: LinkClosedException) {
                return Outcome.Closed(e.message ?: "closed")
            }
            val frame = try {
                t.decryptFrame(raw)
            } catch (e: MuseNoiseException) {
                return Outcome.Closed("decrypt: ${e.message}")
            } ?: continue
            if (frame.streamId != controlStreamId) {
                sideStreams.deliver(frame)
                continue
            }
            when (val p = frame.payload) {
                is Payload.Reset -> return Outcome.Closed("stream reset: ${p.reset.reason}")
                is Payload.Response -> {
                    val status = p.response.status
                    if (status !in 200..299) return if (status == 403) Outcome.Forbidden else Outcome.Closed("control HTTP $status")
                    processControl(p.response.body, invokes)?.let { return it }
                    if (p.response.endBody) return Outcome.Closed("control ended")
                }
                is Payload.Body -> {
                    processControl(p.chunk.data, invokes)?.let { return it }
                    if (p.chunk.endBody) return Outcome.Closed("control ended")
                }
                is Payload.Request, null -> Unit
            }
        }
    }

    private fun processControl(data: ByteArray, invokes: CoroutineScope): Outcome? {
        val messages = try {
            controlDecoder.feed(data)
        } catch (e: MuseNoiseException) {
            return Outcome.Closed("control: ${e.message}")
        }
        for (msg in messages) {
            if (msg.string("id") == registerId && msg["method"] == null) {
                val error = msg["error"]
                if ((error != null && error != JsonNull) || msg.boolean("ok") == false) return Outcome.Forbidden
                isRegistered = true
                onRegistered()
                continue
            }
            val event = msg.string("event")
            if (event == "link.unpaired" || event == "node.unpaired") return Outcome.Unpaired
            if (msg.string("method") == "link.invoke") handleInvoke(msg, invokes)
        }
        return null
    }

    private fun handleInvoke(message: JsonObject, invokes: CoroutineScope) {
        val invokeId = message.string("id")?.takeIf { it.isNotEmpty() } ?: return
        val command = message.string("command")
        if (command == null) {
            invokes.launch { sendResult(invokeId, LinkResult.error("command must be a string")) }
            return
        }
        toolCalls.began(command)
        if (command == "device.guide") {
            toolCalls.ended(command)
            invokes.launch {
                sendResult(invokeId, LinkResult.ok(buildJsonObject {
                    put("format", JsonPrimitive("markdown"))
                    put("guide", JsonPrimitive(guide))
                }))
            }
            return
        }
        val params = message.obj("params") ?: JsonObject(emptyMap())
        // Runs up to its first suspension right here, so the handler takes its place in the command queue in
        // the order Muse sent the invokes, before the next frame is read.
        invokes.launch(start = CoroutineStart.UNDISPATCHED) {
            val result = try {
                onInvoke(command, params)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LinkResult.error(e.message ?: "command failed")
            } finally {
                toolCalls.ended(command)
            }
            sendResult(invokeId, result)
        }
    }

    private suspend fun sendResult(invokeId: String, result: JsonObject) {
        val message = LinkResult.fitted(invokeId, result)
        try {
            sendControl(message)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The socket is gone; the read loop ends the session.
        }
    }

    companion object {
        /**
         * How long the VM may take to answer the Noise handshake. A socket that upgraded but never answers would
         * otherwise hold the link forever (pings keep it open); the iPhone's request timeout is the same 20 s.
         */
        const val HANDSHAKE_TIMEOUT_MS = 20_000L
        private const val REFUSAL_WAIT_MS = 2_000L
    }

    private suspend fun sendControl(message: JsonObject) {
        val t = transport ?: throw MuseNoiseException.Protocol("not connected")
        val framed = MuseControlFraming.encode(message)
        if (framed.size > MuseControlFraming.MAX_CONTROL_MESSAGE_BYTES) throw MuseNoiseException.PayloadTooLarge(framed.size)
        sendLock.withLock {
            t.encryptBodyChunk(controlStreamId, framed, MuseServiceType.GADGET).forEach { socket.send(it) }
        }
    }
}
