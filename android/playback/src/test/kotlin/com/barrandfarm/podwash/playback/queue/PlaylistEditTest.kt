package com.barrandfarm.podwash.playback.queue

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaylistEditTest {
    /** Applies an edit the way the engine does, to check the resulting playlist. */
    private fun apply(ids: List<String>, edit: PlaylistEdit): List<String> {
        var list = ids
        edit.tailFrom?.let { list = list.subList(0, it) }
        list = list.drop(edit.removeBefore)
        edit.append?.let { list = list + it }
        return list
    }

    private fun plan(ids: List<String>, current: Int, next: String?) =
        apply(ids, PlaylistEdit.toPlan(ids, current, next))

    @Test
    fun appendsThePlannedNextAfterALoneEpisode() {
        assertEquals(listOf("a", "b"), plan(listOf("a"), 0, "b"))
    }

    @Test
    fun alreadyPlannedIsNoEdit() {
        assertTrue(PlaylistEdit.toPlan(listOf("a", "b"), 0, "b").isEmpty)
        assertTrue(PlaylistEdit.toPlan(listOf("a"), 0, null).isEmpty)
    }

    @Test
    fun replacesAStalePlan() {
        assertEquals(listOf("a", "c"), plan(listOf("a", "b"), 0, "c"))
    }

    @Test
    fun dropsAPlanWhenNothingIsReady() {
        assertEquals(listOf("a"), plan(listOf("a", "b", "c"), 0, null))
    }

    @Test
    fun trimsExtraItemsButKeepsAMatchingFirstOne() {
        val edit = PlaylistEdit.toPlan(listOf("a", "b", "c"), 0, "b")
        assertEquals(PlaylistEdit(0, 2, null), edit)
        assertEquals(listOf("a", "b"), apply(listOf("a", "b", "c"), edit))
    }

    @Test
    fun dropsEpisodesBeforeTheCurrentOne() {
        // After a gapless move onto "b", "a" goes and the next plan follows "b".
        assertEquals(listOf("b", "c"), plan(listOf("a", "b"), 1, "c"))
        assertEquals(listOf("b"), plan(listOf("a", "b"), 1, null))
    }

    @Test
    fun noCurrentItemMeansNoEdit() {
        assertTrue(PlaylistEdit.toPlan(emptyList(), -1, "b").isEmpty)
        assertTrue(PlaylistEdit.toPlan(listOf("a"), 3, "b").isEmpty)
    }
}
