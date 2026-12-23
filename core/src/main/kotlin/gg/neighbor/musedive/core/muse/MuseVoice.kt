// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.core.muse

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.UUID
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * A spoken turn with Muse, as the SDK's gadgets take one: a voice note goes up with `POST /chat/stream`, and
 * Muse's replies come back as rows of `POST /chat/subscribe`. Muse answers gadgets in text.
 */
object MuseVoiceNote {
    const val RATE = 16000

    /** The `/chat/stream` body. `mcu-wearable` asks for the short plain replies the SDK's voice gadgets get. */
    fun body(chat: UUID, nodeId: String, pcm16k: ShortArray): ByteArray {
        val dataBytes = pcm16k.size * 2
        val wav = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        wav.put("RIFF".encodeToByteArray()).putInt(36 + dataBytes)
        wav.put("WAVEfmt ".encodeToByteArray()).putInt(16).putShort(1).putShort(1)
        wav.putInt(RATE).putInt(RATE * 2).putShort(2).putShort(16)
        wav.put("data".encodeToByteArray()).putInt(dataBytes)
        pcm16k.forEach { wav.putShort(it) }
        val item = buildJsonObject {
            put("type", JsonPrimitive("file"))
            put("mime_type", JsonPrimitive("audio/wav"))
            put("filename", JsonPrimitive("voice_note.wav"))
            put("data_base64", JsonPrimitive(Base64.getEncoder().encodeToString(wav.array())))
        }
        val body = buildJsonObject {
            put("session_id", JsonPrimitive(chat.toString()))
            put("node_id", JsonPrimitive(nodeId))
            put("message", JsonPrimitive(""))
            put("output_modality", JsonPrimitive("text"))
            put("device", JsonPrimitive("mcu-wearable"))
            put("items", JsonArray(listOf(item)))
        }
        return MuseJson.sorted(body).encodeToByteArray()
    }
}

/**
 * A written turn with Muse (the `chat.send_text` tool): the `/chat/stream` body the SDK's gadgets send for dictated
 * words. The text is the `message` and there is no `items` key, because Muse reads only the items of a request that
 * has them. `mcu-wearable` stays although nobody spoke: the phone reads the replies aloud, so they should be short.
 */
object MuseTextMessage {
    fun body(chat: UUID, nodeId: String, text: String): ByteArray {
        val body = buildJsonObject {
            put("session_id", JsonPrimitive(chat.toString()))
            put("node_id", JsonPrimitive(nodeId))
            put("message", JsonPrimitive(text))
            put("output_modality", JsonPrimitive("text"))
            put("device", JsonPrimitive("mcu-wearable"))
        }
        return MuseJson.sorted(body).encodeToByteArray()
    }
}

/** Muse's answer to the note: the note's own message id, and the message it continues. */
data class MuseChatAck(val noteId: String, val parentId: String) {
    companion object {
        fun parse(data: ByteArray, chat: UUID? = null): MuseChatAck? {
            val root = MuseJson.parseObject(data) ?: return null
            val fields = root.obj("result") ?: root
            if (chat != null && (fields.boolean("is_thread") != true || fields.string("session_id") != chat.toString())) return null
            val id = fields.string("message_id")?.takeIf { it.isNotEmpty() } ?: return null
            return MuseChatAck(id, fields.string("reply_to_message_id") ?: "")
        }
    }
}

/** One event row of the reply subscription (NDJSON), in the spellings the SDK accepts. */
data class MuseChatRow(
    val event: String = "",
    val messageId: String = "",
    val replyTo: String = "",
    val text: String = "",
    val ready: Boolean = true,
    val status: String = "",
    val activity: String? = null,
    val taskId: String = "",
) {
    companion object {
        fun parse(line: String, chat: UUID? = null): MuseChatRow? {
            val root = MuseJson.parseObject(line) ?: return null
            if (root.string("type") != "event") return null
            val fields = root.obj("payload") ?: root
            if (chat != null) {
                val ids = listOfNotNull(root["session_id"], fields["session_id"])
                if (ids.isEmpty() || ids.any { it != JsonPrimitive(chat.toString()) }) return null
            }
            // The event's name sits beside the payload (as the SDK reads it); some rows carry it inside.
            return MuseChatRow(
                event = root.string("event") ?: root.string("event_name")
                    ?: fields.string("event") ?: fields.string("event_name") ?: "",
                messageId = fields.string("message_id") ?: fields.string("id") ?: "",
                replyTo = fields.string("reply_to_message_id") ?: fields.string("parent_message_id") ?: "",
                text = fields.string("display_text") ?: fields.string("content") ?: fields.string("text") ?: "",
                ready = fields.boolean("display_text_ready") ?: true,
                status = fields.string("status") ?: "",
                activity = fields.string("activity_code"),
                taskId = fields.string("task_id") ?: "",
            )
        }
    }
}

/**
 * Which rows are this turn's replies: those to the note (or to the message it continues), and replies without a
 * parent once the note is acknowledged. A reply arrives whole (`message.assistant`, ready) or in pieces
 * (`delta.message_start`, `delta.text_append`..., `delta.message_done`); rows that come before the acknowledgement
 * wait for it. Each finished reply is handed out once.
 *
 * [working] follows Muse's own reports on the task (`agent.status`, `task.status`), as the SDK's `MuseTurn` reads them.
 */
class MuseChatTurn {
    private class Piece(var replyTo: String = "", val text: StringBuilder = StringBuilder())

    var ack: MuseChatAck? = null
        private set
    var heard = ""
        private set
    private val _replies = mutableListOf<String>()
    val replies: List<String> get() = _replies
    private val spoken = HashSet<String>()
    private val early = ArrayDeque<MuseChatRow>()
    private val pieces = HashMap<String, Piece>()
    private val tasks = HashSet<String>()
    private var busy = false

    /** Muse still owes something: its first answer, or the rest of a job it is doing. */
    var working = true
        private set

    /** Muse called one of the phone's tools: what it said before that was not its last word. */
    fun acting() {
        working = true
    }

    /** The replies that finished before the acknowledgement came. */
    fun acknowledged(ack: MuseChatAck): List<String> {
        this.ack = ack
        val waiting = early.toList()
        early.clear()
        return waiting.mapNotNull { accept(it) }
    }

    /** The reply's text when the row finishes one of this turn's replies. */
    fun accept(row: MuseChatRow): String? {
        val ack = this.ack ?: run {
            early.addLast(row)
            if (early.size > EARLY_ROWS) early.removeFirst()
            return null
        }
        fun ours(replyTo: String) = replyTo.isEmpty() || replyTo == ack.noteId || replyTo == ack.parentId
        when (row.event) {
            "message.user" -> {
                if (row.messageId == ack.noteId || row.messageId == ack.parentId) {
                    val words = row.text.split("\n[file:").first()
                    if (words.isNotEmpty() && words != "[Voice note]") heard = words
                }
                return null
            }
            "delta.message_start", "delta.text_append" -> {
                val piece = pieces.getOrPut(row.messageId) { Piece() }
                if (row.replyTo.isNotEmpty()) piece.replyTo = row.replyTo
                if (row.event == "delta.text_append") piece.text.append(row.text)
                return null
            }
            "delta.message_done", "message.assistant" -> {
                if (row.event == "message.assistant" && !row.ready) return null
                val piece = pieces[row.messageId]
                val text = row.text.ifEmpty { piece?.text?.toString() ?: "" }
                val replyTo = row.replyTo.ifEmpty { piece?.replyTo ?: "" }
                if (text.isEmpty() || !ours(replyTo) || row.messageId in spoken) return null
                spoken += row.messageId
                pieces.remove(row.messageId)
                _replies += text
                working = busy
                return text
            }
            "agent.status", "task.status" -> {
                if (ours(row.replyTo) || row.replyTo in spoken) report(row, ack)
                return null
            }
            else -> return null
        }
    }

    private fun report(row: MuseChatRow, ack: MuseChatAck) {
        val over = row.status in TASK_OVER
        var finished = false
        if (row.event == "task.status") {
            // The end of a task this turn never saw start, and that does not name this turn, is an earlier turn's.
            val linked = row.replyTo.isNotEmpty() && (row.replyTo == ack.noteId || row.replyTo == ack.parentId || row.replyTo in spoken)
            if (over && row.taskId !in tasks && !linked) return
            if (row.status == "running" && row.taskId.isNotEmpty()) tasks += row.taskId
            if (over) tasks -= row.taskId
            finished = over && tasks.isEmpty()
        }
        busy = when {
            tasks.isNotEmpty() -> true
            finished -> false
            row.activity != null -> row.activity !in IDLE && row.activity !in TASK_OVER
            row.status.isNotEmpty() -> row.status !in IDLE && !over
            else -> busy
        }
        // Idle before the first answer says nothing yet: Muse may not have started.
        working = busy || (_replies.isEmpty() && !finished)
    }

    companion object {
        /** Rows kept while the acknowledgement is on its way; a busy conversation has more, and those are someone else's. */
        const val EARLY_ROWS = 64
        private val IDLE = setOf("", "idle", "online")
        private val TASK_OVER = setOf("completed", "failed", "errored", "cancelled", "canceled")
    }
}

/** When a spoken turn is over: once speech has been heard and the room has gone quiet again, or at the length limit. */
class VoiceEndDetector(private val rate: Int) {
    var heardSpeech = false
        private set
    private var noise: Double? = null
    private var candidateSamples = 0
    private var quietSamples = 0
    private var totalSamples = 0

    fun feed(samples: ShortArray): Boolean {
        if (samples.isEmpty()) return false
        totalSamples += samples.size
        val level = samples.sumOf { kotlin.math.abs(it.toDouble()) } / samples.size
        val threshold = ((noise ?: 0.0) * 2.0).coerceIn(MIN_LEVEL, MAX_LEVEL)
        if (level >= threshold) {
            // One loud 100 ms block may just be the owner tapping the phone.
            candidateSamples += samples.size
            if (candidateSamples >= rate / 5) heardSpeech = true
            quietSamples = 0
        } else if (heardSpeech) {
            // Freeze the background estimate during speech so a pause cannot lower the threshold.
            quietSamples += samples.size
        } else {
            candidateSamples = 0
            // Only learn from quieter blocks, without a calibration delay before the first word.
            noise = noise?.let { it * 0.9 + level * 0.1 } ?: level
        }
        return totalSamples >= rate * MAX_SECONDS || quietSamples >= rate * QUIET_SECONDS
    }

    companion object {
        private const val MIN_LEVEL = 220.0
        private const val MAX_LEVEL = 700.0
        const val QUIET_SECONDS = 1.2
        const val MAX_SECONDS = 20.0
    }
}
