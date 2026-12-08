package com.barrandfarm.podwash.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PositionPolicyTest {
    @Test
    fun resumeRewindsSlightlyAndRestartsFinishedEpisodes() {
        assertEquals(0L, PositionPolicy.resumePositionMs(null, 3_600_000))
        assertEquals(0L, PositionPolicy.resumePositionMs(1_000, 3_600_000))
        assertEquals(598_000L, PositionPolicy.resumePositionMs(600_000, 3_600_000))
        assertEquals(0L, PositionPolicy.resumePositionMs(3_590_000, 3_600_000))
        // Unknown duration: never treated as finished.
        assertEquals(3_588_000L, PositionPolicy.resumePositionMs(3_590_000, 0))
    }

    @Test
    fun completion() {
        assertTrue(PositionPolicy.isCompleted(3_585_000, 3_600_000))
        assertFalse(PositionPolicy.isCompleted(3_584_999, 3_600_000))
        assertFalse(PositionPolicy.isCompleted(5_000, -1))
    }

    @Test
    fun saveCadence() {
        assertTrue(PositionPolicy.shouldSave(0, null))
        assertFalse(PositionPolicy.shouldSave(9_999, 0))
        assertTrue(PositionPolicy.shouldSave(10_000, 0))
    }
}
