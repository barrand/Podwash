package com.barrandfarm.podwash.data.db

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barrandfarm.podwash.data.FakeClock
import com.barrandfarm.podwash.data.activity.RoomActivityDismissals
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Every schema bump keeps listening data. The old database is built from the schema Room
 * exported for that version (`android/data/schemas`); opening it with the current Room
 * runs the migrations and validates the result against the current entities.
 *
 * Room's `MigrationTestHelper` is not used: under Robolectric on Windows its driver rejects
 * the database path.
 */
@RunWith(RobolectricTestRunner::class)
class MigrationsTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val dbName = "migration-test.db"
    private var room: PodWashDatabase? = null

    @After
    fun tearDown() {
        room?.close()
        context.deleteDatabase(dbName)
    }

    @Test
    fun `1 to 2 keeps downloads as the listener's and adds dismissals`() = runBlocking {
        createDatabase(version = 1).use { db ->
            db.insertOrThrow(
                "podcasts",
                null,
                ContentValues().apply {
                    put("feedUrl", "https://x/feed")
                    put("title", "Show")
                    put("subscribedAt", 1L)
                    put("cleaningEnabled", 1)
                    put("isBinge", 0)
                }
            )
            db.insertOrThrow(
                "downloads",
                null,
                ContentValues().apply {
                    put("feedUrl", "https://x/feed")
                    put("episodeId", "a")
                    put("remoteUrl", "https://x/a.mp3")
                    put("status", DownloadStatus.Downloading.name)
                    put("bytesDownloaded", 10L)
                    put("requireUnmetered", 1)
                    put("attempts", 0)
                    put("createdAt", 1L)
                    put("updatedAt", 1L)
                }
            )
        }

        val migrated = Room.databaseBuilder(context, PodWashDatabase::class.java, dbName)
            .addMigrations(*Migrations.ALL)
            .allowMainThreadQueries()
            .build()
            .also { room = it }

        val download = migrated.downloads().get("https://x/feed", "a")!!
        assertFalse("v1 downloads were the listener's", download.automatic)
        assertTrue(download.requireUnmetered)
        assertEquals(10L, download.bytesDownloaded)
        assertEquals("Show", migrated.podcasts().get("https://x/feed")!!.title)

        val dismissals = RoomActivityDismissals(migrated, FakeClock())
        dismissals.dismiss("id", "PW-PREP-DOWNLOAD")
        assertEquals(mapOf("id" to "PW-PREP-DOWNLOAD"), dismissals.dismissed.first())
        dismissals.clear(listOf("id"))
        assertEquals(emptyMap<String, String>(), dismissals.dismissed.first())
    }

    @Test
    fun `every version has an exported schema and a migration`() {
        val covered = Migrations.ALL.map { it.startVersion to it.endVersion }.toSet()
        for (v in 1..PodWashDatabase.VERSION) assertTrue("schema $v exported", schemaFile(v).isFile)
        for (v in 1 until PodWashDatabase.VERSION) assertTrue("migration $v -> ${v + 1}", (v to v + 1) in covered)
    }

    /** A database at [version], created with the SQL Room exported for it. */
    private fun createDatabase(version: Int): SQLiteDatabase {
        val schema = Json.parseToJsonElement(schemaFile(version).readText()).jsonObject["database"]!!.jsonObject
        assertEquals(version, schema["version"]!!.jsonPrimitive.int)
        val path = context.getDatabasePath(dbName).apply { parentFile?.mkdirs() }
        val db = SQLiteDatabase.openOrCreateDatabase(path, null)
        for (entity in schema["entities"]!!.jsonArray.map { it.jsonObject }) {
            val table = entity.string("tableName")
            db.execSQL(entity.string("createSql").replace("\${TABLE_NAME}", table))
            entity["indices"]?.jsonArray?.forEach {
                db.execSQL(it.jsonObject.string("createSql").replace("\${TABLE_NAME}", table))
            }
        }
        schema["setupQueries"]!!.jsonArray.forEach { db.execSQL(it.jsonPrimitive.content) }
        db.version = version
        return db
    }

    private fun JsonObject.string(name: String) = this[name]!!.jsonPrimitive.content

    private fun schemaFile(version: Int) = File("schemas/${PodWashDatabase::class.java.name}/$version.json")
}
