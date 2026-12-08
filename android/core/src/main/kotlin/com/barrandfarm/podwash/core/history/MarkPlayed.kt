package com.barrandfarm.podwash.core.history

import com.barrandfarm.podwash.core.model.Episode
import com.barrandfarm.podwash.core.model.EpisodeKey
import com.barrandfarm.podwash.core.queue.QueueUndo
import com.barrandfarm.podwash.core.repository.Clock
import com.barrandfarm.podwash.core.repository.ListeningStores
import java.util.UUID

/** What Undo needs after one Mark as Played. */
data class MarkPlayedReceipt(
    val key: EpisodeKey,
    val previousPlayed: Boolean,
    val history: MarkPlayedUndo?,
    val queue: QueueUndo.Removal?
)

/**
 * Mark as Played / Undo (queue-screen-ux-redesign.md §5, iOS `markPlayedWithUndo` /
 * `restoreQueueMutation`): marks played, dates History and removes the episode from Up
 * Next. Undo restores only this action's effects: History is restored unless a later run
 * re-dated it, the played flag is restored only if still set, and the queue entry returns
 * next to its old neighbours without reverting later queue changes.
 *
 * Playback position is left alone, as on iOS. Audio deletion after the Undo window is the
 * app's job (only if the episode is still played and nothing else protects the file).
 */
class MarkPlayedAction(
    private val stores: ListeningStores,
    private val clock: Clock = Clock.SYSTEM,
    private val newActionId: () -> String = { UUID.randomUUID().toString() }
) {
    suspend fun markPlayed(key: EpisodeKey): MarkPlayedReceipt = stores.transactions.inTransaction {
        val previousPlayed = stores.states.state(key).isPlayed
        stores.states.update(key) { it.copy(isPlayed = true) }
        val podcast = stores.podcasts.podcast(key.feedUrl)
        val existing = stores.history.entry(key)
        val episode = stores.podcasts.episode(key)
            ?: existing?.let { Episode(key, it.episodeTitle, it.publishedAt, it.audioUrl) }
        var historyUndo: MarkPlayedUndo? = null
        if (episode != null) {
            val (row, undo) = ListeningHistory.markPlayed(
                existing,
                episode,
                podcast?.title ?: existing?.showTitle ?: "",
                newActionId(),
                clock.now()
            )
            stores.history.update(key) { row }
            historyUndo = undo
        }
        var queueUndo: QueueUndo.Removal? = null
        stores.queue.update { current ->
            val (next, undo) = QueueUndo.remove(current, key)
            queueUndo = undo
            next
        }
        MarkPlayedReceipt(key, previousPlayed, historyUndo, queueUndo)
    }

    suspend fun undo(receipt: MarkPlayedReceipt) = stores.transactions.inTransaction {
        // A completion after the mark (e.g. a finished replay) owns the row and the played flag now.
        val supersededByLaterRun = receipt.history != null &&
            stores.history.entry(receipt.key)?.completedRunId != receipt.history.actionId
        receipt.history?.let { undo ->
            stores.history.update(receipt.key) { ListeningHistory.undoMarkPlayed(it, undo) }
        }
        if (!supersededByLaterRun) {
            stores.states.update(receipt.key) { if (it.isPlayed) it.copy(isPlayed = receipt.previousPlayed) else it }
        }
        receipt.queue?.let { undo -> stores.queue.update { undo.restore(it) } }
    }
}
