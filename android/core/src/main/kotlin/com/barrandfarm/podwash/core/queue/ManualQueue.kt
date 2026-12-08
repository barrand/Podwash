package com.barrandfarm.podwash.core.queue

import com.barrandfarm.podwash.core.model.EpisodeKey
import com.barrandfarm.podwash.core.model.QueueEntry
import com.barrandfarm.podwash.core.model.QueueIntent

/**
 * Pure edits of manual Up Next (iOS `QueueStore`). Every function returns a new list
 * holding each key at most once; pass them to `QueueRepository.update`.
 */
object ManualQueue {
    /** Removes later duplicates, keeping the first occurrence's position and intent. */
    fun normalized(entries: List<QueueEntry>): List<QueueEntry> {
        val seen = HashSet<EpisodeKey>()
        return entries.filter { seen.add(it.key) }
    }

    fun keys(entries: List<QueueEntry>): List<EpisodeKey> = entries.map { it.key }

    /** Add to Up Next: appends once; an existing entry keeps its place and intent. */
    fun add(entries: List<QueueEntry>, key: EpisodeKey, intent: QueueIntent = QueueIntent.PLAY): List<QueueEntry> =
        if (entries.any { it.key == key }) normalized(entries) else normalized(entries) + QueueEntry(key, intent)

    /**
     * Play Next: puts [key] first. An existing entry is promoted, not duplicated. A replay
     * request upgrades the entry to [QueueIntent.REPLAY]; an ordinary request keeps an
     * existing replay intent (iOS only writes a replay source, never clears one).
     */
    fun playNext(entries: List<QueueEntry>, key: EpisodeKey, intent: QueueIntent = QueueIntent.PLAY): List<QueueEntry> {
        val existing = entries.firstOrNull { it.key == key }
        val resolved = if (intent == QueueIntent.REPLAY) QueueIntent.REPLAY else existing?.intent ?: QueueIntent.PLAY
        return listOf(QueueEntry(key, resolved)) + normalized(entries).filter { it.key != key }
    }

    fun remove(entries: List<QueueEntry>, key: EpisodeKey): List<QueueEntry> = normalized(entries).filter {
        it.key !=
            key
    }

    /** Moves [key] to [toIndex] (clamped). Unknown keys leave the queue unchanged. */
    fun move(entries: List<QueueEntry>, key: EpisodeKey, toIndex: Int): List<QueueEntry> {
        val list = normalized(entries).toMutableList()
        val from = list.indexOfFirst { it.key == key }
        if (from < 0) return list
        val entry = list.removeAt(from)
        list.add(toIndex.coerceIn(0, list.size), entry)
        return list
    }

    fun clear(): List<QueueEntry> = emptyList()

    /**
     * Starting [selected] immediately while [current] is interrupted (iOS
     * `prepareForImmediatePlayback`): [selected] leaves Up Next and [current] goes first
     * so it stays resumable. For `[A, B, C]` with current `X`, selecting `B` gives `[X, A, C]`.
     * Apply only once playback of [selected] was accepted.
     */
    fun interruptFor(entries: List<QueueEntry>, selected: EpisodeKey, current: EpisodeKey?): List<QueueEntry> {
        val rest = normalized(entries).filter { it.key != selected && it.key != current }
        if (current == null || current == selected) return rest
        val currentEntry = entries.firstOrNull { it.key == current } ?: QueueEntry(current)
        return listOf(currentEntry.copy(intent = QueueIntent.PLAY)) + rest
    }
}

/**
 * Undo for one queue mutation (5-second shell Undo). Undo restores only the affected
 * membership relative to its captured neighbours, so changes made after the mutation
 * (adds, reorders, removals of other entries) are kept.
 */
sealed interface QueueUndo {
    /** Undo for removing (or marking played) one entry. */
    data class Removal(val entry: QueueEntry, val previous: List<QueueEntry>) : QueueUndo

    /** Undo for Clear Up Next. */
    data class Clear(val previous: List<QueueEntry>) : QueueUndo

    /** Applies the undo to the current queue. */
    fun restore(current: List<QueueEntry>): List<QueueEntry> = when (this) {
        is Removal -> restoreRemoval(current)
        is Clear -> {
            val now = ManualQueue.normalized(current)
            val currentKeys = now.map { it.key }.toSet()
            // Restored entries go first in their old order; anything added since follows, once.
            previous.filter { it.key !in currentKeys } + now
        }
    }

    private fun Removal.restoreRemoval(current: List<QueueEntry>): List<QueueEntry> {
        val oldKeys = previous.map { it.key }
        val oldIndex = oldKeys.indexOf(entry.key)
        if (oldIndex < 0) return ManualQueue.normalized(current)
        // An entry re-added since keeps its newer intent but returns to its old place.
        val restored = current.firstOrNull { it.key == entry.key } ?: entry
        val list = ManualQueue.normalized(current).filter { it.key != entry.key }.toMutableList()
        val successorIndex = oldKeys.drop(oldIndex + 1).firstNotNullOfOrNull { k ->
            list.indexOfFirst { it.key == k }.takeIf { it >= 0 }
        }
        val predecessorIndex = oldKeys.take(oldIndex).asReversed().firstNotNullOfOrNull { k ->
            list.indexOfFirst { it.key == k }.takeIf { it >= 0 }?.plus(1)
        }
        list.add(successorIndex ?: predecessorIndex ?: minOf(oldIndex, list.size), restored)
        return list
    }

    companion object {
        /** Removes [key] and returns the new queue with its undo (null undo if absent). */
        fun remove(current: List<QueueEntry>, key: EpisodeKey): Pair<List<QueueEntry>, Removal?> {
            val entry = current.firstOrNull { it.key == key } ?: return ManualQueue.normalized(current) to null
            return ManualQueue.remove(current, key) to Removal(entry, ManualQueue.normalized(current))
        }

        fun clear(current: List<QueueEntry>): Pair<List<QueueEntry>, Clear> =
            ManualQueue.clear() to Clear(ManualQueue.normalized(current))
    }
}
