package com.barrandfarm.podwash.core.adspans

import java.io.File
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Drives the Android client with `contracts/phase0/ad-spans.v2.json`, the same
 * fixture the backend suite runs against the FastAPI routes.
 */
class AdSpanContractTest {
    private val fixture: JsonObject = Json.parseToJsonElement(
        File(requireNotNull(System.getProperty("podwash.contracts")), "phase0/ad-spans.v2.json").readText()
    ).jsonObject
    private val expected = fixture.getValue("response").jsonObject
    private val submitJson = fixture.getValue("submit").jsonObject
    private val submit: AdSpanRequest = AdSpanJson.decodeFromJsonElement(AdSpanRequest.serializer(), submitJson)

    /** The backend's job ID shape: `<pipeline_version>:<hmac hex>`. */
    private val jobId = "${expected.string("pipeline_version")}:3f9a0c"

    private lateinit var server: MockWebServer
    private val sleeps = mutableListOf<Duration>()
    private var consent = true
    private val credentials = FakeCredentials()

    @Before fun startServer() {
        server = MockWebServer().apply { start() }
    }

    @After fun stopServer() {
        server.shutdown()
    }

    // region Fixture shape

    @Test fun fixtureVersionsMatchTheClientConstants() {
        assertEquals(fixture.getValue("schemaVersion").jsonPrimitive.int, AdSpanContract.SCHEMA_VERSION)
        assertEquals(expected.string("pipeline_version"), AdSpanContract.PIPELINE_VERSION)
        assertEquals(fixture.string("submitPath"), AdSpanContract.SUBMIT_PATH)
        assertEquals(fixture.string("pollPath"), AdSpanContract.POLL_PATH)
    }

    @Test fun submitBodyRoundTripsToTheFixtureExactly() {
        assertJsonEquals(submitJson, AdSpanJson.encodeToJsonElement(AdSpanRequest.serializer(), submit))
    }

    @Test fun fixtureResponsesDecode() {
        val processing = decode(successBody("processing", submit.requestId))
        assertEquals(AdSpanStatus.PROCESSING, processing.status)
        assertEquals(jobId, processing.jobId)
        assertTrue(processing.segments.isEmpty())

        val complete = decode(successBody("complete", submit.requestId))
        assertEquals(AdSpanStatus.COMPLETE, complete.status)
        assertEquals(
            listOf(ContentSegment(1, 2, 1.0, 3.0, listOf(ContentReason.PAID_AD))),
            complete.segments
        )
    }

    // endregion

    // region Transport

    @Test fun submitSendsTranscriptJsonWithInjectedCredentials() = runBlocking {
        enqueue(200, successBody("complete", submit.requestId))

        val result = api().submit(submit)

        assertTrue(result is AdSpanApiResult.Success)
        val recorded = server.takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals(AdSpanContract.SUBMIT_PATH, recorded.path)
        assertEquals("Bearer id-token", recorded.getHeader("Authorization"))
        assertEquals("app-check-token", recorded.getHeader("X-Firebase-AppCheck"))
        assertTrue(recorded.getHeader("Content-Type")!!.startsWith("application/json"))
        assertJsonEquals(submitJson, Json.parseToJsonElement(recorded.body.readUtf8()))
    }

    @Test fun pollUsesTheServerJobIdAsOnePathSegment() = runBlocking {
        enqueue(200, successBody("processing", ""))

        val result = api().poll(jobId)

        assertTrue(result is AdSpanApiResult.Success)
        val recorded = server.takeRequest()
        assertEquals("GET", recorded.method)
        assertEquals(jobId, recorded.requestUrl!!.pathSegments.last())
        assertEquals(
            AdSpanContract.POLL_PATH.replace("{job_id}", jobId),
            recorded.requestUrl!!.encodedPath.let(::decodePath)
        )
        assertEquals("Bearer id-token", recorded.getHeader("Authorization"))
        assertEquals("app-check-token", recorded.getHeader("X-Firebase-AppCheck"))
    }

    @Test fun errorStatusesMapToTypedResults() = runBlocking {
        val rateLimited = expected.getValue("rateLimited").jsonObject
        val disabled = expected.getValue("cloudDisabled").jsonObject
        enqueue(rateLimited.int("httpStatus"), detail(rateLimited.string("detail")))
        enqueue(rateLimited.int("httpStatus"), detail(rateLimited.string("detail")), retryAfter = "7")
        enqueue(disabled.int("httpStatus"), detail(disabled.string("detail")))
        enqueue(503, "Service Unavailable")
        enqueue(401, detail("Invalid Firebase credential"))
        enqueue(413, detail("Transcript request is too large"))
        enqueue(200, "{not json")

        val api = api()
        assertEquals(AdSpanApiResult.RateLimited(retryAfter = null), api.submit(submit))
        assertEquals(AdSpanApiResult.RateLimited(retryAfter = 7.seconds), api.submit(submit))
        assertEquals(AdSpanApiResult.CloudDisabled, api.submit(submit))
        assertEquals(AdSpanApiResult.ServiceUnavailable(503), api.submit(submit))
        assertEquals(AdSpanApiResult.Unauthorized(401), api.submit(submit))
        assertEquals(AdSpanApiResult.Rejected(413), api.submit(submit))
        assertEquals(AdSpanApiResult.InvalidResponse, api.submit(submit))
    }

    @Test fun credentialFailureSendsNothing() = runBlocking {
        credentials.fail = true

        assertEquals(AdSpanApiResult.CredentialsUnavailable(), api().submit(submit))
        assertEquals(0, server.requestCount)
    }

    @Test fun networkFailureIsTyped() = runBlocking {
        server.shutdown()

        assertTrue(api().submit(submit) is AdSpanApiResult.NetworkFailure)
    }

    // endregion

    // region State machine

    @Test fun submitThenPollUntilComplete() = runBlocking {
        enqueue(200, successBody("processing", submit.requestId))
        enqueue(200, successBody("processing", ""))
        enqueue(200, successBody("complete", "", cached = true))

        val states = detector().detect(submit).toList()

        assertEquals(
            listOf(
                AdDetectionState.Submitting(attempt = 1),
                AdDetectionState.Polling(jobId, attempt = 1),
                AdDetectionState.Polling(jobId, attempt = 2),
                AdDetectionState.Complete(
                    jobId = jobId,
                    segments = listOf(ContentSegment(1, 2, 1.0, 3.0, listOf(ContentReason.PAID_AD))),
                    cached = true
                )
            ),
            states
        )
        assertEquals(listOf(1.seconds, 2.seconds), sleeps)
        assertEquals("POST", server.takeRequest().method)
        assertEquals("GET", server.takeRequest().method)
        assertEquals("GET", server.takeRequest().method)
    }

    @Test fun rateLimitedSubmitWaitsThenResubmitsTheSameRequest() = runBlocking {
        val rateLimited = expected.getValue("rateLimited").jsonObject
        enqueue(rateLimited.int("httpStatus"), detail(rateLimited.string("detail")))
        enqueue(200, successBody("complete", submit.requestId))

        val states = detector().detect(submit).toList()

        val policy = AdDetectionPolicy()
        assertEquals(
            listOf(
                AdDetectionState.Submitting(attempt = 1),
                AdDetectionState.RateLimited(attempt = 1, retryIn = policy.rateLimitRetryDelays.first()),
                AdDetectionState.Submitting(attempt = 2),
                AdDetectionState.Complete(
                    jobId = jobId,
                    segments = listOf(ContentSegment(1, 2, 1.0, 3.0, listOf(ContentReason.PAID_AD))),
                    cached = false
                )
            ),
            states
        )
        assertEquals(listOf(policy.rateLimitRetryDelays.first()), sleeps)
        val first = server.takeRequest().body.readUtf8()
        val second = server.takeRequest().body.readUtf8()
        assertEquals(first, second)
    }

    @Test fun retryAfterHeaderOverridesThePolicyDelay() = runBlocking {
        val rateLimited = expected.getValue("rateLimited").jsonObject
        enqueue(rateLimited.int("httpStatus"), detail(rateLimited.string("detail")), retryAfter = "90")
        enqueue(200, successBody("complete", submit.requestId))

        val states = detector().detect(submit).toList()

        assertEquals(AdDetectionState.RateLimited(attempt = 1, retryIn = 90.seconds), states[1])
        assertEquals(listOf(90.seconds), sleeps)
    }

    @Test fun rateLimitRetriesAreBounded() = runBlocking {
        val rateLimited = expected.getValue("rateLimited").jsonObject
        val policy = AdDetectionPolicy(rateLimitRetryDelays = listOf(1.seconds, 2.seconds))
        repeat(3) { enqueue(rateLimited.int("httpStatus"), detail(rateLimited.string("detail"))) }

        val states = detector(policy).detect(submit).toList()

        assertEquals(AdDetectionState.Failed(AdDetectionFailure.RATE_LIMITED), states.last())
        assertEquals(3, server.requestCount)
        assertEquals(listOf(1.seconds, 2.seconds), sleeps)
    }

    @Test fun cloudDisabledIsTerminalAndNeverRetried() = runBlocking {
        val disabled = expected.getValue("cloudDisabled").jsonObject
        enqueue(disabled.int("httpStatus"), detail(disabled.string("detail")))

        val states = detector().detect(submit).toList()

        assertEquals(listOf(AdDetectionState.Submitting(attempt = 1), AdDetectionState.CloudDisabled), states)
        assertEquals(1, server.requestCount)
        assertTrue(sleeps.isEmpty())
    }

    @Test fun withoutConsentNoTranscriptLeavesTheDevice() = runBlocking {
        consent = false

        val states = detector().detect(submit).toList()

        assertEquals(listOf(AdDetectionState.ConsentRequired), states)
        assertEquals(0, server.requestCount)
        assertEquals(0, credentials.calls)
    }

    @Test fun consentRevokedDuringRateLimitWaitStopsBeforeResubmitting() = runBlocking {
        val rateLimited = expected.getValue("rateLimited").jsonObject
        enqueue(rateLimited.int("httpStatus"), detail(rateLimited.string("detail")))
        val detector = AdSpanDetector(api(), consentGranted = { consent }, sleep = {
            sleeps += it
            consent = false
        })

        val states = detector.detect(submit).toList()

        assertEquals(AdDetectionState.ConsentRequired, states.last())
        assertEquals(1, server.requestCount)
    }

    @Test fun pollingGivesUpAfterTheBoundedSchedule() = runBlocking {
        val policy = AdDetectionPolicy(pollDelays = listOf(1.seconds, 2.seconds))
        enqueue(200, successBody("processing", submit.requestId))
        repeat(2) { enqueue(200, successBody("processing", "")) }

        val states = detector(policy).detect(submit).toList()

        assertEquals(AdDetectionState.Failed(AdDetectionFailure.TIMEOUT), states.last())
        assertEquals(3, server.requestCount)
    }

    @Test fun processingWithoutJobIdIsInvalid() = runBlocking {
        enqueue(200, successBody("processing", submit.requestId, jobId = ""))

        val states = detector().detect(submit).toList()

        assertEquals(AdDetectionState.Failed(AdDetectionFailure.INVALID_RESPONSE), states.last())
        assertEquals(1, server.requestCount)
    }

    @Test fun completeResultsAreValidatedAgainstTheSubmittedSentences() = runBlocking {
        val cases = listOf(
            // Sentence 9 was never sent.
            segment(startId = 1, endId = 9, start = 1.0, end = 3.0, reasons = listOf("paid_ad")),
            // Times disagree with the submitted sentences.
            segment(startId = 1, endId = 2, start = 1.5, end = 3.0, reasons = listOf("paid_ad")),
            // Reason outside the frozen backend set.
            segment(startId = 1, endId = 2, start = 1.0, end = 3.0, reasons = listOf("weather")),
            // Duplicate reasons.
            segment(startId = 1, endId = 2, start = 1.0, end = 3.0, reasons = listOf("paid_ad", "paid_ad"))
        )
        for (bad in cases) {
            enqueue(200, successBody("complete", submit.requestId, segments = listOf(bad)))
            val states = detector().detect(submit).toList()
            assertEquals(bad.toString(), AdDetectionState.Failed(AdDetectionFailure.INVALID_RESPONSE), states.last())
        }
        enqueue(200, successBody("complete", submit.requestId, pipelineVersion = "jev-9.9.9:other:2"))
        assertEquals(
            AdDetectionState.Failed(AdDetectionFailure.INVALID_RESPONSE),
            detector().detect(submit).toList().last()
        )
    }

    @Test fun otherFailuresMapToStableCategories() = runBlocking {
        enqueue(503, "Service Unavailable")
        enqueue(401, detail("Invalid Firebase credential"))
        enqueue(422, """{"detail":[{"msg":"bad"}]}""")

        assertEquals(
            AdDetectionState.Failed(AdDetectionFailure.SERVICE_UNAVAILABLE),
            detector().detect(submit).toList().last()
        )
        assertEquals(
            AdDetectionState.Failed(AdDetectionFailure.UNAUTHORIZED),
            detector().detect(submit).toList().last()
        )
        assertEquals(AdDetectionState.Failed(AdDetectionFailure.REJECTED), detector().detect(submit).toList().last())
        credentials.fail = true
        assertEquals(AdDetectionState.Failed(AdDetectionFailure.CREDENTIALS), detector().detect(submit).toList().last())
        server.shutdown()
        credentials.fail = false
        assertEquals(AdDetectionState.Failed(AdDetectionFailure.NETWORK), detector().detect(submit).toList().last())
        assertTrue(sleeps.isEmpty())
    }

    // endregion

    private fun api() = OkHttpAdSpanApi(server.url("/"), credentials)

    private fun detector(policy: AdDetectionPolicy = AdDetectionPolicy()) =
        AdSpanDetector(api(), consentGranted = { consent }, policy = policy, sleep = { sleeps += it })

    private fun decode(body: String) = AdSpanJson.decodeFromString(AdSpanResponse.serializer(), body)

    /** Mirrors the backend contract test: the fixture body plus the request's identifiers. */
    private fun successBody(
        result: String,
        requestId: String,
        cached: Boolean? = null,
        jobId: String = this.jobId,
        segments: List<JsonObject>? = null,
        pipelineVersion: String = expected.string("pipeline_version")
    ): String = buildJsonObject {
        expected.getValue(result).jsonObject.forEach { (key, value) -> put(key, value) }
        put("request_id", requestId)
        put("job_id", jobId)
        put("schema_version", fixture.getValue("schemaVersion"))
        put("pipeline_version", pipelineVersion)
        cached?.let { put("cached", it) }
        segments?.let { put("segments", kotlinx.serialization.json.JsonArray(it)) }
    }.toString()

    private fun segment(startId: Int, endId: Int, start: Double, end: Double, reasons: List<String>) = buildJsonObject {
        put("start_sentence_id", startId)
        put("end_sentence_id", endId)
        put("start", start)
        put("end", end)
        put("reasons", kotlinx.serialization.json.JsonArray(reasons.map(::JsonPrimitive)))
    }

    private fun detail(message: String) = buildJsonObject { put("detail", message) }.toString()

    private fun enqueue(code: Int, body: String, retryAfter: String? = null) {
        val response = MockResponse().setResponseCode(code).setBody(body)
            .setHeader("Content-Type", "application/json")
        retryAfter?.let { response.setHeader("Retry-After", it) }
        server.enqueue(response)
    }

    /** JSON equality where `1` and `1.0` are the same number, as for the Python backend. */
    private fun assertJsonEquals(expected: JsonElement, actual: JsonElement) =
        assertEquals(normalize(expected), normalize(actual))

    private fun normalize(element: JsonElement): Any? = when (element) {
        is JsonObject -> element.mapValues { normalize(it.value) }
        is kotlinx.serialization.json.JsonArray -> element.map(::normalize)
        is JsonPrimitive -> if (element.isString) {
            element.content
        } else {
            element.content.toDoubleOrNull()
                ?: element.content
        }
    }

    private fun decodePath(encoded: String) = java.net.URLDecoder.decode(encoded, Charsets.UTF_8)

    private fun JsonObject.string(key: String) = getValue(key).jsonPrimitive.content

    private fun JsonObject.int(key: String) = getValue(key).jsonPrimitive.int

    private class FakeCredentials : CloudCredentialProvider {
        var fail = false
        var calls = 0

        override suspend fun credentials(): CloudCredentials {
            calls += 1
            if (fail) throw CloudCredentialException("no token")
            return CloudCredentials(idToken = "id-token", appCheckToken = "app-check-token")
        }
    }
}
