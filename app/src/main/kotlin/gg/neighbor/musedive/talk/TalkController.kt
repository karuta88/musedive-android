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
import gg.neighbor.musedive.core.link.VoiceTurn
import gg.neighbor.musedive.cue.Tones
import gg.neighbor.musedive.museDive
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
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
    private val turns = AtomicInteger(0)
    /** Guards the three below: the owner's presses come on the main thread, Muse's calls on the link's. */
    private val lock = Any()
    private var turn: Job? = null
    /** The turn Muse has not finished answering, or 0. */
    private var waiting = 0
    /** That turn, when it is a written one. */
    private var written: TextTurn? = null

    fun press() {
        when (TalkPress.action(status.talk.value)) {
            TalkPress.Action.SEND_NOW -> recorder.finishNow()
            TalkPress.Action.START_LISTENING, TalkPress.Action.NEW_TURN -> startTurn()
        }
    }

    fun shutdown() {
        synchronized(lock) { turn?.cancel() }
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
        synchronized(lock) {
            if (typed) {
                speaker.stop()
                written?.stopped(INTERRUPTED)
            } else if (waiting != 0) {
                return Start.Refused(if (written != null) "a text turn is already in progress" else "a voice turn is already in progress")
            }
            val id = turns.incrementAndGet()
            val next = TextTurn(live, chat, node, text, onHeard = { heard(id, it) }, onReply = { replied(id, it) })
            begin(id, next) {
                status.heard.value = text
                status.reply.value = ""
                status.talk.value = TalkPhase.SENDING
                val outcome = next.run()
                museDone(id)
                if (typed && outcome !is VoiceTurn.Outcome.Replied) unanswered(next)
                speechEnds()
            }
            return Start.Began(next)
        }
    }

    /** Typed words Muse cannot have go back to the field; for words it may have, sending again is the owner's call. */
    private fun unanswered(turn: TextTurn) {
        if (!turn.sent) status.unsent.value = turn.text
        tell(if (turn.sent) R.string.write_unconfirmed else R.string.write_not_sent)
    }

    /** The owner paused MuseDive or pressed Stop: a written turn ends with what runs on the phone. */
    fun stopWritten() {
        synchronized(lock) {
            val stopping = written ?: return
            stopping.stopped("stopped by the owner")
            turn?.cancel()
        }
    }

    private fun startTurn() {
        speaker.stop()
        synchronized(lock) {
            written?.stopped(INTERRUPTED)
            val id = turns.incrementAndGet()
            begin(id, null) {
                try {
                    runTurn(id)
                } finally {
                    audio.abandonAudioFocusRequest(listenFocus)
                }
            }
        }
    }

    /** Makes [work] the current turn, ending the one before; called with [lock] held. */
    private fun begin(id: Int, text: TextTurn?, work: suspend () -> Unit) {
        turn?.cancel()
        waiting = id
        written = text
        // On completion rather than in a finally: a turn cancelled before it ran must be cleared away too.
        turn = scope.launch { work() }.also { job ->
            job.invokeOnCompletion {
                text?.stopped("the turn ended early")
                synchronized(lock) {
                    museDone(id)
                    if (turns.get() == id) status.talk.value = TalkPhase.IDLE
                }
            }
        }
    }

    /** Muse owes turn [id] nothing more; from here on it is only spoken to its end. */
    private fun museDone(id: Int) = synchronized(lock) {
        if (waiting == id) {
            waiting = 0
            written = null
        }
    }

    private fun heard(id: Int, words: String) {
        status.heard.value = words
        if (turns.get() == id && status.talk.value == TalkPhase.SENDING) status.talk.value = TalkPhase.THINKING
    }

    private fun replied(id: Int, text: String) {
        status.reply.value = text
        onReply(text)
        if (turns.get() == id) status.talk.value = TalkPhase.ANSWERING
        scope.launch { speaker.speak(text) }
    }

    /** Lets the last reply be heard to the end before the turn is over. */
    private suspend fun speechEnds() {
        delay(SPEECH_START_MS)
        speaker.speaking.first { !it }
    }

    private suspend fun runTurn(id: Int) {
        status.talk.value = TalkPhase.PREPARING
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
            onHeard = { heard(id, it) },
            onReply = { replied(id, it) },
        ).run(chat, node, note.pcm)
        museDone(id)
        if (outcome is VoiceTurn.Outcome.Failed) tell(R.string.talk_failed)
        speechEnds()
    }

    private fun tell(message: Int) {
        Handler(Looper.getMainLooper()).post { Toast.makeText(context, message, Toast.LENGTH_SHORT).show() }
    }

    private companion object {
        const val INTERRUPTED = "interrupted: the owner started another turn"
        /** A press right after Start may come before the link is up. */
        const val CONNECT_WAIT_MS = 10_000L
        const val POLL_MS = 200L
        /** Text-to-speech takes a moment to report that it started speaking. */
        const val SPEECH_START_MS = 500L
    }
}
