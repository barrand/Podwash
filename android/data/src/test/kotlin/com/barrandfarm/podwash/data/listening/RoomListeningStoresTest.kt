package com.barrandfarm.podwash.data.listening

import com.barrandfarm.podwash.core.model.CloudFailureCategory
import com.barrandfarm.podwash.core.model.DownloadState
import com.barrandfarm.podwash.core.model.Episode
import com.barrandfarm.podwash.core.model.EpisodeState
import com.barrandfarm.podwash.core.model.HistoryEntry
import com.barrandfarm.podwash.core.model.ListeningSettings
import com.barrandfarm.podwash.core.model.NowPlayingSession
import com.barrandfarm.podwash.core.model.Podcast
import com.barrandfarm.podwash.core.model.PreparationFailureReason
import com.barrandfarm.podwash.core.model.PreparationState
import com.barrandfarm.podwash.core.model.QueueEntry
import com.barrandfarm.podwash.core.model.QueueIntent
import com.barrandfarm.podwash.core.repository.replace
import com.barrandfarm.podwash.data.FEED
import com.barrandfarm.podwash.data.FakeClock
import com.barrandfarm.podwash.data.inMemoryDatabase
import com.barrandfarm.podwash.data.key
import com.barrandfarm.podwash.data.settings.DataStoreSettingsRepository
import java.io.File
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class RoomListeningStoresTest {
    @get:Rule val temp = TemporaryFolder()
    private val db = inMemoryDatabase()
    private val clock = FakeClock()
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val settings = DataStoreSettingsRepository.create(scope) { File(temp.root, "s.preferences_pb") }
    private val stores = roomListeningStores(db, settings, clock)

    @After
    fun tearDown() {
        scope.cancel()
        db.close()
    }

    private val show = Podcast(feedUrl = FEED, title = "Show", artworkUrl = "https://x/a.png", isBinge = true)
    private fun ep(id: String, at: Long = 1_000) =
        Episode(key(id), "Ep $id", Instant.ofEpochMilli(at), audioUrl = "https://x/$id.mp3", durationSeconds = 61.5)

    @Test
    fun `podcasts and episodes round trip and merge keeps omitted episodes`() = runBlocking<Unit> {
        stores.podcasts.upsertPodcast(show)
        stores.podcasts.mergeEpisodes(FEED, listOf(ep("a"), ep("b")))
        stores.podcasts.mergeEpisodes(FEED, listOf(ep("a").copy(title = "Renamed")))
        assertEquals(listOf(show), stores.podcasts.observePodcasts().first())
        assertEquals(setOf("Renamed", "Ep b"), stores.podcasts.observeEpisodes(FEED).first().map { it.title }.toSet())
        assertEquals(ep("b"), stores.podcasts.episode(key("b")))
        assertEquals(2, stores.podcasts.observeAllEpisodes().first().size)
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { stores.podcasts.mergeEpisodes(FEED, listOf(ep("c").copy(key = key("c", "https://other")))) }
        }
    }

    @Test
    fun `upsertPodcast keeps episodes and data-only columns`() = runBlocking {
        stores.podcasts.upsertPodcast(show)
        stores.podcasts.mergeEpisodes(FEED, listOf(ep("a")))
        val subscribedAt = db.podcasts().get(FEED)!!.subscribedAt
        clock.advanceMinutes(5)
        stores.podcasts.upsertPodcast(show.copy(title = "New"))
        val heard = Instant.ofEpochMilli(5_000)
        val updated = stores.podcasts.updatePodcast(FEED) { it.copy(lastHeardAt = heard, cleaningEnabled = false) }
        assertEquals(
            Podcast(FEED, "New", "https://x/a.png", isBinge = true, lastHeardAt = heard, cleaningEnabled = false),
            updated
        )
        assertEquals(subscribedAt, db.podcasts().get(FEED)!!.subscribedAt)
        assertEquals(1, stores.podcasts.observeEpisodes(FEED).first().size)
        assertNull(stores.podcasts.updatePodcast("https://missing") { it })
    }

    @Test
    fun `removePodcast removes the catalog but not state or history`() = runBlocking {
        stores.podcasts.upsertPodcast(show)
        stores.podcasts.mergeEpisodes(FEED, listOf(ep("a")))
        stores.states.update(key("a")) { it.recordProgress(10.0, 100.0) }
        stores.history.update(key("a")) { HistoryEntry(key("a"), "Ep a", "Show", Instant.EPOCH) }
        stores.podcasts.removePodcast(FEED)
        assertNull(stores.podcasts.podcast(FEED))
        assertNull(stores.podcasts.episode(key("a")))
        assertEquals(10.0, stores.states.state(key("a")).positionSeconds, 0.0)
        assertEquals("Ep a", stores.history.entry(key("a"))!!.episodeTitle)
        stores.states.deleteFeed(FEED)
        assertEquals(EpisodeState.initial(key("a")), stores.states.state(key("a")))
    }

    @Test
    fun `every episode state shape round trips`() = runBlocking {
        val k = key("a")
        val shapes = listOf(
            EpisodeState(
                k, 12.5, 100.0, isPlayed = true, dismissedFromAutoplay = true,
                download = DownloadState.Downloading(0.25), preparation = PreparationState.Queued,
                explicitPreparationRequested = true, automaticPreparationSuppressed = true
            ),
            EpisodeState(k, download = DownloadState.Downloading(null), preparation = PreparationState.Preparing),
            EpisodeState(k, download = DownloadState.Downloaded, preparation = PreparationState.CheckingAds),
            EpisodeState(k, download = DownloadState.Failed("http_404"), preparation = PreparationState.Ready),
            EpisodeState(
                k,
                download = DownloadState.Failed(null),
                preparation = PreparationState.AdCheckDelayed(Instant.ofEpochMilli(99))
            ),
            EpisodeState(k, preparation = PreparationState.AdCheckDelayed(null)),
            EpisodeState(
                k,
                preparation = PreparationState.NeedsAttention(PreparationFailureReason.NoDownloadableAudio)
            ),
            EpisodeState(k, preparation = PreparationState.NeedsAttention(PreparationFailureReason.DownloadFailed)),
            EpisodeState(
                k,
                preparation = PreparationState.NeedsAttention(PreparationFailureReason.LocalPreparationFailed)
            )
        ) + CloudFailureCategory.entries.map {
            EpisodeState(k, preparation = PreparationState.NeedsAttention(PreparationFailureReason.Cloud(it)))
        }
        for (shape in shapes) {
            stores.states.update(k) { shape }
            assertEquals(shape, stores.states.state(k))
            assertEquals(shape, stores.states.observeState(k).first())
        }
        assertEquals(mapOf(k to shapes.last()), stores.states.observeStates().first())
    }

    @Test
    fun `missing state reads as initial and the key cannot change`() = runBlocking<Unit> {
        assertEquals(EpisodeState.initial(key("z")), stores.states.state(key("z")))
        assertEquals(EpisodeState.initial(key("z")), stores.states.observeState(key("z")).first())
        assertTrue(stores.states.observeStates().first().isEmpty())
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { stores.states.update(key("z")) { it.copy(key = key("y")) } }
        }
    }

    @Test
    fun `concurrent state updates do not lose writes`() = runBlocking {
        val k = key("counter")
        (1..40).map {
            async(Dispatchers.IO) { stores.states.update(k) { it.copy(positionSeconds = it.positionSeconds + 1) } }
        }
            .awaitAll()
        assertEquals(40.0, stores.states.state(k).positionSeconds, 0.0)
    }

    @Test
    fun `queue stores exactly the ordered list with intents`() = runBlocking {
        val list =
            listOf(QueueEntry(key("b")), QueueEntry(key("a"), QueueIntent.REPLAY), QueueEntry(key("a", "https://y")))
        assertEquals(list, stores.queue.replace(list))
        assertEquals(list, stores.queue.entries())
        assertEquals(list, stores.queue.observeQueue().first())
        assertEquals(list.drop(1), stores.queue.update { it.drop(1) })
        assertEquals(list.drop(1), stores.queue.entries())
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { stores.queue.update { it + it } }
        }
        assertEquals(list.drop(1), stores.queue.entries())
    }

    @Test
    fun `history upserts per key and null deletes`() = runBlocking {
        val k = key("a")
        val entry =
            HistoryEntry(k, "Ep", "Show", Instant.ofEpochMilli(7), "https://x/a.mp3", Instant.ofEpochMilli(9), "run-1")
        assertEquals(
            entry,
            stores.history.update(k) {
                assertNull(it)
                entry
            }
        )
        assertEquals(entry.copy(completedAt = null), stores.history.update(k) { it!!.copy(completedAt = null) })
        assertEquals(listOf(entry.copy(completedAt = null)), stores.history.observeEntries().first())
        assertNull(stores.history.update(k) { null })
        assertNull(stores.history.entry(k))
    }

    @Test
    fun `session is a single row that can be cleared`() = runBlocking {
        assertNull(stores.session.session())
        stores.session.set(NowPlayingSession(key("a"), "run-1", isReplay = true))
        stores.session.set(NowPlayingSession(key("b")))
        assertEquals(NowPlayingSession(key("b")), stores.session.observeSession().first())
        stores.session.set(null)
        assertNull(stores.session.session())
    }

    @Test
    fun `listening settings live in the app settings`() = runBlocking {
        assertEquals(ListeningSettings(), stores.settings.settings())
        stores.settings.update { it.copy(smartAutoplayEnabled = false, automaticPreparationEnabled = false) }
        val app = settings.current()
        assertFalse(app.smartAutoplayEnabled)
        assertFalse(app.autoDownloadEnabled)
        assertEquals(ListeningSettings(false, false), stores.settings.observeSettings().first())
    }

    @Test
    fun `transactions roll back every write together and nest`() = runBlocking {
        try {
            stores.transactions.inTransaction {
                stores.states.update(key("a")) { it.copy(isPlayed = true) }
                stores.transactions.inTransaction { stores.queue.replace(listOf(QueueEntry(key("a")))) }
                error("boom")
            }
        } catch (_: IllegalStateException) {
        }
        assertFalse(stores.states.state(key("a")).isPlayed)
        assertTrue(stores.queue.entries().isEmpty())
        stores.transactions.inTransaction {
            stores.transactions.inTransaction { stores.session.set(NowPlayingSession(key("a"))) }
        }
        assertEquals(key("a"), stores.session.session()!!.key)
    }
}
