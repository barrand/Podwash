package com.barrandfarm.podwash.app

import com.barrandfarm.podwash.core.adspans.ContentSegment
import com.barrandfarm.podwash.core.cleaning.CensorInterval
import com.barrandfarm.podwash.core.cleaning.CleaningSummaryModel
import com.barrandfarm.podwash.core.model.EpisodeKey
import com.barrandfarm.podwash.core.model.PreparationState
import com.barrandfarm.podwash.core.repository.EpisodeStateRepository
import com.barrandfarm.podwash.data.settings.AppSettings
import com.barrandfarm.podwash.ui.data.CleaningSummary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * Row cleaning summaries (ADR-025), from each prepared episode's committed intervals through
 * `:core`'s `CleaningSummaryModel`. Counts what analysis stored, whatever the current settings.
 *
 * Cloud ad segments count as stored ad intervals, as on iOS where they are merged into the
 * interval cache: the ones the listener's skip preset removes ([withAds]), the same spans
 * the player skips. A result that arrives later updates the row.
 *
 * Cached in memory: a committed result is read once (`EpisodeAnalysis.readResult`, off the
 * main thread) when the episode becomes Ready, and dropped when it stops being Ready, so a
 * re-analysis (Ready → Queued → Ready) or a removed download refreshes it. Rows read the map.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CleaningSummaries(
    private val states: EpisodeStateRepository,
    private val analysis: AnalysisGateway,
    scope: CoroutineScope,
    settings: Flow<AppSettings> = flowOf(AppSettings()),
    adSegments: (EpisodeKey) -> Flow<List<ContentSegment>> = { flowOf(emptyList()) }
) {
    /** Committed intervals of Ready episodes. */
    private val cache = MutableStateFlow<Map<EpisodeKey, List<CensorInterval>>>(emptyMap())

    /** Summaries of Ready episodes with a committed result. */
    val summaries: StateFlow<Map<EpisodeKey, CleaningSummary>> = cache
        .map { it.keys }
        .distinctUntilChanged()
        .flatMapLatest { keys ->
            if (keys.isEmpty()) {
                flowOf(emptyMap())
            } else {
                combine(keys.map { key -> adSegments(key).map { key to it } }) { it.toMap() }
            }
        }
        .combine(settings) { segments, s -> segments to s }
        .combine(cache) { (segments, s), committed ->
            committed.mapValues { (key, intervals) -> summarize(withAds(intervals, segments[key].orEmpty(), s)) }
        }
        .distinctUntilChanged()
        .stateIn(scope, SharingStarted.Eagerly, emptyMap())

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

    private suspend fun load(key: EpisodeKey): List<CensorInterval>? {
        val committed = try {
            analysis.result(key)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null // unreadable files: no summary rather than a broken row
        } ?: return null
        return committed.intervals
    }

    private fun summarize(intervals: List<CensorInterval>): CleaningSummary {
        val summary = CleaningSummaryModel.summary(intervals)
        return CleaningSummary(summary.profanitySectionCount, summary.adSectionCount, summary.adDurationSeconds)
    }
}
