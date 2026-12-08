package com.barrandfarm.podwash.cloud

import com.barrandfarm.podwash.core.adspans.AdSpanCache
import com.barrandfarm.podwash.core.adspans.AdSpanCacheEntry
import com.barrandfarm.podwash.core.adspans.AdSpanCacheKey
import com.barrandfarm.podwash.core.adspans.AdSpanJson
import com.barrandfarm.podwash.core.adspans.AdSpanRequest
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException

/** One JSON file per episode, named by the SHA-256 of the episode key; writes are atomic. */
internal class JsonFileDirectory<T>(private val directory: File, private val serializer: KSerializer<T>) {
    private val mutex = Mutex()

    suspend fun read(episodeKey: String): T? = locked { readUnlocked(episodeKey) }

    /** Deletes the file only when its current content satisfies [predicate]. */
    suspend fun deleteIf(episodeKey: String, predicate: (T) -> Boolean) = locked {
        readUnlocked(episodeKey)?.takeIf(predicate)?.let { file(episodeKey).delete() }
    }

    private fun readUnlocked(episodeKey: String): T? {
        val file = file(episodeKey)
        if (!file.isFile) return null
        return try {
            AdSpanJson.decodeFromString(serializer, file.readText())
        } catch (_: SerializationException) {
            file.delete()
            null
        } catch (_: IllegalArgumentException) {
            file.delete()
            null
        } catch (_: IOException) {
            null
        }
    }

    suspend fun write(episodeKey: String, value: T) = locked {
        directory.mkdirs()
        val target = file(episodeKey)
        val temp = File(directory, target.name + ".tmp")
        temp.writeText(AdSpanJson.encodeToString(serializer, value))
        if (!temp.renameTo(target)) {
            target.delete()
            check(temp.renameTo(target)) { "could not write ${target.name}" }
        }
    }

    suspend fun delete(episodeKey: String) = locked { file(episodeKey).delete() }

    suspend fun clear() = locked { directory.deleteRecursively() }

    private fun file(episodeKey: String) = File(directory, sha256(episodeKey) + ".json")

    private suspend fun <R> locked(block: () -> R): R = mutex.withLock { withContext(Dispatchers.IO) { block() } }
}

internal fun sha256(text: String): String =
    MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }

/** [AdSpanCache] in `filesDir/cloud/ad-spans`. Corrupt entries are deleted and read as misses. */
class FileAdSpanCache(directory: File) : AdSpanCache {
    private val files = JsonFileDirectory(directory, AdSpanCacheEntry.serializer())

    override suspend fun get(key: AdSpanCacheKey): AdSpanCacheEntry? = latest(key.episodeKey)?.takeIf { it.key == key }

    override suspend fun latest(episodeKey: String): AdSpanCacheEntry? {
        val entry = files.read(episodeKey) ?: return null
        if (entry.key.episodeKey != episodeKey) return null
        if (!entry.key.isCurrent) {
            files.delete(episodeKey)
            return null
        }
        return entry
    }

    override suspend fun put(entry: AdSpanCacheEntry) = files.write(entry.key.episodeKey, entry)

    override suspend fun invalidate(episodeKey: String) {
        files.delete(episodeKey)
    }

    override suspend fun clear() {
        files.clear()
    }
}

/** What one background job is for. [consentRevision] ties it to the grant it started under. */
@Serializable
data class AdDetectionJob(
    @SerialName("episode_key") val episodeKey: String,
    @SerialName("transcript_fingerprint") val transcriptFingerprint: String,
    @SerialName("consent_revision") val consentRevision: Long
) {
    val cacheKey: AdSpanCacheKey get() = AdSpanCacheKey(episodeKey, transcriptFingerprint)
}

@Serializable
internal data class PendingRequest(val job: AdDetectionJob, val request: AdSpanRequest)

/**
 * Request bodies waiting for the worker. Transcripts exceed WorkManager's 10 KB input
 * limit, so the body lives in app-private storage until the job ends; withdrawal of
 * consent deletes every pending body.
 */
class PendingRequestStore(directory: File) {
    private val files = JsonFileDirectory(directory, PendingRequest.serializer())

    suspend fun put(job: AdDetectionJob, request: AdSpanRequest) =
        files.write(job.episodeKey, PendingRequest(job, request))

    /** The body for exactly [job], or null when it was replaced, withdrawn or never written. */
    suspend fun get(job: AdDetectionJob): AdSpanRequest? = files.read(job.episodeKey)?.takeIf { it.job == job }?.request

    suspend fun job(episodeKey: String): AdDetectionJob? = files.read(episodeKey)?.job

    suspend fun delete(episodeKey: String) {
        files.delete(episodeKey)
    }

    /** Deletes the body only if it still belongs to [job], so a newer transcript survives. */
    suspend fun delete(job: AdDetectionJob) {
        files.deleteIf(job.episodeKey) { it.job == job }
    }

    suspend fun clear() {
        files.clear()
    }
}
