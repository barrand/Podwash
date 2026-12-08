package com.barrandfarm.podwash.data.listening

import com.barrandfarm.podwash.core.model.CloudFailureCategory
import com.barrandfarm.podwash.core.model.DownloadState
import com.barrandfarm.podwash.core.model.Episode
import com.barrandfarm.podwash.core.model.EpisodeKey
import com.barrandfarm.podwash.core.model.EpisodeState
import com.barrandfarm.podwash.core.model.HistoryEntry
import com.barrandfarm.podwash.core.model.NowPlayingSession
import com.barrandfarm.podwash.core.model.Podcast
import com.barrandfarm.podwash.core.model.PreparationFailureReason
import com.barrandfarm.podwash.core.model.PreparationState
import com.barrandfarm.podwash.core.model.QueueEntry
import com.barrandfarm.podwash.core.model.QueueIntent
import com.barrandfarm.podwash.data.db.EpisodeEntity
import com.barrandfarm.podwash.data.db.EpisodeStateEntity
import com.barrandfarm.podwash.data.db.HistoryEntity
import com.barrandfarm.podwash.data.db.PodcastEntity
import com.barrandfarm.podwash.data.db.QueueEntryEntity
import com.barrandfarm.podwash.data.db.SessionEntity
import java.time.Instant

// Row <-> :core model mapping. Unknown stored names (from a newer build) read as
// the safe default rather than failing.

internal fun Long.toInstant(): Instant = Instant.ofEpochMilli(this)

internal fun PodcastEntity.toModel() = Podcast(
    feedUrl = feedUrl,
    title = title,
    artworkUrl = artworkUrl,
    description = description,
    isBinge = isBinge,
    lastHeardAt = lastHeardAt?.toInstant(),
    cleaningEnabled = cleaningEnabled
)

/** Applies [podcast] to [existing], keeping the columns the core model does not carry. */
internal fun Podcast.toEntity(existing: PodcastEntity?, now: Long) = PodcastEntity(
    feedUrl = feedUrl,
    title = title,
    artworkUrl = artworkUrl,
    description = description,
    author = existing?.author,
    collectionId = existing?.collectionId,
    subscribedAt = existing?.subscribedAt ?: now,
    cleaningEnabled = cleaningEnabled,
    isBinge = isBinge,
    lastHeardAt = lastHeardAt?.toEpochMilli()
)

val EpisodeEntity.key: EpisodeKey get() = EpisodeKey(feedUrl, episodeId)

internal fun EpisodeEntity.toModel() = Episode(
    key = key,
    title = title,
    // An undated item is ordered by when PodWash first saw it.
    publishedAt = (pubDate ?: firstSeenAt).toInstant(),
    audioUrl = audioUrl,
    artworkUrl = artworkUrl,
    showNotes = showNotes,
    durationSeconds = durationSeconds
)

internal fun Episode.toEntity(existing: EpisodeEntity?, now: Long) = EpisodeEntity(
    feedUrl = key.feedUrl,
    episodeId = key.episodeId,
    title = title,
    pubDate = publishedAt.toEpochMilli(),
    artworkUrl = artworkUrl,
    showNotes = showNotes,
    audioUrl = audioUrl,
    enclosureLengthBytes = existing?.enclosureLengthBytes,
    enclosureType = existing?.enclosureType,
    durationSeconds = durationSeconds,
    link = existing?.link,
    firstSeenAt = existing?.firstSeenAt ?: now
)

internal fun EpisodeStateEntity.toModel(): EpisodeState {
    val download = when (downloadKind) {
        "Downloading" -> DownloadState.Downloading(downloadProgress)
        "Downloaded" -> DownloadState.Downloaded
        "Failed" -> DownloadState.Failed(downloadDetail)
        else -> DownloadState.NotDownloaded
    }
    val preparation = when (preparationKind) {
        "Queued" -> PreparationState.Queued
        "Preparing" -> PreparationState.Preparing
        "CheckingAds" -> PreparationState.CheckingAds
        "Ready" -> PreparationState.Ready
        "AdCheckDelayed" -> PreparationState.AdCheckDelayed(preparationRetryAt?.toInstant())
        "NeedsAttention" -> decodeFailure(preparationFailure)
            ?.let { PreparationState.NeedsAttention(it) } ?: PreparationState.NotRequested
        else -> PreparationState.NotRequested
    }
    return EpisodeState(
        key = EpisodeKey(feedUrl, episodeId),
        positionSeconds = positionSeconds,
        durationSeconds = durationSeconds,
        isPlayed = isPlayed,
        dismissedFromAutoplay = dismissedFromAutoplay,
        download = download,
        preparation = preparation,
        explicitPreparationRequested = explicitPreparationRequested,
        automaticPreparationSuppressed = automaticPreparationSuppressed
    )
}

internal fun EpisodeState.toEntity(now: Long): EpisodeStateEntity {
    val prep = preparation
    return EpisodeStateEntity(
        feedUrl = key.feedUrl,
        episodeId = key.episodeId,
        positionSeconds = positionSeconds,
        durationSeconds = durationSeconds,
        isPlayed = isPlayed,
        dismissedFromAutoplay = dismissedFromAutoplay,
        downloadKind = when (download) {
            DownloadState.NotDownloaded -> "NotDownloaded"
            is DownloadState.Downloading -> "Downloading"
            DownloadState.Downloaded -> "Downloaded"
            is DownloadState.Failed -> "Failed"
        },
        downloadProgress = (download as? DownloadState.Downloading)?.progress,
        downloadDetail = (download as? DownloadState.Failed)?.detail,
        preparationKind = when (prep) {
            PreparationState.NotRequested -> "NotRequested"
            PreparationState.Queued -> "Queued"
            PreparationState.Preparing -> "Preparing"
            PreparationState.CheckingAds -> "CheckingAds"
            PreparationState.Ready -> "Ready"
            is PreparationState.AdCheckDelayed -> "AdCheckDelayed"
            is PreparationState.NeedsAttention -> "NeedsAttention"
        },
        preparationRetryAt = (prep as? PreparationState.AdCheckDelayed)?.retryAt?.toEpochMilli(),
        preparationFailure = (prep as? PreparationState.NeedsAttention)?.reason?.let(::encodeFailure),
        explicitPreparationRequested = explicitPreparationRequested,
        automaticPreparationSuppressed = automaticPreparationSuppressed,
        updatedAt = now
    )
}

private const val CLOUD_PREFIX = "cloud:"

internal fun encodeFailure(reason: PreparationFailureReason): String = when (reason) {
    PreparationFailureReason.NoDownloadableAudio -> "NoDownloadableAudio"
    PreparationFailureReason.DownloadFailed -> "DownloadFailed"
    PreparationFailureReason.LocalPreparationFailed -> "LocalPreparationFailed"
    is PreparationFailureReason.Cloud -> CLOUD_PREFIX + reason.category.rawValue
}

internal fun decodeFailure(raw: String?): PreparationFailureReason? = when {
    raw == null -> null
    raw == "NoDownloadableAudio" -> PreparationFailureReason.NoDownloadableAudio
    raw == "DownloadFailed" -> PreparationFailureReason.DownloadFailed
    raw == "LocalPreparationFailed" -> PreparationFailureReason.LocalPreparationFailed
    raw.startsWith(CLOUD_PREFIX) ->
        CloudFailureCategory.entries
            .firstOrNull { it.rawValue == raw.removePrefix(CLOUD_PREFIX) }
            ?.let { PreparationFailureReason.Cloud(it) }
            ?: PreparationFailureReason.LocalPreparationFailed
    else -> PreparationFailureReason.LocalPreparationFailed
}

internal fun QueueEntryEntity.toModel() = QueueEntry(
    key = EpisodeKey(feedUrl, episodeId),
    intent = QueueIntent.entries.firstOrNull { it.name == intent } ?: QueueIntent.PLAY
)

internal fun HistoryEntity.toModel() = HistoryEntry(
    key = EpisodeKey(feedUrl, episodeId),
    episodeTitle = episodeTitle,
    showTitle = showTitle,
    publishedAt = publishedAt.toInstant(),
    audioUrl = audioUrl,
    completedAt = completedAt?.toInstant(),
    completedRunId = completedRunId
)

internal fun HistoryEntry.toEntity() = HistoryEntity(
    feedUrl = key.feedUrl,
    episodeId = key.episodeId,
    episodeTitle = episodeTitle,
    showTitle = showTitle,
    publishedAt = publishedAt.toEpochMilli(),
    audioUrl = audioUrl,
    completedAt = completedAt?.toEpochMilli(),
    completedRunId = completedRunId
)

internal fun SessionEntity.toModel() = NowPlayingSession(EpisodeKey(feedUrl, episodeId), playbackRunId, isReplay)

internal fun NowPlayingSession.toEntity() =
    SessionEntity(feedUrl = key.feedUrl, episodeId = key.episodeId, playbackRunId = playbackRunId, isReplay = isReplay)
