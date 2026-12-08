package com.barrandfarm.podwash.analysis.model

import com.barrandfarm.podwash.analysis.StorageProbe
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.zip.ZipException
import java.util.zip.ZipFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request

/** Where installing the speech model stands. */
sealed interface ModelInstallState {
    data object NotInstalled : ModelInstallState

    /** [bytes] of [total] are on disk, counting bytes kept from an earlier, interrupted attempt. */
    data class Downloading(val bytes: Long, val total: Long) : ModelInstallState

    /** Checking the SHA-256, then unpacking. */
    data object Verifying : ModelInstallState
    data object Installed : ModelInstallState

    /** [requiredBytes] is set for [ModelInstallFailure.InsufficientStorage]: the free space needed. */
    data class Failed(val reason: ModelInstallFailure, val message: String, val requiredBytes: Long? = null) :
        ModelInstallState
}

enum class ModelInstallFailure {
    /** Connection or HTTP failure. Bytes already downloaded are kept, and the next attempt resumes. */
    Network,

    /** The download did not match the pinned SHA-256. It was deleted; the next attempt starts over. */
    ChecksumMismatch,

    /** The verified zip could not be unpacked. Retrying the same bytes will not help. */
    CorruptArchive,

    /** Not enough free space for the zip, the unpacked model and headroom. */
    InsufficientStorage,

    /** A local file operation failed. */
    Storage
}

/**
 * Downloads, verifies and installs one [ModelSpec]:
 *
 * 1. Refuses to start unless the remaining download, the unpacked model and [headroomBytes] fit.
 * 2. Downloads to `<downloadDir>/<id>.zip.part`, resuming with an HTTP `Range` request (and
 *    `If-Range` with the server's ETag) when an earlier attempt left bytes behind.
 * 3. Checks the SHA-256 of the whole file.
 * 4. Unpacks into `<modelsRoot>/model-staging/`, writes a stamp ([STAMP_FILE]: model ID and
 *    checksum), and renames the directory atomically to `<modelsRoot>/<id>`. A crash before the
 *    rename leaves only staging, which the next [install] deletes.
 *
 * A model directory without a stamp (pushed by hand for benchmarks) counts as installed; one whose
 * stamp names another checksum does not, and is replaced.
 *
 * Pure JVM (no Context) so it can be tested with MockWebServer; [SpeechModelDelivery] builds the
 * app's instance.
 */
class ModelInstaller(
    private val spec: ModelSpec,
    private val modelsRoot: File,
    private val downloadDir: File,
    private val client: OkHttpClient = OkHttpClient(),
    private val storage: StorageProbe = StorageProbe.UsableSpace,
    private val headroomBytes: Long = DEFAULT_HEADROOM_BYTES,
    /** Test hook: runs after the stamp is written, just before the rename. */
    internal val beforeRename: () -> Unit = {}
) {
    val modelDirectory = File(modelsRoot, spec.id)
    private val stagingRoot = File(modelsRoot, STAGING_DIRECTORY)
    private val partFile = File(downloadDir, "${spec.id}.zip.part")
    private val etagFile = File(downloadDir, "${spec.id}.zip.etag")
    private val mutex = Mutex()

    private val mutableState =
        MutableStateFlow(if (isInstalled()) ModelInstallState.Installed else ModelInstallState.NotInstalled)
    val state: StateFlow<ModelInstallState> = mutableState.asStateFlow()

    /** Cheap (a directory check and a small read); safe to call from any thread. */
    fun isInstalled(): Boolean {
        if (!modelDirectory.isDirectory) return false
        val stamp = File(modelDirectory, STAMP_FILE)
        if (!stamp.exists()) return true
        return try {
            val json = Json.parseToJsonElement(stamp.readText()).jsonObject
            json["id"]?.jsonPrimitive?.content == spec.id && json["sha256"]?.jsonPrimitive?.content == spec.sha256
        } catch (_: Exception) {
            false
        }
    }

    /** Bytes needed now: what is left to download, the unpacked model, and headroom. */
    fun requiredBytes(): Long = (spec.zipBytes - partLength()).coerceAtLeast(0) + spec.unpackedBytes + headroomBytes

    /**
     * Installs the model from [url] (default: the spec's), or returns at once if it is installed.
     * Returns [ModelInstallState.Installed] or [ModelInstallState.Failed], which [state] also shows.
     * Concurrent calls run one at a time.
     */
    suspend fun install(url: String = spec.url): ModelInstallState = mutex.withLock {
        withContext(Dispatchers.IO) {
            val result = if (isInstalled()) {
                ModelInstallState.Installed
            } else {
                try {
                    stagingRoot.deleteRecursively()
                    checkSpace()
                    download(url)
                    verify()
                    unpackAndCommit()
                    ModelInstallState.Installed
                } catch (failure: InstallFailure) {
                    failure.state
                }
            }
            mutableState.value = result
            result
        }
    }

    private fun checkSpace() {
        if (!downloadDir.isDirectory &&
            !downloadDir.mkdirs()
        ) {
            fail(ModelInstallFailure.Storage, "Cannot create $downloadDir")
        }
        val required = requiredBytes()
        val available = storage.availableBytes(downloadDir)
        if (available < required) {
            throw InstallFailure(
                ModelInstallState.Failed(
                    ModelInstallFailure.InsufficientStorage,
                    "Need $required bytes free, have $available",
                    required
                )
            )
        }
    }

    private suspend fun download(url: String) {
        var existing = partLength()
        if (existing > spec.zipBytes) {
            discardDownload()
            existing = 0
        }
        if (existing == spec.zipBytes) return
        mutableState.value = ModelInstallState.Downloading(existing, spec.zipBytes)

        val request = Request.Builder().url(url)
            // Byte ranges must address the file itself, not a gzip encoding of it.
            .header("Accept-Encoding", "identity")
            .apply {
                if (existing > 0) {
                    header("Range", "bytes=$existing-")
                    readEtag()?.let { header("If-Range", it) }
                }
            }
            .build()
        try {
            client.newCall(request).execute().use { response ->
                val append = when {
                    response.code == 206 && existing > 0 && rangeStart(
                        response.header("Content-Range")
                    ) == existing -> true
                    response.code == 200 -> false
                    response.code == 416 || response.code == 206 -> {
                        // The server disagrees about what we have; start over next time.
                        discardDownload()
                        fail(ModelInstallFailure.Network, "HTTP ${response.code} resuming at $existing")
                    }
                    else -> fail(ModelInstallFailure.Network, "HTTP ${response.code}")
                }
                if (!append) {
                    existing = 0
                    response.header("ETag")?.takeUnless { it.startsWith("W/") }?.let(etagFile::writeText)
                        ?: etagFile.delete()
                }
                val body = response.body ?: fail(ModelInstallFailure.Network, "Empty response")
                var written = existing
                var lastReported = written
                val buffer = ByteArray(BUFFER_BYTES)
                body.byteStream().use { input ->
                    FileOutputStream(partFile, append).use { output ->
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            written += count
                            if (written > spec.zipBytes) {
                                output.close()
                                discardDownload()
                                fail(
                                    ModelInstallFailure.ChecksumMismatch,
                                    "Download is larger than ${spec.zipBytes} bytes"
                                )
                            }
                            output.write(buffer, 0, count)
                            if (written - lastReported >= PROGRESS_STEP_BYTES) {
                                lastReported = written
                                mutableState.value = ModelInstallState.Downloading(written, spec.zipBytes)
                            }
                        }
                    }
                }
                mutableState.value = ModelInstallState.Downloading(written, spec.zipBytes)
            }
        } catch (error: IOException) {
            // Whatever reached the disk is kept for the next attempt's Range request.
            fail(ModelInstallFailure.Network, error.message ?: error.javaClass.simpleName)
        }
        val length = partLength()
        if (length !=
            spec.zipBytes
        ) {
            fail(ModelInstallFailure.Network, "Download ended at $length of ${spec.zipBytes} bytes")
        }
    }

    private fun verify() {
        mutableState.value = ModelInstallState.Verifying
        val actual = try {
            sha256(partFile)
        } catch (error: IOException) {
            fail(ModelInstallFailure.Storage, "Cannot read download: ${error.message}")
        }
        if (!actual.equals(spec.sha256, ignoreCase = true)) {
            discardDownload()
            fail(ModelInstallFailure.ChecksumMismatch, "SHA-256 $actual, expected ${spec.sha256}")
        }
    }

    private fun unpackAndCommit() {
        val required = spec.unpackedBytes + headroomBytes
        if (!stagingRoot.isDirectory &&
            !stagingRoot.mkdirs()
        ) {
            fail(ModelInstallFailure.Storage, "Cannot create $stagingRoot")
        }
        val available = storage.availableBytes(stagingRoot)
        if (available < required) {
            throw InstallFailure(
                ModelInstallState.Failed(
                    ModelInstallFailure.InsufficientStorage,
                    "Need $required bytes to unpack",
                    required
                )
            )
        }
        val staging = File(stagingRoot, "${spec.id}-${System.nanoTime()}")
        try {
            unpack(staging)
            File(staging, STAMP_FILE).writeText(
                buildJsonObject {
                    put("id", spec.id)
                    put("sha256", spec.sha256)
                }.toString()
            )
            beforeRename()
            if (modelDirectory.exists()) {
                // An older or foreign install: move it aside first, then delete it after the swap.
                val old = File(stagingRoot, "replaced-${System.nanoTime()}")
                Files.move(modelDirectory.toPath(), old.toPath(), StandardCopyOption.ATOMIC_MOVE)
            }
            Files.move(staging.toPath(), modelDirectory.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (error: IOException) {
            staging.deleteRecursively()
            fail(ModelInstallFailure.Storage, "Cannot install: ${error.message}")
        } catch (failure: InstallFailure) {
            staging.deleteRecursively()
            throw failure
        }
        stagingRoot.deleteRecursively()
        discardDownload()
    }

    private fun unpack(staging: File) {
        val root = staging.canonicalFile
        val prefix = "${spec.id}/"
        val limit = spec.unpackedBytes * 2
        var total = 0L
        var files = 0
        try {
            ZipFile(partFile).use { zip ->
                for (entry in zip.entries()) {
                    // The official zip holds one top-level directory named after the model.
                    val name = entry.name.removePrefix(prefix)
                    if (name.isEmpty()) continue
                    val target = File(root, name).canonicalFile
                    if (!target.path.startsWith(root.path + File.separator)) {
                        fail(ModelInstallFailure.CorruptArchive, "Entry outside the model: ${entry.name}")
                    }
                    if (entry.isDirectory) {
                        target.mkdirs()
                        continue
                    }
                    target.parentFile?.mkdirs()
                    zip.getInputStream(entry).use { input ->
                        FileOutputStream(target).use { output ->
                            val buffer = ByteArray(BUFFER_BYTES)
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                total += count
                                if (total >
                                    limit
                                ) {
                                    fail(ModelInstallFailure.CorruptArchive, "Unpacks to more than $limit bytes")
                                }
                                output.write(buffer, 0, count)
                            }
                        }
                    }
                    files++
                }
            }
        } catch (error: ZipException) {
            discardDownload()
            fail(ModelInstallFailure.CorruptArchive, "Bad zip: ${error.message}")
        } catch (error: java.io.EOFException) {
            discardDownload()
            fail(ModelInstallFailure.CorruptArchive, "Truncated zip: ${error.message}")
        }
        if (files == 0) {
            discardDownload()
            fail(ModelInstallFailure.CorruptArchive, "The zip holds no files")
        }
    }

    private fun partLength() = if (partFile.isFile) partFile.length() else 0L

    private fun readEtag() = etagFile.takeIf(File::isFile)?.readText()?.takeIf(String::isNotBlank)

    private fun discardDownload() {
        partFile.delete()
        etagFile.delete()
    }

    private class InstallFailure(val state: ModelInstallState.Failed) : Exception(state.message)

    private fun fail(reason: ModelInstallFailure, message: String): Nothing =
        throw InstallFailure(ModelInstallState.Failed(reason, message))

    companion object {
        /** Written into the model directory before it is renamed into place. */
        const val STAMP_FILE = ".podwash-model.json"
        const val STAGING_DIRECTORY = "model-staging"
        const val DEFAULT_HEADROOM_BYTES = 50L * 1024 * 1024
        private const val BUFFER_BYTES = 64 * 1024
        private const val PROGRESS_STEP_BYTES = 256L * 1024

        /** The start offset of a `Content-Range: bytes start-end/total` header, or null. */
        internal fun rangeStart(header: String?): Long? =
            header?.let { Regex("""bytes\s+(\d+)-\d+/(\d+|\*)""").find(it) }?.groupValues?.get(1)?.toLongOrNull()

        internal fun sha256(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(BUFFER_BYTES)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
