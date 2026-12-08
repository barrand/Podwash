package com.barrandfarm.podwash.app

import com.barrandfarm.podwash.core.adspans.ContentSegment
import com.barrandfarm.podwash.core.cleaning.CensorInterval
import com.barrandfarm.podwash.core.model.DownloadState
import com.barrandfarm.podwash.core.model.Episode
import com.barrandfarm.podwash.core.model.EpisodeKey
import com.barrandfarm.podwash.core.repository.ListeningStores
import com.barrandfarm.podwash.data.download.DownloadRepository
import com.barrandfarm.podwash.data.settings.AppSettings
import com.barrandfarm.podwash.playback.PlaybackPositionStore
import com.barrandfarm.podwash.playback.library.CensorSpanSource
import com.barrandfarm.podwash.playback.library.PlaybackEpisode
import com.barrandfarm.podwash.playback.library.PlaybackLibrary
import com.barrandfarm.podwash.playback.library.PlaybackPodcast
import com.barrandfarm.podwash.playback.library.ResumableEpisode
import com.barrandfarm.podwash.playback.schedule.CensorSpan
import com.barrandfarm.podwash.playback.schedule.CensorSpans
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.launch

/** The catalogue the playback service, its notification and Android Auto browse. */
class StoresPlaybackLibrary(private val stores: ListeningStores, private val downloads: DownloadRepository) :
    PlaybackLibrary {

    override suspend fun podcasts(): List<PlaybackPodcast> =
        stores.podcasts.observePodcasts().first().sortedBy { it.title.lowercase() }
            .map { PlaybackPodcast(it.feedUrl, it.title, it.artworkUrl) }

    override suspend fun episodes(podcastId: String): List<PlaybackEpisode> =
        Episode.newestFirst(stores.podcasts.observeEpisodes(podcastId).first()).mapNotNull { playable(it) }

    override suspend fun queue(): List<PlaybackEpisode> =
        stores.queue.entries().mapNotNull { entry -> stores.podcasts.episode(entry.key)?.let { playable(it) } }

    override suspend fun recent(limit: Int): List<PlaybackEpisode> {
        val current = stores.session.session()?.key
        val unfinished = stores.states.observeStates().first().values
            .filter { !it.isPlayed && it.positionSeconds > 0 }
            .map { it.key }
        return (listOfNotNull(current) + unfinished).distinct()
            .mapNotNull { stores.podcasts.episode(it)?.let { e -> playable(e) } }
            .take(limit)
    }

    override suspend fun episode(id: String): PlaybackEpisode? {
        val key = EpisodeIds.decode(id) ?: return null
        return stores.podcasts.episode(key)?.let { playable(it) }
    }

    override suspend fun lastPlayed(): ResumableEpisode? {
        val key = stores.session.session()?.key ?: return null
        val episode = stores.podcasts.episode(key)?.let { playable(it) } ?: return null
        return ResumableEpisode(episode, (stores.states.state(key).positionSeconds * 1000).toLong())
    }

    /** The verified local file when downloaded, otherwise the enclosure (streamed). */
    private suspend fun playable(episode: Episode): PlaybackEpisode? {
        val key = episode.key
        val local = if (stores.states.state(key).download ==
            DownloadState.Downloaded
        ) {
            downloads.localFile(key)
        } else {
            null
        }
        val uri = local?.toURI()?.toString() ?: episode.audioUrl ?: return null
        val podcast = stores.podcasts.podcast(key.feedUrl)
        return PlaybackEpisode(
            id = EpisodeIds.encode(key),
            title = episode.title,
            podcastId = key.feedUrl,
            podcastTitle = podcast?.title,
            mediaUri = uri,
            artworkUri = episode.artworkUrl ?: podcast?.artworkUrl,
            durationMs = (stores.states.state(key).durationSeconds ?: episode.durationSeconds)?.let {
                (it * 1000).toLong()
            }
        )
    }
}

/** Saved positions live in `EpisodeState`, so the queue rules and the player share one value. */
class StatesPositionStore(private val stores: ListeningStores, private val scope: CoroutineScope) :
    PlaybackPositionStore {
    override suspend fun savedPositionMs(episodeId: String): Long? {
        val key = EpisodeIds.decode(episodeId) ?: return null
        val state = stores.states.state(key)
        return state.positionSeconds.takeIf { it > 0 }?.let { (it * 1000).toLong() }
    }

    override fun savePosition(episodeId: String, positionMs: Long, durationMs: Long, completed: Boolean) {
        val key = EpisodeIds.decode(episodeId) ?: return
        val duration = durationMs.takeIf { it > 0 }?.let { it / 1000.0 }
        scope.launch {
            stores.states.update(key) { it.recordProgress(positionMs / 1000.0, duration) }
        }
    }
}

/**
 * Censor spans for playback: the episode's committed intervals (`AnalysisArtifactStore` through
 * [AnalysisGateway]) plus cloud ad spans under the listener's skip preset
 * (`AdSkipSpans.combine`), with the current cleaning settings applied. Re-emits when analysis
 * finishes, ads arrive, settings change, or the listener picks Play Original / Without Ad Skipping.
 */
class AnalysisCensorSpans(
    private val analysis: AnalysisGateway,
    private val settings: Flow<AppSettings>,
    private val overrides: PlaybackOverrides,
    private val adSegments: (EpisodeKey) -> Flow<List<ContentSegment>> = { flowOf(emptyList()) }
) : CensorSpanSource {
    @OptIn(ExperimentalCoroutinesApi::class)
    override fun spans(episodeId: String): Flow<List<CensorSpan>> {
        val key = EpisodeIds.decode(episodeId) ?: return flowOf(emptyList())
        return intervals(key).map(CensorSpans::fromCensorIntervals).distinctUntilChanged()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun intervals(key: EpisodeKey): Flow<List<CensorInterval>> = combine(
        analysis.observe(key),
        settings,
        overrides.all.map { it[key] ?: PlaybackMode.CLEANED }.distinctUntilChanged(),
        adSegments(key)
    ) { _, s: AppSettings, mode: PlaybackMode, ads: List<ContentSegment> -> Triple(s, mode, ads) }
        .mapLatest { (s, mode, ads) ->
            val committed = analysis.result(key)?.intervals.orEmpty()
            playbackIntervals(withAds(committed, ads, s), s, mode)
        }
        .distinctUntilChanged()
}
