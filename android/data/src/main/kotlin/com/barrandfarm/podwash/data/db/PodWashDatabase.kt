package com.barrandfarm.podwash.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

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
        ActivityDismissalEntity::class
    ],
    version = PodWashDatabase.VERSION,
    exportSchema = true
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
    abstract fun activityDismissals(): ActivityDismissalDao

    companion object {
        const val VERSION = 2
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
    /** v2: `downloads.automatic` and the `activity_dismissals` table. */
    val MIGRATION_1_2 = object : Migration(1, 2) {
        override fun migrate(db: SupportSQLiteDatabase) {
            // Downloads from v1 count as the listener's: never cancelled by the window.
            db.execSQL("ALTER TABLE downloads ADD COLUMN automatic INTEGER NOT NULL DEFAULT 0")
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS activity_dismissals (failureId TEXT NOT NULL, " +
                    "diagnosticCode TEXT NOT NULL, dismissedAt INTEGER NOT NULL, PRIMARY KEY(failureId))"
            )
        }
    }

    val ALL: Array<Migration> = arrayOf(MIGRATION_1_2)
}
