// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.talk

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import gg.neighbor.musedive.R
import gg.neighbor.musedive.core.cue.TalkPhase
import gg.neighbor.musedive.core.cue.TalkPress
import gg.neighbor.musedive.core.link.GadgetSession
import gg.neighbor.musedive.core.link.LinkResult
import gg.neighbor.musedive.core.link.VoiceTurn
import gg.neighbor.musedive.cue.Tones
import gg.neighbor.musedive.museDive
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * A spoken turn with Muse, started by any talk trigger: listen, send the note over the gadget's own session, speak
 * the replies (DESIGN.md 8.3). A press while Muse answers starts a new turn; Muse's work on the phone goes on.
 */
class TalkController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val session: () -> GadgetSession?,
    private val nodeId: () -> String?,
    private val onReply: (String) -> Unit,
) {
    private val status = context.museDive.status
    private val recorder = VoiceRecorder(context)
    private val speaker = ReplySpeaker(context)
    private val audio = context.getSystemService(AudioManager::class.java)
    private val listenFocus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT).build())
        .build()
    private val turns = AtomicInteger(0)
    private var turn: Job? = null
    private val textTurnBusy = AtomicBoolean(false)

    fun press() {
        when (TalkPress.action(status.talk.value)) {
            TalkPress.Action.SEND_NOW -> recorder.finishNow()
            TalkPress.Action.START_LISTENING, TalkPress.Action.NEW_TURN -> startTurn()
        }
    }

    fun shutdown() {
        turn?.cancel()
        speaker.shutdown()
    }

    /**
     * The `chat.send_text` tool, called by a Muse outside the phone: run a written turn in the same dedicated
     * chat a spoken turn uses, speak and show the replies as usual, and hand the replies back to the caller.
     * This runs outside the phone-command queue on purpose: the chat's Muse may call phone tools while it
     * answers, and those must not wait behind this turn. A turn already in progress (voice or text) refuses a
     * second one, which also stops the chat's own Muse from delegating to itself.
     */
    suspend fun sendTextFromMuse(params: JsonObject): JsonObject {
        val text = (params["text"] as? JsonPrimitive)?.content?.trim().orEmpty()
        if (text.isEmpty()) return LinkResult.error("chat.send_text requires text")
        if (text.length > MAX_TEXT_LENGTH) return LinkResult.error("chat.send_text text is too long (max $MAX_TEXT_LENGTH characters)")
        val prefs = context.museDive.prefs
        if (prefs.policy.value.paused || !prefs.agreed.value) return LinkResult.error("paused by the owner")
        if (turn?.isActive == true) return LinkResult.error("a voice turn is already in progress")
        if (!textTurnBusy.compareAndSet(false, true)) return LinkResult.error("a text turn is already in progress")
        try {
            val live = withTimeoutOrNull(CONNECT_WAIT_MS) {
                while (session()?.isRegistered != true) delay(POLL_MS)
                session()
            }
            val node = nodeId()
            if (live == null || node == null) return LinkResult.error("MuseDive is not connected to Muse")
            val chat = prefs.voiceChat() ?: return LinkResult.error("chat.send_text failed")
            val id = turns.incrementAndGet()
            status.heard.value = text
            status.talk.value = TalkPhase.SENDING
            val replies = CopyOnWriteArrayList<String>()
            try {
                val outcome = VoiceTurn(
                    session = live,
                    onHeard = { heard ->
                        status.heard.value = heard
                        if (status.talk.value == TalkPhase.SENDING) status.talk.value = TalkPhase.THINKING
                    },
                    onReply = { replyText ->
                        replies += replyText
                        status.reply.value = replyText
                        onReply(replyText)
                        status.talk.value = TalkPhase.ANSWERING
                        scope.launch { speaker.speak(replyText) }
                    },
                ).runText(chat, node, text)
                // Let the last reply be heard to the end before the turn is over.
                delay(SPEECH_START_MS)
                speaker.speaking.first { !it }
                return when (outcome) {
                    is VoiceTurn.Outcome.Replied, VoiceTurn.Outcome.NoReply -> LinkResult.ok(buildJsonObject {
                        put("sent", JsonPrimitive(true))
                        put("reply_count", JsonPrimitive(replies.size))
                        put("replies", JsonArray(replies.map { JsonPrimitive(it) }))
                    })
                    is VoiceTurn.Outcome.Failed -> LinkResult.error(
                        "chat.send_text failed: ${outcome.reason}" + if (outcome.httpStatus != 0) " (HTTP ${outcome.httpStatus})" else "",
                    )
                }
            } finally {
                if (turns.get() == id) status.talk.value = TalkPhase.IDLE
            }
        } finally {
            textTurnBusy.set(false)
        }
    }

    private fun startTurn() {
        speaker.stop()
        turn?.cancel()
        val id = turns.incrementAndGet()
        turn = scope.launch {
            try {
                runTurn(id)
            } finally {
                audio.abandonAudioFocusRequest(listenFocus)
                if (turns.get() == id) status.talk.value = TalkPhase.IDLE
            }
        }
    }

    private suspend fun runTurn(id: Int) {
        status.talk.value = TalkPhase.PREPARING
        if (textTurnBusy.get()) return tell(R.string.talk_failed)
        if (!recorder.permitted()) return tell(R.string.talk_no_mic)
        val live = withTimeoutOrNull(CONNECT_WAIT_MS) {
            while (session()?.isRegistered != true) delay(POLL_MS)
            session()
        }
        val node = nodeId()
        if (live == null || node == null) return tell(R.string.talk_not_connected)
        val chat = context.museDive.prefs.voiceChat() ?: return tell(R.string.talk_failed)
        audio.requestAudioFocus(listenFocus)
        Tones.listen()
        status.talk.value = TalkPhase.LISTENING
        val note = recorder.record() ?: return tell(R.string.talk_no_mic)
        audio.abandonAudioFocusRequest(listenFocus)
        if (!note.heardSpeech) return tell(R.string.talk_nothing_heard)
        status.talk.value = TalkPhase.SENDING
        status.heard.value = ""
        val outcome = VoiceTurn(
            session = live,
            onHeard = { heard ->
                status.heard.value = heard
                if (turns.get() == id && status.talk.value == TalkPhase.SENDING) status.talk.value = TalkPhase.THINKING
            },
            onReply = { text ->
                status.reply.value = text
                onReply(text)
                if (turns.get() == id) status.talk.value = TalkPhase.ANSWERING
                scope.launch { speaker.speak(text) }
            },
        ).run(chat, node, note.pcm)
        if (outcome is VoiceTurn.Outcome.Failed) tell(R.string.talk_failed)
        // Let the last reply be heard to the end before the turn is over.
        delay(SPEECH_START_MS)
        speaker.speaking.first { !it }
    }

    private fun tell(message: Int) {
        Handler(Looper.getMainLooper()).post { Toast.makeText(context, message, Toast.LENGTH_SHORT).show() }
    }

    private companion object {
        /** A press right after Start may come before the link is up. */
        const val CONNECT_WAIT_MS = 10_000L
        const val POLL_MS = 200L
        /** Text-to-speech takes a moment to report that it started speaking. */
        const val SPEECH_START_MS = 500L
        /** Longest message `chat.send_text` accepts; a turn is a message, not a document. */
        const val MAX_TEXT_LENGTH = 2_000
    }
}
