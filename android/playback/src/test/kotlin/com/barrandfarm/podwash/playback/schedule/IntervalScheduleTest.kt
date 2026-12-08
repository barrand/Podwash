package com.barrandfarm.podwash.playback.schedule

import com.barrandfarm.podwash.core.MuteInterval
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IntervalScheduleTest {
    private fun mute(s: Long, e: Long) = CensorSpan(s, e, CensorAction.MUTE)
    private fun skip(s: Long, e: Long) = CensorSpan(s, e, CensorAction.SKIP, CensorSpan.SOURCE_UNRELATED_CONTENT)

    @Test
    fun adapterConvertsCoreMuteIntervalsToMicroseconds() {
        val spans = CensorSpans.fromMuteIntervals(
            listOf(MuteInterval(1.0, 1.5), MuteInterval(3.0000005, 3.4), MuteInterval(Double.NaN, 2.0)),
        )
        assertEquals(listOf(mute(1_000_000, 1_500_000), mute(3_000_001, 3_400_000)), spans)
    }

    @Test
    fun normalizesSortsMergesAndDropsEmptySpans() {
        val schedule = IntervalSchedule.of(
            listOf(mute(5, 9), mute(1, 3), mute(3, 4), mute(7, 7), mute(-10, 0), skip(2, 6), mute(8, 12)),
        )
        assertEquals(listOf(mute(1, 4), skip(2, 6), mute(5, 12)), schedule.spans)
    }

    @Test
    fun activeSpanIsHalfOpenAndSkipWinsOverMute() {
        val schedule = IntervalSchedule.of(listOf(mute(100, 200), skip(150, 300)))
        assertNull(schedule.activeAt(99))
        assertEquals(mute(100, 200), schedule.activeAt(100))
        assertEquals(skip(150, 300), schedule.activeAt(150))
        assertEquals(skip(150, 300), schedule.activeAt(299))
        assertNull(schedule.activeAt(300))
        // Overridden skip under a mute: the mute is what's happening.
        assertEquals(mute(100, 200), schedule.activeAt(160, setOf(skip(150, 300).key)))
        // Overridden skip alone is still reported (UI can say "playing skipped segment").
        assertEquals(skip(150, 300), schedule.activeAt(250, setOf(skip(150, 300).key)))
    }

    @Test
    fun skipTargetIsSpanEndAndChainsAdjacentSkips() {
        val a = skip(1_000_000, 2_000_000)
        val b = skip(2_030_000, 3_000_000) // 30 ms gap: within chain tolerance
        val c = skip(4_000_000, 5_000_000) // far away: separate
        val schedule = IntervalSchedule.of(listOf(a, b, c))
        assertNull(schedule.skipTarget(999_999))
        val jump = schedule.skipTarget(1_000_000)!!
        assertEquals(3_000_000, jump.toUs)
        assertEquals(listOf(a, b), jump.spans)
        assertEquals(5_000_000, schedule.skipTarget(4_500_000)!!.toUs)
        assertNull(schedule.skipTarget(5_000_000))
    }

    @Test
    fun overriddenSkipIsNeitherJumpedNorSilenced() {
        val a = skip(1_000, 2_000)
        val m = mute(5_000, 6_000)
        val schedule = IntervalSchedule.of(listOf(a, m))
        assertNull(schedule.skipTarget(1_500, setOf(a.key)))
        assertEquals(listOf(a, m), schedule.silencedSpans())
        assertEquals(listOf(m), schedule.silencedSpans(setOf(a.key)))
        assertEquals(null, schedule.nextSkipAtOrAfter(0, setOf(a.key)))
        assertEquals(a, schedule.nextSkipAtOrAfter(0))
    }

    @Test
    fun muteOnlyScheduleNeverSkips() {
        val schedule = IntervalSchedule.of(listOf(mute(0, 10_000_000)))
        assertNull(schedule.skipTarget(5_000_000))
        assertNull(schedule.nextSkipAtOrAfter(0))
    }

    @Test
    fun plusAppendsAndRenormalizes() {
        val schedule = IntervalSchedule.of(listOf(mute(0, 10))).plus(listOf(mute(5, 20), skip(30, 40)))
        assertEquals(listOf(mute(0, 20), skip(30, 40)), schedule.spans)
        assertTrue(IntervalSchedule.EMPTY.isEmpty)
    }
}
