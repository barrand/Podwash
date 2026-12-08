package com.barrandfarm.podwash.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration

@Database(
    entities = [
        PodcastEntity::class,
        EpisodeEntity::class,
        EpisodeStateEntity::class,
        QueueEntryEntity::class,
        HistoryEntity::class,
        SessionEntity::class,
        AnalysisJobEntity::class,
        DownloadEntity::class,
        FeedRefreshStateEntity::class,
    ],
    version = PodWashDatabase.VERSION,
    exportSchema = true,
)
abstract class PodWashDatabase : RoomDatabase() {
    abstract fun podcasts(): PodcastDao
    abstract fun episodes(): EpisodeDao
    abstract fun episodeState(): EpisodeStateDao
    abstract fun queue(): QueueDao
    abstract fun history(): HistoryDao
    abstract fun session(): SessionDao
    abstract fun analysisJobs(): AnalysisJobDao
    abstract fun downloads(): DownloadDao
    abstract fun feedRefresh(): FeedRefreshStateDao

    companion object {
        const val VERSION = 1
        const val FILE_NAME = "podwash.db"

        fun create(context: Context): PodWashDatabase =
            Room.databaseBuilder(context.applicationContext, PodWashDatabase::class.java, FILE_NAME)
                .addMigrations(*Migrations.ALL)
                .build()
    }
}

/**
 * Schema history. Each version's schema is exported to `android/data/schemas`;
 * add a [Migration] here for every bump and a case to `MigrationsTest`. Never
 * use destructive migration: the database holds listening progress.
 */
object Migrations {
    val ALL: Array<Migration> = arrayOf()
}
