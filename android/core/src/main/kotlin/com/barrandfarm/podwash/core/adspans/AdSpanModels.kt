package com.barrandfarm.podwash.core.adspans

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Wire contract for the Cloud Run ad-span gateway, pinned by
 * `contracts/phase0/ad-spans.v2.json`. Only transcript-derived text and timings
 * are ever sent; podcast audio never leaves the device.
 */
object AdSpanContract {
    const val SCHEMA_VERSION = 2
    const val PIPELINE_VERSION = "jev-1.13.0:typed-blocks-v7.1:2"
    const val SUBMIT_PATH = "/v1/ad-spans"
    const val POLL_PATH = "/v1/ad-spans/{job_id}"

    /** Backend tolerance when segment times are rounded to milliseconds. */
    const val TIME_TOLERANCE_SECONDS = 0.001
}

/** Shared JSON settings: omit empty optional fields, tolerate new response fields. */
val AdSpanJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = false
    explicitNulls = false
}

@Serializable
data class AdSpanRequest(
    @SerialName("request_id") val requestId: String,
    @SerialName("episode_id") val episodeId: String,
    val episode: EpisodeContext = EpisodeContext(),
    val sentences: List<Sentence>,
)

@Serializable
data class EpisodeContext(
    val show: String = "",
    @SerialName("show_description") val showDescription: String = "",
    val title: String = "",
    val description: String = "",
)

@Serializable
data class Sentence(
    val id: Int,
    val start: Double,
    val end: Double,
    val text: String,
)

@Serializable
enum class AdSpanStatus {
    @SerialName("processing") PROCESSING,
    @SerialName("complete") COMPLETE,
}

/** The backend's frozen `REASONS` set. */
@Serializable
enum class ContentReason {
    @SerialName("paid_ad") PAID_AD,
    @SerialName("underwriting") UNDERWRITING,
    @SerialName("cross_show_promo") CROSS_SHOW_PROMO,
    @SerialName("publisher_promo") PUBLISHER_PROMO,
    @SerialName("membership_appeal") MEMBERSHIP_APPEAL,
    @SerialName("engagement_request") ENGAGEMENT_REQUEST,
    @SerialName("production_credit") PRODUCTION_CREDIT,
    @SerialName("network_id") NETWORK_ID,
    @SerialName("signoff") SIGNOFF,
}

@Serializable
data class ContentSegment(
    @SerialName("start_sentence_id") val startSentenceId: Int,
    @SerialName("end_sentence_id") val endSentenceId: Int,
    val start: Double,
    val end: Double,
    val reasons: List<ContentReason>,
)

@Serializable
data class AdSpanResponse(
    @SerialName("request_id") val requestId: String,
    @SerialName("job_id") val jobId: String,
    val status: AdSpanStatus,
    @SerialName("schema_version") val schemaVersion: Int,
    val segments: List<ContentSegment> = emptyList(),
    @SerialName("pipeline_version") val pipelineVersion: String,
    val cached: Boolean = false,
)
