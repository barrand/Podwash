package com.barrandfarm.podwash.analysis.model

/**
 * One downloadable speech model. [sha256] pins the zip's content, so any host may serve it: a
 * mirror that serves different bytes fails verification instead of installing them.
 *
 * @property id the directory the model is unpacked into, under the app's files directory. It is
 *   also the recognizer's model ID, so changing it invalidates committed transcripts.
 * @property zipBytes the zip's exact size, for the free-space check and progress.
 * @property unpackedBytes the sum of the unpacked files' sizes, for the free-space check.
 */
data class ModelSpec(val id: String, val url: String, val sha256: String, val zipBytes: Long, val unpackedBytes: Long)

object SpeechModels {
    /** Alpha Cephei's own download. The app is expected to move to its own mirror; see [SpeechModelDelivery.downloadUrl]. */
    const val OFFICIAL_URL = "https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip"

    /**
     * The pinned Vosk small English model. URL, checksum and sizes change together, here only.
     * The checksum was computed from a download of [OFFICIAL_URL] on 2026-12-08.
     */
    val VoskSmallEnUs = ModelSpec(
        id = "vosk-model-small-en-us-0.15",
        url = OFFICIAL_URL,
        sha256 = "30f26242c4eb449f948e42cb302dd7a686cb29a3423a8367f99ff41780942498",
        zipBytes = 41_205_931L,
        unpackedBytes = 70_898_967L
    )
}
