// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive

import android.app.Application
import android.content.Context
import gg.neighbor.musedive.core.command.CommandTrace
import gg.neighbor.musedive.core.cue.TalkPhase
import gg.neighbor.musedive.cue.Notifications
import gg.neighbor.musedive.link.PairingStore
import kotlinx.coroutines.flow.MutableStateFlow

/** Process-wide state shared by the services and the UI (they run in one process). */
class MuseDiveApp : Application() {
    val prefs by lazy { AppPrefs(this) }
    val pairing by lazy { PairingStore(this) }
    val status = AppStatus()

    override fun onCreate() {
        super.onCreate()
        Notifications.createChannels(this)
    }
}

val Context.museDive: MuseDiveApp get() = applicationContext as MuseDiveApp

/** What the screens and notifications show. */
class AppStatus {
    sealed class Link {
        data object Off : Link()
        data object NotPaired : Link()
        data object Connecting : Link()
        data object Ready : Link()
        data class Retrying(val reason: String) : Link()
        data object PairAgain : Link()
    }

    val link = MutableStateFlow<Link>(Link.Off)
    val talk = MutableStateFlow(TalkPhase.IDLE)
    val heard = MutableStateFlow("")
    val reply = MutableStateFlow("")
    /** Typed words that never reached Muse, on their way back to the home screen's field. */
    val unsent = MutableStateFlow<String?>(null)
    /** Muse is acting on the phone: from its first command of a job until the finished notice. */
    val working = MutableStateFlow(false)
    /** A finished notice shown inside the app while it is in front, instead of a notification. */
    val banner = MutableStateFlow<Finish?>(null)
    val appInFront = MutableStateFlow(false)
    val trace = CommandTrace()
}

/** How Muse's work on the phone ended, as the in-app notice shows it. */
data class Finish(val ok: Boolean, val title: String, val body: String)
