package com.barrandfarm.podwash.cloud

import com.barrandfarm.podwash.core.adspans.AdDetectionFailure
import com.barrandfarm.podwash.core.adspans.AdDetectionPolicy
import com.barrandfarm.podwash.core.adspans.AdDetectionState
import com.barrandfarm.podwash.core.adspans.AdSpanApi
import com.barrandfarm.podwash.core.adspans.AdSpanCache
import com.barrandfarm.podwash.core.adspans.AdSpanCacheEntry
import com.barrandfarm.podwash.core.adspans.AdSpanDetector
import com.barrandfarm.podwash.core.adspans.ContentSegment
import com.barrandfarm.podwash.core.adspans.category
import com.barrandfarm.podwash.core.adspans.isRetryable
import com.barrandfarm.podwash.core.model.CloudFailureCategory
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Per-episode cloud ad detection status, as the UI and playback see it. */
sealed interface CloudAdStatus {
    /** Nothing requested or cached for this transcript. */
    data object Idle : CloudAdStatus

    /** No consent (never asked, declined, or withdrawn). Nothing was or will be sent. */
    data object ConsentRequired : CloudAdStatus

    /** This build cannot reach the cloud (no Firebase configuration). Local cleaning is unaffected. */
    data class Unavailable(val category: CloudFailureCategory) : CloudAdStatus

    data object Queued : CloudAdStatus
    data class Submitting(val attempt: Int) : CloudAdStatus
    data class RateLimited(val attempt: Int, val retryIn: Duration) : CloudAdStatus
    data class Polling(val attempt: Int) : CloudAdStatus

    /** A transient failure; WorkManager retries with bounded exponential backoff. */
    data class Delayed(val category: CloudFailureCategory, val attempt: Int) : CloudAdStatus

    /** Typed spans for the current transcript; apply a preset with `AdSkipSpans`. */
    data class Complete(val segments: List<ContentSegment>, val jobId: String, val fromCache: Boolean) : CloudAdStatus

    /** The backend kill switch is on. Not retried automatically. */
    data object CloudDisabled : CloudAdStatus

    /** Terminal failure for this transcript. */
    data class Failed(val category: CloudFailureCategory) : CloudAdStatus

    val isInFlight: Boolean get() = this is Queued || this is Submitting || this is RateLimited || this is Polling ||
        this is Delayed
}

/** In-memory, process-wide status per episode key. */
class AdDetectionStatusBoard {
    private val statuses = MutableStateFlow<Map<String, CloudAdStatus>>(emptyMap())
    val all: StateFlow<Map<String, CloudAdStatus>> = statuses.asStateFlow()

    fun get(episodeKey: String): CloudAdStatus? = statuses.value[episodeKey]

    fun set(episodeKey: String, status: CloudAdStatus) = statuses.update { it + (episodeKey to status) }

    fun remove(episodeKey: String) = statuses.update { it - episodeKey }

    /** Consent was withdrawn: every in-flight job now reads as [CloudAdStatus.ConsentRequired]. */
    fun withdrawInFlight() = statuses.update { map ->
        map.mapValues { (_, status) -> if (status.isInFlight) CloudAdStatus.ConsentRequired else status }
    }
}

/**
 * Remembers the backend kill switch (HTTP 503 "Cloud ad detection is disabled") for
 * [cooldown], so new jobs do not keep calling a disabled service. Process memory only;
 * iOS does not remember it at all, and a relaunch should try again.
 */
class KillSwitch(private val cooldown: Duration = 1.hours, private val clock: () -> Long = System::currentTimeMillis) {
    @Volatile private var trippedAt: Long? = null

    val isActive: Boolean get() = trippedAt?.let { clock() - it < cooldown.inWholeMilliseconds } ?: false

    fun trip() {
        trippedAt = clock()
    }

    fun reset() {
        trippedAt = null
    }
}

enum class EngineResult { SUCCESS, RETRY, FAILURE }

/**
 * One background attempt for an [AdDetectionJob], independent of WorkManager so it is unit
 * testable. Reuses [AdSpanDetector] for submit → poll → rate-limit handling.
 *
 * Consent is read before anything is sent and watched for the whole attempt: withdrawal
 * cancels the in-flight request at once, and a job started under an earlier grant never
 * uploads (see `CloudConsentState.permits`). Results are cached per episode and
 * transcript fingerprint; a cache hit sends nothing.
 */
class AdDetectionEngine(
    private val api: AdSpanApi,
    private val consent: ConsentSource,
    private val cache: AdSpanCache,
    private val pending: PendingRequestStore,
    private val board: AdDetectionStatusBoard,
    private val killSwitch: KillSwitch,
    private val policy: AdDetectionPolicy = AdDetectionPolicy(),
    /** Attempts (including the first) before a transient failure becomes terminal. */
    private val maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
    private val sleep: suspend (Duration) -> Unit = { delay(it) },
    private val clock: () -> Long = System::currentTimeMillis
) {
    suspend fun run(job: AdDetectionJob, attempt: Int): EngineResult {
        val key = job.episodeKey
        if (!consent.current().permits(job.consentRevision)) return stop(job, CloudAdStatus.ConsentRequired)
        cache.get(job.cacheKey)?.let { hit ->
            pending.delete(job)
            board.set(key, CloudAdStatus.Complete(hit.segments, hit.jobId, fromCache = true))
            return EngineResult.SUCCESS
        }
        if (killSwitch.isActive) return stop(job, CloudAdStatus.CloudDisabled)
        // Replaced by a newer transcript or cleared by withdrawal: nothing to send.
        val request = pending.get(job) ?: return EngineResult.FAILURE

        val terminal = coroutineScope {
            val permitted = AtomicBoolean(true)
            val detector = AdSpanDetector(api, consentGranted = { permitted.get() }, policy = policy, sleep = sleep)
            val detection = async(start = CoroutineStart.LAZY) {
                var last: AdDetectionState.Terminal? = null
                detector.detect(request).collect { state ->
                    when (state) {
                        is AdDetectionState.Submitting -> board.set(key, CloudAdStatus.Submitting(state.attempt))
                        is AdDetectionState.RateLimited -> board.set(
                            key,
                            CloudAdStatus.RateLimited(state.attempt, state.retryIn)
                        )
                        is AdDetectionState.Polling -> board.set(key, CloudAdStatus.Polling(state.attempt))
                        is AdDetectionState.Terminal -> last = state
                    }
                }
                checkNotNull(last)
            }
            val watcher = launch {
                consent.updates().collect { state ->
                    if (!state.permits(job.consentRevision)) {
                        permitted.set(false)
                        detection.cancel()
                    }
                }
            }
            detection.start()
            try {
                detection.await()
            } catch (cancelled: CancellationException) {
                ensureActive() // the worker itself was stopped: propagate
                AdDetectionState.ConsentRequired
            } finally {
                watcher.cancel()
            }
        }
        return finish(job, attempt, terminal)
    }

    private suspend fun finish(job: AdDetectionJob, attempt: Int, terminal: AdDetectionState.Terminal): EngineResult =
        when (terminal) {
            is AdDetectionState.Complete -> {
                cache.put(AdSpanCacheEntry(job.cacheKey, terminal.jobId, terminal.segments, clock()))
                pending.delete(job)
                board.set(job.episodeKey, CloudAdStatus.Complete(terminal.segments, terminal.jobId, fromCache = false))
                EngineResult.SUCCESS
            }
            AdDetectionState.ConsentRequired -> stop(job, CloudAdStatus.ConsentRequired)
            AdDetectionState.CloudDisabled -> {
                killSwitch.trip()
                stop(job, CloudAdStatus.CloudDisabled)
            }
            is AdDetectionState.Failed -> failed(job, attempt, terminal.failure)
        }

    private suspend fun failed(job: AdDetectionJob, attempt: Int, failure: AdDetectionFailure): EngineResult {
        if (failure.isRetryable && attempt < maxAttempts) {
            board.set(job.episodeKey, CloudAdStatus.Delayed(failure.category, attempt))
            return EngineResult.RETRY
        }
        val status = if (failure == AdDetectionFailure.NOT_CONFIGURED) {
            CloudAdStatus.Unavailable(failure.category)
        } else {
            CloudAdStatus.Failed(failure.category)
        }
        return stop(job, status)
    }

    private suspend fun stop(job: AdDetectionJob, status: CloudAdStatus): EngineResult {
        pending.delete(job)
        board.set(job.episodeKey, status)
        return EngineResult.FAILURE
    }

    companion object {
        /** With a 30 s exponential WorkManager backoff: retries after ~30 s, 1, 2 and 4 min. */
        const val DEFAULT_MAX_ATTEMPTS = 5
    }
}
