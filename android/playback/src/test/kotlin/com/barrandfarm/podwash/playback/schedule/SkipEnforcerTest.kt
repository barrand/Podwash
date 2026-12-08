package com.barrandfarm.podwash.playback.schedule

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SkipEnforcerTest {
    private val ad = CensorSpan(10_000_000, 40_000_000, CensorAction.SKIP, CensorSpan.SOURCE_UNRELATED_CONTENT)
    private val mute = CensorSpan(50_000_000, 50_500_000, CensorAction.MUTE)
    private lateinit var enforcer: SkipEnforcer

    @Before
    fun setUp() {
        enforcer = SkipEnforcer().apply { schedule = IntervalSchedule.of(listOf(ad, mute)) }
    }

    @Test
    fun playingIntoSkipJumpsToEndAndRecordsLastSkip() {
        assertNull(enforcer.onPlaybackPosition(9_990_000))
        val jump = enforcer.onPlaybackPosition(10_010_000)!!
        assertEquals(40_000_000, jump.toUs)
        assertEquals(jump, enforcer.lastSkip)
        assertNull(enforcer.onPlaybackPosition(40_000_000))
    }

    @Test
    fun startingInsideSkipSpanSkipsIt() {
        assertEquals(40_000_000, enforcer.onPlaybackPosition(25_000_000)!!.toUs)
    }

    @Test
    fun replayOverridesSoTheSegmentIsNotImmediatelyReSkipped() {
        enforcer.onPlaybackPosition(10_000_000)
        val replayFrom = enforcer.replayLastSkip()
        assertEquals(10_000_000L, replayFrom)
        assertNull(enforcer.lastSkip)
        assertTrue(ad.key in enforcer.overrides)
        // Playing through the whole span afterwards: never re-skipped.
        for (t in 10_000_000L..40_000_000L step 250_000) assertNull(enforcer.onPlaybackPosition(t))
        // Even after seeking back before it later in the same episode.
        enforcer.onUserSeek(0)
        assertNull(enforcer.onPlaybackPosition(10_000_000))
    }

    @Test
    fun replayWithNothingSkippedIsNoOp() {
        assertNull(enforcer.replayLastSkip())
    }

    @Test
    fun userSeekIntoSkipPlaysItUntilThePlayheadLeaves() {
        enforcer.onUserSeek(20_000_000)
        assertNull(enforcer.onPlaybackPosition(20_000_000))
        assertNull(enforcer.onPlaybackPosition(39_900_000))
        assertTrue(ad.key in enforcer.overrides)
        // Leaves the span; seek back before it and play in: skipped again.
        assertNull(enforcer.onPlaybackPosition(40_100_000))
        enforcer.onUserSeek(5_000_000)
        assertNull(enforcer.onPlaybackPosition(5_000_000))
        assertEquals(40_000_000, enforcer.onPlaybackPosition(10_000_000)!!.toUs)
    }

    @Test
    fun userSeekOutsideSkipDoesNotSuppress() {
        enforcer.onUserSeek(5_000_000)
        assertTrue(enforcer.overrides.isEmpty())
    }

    @Test
    fun episodeChangeForgetsOverrides() {
        enforcer.replay(ad)
        enforcer.onEpisodeChanged()
        assertTrue(enforcer.overrides.isEmpty())
        assertEquals(40_000_000, enforcer.onPlaybackPosition(10_000_000)!!.toUs)
    }

    @Test
    fun clearOverrideReEnables() {
        enforcer.replay(ad)
        enforcer.clearOverride(ad)
        assertEquals(40_000_000, enforcer.onPlaybackPosition(15_000_000)!!.toUs)
    }

    @Test
    fun scheduleGrowthKeepsOverrides() {
        enforcer.replay(ad)
        enforcer.schedule = enforcer.schedule.plus(listOf(CensorSpan(60_000_000, 61_000_000, CensorAction.SKIP)))
        assertNull(enforcer.onPlaybackPosition(15_000_000))
        assertEquals(61_000_000, enforcer.onPlaybackPosition(60_000_000)!!.toUs)
    }
}
