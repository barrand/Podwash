package com.barrandfarm.podwash.data.feed

import androidx.room.withTransaction
import com.barrandfarm.podwash.core.model.EpisodeKey
import com.barrandfarm.podwash.data.Clock
import com.barrandfarm.podwash.data.db.EpisodeEntity
import com.barrandfarm.podwash.data.db.FeedRefreshFailure
import com.barrandfarm.podwash.data.db.FeedRefreshStateEntity
import com.barrandfarm.podwash.data.db.PodWashDatabase
import com.barrandfarm.podwash.data.db.PodcastEntity
import com.barrandfarm.podwash.data.itunes.PodcastSearchResult
import com.barrandfarm.podwash.data.rss.FeedParseException
import com.barrandfarm.podwash.data.rss.ParsedFeed
import com.barrandfarm.podwash.data.rss.RssParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout

enum class FeedRefreshResult { Refreshed, NotModified, Skipped, Failed }

data class FeedRefreshOutcome(
    val result: FeedRefreshResult,
    val newEpisodeIds: List<String> = emptyList(),
    val failure: FeedRefreshFailure? = null,
)

data class FeedRefreshReport(val outcomes: Map<String, FeedRefreshOutcome>) {
    val newEpisodes: List<EpisodeKey>
        get() = outcomes.flatMap { (feedUrl, outcome) -> outcome.newEpisodeIds.map { EpisodeKey(feedUrl, it) } }
    fun count(result: FeedRefreshResult) = outcomes.values.count { it.result == result }
}

/** Subscribing failed; nothing was stored. */
class SubscribeException(val failure: FeedRefreshFailure, cause: Throwable? = null) :
    Exception(failure.name, cause)

interface FeedRepository {
    fun observeSubscriptions(): Flow<List<PodcastEntity>>
    /** Newest first; undated items by when they were first seen. */
    fun observeEpisodes(feedUrl: String): Flow<List<EpisodeEntity>>

    /** Fetches, parses and stores a show. Subscribing again refreshes it. */
    suspend fun subscribe(feedUrl: String, from: PodcastSearchResult? = null): PodcastEntity

    /**
     * Removes the show, its episodes, their listener state, queue entries,
     * analysis records and downloaded files. History is kept.
     */
    suspend fun unsubscribe(feedUrl: String)

    suspend fun refresh(feedUrl: String, force: Boolean = false): FeedRefreshOutcome

    /** Refreshes every subscription; one failing feed never stops the others. */
    suspend fun refreshAll(force: Boolean = false): FeedRefreshReport
}

/** Told before a show is removed, to cancel its downloads and delete their files. */
fun interface FeedRemovalListener {
    suspend fun onFeedRemoved(feedUrl: String)
}

/**
 * Feed refresh with the iOS rules (`FeedRefreshCoordinator`, automatic refresh
 * plan): a feed validated in the last 15 minutes is skipped; failures back off
 * 15 min, 1 h, then 6 h; validators make unchanged feeds a 304; concurrent
 * calls for one feed share one request; at most [maxConcurrentFeeds] feeds are
 * fetched at once. A merge never deletes an episode the publisher omitted and
 * never touches listening state, which lives in its own table. Episodes are
 * keyed by (feed URL, episode id), so two shows may reuse a guid.
 */
class RoomFeedRepository(
    private val db: PodWashDatabase,
    private val fetcher: FeedFetcher,
    private val parser: RssParser = RssParser(),
    private val clock: Clock = Clock.System,
    private val removalListener: FeedRemovalListener = FeedRemovalListener { },
    private val maxConcurrentFeeds: Int = 3,
    private val fetchTimeoutMs: Long = 30_000,
) : FeedRepository {
    private val podcasts = db.podcasts()
    private val episodes = db.episodes()
    private val refreshState = db.feedRefresh()
    private val inFlightLock = Mutex()
    private val inFlight = HashMap<String, CompletableDeferred<FeedRefreshOutcome>>()

    override fun observeSubscriptions() = podcasts.observeAll()
    override fun observeEpisodes(feedUrl: String) = episodes.observeForPodcast(feedUrl)

    override suspend fun subscribe(feedUrl: String, from: PodcastSearchResult?): PodcastEntity {
        val fetched = try {
            withTimeout(fetchTimeoutMs) { fetcher.fetch(feedUrl, null) }
        } catch (e: TimeoutCancellationException) {
            throw SubscribeException(FeedRefreshFailure.Timeout, e)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw SubscribeException(FeedRefreshFailure.Network, e)
        }
        val modified = fetched as? FeedFetchResult.Modified
            ?: throw SubscribeException(FeedRefreshFailure.Network)
        val feed = try {
            parser.parse(modified.body)
        } catch (e: FeedParseException) {
            throw SubscribeException(FeedRefreshFailure.MalformedFeed, e)
        }
        val now = clock.now()
        db.withTransaction {
            if (podcasts.get(feedUrl) == null) {
                podcasts.insert(
                    PodcastEntity(
                        feedUrl = feedUrl,
                        title = from?.title?.takeIf { it.isNotBlank() } ?: feed.title,
                        artworkUrl = from?.artworkUrl ?: feed.artworkUrl,
                        description = feed.description,
                        author = feed.author ?: from?.author,
                        collectionId = from?.collectionId,
                        subscribedAt = now,
                    ),
                )
                merge(feedUrl, feed, now, keepTitle = from?.title != null)
            } else {
                merge(feedUrl, feed, now, keepTitle = false)
            }
            recordSuccess(feedUrl, modified.validators, now)
        }
        return podcasts.get(feedUrl)!!
    }

    override suspend fun unsubscribe(feedUrl: String) {
        removalListener.onFeedRemoved(feedUrl)
        db.withTransaction {
            db.episodeState().deleteFeed(feedUrl)
            db.queue().deleteFeed(feedUrl)
            db.analysisJobs().deleteFeed(feedUrl)
            podcasts.delete(feedUrl) // cascades to episodes and refresh state
        }
    }

    override suspend fun refresh(feedUrl: String, force: Boolean): FeedRefreshOutcome {
        val (deferred, owner) = inFlightLock.withLock {
            inFlight[feedUrl]?.let { it to false }
                ?: CompletableDeferred<FeedRefreshOutcome>().also { inFlight[feedUrl] = it }.let { it to true }
        }
        if (!owner) return deferred.await()
        try {
            val outcome = refreshNow(feedUrl, force)
            deferred.complete(outcome)
            return outcome
        } catch (e: Throwable) {
            deferred.completeExceptionally(e)
            throw e
        } finally {
            inFlightLock.withLock { inFlight.remove(feedUrl) }
        }
    }

    override suspend fun refreshAll(force: Boolean): FeedRefreshReport {
        val urls = podcasts.getAll().map { it.feedUrl }
        val outcomes = LinkedHashMap<String, FeedRefreshOutcome>()
        for (batch in urls.chunked(maxConcurrentFeeds)) {
            val results = coroutineScope {
                batch.map { url ->
                    async {
                        url to try {
                            refresh(url, force)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            FeedRefreshOutcome(FeedRefreshResult.Failed, failure = FeedRefreshFailure.Persistence)
                        }
                    }
                }.awaitAll()
            }
            outcomes.putAll(results)
        }
        return FeedRefreshReport(outcomes)
    }

    private suspend fun refreshNow(feedUrl: String, force: Boolean): FeedRefreshOutcome {
        if (podcasts.get(feedUrl) == null) return FeedRefreshOutcome(FeedRefreshResult.Skipped)
        val now = clock.now()
        val start = refreshState.get(feedUrl) ?: FeedRefreshStateEntity(feedUrl = feedUrl)
        if (!force) {
            if (start.lastSuccessAt != null && now - start.lastSuccessAt < FRESH_FOR_MS) {
                return FeedRefreshOutcome(FeedRefreshResult.Skipped)
            }
            if (start.retryAfter != null && start.retryAfter > now) {
                return FeedRefreshOutcome(FeedRefreshResult.Skipped)
            }
        }
        refreshState.upsert(start.copy(lastAttemptAt = now))
        return try {
            val response = withTimeout(fetchTimeoutMs) {
                fetcher.fetch(feedUrl, FeedValidators(start.etag, start.lastModified))
            }
            when (response) {
                is FeedFetchResult.NotModified -> {
                    // Keep the old validators if a 304 omits them.
                    val validators = FeedValidators(
                        response.validators.etag ?: start.etag,
                        response.validators.lastModified ?: start.lastModified,
                    )
                    recordSuccess(feedUrl, validators, clock.now())
                    FeedRefreshOutcome(FeedRefreshResult.NotModified)
                }
                is FeedFetchResult.Modified -> {
                    val feed = parser.parse(response.body)
                    val newIds = db.withTransaction {
                        if (podcasts.get(feedUrl) == null) return@withTransaction null
                        merge(feedUrl, feed, clock.now(), keepTitle = false).also {
                            recordSuccess(feedUrl, response.validators, clock.now())
                        }
                    } ?: return FeedRefreshOutcome(FeedRefreshResult.Skipped)
                    FeedRefreshOutcome(FeedRefreshResult.Refreshed, newIds)
                }
            }
        } catch (e: TimeoutCancellationException) {
            recordFailure(feedUrl, FeedRefreshFailure.Timeout)
        } catch (e: CancellationException) {
            throw e
        } catch (e: FeedParseException) {
            recordFailure(feedUrl, FeedRefreshFailure.MalformedFeed)
        } catch (e: FeedNetworkException) {
            recordFailure(feedUrl, FeedRefreshFailure.Network)
        } catch (e: java.io.IOException) {
            recordFailure(feedUrl, FeedRefreshFailure.Network)
        } catch (e: Exception) {
            recordFailure(feedUrl, FeedRefreshFailure.Persistence)
        }
    }

    /** Upserts the feed's episodes under [feedUrl]; returns ids that were not stored before. */
    private suspend fun merge(feedUrl: String, feed: ParsedFeed, now: Long, keepTitle: Boolean): List<String> {
        val incoming = feed.episodes
        val existing = HashMap<String, EpisodeEntity>()
        for (chunk in incoming.map { it.id }.chunked(500)) {
            for (row in episodes.getAll(feedUrl, chunk)) existing[row.episodeId] = row
        }
        val current = podcasts.get(feedUrl)!!
        podcasts.upsert(
            current.copy(
                title = if (keepTitle) current.title else feed.title,
                artworkUrl = feed.artworkUrl ?: current.artworkUrl,
                description = feed.description,
                author = feed.author ?: current.author,
            ),
        )
        val rows = incoming.map { e ->
            EpisodeEntity(
                feedUrl = feedUrl,
                episodeId = e.id,
                title = e.title,
                pubDate = e.pubDateEpochMs,
                artworkUrl = e.artworkUrl,
                showNotes = e.showNotes,
                // A changed enclosure is metadata only; a finished download keeps its file.
                audioUrl = e.audioUrl,
                enclosureLengthBytes = e.enclosureLengthBytes,
                enclosureType = e.enclosureType,
                durationSeconds = e.durationSeconds?.toDouble(),
                link = e.link,
                firstSeenAt = existing[e.id]?.firstSeenAt ?: now,
            )
        }
        episodes.upsert(rows)
        return incoming.map { it.id }.filterNot(existing::containsKey)
    }

    private suspend fun recordSuccess(feedUrl: String, validators: FeedValidators, now: Long) {
        val state = refreshState.get(feedUrl) ?: FeedRefreshStateEntity(feedUrl = feedUrl)
        refreshState.upsert(
            state.copy(
                lastAttemptAt = state.lastAttemptAt ?: now,
                lastSuccessAt = now,
                etag = validators.etag,
                lastModified = validators.lastModified,
                consecutiveFailures = 0,
                retryAfter = null,
                failureCategory = null,
            ),
        )
    }

    private suspend fun recordFailure(feedUrl: String, failure: FeedRefreshFailure): FeedRefreshOutcome {
        try {
            if (podcasts.get(feedUrl) != null) {
                val state = refreshState.get(feedUrl) ?: FeedRefreshStateEntity(feedUrl = feedUrl)
                val failures = state.consecutiveFailures + 1
                val now = clock.now()
                refreshState.upsert(
                    state.copy(
                        consecutiveFailures = failures,
                        retryAfter = now + BACKOFF_MS[minOf(failures, BACKOFF_MS.size) - 1],
                        failureCategory = failure.name,
                    ),
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Recording the failure must not turn into a second failure.
        }
        return FeedRefreshOutcome(FeedRefreshResult.Failed, failure = failure)
    }

    companion object {
        const val FRESH_FOR_MS = 15 * 60_000L
        val BACKOFF_MS = listOf(15 * 60_000L, 60 * 60_000L, 6 * 60 * 60_000L)
    }
}
