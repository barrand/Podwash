package com.barrandfarm.podwash.data.feed

import com.barrandfarm.podwash.data.FakeClock
import com.barrandfarm.podwash.data.Fixtures
import com.barrandfarm.podwash.data.RoomEpisodeStateRepository
import com.barrandfarm.podwash.data.RoomQueueRepository
import com.barrandfarm.podwash.data.db.FeedRefreshFailure
import com.barrandfarm.podwash.data.inMemoryDatabase
import com.barrandfarm.podwash.data.itunes.PodcastSearchResult
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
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
class FeedRepositoryTest {
    private val db = inMemoryDatabase()
    private val clock = FakeClock()
    private val fetcher = FakeFetcher()
    private val removed = mutableListOf<String>()
    private val repo = RoomFeedRepository(
        db = db,
        fetcher = fetcher,
        clock = clock,
        removalListener = { removed += it },
        fetchTimeoutMs = 2_000,
    )
    private val state = RoomEpisodeStateRepository(db, clock)

    private val sampleUrl = "https://fixture.podwash.tests/sample-feed"
    private val betaUrl = "https://fixture.podwash.tests/feeds/popular-beta"

    @After
    fun tearDown() = db.close()

    class FakeFetcher : FeedFetcher {
        val responses = HashMap<String, suspend (FeedValidators?) -> FeedFetchResult>()
        val calls = HashMap<String, AtomicInteger>()
        val seenValidators = HashMap<String, FeedValidators?>()

        fun body(url: String, xml: ByteArray, etag: String? = null) {
            responses[url] = { FeedFetchResult.Modified(xml, FeedValidators(etag, null)) }
        }

        override suspend fun fetch(feedUrl: String, validators: FeedValidators?): FeedFetchResult {
            calls.getOrPut(feedUrl) { AtomicInteger() }.incrementAndGet()
            seenValidators[feedUrl] = validators
            return (responses[feedUrl] ?: throw FeedNetworkException("no route")).invoke(validators)
        }

        fun count(url: String) = calls[url]?.get() ?: 0
    }

    private fun feedXml(vararg items: Pair<String, String>, title: String = "Show") = buildString {
        append("<rss version=\"2.0\"><channel><title>$title</title>")
        for ((guid, itemTitle) in items) {
            append("<item><title>$itemTitle</title><guid>$guid</guid>")
            append("<pubDate>Wed, 15 Jan 2026 08:00:00 +0000</pubDate>")
            append("<enclosure url=\"https://x/$guid.mp3\" length=\"10\" type=\"audio/mpeg\"/></item>")
        }
        append("</channel></rss>")
    }.toByteArray()

    @Test
    fun `subscribe stores the show and its episodes`() = runBlocking {
        fetcher.body(sampleUrl, Fixtures.bytes("feeds/sample_feed.xml"), etag = "\"v1\"")
        val podcast = repo.subscribe(sampleUrl)
        assertEquals("PodWash Fixture Feed", podcast.title)
        assertEquals(clock.nowMs, podcast.subscribedAt)
        val episodes = repo.observeEpisodes(sampleUrl).first()
        assertEquals((1..5).map { "fixture-ep-00$it" }, episodes.map { it.episode.id })
        assertEquals("https://fixture.podwash.tests/audio/alpha.m4a", episodes[0].episode.audioUrl)
        val refresh = db.feedRefresh().get(sampleUrl)!!
        assertEquals("\"v1\"", refresh.etag)
        assertEquals(clock.nowMs, refresh.lastSuccessAt)
    }

    @Test
    fun `subscribing from a directory result keeps its title, artwork and id`() = runBlocking {
        fetcher.body(betaUrl, Fixtures.bytes("itunes/second_feed.xml"))
        val podcast = repo.subscribe(
            betaUrl,
            PodcastSearchResult(10002, "Fixture Popular Beta", betaUrl, "https://fixture.podwash.tests/artwork/beta.png"),
        )
        assertEquals("Fixture Popular Beta", podcast.title)
        assertEquals("https://fixture.podwash.tests/artwork/beta.png", podcast.artworkUrl)
        assertEquals(10002L, podcast.collectionId)
        clock.advanceMinutes(20)
        repo.refresh(betaUrl)
        assertEquals("Fixture Popular Beta Feed", db.podcasts().get(betaUrl)!!.title)
    }

    @Test
    fun `failed subscribe stores nothing`() = runBlocking {
        assertSubscribeFails(FeedRefreshFailure.Network)
        fetcher.body(sampleUrl, "<html>nope".toByteArray())
        assertSubscribeFails(FeedRefreshFailure.MalformedFeed)
        assertTrue(repo.observeSubscriptions().first().isEmpty())
    }

    private suspend fun assertSubscribeFails(expected: FeedRefreshFailure) {
        try {
            repo.subscribe(sampleUrl)
            fail("expected $expected")
        } catch (e: SubscribeException) {
            assertEquals(expected, e.failure)
        }
    }

    @Test
    fun `refresh merges new episodes and keeps progress and omitted episodes`() = runBlocking {
        fetcher.body(sampleUrl, feedXml("a" to "A", "b" to "B"))
        repo.subscribe(sampleUrl)
        state.savePosition("a", 30_000)
        state.setPlayed("b", true)
        RoomQueueRepository(db, clock).add("a")

        clock.advanceMinutes(16)
        fetcher.body(sampleUrl, feedXml("c" to "C", "a" to "A renamed", title = "Show 2"))
        val outcome = repo.refresh(sampleUrl)

        assertEquals(FeedRefreshResult.Refreshed, outcome.result)
        assertEquals(listOf("c"), outcome.newEpisodeIds)
        val rows = repo.observeEpisodes(sampleUrl).first().associateBy { it.episode.id }
        assertEquals(setOf("a", "b", "c"), rows.keys)
        assertEquals("A renamed", rows["a"]!!.episode.title)
        assertEquals(30_000L, rows["a"]!!.state!!.positionMs)
        assertTrue(rows["b"]!!.state!!.played)
        assertEquals(listOf("a"), RoomQueueRepository(db, clock).episodeIds())
        assertEquals("Show 2", db.podcasts().get(sampleUrl)!!.title)
        assertEquals(1L * 1_700_000_000_000L, rows["a"]!!.episode.firstSeenAt)
    }

    @Test
    fun `fresh feeds are skipped unless forced`() = runBlocking {
        fetcher.body(sampleUrl, feedXml("a" to "A"))
        repo.subscribe(sampleUrl)
        clock.advanceMinutes(14)
        assertEquals(FeedRefreshResult.Skipped, repo.refresh(sampleUrl).result)
        assertEquals(1, fetcher.count(sampleUrl))
        assertEquals(FeedRefreshResult.Refreshed, repo.refresh(sampleUrl, force = true).result)
        assertEquals(2, fetcher.count(sampleUrl))
    }

    @Test
    fun `validators are sent and a 304 counts as success`() = runBlocking {
        fetcher.body(sampleUrl, feedXml("a" to "A"), etag = "\"v1\"")
        repo.subscribe(sampleUrl)
        fetcher.responses[sampleUrl] = { FeedFetchResult.NotModified(FeedValidators()) }
        clock.advanceMinutes(16)
        assertEquals(FeedRefreshResult.NotModified, repo.refresh(sampleUrl).result)
        assertEquals("\"v1\"", fetcher.seenValidators[sampleUrl]!!.etag)
        val refresh = db.feedRefresh().get(sampleUrl)!!
        assertEquals("\"v1\"", refresh.etag)
        assertEquals(clock.nowMs, refresh.lastSuccessAt)
    }

    @Test
    fun `failures back off 15 minutes, 1 hour, then 6 hours and success resets`() = runBlocking {
        fetcher.body(sampleUrl, feedXml("a" to "A"))
        repo.subscribe(sampleUrl)
        fetcher.responses[sampleUrl] = { throw FeedNetworkException("down") }
        val expected = listOf(15L, 60L, 360L, 360L)
        clock.advanceMinutes(16)
        for (minutes in expected) {
            val outcome = repo.refresh(sampleUrl)
            assertEquals(FeedRefreshResult.Failed, outcome.result)
            assertEquals(FeedRefreshFailure.Network, outcome.failure)
            val s = db.feedRefresh().get(sampleUrl)!!
            assertEquals(clock.nowMs + minutes * 60_000, s.retryAfter)
            assertEquals("Network", s.failureCategory)
            clock.advanceMinutes(minutes - 1)
            assertEquals(FeedRefreshResult.Skipped, repo.refresh(sampleUrl).result)
            clock.advanceMinutes(1)
        }
        fetcher.body(sampleUrl, feedXml("a" to "A"))
        assertEquals(FeedRefreshResult.Refreshed, repo.refresh(sampleUrl).result)
        val s = db.feedRefresh().get(sampleUrl)!!
        assertEquals(0, s.consecutiveFailures)
        assertNull(s.retryAfter)
        assertNull(s.failureCategory)
    }

    @Test
    fun `one failing feed does not stop the others`() = runBlocking {
        val urls = (1..5).map { "https://x/feed$it" }
        urls.forEach { url -> fetcher.body(url, feedXml("$url-ep" to "E")) }
        urls.forEach { repo.subscribe(it) }
        clock.advanceMinutes(16)
        urls.forEach { url -> fetcher.body(url, feedXml("$url-ep" to "E", "$url-new" to "N")) }
        fetcher.responses[urls[1]] = { throw IOException("reset") }
        fetcher.body(urls[3], "garbage".toByteArray())

        val report = repo.refreshAll()

        assertEquals(3, report.count(FeedRefreshResult.Refreshed))
        assertEquals(2, report.count(FeedRefreshResult.Failed))
        assertEquals(FeedRefreshFailure.Network, report.outcomes[urls[1]]!!.failure)
        assertEquals(FeedRefreshFailure.MalformedFeed, report.outcomes[urls[3]]!!.failure)
        assertEquals(setOf(0, 2, 4).map { "${urls[it]}-new" }.toSet(), report.newEpisodeIds.toSet())
    }

    @Test
    fun `an episode id owned by another show fails only that feed`() = runBlocking {
        fetcher.body("https://x/one", feedXml("shared" to "S"))
        fetcher.body("https://x/two", feedXml("own" to "O"))
        repo.subscribe("https://x/one")
        repo.subscribe("https://x/two")
        clock.advanceMinutes(16)
        fetcher.body("https://x/two", feedXml("own" to "O", "shared" to "Stolen"))
        val outcome = repo.refresh("https://x/two")
        assertEquals(FeedRefreshFailure.IdentityCollision, outcome.failure)
        assertEquals("S", db.episodes().get("shared")!!.title)
        assertEquals("https://x/one", db.episodes().get("shared")!!.podcastFeedUrl)
    }

    @Test
    fun `slow feeds time out`() = runBlocking {
        fetcher.body(sampleUrl, feedXml("a" to "A"))
        repo.subscribe(sampleUrl)
        fetcher.responses[sampleUrl] = { delay(10_000); error("unreachable") }
        val outcome = repo.refresh(sampleUrl, force = true)
        assertEquals(FeedRefreshFailure.Timeout, outcome.failure)
    }

    @Test
    fun `concurrent refreshes of one feed share a request`() = runBlocking {
        fetcher.body(sampleUrl, feedXml("a" to "A"))
        repo.subscribe(sampleUrl)
        val gate = CompletableDeferred<Unit>()
        fetcher.responses[sampleUrl] = {
            gate.await()
            FeedFetchResult.Modified(feedXml("a" to "A", "b" to "B"), FeedValidators())
        }
        val calls = (1..3).map { async { repo.refresh(sampleUrl, force = true) } }
        delay(200)
        gate.complete(Unit)
        val outcomes = calls.awaitAll()
        assertEquals(2, fetcher.count(sampleUrl))
        assertTrue(outcomes.all { it.result == FeedRefreshResult.Refreshed && it.newEpisodeIds == listOf("b") })
    }

    @Test
    fun `unsubscribe removes the show, tells downloads, and later refreshes skip it`() = runBlocking {
        fetcher.body(sampleUrl, feedXml("a" to "A", "b" to "B"))
        repo.subscribe(sampleUrl)
        repo.unsubscribe(sampleUrl)
        assertEquals(setOf("a", "b"), removed.toSet())
        assertTrue(repo.observeSubscriptions().first().isEmpty())
        assertNull(db.episodes().get("a"))
        assertEquals(FeedRefreshResult.Skipped, repo.refresh(sampleUrl, force = true).result)
        assertFalse(repo.refreshAll(force = true).outcomes.containsKey(sampleUrl))
    }
}
