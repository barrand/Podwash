package com.barrandfarm.podwash.cloud

import com.barrandfarm.podwash.core.TimedWord
import com.barrandfarm.podwash.core.adspans.AdSpanApi
import com.barrandfarm.podwash.core.adspans.AdSpanApiResult
import com.barrandfarm.podwash.core.adspans.AdSpanContract
import com.barrandfarm.podwash.core.adspans.AdSpanRequest
import com.barrandfarm.podwash.core.adspans.AdSpanResponse
import com.barrandfarm.podwash.core.adspans.AdSpanStatus
import com.barrandfarm.podwash.core.adspans.ContentReason
import com.barrandfarm.podwash.core.adspans.ContentSegment
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/** Fixture-shaped transcript: four sentences, the ad in sentences 1–2 (1.0–3.0 s). */
internal val fixtureTranscript: List<TimedWord> = listOf(
    "This is the intro." to (0.0 to 1.0),
    "This episode is sponsored by Acme." to (1.0 to 2.0),
    "Visit Acme for more information." to (2.0 to 3.0),
    "Now back to the show." to (3.0 to 4.0)
).flatMap { (text, range) ->
    val tokens = text.split(" ")
    val step = (range.second - range.first) / tokens.size
    tokens.mapIndexed { i, token ->
        TimedWord(
            token,
            range.first + i * step,
            if (i ==
                tokens.lastIndex
            ) {
                range.second
            } else {
                range.first + (i + 1) * step
            }
        )
    }
}

internal val adSegment = ContentSegment(1, 2, 1.0, 3.0, listOf(ContentReason.PAID_AD))
internal val promoSegment = ContentSegment(3, 3, 3.0, 4.0, listOf(ContentReason.CROSS_SHOW_PROMO))

internal fun response(status: AdSpanStatus, jobId: String = "job:1", segments: List<ContentSegment> = emptyList()) =
    AdSpanApiResult.Success(
        AdSpanResponse(
            requestId = "r",
            jobId = jobId,
            status = status,
            schemaVersion = AdSpanContract.SCHEMA_VERSION,
            segments = segments,
            pipelineVersion = AdSpanContract.PIPELINE_VERSION
        )
    )

internal val complete = response(AdSpanStatus.COMPLETE, segments = listOf(adSegment, promoSegment))
internal val processing = response(AdSpanStatus.PROCESSING)

/** Scripted [AdSpanApi]. [pollGate], when set, suspends each poll until completed. */
internal class FakeAdSpanApi : AdSpanApi {
    val submits = mutableListOf<AdSpanRequest>()
    val polls = mutableListOf<String>()
    val submitResults = ArrayDeque<AdSpanApiResult>()
    val pollResults = ArrayDeque<AdSpanApiResult>()
    var pollGate: CompletableDeferred<Unit>? = null
    var onPoll: () -> Unit = {}

    override suspend fun submit(request: AdSpanRequest): AdSpanApiResult {
        submits += request
        return submitResults.removeFirstOrNull() ?: complete
    }

    override suspend fun poll(jobId: String): AdSpanApiResult {
        polls += jobId
        onPoll()
        pollGate?.await()
        return pollResults.removeFirstOrNull() ?: complete
    }
}

/** A DataStore-backed consent store in a temp directory; [relaunch] reopens the same file. */
internal class ConsentFiles(private val directory: File) {
    private var scope = newScope()
    var store = open()
        private set

    fun relaunch(): CloudConsentStore {
        scope.cancel()
        scope = newScope()
        store = open()
        return store
    }

    fun close() = scope.cancel()

    private fun open() = CloudConsentStore.create(scope) { File(directory, "cloud_consent.preferences_pb") }

    private fun newScope() = CoroutineScope(Dispatchers.IO + SupervisorJob())
}

/** Records scheduler calls; [runNext] executes queued jobs through the facade's engine. */
internal class RecordingScheduler : AdDetectionScheduler {
    val enqueued = mutableListOf<Pair<AdDetectionJob, Boolean>>()
    val cancelled = mutableListOf<String>()
    var cancelledAll = 0

    override fun enqueue(job: AdDetectionJob, replace: Boolean) {
        enqueued += job to replace
    }

    override fun cancel(episodeKey: String) {
        cancelled += episodeKey
    }

    override fun cancelAll() {
        cancelledAll += 1
    }
}
