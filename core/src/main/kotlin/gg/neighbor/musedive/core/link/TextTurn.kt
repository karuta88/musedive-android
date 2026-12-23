// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.core.link

import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * A written turn in this phone's own chat: a `chat.send_text` call, or what the owner typed on the home screen. The
 * tool's caller gets [result] when the turn ends or is stopped, or shortly before Muse gives up on the call; the turn itself goes on
 * until Muse is done, so a long job is still spoken and shown on the phone.
 */
class TextTurn(
    session: GadgetSession,
    private val chat: UUID,
    private val nodeId: String,
    val text: String,
    onHeard: (String) -> Unit,
    onReply: (String) -> Unit,
    nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private val replies = CopyOnWriteArrayList<String>()
    private val end = CompletableDeferred<JsonObject>()
    private val takenBack = AtomicBoolean()
    private val turn = VoiceTurn(session, onHeard, { replies += it; onReply(it) }, nowMs)

    /** Muse has the text, or may have it: sent again, the task could be done twice. */
    val sent: Boolean get() = turn.sent

    /**
     * The text, once, when Muse cannot have it: for giving the owner's typed words back. For a turn that is over,
     * whether it failed, was cancelled on the way or never ran.
     */
    fun takeBack(): String? = text.takeIf { !turn.sent && takenBack.compareAndSet(false, true) }

    /** Runs the turn until Muse is done with it. */
    suspend fun run(): VoiceTurn.Outcome {
        val outcome = turn.runText(chat, nodeId, text)
        end.complete(
            if (outcome is VoiceTurn.Outcome.Failed) LinkResult.error(words(outcome), payload()) else LinkResult.ok(payload()),
        )
        return outcome
    }

    /** Something ended the turn early; its caller learns why at once. No effect on a turn that is over. */
    fun stopped(reason: String) {
        end.complete(LinkResult.error(reason, payload()))
    }

    suspend fun result(limitMs: Long = ANSWER_LIMIT_MS): JsonObject =
        withTimeoutOrNull(limitMs) { end.await() } ?: LinkResult.ok(payload())

    private fun payload() = buildJsonObject {
        put("sent", JsonPrimitive(turn.sent))
        put("finished", JsonPrimitive(turn.done))
        put("reply_count", JsonPrimitive(replies.size))
        put("replies", JsonArray(replies.map { JsonPrimitive(it) }))
    }

    private fun words(failed: VoiceTurn.Outcome.Failed): String {
        val why = when (failed.reason) {
            VoiceTurn.Failure.SUBSCRIBE -> "could not open the MuseDive chat"
            VoiceTurn.Failure.REFUSED -> if (turn.sent) UNCONFIRMED else "Muse refused the message"
            VoiceTurn.Failure.SEND, VoiceTurn.Failure.NO_ANSWER -> UNCONFIRMED
        }
        return "chat.send_text failed: $why" + if (failed.httpStatus != 0) " (HTTP ${failed.httpStatus})" else ""
    }

    companion object {
        private const val UNCONFIRMED = "Muse did not confirm the message"
        /** A turn is a message, not a document. */
        const val MAX_LENGTH = 2_000
        /** The result leaves 10 s before Muse's timeout: a caller that hears nothing would send the task again. */
        val ANSWER_LIMIT_MS = ((GadgetTools.timeoutSeconds(GadgetTools.SEND_TEXT) ?: 120.0) * 1000).toLong() - 10_000

        /** What is wrong with the `text` parameter; null when it can be sent. */
        fun problem(text: String): String? = when {
            text.isBlank() -> "chat.send_text requires text"
            text.length > MAX_LENGTH -> "chat.send_text text is too long (max $MAX_LENGTH characters)"
            else -> null
        }
    }
}
