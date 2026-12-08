package com.barrandfarm.podwash.app

import com.barrandfarm.podwash.core.cleaning.CleaningSummaryModel
import com.barrandfarm.podwash.core.model.EpisodeKey
import com.barrandfarm.podwash.core.model.PreparationState
import com.barrandfarm.podwash.core.repository.EpisodeStateRepository
import com.barrandfarm.podwash.ui.data.CleaningSummary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Row cleaning summaries (ADR-025), from each prepared episode's committed intervals through
 * `:core`'s `CleaningSummaryModel`. Counts what analysis stored, whatever the current settings.
 *
 * Cached in memory: a committed result is read once (`EpisodeAnalysis.readResult`, off the
 * main thread) when the episode becomes Ready, and dropped when it stops being Ready, so a
 * re-analysis (Ready → Queued → Ready) or a removed download refreshes it. Rows read the map.
 */
class CleaningSummaries(
    private val states: EpisodeStateRepository,
    private val analysis: AnalysisGateway,
    scope: CoroutineScope
) {
    private val cache = MutableStateFlow<Map<EpisodeKey, CleaningSummary>>(emptyMap())

    /** Summaries of Ready episodes with a committed result. */
    val summaries: StateFlow<Map<EpisodeKey, CleaningSummary>> = cache.asStateFlow()

    /** Ready episodes with no committed result: not re-read until they leave Ready. */
    private val misses = HashSet<EpisodeKey>()

    init {
        scope.launch {
            states.observeStates()
                .map { all -> all.values.filter { it.preparation == PreparationState.Ready }.map { it.key }.toSet() }
                .distinctUntilChanged()
                .collect { ready -> sync(ready) }
        }
    }

    private suspend fun sync(ready: Set<EpisodeKey>) {
        misses.retainAll(ready)
        val kept = cache.value.filterKeys { it in ready }
        if (kept.size != cache.value.size) cache.value = kept
        for (key in ready) {
            if (key in cache.value || key in misses) continue
            val summary = load(key)
            if (summary == null) misses += key else cache.value = cache.value + (key to summary)
        }
    }

    private suspend fun load(key: EpisodeKey): CleaningSummary? {
        val committed = try {
            analysis.result(key)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null // unreadable files: no summary rather than a broken row
        } ?: return null
        val summary = CleaningSummaryModel.summary(committed.intervals)
        return CleaningSummary(summary.profanitySectionCount, summary.adSectionCount, summary.adDurationSeconds)
    }
}
