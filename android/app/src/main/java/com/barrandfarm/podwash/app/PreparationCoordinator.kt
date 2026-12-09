package com.barrandfarm.podwash.app

import com.barrandfarm.podwash.analysis.work.AnalysisStatus
import com.barrandfarm.podwash.cloud.CloudAdStatus
import com.barrandfarm.podwash.core.adspans.EpisodeMetadata
import com.barrandfarm.podwash.core.model.DownloadState
import com.barrandfarm.podwash.core.model.EpisodeKey
import com.barrandfarm.podwash.core.model.EpisodeState
import com.barrandfarm.podwash.core.model.PreparationFailureReason
import com.barrandfarm.podwash.core.model.PreparationState
import com.barrandfarm.podwash.core.queue.ManualQueue
import com.barrandfarm.podwash.core.queue.PreparationAction
import com.barrandfarm.podwash.core.queue.PreparationOrigin
import com.barrandfarm.podwash.core.queue.PreparationPlan
import com.barrandfarm.podwash.core.queue.PreparationPlanner
import com.barrandfarm.podwash.core.queue.PreparationRecoveryPolicy
import com.barrandfarm.podwash.core.queue.QueueAdvancer
import com.barrandfarm.podwash.core.repository.ListeningStores
import com.barrandfarm.podwash.data.db.DownloadStatus
import com.barrandfarm.podwash.data.download.DownloadRepository
import com.barrandfarm.podwash.data.settings.AppSettings
import com.barrandfarm.podwash.data.settings.SettingsRepository
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.withIndex
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Download → analysis → ready, and "keep the next two ready".
 *
 * - Re-plans with `PreparationPlanner` whenever Up Next, the forecast inputs, listener state,
 *   settings or the session change. Automatic window entries are downloaded with
 *   `automatic = true` (Wi-Fi only when the setting asks); explicit requests may use cellular.
 * - A downloaded episode that the plan wants analyzed is handed to [AnalysisGateway] with the
 *   active word list (`CleaningSettings.activeNormalizedTargetSet`). The gateway's status is
 *   mirrored into `EpisodeState.preparation`, so readiness, queue handoffs and the UI follow.
 * - A changed word list re-runs analysis of prepared downloads; the committed transcript is
 *   reused, so only intervals are rebuilt. Edits are debounced ([WORD_LIST_DEBOUNCE_MS] after
 *   the last one), so typing several words commits one analysis generation, and a list that
 *   ends where it started re-runs nothing.
 *
 * - After local analysis commits, the timed transcript goes to cloud ad detection ([CloudAds])
 *   when Skip Ads is on and the listener consented. The check's status is mirrored as
 *   `CheckingAds` → `Ready`, `AdCheckDelayed` or `NeedsAttention(Cloud)`. Without consent or
 *   Firebase the episode is Ready as soon as local cleaning is, exactly as without the cloud.
 *
 * - An automatic download still in flight when its episode leaves the window (and is not
 *   the current episode or an explicit request) is cancelled and its partial file removed.
 *   Downloads the listener started are never cancelled here.
 *
 * Failed automatic downloads are not retried here: only a listener Retry restarts them.
 */
class PreparationCoordinator(
    private val stores: ListeningStores,
    private val advancer: QueueAdvancer,
    private val downloads: DownloadRepository,
    private val settings: SettingsRepository,
    private val analysis: AnalysisGateway,
    private val network: NetworkMonitor,
    private val scope: CoroutineScope,
    /** Called after preparation state changed, to re-check a held queue handoff. */
    private val onPreparationChanged: suspend () -> Unit = {},
    private val cloud: CloudAds = NoCloudAds
) {
    private val lock = Mutex()
    private val watching = java.util.concurrent.ConcurrentHashMap<EpisodeKey, Job>()
    private val adWatching = java.util.concurrent.ConcurrentHashMap<EpisodeKey, Job>()
    private val mutablePlan = MutableStateFlow(PreparationPlan(emptyList()))
    private val mutableProgress = MutableStateFlow<Map<EpisodeKey, Int?>>(emptyMap())

    /** The latest plan, in priority order. */
    val plan: StateFlow<PreparationPlan> = mutablePlan.asStateFlow()

    /** Keys the automatic window owns (for "waiting" readiness copy). */
    val windowOwned: StateFlow<Set<EpisodeKey>> = mutablePlan.map { p ->
        p.requests.filter {
            it.origin == PreparationOrigin.MANUAL_WINDOW || it.origin == PreparationOrigin.AUTOMATIC
        }.map { it.key }.toSet()
    }.stateIn(scope, SharingStarted.Eagerly, emptySet())

    /** Analysis percent (null until the first report) for episodes being analyzed. */
    val analysisProgress: StateFlow<Map<EpisodeKey, Int?>> = mutableProgress.asStateFlow()

    /** Starts the observers. Call once, after session restore. */
    @OptIn(FlowPreview::class)
    fun start() {
        scope.launch {
            // Re-attach to work that was queued or running before process death.
            for ((key, state) in stores.states.observeStates().first()) {
                if (state.preparation == PreparationState.Queued || state.preparation == PreparationState.Preparing) {
                    watch(key)
                } else if (state.preparation.isAdCheck) {
                    // The request is idempotent: it keeps the queued job or returns the cached result.
                    lock.withLock { runAdCheck(key) }
                }
            }
            combine(
                stores.queue.observeQueue(),
                stores.states.observeStates(),
                stores.podcasts.observePodcasts(),
                stores.podcasts.observeAllEpisodes(),
                stores.session.observeSession()
            ) { _, _, _, _, _ -> Unit }
                .combine(settings.settings) { _, s -> s }
                .collectLatest { replan(it) }
        }
        scope.launch {
            // The first value is the list analysis already used; later edits wait for a pause.
            var applied: Set<String>? = null
            settings.settings.map { it.toCleaning().activeNormalizedTargetSet() }
                .distinctUntilChanged()
                .withIndex()
                .debounce { if (it.index == 0) 0L else WORD_LIST_DEBOUNCE_MS }
                .collect { (index, words) ->
                    val previous = applied
                    applied = words
                    if (index > 0 && words != previous) reanalyzePrepared()
                }
        }
        scope.launch {
            combine(cloud.consent.map { it.canUpload }, settings.settings.map { it.unrelatedContentEnabled }) { a, b ->
                a && b
            }
                .distinctUntilChanged()
                .drop(1)
                .collect { enabled -> if (enabled) checkAdsForPlanned() }
        }
    }

    /** One planning pass; also called by the feed refresh worker's new-episode hook. */
    suspend fun replan(current: AppSettings? = null) = lock.withLock {
        val s = current ?: settings.current()
        val session = stores.session.session()
        val manual = ManualQueue.keys(stores.queue.entries())
        val currentKey = session?.key
        val predictions = advancer.forecast(currentKey, manual.toSet())
        val states = stores.states.observeStates().first()
        val next = PreparationPlanner.plan(
            currentKey = currentKey,
            manualQueue = manual,
            predictions = predictions,
            automaticPreparationEnabled = s.autoDownloadEnabled,
            states = states,
            network = network.current(),
            replayKey = session?.takeIf { it.isReplay }?.key
        )
        for (key in next.clearSuppression) {
            stores.states.update(key) { it.copy(automaticPreparationSuppressed = false) }
        }
        for (request in next.requests) {
            val state = states[request.key] ?: EpisodeState.initial(request.key)
            when (request.action) {
                PreparationAction.DOWNLOAD, PreparationAction.WAIT_FOR_WIFI ->
                    // A failed transfer waits for the listener's Retry; WorkManager's network
                    // constraint does the waiting for Wi-Fi.
                    if (state.download == DownloadState.NotDownloaded) startDownload(request.key, request.origin, s)
                PreparationAction.ANALYZE -> if (!watching.containsKey(request.key)) startAnalysis(request.key, s)
                PreparationAction.NONE, PreparationAction.IN_PROGRESS, PreparationAction.NEEDS_ATTENTION -> Unit
            }
        }
        cancelAutomaticOutside(next, states, currentKey)
        mutablePlan.value = next
        onPreparationChanged()
    }

    /** Automatic transfers the plan no longer wants: stop them and drop the partial file. */
    private suspend fun cancelAutomaticOutside(
        plan: PreparationPlan,
        states: Map<EpisodeKey, EpisodeState>,
        currentKey: EpisodeKey?
    ) {
        val wanted = plan.keys.toSet()
        val candidates = states.values.filter {
            it.download is DownloadState.Downloading &&
                !it.explicitPreparationRequested &&
                it.key !in wanted &&
                it.key != currentKey
        }.map { it.key }.toSet()
        if (candidates.isEmpty()) return
        val inFlight = setOf(DownloadStatus.Queued.name, DownloadStatus.Downloading.name)
        for (record in downloads.observeAll().first()) {
            val key = EpisodeKey(record.feedUrl, record.episodeId)
            if (record.automatic && record.status in inFlight && key in candidates) downloads.cancel(key)
        }
    }

    /** Explicit Download / Add & Prepare: may use cellular, not limited to the window. */
    suspend fun requestExplicit(key: EpisodeKey) {
        stores.states.update(key) { it.requestExplicitPreparation() }
        // The window may already be fetching it: the listener now owns that transfer.
        if (stores.states.state(key).download is DownloadState.Downloading) {
            try {
                downloads.enqueue(key, automatic = false)
            } catch (e: CancellationException) {
                throw e
            } catch (_: IllegalArgumentException) {
                // Unknown episode: the plan reports it.
            }
        }
        replan()
    }

    /** Listener Retry of a terminal failure. */
    suspend fun retry(key: EpisodeKey) {
        val state = stores.states.state(key)
        val prep = state.preparation
        if (prep is PreparationState.NeedsAttention && prep.reason is PreparationFailureReason.Cloud &&
            state.download == DownloadState.Downloaded
        ) {
            // Local cleaning is done; only the ad check runs again.
            lock.withLock { runAdCheck(key) }
            return
        }
        val retried = PreparationRecoveryPolicy.retry(state)
        if (retried != null) {
            stores.states.update(key) { PreparationRecoveryPolicy.retry(it) ?: it }
        }
        if (state.download is DownloadState.Failed) {
            if (downloads.retry(key) == null) downloads.enqueue(key, automatic = !state.explicitPreparationRequested)
        }
        replan()
    }

    /** Stops explicit work for [key]; a completed download is kept. */
    suspend fun cancel(key: EpisodeKey) {
        val state = stores.states.state(key)
        if (state.download is DownloadState.Downloading) downloads.cancel(key)
        if (state.preparation == PreparationState.Queued || state.preparation == PreparationState.Preparing) {
            analysis.cancel(key)
            stopWatching(key)
        }
        if (state.preparation.isAdCheck) {
            // Local cleaning is complete; stop the ad check and play without ad skipping.
            stopWatching(key)
            orNull { cloud.invalidate(key) }
            stores.states.update(key) {
                if (it.preparation.isAdCheck) it.copy(preparation = PreparationState.Ready) else it
            }
        }
        stores.states.update(key) {
            it.copy(
                explicitPreparationRequested = false,
                preparation = if (it.preparation == PreparationState.Queued ||
                    it.preparation == PreparationState.Preparing
                ) {
                    PreparationState.NotRequested
                } else {
                    it.preparation
                }
            )
        }
    }

    /**
     * Remove Download: deletes the audio and its analysis files. An automatically prepared
     * episode is suppressed so the window does not fetch it again (core `automaticPreparationSuppressed`).
     */
    suspend fun removeDownload(key: EpisodeKey) = discard(key, suppressAutomatic = true)

    /**
     * After Mark as Played's Undo window (iOS `commitQueueMutation`): deletes the audio and
     * its analysis files. A played episode is not an automatic pick, so nothing is suppressed.
     */
    suspend fun discardPlayed(key: EpisodeKey) = discard(key, suppressAutomatic = false)

    /**
     * Unsubscribe: cancels analysis work and deletes the analysis files of [keys]. Call it
     * before the feed's state rows are deleted, so no late status recreates them. The
     * downloads go with the feed (`:data`'s `FeedRemovalListener`).
     */
    suspend fun forgetAnalysis(keys: Collection<EpisodeKey>) {
        for (key in keys) {
            stopWatching(key)
            analysis.delete(key)
        }
    }

    private suspend fun discard(key: EpisodeKey, suppressAutomatic: Boolean) {
        stopWatching(key)
        // Suppress first: removing the file changes the state, which replans at once.
        stores.states.update(key) {
            it.copy(
                preparation = PreparationState.NotRequested,
                automaticPreparationSuppressed = if (suppressAutomatic) {
                    !it.explicitPreparationRequested
                } else {
                    it.automaticPreparationSuppressed
                },
                explicitPreparationRequested = false
            )
        }
        downloads.remove(key)
        analysis.delete(key)
        orNull { cloud.invalidate(key) }
    }

    private suspend fun startDownload(key: EpisodeKey, origin: PreparationOrigin, s: AppSettings) {
        val automatic = origin == PreparationOrigin.MANUAL_WINDOW || origin == PreparationOrigin.AUTOMATIC
        try {
            downloads.enqueue(key, automatic = automatic, requireUnmeteredForAutomatic = s.autoDownloadRequiresWifi)
        } catch (e: CancellationException) {
            throw e
        } catch (_: IllegalArgumentException) {
            // Unknown episode or no enclosure.
            stores.states.update(key) {
                it.copy(preparation = PreparationState.NeedsAttention(PreparationFailureReason.NoDownloadableAudio))
            }
        }
    }

    private suspend fun startAnalysis(key: EpisodeKey, s: AppSettings) {
        val podcast = stores.podcasts.podcast(key.feedUrl)
        if (podcast != null && !podcast.cleaningEnabled) return
        val audio: File = downloads.localFile(key) ?: return
        val title = stores.podcasts.episode(key)?.title
        stores.states.update(key) { it.copy(preparation = PreparationState.Queued) }
        analysis.enqueue(key, audio, s.toCleaning().activeNormalizedTargetSet(), title)
        watch(key)
    }

    private suspend fun reanalyzePrepared() {
        val s = settings.current()
        val states = stores.states.observeStates().first()
        for ((key, state) in states) {
            if (state.download == DownloadState.Downloaded && state.preparation == PreparationState.Ready) {
                lock.withLock { startAnalysis(key, s) }
            }
        }
    }

    private fun watch(key: EpisodeKey) {
        if (watching[key]?.isActive == true) return
        watching[key] = scope.launch {
            analysis.observe(key)
                .transformWhile { status ->
                    emit(status)
                    status is AnalysisStatus.None || status is AnalysisStatus.Queued || status is AnalysisStatus.Running
                }
                .collect { status -> mirror(key, status) }
            watching.remove(key)
        }
    }

    private fun stopWatching(key: EpisodeKey) {
        watching.remove(key)?.cancel()
        adWatching.remove(key)?.cancel()
        mutableProgress.update { it - key }
    }

    private suspend fun mirror(key: EpisodeKey, status: AnalysisStatus) {
        val preparation = when (status) {
            AnalysisStatus.None -> return
            AnalysisStatus.Queued -> PreparationState.Queued
            is AnalysisStatus.Running -> {
                mutableProgress.update { it + (key to status.percent) }
                PreparationState.Preparing
            }
            is AnalysisStatus.Completed -> checkAds(key)
            is AnalysisStatus.Failed -> PreparationState.NeedsAttention(PreparationFailureReason.LocalPreparationFailed)
            AnalysisStatus.Cancelled -> PreparationState.NotRequested
        }
        val terminal = status !is AnalysisStatus.Queued && status !is AnalysisStatus.Running
        if (terminal) mutableProgress.update { it - key }
        if (stores.states.state(key).preparation != preparation) {
            stores.states.update(key) { it.copy(preparation = preparation) }
        }
        if (preparation.isAdCheck) watchAds(key)
    }

    /** Runs (or re-attaches to) the ad check of an episode whose local cleaning is done. */
    private suspend fun runAdCheck(key: EpisodeKey) {
        val preparation = checkAds(key)
        stores.states.update(key) { it.copy(preparation = preparation) }
        if (preparation.isAdCheck) watchAds(key)
    }

    /** Local analysis committed: submit the transcript when allowed; the state to show meanwhile. */
    private suspend fun checkAds(key: EpisodeKey): PreparationState {
        val words = adCheckTranscript(key) ?: return PreparationState.Ready
        // The cloud's own files failing must never cost the listener local cleaning.
        return orNull { cloud.request(key, words, metadata(key)) }?.toPreparation() ?: PreparationState.Ready
    }

    /** The committed transcript when Skip Ads is on and cloud upload is allowed, else null. */
    private suspend fun adCheckTranscript(key: EpisodeKey): List<com.barrandfarm.podwash.core.TimedWord>? {
        if (!cloud.available || !settings.current().unrelatedContentEnabled) return null
        if (!cloud.currentConsent().canUpload) return null
        return analysis.result(key)?.words
    }

    private suspend fun metadata(key: EpisodeKey): EpisodeMetadata {
        val podcast = stores.podcasts.podcast(key.feedUrl)
        val episode = stores.podcasts.episode(key)
        return EpisodeMetadata(
            showTitle = podcast?.title.orEmpty(),
            showDescription = podcast?.description.orEmpty(),
            episodeTitle = episode?.title.orEmpty(),
            episodeDescription = episode?.showNotes.orEmpty()
        )
    }

    /** Mirrors the ad check until it settles; a newer analysis or removal wins over it. */
    private fun watchAds(key: EpisodeKey) {
        if (adWatching[key]?.isActive == true) return
        adWatching[key] = scope.launch {
            cloud.status(key)
                .transformWhile { status ->
                    emit(status)
                    status.isInFlight
                }
                .collect { status ->
                    val next = status.toPreparation()
                    stores.states.update(key) {
                        if (it.preparation.isAdCheck && it.preparation != next) it.copy(preparation = next) else it
                    }
                }
            adWatching.remove(key)
        }
    }

    /**
     * Consent was granted or Skip Ads turned on: check the planned episodes that are already
     * prepared. Their readiness is not held back; ad bands appear when results arrive. A check
     * that fails for good still reaches the row as `NeedsAttention(Cloud)`, whose Retry runs
     * the check again ([retry]).
     */
    private suspend fun checkAdsForPlanned() {
        val keys = (plan.value.requests.map { it.key } + listOfNotNull(stores.session.session()?.key)).distinct()
        for (key in keys) {
            val state = stores.states.state(key)
            if (state.download != DownloadState.Downloaded || state.preparation != PreparationState.Ready) continue
            val words = adCheckTranscript(key) ?: continue
            val status = orNull { cloud.request(key, words, metadata(key)) } ?: continue
            if (status is CloudAdStatus.Failed) markAdCheckFailed(key, status) else watchForFailure(key)
        }
    }

    /** Follows a background ad check of a Ready episode; only a terminal failure changes it. */
    private fun watchForFailure(key: EpisodeKey) {
        if (adWatching[key]?.isActive == true) return
        adWatching[key] = scope.launch {
            cloud.status(key)
                .transformWhile { status ->
                    emit(status)
                    status.isInFlight
                }
                .collect { status -> if (status is CloudAdStatus.Failed) markAdCheckFailed(key, status) }
            adWatching.remove(key)
        }
    }

    private suspend fun markAdCheckFailed(key: EpisodeKey, failed: CloudAdStatus.Failed) {
        stores.states.update(key) {
            if (it.preparation == PreparationState.Ready) it.copy(preparation = failed.toPreparation()) else it
        }
    }
}

private val PreparationState.isAdCheck: Boolean
    get() = this == PreparationState.CheckingAds || this is PreparationState.AdCheckDelayed

/** Runs a cloud call; an I/O or state failure in `:cloud` gives null instead of failing the caller. */
internal suspend fun <T> orNull(block: suspend () -> T): T? = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    null
}

/** Quiet time after the last word-list edit before prepared episodes re-run (on-device run, December 8). */
const val WORD_LIST_DEBOUNCE_MS = 2_000L
