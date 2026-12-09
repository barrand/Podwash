package com.barrandfarm.podwash.data.transfer

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/**
 * The one-time iPhone → Android transfer file (docs/specs/ios-to-android-transfer.md).
 * Times are Unix epoch ms, positions are seconds. Unknown keys are ignored and
 * missing optional keys fall back to Android defaults.
 */
@Serializable
data class TransferFile(
    val format: String,
    val version: Int,
    val exportedAt: Long? = null,
    val source: TransferSource? = null,
    val settings: TransferSettings? = null,
    val podcasts: List<TransferPodcast> = emptyList(),
    val episodes: List<TransferEpisode> = emptyList(),
    val queue: List<TransferQueueEntry> = emptyList(),
    val history: List<TransferHistoryEntry> = emptyList(),
    val nowPlaying: TransferEpisodeRef? = null
) {
    companion object {
        const val FORMAT = "podwash.transfer"
        const val MAX_VERSION = 1
    }
}

@Serializable
data class TransferSource(val platform: String? = null, val appVersion: String? = null)

/** Each field is optional: a missing one leaves the Android setting as it is. */
@Serializable
data class TransferSettings(
    val enabledWordCategories: List<String>? = null,
    val customWords: List<String>? = null,
    val cleaningAction: String? = null,
    val unrelatedContentEnabled: Boolean? = null,
    val unrelatedContentAction: String? = null,
    val skipPreset: String? = null,
    val muteOverlay: String? = null,
    val defaultPlaybackSpeed: Float? = null,
    val smartAutoplayEnabled: Boolean? = null,
    val autoDownloadEnabled: Boolean? = null,
    /** The iPhone had cloud processing on with consent. Never written as consent here. */
    val cloudProcessingWanted: Boolean = false
)

@Serializable
data class TransferPodcast(
    val feedUrl: String,
    val title: String? = null,
    val collectionId: Long? = null,
    val subscribedAt: Long? = null,
    val isBinge: Boolean = false,
    val lastHeardAt: Long? = null,
    val cleaningEnabled: Boolean = true,
    /** iOS per-show ad toggle; Android has no per-show equivalent yet, so it is ignored. */
    val unrelatedContentEnabled: Boolean = true
)

@Serializable
data class TransferEpisode(
    val feedUrl: String,
    val episodeId: String,
    val positionSeconds: Double = 0.0,
    val isPlayed: Boolean = false,
    val dismissedFromAutoplay: Boolean = false,
    val wasDownloaded: Boolean = false,
    /** `explicit` | `suppressed` | absent. */
    val preparation: String? = null,
    val match: TransferMatchHints? = null
)

@Serializable
data class TransferMatchHints(val audioUrl: String? = null, val title: String? = null, val pubDate: Long? = null)

@Serializable
data class TransferQueueEntry(
    val feedUrl: String,
    val episodeId: String,
    /** `play` | `replay`. */
    val intent: String = "play"
)

@Serializable
data class TransferHistoryEntry(
    val feedUrl: String,
    val episodeId: String,
    val episodeTitle: String,
    val showTitle: String,
    val publishedAt: Long,
    val audioUrl: String? = null,
    val completedAt: Long? = null,
    val completedRunId: String? = null
)

@Serializable
data class TransferEpisodeRef(val feedUrl: String, val episodeId: String)

class TransferFormatException(message: String, cause: Throwable? = null) : Exception(message, cause)

object TransferParser {
    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        coerceInputValues = true
    }

    /** Throws [TransferFormatException] for anything that is not a transfer file this app can read. */
    fun parse(bytes: ByteArray): TransferFile {
        val file = try {
            json.decodeFromString(TransferFile.serializer(), bytes.decodeToString())
        } catch (e: SerializationException) {
            throw TransferFormatException("Not a PodWash transfer file", e)
        } catch (e: IllegalArgumentException) {
            throw TransferFormatException("Not a PodWash transfer file", e)
        }
        if (file.format != TransferFile.FORMAT) throw TransferFormatException("Not a PodWash transfer file")
        if (file.version < 1 || file.version > TransferFile.MAX_VERSION) {
            throw TransferFormatException("This transfer file needs a newer version of PodWash")
        }
        return file
    }
}

/** Counts for the preview screen, before anything is written. */
data class TransferPreview(
    val shows: Int,
    val episodesWithProgress: Int,
    val queued: Int,
    val historyEntries: Int,
    val hasSettings: Boolean
)

fun TransferFile.preview() = TransferPreview(
    shows = podcasts.count { it.feedUrl.isNotBlank() },
    episodesWithProgress = episodes.size,
    queued = queue.size,
    historyEntries = history.size,
    hasSettings = settings != null
)
