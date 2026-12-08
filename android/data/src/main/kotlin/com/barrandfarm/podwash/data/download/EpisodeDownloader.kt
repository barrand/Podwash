package com.barrandfarm.podwash.data.download

import com.barrandfarm.podwash.data.net.await
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

data class DownloadRequest(
    val episodeId: String,
    val url: String,
    /** Lowercase hex SHA-256 the finished file must match, when the caller knows it. */
    val expectedSha256: String? = null,
)

sealed interface DownloadResult {
    data class Completed(val file: File, val bytes: Long, val sha256: String) : DownloadResult
    /** Try again later; any partial file is kept for a ranged resume. */
    data class Retryable(val reason: String) : DownloadResult
    /** Retrying the same request will not help. */
    data class Failed(val reason: String) : DownloadResult
}

object DownloadFailure {
    const val INSUFFICIENT_STORAGE = "insufficient_storage"
    const val CHECKSUM_MISMATCH = "checksum_mismatch"
    const val SIZE_MISMATCH = "size_mismatch"
    const val NOT_AUDIO = "not_audio"
    const val BAD_URL = "bad_url"
    fun http(code: Int) = "http_$code"
}

/**
 * Streams one enclosure to `<dir>/<name>.part`, resuming with `Range` +
 * `If-Range` when a partial file and its validator exist, then verifies size
 * and checksum and renames it into place. Cancellation keeps the partial file.
 */
class EpisodeDownloader(
    private val http: OkHttpClient,
    private val directory: File,
    private val freeBytes: (File) -> Long = { it.usableSpace },
    private val reserveBytes: Long = 50L shl 20,
    private val progressEveryBytes: Long = 256L shl 10,
) {
    fun finalFile(request: DownloadRequest) = File(directory, DownloadPaths.fileName(request.episodeId, request.url))

    fun partialFile(request: DownloadRequest) =
        File(directory, DownloadPaths.partialName(DownloadPaths.fileName(request.episodeId, request.url)))

    /** Deletes the finished, partial and sidecar files for [episodeId], whatever their extension. */
    fun deleteFiles(episodeId: String) {
        val stem = DownloadPaths.fileNameStem(episodeId)
        directory.listFiles()?.filter { it.name.startsWith("$stem.") }?.forEach { it.delete() }
    }

    suspend fun download(
        request: DownloadRequest,
        onProgress: suspend (bytes: Long, total: Long?) -> Unit = { _, _ -> },
    ): DownloadResult = withContext(Dispatchers.IO) {
        directory.mkdirs()
        val name = DownloadPaths.fileName(request.episodeId, request.url)
        val part = File(directory, DownloadPaths.partialName(name))
        val meta = File(directory, DownloadPaths.metaName(name))
        val target = File(directory, name)

        val previous = PartialMeta.read(meta)
        if (part.exists() && (previous == null || previous.url != request.url || previous.validator == null)) {
            part.delete()
        }
        val offset = if (part.exists()) part.length() else 0L

        val httpRequest = try {
            Request.Builder().url(request.url).get().apply {
                header("Accept-Encoding", "identity")
                if (offset > 0) {
                    header("Range", "bytes=$offset-")
                    header("If-Range", previous!!.validator!!)
                }
            }.build()
        } catch (e: IllegalArgumentException) {
            return@withContext DownloadResult.Failed(DownloadFailure.BAD_URL)
        }

        val response = try {
            http.newCall(httpRequest).await()
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            return@withContext DownloadResult.Retryable("network: ${e.message}")
        }

        response.use { resp ->
            classify(resp)?.let { return@withContext it }
            if (resp.code == 416) {
                // Our partial no longer fits the resource: start over next attempt.
                part.delete()
                meta.delete()
                return@withContext DownloadResult.Retryable(DownloadFailure.http(416))
            }
            val resumed = resp.code == 206
            val start = if (resumed) contentRangeStart(resp) else 0L
            if (resumed && start != offset) {
                part.delete()
                meta.delete()
                return@withContext DownloadResult.Retryable("unexpected range start $start")
            }
            val body = resp.body ?: return@withContext DownloadResult.Retryable("empty body")
            val total = if (resumed) contentRangeTotal(resp) else body.contentLength().takeIf { it >= 0 }
            if (total != null && freeBytes(directory) < (total - start) + reserveBytes) {
                return@withContext DownloadResult.Failed(DownloadFailure.INSUFFICIENT_STORAGE)
            }
            PartialMeta(request.url, resp.header("ETag") ?: resp.header("Last-Modified")).write(meta)

            var written = start
            try {
                FileOutputStream(part, resumed).use { out ->
                    body.byteStream().use { input ->
                        val buffer = ByteArray(64 * 1024)
                        var sinceReport = 0L
                        onProgress(written, total)
                        while (true) {
                            coroutineContext.ensureActive()
                            val read = input.read(buffer)
                            if (read < 0) break
                            out.write(buffer, 0, read)
                            written += read
                            sinceReport += read
                            if (sinceReport >= progressEveryBytes) {
                                sinceReport = 0
                                onProgress(written, total)
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                return@withContext DownloadResult.Retryable("network: ${e.message}")
            }
            onProgress(written, total)

            if (total != null && part.length() != total) {
                part.delete()
                meta.delete()
                return@withContext DownloadResult.Retryable(DownloadFailure.SIZE_MISMATCH)
            }
            val sha = sha256(part)
            if (request.expectedSha256 != null && !request.expectedSha256.equals(sha, ignoreCase = true)) {
                part.delete()
                meta.delete()
                return@withContext DownloadResult.Failed(DownloadFailure.CHECKSUM_MISMATCH)
            }
            target.delete()
            if (!part.renameTo(target)) return@withContext DownloadResult.Retryable("rename failed")
            meta.delete()
            DownloadResult.Completed(target, target.length(), sha)
        }
    }

    /** Non-success statuses; null means go on. */
    private fun classify(resp: Response): DownloadResult? {
        val code = resp.code
        return when {
            code == 200 || code == 206 || code == 416 -> {
                val type = resp.header("Content-Type")?.lowercase().orEmpty()
                if (type.startsWith("text/html")) DownloadResult.Failed(DownloadFailure.NOT_AUDIO) else null
            }
            code == 408 || code == 429 || code >= 500 -> DownloadResult.Retryable(DownloadFailure.http(code))
            else -> DownloadResult.Failed(DownloadFailure.http(code))
        }
    }

    private fun contentRangeStart(resp: Response): Long =
        resp.header("Content-Range")?.let { Regex("bytes (\\d+)-").find(it)?.groupValues?.get(1)?.toLongOrNull() } ?: -1

    private fun contentRangeTotal(resp: Response): Long? =
        resp.header("Content-Range")?.substringAfterLast('/')?.trim()?.toLongOrNull()

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** Sidecar for a partial file: the URL and the validator a resume must match. */
    private data class PartialMeta(val url: String, val validator: String?) {
        fun write(file: File) = file.writeText("$url\n${validator.orEmpty()}")

        companion object {
            fun read(file: File): PartialMeta? = try {
                val lines = file.readLines()
                PartialMeta(lines[0], lines.getOrNull(1)?.ifEmpty { null })
            } catch (_: Exception) {
                null
            }
        }
    }
}
