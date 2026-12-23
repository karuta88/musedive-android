// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.ui.home

import gg.neighbor.musedive.AppStatus.Link
import gg.neighbor.musedive.R
import gg.neighbor.musedive.avatar.MuseLook
import gg.neighbor.musedive.avatar.MuseMode
import gg.neighbor.musedive.core.cue.TalkPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeModelTest {
    private val ready = HomeInputs(
        essentials = true, stepsLeft = 0, link = Link.Ready, talk = TalkPhase.IDLE,
        paused = false, running = true, working = false,
    )

    @Test
    fun readyRestsAndOffersTalk() {
        val home = HomeModel.of(ready)
        assertEquals(MuseLook(MuseMode.IDLE), home.look)
        assertEquals(Primary.TALK, home.primary)
        assertEquals(R.string.home_phase_ready, home.phase)
        assertFalse(home.problem)
        assertNull(home.stepsLeft)
    }

    @Test
    fun unfinishedEssentialsLeadToSetupAndMuseSleeps() {
        val home = HomeModel.of(ready.copy(essentials = false, stepsLeft = 4, link = Link.NotPaired, running = false))
        assertEquals(Primary.SETUP, home.primary)
        assertEquals(MuseMode.OFF, home.look.mode)
        assertEquals(R.string.home_phase_setup, home.phase)
        assertNull("the main key already says so", home.stepsLeft)
    }

    @Test
    fun optionalStepsLeftShowAsAHint() {
        assertEquals(2, HomeModel.of(ready.copy(stepsLeft = 2)).stepsLeft)
    }

    @Test
    fun linkNotRunningOffersStart() {
        val home = HomeModel.of(ready.copy(running = false, link = Link.Off))
        assertEquals(Primary.START, home.primary)
        assertEquals(MuseMode.OFF, home.look.mode)
        assertEquals(R.string.home_phase_off, home.phase)
    }

    @Test
    fun connectingBootsAndRetryingSaysWhy() {
        assertEquals(MuseMode.BOOT, HomeModel.of(ready.copy(link = Link.Connecting)).look.mode)
        val retrying = HomeModel.of(ready.copy(link = Link.Retrying("timeout")))
        assertEquals(MuseMode.BOOT, retrying.look.mode)
        assertEquals("timeout", retrying.raw)
        assertEquals(Primary.TALK, retrying.primary)
    }

    @Test
    fun pairAgainIsAProblemWithItsOwnKey() {
        val home = HomeModel.of(ready.copy(link = Link.PairAgain))
        assertEquals(Primary.PAIR, home.primary)
        assertEquals(MuseMode.ERROR, home.look.mode)
        assertTrue(home.problem)
    }

    @Test
    fun pausedSleepsAndOffersResume() {
        val home = HomeModel.of(ready.copy(paused = true))
        assertEquals(Primary.RESUME, home.primary)
        assertEquals(MuseMode.OFF, home.look.mode)
        assertEquals(R.string.home_phase_paused, home.phase)
    }

    @Test
    fun workingGlowsWarmAndOffersStop() {
        val home = HomeModel.of(ready.copy(working = true))
        assertEquals(MuseLook(MuseMode.THINKING, working = true), home.look)
        assertEquals(Primary.STOP, home.primary)
        assertEquals(R.string.home_phase_working, home.phase)
    }

    @Test
    fun aTurnFollowsTheTalkPhase() {
        fun at(phase: TalkPhase) = HomeModel.of(ready.copy(talk = phase))
        assertEquals(MuseMode.BOOT, at(TalkPhase.PREPARING).look.mode)
        assertEquals(MuseMode.LISTENING, at(TalkPhase.LISTENING).look.mode)
        assertEquals(MuseMode.THINKING, at(TalkPhase.SENDING).look.mode)
        assertEquals(MuseMode.THINKING, at(TalkPhase.THINKING).look.mode)
        assertEquals(MuseMode.SPEAKING, at(TalkPhase.ANSWERING).look.mode)
        assertEquals(Primary.SEND, at(TalkPhase.LISTENING).primary)
        assertEquals(Primary.SEND, at(TalkPhase.PREPARING).primary)
        assertEquals(Primary.TALK, at(TalkPhase.ANSWERING).primary)
        assertTrue(at(TalkPhase.THINKING).talking)
        assertFalse(at(TalkPhase.IDLE).talking)
    }

    @Test
    fun stopWinsWhileMuseWorksDuringATurn() {
        val home = HomeModel.of(ready.copy(working = true, talk = TalkPhase.ANSWERING))
        assertEquals(Primary.STOP, home.primary)
        assertEquals(MuseMode.SPEAKING, home.look.mode)
    }

    @Test
    fun pauseWinsOverWork() {
        assertEquals(Primary.RESUME, HomeModel.of(ready.copy(paused = true, working = true)).primary)
    }

    @Test fun setupBeforeResumeWhenConsentMissing() {
        assertEquals(Primary.SETUP, HomeModel.of(ready.copy(essentials = false, paused = true)).primary)
    }

    @Test
    fun writingNeedsTheLinkAndConsentButNoMicrophone() {
        assertTrue(ready.writable)
        assertTrue(ready.copy(microphone = false).writable)
        assertTrue("a new turn may start while Muse answers", ready.copy(talk = TalkPhase.ANSWERING, working = true).writable)
        assertTrue("typing may go on while the link comes back", ready.copy(link = Link.Retrying("timeout")).writable)
        assertFalse(ready.copy(talk = TalkPhase.LISTENING).writable)
        assertFalse(ready.copy(paused = true).writable)
        assertFalse(ready.copy(running = false, link = Link.Off).writable)
        assertFalse(ready.copy(link = Link.PairAgain).writable)
        assertFalse(ready.copy(essentials = false).writable)
    }

    @Test fun noMicRoutesToSetupButDoesNotHideStop() {
        val silent = ready.copy(microphone = false)
        assertEquals(Primary.SETUP, HomeModel.of(silent).primary)
        assertEquals(Primary.STOP, HomeModel.of(silent.copy(working = true)).primary)
    }
}
