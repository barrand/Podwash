package com.barrandfarm.podwash.data.transfer

import com.barrandfarm.podwash.core.model.EpisodeKey
import com.barrandfarm.podwash.data.FakeClock
import com.barrandfarm.podwash.data.db.FeedRefreshFailure
import com.barrandfarm.podwash.data.db.QueueEntryEntity
import com.barrandfarm.podwash.data.feed.FeedRepositoryTest.FakeFetcher
import com.barrandfarm.podwash.data.feed.RoomFeedRepository
import com.barrandfarm.podwash.data.inMemoryDatabase
import com.barrandfarm.podwash.data.settings.AppSettings
import com.barrandfarm.podwash.data.settings.CleaningAction
import com.barrandfarm.podwash.data.settings.MuteOverlay
import com.barrandfarm.podwash.data.settings.SettingsRepository
import com.barrandfarm.podwash.data.settings.SkipPreset
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class TransferImporterTest {
    private val db = inMemoryDatabase()
    private val clock = FakeClock(nowMs = 1_765_400_000_000L)
    private val fetcher = FakeFetcher()
    private val feeds = RoomFeedRepository(db, fetcher, clock = clock, fetchTimeoutMs = 2_000)
    private val settings = MemorySettings()
    private val importer = TransferImporter(db, feeds, settings, clock)

    private val fixtureText = File(
        requireNotNull(System.getProperty("podwash.contracts")),
        "transfer/transfer.v1.json"
    ).readText()
    private val fixture = TransferParser.parse(fixtureText.toByteArray())
    private val expected = Json.parseToJsonElement(fixtureText).jsonObject["expected"]!!.jsonObject

    private val alpha = "https://fixture.podwash.tests/transfer/alpha"
    private val beta = "https://fixture.podwash.tests/transfer/beta"
    private val gone = "https://fixture.podwash.tests/transfer/gone"

    init {
        fetcher.body(
            alpha,
            feedXml(
                "Alpha Show",
                Item("alpha-1", "Alpha One", "Mon, 24 Nov 2025 16:00:00 +0000", "alpha-1"),
                Item("alpha-2", "Alpha Two", "Thu, 13 Nov 2025 02:13:20 +0000", "alpha-2")
            )
        )
        fetcher.body(
            beta,
            feedXml(
                "Beta Show",
                // The publisher changed this episode's GUID; the audio URL still matches.
                Item("beta-new-guid", "Beta One", "Sun, 30 Nov 2025 10:53:20 +0000", "beta-1"),
                Item("beta-2", "Beta Two", "Mon, 01 Dec 2025 14:40:00 +0000", "beta-2")
            )
        )
        // No response for `gone`: the fake fetcher fails it with a network error.
    }

    @After
    fun tearDown() = db.close()

    @Test
    fun `fixture import matches the contract goldens`() = runBlocking {
        val report = importer.import(fixture)

        assertEquals(expected.strings("subscribed"), report.subscribed)
        assertEquals(expected.strings("failedFeeds"), report.failedFeeds.keys.toList())
        assertEquals(FeedRefreshFailure.Network, report.failedFeeds[gone])
        assertEquals(expected["matchedEpisodes"]!!.jsonPrimitive.int, report.matchedEpisodes)
        assertEquals(
            mapOf(EpisodeKey(beta, "beta-old-guid") to EpisodeKey(beta, "beta-new-guid")),
            report.remapped
        )
        assertEquals(expected.strings("unmatchedEpisodes"), report.unmatchedEpisodes.map { it.episodeId })
        assertEquals(expected["historyRows"]!!.jsonPrimitive.int, report.historyImported)
        assertEquals(expected.strings("downloadRequests"), report.downloadRequests.map { it.episodeId })
        assertTrue(report.nowPlayingRestored)
        assertEquals(expected["askCloudConsent"]!!.jsonPrimitive.content.toBoolean(), report.askCloudConsent)

        val queue = db.queue().entries().map { listOf(it.episodeId, it.intent) }
        val expectedQueue = expected["queue"]!!.jsonArray.map { row -> row.jsonArray.map { it.jsonPrimitive.content } }
        assertEquals(expectedQueue, queue)
        assertEquals(listOf(0, 1, 2), db.queue().entries().map { it.sortOrder })
    }

    @Test
    fun `listener state lands on the matched episodes`() = runBlocking {
        importer.import(fixture)

        val a = db.podcasts().get(alpha)!!
        assertEquals(1_700_000_000_000L, a.subscribedAt)
        assertTrue(a.isBinge)
        assertEquals(1_765_100_000_000L, a.lastHeardAt)
        assertEquals(111L, a.collectionId)
        assertFalse(db.podcasts().get(beta)!!.cleaningEnabled)
        assertNull(db.podcasts().get(gone))

        val one = db.episodeState().get(alpha, "alpha-1")!!
        assertEquals(1234.5, one.positionSeconds, 0.0)
        assertFalse(one.isPlayed)
        assertTrue(one.explicitPreparationRequested)
        assertEquals("NotDownloaded", one.downloadKind)

        val two = db.episodeState().get(alpha, "alpha-2")!!
        assertTrue(two.isPlayed)
        assertTrue(two.dismissedFromAutoplay)

        assertEquals(60.0, db.episodeState().get(beta, "beta-new-guid")!!.positionSeconds, 0.0)
        assertNull(db.episodeState().get(beta, "beta-old-guid"))
        assertTrue(db.episodeState().get(beta, "beta-2")!!.automaticPreparationSuppressed)

        val history = db.history()
        assertEquals(1_765_000_000_000L, history.get(alpha, "alpha-2")!!.completedAt)
        assertNull(history.get(beta, "beta-0")!!.completedAt)
        // History of an unsubscribed show is kept as is.
        assertEquals(
            "Old Show Finale",
            history.get("https://fixture.podwash.tests/transfer/unsubscribed", "old-1")!!.episodeTitle
        )

        assertEquals(EpisodeKey(alpha, "alpha-1"), db.session().get()!!.let { EpisodeKey(it.feedUrl, it.episodeId) })
    }

    @Test
    fun `settings map and consent is never granted`() = runBlocking {
        importer.import(fixture)
        val s = settings.current()
        assertEquals(setOf("dWord", "fWord", "godsName"), s.enabledWordCategories)
        assertEquals(listOf("heck", "gosh"), s.customWords)
        assertEquals(CleaningAction.Skip, s.cleaningAction)
        assertTrue(s.unrelatedContentEnabled)
        assertEquals(CleaningAction.Mute, s.unrelatedContentAction)
        assertEquals(SkipPreset.More, s.skipPreset)
        assertEquals(MuteOverlay.Quack, s.muteOverlay)
        assertEquals(1.5f, s.defaultPlaybackSpeed)
        assertFalse(s.smartAutoplayEnabled)
        assertFalse(s.cloudConsentGranted)
        assertFalse(s.cloudProcessingEnabled)
        // Android-only settings keep their defaults.
        assertTrue(s.autoDownloadRequiresWifi)
    }

    @Test
    fun `importing twice changes nothing`() = runBlocking {
        importer.import(fixture)
        val first = snapshot()
        val again = importer.import(fixture)
        assertEquals(first, snapshot())
        assertEquals(0, again.queued)
    }

    @Test
    fun `an existing queue is kept and imported entries are appended`() = runBlocking {
        importer.import(fixture.copy(queue = emptyList(), nowPlaying = null))
        db.queue().insertAll(listOf(QueueEntryEntity(beta, "beta-2", 0, "PLAY")))
        importer.import(fixture)
        assertEquals(
            listOf("beta-2", "alpha-1", "beta-new-guid", "alpha-2"),
            db.queue().entries().map { it.episodeId }
        )
    }

    @Test
    fun `retrying a failed feed imports only that feed`() = runBlocking {
        val first = importer.import(fixture)
        assertEquals(setOf(gone), first.failedFeeds.keys)

        fetcher.body(
            gone,
            feedXml("Gone Show", Item("gone-1", "Gone One", "Mon, 24 Nov 2025 16:00:00 +0000", "gone-1"))
        )
        db.episodeState().upsert(db.episodeState().get(alpha, "alpha-1")!!.copy(positionSeconds = 1500.0))

        val retry = importer.import(fixture, onlyFeeds = first.failedFeeds.keys)
        assertEquals(listOf(gone), retry.subscribed)
        assertTrue(retry.failedFeeds.isEmpty())
        assertEquals(42.0, db.episodeState().get(gone, "gone-1")!!.positionSeconds, 0.0)
        assertEquals(listOf(EpisodeKey(gone, "gone-1")), retry.downloadRequests)
        // Progress made since the first import is not overwritten.
        assertEquals(1500.0, db.episodeState().get(alpha, "alpha-1")!!.positionSeconds, 0.0)
    }

    @Test
    fun `unknown keys and categories are ignored`() {
        val file = TransferParser.parse(
            """{"format":"podwash.transfer","version":1,"futureSection":{"a":1},
               "settings":{"enabledWordCategories":["fWord","futureCategory"],"skipPreset":"extreme"}}""".toByteArray()
        )
        runBlocking {
            val report = importer.import(file)
            assertTrue(report.subscribed.isEmpty())
            assertEquals(setOf("fWord"), settings.current().enabledWordCategories)
            assertEquals(SkipPreset.Obvious, settings.current().skipPreset)
            assertFalse(report.askCloudConsent)
        }
    }

    @Test
    fun `other files and newer versions are rejected`() {
        for (text in listOf(
            "not json",
            """{"format":"other","version":1}""",
            """{"format":"podwash.transfer","version":2}"""
        )) {
            try {
                TransferParser.parse(text.toByteArray())
                fail("accepted $text")
            } catch (_: TransferFormatException) {
            }
        }
    }

    @Test
    fun `preview counts the file`() {
        val p = fixture.preview()
        assertEquals(3, p.shows)
        assertEquals(4, p.queued)
        assertEquals(3, p.historyEntries)
        assertTrue(p.hasSettings)
    }

    @Test
    fun `sending from android reads back the imported library`() = runBlocking {
        importer.import(fixture)
        val sent = TransferExporter(db, settings, "1.0 (test)", clock).export()

        assertEquals("android", sent.source?.platform)
        assertEquals(clock.now(), sent.exportedAt)
        assertEquals(setOf(alpha, beta), sent.podcasts.map { it.feedUrl }.toSet())
        val a = sent.podcasts.first { it.feedUrl == alpha }
        assertEquals(1_700_000_000_000L, a.subscribedAt)
        assertTrue(a.isBinge)
        assertEquals(111L, a.collectionId)
        assertNull("Android has no per-show ad toggle to send", a.unrelatedContentEnabled)
        assertFalse(sent.podcasts.first { it.feedUrl == beta }.cleaningEnabled)

        val episodes = sent.episodes.associateBy { it.episodeId }
        assertEquals(1234.5, episodes.getValue("alpha-1").positionSeconds, 0.0)
        assertEquals("explicit", episodes.getValue("alpha-1").preparation)
        assertTrue(episodes.getValue("alpha-2").isPlayed)
        assertTrue(episodes.getValue("alpha-2").dismissedFromAutoplay)
        assertEquals(60.0, episodes.getValue("beta-new-guid").positionSeconds, 0.0)
        assertEquals("suppressed", episodes.getValue("beta-2").preparation)
        assertEquals(
            "https://fixture.podwash.tests/audio/beta-1.mp3",
            episodes.getValue("beta-new-guid").match?.audioUrl
        )

        val expectedQueue = expected["queue"]!!.jsonArray.map { row ->
            row.jsonArray.map { it.jsonPrimitive.content }.let { (id, intent) -> listOf(id, intent.lowercase()) }
        }
        assertEquals(expectedQueue, sent.queue.map { listOf(it.episodeId, it.intent) })
        assertEquals(expected["historyRows"]!!.jsonPrimitive.int, sent.history.size)
        assertEquals(TransferEpisodeRef(alpha, "alpha-1"), sent.nowPlaying)

        val s = sent.settings!!
        assertEquals(listOf("dWord", "fWord", "godsName"), s.enabledWordCategories)
        assertEquals(listOf("heck", "gosh"), s.customWords)
        assertEquals("skip", s.cleaningAction)
        assertEquals("mute", s.unrelatedContentAction)
        assertEquals("more", s.skipPreset)
        assertEquals("quack", s.muteOverlay)
        assertEquals(1.5f, s.defaultPlaybackSpeed)
        assertFalse(s.cloudProcessingWanted)
    }

    @Test
    fun `an android transfer imports into another android phone`() = runBlocking {
        importer.import(fixture)
        val wire = TransferCodec.encode(TransferExporter(db, settings, "1.0 (test)", clock).export())

        val otherDb = inMemoryDatabase()
        try {
            val otherFeeds = RoomFeedRepository(otherDb, fetcher, clock = clock, fetchTimeoutMs = 2_000)
            val report = TransferImporter(
                otherDb,
                otherFeeds,
                MemorySettings(),
                clock
            ).import(TransferCodec.decode(wire))
            assertEquals(listOf(alpha, beta), report.subscribed.sorted())
            assertTrue(report.failedFeeds.isEmpty())
            assertTrue(report.unmatchedEpisodes.isEmpty())
            assertEquals(
                db.queue().entries().map { listOf(it.episodeId, it.intent) },
                otherDb.queue().entries().map { listOf(it.episodeId, it.intent) }
            )
            assertEquals(1234.5, otherDb.episodeState().get(alpha, "alpha-1")!!.positionSeconds, 0.0)
            assertEquals(60.0, otherDb.episodeState().get(beta, "beta-new-guid")!!.positionSeconds, 0.0)
            assertEquals(3, otherDb.history().observeAll().first().size)
        } finally {
            otherDb.close()
        }
    }

    private suspend fun snapshot() = listOf(
        db.podcasts().getAll(),
        db.episodeState().observeAll().first().sortedBy { it.feedUrl + it.episodeId }.map { it.copy(updatedAt = 0) },
        db.queue().entries(),
        db.history().observeAll().first().sortedBy { it.feedUrl + it.episodeId },
        db.session().get(),
        settings.current()
    )

    private fun JsonObject.strings(name: String) = this[name]!!.jsonArray.map { it.jsonPrimitive.content }

    private data class Item(val guid: String, val title: String, val pubDate: String, val audio: String)

    private fun feedXml(title: String, vararg items: Item) = buildString {
        append("<rss version=\"2.0\"><channel><title>$title</title>")
        for (i in items) {
            append("<item><title>${i.title}</title><guid>${i.guid}</guid><pubDate>${i.pubDate}</pubDate>")
            append(
                "<enclosure url=\"https://fixture.podwash.tests/audio/${i.audio}.mp3\" length=\"10\" type=\"audio/mpeg\"/></item>"
            )
        }
        append("</channel></rss>")
    }.toByteArray()

    private class MemorySettings : SettingsRepository {
        private val state = MutableStateFlow(AppSettings())
        override val settings = state
        override suspend fun current() = state.value
        override suspend fun update(transform: (AppSettings) -> AppSettings) = transform(state.value).also {
            state.value =
                it
        }
        override suspend fun addCustomWord(word: String) = update { it.copy(customWords = it.customWords + word) }
        override suspend fun removeCustomWord(word: String) = update { s -> s.copy(customWords = s.customWords - word) }
    }
}
