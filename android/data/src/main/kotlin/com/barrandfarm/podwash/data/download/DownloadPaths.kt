package com.barrandfarm.podwash.data.download

import com.barrandfarm.podwash.core.model.EpisodeKey
import java.io.File
import java.security.MessageDigest

/**
 * Deterministic file names for episode audio (after iOS `DownloadPaths`, ADR-008).
 * The stem is always a hash of the whole [EpisodeKey]: guids may contain `/` or
 * `:`, and two feeds may reuse one guid.
 */
object DownloadPaths {
    val AUDIO_EXTENSIONS = listOf("m4a", "mp3", "mp4", "aac", "wav", "mpeg", "ogg", "opus")
    const val DIRECTORY_NAME = "downloads"

    /** App-private, not the cache: the system must not evict downloaded episodes. */
    fun directory(filesDir: File) = File(filesDir, DIRECTORY_NAME)

    /** `ep-` plus 128 bits of SHA-256 over `feedUrl + "\n" + episodeId`. */
    fun fileNameStem(key: EpisodeKey): String =
        "ep-" + sha256Hex((key.feedUrl + "\n" + key.episodeId).toByteArray()).take(32)

    fun extensionFor(remoteUrl: String): String {
        val path = remoteUrl.substringBefore('?').substringBefore('#').substringAfterLast('/')
        val ext = path.substringAfterLast('.', "").lowercase()
        return if (ext in AUDIO_EXTENSIONS) ext else "m4a"
    }

    fun fileName(stem: String, remoteUrl: String) = "$stem.${extensionFor(remoteUrl)}"

    fun partialName(finalName: String) = "$finalName.part"

    fun metaName(finalName: String) = "$finalName.part.meta"

    internal fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
