// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.talk

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import gg.neighbor.musedive.core.cue.FinishNotice
import gg.neighbor.musedive.core.link.TurnSlot
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Speaks Muse's replies with the phone's text-to-speech (Muse answers gadgets in text). */
class ReplySpeaker(private val context: Context) : TurnSlot.Voice {
    private val ready = CompletableDeferred<Boolean>()
    private val pending = AtomicInteger(0)
    private val _speaking = MutableStateFlow(false)
    override val speaking: StateFlow<Boolean> = _speaking.asStateFlow()
    private val audio = context.getSystemService(AudioManager::class.java)
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT).build())
        .build()

    private val tts: TextToSpeech = TextToSpeech(context) { status -> ready.complete(status == TextToSpeech.SUCCESS) }.apply {
        setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) = Unit
            override fun onDone(utteranceId: String?) = finished()
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) = finished()
            override fun onStop(utteranceId: String?, interrupted: Boolean) = finished()
        })
    }

    override suspend fun speak(text: String) {
        if (!ready.await()) return
        val words = FinishNotice.speakable(text).trim()
        if (words.isEmpty()) return
        val caller = currentCoroutineContext()
        // Under the same lock as stop(): a reply cancelled just before it is either stopped there or never starts.
        synchronized(this) {
            caller.ensureActive()
            if (pending.getAndIncrement() == 0) {
                _speaking.value = true
                audio.requestAudioFocus(focus)
            }
            tts.language = if (JAPANESE.containsMatchIn(words)) Locale.JAPANESE else Locale.getDefault()
            tts.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT).build())
            tts.speak(words, TextToSpeech.QUEUE_ADD, null, "reply-${System.nanoTime()}")
        }
    }

    override fun stop(): Unit = synchronized(this) {
        tts.stop()
        pending.set(0)
        idle()
    }

    fun shutdown() {
        stop()
        tts.shutdown()
    }

    private fun finished() {
        if (pending.decrementAndGet() <= 0) {
            pending.set(0)
            idle()
        }
    }

    private fun idle() {
        _speaking.value = false
        audio.abandonAudioFocusRequest(focus)
    }

    private companion object {
        /** Kana or kanji: the reply is Japanese whatever the phone's language. */
        val JAPANESE = Regex("[\\u3040-\\u30ff\\u4e00-\\u9fff]")
    }
}
