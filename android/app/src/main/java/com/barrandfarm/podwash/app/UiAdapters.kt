package com.barrandfarm.podwash.app

import com.barrandfarm.podwash.analysis.work.AnalysisStatus
import com.barrandfarm.podwash.core.adspans.ContentSegment
import com.barrandfarm.podwash.core.cleaning.CensorAction
import com.barrandfarm.podwash.core.cleaning.IntervalSource
import com.barrandfarm.podwash.core.history.HistoryGrouping
import com.barrandfarm.podwash.core.history.MarkPlayedAction
import com.barrandfarm.podwash.core.history.MarkPlayedReceipt
import com.barrandfarm.podwash.core.model.DownloadState
import com.barrandfarm.podwash.core.model.Episode
import com.barrandfarm.podwash.core.model.EpisodeKey
import com.barrandfarm.podwash.core.model.EpisodeState
import com.barrandfarm.podwash.core.model.PreparationFailureReason
import com.barrandfarm.podwash.core.model.PreparationState
import com.barrandfarm.podwash.core.model.QueueEntry
import com.barrandfarm.podwash.core.queue.ManualQueue
import com.barrandfarm.podwash.core.queue.PreparationRecoveryPolicy
import com.barrandfarm.podwash.core.queue.QueueAdvancer
import com.barrandfarm.podwash.core.repository.ListeningStores
import com.barrandfarm.podwash.data.activity.ActivityDismissals
import com.barrandfarm.podwash.data.settings.AppSettings
import com.barrandfarm.podwash.data.settings.SettingsRepository
import com.barrandfarm.podwash.playback.PlaybackState
import com.barrandfarm.podwash.playback.schedule.CensorSpan
import com.barrandfarm.podwash.playback.timer.SleepTimerRequest
import com.barrandfarm.podwash.playback.timer.SleepTimerState
import com.barrandfarm.podwash.ui.data.ActivityItem
import com.barrandfarm.podwash.ui.data.ActivityKind
import com.barrandfarm.podwash.ui.data.ActivitySource
import com.barrandfarm.podwash.ui.data.AdRemovalPreset
import com.barrandfarm.podwash.ui.data.AnalysisChrome
import com.barrandfarm.podwash.ui.data.CatalogShow
import com.barrandfarm.podwash.ui.data.CensorMode
import com.barrandfarm.podwash.ui.data.DeviceTransferSource
import com.barrandfarm.podwash.ui.data.DiscoverSource
import com.barrandfarm.podwash.ui.data.Episode as UiEpisode
import com.barrandfarm.podwash.ui.data.EpisodeActions
import com.barrandfarm.podwash.ui.data.EpisodeKey as UiKey
import com.barrandfarm.podwash.ui.data.FailureReason
import com.barrandfarm.podwash.ui.data.HistoryEntry as UiHistoryEntry
import com.barrandfarm.podwash.ui.data.HistorySource
import com.barrandfarm.podwash.ui.data.LibrarySource
import com.barrandfarm.podwash.ui.data.LoadResult
import com.barrandfarm.podwash.ui.data.MuteOverlay
import com.barrandfarm.podwash.ui.data.NowPlaying
import com.barrandfarm.podwash.ui.data.PlayerSource
import com.barrandfarm.podwash.ui.data.PreparationFailure
import com.barrandfarm.podwash.ui.data.QueueSource
import com.barrandfarm.podwash.ui.data.SettingsSource
import com.barrandfarm.podwash.ui.data.SettingsState
import com.barrandfarm.podwash.ui.data.Show
import com.barrandfarm.podwash.ui.data.SleepTimer
import com.barrandfarm.podwash.ui.data.TimeSpan
import com.barrandfarm.podwash.ui.data.TranscriptContent
import com.barrandfarm.podwash.ui.data.TranscriptSource
import com.barrandfarm.podwash.ui.data.TranscriptWord
import com.barrandfarm.podwash.ui.data.WordKind
import com.barrandfarm.podwash.ui.shell.ShellViewModel
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/*
 * Production implementations of the `ui.data` source interfaces, over the `:core` rules and
 * stores, `:data` repositories (through the ports in Ports.kt), the player and analysis.
 * UI calls are fire-and-forget; each launches on the app scope.
 */

class StoresLibrarySource(
    private val stores: ListeningStores,
    private val catalog: StateFlow<CatalogSnapshot>,
    private val feeds: FeedOps,
    private val preparation: PreparationCoordinator,
    private val cloud: CloudAds = NoCloudAds
) : LibrarySource {
    private val failedFeeds = MutableStateFlow<Set<String>>(emptySet())

    override val subscriptions: Flow<List<Show>> = combine(catalog, feeds.authors, failedFeeds) {
            snap,
            authors,
            failed
        ->
        val counts = snap.episodes.keys.groupingBy { it.feedUrl }.eachCount()
        snap.podcasts.values.sortedBy { it.title.lowercase() }.map {
            Show(
                it.feedUrl,
                it.title,
                authors[it.feedUrl].orEmpty(),
                it.artworkUrl,
                counts[it.feedUrl] ?: 0,
                it.feedUrl in failed
            )
        }
    }.distinctUntilChanged()

    override fun episodes(feedUrl: String): Flow<List<UiEpisode>> = catalog.map { snap ->
        Episode.newestFirst(snap.episodes.values.filter { it.key.feedUrl == feedUrl }).mapNotNull { snap.row(it.key) }
    }.distinctUntilChanged()

    override fun show(feedUrl: String): Flow<Show?> = subscriptions.map { list ->
        list.firstOrNull {
            it.feedUrl ==
                feedUrl
        }
    }

    override suspend fun refresh(feedUrl: String?): Boolean = try {
        if (feedUrl == null) {
            val failed = feeds.refreshAll()
            failedFeeds.value = failed
            failed.isEmpty()
        } else {
            val ok = feeds.refresh(feedUrl)
            failedFeeds.update { if (ok) it - feedUrl else it + feedUrl }
            ok
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }

    /**
     * Removes the show, its downloads (`:data`), its listener state and its analysis files.
     * History is kept (data-layer decision).
     */
    override suspend fun unsubscribe(feedUrl: String) {
        // Feed removed: its cached ad spans and queued ad checks go too.
        val keys = stores.podcasts.observeAllEpisodes().first().map { it.key }.filter { it.feedUrl == feedUrl } +
            stores.states.observeStates().first().keys.filter { it.feedUrl == feedUrl }
        preparation.forgetAnalysis(keys.toSet())
        feeds.unsubscribe(feedUrl)
        keys.forEach { orNull { cloud.invalidate(it) } }
        failedFeeds.update { it - feedUrl }
    }
}

class StoresEpisodeActions(
    private val stores: ListeningStores,
    private val preparation: PreparationCoordinator,
    private val playback: PlaybackCoordinator,
    private val markPlayed: MarkPlayedAction,
    private val scope: CoroutineScope,
    /** First-use cloud disclosure before an explicit download; null never asks. */
    private val consentGate: CloudConsentGate? = null,
    /** How long after Mark as Played the audio is kept for Undo; outlasts the shell's snackbar. */
    private val undoWindowMs: Long = MARK_PLAYED_COMMIT_DELAY_MS
) : EpisodeActions {
    /** Mark-as-Played receipts for the shell's 5-second Undo. */
    private val receipts = ConcurrentHashMap<EpisodeKey, MarkPlayedReceipt>()

    /** Audio deletions waiting for the Undo window to close. */
    private val pendingCommits = ConcurrentHashMap<EpisodeKey, Job>()

    override fun download(key: UiKey) = launch { explicit(key.toCore()) }

    override fun prepare(key: UiKey) = launch { explicit(key.toCore()) }

    private suspend fun explicit(key: EpisodeKey) {
        val gate = consentGate
        if (gate == null) preparation.requestExplicit(key) else gate.run { preparation.requestExplicit(key) }
    }

    override fun retry(key: UiKey) = launch { preparation.retry(key.toCore()) }

    override fun retryNow(key: UiKey) = launch { preparation.retry(key.toCore()) }

    override fun cancel(key: UiKey) = launch { preparation.cancel(key.toCore()) }

    override fun play(key: UiKey) = launch { playback.play(key.toCore()) }

    override fun playOriginal(key: UiKey) = launch { playback.play(key.toCore(), mode = PlaybackMode.ORIGINAL) }

    override fun playWithoutAdSkipping(key: UiKey) =
        launch { playback.play(key.toCore(), mode = PlaybackMode.WITHOUT_AD_SKIPPING) }

    override fun setPlayed(key: UiKey, played: Boolean) = launch {
        val core = key.toCore()
        if (played) {
            receipts[core] = markPlayed.markPlayed(core)
            scheduleCommit(core)
        } else {
            pendingCommits.remove(core)?.cancel()
            val receipt = receipts.remove(core)
            if (receipt != null) {
                markPlayed.undo(receipt)
            } else {
                stores.states.update(core) { it.copy(isPlayed = false) }
            }
        }
    }

    override fun removeDownload(key: UiKey) = launch { preparation.removeDownload(key.toCore()) }

    /**
     * iOS `commitQueueMutation`: once Undo can no longer happen, delete the audio and its
     * analysis if the episode is still played, is not the current (or replaying) episode,
     * and has no explicit preparation request. A process death inside the window keeps it.
     */
    private fun scheduleCommit(key: EpisodeKey) {
        pendingCommits.remove(key)?.cancel()
        pendingCommits[key] = scope.launch {
            delay(undoWindowMs)
            receipts.remove(key)
            pendingCommits.remove(key)
            val state = stores.states.state(key)
            val current = stores.session.session()?.key
            if (state.isPlayed && current != key && !state.explicitPreparationRequested) {
                preparation.discardPlayed(key)
            }
        }
    }

    override fun addToUpNext(key: UiKey) = launch { stores.queue.update { ManualQueue.add(it, key.toCore()) } }

    override fun removeFromUpNext(key: UiKey) = launch { stores.queue.update { ManualQueue.remove(it, key.toCore()) } }

    private fun launch(block: suspend () -> Unit) {
        scope.launch { block() }
    }

    companion object {
        /** The shell's Undo snackbar time plus a second of slack. */
        const val MARK_PLAYED_COMMIT_DELAY_MS = ShellViewModel.UNDO_TIMEOUT_MILLIS + 1_000L
    }
}

class CatalogDiscoverSource(
    private val catalog: StateFlow<CatalogSnapshot>,
    private val directory: Catalog,
    private val feeds: FeedOps
) : DiscoverSource {
    override val subscribedFeedUrls: Flow<Set<String>> = catalog.map { it.podcasts.keys }.distinctUntilChanged()

    override suspend fun topShows(): LoadResult<List<CatalogShow>> = load { directory.top() }

    override suspend fun search(term: String): LoadResult<List<CatalogShow>> = load { directory.search(term) }

    override suspend fun subscribe(show: CatalogShow) {
        feeds.subscribe(show)
    }

    private suspend fun load(block: suspend () -> List<CatalogShow>): LoadResult<List<CatalogShow>> = try {
        LoadResult.Success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        LoadResult.Failure("PodWash couldn’t reach the podcast directory. Check your connection and try again.")
    }
}

class StoresQueueSource(
    private val stores: ListeningStores,
    private val catalog: StateFlow<CatalogSnapshot>,
    private val advancer: QueueAdvancer,
    private val scope: CoroutineScope
) : QueueSource {
    override val upNext: Flow<List<UiEpisode>> = combine(stores.queue.observeQueue(), catalog) { queue, snap ->
        queue.mapNotNull { snap.row(it.key) }
    }.distinctUntilChanged()

    @OptIn(ExperimentalCoroutinesApi::class)
    override val forecast: Flow<List<UiEpisode>> = combine(
        catalog,
        stores.session.observeSession(),
        stores.settings.observeSettings()
    ) { snap, session, _ -> snap to session?.key }
        .mapLatest { (snap, current) ->
            advancer.playbackPlan(current).autoplay.mapNotNull { snap.row(it.key) }
        }
        .distinctUntilChanged()

    override fun move(from: Int, to: Int) = edit { list ->
        val entry = list.getOrNull(from) ?: return@edit list
        ManualQueue.move(list, entry.key, to)
    }

    override fun moveToTop(key: UiKey) = edit { ManualQueue.move(it, key.toCore(), 0) }

    override fun remove(key: UiKey) = edit { ManualQueue.remove(it, key.toCore()) }

    override fun restore(keys: List<UiKey>, index: Int) = edit { list ->
        val present = list.map { it.key }.toSet()
        val missing = keys.map { it.toCore() }.distinct().filter { it !in present }.map { QueueEntry(it) }
        val at = index.coerceIn(0, list.size)
        list.take(at) + missing + list.drop(at)
    }

    override fun clear() = edit { ManualQueue.clear() }

    private fun edit(transform: (List<QueueEntry>) -> List<QueueEntry>) {
        scope.launch { stores.queue.update(transform) }
    }
}

class CoordinatedPlayerSource(
    private val stores: ListeningStores,
    private val catalog: StateFlow<CatalogSnapshot>,
    private val player: PlaybackPort,
    private val playback: PlaybackCoordinator,
    private val spans: AnalysisCensorSpans,
    private val analysis: AnalysisGateway,
    private val scope: CoroutineScope
) : PlayerSource {

    private data class Base(val key: EpisodeKey, val positionSeconds: Double)

    @OptIn(ExperimentalCoroutinesApi::class)
    override val nowPlaying: StateFlow<NowPlaying?> = combine(player.state, playback.restored) { state, restored ->
        val loaded = state.episode?.id?.let(EpisodeIds::decode)
        when {
            loaded != null -> Base(loaded, state.positionMs / 1000.0)
            restored != null -> Base(restored.key, restored.positionSeconds)
            else -> null
        }
    }.map { it?.key }.distinctUntilChanged().flatMapLatest { key ->
        if (key == null) {
            flowOf(null)
        } else {
            combine(
                player.state,
                playback.restored,
                catalog,
                spans.intervals(key).onStart { emit(emptyList()) },
                analysis.observe(key).onStart { emit(AnalysisStatus.None) }
            ) { state, restored, snap, intervals, status ->
                val loaded = state.episode?.takeIf { EpisodeIds.decode(it.id) == key }
                val row = snap.row(key)
                val preparation = snap.state(key).preparation
                NowPlaying(
                    key = key.toUi(),
                    title = row?.title ?: loaded?.title.orEmpty(),
                    showTitle = row?.showTitle?.takeIf { it.isNotEmpty() } ?: loaded?.podcastTitle.orEmpty(),
                    artworkUrl =
                    loaded?.artworkUri ?: snap.episodes[key]?.artworkUrl ?: snap.podcasts[key.feedUrl]?.artworkUrl,
                    positionSeconds = if (loaded !=
                        null
                    ) {
                        state.positionMs / 1000.0
                    } else {
                        restored?.positionSeconds ?: 0.0
                    },
                    durationSeconds = if (loaded != null &&
                        state.durationMs > 0
                    ) {
                        state.durationMs / 1000.0
                    } else {
                        row?.durationSeconds ?: 0.0
                    },
                    isPlaying = loaded != null && state.playWhenReady && !state.ended,
                    speed = state.speed,
                    sleepTimer = state.sleepTimer.toUi(),
                    analysis = when {
                        status is AnalysisStatus.Running -> AnalysisChrome.InFlight((status.percent ?: 0) / 100.0)
                        status is AnalysisStatus.Queued -> AnalysisChrome.InFlight(0.0)
                        preparation == PreparationState.Ready ||
                            status is AnalysisStatus.Completed -> AnalysisChrome.Complete
                        else -> AnalysisChrome.Off
                    },
                    muteSpans = intervals.filter {
                        it.source == IntervalSource.PROFANITY &&
                            it.action == CensorAction.MUTE
                    }
                        .map { TimeSpan(it.start, it.end) },
                    adSpans = intervals.filter {
                        it.source == IntervalSource.UNRELATED_CONTENT &&
                            it.action == CensorAction.SKIP
                    }
                        .map { TimeSpan(it.start, it.end) },
                    hasTranscript = preparation == PreparationState.Ready || status is AnalysisStatus.Completed,
                    upNextCount = snap.queued.count { it != key },
                    skippedAdSeconds = loaded?.let { skippedAdSeconds(state) }
                )
            }
        }
    }.stateIn(scope, SharingStarted.Eagerly, null)

    override fun togglePlayPause() = playback.togglePlayPause()

    override fun seekTo(seconds: Double) = playback.seekTo(seconds)

    override fun skipBy(seconds: Double) {
        when (seconds) {
            -JUMP_SECONDS -> player.jumpBack()
            JUMP_SECONDS -> player.jumpForward()
            else -> {
                val current = nowPlaying.value ?: return
                playback.seekTo(
                    (current.positionSeconds + seconds).coerceIn(
                        0.0,
                        current.durationSeconds.takeIf { it > 0 } ?: Double.MAX_VALUE
                    )
                )
            }
        }
    }

    override fun setSpeed(speed: Float) = player.setSpeed(speed)

    override fun setSleepTimer(timer: SleepTimer) = player.setSleepTimer(
        when (timer) {
            SleepTimer.Off -> SleepTimerRequest.Off
            SleepTimer.EndOfEpisode -> SleepTimerRequest.EndOfEpisode
            is SleepTimer.Minutes -> SleepTimerRequest.After(timer.minutes * 60_000L)
        }
    )

    override fun next() {
        scope.launch { playback.next() }
    }

    /** The player's own skip override (`:playback` `SkipEnforcer`, the `SkipOverrides` rules). */
    override fun replaySkippedAd() = player.replayLastSkip()

    private companion object {
        const val JUMP_SECONDS = 15.0

        /** How long after an ad skip the replay offer stays (iOS banner until the segment passes). */
        const val REPLAY_OFFER_SECONDS = 15.0

        /** Seconds of ad in the last automatic skip, while the playhead is still near where it landed. */
        fun skippedAdSeconds(state: PlaybackState): Double? {
            val jump = state.lastSkip ?: return null
            val ads = jump.spans.filter { it.source == CensorSpan.SOURCE_UNRELATED_CONTENT }
            if (ads.isEmpty()) return null
            val landed = jump.toUs / 1_000_000.0
            val position = state.positionMs / 1000.0
            if (position < landed - 1.0 || position > landed + REPLAY_OFFER_SECONDS) return null
            return ads.sumOf { it.durationUs } / 1_000_000.0
        }
    }
}

fun SleepTimerState.toUi(): SleepTimer = when (this) {
    SleepTimerState.Off -> SleepTimer.Off
    SleepTimerState.EndOfEpisode -> SleepTimer.EndOfEpisode
    is SleepTimerState.Counting -> SleepTimer.Minutes((durationMs / 60_000).toInt(), (remainingMs / 1000).toInt())
}

/**
 * The committed transcript with muted words and skipped ads marked. Ads come from cloud ad
 * detection under the listener's skip preset, like the player's yellow bands; a muted word
 * inside an ad stays marked muted (iOS: red over yellow).
 */
class AnalysisTranscriptSource(
    private val analysis: AnalysisGateway,
    private val settings: Flow<AppSettings>,
    private val adSegments: (EpisodeKey) -> Flow<List<ContentSegment>> = { flowOf(emptyList()) }
) : TranscriptSource {
    @OptIn(ExperimentalCoroutinesApi::class)
    override fun transcript(key: UiKey): Flow<TranscriptContent> {
        val core = key.toCore()
        return combine(analysis.observe(core), settings, adSegments(core)) { _, s, ads ->
            s to ads
        }
            .mapLatest { (s, ads) ->
                val committed = analysis.result(core) ?: return@mapLatest TranscriptContent.Unavailable
                val intervals = playbackIntervals(withAds(committed.intervals, ads, s), s, PlaybackMode.CLEANED)
                TranscriptContent.Ready(
                    committed.words.map { word ->
                        val hits = intervals.filter { it.overlaps(word.start, word.end) }
                        val kind = when {
                            hits.any { it.source == IntervalSource.PROFANITY } -> WordKind.Muted
                            hits.any {
                                it.source == IntervalSource.UNRELATED_CONTENT && it.action == CensorAction.SKIP
                            } ->
                                WordKind.SkippedAd
                            else -> WordKind.Spoken
                        }
                        TranscriptWord(word.word, word.start, word.end, kind)
                    }
                )
            }
            .onStart { emit(TranscriptContent.Loading) }
            .distinctUntilChanged()
    }
}

/**
 * Settings over `:data`'s repository. Cloud ad detection consent is read and written only
 * through [CloudAds] (`CloudAdDetection`'s consent store); the `:data` cloud flags are unused.
 */
class RepositorySettingsSource(
    private val settingsRepository: SettingsRepository,
    private val buildId: String,
    private val scope: CoroutineScope,
    private val cloud: CloudAds = NoCloudAds,
    private val consentGate: CloudConsentGate? = null,
    override val deviceTransfer: DeviceTransferSource? = null
) : SettingsSource {
    override val settings: StateFlow<SettingsState> =
        combine(settingsRepository.settings, cloud.consent) { s, consent -> s.toUi(buildId, consent.canUpload) }
            .stateIn(scope, SharingStarted.Eagerly, AppSettings().toUi(buildId))

    override val cloudConsentPrompt: StateFlow<Boolean> = consentGate?.prompt ?: MutableStateFlow(false)

    override fun setCategoryEnabled(id: String, enabled: Boolean) = update {
        it.copy(enabledWordCategories = if (enabled) it.enabledWordCategories + id else it.enabledWordCategories - id)
    }

    override fun addCustomWord(word: String) {
        scope.launch { settingsRepository.addCustomWord(word) }
    }

    override fun removeCustomWord(word: String) {
        scope.launch { settingsRepository.removeCustomWord(word) }
    }

    override fun setCensorMode(mode: CensorMode) = update { it.copy(cleaningAction = mode.toData()) }

    override fun setOverlay(overlay: MuteOverlay) = update { it.copy(muteOverlay = overlay.toData()) }

    override fun setDefaultSpeed(speed: Float) = update { it.copy(defaultPlaybackSpeed = speed) }

    override fun setSkipAds(enabled: Boolean) = update { it.copy(unrelatedContentEnabled = enabled) }

    override fun setAdsAction(mode: CensorMode) = update { it.copy(unrelatedContentAction = mode.toData()) }

    override fun setAdPreset(preset: AdRemovalPreset) = update { it.copy(skipPreset = preset.toData()) }

    /** Accept turns Skip Ads on too (iOS `enableCloudAdDetection`); withdraw cancels in-flight checks. */
    override fun setCloudAdDetection(enabled: Boolean) {
        scope.launch {
            if (enabled) {
                cloud.accept()
                settingsRepository.update { it.copy(unrelatedContentEnabled = true) }
            } else {
                cloud.withdraw()
            }
            consentGate?.answered()
        }
    }

    override fun declineCloudAdDetection() {
        scope.launch {
            cloud.decline()
            consentGate?.answered()
        }
    }

    override fun setSmartAutoplay(enabled: Boolean) = update { it.copy(smartAutoplayEnabled = enabled) }

    override fun setKeepEpisodesReady(enabled: Boolean) = update { it.copy(autoDownloadEnabled = enabled) }

    private fun update(transform: (AppSettings) -> AppSettings) {
        scope.launch { settingsRepository.update(transform) }
    }
}

class StoresHistorySource(
    private val stores: ListeningStores,
    private val catalog: StateFlow<CatalogSnapshot>,
    private val zone: () -> ZoneId = ZoneId::systemDefault
) : HistorySource {
    override val entries: Flow<List<UiHistoryEntry>> = combine(stores.history.observeEntries(), catalog) { rows, snap ->
        rows.groupBy { it.key }.values.map { it.sortedWith(HistoryGrouping.ORDER).first() }
            .sortedWith(HistoryGrouping.ORDER)
            .map { entry ->
                val row = snap.row(entry.key) ?: EpisodeRows.row(
                    Episode(entry.key, entry.episodeTitle, entry.publishedAt, entry.audioUrl),
                    snap.podcasts[entry.key.feedUrl],
                    snap.state(entry.key),
                    entry.key in snap.queued,
                    false,
                    zone()
                ).copy(showTitle = entry.showTitle)
                UiHistoryEntry(row, entry.completedAt?.atZone(zone())?.toLocalDate())
            }
    }.distinctUntilChanged()
}

class StoresActivitySource(
    private val catalog: StateFlow<CatalogSnapshot>,
    private val preparation: PreparationCoordinator,
    private val actions: EpisodeActions,
    private val dismissals: ActivityDismissals,
    private val scope: CoroutineScope
) : ActivitySource {
    init {
        // A dismissal hides one failure. Once the episode recovers or fails differently,
        // forget it so a later failure shows. Wait for the first loaded catalog.
        scope.launch {
            combine(catalog.filter { it !== CatalogSnapshot.EMPTY }, dismissals.dismissed) { snap, hidden ->
                hidden.filter { (id, code) -> failureCode(snap, id) != code }.keys
            }.collect { stale -> dismissals.clear(stale) }
        }
    }

    override val active: Flow<List<ActivityItem>> = combine(catalog, preparation.analysisProgress) { snap, progress ->
        snap.states.values.sortedBy { it.key.toString() }.mapNotNull { state ->
            val title = snap.episodes[state.key]?.title ?: return@mapNotNull null
            val id = EpisodeIds.encode(state.key)
            val download = state.download
            when {
                download is DownloadState.Downloading ->
                    ActivityItem("download:$id", ActivityKind.Download, title, "Downloading", download.progress)
                state.preparation == PreparationState.Preparing -> ActivityItem(
                    "analysis:$id",
                    ActivityKind.Analysis,
                    title,
                    "Cleaning",
                    progress[state.key]?.let { it / 100.0 }
                )
                state.preparation == PreparationState.Queued && download == DownloadState.Downloaded ->
                    ActivityItem("analysis:$id", ActivityKind.Analysis, title, "Waiting to prepare")
                state.preparation == PreparationState.CheckingAds ->
                    ActivityItem("ads:$id", ActivityKind.AdCheck, title, "Checking for ads")
                else -> null
            }
        }
    }.distinctUntilChanged()

    override val failures: Flow<List<PreparationFailure>> = combine(catalog, dismissals.dismissed) { snap, hidden ->
        snap.states.values.sortedBy { it.key.toString() }.mapNotNull { state ->
            val id = EpisodeIds.encode(state.key)
            val reason = failureReason(state) ?: return@mapNotNull null
            val downloaded = state.download == DownloadState.Downloaded
            val recovery = PreparationRecoveryPolicy.recovery(reason, downloaded)
            if (hidden[id] == recovery.diagnosticCode) return@mapNotNull null
            PreparationFailure(
                id = id,
                key = state.key.toUi(),
                reason = when (reason) {
                    PreparationFailureReason.NoDownloadableAudio -> FailureReason.NoAudio
                    PreparationFailureReason.DownloadFailed -> FailureReason.Download
                    PreparationFailureReason.LocalPreparationFailed -> FailureReason.Local
                    is PreparationFailureReason.Cloud -> FailureReason.Cloud
                },
                title = snap.episodes[state.key]?.title ?: state.key.episodeId,
                code = recovery.diagnosticCode,
                canPlayOriginal = recovery.allowsOriginalPlayback
            )
        }
    }.distinctUntilChanged()

    override fun retry(failureId: String) {
        scope.launch { dismissals.clear(listOf(failureId)) }
        EpisodeIds.decode(failureId)?.let { actions.retry(it.toUi()) }
    }

    override fun dismiss(failureId: String) {
        val code = failureCode(catalog.value, failureId) ?: return
        scope.launch { dismissals.dismiss(failureId, code) }
    }

    override fun playOriginal(failureId: String) {
        EpisodeIds.decode(failureId)?.let { actions.playOriginal(it.toUi()) }
    }

    private fun failureReason(state: EpisodeState): PreparationFailureReason? =
        (state.preparation as? PreparationState.NeedsAttention)?.reason
            ?: PreparationFailureReason.DownloadFailed.takeIf { state.download is DownloadState.Failed }

    /** The diagnostic code of the episode's current failure, or null when it is not failing. */
    private fun failureCode(snap: CatalogSnapshot, failureId: String): String? {
        val key = EpisodeIds.decode(failureId) ?: return null
        val state = snap.states[key] ?: return null
        val reason = failureReason(state) ?: return null
        return PreparationRecoveryPolicy.recovery(reason, state.download == DownloadState.Downloaded).diagnosticCode
    }
}
