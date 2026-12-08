package com.barrandfarm.podwash.core.adspans

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Identity of one cloud result: the episode, the uploaded transcript's
 * [AdSpanPayload.fingerprint], and the contract versions. A new transcript, a pipeline or
 * schema bump, or another episode is a miss.
 *
 * @param episodeKey `EpisodeKey.toString()` (`feedUrl|episodeId`).
 */
@Serializable
data class AdSpanCacheKey(
    @SerialName("episode_key") val episodeKey: String,
    @SerialName("transcript_fingerprint") val transcriptFingerprint: String,
    @SerialName("pipeline_version") val pipelineVersion: String = AdSpanContract.PIPELINE_VERSION,
    @SerialName("schema_version") val schemaVersion: Int = AdSpanContract.SCHEMA_VERSION
) {
    /** False for entries written by an older pipeline or schema; those are discarded. */
    val isCurrent: Boolean
        get() = pipelineVersion == AdSpanContract.PIPELINE_VERSION && schemaVersion == AdSpanContract.SCHEMA_VERSION
}

/** Typed spans for one key. Preset filtering happens at playback via [AdSkipSpans]. */
@Serializable
data class AdSpanCacheEntry(
    val key: AdSpanCacheKey,
    @SerialName("job_id") val jobId: String,
    val segments: List<ContentSegment>,
    @SerialName("completed_at_epoch_ms") val completedAtEpochMs: Long
)

/**
 * Ad-span cache, one current entry per episode.
 *
 * Invalidation rules (iOS `EpisodeAnalysisArtifactStore` cache-version migration):
 * - [get] misses when the transcript fingerprint differs or the entry is not [AdSpanCacheKey.isCurrent];
 * - [put] replaces any older entry of the same episode;
 * - [invalidate] drops an episode (new audio, download deleted, feed removed);
 * - [clear] drops everything (for example a user-requested reset).
 *
 * Withdrawing consent does not clear the cache: cached spans never leave the device.
 */
interface AdSpanCache {
    suspend fun get(key: AdSpanCacheKey): AdSpanCacheEntry?

    /** The current entry for an episode regardless of fingerprint, or null. */
    suspend fun latest(episodeKey: String): AdSpanCacheEntry?
    suspend fun put(entry: AdSpanCacheEntry)
    suspend fun invalidate(episodeKey: String)
    suspend fun clear()
}

/** Process-memory [AdSpanCache] for tests and previews. */
class InMemoryAdSpanCache : AdSpanCache {
    private val mutex = Mutex()
    private val entries = LinkedHashMap<String, AdSpanCacheEntry>()

    override suspend fun get(key: AdSpanCacheKey): AdSpanCacheEntry? = mutex.withLock {
        entries[key.episodeKey]?.takeIf { it.key == key && it.key.isCurrent }
    }

    override suspend fun latest(episodeKey: String): AdSpanCacheEntry? = mutex.withLock {
        entries[episodeKey]?.takeIf { it.key.isCurrent }
    }

    override suspend fun put(entry: AdSpanCacheEntry) = mutex.withLock { entries[entry.key.episodeKey] = entry }

    override suspend fun invalidate(episodeKey: String) = mutex.withLock {
        entries.remove(episodeKey)
        Unit
    }

    override suspend fun clear() = mutex.withLock { entries.clear() }
}
