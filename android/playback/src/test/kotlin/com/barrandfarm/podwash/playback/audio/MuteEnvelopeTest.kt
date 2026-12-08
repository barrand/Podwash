package com.barrandfarm.podwash.playback.audio

import com.barrandfarm.podwash.playback.schedule.CensorAction
import com.barrandfarm.podwash.playback.schedule.CensorSpan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MuteEnvelopeTest {
    private val fade = 20_000L
    private fun mute(s: Long, e: Long) = CensorSpan(s, e, CensorAction.MUTE)
    private fun skip(s: Long, e: Long) = CensorSpan(s, e, CensorAction.SKIP)

    @Test
    fun spanInteriorIsZeroAndRampsSitOutside() {
        val env = MuteEnvelope.of(listOf(mute(1_000_000, 1_500_000)), fade)
        assertEquals(1.0, env.gainAt(979_999), 0.0)
        assertEquals(1.0, env.gainAt(980_000), 0.0)
        assertEquals(0.5, env.gainAt(990_000), 1e-9)
        assertEquals(0.0, env.gainAt(1_000_000), 0.0)
        assertEquals(0.0, env.gainAt(1_499_999), 0.0)
        assertEquals(0.0, env.gainAt(1_500_000), 0.0) // up-ramp starts at 0
        assertEquals(0.5, env.gainAt(1_510_000), 1e-9)
        assertEquals(1.0, env.gainAt(1_520_000), 0.0)
    }

    @Test
    fun closeSpansTakeTheLowerGainSoRampsNeverBump() {
        // 10 ms gap < 2 x fade: up-ramp of the first and down-ramp of the second overlap.
        val env = MuteEnvelope.of(listOf(mute(0, 100_000), mute(110_000, 200_000)), fade)
        // Peak in the gap is where the ramps cross: 5 ms into a 20 ms ramp = 0.25.
        for (t in 100_000L until 110_000L) assertTrue(env.gainAt(t) <= 0.25 + 1e-9)
        assertEquals(0.125, env.gainAt(102_500), 1e-9) // min(up 0.125, down 0.375)
    }

    @Test
    fun rampBeforeZeroIsShortened() {
        val env = MuteEnvelope.of(listOf(mute(10_000, 50_000)), fade)
        assertEquals(1.0, env.gainAt(0), 0.0)
        assertEquals(0.5, env.gainAt(5_000), 1e-9)
    }

    @Test
    fun overlayOnlyInsideMuteRegions() {
        val env = MuteEnvelope.of(listOf(mute(100, 200), skip(300, 400)), fade)
        assertEquals(MuteRegion(100, 200, true), env.overlayRegionAt(100))
        assertNull(env.overlayRegionAt(99))
        assertNull(env.overlayRegionAt(200))
        assertNull(env.overlayRegionAt(350))
    }

    @Test
    fun touchesCoversRampsAndRegions() {
        val env = MuteEnvelope.of(listOf(mute(1_000_000, 2_000_000)), fade)
        assertFalse(env.touches(0, 980_000))
        assertTrue(env.touches(0, 980_001))
        assertTrue(env.touches(1_500_000, 1_600_000))
        assertTrue(env.touches(2_019_999, 3_000_000))
        assertFalse(env.touches(2_020_000, 3_000_000))
        assertFalse(MuteEnvelope.EMPTY.touches(0, Long.MAX_VALUE / 2))
    }

    @Test
    fun overlappingSpansMergeAndKeepOverlayIfAnyMute() {
        val env = MuteEnvelope.of(listOf(skip(0, 100), mute(50, 150)), fade)
        assertEquals(listOf(MuteRegion(0, 150, true)), env.regions)
    }
}
