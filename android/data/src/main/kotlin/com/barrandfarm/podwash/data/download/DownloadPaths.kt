package com.barrandfarm.podwash.data.download

import java.io.File
import java.security.MessageDigest

/**
 * Deterministic file names for episode audio (iOS `DownloadPaths`, ADR-008).
 * RSS guids may contain `/` or `:`, so unsafe ids are hashed.
 */
object DownloadPaths {
    val AUDIO_EXTENSIONS = listOf("m4a", "mp3", "mp4", "aac", "wav", "mpeg", "ogg", "opus")
    const val DIRECTORY_NAME = "downloads"

    /** App-private, not the cache: the system must not evict downloaded episodes. */
    fun directory(filesDir: File) = File(filesDir, DIRECTORY_NAME)

    fun isPathSafe(episodeId: String): Boolean =
        episodeId.isNotEmpty() && episodeId.length <= 128 && !episodeId.contains("..") &&
            episodeId.none { it == '/' || it == ':' || it == '\\' || it.isISOControl() } &&
            !episodeId.startsWith(".")

    fun fileNameStem(episodeId: String): String =
        if (isPathSafe(episodeId)) episodeId else "ep-" + sha256Hex(episodeId.toByteArray())

    fun extensionFor(remoteUrl: String): String {
        val path = remoteUrl.substringBefore('?').substringBefore('#').substringAfterLast('/')
        val ext = path.substringAfterLast('.', "").lowercase()
        return if (ext in AUDIO_EXTENSIONS) ext else "m4a"
    }

    fun fileName(episodeId: String, remoteUrl: String) = "${fileNameStem(episodeId)}.${extensionFor(remoteUrl)}"

    fun partialName(finalName: String) = "$finalName.part"

    fun metaName(finalName: String) = "$finalName.part.meta"

    internal fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
