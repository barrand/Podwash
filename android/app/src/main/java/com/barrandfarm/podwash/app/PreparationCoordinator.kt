package com.barrandfarm.podwash.app

import com.barrandfarm.podwash.analysis.work.AnalysisStatus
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
import com.barrandfarm.podwash.data.download.DownloadRepository
import com.barrandfarm.podwash.data.settings.AppSettings
import com.barrandfarm.podwash.data.settings.SettingsRepository
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.flow.update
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
 *   reused, so only intervals are rebuilt.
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
    private val onPreparationChanged: suspend () -> Unit = {}
) {
    private val lock = Mutex()
    private val watching = java.util.concurrent.ConcurrentHashMap<EpisodeKey, Job>()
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
    fun start() {
        scope.launch {
            // Re-attach to work that was queued or running before process death.
            for ((key, state) in stores.states.observeStates().first()) {
                if (state.preparation == PreparationState.Queued || state.preparation == PreparationState.Preparing) {
                    watch(key)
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
            settings.settings.map { it.toCleaning().activeNormalizedTargetSet() }
                .distinctUntilChanged()
                .drop(1)
                .collect { reanalyzePrepared() }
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
        mutablePlan.value = next
        onPreparationChanged()
    }

    /** Explicit Download / Add & Prepare: may use cellular, not limited to the window. */
    suspend fun requestExplicit(key: EpisodeKey) {
        stores.states.update(key) { it.requestExplicitPreparation() }
        replan()
    }

    /** Listener Retry of a terminal failure. */
    suspend fun retry(key: EpisodeKey) {
        val state = stores.states.state(key)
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
    suspend fun removeDownload(key: EpisodeKey) {
        stopWatching(key)
        // Suppress first: removing the file changes the state, which replans at once.
        stores.states.update(key) {
            it.copy(
                preparation = PreparationState.NotRequested,
                automaticPreparationSuppressed = !it.explicitPreparationRequested,
                explicitPreparationRequested = false
            )
        }
        downloads.remove(key)
        analysis.delete(key)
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
            is AnalysisStatus.Completed -> PreparationState.Ready
            is AnalysisStatus.Failed -> PreparationState.NeedsAttention(PreparationFailureReason.LocalPreparationFailed)
            AnalysisStatus.Cancelled -> PreparationState.NotRequested
        }
        val terminal = status !is AnalysisStatus.Queued && status !is AnalysisStatus.Running
        if (terminal) mutableProgress.update { it - key }
        if (stores.states.state(key).preparation != preparation) {
            stores.states.update(key) { it.copy(preparation = preparation) }
        }
    }
}
