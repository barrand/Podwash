package com.barrandfarm.podwash.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

// Times are epoch milliseconds (UTC). Enum-like columns store stable string
// names so a rename in code never reinterprets old rows.

/** A subscribed show, keyed by its feed URL (as on iOS). */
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
    /** Per-show cleaning switch (iOS `CleaningToggleStore`); null means the app default. */
    val cleaningEnabled: Boolean? = null,
)

/**
 * Feed-owned episode metadata. A refresh rewrites these columns; listening
 * state lives in [EpisodeStateEntity] so a refresh can never reset it.
 */
@Entity(
    tableName = "episodes",
    foreignKeys = [
        ForeignKey(
            entity = PodcastEntity::class,
            parentColumns = ["feedUrl"],
            childColumns = ["podcastFeedUrl"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("podcastFeedUrl"), Index("pubDate")],
)
data class EpisodeEntity(
    /** Stable identity from [com.barrandfarm.podwash.data.rss.ParsedEpisode.id]. */
    @PrimaryKey val id: String,
    val podcastFeedUrl: String,
    val title: String,
    val pubDate: Long?,
    val artworkUrl: String?,
    val showNotes: String?,
    val audioUrl: String?,
    val enclosureLengthBytes: Long?,
    val enclosureType: String?,
    val durationSeconds: Long?,
    val link: String?,
    val firstSeenAt: Long,
)

@Entity(
    tableName = "episode_state",
    foreignKeys = [
        ForeignKey(
            entity = EpisodeEntity::class,
            parentColumns = ["id"],
            childColumns = ["episodeId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class EpisodeStateEntity(
    @PrimaryKey val episodeId: String,
    val positionMs: Long = 0,
    /** Measured by the player; the feed's duration is only a hint. */
    val durationMs: Long? = null,
    val played: Boolean = false,
    val playedAt: Long? = null,
    /** Hidden from the new-episodes list by the user. */
    val dismissed: Boolean = false,
    val lastPlayedAt: Long? = null,
    /** Per-episode cleaning override; null follows the show and app default. */
    val cleaningEnabled: Boolean? = null,
    val updatedAt: Long,
)

@Entity(
    tableName = "queue_entries",
    foreignKeys = [
        ForeignKey(
            entity = EpisodeEntity::class,
            parentColumns = ["id"],
            childColumns = ["episodeId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("sortOrder")],
)
data class QueueEntryEntity(
    @PrimaryKey val episodeId: String,
    /** Dense 0-based order; rewritten as a whole by the queue repository. */
    val sortOrder: Int,
    val addedAt: Long,
    /** Who put it there, e.g. `user` or `smart`; the queue rules in :core decide meaning. */
    val source: String = "user",
)

/**
 * One listening session. Titles are copied so history survives unsubscribing,
 * hence no foreign key.
 */
@Entity(tableName = "listening_history", indices = [Index("episodeId"), Index("startedAt")])
data class ListeningHistoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val episodeId: String,
    val episodeTitle: String,
    val podcastFeedUrl: String?,
    val podcastTitle: String?,
    val startedAt: Long,
    val endedAt: Long?,
    val startPositionMs: Long,
    val endPositionMs: Long?,
    val completed: Boolean = false,
)

/** Bookkeeping for the on-device analysis job; the artifacts live in :analysis's files. */
@Entity(
    tableName = "analysis_jobs",
    foreignKeys = [
        ForeignKey(
            entity = EpisodeEntity::class,
            parentColumns = ["id"],
            childColumns = ["episodeId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class AnalysisJobEntity(
    @PrimaryKey val episodeId: String,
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
    val completedAt: Long? = null,
)

enum class AnalysisJobStatus { Queued, Running, Completed, Failed, Cancelled }

@Entity(
    tableName = "downloads",
    foreignKeys = [
        ForeignKey(
            entity = EpisodeEntity::class,
            parentColumns = ["id"],
            childColumns = ["episodeId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("status")],
)
data class DownloadEntity(
    @PrimaryKey val episodeId: String,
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
    val workId: String? = null,
    val attempts: Int = 0,
    val failureReason: String? = null,
    val createdAt: Long,
    val updatedAt: Long,
    val completedAt: Long? = null,
)

enum class DownloadStatus { Queued, Downloading, Completed, Failed }

/** iOS `FeedRefreshMetadata`, one row per subscription. */
@Entity(
    tableName = "feed_refresh_state",
    foreignKeys = [
        ForeignKey(
            entity = PodcastEntity::class,
            parentColumns = ["feedUrl"],
            childColumns = ["feedUrl"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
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
    @ColumnInfo(name = "failureCategory") val failureCategory: String? = null,
)

enum class FeedRefreshFailure { Network, Timeout, MalformedFeed, IdentityCollision, Persistence }
