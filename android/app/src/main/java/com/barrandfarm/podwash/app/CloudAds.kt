package com.barrandfarm.podwash.app

import com.barrandfarm.podwash.cloud.CloudAdDetection
import com.barrandfarm.podwash.cloud.CloudAdStatus
import com.barrandfarm.podwash.core.TimedWord
import com.barrandfarm.podwash.core.adspans.CloudConsentState
import com.barrandfarm.podwash.core.adspans.ContentSegment
import com.barrandfarm.podwash.core.adspans.EpisodeMetadata
import com.barrandfarm.podwash.core.model.EpisodeKey
import com.barrandfarm.podwash.core.model.PreparationFailureReason
import com.barrandfarm.podwash.core.model.PreparationState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

/**
 * Optional cloud ad detection (`:cloud`'s `CloudAdDetection`), reduced to what the app drives.
 * JVM tests substitute a fake, so consent, upload and ad spans are covered without Firebase.
 *
 * Consent lives only here: the `:data` `cloudProcessingEnabled` / `cloudConsent*` settings are
 * no longer read or written by the app (see docs/plans/backlog-notes/cloud.md §5).
 */
interface CloudAds {
    /** False when this build has no Firebase configuration; nothing can be sent. */
    val available: Boolean

    val consent: Flow<CloudConsentState>

    suspend fun currentConsent(): CloudConsentState
    suspend fun accept()
    suspend fun decline()
    suspend fun withdraw()

    /** Submits the on-device transcript; idempotent per episode and transcript. */
    suspend fun request(key: EpisodeKey, words: List<TimedWord>, metadata: EpisodeMetadata): CloudAdStatus

    fun status(key: EpisodeKey): Flow<CloudAdStatus>

    /** Drops the cached result and any queued job for [key]. */
    suspend fun invalidate(key: EpisodeKey)
}

/** No cloud at all: consent is never asked and no ad spans exist. */
object NoCloudAds : CloudAds {
    override val available = false
    override val consent: Flow<CloudConsentState> = flowOf(CloudConsentState())
    override suspend fun currentConsent() = CloudConsentState()
    override suspend fun accept() = Unit
    override suspend fun decline() = Unit
    override suspend fun withdraw() = Unit
    override suspend fun request(key: EpisodeKey, words: List<TimedWord>, metadata: EpisodeMetadata): CloudAdStatus =
        CloudAdStatus.ConsentRequired
    override fun status(key: EpisodeKey): Flow<CloudAdStatus> = flowOf(CloudAdStatus.Idle)
    override suspend fun invalidate(key: EpisodeKey) = Unit
}

/** The production facade, created once per process in `di.AppModule`. */
class FacadeCloudAds(private val facade: CloudAdDetection, override val available: Boolean) : CloudAds {
    override val consent: Flow<CloudConsentState> = facade.consent
    override suspend fun currentConsent() = facade.currentConsent()
    override suspend fun accept() {
        facade.accept()
    }
    override suspend fun decline() {
        facade.decline()
    }
    override suspend fun withdraw() {
        facade.withdraw()
    }
    override suspend fun request(key: EpisodeKey, words: List<TimedWord>, metadata: EpisodeMetadata) =
        facade.request(key, words, metadata)
    override fun status(key: EpisodeKey) = facade.status(key)
    override suspend fun invalidate(key: EpisodeKey) = facade.invalidate(key)
}

/** Typed ad segments of a complete result, else none. Withdrawn consent keeps cached results. */
fun CloudAds.segments(key: EpisodeKey): Flow<List<ContentSegment>> = status(key)
    .map { (it as? CloudAdStatus.Complete)?.segments.orEmpty() }
    .distinctUntilChanged()

/**
 * What the episode's preparation shows while or after its ad check (cloud.md §5). Only
 * in-flight, delayed and failed checks hold an episode back; no consent, no configuration and
 * the backend kill switch leave it Ready with local cleaning, exactly as without the cloud.
 */
fun CloudAdStatus.toPreparation(): PreparationState = when (this) {
    CloudAdStatus.Queued, is CloudAdStatus.Submitting, is CloudAdStatus.Polling, is CloudAdStatus.RateLimited ->
        PreparationState.CheckingAds
    is CloudAdStatus.Delayed -> PreparationState.AdCheckDelayed()
    is CloudAdStatus.Failed -> PreparationState.NeedsAttention(PreparationFailureReason.Cloud(category))
    is CloudAdStatus.Complete, CloudAdStatus.Idle, CloudAdStatus.ConsentRequired, is CloudAdStatus.Unavailable,
    CloudAdStatus.CloudDisabled -> PreparationState.Ready
}

/**
 * First-use disclosure (iOS `requestCloudConsentBeforeDownload`): while consent was never asked,
 * an explicit download or prepare waits until the listener answers. Accept and decline both
 * release the held work; only accept lets anything be uploaded.
 */
class CloudConsentGate(private val cloud: CloudAds) {
    private val held = MutableStateFlow<List<suspend () -> Unit>>(emptyList())
    private val prompting = MutableStateFlow(false)

    /** The disclosure should be on screen. */
    val prompt: StateFlow<Boolean> = prompting.asStateFlow()

    /** Runs [work] now, or holds it until [answered] when the disclosure is due. */
    suspend fun run(work: suspend () -> Unit) {
        if (cloud.available && cloud.currentConsent().shouldPrompt) {
            held.update { it + work }
            prompting.value = true
        } else {
            work()
        }
    }

    /** The listener chose; consent was already recorded. Releases held work. */
    suspend fun answered() {
        prompting.value = false
        held.getAndUpdate { emptyList() }.forEach { it() }
    }
}
