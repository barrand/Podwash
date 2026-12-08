package com.barrandfarm.podwash.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.barrandfarm.podwash.core.model.EpisodeKey
import com.barrandfarm.podwash.data.db.EpisodeEntity
import com.barrandfarm.podwash.data.db.PodWashDatabase
import com.barrandfarm.podwash.data.db.PodcastEntity

class FakeClock(var nowMs: Long = 1_700_000_000_000L) : Clock {
    override fun now() = nowMs
    fun advanceMinutes(minutes: Long) {
        nowMs += minutes * 60_000
    }
}

const val FEED = "https://x/feed"

fun key(id: String, feedUrl: String = FEED) = EpisodeKey(feedUrl, id)

fun inMemoryDatabase(): PodWashDatabase = Room.inMemoryDatabaseBuilder(
    ApplicationProvider.getApplicationContext<Context>(),
    PodWashDatabase::class.java,
).allowMainThreadQueries().build()

fun podcast(feedUrl: String = FEED, title: String = "Show") = PodcastEntity(
    feedUrl = feedUrl, title = title, artworkUrl = null, description = null, author = null,
    collectionId = null, subscribedAt = 1,
)

fun episode(id: String, feedUrl: String = FEED, pubDate: Long? = 1_000L, title: String = "Episode $id") =
    EpisodeEntity(
        feedUrl = feedUrl, episodeId = id, title = title, pubDate = pubDate, artworkUrl = null,
        showNotes = null, audioUrl = "https://x/$id.mp3", enclosureLengthBytes = null, enclosureType = null,
        durationSeconds = null, link = null, firstSeenAt = 1,
    )

suspend fun PodWashDatabase.seed(feedUrl: String = FEED, vararg ids: String) {
    podcasts().insert(podcast(feedUrl))
    episodes().upsert(ids.map { episode(it, feedUrl) })
}
