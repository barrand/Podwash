package com.barrandfarm.podwash.data.db

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Embedded
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Relation
import androidx.room.Transaction
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

/** An episode with its listening and download state, for lists and players. */
data class EpisodeWithState(
    @Embedded val episode: EpisodeEntity,
    @Relation(parentColumn = "id", entityColumn = "episodeId")
    val state: EpisodeStateEntity?,
    @Relation(parentColumn = "id", entityColumn = "episodeId")
    val download: DownloadEntity?,
)

data class QueuedEpisode(
    @Embedded val entry: QueueEntryEntity,
    @Relation(parentColumn = "episodeId", entityColumn = "id")
    val episode: EpisodeEntity,
    @Relation(parentColumn = "episodeId", entityColumn = "episodeId")
    val state: EpisodeStateEntity?,
)

@Dao
interface PodcastDao {
    @Query("SELECT * FROM podcasts ORDER BY subscribedAt, feedUrl")
    fun observeAll(): Flow<List<PodcastEntity>>

    @Query("SELECT * FROM podcasts ORDER BY subscribedAt, feedUrl")
    suspend fun getAll(): List<PodcastEntity>

    @Query("SELECT * FROM podcasts WHERE feedUrl = :feedUrl")
    suspend fun get(feedUrl: String): PodcastEntity?

    @Query("SELECT * FROM podcasts WHERE feedUrl = :feedUrl")
    fun observe(feedUrl: String): Flow<PodcastEntity?>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(podcast: PodcastEntity)

    @Query(
        "UPDATE podcasts SET title = :title, artworkUrl = :artworkUrl, description = :description, " +
            "author = :author WHERE feedUrl = :feedUrl",
    )
    suspend fun updateFeedMetadata(
        feedUrl: String,
        title: String,
        artworkUrl: String?,
        description: String?,
        author: String?,
    )

    @Query("UPDATE podcasts SET cleaningEnabled = :enabled WHERE feedUrl = :feedUrl")
    suspend fun setCleaningEnabled(feedUrl: String, enabled: Boolean?)

    @Query("DELETE FROM podcasts WHERE feedUrl = :feedUrl")
    suspend fun delete(feedUrl: String): Int
}

@Dao
interface EpisodeDao {
    @Upsert
    suspend fun upsert(episodes: List<EpisodeEntity>)

    @Query("SELECT * FROM episodes WHERE id = :id")
    suspend fun get(id: String): EpisodeEntity?

    @Query("SELECT * FROM episodes WHERE id IN (:ids)")
    suspend fun getAll(ids: List<String>): List<EpisodeEntity>

    @Query("SELECT id FROM episodes WHERE podcastFeedUrl = :feedUrl")
    suspend fun idsForPodcast(feedUrl: String): List<String>

    @Transaction
    @Query("SELECT * FROM episodes WHERE podcastFeedUrl = :feedUrl ORDER BY pubDate IS NULL, pubDate DESC, firstSeenAt DESC")
    fun observeForPodcast(feedUrl: String): Flow<List<EpisodeWithState>>

    @Transaction
    @Query("SELECT * FROM episodes WHERE podcastFeedUrl = :feedUrl ORDER BY pubDate IS NULL, pubDate DESC, firstSeenAt DESC")
    suspend fun getForPodcast(feedUrl: String): List<EpisodeWithState>

    @Transaction
    @Query("SELECT * FROM episodes WHERE id = :id")
    fun observeWithState(id: String): Flow<EpisodeWithState?>

    @Transaction
    @Query("SELECT * FROM episodes WHERE id = :id")
    suspend fun getWithState(id: String): EpisodeWithState?

    /** Newest unplayed, undismissed episodes across subscriptions. */
    @Transaction
    @Query(
        """
        SELECT e.* FROM episodes e LEFT JOIN episode_state s ON s.episodeId = e.id
        WHERE COALESCE(s.played, 0) = 0 AND COALESCE(s.dismissed, 0) = 0
        ORDER BY e.pubDate IS NULL, e.pubDate DESC LIMIT :limit
        """,
    )
    fun observeNewEpisodes(limit: Int): Flow<List<EpisodeWithState>>
}

@Dao
interface EpisodeStateDao {
    @Query("SELECT * FROM episode_state WHERE episodeId = :episodeId")
    suspend fun get(episodeId: String): EpisodeStateEntity?

    @Query("SELECT * FROM episode_state WHERE episodeId = :episodeId")
    fun observe(episodeId: String): Flow<EpisodeStateEntity?>

    @Upsert
    suspend fun upsert(state: EpisodeStateEntity)
}

@Dao
interface QueueDao {
    @Transaction
    @Query("SELECT * FROM queue_entries ORDER BY sortOrder")
    fun observe(): Flow<List<QueuedEpisode>>

    @Query("SELECT * FROM queue_entries ORDER BY sortOrder")
    suspend fun entries(): List<QueueEntryEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(entries: List<QueueEntryEntity>)

    @Query("DELETE FROM queue_entries")
    suspend fun clear()
}

@Dao
interface ListeningHistoryDao {
    @Insert
    suspend fun insert(entry: ListeningHistoryEntity): Long

    @Query(
        "UPDATE listening_history SET endedAt = :endedAt, endPositionMs = :endPositionMs, " +
            "completed = :completed WHERE id = :id",
    )
    suspend fun finish(id: Long, endedAt: Long, endPositionMs: Long, completed: Boolean)

    @Query("SELECT * FROM listening_history ORDER BY startedAt DESC, id DESC LIMIT :limit")
    fun observeRecent(limit: Int): Flow<List<ListeningHistoryEntity>>

    @Query("SELECT * FROM listening_history ORDER BY startedAt DESC, id DESC LIMIT :limit")
    suspend fun recent(limit: Int): List<ListeningHistoryEntity>

    @Query("DELETE FROM listening_history WHERE startedAt < :before")
    suspend fun deleteOlderThan(before: Long): Int

    @Query("DELETE FROM listening_history")
    suspend fun clear()
}

@Dao
interface AnalysisJobDao {
    @Upsert
    suspend fun upsert(job: AnalysisJobEntity)

    @Query("SELECT * FROM analysis_jobs WHERE episodeId = :episodeId")
    suspend fun get(episodeId: String): AnalysisJobEntity?

    @Query("SELECT * FROM analysis_jobs WHERE episodeId = :episodeId")
    fun observe(episodeId: String): Flow<AnalysisJobEntity?>

    @Query("SELECT * FROM analysis_jobs WHERE status IN (:statuses) ORDER BY createdAt")
    suspend fun withStatus(statuses: List<String>): List<AnalysisJobEntity>

    @Query("DELETE FROM analysis_jobs WHERE episodeId = :episodeId")
    suspend fun delete(episodeId: String)
}

@Dao
interface DownloadDao {
    @Upsert
    suspend fun upsert(download: DownloadEntity)

    @Query("SELECT * FROM downloads WHERE episodeId = :episodeId")
    suspend fun get(episodeId: String): DownloadEntity?

    @Query("SELECT * FROM downloads WHERE episodeId = :episodeId")
    fun observe(episodeId: String): Flow<DownloadEntity?>

    @Query("SELECT * FROM downloads ORDER BY createdAt")
    fun observeAll(): Flow<List<DownloadEntity>>

    @Query("SELECT * FROM downloads WHERE status = :status ORDER BY createdAt")
    suspend fun withStatus(status: String): List<DownloadEntity>

    @Query(
        "SELECT d.* FROM downloads d JOIN episodes e ON e.id = d.episodeId WHERE e.podcastFeedUrl = :feedUrl",
    )
    suspend fun forPodcast(feedUrl: String): List<DownloadEntity>

    @Query(
        "UPDATE downloads SET status = :status, bytesDownloaded = :bytes, totalBytes = :total, " +
            "updatedAt = :now WHERE episodeId = :episodeId",
    )
    suspend fun updateProgress(episodeId: String, status: String, bytes: Long, total: Long?, now: Long)

    @Delete
    suspend fun delete(download: DownloadEntity)

    @Query("DELETE FROM downloads WHERE episodeId = :episodeId")
    suspend fun delete(episodeId: String)
}

@Dao
interface FeedRefreshStateDao {
    @Query("SELECT * FROM feed_refresh_state WHERE feedUrl = :feedUrl")
    suspend fun get(feedUrl: String): FeedRefreshStateEntity?

    @Query("SELECT * FROM feed_refresh_state WHERE feedUrl = :feedUrl")
    fun observe(feedUrl: String): Flow<FeedRefreshStateEntity?>

    @Upsert
    suspend fun upsert(state: FeedRefreshStateEntity)
}
