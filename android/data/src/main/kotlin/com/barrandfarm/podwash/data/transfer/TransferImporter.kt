package com.barrandfarm.podwash.data.transfer

import androidx.room.withTransaction
import com.barrandfarm.podwash.core.model.EpisodeKey
import com.barrandfarm.podwash.core.model.QueueIntent
import com.barrandfarm.podwash.data.Clock
import com.barrandfarm.podwash.data.db.EpisodeEntity
import com.barrandfarm.podwash.data.db.EpisodeStateEntity
import com.barrandfarm.podwash.data.db.FeedRefreshFailure
import com.barrandfarm.podwash.data.db.HistoryEntity
import com.barrandfarm.podwash.data.db.PodWashDatabase
import com.barrandfarm.podwash.data.db.QueueEntryEntity
import com.barrandfarm.podwash.data.db.SessionEntity
import com.barrandfarm.podwash.data.feed.FeedRepository
import com.barrandfarm.podwash.data.feed.SubscribeException
import com.barrandfarm.podwash.data.settings.AppSettings
import com.barrandfarm.podwash.data.settings.SettingsRepository
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** What an import did, for the result screen. */
data class TransferReport(
    /** Feeds that are subscribed after the import, in file order. */
    val subscribed: List<String>,
    /** Feeds that could not be fetched; their history still imported. Offer Retry. */
    val failedFeeds: Map<String, FeedRefreshFailure>,
    val matchedEpisodes: Int,
    /** Episodes found by audio URL or title + date after their id changed. */
    val remapped: Map<EpisodeKey, EpisodeKey>,
    /** Episodes of fetched feeds that the feed no longer lists. */
    val unmatchedEpisodes: List<TransferEpisode>,
    val queued: Int,
    val historyImported: Int,
    /** Matched, unplayed episodes that were downloaded on the other phone. The caller enqueues them. */
    val downloadRequests: List<EpisodeKey>,
    val nowPlayingRestored: Boolean,
    /** Show the cloud consent dialog: the other phone had cloud processing on. */
    val askCloudConsent: Boolean
)

/**
 * Imports a transfer document from another phone (docs/specs/device-transfer.md §8).
 * Subscribes to each show, then applies the listener state in one transaction.
 * Every write is an upsert or a union by key, so importing a transfer twice has the
 * same effect as importing it once. Nothing already on the device is removed.
 */
class TransferImporter(
    private val db: PodWashDatabase,
    private val feeds: FeedRepository,
    private val settings: SettingsRepository,
    private val clock: Clock = Clock.System,
    private val maxConcurrentFeeds: Int = 4
) {
    /**
     * @param onlyFeeds retry just these feeds: settings and history are not applied again,
     *   and only these feeds' shows, episodes and queue entries are.
     * @param onProgress (feeds done, feeds total) while subscribing.
     */
    suspend fun import(
        file: TransferFile,
        onlyFeeds: Set<String>? = null,
        onProgress: (Int, Int) -> Unit = { _, _ -> }
    ): TransferReport {
        val inScope: (String) -> Boolean = { onlyFeeds == null || it in onlyFeeds }
        val podcasts = file.podcasts.filter { it.feedUrl.isNotBlank() && inScope(it.feedUrl) }
            .distinctBy { it.feedUrl }
        val failures = subscribeAll(podcasts.map { it.feedUrl }, onProgress)
        val subscribed = podcasts.map { it.feedUrl }.filterNot(failures::containsKey)
        val subscribedSet = subscribed.toSet()

        val now = clock.now()
        val result = db.withTransaction {
            applyPodcasts(podcasts.filter { it.feedUrl in subscribedSet })
            val matcher = Matcher(db, subscribedSet)

            val matchedKeys = HashMap<EpisodeKey, EpisodeKey>()
            val unmatched = ArrayList<TransferEpisode>()
            val downloads = ArrayList<EpisodeKey>()
            for (episode in file.episodes.filter { inScope(it.feedUrl) }) {
                if (episode.feedUrl !in subscribedSet) continue
                val hit = matcher.match(episode.feedUrl, episode.episodeId, episode.match)
                if (hit == null) {
                    unmatched += episode
                    continue
                }
                val key = EpisodeKey(hit.feedUrl, hit.episodeId)
                matchedKeys[EpisodeKey(episode.feedUrl, episode.episodeId)] = key
                applyEpisodeState(episode, hit, now)
                if (episode.wasDownloaded && !episode.isPlayed) downloads += key
            }

            val historyCount = if (onlyFeeds == null) applyHistory(file.history, matcher) else 0
            val queued = applyQueue(file.queue.filter { inScope(it.feedUrl) }, matcher, matchedKeys)
            val restored = applyNowPlaying(file.nowPlaying?.takeIf { inScope(it.feedUrl) }, matcher, matchedKeys)

            TransferReport(
                subscribed = subscribed,
                failedFeeds = failures,
                matchedEpisodes = matchedKeys.size,
                remapped = matchedKeys.filter { (from, to) -> from != to },
                unmatchedEpisodes = unmatched,
                queued = queued,
                historyImported = historyCount,
                downloadRequests = downloads.distinct(),
                nowPlayingRestored = restored,
                askCloudConsent = false
            )
        }

        val settingsFile = file.settings
        if (onlyFeeds != null || settingsFile == null) return result
        val after = settings.update { applySettings(it, settingsFile) }
        return result.copy(askCloudConsent = settingsFile.cloudProcessingWanted && !after.canUseCloudProcessing)
    }

    private suspend fun subscribeAll(
        urls: List<String>,
        onProgress: (Int, Int) -> Unit
    ): Map<String, FeedRefreshFailure> {
        val done = AtomicInteger()
        val gate = Semaphore(maxConcurrentFeeds)
        onProgress(0, urls.size)
        val outcomes = coroutineScope {
            urls.map { url ->
                async {
                    val failure = gate.withPermit {
                        try {
                            feeds.subscribe(url)
                            null
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: SubscribeException) {
                            e.failure
                        } catch (e: Exception) {
                            FeedRefreshFailure.Persistence
                        }
                    }
                    onProgress(done.incrementAndGet(), urls.size)
                    // A show that was already subscribed stays usable even when this refresh failed.
                    url to failure?.takeIf { db.podcasts().get(url) == null }
                }
            }.awaitAll()
        }
        return outcomes.mapNotNull { (url, failure) -> failure?.let { url to it } }.toMap()
    }

    private suspend fun applyPodcasts(podcasts: List<TransferPodcast>) {
        val dao = db.podcasts()
        for (p in podcasts) {
            val current = dao.get(p.feedUrl) ?: continue
            dao.upsert(
                current.copy(
                    // subscribe() stamped "now"; keep whichever subscription is older.
                    subscribedAt = p.subscribedAt?.let { minOf(it, current.subscribedAt) } ?: current.subscribedAt,
                    collectionId = current.collectionId ?: p.collectionId,
                    isBinge = p.isBinge,
                    lastHeardAt = listOfNotNull(current.lastHeardAt, p.lastHeardAt).maxOrNull(),
                    cleaningEnabled = p.cleaningEnabled
                )
            )
        }
    }

    private suspend fun applyEpisodeState(episode: TransferEpisode, hit: EpisodeEntity, now: Long) {
        val dao = db.episodeState()
        val base = dao.get(hit.feedUrl, hit.episodeId) ?: EpisodeStateEntity(
            feedUrl = hit.feedUrl,
            episodeId = hit.episodeId,
            positionSeconds = 0.0,
            durationSeconds = hit.durationSeconds,
            isPlayed = false,
            dismissedFromAutoplay = false,
            downloadKind = "NotDownloaded",
            downloadProgress = null,
            downloadDetail = null,
            preparationKind = "NotRequested",
            preparationRetryAt = null,
            preparationFailure = null,
            explicitPreparationRequested = false,
            automaticPreparationSuppressed = false,
            updatedAt = now
        )
        dao.upsert(
            base.copy(
                positionSeconds = episode.positionSeconds.coerceAtLeast(0.0),
                isPlayed = episode.isPlayed,
                dismissedFromAutoplay = episode.dismissedFromAutoplay,
                explicitPreparationRequested = episode.preparation == "explicit",
                automaticPreparationSuppressed = episode.preparation == "suppressed",
                updatedAt = now
            )
        )
    }

    /** Union by key; on a clash the later completion wins (an undated row loses to a dated one). */
    private suspend fun applyHistory(entries: List<TransferHistoryEntry>, matcher: Matcher): Int {
        val dao = db.history()
        var count = 0
        for (e in entries) {
            val hints = TransferMatchHints(e.audioUrl, e.episodeTitle, e.publishedAt)
            val key = matcher.match(e.feedUrl, e.episodeId, hints)
                ?.let { EpisodeKey(it.feedUrl, it.episodeId) }
                ?: EpisodeKey(e.feedUrl, e.episodeId)
            val existing = dao.get(key.feedUrl, key.episodeId)
            if (existing != null && (existing.completedAt ?: Long.MIN_VALUE) >= (e.completedAt ?: Long.MIN_VALUE)) {
                count++
                continue
            }
            dao.upsert(
                HistoryEntity(
                    feedUrl = key.feedUrl,
                    episodeId = key.episodeId,
                    episodeTitle = e.episodeTitle,
                    showTitle = e.showTitle,
                    publishedAt = e.publishedAt,
                    audioUrl = e.audioUrl,
                    completedAt = e.completedAt,
                    completedRunId = e.completedRunId
                )
            )
            count++
        }
        return count
    }

    /**
     * Replaces an empty queue; otherwise appends what is not queued yet. Entries whose
     * episode did not match are dropped, except replays of an episode that is in History.
     */
    private suspend fun applyQueue(
        entries: List<TransferQueueEntry>,
        matcher: Matcher,
        matchedKeys: Map<EpisodeKey, EpisodeKey>
    ): Int {
        val dao = db.queue()
        val existing = dao.entries()
        val taken = existing.map { EpisodeKey(it.feedUrl, it.episodeId) }.toMutableSet()
        val additions = ArrayList<QueueEntryEntity>()
        var order = (existing.maxOfOrNull { it.sortOrder } ?: -1) + 1
        for (e in entries) {
            val intent = if (e.intent.equals("replay", ignoreCase = true)) QueueIntent.REPLAY else QueueIntent.PLAY
            val from = EpisodeKey(e.feedUrl, e.episodeId)
            val key = matchedKeys[from]
                ?: matcher.match(e.feedUrl, e.episodeId, null)?.let { EpisodeKey(it.feedUrl, it.episodeId) }
                ?: from.takeIf { intent == QueueIntent.REPLAY && db.history().get(it.feedUrl, it.episodeId) != null }
                ?: continue
            if (!taken.add(key)) continue
            additions += QueueEntryEntity(key.feedUrl, key.episodeId, order++, intent.name)
        }
        if (additions.isNotEmpty()) dao.insertAll(additions)
        return additions.size
    }

    /** Restores the other phone's current episode only when nothing is playing here. */
    private suspend fun applyNowPlaying(
        ref: TransferEpisodeRef?,
        matcher: Matcher,
        matchedKeys: Map<EpisodeKey, EpisodeKey>
    ): Boolean {
        if (ref == null || db.session().get() != null) return false
        val from = EpisodeKey(ref.feedUrl, ref.episodeId)
        val key = matchedKeys[from]
            ?: matcher.match(ref.feedUrl, ref.episodeId, null)?.let { EpisodeKey(it.feedUrl, it.episodeId) }
            ?: return false
        db.session().upsert(
            SessionEntity(feedUrl = key.feedUrl, episodeId = key.episodeId, playbackRunId = null, isReplay = false)
        )
        return true
    }

    /** Cloud consent is never written: it stays explicit on this device. */
    private fun applySettings(current: AppSettings, s: TransferSettings): AppSettings = current.copy(
        enabledWordCategories = s.enabledWordCategories?.toSet()
            ?.intersect(AppSettings.ALL_WORD_CATEGORIES) ?: current.enabledWordCategories,
        customWords = s.customWords ?: current.customWords,
        cleaningAction = enumOr(s.cleaningAction, current.cleaningAction),
        unrelatedContentEnabled = s.unrelatedContentEnabled ?: current.unrelatedContentEnabled,
        unrelatedContentAction = enumOr(s.unrelatedContentAction, current.unrelatedContentAction),
        skipPreset = enumOr(s.skipPreset, current.skipPreset),
        muteOverlay = enumOr(s.muteOverlay, current.muteOverlay),
        defaultPlaybackSpeed =
        s.defaultPlaybackSpeed?.let(AppSettings::nearestSupportedSpeed) ?: current.defaultPlaybackSpeed,
        smartAutoplayEnabled = s.smartAutoplayEnabled ?: current.smartAutoplayEnabled,
        autoDownloadEnabled = s.autoDownloadEnabled ?: current.autoDownloadEnabled
    )

    private inline fun <reified E : Enum<E>> enumOr(raw: String?, fallback: E): E =
        enumValues<E>().firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: fallback
}

/**
 * Finds an exported episode among a subscribed feed's episodes: by id, else by a
 * unique audio URL, else by a unique title published within a day (spec §4.3).
 */
private class Matcher(private val db: PodWashDatabase, private val subscribed: Set<String>) {
    private val indexes = HashMap<String, List<EpisodeEntity>>()

    suspend fun match(feedUrl: String, episodeId: String, hints: TransferMatchHints?): EpisodeEntity? {
        if (feedUrl !in subscribed) return null
        val episodes = indexes.getOrPut(feedUrl) { db.episodes().getForPodcast(feedUrl) }
        episodes.firstOrNull { it.episodeId == episodeId }?.let { return it }
        if (hints == null) return null
        hints.audioUrl?.takeIf { it.isNotBlank() }?.let { url ->
            episodes.singleOrNull { it.audioUrl == url }?.let { return it }
        }
        val title = hints.title?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val pubDate = hints.pubDate ?: return null
        return episodes.singleOrNull {
            it.title.trim() == title && it.pubDate != null && kotlin.math.abs(it.pubDate - pubDate) <= DAY_MS
        }
    }

    companion object {
        const val DAY_MS = 24 * 60 * 60_000L
    }
}
