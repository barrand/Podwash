package com.barrandfarm.podwash.ui.data.fake

import com.barrandfarm.podwash.ui.data.ActivityItem
import com.barrandfarm.podwash.ui.data.ActivitySource
import com.barrandfarm.podwash.ui.data.AdRemovalPreset
import com.barrandfarm.podwash.ui.data.AnalysisChrome
import com.barrandfarm.podwash.ui.data.CatalogShow
import com.barrandfarm.podwash.ui.data.CensorMode
import com.barrandfarm.podwash.ui.data.DiscoverSource
import com.barrandfarm.podwash.ui.data.Episode
import com.barrandfarm.podwash.ui.data.EpisodeActions
import com.barrandfarm.podwash.ui.data.EpisodeKey
import com.barrandfarm.podwash.ui.data.HistoryEntry
import com.barrandfarm.podwash.ui.data.HistorySource
import com.barrandfarm.podwash.ui.data.LibrarySource
import com.barrandfarm.podwash.ui.data.LoadResult
import com.barrandfarm.podwash.ui.data.MuteOverlay
import com.barrandfarm.podwash.ui.data.NowPlaying
import com.barrandfarm.podwash.ui.data.PlayerSource
import com.barrandfarm.podwash.ui.data.PreparationFailure
import com.barrandfarm.podwash.ui.data.QueueSource
import com.barrandfarm.podwash.ui.data.Readiness
import com.barrandfarm.podwash.ui.data.SettingsSource
import com.barrandfarm.podwash.ui.data.SettingsState
import com.barrandfarm.podwash.ui.data.Show
import com.barrandfarm.podwash.ui.data.SleepTimer
import com.barrandfarm.podwash.ui.data.TranscriptContent
import com.barrandfarm.podwash.ui.data.TranscriptSource
import com.barrandfarm.podwash.ui.data.UiSources
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

/**
 * In-memory implementation of every UI source. Used by previews, Compose UI
 * tests and, until `:data`/`:playback` adapters land, the launcher shell.
 * Every action is appended to [calls] so tests can assert dispatch.
 */
class FakePodWash(
    shows: List<Show> = PreviewData.shows,
    episodes: List<Episode> = PreviewData.episodes,
    upNext: List<EpisodeKey> = emptyList(),
    forecast: List<EpisodeKey> = emptyList(),
    nowPlaying: NowPlaying? = null,
    settings: SettingsState = PreviewData.settings,
    history: List<HistoryEntry> = emptyList(),
    active: List<ActivityItem> = emptyList(),
    failures: List<PreparationFailure> = emptyList(),
    var catalog: List<CatalogShow> = PreviewData.catalog,
    var transcripts: Map<EpisodeKey, TranscriptContent> = emptyMap()
) : LibrarySource,
    EpisodeActions,
    DiscoverSource,
    QueueSource,
    PlayerSource,
    TranscriptSource,
    SettingsSource,
    HistorySource,
    ActivitySource {

    val calls = mutableListOf<String>()

    /** When set, the next Discover load fails with this message (then clears). */
    var failNextDiscoverLoad: String? = null
    var refreshSucceeds: Boolean = true

    val showsState = MutableStateFlow(shows)
    val episodesState = MutableStateFlow(episodes)
    val upNextState = MutableStateFlow(upNext)
    val forecastState = MutableStateFlow(forecast)
    val nowPlayingState = MutableStateFlow(nowPlaying)
    val settingsState = MutableStateFlow(settings)
    val historyState = MutableStateFlow(history)
    val activeState = MutableStateFlow(active)
    val failuresState = MutableStateFlow(failures)

    fun asUiSources() = UiSources(this, this, this, this, this, this, this, this, this)

    private fun episode(key: EpisodeKey) = episodesState.value.firstOrNull { it.key == key }

    private fun updateEpisode(key: EpisodeKey, change: (Episode) -> Episode) {
        episodesState.update { list -> list.map { if (it.key == key) change(it) else it } }
    }

    // LibrarySource
    override val subscriptions: Flow<List<Show>> = showsState
    override fun episodes(feedUrl: String): Flow<List<Episode>> = combine(episodesState, upNextState) { eps, queue ->
        eps.filter { it.key.feedUrl == feedUrl }.map { it.copy(inUpNext = it.key in queue) }
    }
    override fun show(feedUrl: String): Flow<Show?> =
        showsState.map { list -> list.firstOrNull { it.feedUrl == feedUrl } }
    override suspend fun refresh(feedUrl: String?): Boolean {
        calls += "refresh:${feedUrl ?: "all"}"
        return refreshSucceeds
    }
    override suspend fun unsubscribe(feedUrl: String) {
        calls += "unsubscribe:$feedUrl"
        showsState.update { list -> list.filterNot { it.feedUrl == feedUrl } }
        upNextState.update { list -> list.filterNot { it.feedUrl == feedUrl } }
    }

    // EpisodeActions
    override fun download(key: EpisodeKey) {
        calls += "download:${key.episodeId}"
        updateEpisode(key) { it.copy(readiness = Readiness.Downloading(null)) }
    }
    override fun prepare(key: EpisodeKey) {
        calls += "prepare:${key.episodeId}"
        updateEpisode(key) { it.copy(readiness = Readiness.Preparing) }
    }
    override fun retry(key: EpisodeKey) {
        calls += "retry:${key.episodeId}"
    }
    override fun retryNow(key: EpisodeKey) {
        calls += "retryNow:${key.episodeId}"
    }
    override fun cancel(key: EpisodeKey) {
        calls += "cancel:${key.episodeId}"
    }
    override fun play(key: EpisodeKey) {
        calls += "play:${key.episodeId}"
        startPlaying(key)
    }
    override fun playOriginal(key: EpisodeKey) {
        calls += "playOriginal:${key.episodeId}"
        startPlaying(key)
    }
    override fun playWithoutAdSkipping(key: EpisodeKey) {
        calls += "playWithoutAdSkipping:${key.episodeId}"
        startPlaying(key)
    }
    override fun setPlayed(key: EpisodeKey, played: Boolean) {
        calls += "setPlayed:${key.episodeId}:$played"
        updateEpisode(key) { it.copy(isPlayed = played) }
    }
    override fun removeDownload(key: EpisodeKey) {
        calls += "removeDownload:${key.episodeId}"
        updateEpisode(key) { it.copy(readiness = Readiness.NotDownloaded, hasLocalAudio = false) }
    }
    override fun addToUpNext(key: EpisodeKey) {
        calls += "addToUpNext:${key.episodeId}"
        upNextState.update { if (key in it) it else it + key }
    }
    override fun removeFromUpNext(key: EpisodeKey) {
        calls += "removeFromUpNext:${key.episodeId}"
        upNextState.update { it - key }
    }

    private fun startPlaying(key: EpisodeKey) {
        val episode = episode(key) ?: return
        nowPlayingState.value = NowPlaying(
            key = key,
            title = episode.title,
            showTitle = episode.showTitle,
            durationSeconds = episode.durationSeconds,
            isPlaying = true,
            analysis = AnalysisChrome.Complete,
            hasTranscript = episode.hasTranscript,
            upNextCount = upNextState.value.size
        )
    }

    // DiscoverSource
    override val subscribedFeedUrls: Flow<Set<String>> = showsState.map { list -> list.map { it.feedUrl }.toSet() }
    override suspend fun topShows(): LoadResult<List<CatalogShow>> {
        calls += "topShows"
        failNextDiscoverLoad?.let {
            failNextDiscoverLoad = null
            return LoadResult.Failure(it)
        }
        return LoadResult.Success(catalog)
    }
    override suspend fun search(term: String): LoadResult<List<CatalogShow>> {
        calls += "search:$term"
        failNextDiscoverLoad?.let {
            failNextDiscoverLoad = null
            return LoadResult.Failure(it)
        }
        return LoadResult.Success(
            catalog.filter {
                it.title.contains(term, ignoreCase = true) ||
                    it.author.contains(term, ignoreCase = true)
            }
        )
    }
    override suspend fun subscribe(show: CatalogShow) {
        calls += "subscribe:${show.feedUrl}"
        showsState.update { list ->
            if (list.any { it.feedUrl == show.feedUrl }) {
                list
            } else {
                list + Show(show.feedUrl, show.title, show.author, show.artworkUrl)
            }
        }
    }

    // QueueSource
    override val upNext: Flow<List<Episode>> = combine(upNextState, episodesState) { keys, eps ->
        keys.mapNotNull { key -> eps.firstOrNull { it.key == key }?.copy(inUpNext = true) }
    }
    override val forecast: Flow<List<Episode>> = combine(forecastState, episodesState, settingsState) { keys, eps, s ->
        if (!s.smartAutoplay) emptyList() else keys.mapNotNull { key -> eps.firstOrNull { it.key == key } }.take(2)
    }
    override fun move(from: Int, to: Int) {
        calls += "move:$from:$to"
        upNextState.update { list ->
            if (from !in list.indices || to !in list.indices) {
                list
            } else {
                list.toMutableList().apply { add(to, removeAt(from)) }
            }
        }
    }
    override fun moveToTop(key: EpisodeKey) {
        calls += "moveToTop:${key.episodeId}"
        upNextState.update { list -> if (key in list) listOf(key) + (list - key) else list }
    }
    override fun remove(key: EpisodeKey) {
        calls += "remove:${key.episodeId}"
        upNextState.update { it - key }
    }
    override fun restore(keys: List<EpisodeKey>, index: Int) {
        calls += "restore:${keys.joinToString(",") { it.episodeId }}@$index"
        upNextState.update { list ->
            val missing = keys.filterNot { it in list }
            val at = index.coerceIn(0, list.size)
            list.take(at) + missing + list.drop(at)
        }
    }
    override fun clear() {
        calls += "clear"
        upNextState.value = emptyList()
    }

    // PlayerSource
    override val nowPlaying: StateFlow<NowPlaying?> = nowPlayingState.asStateFlow()
    override fun togglePlayPause() {
        calls += "togglePlayPause"
        nowPlayingState.update { it?.copy(isPlaying = !it.isPlaying) }
    }
    override fun seekTo(seconds: Double) {
        calls += "seekTo:${seconds.toInt()}"
        nowPlayingState.update { it?.copy(positionSeconds = seconds.coerceIn(0.0, it.durationSeconds)) }
    }
    override fun skipBy(seconds: Double) {
        calls += "skipBy:${seconds.toInt()}"
        nowPlayingState.update {
            it?.copy(positionSeconds = (it.positionSeconds + seconds).coerceIn(0.0, it.durationSeconds))
        }
    }
    override fun setSpeed(speed: Float) {
        calls += "setSpeed:$speed"
        nowPlayingState.update { it?.copy(speed = speed) }
    }
    override fun setSleepTimer(timer: SleepTimer) {
        calls += "setSleepTimer:$timer"
        nowPlayingState.update { it?.copy(sleepTimer = timer) }
    }
    override fun next() {
        calls += "next"
        val nextKey = upNextState.value.firstOrNull() ?: return
        upNextState.update { it.drop(1) }
        startPlaying(nextKey)
    }

    // TranscriptSource
    override fun transcript(key: EpisodeKey): Flow<TranscriptContent> =
        MutableStateFlow(transcripts[key] ?: TranscriptContent.Unavailable)

    // SettingsSource
    override val settings: StateFlow<SettingsState> = settingsState.asStateFlow()
    override fun setCategoryEnabled(id: String, enabled: Boolean) = settingsState.update { s ->
        s.copy(categories = s.categories.map { if (it.id == id) it.copy(enabled = enabled) else it })
    }
    override fun addCustomWord(word: String) = settingsState.update { s ->
        if (s.customWords.any { it.equals(word, ignoreCase = true) }) s else s.copy(customWords = s.customWords + word)
    }
    override fun removeCustomWord(word: String) =
        settingsState.update { s -> s.copy(customWords = s.customWords - word) }
    override fun setCensorMode(mode: CensorMode) = settingsState.update { it.copy(censorMode = mode) }
    override fun setOverlay(overlay: MuteOverlay) = settingsState.update { it.copy(overlay = overlay) }
    override fun setDefaultSpeed(speed: Float) = settingsState.update { it.copy(defaultSpeed = speed) }
    override fun setSmartAutoplay(enabled: Boolean) = settingsState.update { it.copy(smartAutoplay = enabled) }
    override fun setKeepEpisodesReady(enabled: Boolean) = settingsState.update { it.copy(keepEpisodesReady = enabled) }
    override fun setSkipAds(enabled: Boolean) {
        calls += "setSkipAds:$enabled"
        settingsState.update { it.copy(skipAds = enabled) }
    }
    override fun setAdsAction(mode: CensorMode) = settingsState.update { it.copy(adsAction = mode) }
    override fun setAdPreset(preset: AdRemovalPreset) = settingsState.update { it.copy(adPreset = preset) }
    override fun setCloudAdDetection(enabled: Boolean) {
        calls += "setCloudAdDetection:$enabled"
        settingsState.update { it.copy(cloudAdDetection = enabled) }
    }

    // HistorySource
    override val entries: Flow<List<HistoryEntry>> = historyState

    // ActivitySource
    override val active: Flow<List<ActivityItem>> = activeState
    override val failures: Flow<List<PreparationFailure>> = failuresState
    override fun retry(failureId: String) {
        calls += "retryFailure:$failureId"
        failuresState.update { list -> list.filterNot { it.id == failureId } }
    }
    override fun dismiss(failureId: String) {
        calls += "dismissFailure:$failureId"
        failuresState.update { list -> list.filterNot { it.id == failureId } }
    }
    override fun playOriginal(failureId: String) {
        calls += "playOriginalFailure:$failureId"
        val failure = failuresState.value.firstOrNull { it.id == failureId } ?: return
        failure.key?.let(::startPlaying)
    }
}
