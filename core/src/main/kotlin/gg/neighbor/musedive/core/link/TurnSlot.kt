// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.core.link

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * The one turn with Muse at a time, spoken or written, and the speech of its replies (DESIGN.md 8). The owner's
 * presses come on the main thread, Muse's calls and replies on the link's, so every change happens under one lock.
 *
 * A turn has two parts: while it is [waiting][Turn.waiting] for Muse it keeps others out, except the owner; after
 * [museDone] only speech is left, another turn may start, and Pause or Stop still ends it.
 *
 * A reply comes in under its [VoiceTurn]'s lock and then takes this one, so nothing may go the other way: under this
 * lock a turn is only put in or taken out. It is told that it is over (its [TextTurn], its job) once the lock is free.
 */
class TurnSlot(private val scope: CoroutineScope, private val voice: Voice, private val onIdle: () -> Unit) {
    /** Speaks replies, one after the other. */
    interface Voice {
        val speaking: StateFlow<Boolean>
        suspend fun speak(text: String)
        fun stop()
    }

    class Turn {
        internal var job: Job? = null
        internal var written: TextTurn? = null
        internal var waiting = true
    }

    private val lock = Any()
    private var current: Turn? = null
    private val speech = SupervisorJob(scope.coroutineContext[Job])

    /**
     * Runs [work] as the current turn; [written] is its text when it has one. A turn [byOwner] takes the place of the
     * one before and silences it; one by Muse is refused while another waits for Muse, and the reason is returned.
     * [ended] is called once the turn is over, however it ended, even when it was cancelled before it ran.
     */
    fun begin(turn: Turn, written: TextTurn?, byOwner: Boolean, ended: () -> Unit = {}, work: suspend () -> Unit): String? {
        val before = synchronized(lock) {
            val before = current
            if (!byOwner && before?.waiting == true) {
                return if (before.written != null) "a text turn is already in progress" else "a voice turn is already in progress"
            }
            if (byOwner) hush()
            turn.written = written
            turn.job = scope.launch { work() }
            current = turn
            before
        }
        before?.end(if (byOwner) INTERRUPTED else ENDED_EARLY)
        // Out here too: for a job that is over already, the handler runs at once.
        turn.job?.invokeOnCompletion { over(turn, ended) }
        return null
    }

    /** Muse owes [turn] nothing more; from here on it is only spoken to its end. */
    fun museDone(turn: Turn) = synchronized(lock) { turn.waiting = false }

    /** Speaks a reply, after [show]; false when [turn] was stopped or replaced meanwhile and nobody waits for it. */
    fun say(turn: Turn, text: String, show: () -> Unit): Boolean = whenCurrent(turn) {
        show()
        scope.launch(speech) { voice.speak(text) }
    }

    /** Runs [change] unless [turn] was stopped or replaced meanwhile. */
    fun whenCurrent(turn: Turn, change: () -> Unit): Boolean = synchronized(lock) {
        val live = current === turn && turn.job?.isActive == true
        if (live) change()
        live
    }

    /** Lets the last reply be heard to the end. */
    suspend fun speechEnds() {
        delay(SPEECH_START_MS)
        voice.speaking.first { !it }
    }

    /**
     * The owner paused MuseDive or pressed Stop: the turn ends, spoken or written, whether it listens, waits for Muse
     * or is only spoken any more. The phone goes quiet and stays so: a reply that comes later is not said.
     */
    fun stop() = clear("stopped by the owner")

    fun close() = clear(ENDED_EARLY)

    private fun clear(reason: String) {
        val turn = synchronized(lock) {
            hush()
            // Idle at once, not when the turn has wound up: a talk press right after this starts a new turn.
            current?.also { take(it) }
        }
        turn?.end(reason)
    }

    /** Takes [turn] out if it is still in; called with the lock held. */
    private fun take(turn: Turn) {
        if (current !== turn) return
        current = null
        onIdle()
    }

    /** Tells a turn that was taken out why, before its own end could; never called with the lock held. */
    private fun Turn.end(reason: String) {
        written?.stopped(reason)
        job?.cancel()
    }

    /** Also drops a reply that still waits for the speech engine, which would otherwise be spoken later. */
    private fun hush() {
        speech.cancelChildren()
        voice.stop()
    }

    private fun over(turn: Turn, ended: () -> Unit) {
        turn.written?.stopped(ENDED_EARLY)
        ended()
        synchronized(lock) { take(turn) }
    }

    private companion object {
        const val INTERRUPTED = "interrupted: the owner started another turn"
        const val ENDED_EARLY = "the turn ended early"
        /** Text-to-speech takes a moment to report that it started speaking. */
        const val SPEECH_START_MS = 500L
    }
}
