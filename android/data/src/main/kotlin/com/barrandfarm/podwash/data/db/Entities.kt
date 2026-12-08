package com.barrandfarm.podwash.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

// Times are epoch milliseconds (UTC). Enum-like columns store stable string
// names so a rename in code never reinterprets old rows.
//
// An episode's identity is `core.model.EpisodeKey`: (feedUrl, episodeId). Only
// the catalog (episodes, refresh state) hangs off `podcasts` with a cascading
// foreign key. Listener rows (state, queue, history, session, downloads,
// analysis) have no foreign key: the :core ports require storage to persist
// exactly what it is given, and History must outlive unsubscribing.

/** A subscribed show, keyed by its feed URL. */
@Entity(tableName = "podcasts")
data class PodcastEntity(
    @PrimaryKey val feedUrl: String,
    val title: String,
    val artworkUrl: String?,
    val description: String?,
    val author: String?,
    /** iTunes collection id when subscribed from search or charts. */
    val collectionId: Long?,
    val subscribedAt: Long,
    /** Channel cleaning switch (iOS `CleaningToggleStore`). */
    val cleaningEnabled: Boolean = true,
    /** Binge shows play oldest first (ADR-029). */
    val isBinge: Boolean = false,
    val lastHeardAt: Long? = null
)

/** Feed-owned metadata. A refresh rewrites it; listener state lives in [EpisodeStateEntity]. */
@Entity(
    tableName = "episodes",
    primaryKeys = ["feedUrl", "episodeId"],
    foreignKeys = [
        ForeignKey(
            entity = PodcastEntity::class,
            parentColumns = ["feedUrl"],
            childColumns = ["feedUrl"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index("pubDate")]
)
data class EpisodeEntity(
    val feedUrl: String,
    /** [com.barrandfarm.podwash.data.rss.ParsedEpisode.id], the iOS rule. */
    val episodeId: String,
    val title: String,
    /** Null when the feed gave no parseable date; [firstSeenAt] stands in for ordering. */
    val pubDate: Long?,
    val artworkUrl: String?,
    val showNotes: String?,
    val audioUrl: String?,
    val enclosureLengthBytes: Long?,
    val enclosureType: String?,
    val durationSeconds: Double?,
    val link: String?,
    val firstSeenAt: Long
)

/**
 * `core.model.EpisodeState`, column for column. The sealed download and
 * preparation states are stored as a kind name plus their payload columns.
 */
@Entity(tableName = "episode_state", primaryKeys = ["feedUrl", "episodeId"])
data class EpisodeStateEntity(
    val feedUrl: String,
    val episodeId: String,
    val positionSeconds: Double,
    val durationSeconds: Double?,
    val isPlayed: Boolean,
    val dismissedFromAutoplay: Boolean,
    /** NotDownloaded | Downloading | Downloaded | Failed */
    val downloadKind: String,
    val downloadProgress: Double?,
    val downloadDetail: String?,
    /** NotRequested | Queued | Preparing | CheckingAds | Ready | AdCheckDelayed | NeedsAttention */
    val preparationKind: String,
    val preparationRetryAt: Long?,
    /** NoDownloadableAudio | DownloadFailed | LocalPreparationFailed | cloud:<rawValue> */
    val preparationFailure: String?,
    val explicitPreparationRequested: Boolean,
    val automaticPreparationSuppressed: Boolean,
    val updatedAt: Long
)

@Entity(tableName = "queue_entries", primaryKeys = ["feedUrl", "episodeId"], indices = [Index("sortOrder")])
data class QueueEntryEntity(
    val feedUrl: String,
    val episodeId: String,
    /** Dense 0-based order; rewritten as a whole on every update. */
    val sortOrder: Int,
    /** `core.model.QueueIntent` name. */
    val intent: String
)

/** `core.model.HistoryEntry`: one row per episode per feed, with its own display copy. */
@Entity(tableName = "listening_history", primaryKeys = ["feedUrl", "episodeId"], indices = [Index("completedAt")])
data class HistoryEntity(
    val feedUrl: String,
    val episodeId: String,
    val episodeTitle: String,
    val showTitle: String,
    val publishedAt: Long,
    val audioUrl: String?,
    val completedAt: Long?,
    val completedRunId: String?
)

/** The single now-playing session (ADR-027); [id] is always [SINGLETON_ID]. */
@Entity(tableName = "now_playing_session")
data class SessionEntity(
    @PrimaryKey val id: Int = SINGLETON_ID,
    val feedUrl: String,
    val episodeId: String,
    val playbackRunId: String?,
    val isReplay: Boolean
) {
    companion object {
        const val SINGLETON_ID = 0
    }
}

/** Bookkeeping for the on-device analysis job; the artifacts live in :analysis's files. */
@Entity(tableName = "analysis_jobs", primaryKeys = ["feedUrl", "episodeId"])
data class AnalysisJobEntity(
    val feedUrl: String,
    val episodeId: String,
    /** [AnalysisJobStatus] name. */
    val status: String,
    /** Fingerprint of the audio the job ran on; a new download invalidates the result. */
    val sourceFingerprint: String?,
    val pipelineVersion: String?,
    /** 0..1 */
    val progress: Float = 0f,
    val attempts: Int = 0,
    val workId: String? = null,
    val failureReason: String? = null,
    val createdAt: Long,
    val updatedAt: Long,
    val completedAt: Long? = null
)

enum class AnalysisJobStatus { Queued, Running, Completed, Failed, Cancelled }

/** The transfer record behind `EpisodeState.download`. */
@Entity(tableName = "downloads", primaryKeys = ["feedUrl", "episodeId"], indices = [Index("status")])
data class DownloadEntity(
    val feedUrl: String,
    val episodeId: String,
    /** The URL actually requested (the enclosure at enqueue time). */
    val remoteUrl: String,
    /** [DownloadStatus] name. */
    val status: String,
    /** Final file name inside the downloads directory, once known. */
    val fileName: String?,
    val bytesDownloaded: Long = 0,
    val totalBytes: Long? = null,
    /** Optional caller-supplied SHA-256 (lowercase hex) to verify against. */
    val expectedSha256: String? = null,
    /** SHA-256 of the completed file; also a stable audio fingerprint for analysis. */
    val sha256: String? = null,
    /** Only automatic downloads wait for an unmetered network. */
    val requireUnmetered: Boolean = false,
    /**
     * Started by the "keep two ready" window rather than the listener (schema v2). Only
     * these are cancelled when the episode leaves the window.
     */
    @ColumnInfo(defaultValue = "0")
    val automatic: Boolean = false,
    val attempts: Int = 0,
    val failureReason: String? = null,
    val createdAt: Long,
    val updatedAt: Long,
    val completedAt: Long? = null
)

enum class DownloadStatus { Queued, Downloading, Completed, Failed }

/**
 * A preparation failure the listener dismissed from Activity (schema v2). It stays hidden
 * while the same failure ([diagnosticCode]) persists; a new failure of the episode shows.
 */
@Entity(tableName = "activity_dismissals")
data class ActivityDismissalEntity(
    /** The Activity failure id (the app's episode id). */
    @PrimaryKey val failureId: String,
    /** `PreparationRecovery.diagnosticCode` of the dismissed failure, e.g. `PW-PREP-DOWNLOAD`. */
    val diagnosticCode: String,
    val dismissedAt: Long
)

/** iOS `FeedRefreshMetadata`, one row per subscription. */
@Entity(
    tableName = "feed_refresh_state",
    foreignKeys = [
        ForeignKey(
            entity = PodcastEntity::class,
            parentColumns = ["feedUrl"],
            childColumns = ["feedUrl"],
            onDelete = ForeignKey.CASCADE
        )
    ]
)
data class FeedRefreshStateEntity(
    @PrimaryKey val feedUrl: String,
    val lastAttemptAt: Long? = null,
    val lastSuccessAt: Long? = null,
    val etag: String? = null,
    val lastModified: String? = null,
    val consecutiveFailures: Int = 0,
    val retryAfter: Long? = null,
    /** [FeedRefreshFailure] name of the last failure. */
    val failureCategory: String? = null
)

/** Episodes are keyed per feed, so a guid repeated by another show is not a failure. */
enum class FeedRefreshFailure { Network, Timeout, MalformedFeed, Persistence }
