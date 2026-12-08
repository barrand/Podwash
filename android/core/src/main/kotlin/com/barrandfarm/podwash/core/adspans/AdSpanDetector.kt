package com.barrandfarm.podwash.core.adspans

import kotlin.math.abs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.flow

/** Stable, transcript-free failure categories for UI and logs. */
enum class AdDetectionFailure {
    CREDENTIALS,

    /** No Firebase configuration in this build. Not retried. */
    NOT_CONFIGURED,
    FIREBASE_AUTH,
    APP_CHECK,
    UNAUTHORIZED,
    NETWORK,
    RATE_LIMITED,
    SERVICE_UNAVAILABLE,
    REJECTED,
    INVALID_RESPONSE,
    TIMEOUT
}

sealed interface AdDetectionState {
    data class Submitting(val attempt: Int) : AdDetectionState
    data class RateLimited(val attempt: Int, val retryIn: Duration) : AdDetectionState
    data class Polling(val jobId: String, val attempt: Int) : AdDetectionState

    sealed interface Terminal : AdDetectionState
    data class Complete(val jobId: String, val segments: List<ContentSegment>, val cached: Boolean) : Terminal

    /** The user has not opted in to cloud transcript processing; nothing was sent. */
    data object ConsentRequired : Terminal

    /** The backend kill switch is on. Never retried automatically. */
    data object CloudDisabled : Terminal

    data class Failed(val failure: AdDetectionFailure) : Terminal
}

data class AdDetectionPolicy(
    /** Matches the iOS client: duplicate jobs can be owned by another instance for a while. */
    val pollDelays: List<Duration> = listOf(1, 2, 5, 10, 20).map { it.seconds },
    /** Used when a 429 carries no `Retry-After`. The backend allows 20 submits per hour per client. */
    val rateLimitRetryDelays: List<Duration> = listOf(30.seconds, 120.seconds)
)

/**
 * Submit → poll → retry-after-rate-limit → terminal state machine.
 *
 * Consent is checked before every request, so revoking it mid-flow stops the
 * next upload. The flow always ends with exactly one [AdDetectionState.Terminal].
 */
class AdSpanDetector(
    private val api: AdSpanApi,
    private val consentGranted: () -> Boolean,
    private val policy: AdDetectionPolicy = AdDetectionPolicy(),
    private val sleep: suspend (Duration) -> Unit = { delay(it) }
) {
    fun detect(request: AdSpanRequest): Flow<AdDetectionState> = flow {
        emit(run(request))
    }

    private suspend fun FlowCollector<AdDetectionState>.run(request: AdSpanRequest): AdDetectionState.Terminal {
        var attempt = 1
        while (true) {
            if (!consentGranted()) return AdDetectionState.ConsentRequired
            emit(AdDetectionState.Submitting(attempt))
            when (val result = api.submit(request)) {
                is AdSpanApiResult.RateLimited -> {
                    val fallback = policy.rateLimitRetryDelays.getOrNull(attempt - 1)
                        ?: return AdDetectionState.Failed(AdDetectionFailure.RATE_LIMITED)
                    val wait = result.retryAfter ?: fallback
                    emit(AdDetectionState.RateLimited(attempt, wait))
                    sleep(wait)
                    attempt += 1
                }
                is AdSpanApiResult.Success -> return resolve(request, result.response)
                else -> return failure(result)
            }
        }
    }

    private suspend fun FlowCollector<AdDetectionState>.resolve(
        request: AdSpanRequest,
        submitted: AdSpanResponse
    ): AdDetectionState.Terminal {
        if (submitted.status == AdSpanStatus.COMPLETE) return complete(request, submitted)
        if (submitted.jobId.isEmpty()) return AdDetectionState.Failed(AdDetectionFailure.INVALID_RESPONSE)
        policy.pollDelays.forEachIndexed { index, wait ->
            if (!consentGranted()) return AdDetectionState.ConsentRequired
            emit(AdDetectionState.Polling(submitted.jobId, index + 1))
            sleep(wait)
            if (!consentGranted()) return AdDetectionState.ConsentRequired
            when (val result = api.poll(submitted.jobId)) {
                is AdSpanApiResult.Success -> if (result.response.status == AdSpanStatus.COMPLETE) {
                    return complete(request, result.response)
                }
                else -> return failure(result)
            }
        }
        return AdDetectionState.Failed(AdDetectionFailure.TIMEOUT)
    }

    private fun complete(request: AdSpanRequest, response: AdSpanResponse): AdDetectionState.Terminal {
        val valid = response.schemaVersion == AdSpanContract.SCHEMA_VERSION &&
            response.pipelineVersion == AdSpanContract.PIPELINE_VERSION &&
            response.segments.all { it.fits(request) }
        return if (valid) {
            AdDetectionState.Complete(response.jobId, response.segments, response.cached)
        } else {
            AdDetectionState.Failed(AdDetectionFailure.INVALID_RESPONSE)
        }
    }

    private fun ContentSegment.fits(request: AdSpanRequest): Boolean {
        val first = request.sentences.firstOrNull { it.id == startSentenceId } ?: return false
        val last = request.sentences.firstOrNull { it.id == endSentenceId } ?: return false
        return startSentenceId <= endSentenceId &&
            start.isFinite() && end.isFinite() && end > start &&
            abs(start - first.start) <= AdSpanContract.TIME_TOLERANCE_SECONDS &&
            abs(end - last.end) <= AdSpanContract.TIME_TOLERANCE_SECONDS &&
            reasons.isNotEmpty() && reasons.toSet().size == reasons.size
    }

    private fun failure(result: AdSpanApiResult): AdDetectionState.Terminal = when (result) {
        AdSpanApiResult.CloudDisabled -> AdDetectionState.CloudDisabled
        is AdSpanApiResult.RateLimited -> AdDetectionState.Failed(AdDetectionFailure.RATE_LIMITED)
        is AdSpanApiResult.CredentialsUnavailable -> AdDetectionState.Failed(
            when (result.failure) {
                CredentialFailure.NOT_CONFIGURED -> AdDetectionFailure.NOT_CONFIGURED
                CredentialFailure.FIREBASE_AUTH -> AdDetectionFailure.FIREBASE_AUTH
                CredentialFailure.APP_CHECK -> AdDetectionFailure.APP_CHECK
                CredentialFailure.UNAVAILABLE -> AdDetectionFailure.CREDENTIALS
            }
        )
        is AdSpanApiResult.Unauthorized -> AdDetectionState.Failed(AdDetectionFailure.UNAUTHORIZED)
        is AdSpanApiResult.NetworkFailure -> AdDetectionState.Failed(AdDetectionFailure.NETWORK)
        is AdSpanApiResult.ServiceUnavailable -> AdDetectionState.Failed(AdDetectionFailure.SERVICE_UNAVAILABLE)
        is AdSpanApiResult.Rejected -> AdDetectionState.Failed(AdDetectionFailure.REJECTED)
        AdSpanApiResult.InvalidResponse -> AdDetectionState.Failed(AdDetectionFailure.INVALID_RESPONSE)
        is AdSpanApiResult.Success -> AdDetectionState.Failed(AdDetectionFailure.INVALID_RESPONSE)
    }
}
