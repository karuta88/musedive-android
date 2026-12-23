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
import gg.neighbor.musedive.core.command.Params
import gg.neighbor.musedive.core.cue.TalkPhase
import gg.neighbor.musedive.core.cue.TalkPress
import gg.neighbor.musedive.core.link.GadgetSession
import gg.neighbor.musedive.core.link.LinkResult
import gg.neighbor.musedive.core.link.TextTurn
import gg.neighbor.musedive.core.link.TurnSlot
import gg.neighbor.musedive.core.link.VoiceTurn
import gg.neighbor.musedive.cue.Tones
import gg.neighbor.musedive.museDive
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject

/**
 * A spoken turn with Muse, started by any talk trigger: listen, send the note over the gadget's own session, speak
 * the replies (DESIGN.md 8.3). A press while Muse answers starts a new turn; Muse's work on the phone goes on.
 * A written turn (8.4) starts from the home screen's text field, or from Muse in another chat.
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
    private val slot = TurnSlot(scope, speaker) { status.talk.value = TalkPhase.IDLE }

    fun press() {
        when (TalkPress.action(status.talk.value)) {
            TalkPress.Action.SEND_NOW -> recorder.finishNow()
            TalkPress.Action.START_LISTENING, TalkPress.Action.NEW_TURN -> startTurn()
        }
    }

    fun shutdown() {
        slot.close()
        speaker.shutdown()
    }

    /**
     * The `chat.send_text` tool: a written turn in the same chat a spoken one uses, its replies spoken and shown as
     * usual and handed back to the caller ([TextTurn]). It is refused while another turn waits for Muse; once only
     * speech is left of that one, it may start. The owner comes first: a new turn of theirs, Pause or Stop ends it.
     */
    suspend fun sendTextFromMuse(params: JsonObject): JsonObject =
        when (val start = startWritten(Params(params).string("text").orEmpty(), typed = false)) {
            is Start.Began -> start.turn.result()
            is Start.Refused -> LinkResult.error(start.why)
        }

    /**
     * The owner typed to Muse on the home screen: like a talk press, it takes the place of the turn before. False
     * when nothing was sent; what fails after that comes back through [gg.neighbor.musedive.AppStatus.unsent].
     */
    fun sendTyped(text: String): Boolean {
        val began = startWritten(text, typed = true) is Start.Began
        if (!began) tell(R.string.talk_not_connected)
        return began
    }

    private sealed class Start {
        class Began(val turn: TextTurn) : Start()
        class Refused(val why: String) : Start()
    }

    private fun startWritten(text: String, typed: Boolean): Start {
        TextTurn.problem(text)?.let { return Start.Refused(it) }
        val prefs = context.museDive.prefs
        if (prefs.policy.value.paused || !prefs.agreed.value) return Start.Refused("paused by the owner")
        val live = session()?.takeIf { it.isRegistered }
        val node = nodeId()
        if (live == null || node == null) return Start.Refused("MuseDive is not connected to Muse")
        val chat = prefs.voiceChat() ?: return Start.Refused("chat.send_text failed: this phone's chat could not be saved")
        val turn = TurnSlot.Turn()
        val next = TextTurn(live, chat, node, text, onHeard = { heard(turn, it) }, onReply = { replied(turn, it) })
        val refusal = slot.begin(turn, next, byOwner = typed, ended = { if (typed) giveBack(next) }) {
            slot.whenCurrent(turn) {
                status.heard.value = text
                status.reply.value = ""
                status.talk.value = TalkPhase.SENDING
            }
            val outcome = next.run()
            slot.museDone(turn)
            // Words Muse may have stay out of the field: sending them again is the owner's call.
            if (typed && outcome !is VoiceTurn.Outcome.Replied && !giveBack(next)) tell(R.string.write_unconfirmed)
            slot.speechEnds()
        }
        return if (refusal == null) Start.Began(next) else Start.Refused(refusal)
    }

    /** Typed words Muse cannot have go back to the field, also when Pause, Stop or a new turn cut theirs short. */
    private fun giveBack(turn: TextTurn): Boolean {
        val words = turn.takeBack() ?: return false
        status.unsent.update { waiting -> if (waiting == null) words else waiting + "\n" + words }
        tell(R.string.write_not_sent)
        return true
    }

    /** The owner paused MuseDive or pressed Stop: the turn ends with what runs on the phone, and the phone goes quiet. */
    fun stop() = slot.stop()

    private fun startTurn() {
        val turn = TurnSlot.Turn()
        slot.begin(turn, null, byOwner = true) {
            try {
                runTurn(turn)
            } finally {
                audio.abandonAudioFocusRequest(listenFocus)
            }
        }
    }

    private fun heard(turn: TurnSlot.Turn, words: String) {
        slot.whenCurrent(turn) {
            status.heard.value = words
            if (status.talk.value == TalkPhase.SENDING) status.talk.value = TalkPhase.THINKING
        }
    }

    private fun replied(turn: TurnSlot.Turn, text: String) {
        val said = slot.say(turn, text) {
            status.reply.value = text
            status.talk.value = TalkPhase.ANSWERING
        }
        if (said) onReply(text)
    }

    private suspend fun runTurn(turn: TurnSlot.Turn) {
        // A turn stopped between two steps must not put its phase over the next turn's.
        fun phase(now: TalkPhase) = slot.whenCurrent(turn) { status.talk.value = now }
        phase(TalkPhase.PREPARING)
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
        phase(TalkPhase.LISTENING)
        val note = recorder.record() ?: return tell(R.string.talk_no_mic)
        audio.abandonAudioFocusRequest(listenFocus)
        if (!note.heardSpeech) return tell(R.string.talk_nothing_heard)
        phase(TalkPhase.SENDING)
        status.heard.value = ""
        val outcome = VoiceTurn(
            session = live,
            onHeard = { heard(turn, it) },
            onReply = { replied(turn, it) },
        ).run(chat, node, note.pcm)
        slot.museDone(turn)
        if (outcome is VoiceTurn.Outcome.Failed) tell(R.string.talk_failed)
        slot.speechEnds()
    }

    private fun tell(message: Int) {
        Handler(Looper.getMainLooper()).post { Toast.makeText(context, message, Toast.LENGTH_SHORT).show() }
    }

    private companion object {
        /** A press right after Start may come before the link is up. */
        const val CONNECT_WAIT_MS = 10_000L
        const val POLL_MS = 200L
    }
}
