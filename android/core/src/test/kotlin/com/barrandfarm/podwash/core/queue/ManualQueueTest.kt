package com.barrandfarm.podwash.core.queue

import com.barrandfarm.podwash.core.model.QueueEntry
import com.barrandfarm.podwash.core.model.QueueIntent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ManualQueueTest {
    private val a = key(FEED_A, "a")
    private val b = key(FEED_A, "b")
    private val c = key(FEED_B, "c")
    private val d = key(FEED_B, "d")
    private val x = key(FEED_C, "x")
    private fun q(vararg k: com.barrandfarm.podwash.core.model.EpisodeKey) = k.map { QueueEntry(it) }
    private fun keys(entries: List<QueueEntry>) = entries.map { it.key }

    @Test fun addAppendsOnceAndKeepsExistingPlace() {
        var queue = ManualQueue.add(emptyList(), a)
        queue = ManualQueue.add(queue, b)
        queue = ManualQueue.add(queue, a)
        assertEquals(listOf(a, b), keys(queue))
    }

    @Test fun playNextInsertsFirstAndPromotesWithoutDuplicating() {
        assertEquals(listOf(c, a, b), keys(ManualQueue.playNext(q(a, b), c)))
        assertEquals(listOf(b, a, c), keys(ManualQueue.playNext(q(a, b, c), b)))
    }

    @Test fun playNextReplayUpgradesIntentAndOrdinaryPlayNextKeepsIt() {
        val replay = ManualQueue.playNext(q(a, b), b, QueueIntent.REPLAY)
        assertEquals(QueueEntry(b, QueueIntent.REPLAY), replay.first())
        val promotedAgain = ManualQueue.playNext(ManualQueue.add(replay, c), b)
        assertEquals(QueueEntry(b, QueueIntent.REPLAY), promotedAgain.first())
    }

    @Test fun moveClampsAndIgnoresUnknown() {
        assertEquals(listOf(b, c, a), keys(ManualQueue.move(q(a, b, c), a, 99)))
        assertEquals(listOf(c, a, b), keys(ManualQueue.move(q(a, b, c), c, -3)))
        assertEquals(listOf(a, b), keys(ManualQueue.move(q(a, b), d, 0)))
    }

    @Test fun removeAndClear() {
        assertEquals(listOf(a, c), keys(ManualQueue.remove(q(a, b, c), b)))
        assertEquals(emptyList<QueueEntry>(), ManualQueue.clear())
    }

    @Test fun interruptingPutsCurrentFirstAndDropsSelected() {
        assertEquals(listOf(x, a, c), keys(ManualQueue.interruptFor(q(a, b, c), b, x)))
        assertEquals(listOf(a, c), keys(ManualQueue.interruptFor(q(a, b, c), b, null)))
        // A replaying current episode becomes an ordinary resumable entry.
        val replaying = ManualQueue.interruptFor(listOf(QueueEntry(x, QueueIntent.REPLAY), QueueEntry(a)), a, x)
        assertEquals(listOf(QueueEntry(x)), replaying)
    }

    @Test fun removalUndoRestoresAtOldPlaceAndKeepsLaterChanges() {
        val (afterRemove, undo) = QueueUndo.remove(q(a, b, c), b)
        assertEquals(listOf(a, c), keys(afterRemove))
        // Later: d added at the end and c moved first.
        val later = ManualQueue.move(ManualQueue.add(afterRemove, d), c, 0) // [c, a, d]
        val restored = undo!!.restore(later)
        // b goes back before its old successor c; d and the move survive.
        assertEquals(listOf(b, c, a, d), keys(restored))
    }

    @Test fun removalUndoFallsBackToPredecessorThenIndex() {
        val (after, undo) = QueueUndo.remove(q(a, b, c), c)
        assertEquals(listOf(a, b, c), keys(undo!!.restore(after)))
        val (_, onlyUndo) = QueueUndo.remove(q(a), a)
        // No old neighbour survives: back at its old index.
        assertEquals(listOf(a, d), keys(onlyUndo!!.restore(q(d))))
        assertNull(QueueUndo.remove(q(a), b).second)
    }

    @Test fun removalUndoRestoresReplayIntent() {
        val start = listOf(QueueEntry(a), QueueEntry(b, QueueIntent.REPLAY))
        val (after, undo) = QueueUndo.remove(start, b)
        assertEquals(start, undo!!.restore(after))
    }

    @Test fun clearUndoMergesWithoutDuplicatingNewEntries() {
        val (cleared, undo) = QueueUndo.clear(q(a, b, c))
        assertEquals(emptyList<QueueEntry>(), cleared)
        val later = ManualQueue.add(ManualQueue.add(cleared, d), b)
        assertEquals(listOf(a, c, d, b), keys(undo.restore(later)))
    }
}
