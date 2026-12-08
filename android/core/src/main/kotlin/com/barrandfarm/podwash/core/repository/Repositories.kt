package com.barrandfarm.podwash.core.repository

import com.barrandfarm.podwash.core.model.Episode
import com.barrandfarm.podwash.core.model.EpisodeKey
import com.barrandfarm.podwash.core.model.EpisodeState
import com.barrandfarm.podwash.core.model.HistoryEntry
import com.barrandfarm.podwash.core.model.ListeningSettings
import com.barrandfarm.podwash.core.model.NowPlayingSession
import com.barrandfarm.podwash.core.model.Podcast
import com.barrandfarm.podwash.core.model.QueueEntry
import java.time.Instant
import kotlinx.coroutines.flow.Flow

/*
 * Persistence ports for the queue, playback-session and history rules.
 *
 * Contract for every implementation:
 * - Reads are Flow-based; a Flow emits the current value on collection and again after
 *   every committed change (StateFlow-like, distinct values).
 * - `update` functions are atomic read-modify-write: the transform sees the latest
 *   committed value and no other write interleaves. The transform must be pure; an
 *   implementation may call it more than once if it retries.
 * - Domain rules (dedupe, ordering, played threshold) live in core, not in storage.
 *   Storage persists exactly what it is given.
 *
 * In-memory implementations: `core.repository.memory`.
 */

/** Subscriptions and their catalog. */
interface PodcastRepository {
    fun observePodcasts(): Flow<List<Podcast>>

    /** Episodes of one feed, in no guaranteed order (sort with `Episode.newestFirst`). */
    fun observeEpisodes(feedUrl: String): Flow<List<Episode>>

    /** Every subscribed feed's episodes, for Smart Autoplay. */
    fun observeAllEpisodes(): Flow<List<Episode>>

    suspend fun podcast(feedUrl: String): Podcast?

    suspend fun episode(key: EpisodeKey): Episode?

    /** Inserts or replaces the show row (keeps its episodes). */
    suspend fun upsertPodcast(podcast: Podcast)

    /**
     * Merges a refreshed feed: inserts new episodes, updates metadata of existing ones and
     * keeps episodes the response omitted. Must not touch [EpisodeState].
     */
    suspend fun mergeEpisodes(feedUrl: String, episodes: List<Episode>)

    suspend fun updatePodcast(feedUrl: String, transform: (Podcast) -> Podcast): Podcast?

    /** Unsubscribe: removes the show and its catalog. History is kept. */
    suspend fun removePodcast(feedUrl: String)
}

/** Per-episode listener state. A key with no stored row reads as `EpisodeState.initial(key)`. */
interface EpisodeStateRepository {
    fun observeState(key: EpisodeKey): Flow<EpisodeState>

    /** All stored rows (keys without a row are absent from the map). */
    fun observeStates(): Flow<Map<EpisodeKey, EpisodeState>>

    suspend fun state(key: EpisodeKey): EpisodeState

    suspend fun update(key: EpisodeKey, transform: (EpisodeState) -> EpisodeState): EpisodeState

    /** Removes stored state for every key of [feedUrl] (unsubscribe cleanup). */
    suspend fun deleteFeed(feedUrl: String)
}

/** Durable manual Up Next, as one ordered list. Use `core.queue.ManualQueue` to edit it. */
interface QueueRepository {
    fun observeQueue(): Flow<List<QueueEntry>>

    suspend fun entries(): List<QueueEntry>

    /** Atomically replaces the order with the transform's result. Returns what was stored. */
    suspend fun update(transform: (List<QueueEntry>) -> List<QueueEntry>): List<QueueEntry>
}

suspend fun QueueRepository.replace(entries: List<QueueEntry>): List<QueueEntry> = update { entries }

/** Listening History, one row per [EpisodeKey]. */
interface HistoryRepository {
    /** Rows in no guaranteed order; group with `core.history.HistoryGrouping`. */
    fun observeEntries(): Flow<List<HistoryEntry>>

    suspend fun entry(key: EpisodeKey): HistoryEntry?

    /** Atomic upsert/delete: return `null` from [transform] to delete the row. */
    suspend fun update(key: EpisodeKey, transform: (HistoryEntry?) -> HistoryEntry?): HistoryEntry?
}

/** The single durable now-playing session (ADR-027). */
interface SessionRepository {
    fun observeSession(): Flow<NowPlayingSession?>

    suspend fun session(): NowPlayingSession?

    /** Stores [session], or clears it when `null`. */
    suspend fun set(session: NowPlayingSession?)
}

interface ListeningSettingsRepository {
    fun observeSettings(): Flow<ListeningSettings>

    suspend fun settings(): ListeningSettings

    suspend fun update(transform: (ListeningSettings) -> ListeningSettings): ListeningSettings
}

/**
 * Runs several repository writes as one unit (Room `withTransaction`). Used where the
 * rules require a joint commit, e.g. accepting a queued replay resets progress, consumes
 * the queue entry and stores the session together. Nested calls join the outer unit.
 */
interface TransactionRunner {
    suspend fun <T> inTransaction(block: suspend () -> T): T

    companion object {
        /** No isolation: for single-writer tests and the in-memory repositories. */
        val NONE: TransactionRunner = object : TransactionRunner {
            override suspend fun <T> inTransaction(block: suspend () -> T): T = block()
        }
    }
}

/** Injected time so ranking and history tests are deterministic. */
fun interface Clock {
    fun now(): Instant

    companion object {
        val SYSTEM = Clock { Instant.now() }
    }
}

/** The repositories the listening rules use, bundled for constructor injection. */
data class ListeningStores(
    val podcasts: PodcastRepository,
    val states: EpisodeStateRepository,
    val queue: QueueRepository,
    val history: HistoryRepository,
    val session: SessionRepository,
    val settings: ListeningSettingsRepository,
    val transactions: TransactionRunner = TransactionRunner.NONE,
)
