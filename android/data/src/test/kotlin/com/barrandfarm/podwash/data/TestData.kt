package com.barrandfarm.podwash.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barrandfarm.podwash.data.db.EpisodeEntity
import com.barrandfarm.podwash.data.db.PodWashDatabase
import com.barrandfarm.podwash.data.db.PodcastEntity

class FakeClock(var nowMs: Long = 1_700_000_000_000L) : Clock {
    override fun now() = nowMs
    fun advanceMinutes(minutes: Long) {
        nowMs += minutes * 60_000
    }
}

fun inMemoryDatabase(): PodWashDatabase = Room.inMemoryDatabaseBuilder(
    ApplicationProvider.getApplicationContext<Context>(),
    PodWashDatabase::class.java,
).allowMainThreadQueries().build()

fun podcast(feedUrl: String = "https://x/feed", title: String = "Show") = PodcastEntity(
    feedUrl = feedUrl, title = title, artworkUrl = null, description = null, author = null,
    collectionId = null, subscribedAt = 1,
)

fun episode(id: String, feedUrl: String = "https://x/feed", pubDate: Long? = 1_000L, title: String = "Episode $id") =
    EpisodeEntity(
        id = id, podcastFeedUrl = feedUrl, title = title, pubDate = pubDate, artworkUrl = null,
        showNotes = null, audioUrl = "https://x/$id.mp3", enclosureLengthBytes = null, enclosureType = null,
        durationSeconds = null, link = null, firstSeenAt = 1,
    )

suspend fun PodWashDatabase.seed(feedUrl: String = "https://x/feed", vararg ids: String) {
    podcasts().insert(podcast(feedUrl))
    episodes().upsert(ids.map { episode(it, feedUrl) })
}
