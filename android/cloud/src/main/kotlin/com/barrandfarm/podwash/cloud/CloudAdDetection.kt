package com.barrandfarm.podwash.cloud

import android.content.Context
import androidx.work.WorkManager
import com.barrandfarm.podwash.core.TimedWord
import com.barrandfarm.podwash.core.adspans.AdSkipSpans
import com.barrandfarm.podwash.core.adspans.AdSpanApi
import com.barrandfarm.podwash.core.adspans.AdSpanCache
import com.barrandfarm.podwash.core.adspans.AdSpanCacheKey
import com.barrandfarm.podwash.core.adspans.AdSpanPayload
import com.barrandfarm.podwash.core.adspans.CloudConsentEvent
import com.barrandfarm.podwash.core.adspans.CloudConsentState
import com.barrandfarm.podwash.core.adspans.CloudConsentTransition
import com.barrandfarm.podwash.core.adspans.CloudCredentialProvider
import com.barrandfarm.podwash.core.adspans.EpisodeMetadata
import com.barrandfarm.podwash.core.adspans.OkHttpAdSpanApi
import com.barrandfarm.podwash.core.cleaning.CensorAction
import com.barrandfarm.podwash.core.cleaning.CensorInterval
import com.barrandfarm.podwash.core.cleaning.SkipPreset
import com.barrandfarm.podwash.core.model.CloudFailureCategory
import com.barrandfarm.podwash.core.model.EpisodeKey
import java.io.File
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

/**
 * Build-time switches the app passes in from its `BuildConfig`.
 *
 * @property firebaseConfigured `BuildConfig.FIREBASE_CONFIGURED`; false means every request
 *   reports [CloudAdStatus.Unavailable] and nothing is sent.
 * @property useDebugAppCheck `BuildConfig.APP_CHECK_DEBUG_PROVIDER`.
 */
data class CloudConfig(
    val firebaseConfigured: Boolean,
    val useDebugAppCheck: Boolean,
    val endpoint: HttpUrl = PRODUCTION_ENDPOINT.toHttpUrl()
) {
    companion object {
        /** The deployed Cloud Run gateway (iOS `CloudAdDetectionConfiguration.productionEndpoint`). */
        const val PRODUCTION_ENDPOINT = "https://podwash-jev-155728924073.us-central1.run.app"
    }
}

/**
 * The single entry point for optional cloud ad detection.
 *
 * ### What leaves the phone
 * Only timed transcript sentences and bounded RSS metadata ([AdSpanPayload]); never audio.
 * Nothing is sent unless the listener explicitly accepted ([accept]).
 *
 * ### Consent
 * [consent] persists across relaunches. [decline] and [withdraw] stop all uploads; withdrawal
 * also cancels queued and running jobs and deletes pending transcripts immediately. None of
 * this touches local profanity cleaning, and cached spans stay usable on the device.
 *
 * ### Detection
 * [request] is idempotent: the same transcript for the same episode returns the cached
 * result or keeps the queued job; a changed transcript replaces it. Work runs in WorkManager
 * ([AdDetectionWorker]) with a network constraint, bounded backoff, the backend's rate-limit
 * handling and kill switch, and the stable [CloudFailureCategory] values.
 *
 * ### Playback
 * [status] is a Flow of [CloudAdStatus] per episode; [skipIntervals] maps a complete result
 * through the listener's [SkipPreset] into `CensorInterval(source = unrelatedContent)` for
 * `AdSkipSpans.combine` with profanity intervals. Replay override lives in `SkipOverrides`.
 *
 * ### Wiring (owned by `:app`)
 * ```
 * // Application.onCreate
 * cloud = CloudAdDetection.create(this, CloudConfig(BuildConfig.FIREBASE_CONFIGURED, BuildConfig.APP_CHECK_DEBUG_PROVIDER))
 * ```
 * Create it once per process: the worker finds it through [installedEngine].
 */
class CloudAdDetection(
    private val consentStore: CloudConsentStore,
    private val cache: AdSpanCache,
    private val pending: PendingRequestStore,
    private val scheduler: AdDetectionScheduler,
    private val killSwitch: KillSwitch,
    private val firebaseConfigured: Boolean,
    private val board: AdDetectionStatusBoard = AdDetectionStatusBoard(),
    engineFactory: (AdDetectionStatusBoard) -> AdDetectionEngine
) {
    /** The engine WorkManager runs; shares this facade's status board. */
    val engine: AdDetectionEngine = engineFactory(board)

    val consent: Flow<CloudConsentState> = consentStore.state

    suspend fun currentConsent(): CloudConsentState = consentStore.current()

    /** Explicit opt-in from the disclosure. */
    suspend fun accept(): CloudConsentTransition = dispatch(CloudConsentEvent.Accept)

    /** "Not now": nothing is sent; local cleaning continues. */
    suspend fun decline(): CloudConsentTransition = dispatch(CloudConsentEvent.Decline)

    /** Turns cloud detection off, cancelling in-flight work at once. */
    suspend fun withdraw(): CloudConsentTransition = dispatch(CloudConsentEvent.Withdraw)

    private suspend fun dispatch(event: CloudConsentEvent): CloudConsentTransition {
        val transition = consentStore.dispatch(event)
        if (transition.cancelInFlight) {
            scheduler.cancelAll()
            pending.clear()
            board.withdrawInFlight()
        }
        return transition
    }

    /**
     * Requests ad spans for [episode]'s on-device [transcript]. Returns the status right
     * after the call; follow [status] for progress.
     */
    suspend fun request(
        episode: EpisodeKey,
        transcript: List<TimedWord>,
        metadata: EpisodeMetadata = EpisodeMetadata()
    ): CloudAdStatus {
        val key = episode.toString()
        val status = prepare(episode, key, transcript, metadata)
        board.set(key, status)
        return status
    }

    private suspend fun prepare(
        episode: EpisodeKey,
        key: String,
        transcript: List<TimedWord>,
        metadata: EpisodeMetadata
    ): CloudAdStatus {
        if (!firebaseConfigured) return CloudAdStatus.Unavailable(CloudFailureCategory.CONFIGURATION)
        val consentState = consentStore.current()
        if (!consentState.canUpload) return CloudAdStatus.ConsentRequired
        val sentences = AdSpanPayload.sentences(transcript)
        if (sentences.isEmpty()) return CloudAdStatus.Complete(emptyList(), jobId = "", fromCache = false)
        val fingerprint = AdSpanPayload.fingerprint(sentences)
        cache.get(AdSpanCacheKey(key, fingerprint))?.let {
            return CloudAdStatus.Complete(it.segments, it.jobId, fromCache = true)
        }
        if (killSwitch.isActive) return CloudAdStatus.CloudDisabled

        val job = AdDetectionJob(key, fingerprint, consentState.revision)
        val queued = pending.job(key)
        val current = board.get(key)
        if (queued == job && current != null && current.isInFlight) return current
        val body = checkNotNull(
            AdSpanPayload.request(AdSpanPayload.requestId(key, fingerprint), episode.episodeId, transcript, metadata)
        )
        pending.put(job, body)
        scheduler.enqueue(job, replace = queued != job)
        return CloudAdStatus.Queued
    }

    /**
     * Status for [episode]. Starts from the board, else the cache (a completed result from
     * an earlier process), else [CloudAdStatus.Idle].
     */
    fun status(episode: EpisodeKey): Flow<CloudAdStatus> {
        val key = episode.toString()
        return board.all
            .onStart {
                if (board.get(key) ==
                    null
                ) {
                    cache.latest(key)?.let { board.set(key, CloudAdStatus.Complete(it.segments, it.jobId, true)) }
                }
            }
            .map { it[key] ?: CloudAdStatus.Idle }
            .distinctUntilChanged()
    }

    /** Ad skip intervals for [episode] under [preset]; empty until a result is complete. */
    fun skipIntervals(
        episode: EpisodeKey,
        preset: SkipPreset,
        action: CensorAction = CensorAction.SKIP
    ): Flow<List<CensorInterval>> = status(episode)
        .map {
            (it as? CloudAdStatus.Complete)?.let { done -> AdSkipSpans.intervals(done.segments, preset, action) }
                ?: emptyList()
        }
        .distinctUntilChanged()

    /** Drops the cached result and any queued job (new audio, transcript deleted, feed removed). */
    suspend fun invalidate(episode: EpisodeKey) {
        val key = episode.toString()
        scheduler.cancel(key)
        pending.delete(key)
        cache.invalidate(key)
        board.remove(key)
    }

    /** Drops every cached ad span, e.g. a diagnostics reset. */
    suspend fun clearCache() {
        cache.clear()
        board.all.value.keys.forEach { key -> if (board.get(key) is CloudAdStatus.Complete) board.remove(key) }
    }

    companion object {
        @Volatile private var installed: CloudAdDetection? = null

        /** The engine of the facade created in this process, for [AdDetectionWorker]. */
        val installedEngine: AdDetectionEngine? get() = installed?.engine

        /** Production wiring: DataStore consent, file cache, Firebase credentials, WorkManager. */
        fun create(context: Context, config: CloudConfig): CloudAdDetection {
            val app = context.applicationContext
            val credentials = CloudFirebase.credentialProvider(app, config.firebaseConfigured, config.useDebugAppCheck)
            val root = File(app.filesDir, "cloud")
            return create(
                consentStore = CloudConsentStore.create(app),
                api = OkHttpAdSpanApi(config.endpoint, credentials),
                credentials = credentials,
                directory = root,
                scheduler = WorkManagerAdDetectionScheduler(WorkManager.getInstance(app))
            ).also { installed = it }
        }

        /** Wiring with explicit parts; used by [create] and tests. */
        fun create(
            consentStore: CloudConsentStore,
            api: AdSpanApi,
            credentials: CloudCredentialProvider,
            directory: File,
            scheduler: AdDetectionScheduler,
            killSwitch: KillSwitch = KillSwitch(),
            engineFactory: ((AdDetectionStatusBoard, AdDetectionEngineParts) -> AdDetectionEngine)? = null
        ): CloudAdDetection {
            val cache = FileAdSpanCache(File(directory, "ad-spans"))
            val pending = PendingRequestStore(File(directory, "pending"))
            val parts = AdDetectionEngineParts(api, consentStore, cache, pending, killSwitch)
            return CloudAdDetection(
                consentStore = consentStore,
                cache = cache,
                pending = pending,
                scheduler = scheduler,
                killSwitch = killSwitch,
                firebaseConfigured = credentials !== NotConfiguredCredentialProvider,
                engineFactory = { board ->
                    engineFactory?.invoke(board, parts)
                        ?: AdDetectionEngine(api, consentStore, cache, pending, board, killSwitch)
                }
            )
        }
    }
}

/** The shared pieces an [AdDetectionEngine] is built from, for tests that tune its policy. */
class AdDetectionEngineParts internal constructor(
    val api: AdSpanApi,
    val consent: ConsentSource,
    val cache: AdSpanCache,
    val pending: PendingRequestStore,
    val killSwitch: KillSwitch
)
