package com.barrandfarm.podwash.playback.timer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SleepTimerTest {
    private var now = 1_000L
    private val timer = SleepTimer { now }

    @Test
    fun durationFiresOnceAtDeadline() {
        timer.set(SleepTimerRequest.After(60_000))
        now += 30_000
        assertFalse(timer.tick())
        assertEquals(30_000L, (timer.state as SleepTimerState.Counting).remainingMs)
        now += 29_999
        assertFalse(timer.tick())
        now += 1
        assertTrue(timer.tick())
        assertEquals(SleepTimerState.Off, timer.state)
        now += 60_000
        assertFalse(timer.tick())
    }

    @Test
    fun extendRestartsFromNow() {
        timer.set(SleepTimerRequest.After(60_000))
        now += 30_000
        timer.extend(120_000) // iOS AC3: at T=30 extend(+120) fires at T=150
        now += 119_999
        assertFalse(timer.tick())
        now += 1
        assertTrue(timer.tick())
    }

    @Test
    fun extendDoesNothingWhenOff() {
        timer.extend(10_000)
        assertEquals(SleepTimerState.Off, timer.state)
    }

    @Test
    fun endOfEpisodeFiresOnEpisodeEndOnly() {
        timer.set(SleepTimerRequest.EndOfEpisode)
        assertTrue(timer.pausesAtEndOfEpisode)
        now += 10_000_000
        assertFalse(timer.tick())
        assertTrue(timer.onEpisodeEnded())
        assertFalse(timer.pausesAtEndOfEpisode)
        assertFalse(timer.onEpisodeEnded())
    }

    @Test
    fun episodeEndDoesNotFireDurationTimer() {
        timer.set(SleepTimerRequest.After(60_000))
        assertFalse(timer.onEpisodeEnded())
        assertTrue(timer.state is SleepTimerState.Counting)
    }

    @Test
    fun cancel() {
        timer.set(SleepTimerRequest.After(1))
        timer.set(SleepTimerRequest.Off)
        now += 10
        assertFalse(timer.tick())
    }
}
