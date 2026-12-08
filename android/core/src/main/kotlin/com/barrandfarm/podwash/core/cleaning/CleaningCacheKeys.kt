package com.barrandfarm.podwash.core.cleaning

import java.security.MessageDigest

/**
 * Cache identities for analysis artifacts (ADR-005, ADR-013 §3.4, ADR-022, ADR-024), pinned
 * by `contracts/cleaning/cache-invalidation.v1.json`.
 *
 * Android adds an audio revision to the iOS key material: iOS ties caches to the episode
 * ID and deletes them with the download, while Android must never reuse intervals or a
 * transcript computed from a different enclosure. An audio revision is any opaque string
 * that changes with the bytes, for example `sha256:<hex>` or `wav:<length>:<mtime>`.
 */
object CleaningCacheKeys {
    const val INTERVAL_FORMAT = "interval-format:v2"
    const val TRANSCRIPT_FORMAT_VERSION = 1

    /** Sorted normalized target words joined by `\n` (iOS `IntervalCache.fingerprint`). */
    fun wordFingerprint(targetWords: Iterable<String>): String =
        WordMatcher.normalizedTargetSet(targetWords).sorted().joinToString("\n")

    /**
     * Filesystem-safe stem for an episode ID (iOS `DownloadPaths.fileNameStem`): the ID
     * itself when it has 1–128 characters and no `/`, `:`, `\` or `..`; otherwise
     * `ep-` plus the SHA-256 of the ID. Length counts Unicode code points (iOS counts
     * grapheme clusters), which only differs for IDs with combining marks or emoji.
     */
    fun episodeStem(episodeId: String): String {
        val safe = episodeId.isNotEmpty() &&
            episodeId.codePointCount(0, episodeId.length) <= 128 &&
            ".." !in episodeId &&
            episodeId.none { it == '/' || it == ':' || it == '\\' }
        return if (safe) episodeId else "ep-" + sha256Hex(episodeId)
    }

    /** Lowercase hex SHA-256 of the UTF-8 bytes. (`java.util.HexFormat` needs Android API 34.) */
    internal fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        val out = StringBuilder(digest.size * 2)
        for (byte in digest) {
            val value = byte.toInt() and 0xff
            out.append(HEX[value ushr 4]).append(HEX[value and 0x0f])
        }
        return out.toString()
    }

    private const val HEX = "0123456789abcdef"
}

/**
 * Identity of a derived interval list. Two keys with equal [material] for the same episode
 * may share a cached record; any difference is a miss. The cleaning action is not part
 * of the key: it is applied to cached intervals at playback.
 */
data class IntervalCacheKey(
    val episodeId: String,
    val audioRevision: String,
    val targetWords: Set<String>,
    val asrModelId: String,
    val segmenterVersion: String,
    val skipPreset: SkipPreset
) {
    val wordFingerprint: String get() = CleaningCacheKeys.wordFingerprint(targetWords)

    val material: String
        get() = wordFingerprint +
            "\n" + CleaningCacheKeys.INTERVAL_FORMAT +
            "\nsegmenter:" + segmenterVersion +
            "\nskip-preset:" + skipPreset.rawValue +
            "\nasr-model:" + asrModelId +
            "\naudio:" + audioRevision

    val digest: String get() = CleaningCacheKeys.sha256Hex(material)

    /** `<episode stem>__<digest>.json`; every key of an episode shares the `<stem>__` prefix. */
    val fileName: String get() = filePrefix(episodeId) + digest + ".json"

    fun matches(other: IntervalCacheKey): Boolean = episodeId == other.episodeId && material == other.material

    companion object {
        /** Prefix of all interval files for [episodeId], for deleting them together. */
        fun filePrefix(episodeId: String): String = CleaningCacheKeys.episodeStem(episodeId) + "__"
    }
}

/**
 * What a stored transcript was computed from. There is no word-list token (ADR-022 §3):
 * editing words never hides or invalidates the transcript.
 */
data class TranscriptRevision(
    val audioRevision: String,
    val asrModelId: String,
    val format: Int = CleaningCacheKeys.TRANSCRIPT_FORMAT_VERSION
) {
    /** The stored words may stand in for recognition of [current]. */
    fun isReusableFor(current: TranscriptRevision): Boolean =
        isDisplayableFor(current) && asrModelId == current.asrModelId

    /**
     * The stored words may be shown for [current]: same audio and a known format. A new
     * model keeps the old transcript readable until the new run overwrites it.
     */
    fun isDisplayableFor(current: TranscriptRevision): Boolean =
        format == CleaningCacheKeys.TRANSCRIPT_FORMAT_VERSION &&
            current.format == CleaningCacheKeys.TRANSCRIPT_FORMAT_VERSION &&
            audioRevision == current.audioRevision

    companion object {
        /** One transcript file per episode, overwritten by each terminal analysis. */
        fun fileName(episodeId: String): String = CleaningCacheKeys.episodeStem(episodeId) + ".json"
    }
}
