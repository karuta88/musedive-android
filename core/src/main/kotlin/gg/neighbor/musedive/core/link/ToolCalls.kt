// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.core.link

import java.util.concurrent.atomic.AtomicInteger

/**
 * Muse's calls to this phone's tools on one link: a written turn lasts while they go on ([VoiceTurn]).
 * `chat.send_text` itself does not count, since it is the call that waits for the turn.
 */
class ToolCalls {
    private val startedCount = AtomicInteger()
    private val runningCount = AtomicInteger()

    val started: Int get() = startedCount.get()
    val running: Int get() = runningCount.get()

    internal fun began(command: String) {
        if (command == GadgetTools.SEND_TEXT) return
        runningCount.incrementAndGet()
        startedCount.incrementAndGet()
    }

    internal fun ended(command: String) {
        if (command != GadgetTools.SEND_TEXT) runningCount.decrementAndGet()
    }
}
