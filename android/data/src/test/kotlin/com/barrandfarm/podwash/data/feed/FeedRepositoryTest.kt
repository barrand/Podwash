package com.barrandfarm.podwash.data.feed

import com.barrandfarm.podwash.core.model.QueueEntry
import com.barrandfarm.podwash.core.repository.replace
import com.barrandfarm.podwash.data.FakeClock
import com.barrandfarm.podwash.data.Fixtures
import com.barrandfarm.podwash.data.db.FeedRefreshFailure
import com.barrandfarm.podwash.data.inMemoryDatabase
import com.barrandfarm.podwash.data.itunes.PodcastSearchResult
import com.barrandfarm.podwash.data.key
import com.barrandfarm.podwash.data.listening.RoomEpisodeStateRepository
import com.barrandfarm.podwash.data.listening.RoomQueueRepository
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
        fetchTimeoutMs = 2_000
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
        assertEquals((1..5).map { "fixture-ep-00$it" }, episodes.map { it.episodeId })
        assertEquals("https://fixture.podwash.tests/audio/alpha.m4a", episodes[0].audioUrl)
        val refresh = db.feedRefresh().get(sampleUrl)!!
        assertEquals("\"v1\"", refresh.etag)
        assertEquals(clock.nowMs, refresh.lastSuccessAt)
    }

    @Test
    fun `subscribing from a directory result keeps its title, artwork and id`() = runBlocking {
        fetcher.body(betaUrl, Fixtures.bytes("itunes/second_feed.xml"))
        val podcast = repo.subscribe(
            betaUrl,
            PodcastSearchResult(
                10002,
                "Fixture Popular Beta",
                betaUrl,
                "https://fixture.podwash.tests/artwork/beta.png"
            )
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
        val queue = RoomQueueRepository(db)
        state.update(key("a", sampleUrl)) { it.recordProgress(30.0, 100.0) }
        state.update(key("b", sampleUrl)) { it.copy(isPlayed = true) }
        queue.replace(listOf(QueueEntry(key("a", sampleUrl))))

        clock.advanceMinutes(16)
        fetcher.body(sampleUrl, feedXml("c" to "C", "a" to "A renamed", title = "Show 2"))
        val outcome = repo.refresh(sampleUrl)

        assertEquals(FeedRefreshResult.Refreshed, outcome.result)
        assertEquals(listOf("c"), outcome.newEpisodeIds)
        val rows = repo.observeEpisodes(sampleUrl).first().associateBy { it.episodeId }
        assertEquals(setOf("a", "b", "c"), rows.keys)
        assertEquals("A renamed", rows["a"]!!.title)
        assertEquals(1_700_000_000_000L, rows["a"]!!.firstSeenAt)
        assertEquals(30.0, state.state(key("a", sampleUrl)).positionSeconds, 0.0)
        assertTrue(state.state(key("b", sampleUrl)).isPlayed)
        assertEquals(listOf(QueueEntry(key("a", sampleUrl))), queue.entries())
        assertEquals("Show 2", db.podcasts().get(sampleUrl)!!.title)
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
        assertEquals(setOf(0, 2, 4).map { key("${urls[it]}-new", urls[it]) }.toSet(), report.newEpisodes.toSet())
    }

    @Test
    fun `two shows may use the same episode id`() = runBlocking {
        fetcher.body("https://x/one", feedXml("shared" to "One's"))
        fetcher.body("https://x/two", feedXml("shared" to "Two's"))
        repo.subscribe("https://x/one")
        repo.subscribe("https://x/two")
        assertEquals("One's", db.episodes().get("https://x/one", "shared")!!.title)
        assertEquals("Two's", db.episodes().get("https://x/two", "shared")!!.title)
    }

    @Test
    fun `slow feeds time out`() = runBlocking {
        fetcher.body(sampleUrl, feedXml("a" to "A"))
        repo.subscribe(sampleUrl)
        fetcher.responses[sampleUrl] = {
            delay(10_000)
            error("unreachable")
        }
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
    fun `unsubscribe removes the show and listener rows, keeps other feeds, and later refreshes skip it`() =
        runBlocking {
            fetcher.body(sampleUrl, feedXml("a" to "A", "b" to "B"))
            fetcher.body(betaUrl, feedXml("a" to "Other A"))
            repo.subscribe(sampleUrl)
            repo.subscribe(betaUrl)
            state.update(key("a", sampleUrl)) { it.copy(isPlayed = true) }
            state.update(key("a", betaUrl)) { it.copy(isPlayed = true) }
            RoomQueueRepository(db).replace(listOf(QueueEntry(key("a", sampleUrl)), QueueEntry(key("a", betaUrl))))

            repo.unsubscribe(sampleUrl)

            assertEquals(listOf(sampleUrl), removed)
            assertEquals(listOf(betaUrl), repo.observeSubscriptions().first().map { it.feedUrl })
            assertNull(db.episodes().get(sampleUrl, "a"))
            assertFalse(state.state(key("a", sampleUrl)).isPlayed)
            assertTrue(state.state(key("a", betaUrl)).isPlayed)
            assertEquals(listOf(QueueEntry(key("a", betaUrl))), RoomQueueRepository(db).entries())
            assertEquals(FeedRefreshResult.Skipped, repo.refresh(sampleUrl, force = true).result)
            assertFalse(repo.refreshAll(force = true).outcomes.containsKey(sampleUrl))
        }
}
