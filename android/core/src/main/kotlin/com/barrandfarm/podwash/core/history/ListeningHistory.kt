package com.barrandfarm.podwash.core.history

import com.barrandfarm.podwash.core.model.Episode
import com.barrandfarm.podwash.core.model.EpisodeKey
import com.barrandfarm.podwash.core.model.HistoryEntry
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * Pure History rules (docs/plans/listening-history.md, iOS `ListeningHistoryStore`).
 * One row per [EpisodeKey]; the latest completion dates it.
 */
object ListeningHistory {
    /**
     * The end of a playback run completes an episode. Returns the row to store, or `null`
     * when [runId] already dated this row (duplicate or relaunched end callback).
     * Finishing a replay re-dates the existing row instead of adding one.
     */
    fun recordCompletion(
        existing: HistoryEntry?,
        episode: Episode,
        showTitle: String,
        runId: String,
        at: Instant
    ): HistoryEntry? {
        if (existing?.completedRunId == runId) return null
        return HistoryEntry(
            key = episode.key,
            episodeTitle = episode.title,
            showTitle = showTitle,
            publishedAt = episode.publishedAt,
            audioUrl = episode.audioUrl ?: existing?.audioUrl,
            completedAt = at,
            completedRunId = runId
        )
    }

    /** Mark as Played dates the row like a completion and returns what Undo needs. */
    fun markPlayed(
        existing: HistoryEntry?,
        episode: Episode,
        showTitle: String,
        actionId: String,
        at: Instant
    ): Pair<HistoryEntry, MarkPlayedUndo> {
        val row =
            requireNotNull(
                recordCompletion(
                    existing?.takeIf {
                        it.completedRunId != actionId
                    },
                    episode,
                    showTitle,
                    actionId,
                    at
                )
            )
        return row to MarkPlayedUndo(episode.key, existing, actionId)
    }

    /**
     * Applies [undo] to the current row: restores the previous row, or deletes a row the
     * mark created. A row since re-dated by another run (a finished replay) is left alone.
     * Returns the row to store, or `null` to delete it.
     */
    fun undoMarkPlayed(current: HistoryEntry?, undo: MarkPlayedUndo): HistoryEntry? {
        if (current == null || current.completedRunId != undo.actionId) return current
        return undo.previous
    }
}

/** Captured state for undoing one Mark as Played. */
data class MarkPlayedUndo(val key: EpisodeKey, val previous: HistoryEntry?, val actionId: String)

/** A History section header. */
sealed interface HistorySection {
    data object Today : HistorySection
    data object Yesterday : HistorySection
    data class Day(val date: LocalDate) : HistorySection

    /** Imported played episodes without a known completion date. */
    data object PreviouslyMarkedPlayed : HistorySection
}

data class HistoryGroup(val section: HistorySection, val entries: List<HistoryEntry>)

/** Groups History by local listening date. Recompute when the day or time zone changes. */
object HistoryGrouping {
    /** Newest completion first, undated last; ties by show, title, feed, episode ID. */
    val ORDER: Comparator<HistoryEntry> =
        compareBy<HistoryEntry, Instant?>(nullsLast(reverseOrder())) { it.completedAt }
            .thenBy(String.CASE_INSENSITIVE_ORDER) { it.showTitle }
            .thenBy(String.CASE_INSENSITIVE_ORDER) { it.episodeTitle }
            .thenBy { it.key.feedUrl }
            .thenBy { it.key.episodeId }

    fun group(entries: List<HistoryEntry>, zone: ZoneId, now: Instant): List<HistoryGroup> {
        val today = now.atZone(zone).toLocalDate()
        val unique = entries.groupBy { it.key }.values.map { rows -> rows.sortedWith(ORDER).first() }
        return unique.sortedWith(ORDER)
            .groupBy { entry ->
                val date = entry.completedAt?.atZone(zone)?.toLocalDate()
                when {
                    date == null -> HistorySection.PreviouslyMarkedPlayed
                    date == today -> HistorySection.Today
                    date == today.minusDays(1) -> HistorySection.Yesterday
                    else -> HistorySection.Day(date)
                }
            }
            .map { (section, rows) -> HistoryGroup(section, rows) }
    }
}
