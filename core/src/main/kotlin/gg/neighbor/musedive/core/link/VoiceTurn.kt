// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.core.link

import gg.neighbor.musedive.core.muse.MuseChatAck
import gg.neighbor.musedive.core.muse.MuseChatRow
import gg.neighbor.musedive.core.muse.MuseChatTurn
import gg.neighbor.musedive.core.muse.MuseHeader
import gg.neighbor.musedive.core.muse.MuseServiceFrame.Payload
import gg.neighbor.musedive.core.muse.MuseTextMessage
import gg.neighbor.musedive.core.muse.MuseVoiceNote
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.util.UUID
import kotlinx.coroutines.delay

/**
 * A spoken or written turn over the gadget's own session (MuseVoice.kt has the formats): the reply subscription
 * opens first, then the note goes up; each finished reply goes to [onReply] as it arrives. Muse may call this
 * phone's tools while it works on the turn; those run as usual, which is why a turn never runs inside the
 * phone-command queue (it would wait on itself).
 *
 * A spoken turn ends 4 s after a reply, as on the iPhone. A written one has a caller waiting for the outcome, so it
 * lasts until Muse is done: through the phone tools it calls and what it reports about its task.
 */
class VoiceTurn(
    private val session: GadgetSession,
    private val onHeard: (String) -> Unit,
    private val onReply: (String) -> Unit,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
    private val newRequestId: () -> String = { "musedive-" + UUID.randomUUID() },
) {
    sealed class Outcome {
        data class Replied(val count: Int) : Outcome()
        data object NoReply : Outcome()
        data class Failed(val reason: Failure, val httpStatus: Int = 0) : Outcome()
    }

    enum class Failure { SUBSCRIBE, SEND, NO_ANSWER, REFUSED }

    private val turn = MuseChatTurn()
    private val pending = ByteArrayOutputStream()
    private var heardShown = ""
    @Volatile private var subscribed = true
    @Volatile private var lastReplyAt: Long? = null
    @Volatile private var lastSignAt = 0L

    /** Muse has the message, or may have it (it went up, no clear answer came back): sent again, it could be done twice. */
    @Volatile var sent = false
        private set

    /** Muse has said its last word; false while it works, and when it went silent instead of answering. */
    val done: Boolean get() = synchronized(this) { !turn.working }

    private class Subscription(val id: Long, val status: CompletableDeferred<Int>)

    private suspend fun subscribe(chat: UUID): Subscription? {
        val status = CompletableDeferred<Int>()
        val data = """{"session_id":"$chat"}""".encodeToByteArray()
        subscribed = true
        val id = session.openStream("POST", "/chat/subscribe", data, headers("application/x-ndjson")) { frame ->
            synchronized(this) {
                when (val p = frame.payload) {
                    is Payload.Response -> {
                        if (p.response.status in 200..299) take(p.response.body, chat)
                        subscribed = p.response.status in 200..299 && !p.response.endBody
                        status.complete(p.response.status)
                    }
                    is Payload.Body -> {
                        if (subscribed) take(p.chunk.data, chat)
                        if (p.chunk.endBody) subscribed = false
                    }
                    is Payload.Reset -> {
                        subscribed = false
                        status.complete(0)
                    }
                    is Payload.Request, null -> Unit
                }
            }
        } ?: return null
        return Subscription(id, status)
    }

    suspend fun run(chat: UUID, nodeId: String, pcm: ShortArray): Outcome =
        runBody(chat, MuseVoiceNote.body(chat, nodeId, pcm)) { untilSettled() }

    /** A written turn: [text] is the message, and the turn lasts until Muse is done with it. */
    suspend fun runText(chat: UUID, nodeId: String, text: String): Outcome =
        runBody(chat, MuseTextMessage.body(chat, nodeId, text)) { untilDone() }

    private suspend fun runBody(chat: UUID, body: ByteArray, follow: suspend () -> Unit): Outcome {
        require(chat.version() == 4 && chat.variant() == 2)
        var subscription = subscribe(chat) ?: return Outcome.Failed(Failure.SUBSCRIBE)
        try {
            val status = withTimeoutOrNull(ACK_TIMEOUT_MS) { subscription.status.await() } ?: 0
            val fresh = status == 404
            if (!fresh && !subscribed) return Outcome.Failed(Failure.SUBSCRIBE, status)
            if (!fresh && status !in 200..299) return Outcome.Failed(Failure.SUBSCRIBE, status)
            sent = true
            val reply = session.request("POST", "/chat/stream", body, headers = headers("application/json"), timeoutMs = ACK_TIMEOUT_MS)
                ?: return Outcome.Failed(Failure.NO_ANSWER)
            if (reply.status !in 200..299) sent = false
            val ack = MuseChatAck.parse(reply.body, chat)
            if (reply.status !in 200..299 || ack == null) return Outcome.Failed(Failure.REFUSED, reply.status)
            // Muse creates an unknown side chat on the first note. Retry only the subscription.
            if (fresh) {
                session.closeStream(subscription.id, "new side chat")
                subscription = subscribe(chat) ?: return Outcome.Failed(Failure.SUBSCRIBE)
                val reopened = withTimeoutOrNull(ACK_TIMEOUT_MS) { subscription.status.await() } ?: 0
                if (reopened !in 200..299) return Outcome.Failed(Failure.SUBSCRIBE, reopened)
            }
            synchronized(this) {
                val early = turn.acknowledged(ack)
                showHeard()
                early.forEach(::reply)
            }
            follow()
            val count = synchronized(this) { turn.replies.size }
            return if (count == 0) Outcome.NoReply else Outcome.Replied(count)
        } finally {
            session.closeStream(subscription.id, "turn over")
        }
    }

    private suspend fun untilSettled() {
        val began = nowMs()
        while (subscribed) {
            delay(POLL_MS)
            val last = lastReplyAt
            if (last != null) {
                if (nowMs() - last >= SETTLE_AFTER_REPLY_MS) break
            } else if (nowMs() - began >= REPLY_TIMEOUT_MS) {
                break
            }
        }
    }

    /** Quiet ends the turn: 4 s once Muse has said its last word, 60 s while it still owes one. */
    private suspend fun untilDone() {
        val began = nowMs()
        lastSignAt = began
        var calls = session.toolCalls.started
        while (subscribed && session.isRegistered) {
            delay(POLL_MS)
            val now = nowMs()
            val started = session.toolCalls.started
            if (started != calls || session.toolCalls.running > 0) {
                calls = started
                lastSignAt = now
                synchronized(this) { turn.acting() }
            }
            val quiet = if (synchronized(this) { turn.working }) REPLY_TIMEOUT_MS else SETTLE_AFTER_REPLY_MS
            if (now - lastSignAt >= quiet || now - began >= WRITTEN_TURN_LIMIT_MS) break
        }
    }

    private fun take(data: ByteArray, chat: UUID) {
        pending.write(data)
        var bytes = pending.toByteArray()
        var newline = bytes.indexOf('\n'.code.toByte())
        while (newline >= 0) {
            val line = bytes.copyOfRange(0, newline).decodeToString()
            bytes = bytes.copyOfRange(newline + 1, bytes.size)
            MuseChatRow.parse(line, chat)?.let { row ->
                lastSignAt = nowMs()
                turn.accept(row)?.let(::reply)
            }
            showHeard()
            newline = bytes.indexOf('\n'.code.toByte())
        }
        pending.reset()
        pending.write(bytes)
    }

    private fun reply(text: String) {
        lastReplyAt = nowMs()
        onReply(text)
    }

    private fun showHeard() {
        if (turn.heard.isNotEmpty() && turn.heard != heardShown) {
            heardShown = turn.heard
            onHeard(turn.heard)
        }
    }

    private fun headers(accept: String) = listOf(
        MuseHeader("x-request-id", newRequestId()),
        MuseHeader("x-app-id", "hatch-web"),
        MuseHeader("content-type", "application/json"),
        MuseHeader("accept", accept),
    )

    companion object {
        /** How long Muse may take to acknowledge the note. */
        const val ACK_TIMEOUT_MS = 20_000L
        /** How long Muse may take to start answering. */
        const val REPLY_TIMEOUT_MS = 60_000L
        /** Quiet after Muse's last reply that ends the turn (it may say more than once while it works the phone). */
        const val SETTLE_AFTER_REPLY_MS = 4_000L
        const val POLL_MS = 200L
        /** The longest a written turn is followed, so that a job that never ends cannot keep the next one out. */
        const val WRITTEN_TURN_LIMIT_MS = 300_000L
    }
}
