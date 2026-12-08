package com.barrandfarm.podwash.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
interface PodcastDao {
    @Query("SELECT * FROM podcasts ORDER BY subscribedAt, feedUrl")
    fun observeAll(): Flow<List<PodcastEntity>>

    @Query("SELECT * FROM podcasts ORDER BY subscribedAt, feedUrl")
    suspend fun getAll(): List<PodcastEntity>

    @Query("SELECT * FROM podcasts WHERE feedUrl = :feedUrl")
    suspend fun get(feedUrl: String): PodcastEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(podcast: PodcastEntity)

    /** UPDATE on conflict, so the show's episodes are kept. */
    @Upsert
    suspend fun upsert(podcast: PodcastEntity)

    @Query("DELETE FROM podcasts WHERE feedUrl = :feedUrl")
    suspend fun delete(feedUrl: String): Int
}

@Dao
interface EpisodeDao {
    @Upsert
    suspend fun upsert(episodes: List<EpisodeEntity>)

    @Query("SELECT * FROM episodes WHERE feedUrl = :feedUrl AND episodeId = :episodeId")
    suspend fun get(feedUrl: String, episodeId: String): EpisodeEntity?

    @Query("SELECT * FROM episodes WHERE feedUrl = :feedUrl AND episodeId IN (:episodeIds)")
    suspend fun getAll(feedUrl: String, episodeIds: List<String>): List<EpisodeEntity>

    @Query("SELECT episodeId FROM episodes WHERE feedUrl = :feedUrl")
    suspend fun idsForPodcast(feedUrl: String): List<String>

    @Query("SELECT * FROM episodes WHERE feedUrl = :feedUrl ORDER BY COALESCE(pubDate, firstSeenAt) DESC")
    fun observeForPodcast(feedUrl: String): Flow<List<EpisodeEntity>>

    @Query("SELECT * FROM episodes WHERE feedUrl = :feedUrl ORDER BY COALESCE(pubDate, firstSeenAt) DESC")
    suspend fun getForPodcast(feedUrl: String): List<EpisodeEntity>

    @Query("SELECT * FROM episodes ORDER BY COALESCE(pubDate, firstSeenAt) DESC")
    fun observeAll(): Flow<List<EpisodeEntity>>
}

@Dao
interface EpisodeStateDao {
    @Query("SELECT * FROM episode_state WHERE feedUrl = :feedUrl AND episodeId = :episodeId")
    suspend fun get(feedUrl: String, episodeId: String): EpisodeStateEntity?

    @Query("SELECT * FROM episode_state WHERE feedUrl = :feedUrl AND episodeId = :episodeId")
    fun observe(feedUrl: String, episodeId: String): Flow<EpisodeStateEntity?>

    @Query("SELECT * FROM episode_state")
    fun observeAll(): Flow<List<EpisodeStateEntity>>

    @Upsert
    suspend fun upsert(state: EpisodeStateEntity)

    @Query("DELETE FROM episode_state WHERE feedUrl = :feedUrl")
    suspend fun deleteFeed(feedUrl: String)
}

@Dao
interface QueueDao {
    @Query("SELECT * FROM queue_entries ORDER BY sortOrder")
    fun observe(): Flow<List<QueueEntryEntity>>

    @Query("SELECT * FROM queue_entries ORDER BY sortOrder")
    suspend fun entries(): List<QueueEntryEntity>

    @Insert
    suspend fun insertAll(entries: List<QueueEntryEntity>)

    @Query("DELETE FROM queue_entries")
    suspend fun clear()

    @Query("DELETE FROM queue_entries WHERE feedUrl = :feedUrl")
    suspend fun deleteFeed(feedUrl: String)
}

@Dao
interface HistoryDao {
    @Query("SELECT * FROM listening_history")
    fun observeAll(): Flow<List<HistoryEntity>>

    @Query("SELECT * FROM listening_history WHERE feedUrl = :feedUrl AND episodeId = :episodeId")
    suspend fun get(feedUrl: String, episodeId: String): HistoryEntity?

    @Upsert
    suspend fun upsert(entry: HistoryEntity)

    @Query("DELETE FROM listening_history WHERE feedUrl = :feedUrl AND episodeId = :episodeId")
    suspend fun delete(feedUrl: String, episodeId: String)
}

@Dao
interface SessionDao {
    @Query("SELECT * FROM now_playing_session WHERE id = 0")
    fun observe(): Flow<SessionEntity?>

    @Query("SELECT * FROM now_playing_session WHERE id = 0")
    suspend fun get(): SessionEntity?

    @Upsert
    suspend fun upsert(session: SessionEntity)

    @Query("DELETE FROM now_playing_session")
    suspend fun clear()
}

@Dao
interface AnalysisJobDao {
    @Upsert
    suspend fun upsert(job: AnalysisJobEntity)

    @Query("SELECT * FROM analysis_jobs WHERE feedUrl = :feedUrl AND episodeId = :episodeId")
    suspend fun get(feedUrl: String, episodeId: String): AnalysisJobEntity?

    @Query("SELECT * FROM analysis_jobs WHERE feedUrl = :feedUrl AND episodeId = :episodeId")
    fun observe(feedUrl: String, episodeId: String): Flow<AnalysisJobEntity?>

    @Query("SELECT * FROM analysis_jobs WHERE status IN (:statuses) ORDER BY createdAt")
    suspend fun withStatus(statuses: List<String>): List<AnalysisJobEntity>

    @Query("DELETE FROM analysis_jobs WHERE feedUrl = :feedUrl AND episodeId = :episodeId")
    suspend fun delete(feedUrl: String, episodeId: String)

    @Query("DELETE FROM analysis_jobs WHERE feedUrl = :feedUrl")
    suspend fun deleteFeed(feedUrl: String)
}

@Dao
interface DownloadDao {
    @Upsert
    suspend fun upsert(download: DownloadEntity)

    @Query("SELECT * FROM downloads WHERE feedUrl = :feedUrl AND episodeId = :episodeId")
    suspend fun get(feedUrl: String, episodeId: String): DownloadEntity?

    @Query("SELECT * FROM downloads WHERE feedUrl = :feedUrl AND episodeId = :episodeId")
    fun observe(feedUrl: String, episodeId: String): Flow<DownloadEntity?>

    @Query("SELECT * FROM downloads ORDER BY createdAt")
    fun observeAll(): Flow<List<DownloadEntity>>

    @Query("SELECT * FROM downloads WHERE status = :status ORDER BY createdAt")
    suspend fun withStatus(status: String): List<DownloadEntity>

    @Query("SELECT * FROM downloads WHERE feedUrl = :feedUrl")
    suspend fun forPodcast(feedUrl: String): List<DownloadEntity>

    @Query(
        "UPDATE downloads SET status = :status, bytesDownloaded = :bytes, totalBytes = :total, " +
            "updatedAt = :now WHERE feedUrl = :feedUrl AND episodeId = :episodeId"
    )
    suspend fun updateProgress(feedUrl: String, episodeId: String, status: String, bytes: Long, total: Long?, now: Long)

    @Query("DELETE FROM downloads WHERE feedUrl = :feedUrl AND episodeId = :episodeId")
    suspend fun delete(feedUrl: String, episodeId: String)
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

@Dao
interface ActivityDismissalDao {
    @Query("SELECT * FROM activity_dismissals")
    fun observeAll(): Flow<List<ActivityDismissalEntity>>

    @Upsert
    suspend fun upsert(dismissal: ActivityDismissalEntity)

    @Query("DELETE FROM activity_dismissals WHERE failureId = :failureId")
    suspend fun delete(failureId: String)

    @Query("DELETE FROM activity_dismissals WHERE failureId IN (:failureIds)")
    suspend fun deleteAll(failureIds: List<String>)
}
