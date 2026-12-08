package com.barrandfarm.podwash.app

import com.barrandfarm.podwash.core.model.DownloadState
import com.barrandfarm.podwash.core.model.Episode
import com.barrandfarm.podwash.core.model.EpisodeKey
import com.barrandfarm.podwash.core.model.EpisodeReadiness
import com.barrandfarm.podwash.core.model.EpisodeReadinessResolver
import com.barrandfarm.podwash.core.model.EpisodeState
import com.barrandfarm.podwash.core.model.Podcast
import com.barrandfarm.podwash.core.model.PreparationFailureReason
import com.barrandfarm.podwash.core.model.PreparationState
import com.barrandfarm.podwash.core.repository.ListeningStores
import com.barrandfarm.podwash.ui.data.CleaningSummary
import com.barrandfarm.podwash.ui.data.Episode as UiEpisode
import com.barrandfarm.podwash.ui.data.Readiness
import java.time.ZoneId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf

/** Everything one row needs, joined from the `:core` stores. */
data class CatalogSnapshot(
    val podcasts: Map<String, Podcast>,
    val episodes: Map<EpisodeKey, Episode>,
    val states: Map<EpisodeKey, EpisodeState>,
    val queued: Set<EpisodeKey>,
    /** Episodes the automatic readiness window owns (waiting, not "not downloaded"). */
    val windowOwned: Set<EpisodeKey>,
    /** Cached cleaning summaries of prepared episodes ([CleaningSummaries]). */
    val summaries: Map<EpisodeKey, CleaningSummary> = emptyMap()
) {
    fun state(key: EpisodeKey) = states[key] ?: EpisodeState.initial(key)

    fun row(key: EpisodeKey): UiEpisode? = episodes[key]?.let {
        EpisodeRows.row(
            it,
            podcasts[key.feedUrl],
            state(key),
            key in queued,
            key in windowOwned,
            cleaningSummary = summaries[key]
        )
    }

    companion object {
        val EMPTY = CatalogSnapshot(emptyMap(), emptyMap(), emptyMap(), emptySet(), emptySet())
    }
}

/** Projects `:core` episodes and listener state onto the UI's row model. */
object EpisodeRows {
    fun snapshots(
        stores: ListeningStores,
        windowOwned: Flow<Set<EpisodeKey>> = flowOf(emptySet()),
        summaries: Flow<Map<EpisodeKey, CleaningSummary>> = flowOf(emptyMap())
    ): Flow<CatalogSnapshot> = combine(
        stores.podcasts.observePodcasts(),
        stores.podcasts.observeAllEpisodes(),
        stores.states.observeStates(),
        stores.queue.observeQueue(),
        windowOwned
    ) { podcasts, episodes, states, queue, owned ->
        CatalogSnapshot(
            podcasts = podcasts.associateBy { it.feedUrl },
            episodes = episodes.associateBy { it.key },
            states = states,
            queued = queue.map { it.key }.toSet(),
            windowOwned = owned
        )
    }.combine(summaries) { snap, cached -> snap.copy(summaries = cached) }.distinctUntilChanged()

    fun row(
        episode: Episode,
        podcast: Podcast?,
        state: EpisodeState,
        inUpNext: Boolean,
        windowOwned: Boolean,
        zone: ZoneId = ZoneId.systemDefault(),
        cleaningSummary: CleaningSummary? = null
    ): UiEpisode {
        val owner = windowOwned || state.explicitPreparationRequested
        val readiness = EpisodeReadinessResolver.resolve(state, hasActiveWorkOwner = owner)
        val downloaded = state.download == DownloadState.Downloaded
        val prep = state.preparation
        return UiEpisode(
            key = episode.key.toUi(),
            title = episode.title,
            showTitle = podcast?.title.orEmpty(),
            publishedOn = episode.publishedAt.atZone(zone).toLocalDate(),
            durationSeconds = state.durationSeconds ?: episode.durationSeconds ?: 0.0,
            isPlayed = state.isPlayed,
            readiness = readiness.toUi(),
            cleaningSummary = cleaningSummary?.takeIf { prep == PreparationState.Ready },
            hasTranscript = prep == PreparationState.Ready,
            inUpNext = inUpNext,
            hasLocalAudio = downloaded,
            canPlayOriginal = downloaded && prep != PreparationState.Ready,
            canPlayWithoutAdSkipping = prep is PreparationState.AdCheckDelayed ||
                (prep is PreparationState.NeedsAttention && prep.reason is PreparationFailureReason.Cloud),
            isCancellable = state.explicitPreparationRequested &&
                (
                    state.download is DownloadState.Downloading ||
                        prep == PreparationState.Queued || prep == PreparationState.Preparing
                    )
        )
    }

    fun EpisodeReadiness.toUi(): Readiness = when (this) {
        EpisodeReadiness.NotDownloaded -> Readiness.NotDownloaded
        EpisodeReadiness.WaitingToDownload -> Readiness.WaitingToDownload
        is EpisodeReadiness.Downloading -> Readiness.Downloading(progress)
        EpisodeReadiness.DownloadedNotPrepared -> Readiness.DownloadedNotPrepared
        EpisodeReadiness.WaitingToPrepare -> Readiness.WaitingToPrepare
        EpisodeReadiness.Preparing -> Readiness.Preparing
        EpisodeReadiness.CheckingAds -> Readiness.CheckingAds
        EpisodeReadiness.ReadyOffline -> Readiness.ReadyOffline
        is EpisodeReadiness.AdCheckDelayed -> Readiness.AdCheckDelayed(retryAt)
        is EpisodeReadiness.NeedsAttention -> when (reason) {
            PreparationFailureReason.DownloadFailed,
            PreparationFailureReason.NoDownloadableAudio
            -> Readiness.DownloadFailed
            else -> Readiness.PreparationFailed
        }
    }
}

/** A read-only view of the catalog shared by every adapter. */
interface CatalogView {
    val snapshot: StateFlow<CatalogSnapshot>
}
