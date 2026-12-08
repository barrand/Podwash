package com.barrandfarm.podwash.analysis

import com.barrandfarm.podwash.core.TimedWord
import com.barrandfarm.podwash.core.cleaning.CensorInterval
import com.barrandfarm.podwash.core.cleaning.CleaningJson
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

/**
 * A transcript and its censor intervals, as committed for one version of an episode's audio.
 *
 * [asrModelId] says which recognizer produced [words]; [wordFingerprint] is the normalized word
 * list the [intervals] were built from (`CleaningCacheKeys.wordFingerprint`). Intervals are stored
 * in the shared iOS JSON form with action `mute`; playback applies the user's current action with
 * `IntervalBuilder.applyActions`, so changing the action never needs re-analysis.
 */
data class CommittedArtifacts(
    val sourceFingerprint: String,
    val words: List<TimedWord>,
    val intervals: List<CensorInterval>,
    val asrModelId: String,
    val wordFingerprint: String
)

/** Decoding progress that survives the process: words before [resumeByteOffset] are final. */
data class Checkpoint(val sourceFingerprint: String, val resumeByteOffset: Long, val words: List<TimedWord>)

/** Serialized artifacts waiting for a storage check before [AnalysisArtifactStore.commit]. */
class PendingCommit internal constructor(
    internal val artifacts: CommittedArtifacts,
    internal val transcript: ByteArray,
    internal val intervals: ByteArray
) {
    val sizeBytes: Long get() = transcript.size.toLong() + intervals.size
}

/**
 * Per-episode analysis files. Pure JVM, so the crash-safety rules are tested without a device.
 *
 * ```
 * <root>/<sha256(episodeId)>/
 *     commit.json              marker naming the live generation and each file's size and SHA-256
 *     gen-<n>/transcript.json
 *     gen-<n>/intervals.json
 *     partial/checkpoint.json  decoding progress; deleted on commit or user cancellation
 * ```
 *
 * Every file is written to a `.tmp` sibling, fsynced, then renamed over its target. A commit writes
 * a new generation's files first and the marker last, so the marker swap is the single atomic step:
 * a crash at any point leaves either the old marker (and the old generation it names) or the new
 * one. [readCommitted] treats anything the marker does not vouch for, byte for byte, as absent.
 *
 * One job per episode at a time; the worker enforces this with unique work.
 */
class AnalysisArtifactStore(private val root: File) {

    fun jobDirectory(episodeId: String): File = File(root, sha256(episodeId.toByteArray()).take(32))

    fun readCommitted(episodeId: String): CommittedArtifacts? = try {
        val dir = jobDirectory(episodeId)
        val marker = parse(File(dir, MARKER).readBytes())
        require(marker.int("format") == FORMAT)
        val generation = File(dir, "gen-${marker.long("generation")}")
        val files = marker.getValue("files").jsonObject
        val transcript = verified(File(generation, TRANSCRIPT), files.getValue("transcript").jsonObject)
        val intervals = verified(File(generation, INTERVALS), files.getValue("intervals").jsonObject)
        CommittedArtifacts(
            sourceFingerprint = marker.string("source"),
            words = parse(transcript).getValue("words").jsonArray.map(::decodeWord),
            intervals = CleaningJson.decodeIntervals(parse(intervals).getValue("intervals").toString())
                ?: throw IOException("Unreadable intervals"),
            asrModelId = marker.string("asr_model"),
            wordFingerprint = marker.string("word_fingerprint")
        )
    } catch (_: Exception) {
        // Missing, truncated, tampered with or from another format: not committed.
        null
    }

    fun readCheckpoint(episodeId: String): Checkpoint? = try {
        val json = parse(File(jobDirectory(episodeId), CHECKPOINT).readBytes())
        require(json.int("format") == FORMAT)
        Checkpoint(
            sourceFingerprint = json.string("source"),
            resumeByteOffset = json.long("resume_byte_offset").also { require(it >= 0) },
            words = json.getValue("words").jsonArray.map(::decodeWord)
        )
    } catch (_: Exception) {
        null
    }

    fun writeCheckpoint(episodeId: String, checkpoint: Checkpoint) {
        val json = buildJsonObject {
            put("format", FORMAT)
            put("source", checkpoint.sourceFingerprint)
            put("resume_byte_offset", checkpoint.resumeByteOffset)
            put("words", encodeWords(checkpoint.words))
        }
        writeAtomically(File(jobDirectory(episodeId), CHECKPOINT), json.toString().toByteArray())
    }

    fun prepare(
        sourceFingerprint: String,
        words: List<TimedWord>,
        intervals: List<CensorInterval>,
        asrModelId: String,
        wordFingerprint: String
    ): PendingCommit {
        val transcript = buildJsonObject {
            put("format", FORMAT)
            put("words", encodeWords(words))
        }
        val intervalJson = buildJsonObject {
            put("format", FORMAT)
            put("intervals", Json.parseToJsonElement(CleaningJson.encodeIntervals(intervals)))
        }
        return PendingCommit(
            CommittedArtifacts(sourceFingerprint, words, intervals, asrModelId, wordFingerprint),
            transcript.toString().toByteArray(),
            intervalJson.toString().toByteArray()
        )
    }

    /** Makes [pending] the episode's committed artifacts, then removes older generations and partials. */
    fun commit(episodeId: String, pending: PendingCommit): CommittedArtifacts {
        val dir = jobDirectory(episodeId)
        val current = generations(dir).maxOrNull() ?: 0L
        val generation = File(dir, "gen-${current + 1}")
        generation.deleteRecursively()
        try {
            writeAtomically(File(generation, TRANSCRIPT), pending.transcript)
            writeAtomically(File(generation, INTERVALS), pending.intervals)
            val marker = buildJsonObject {
                put("format", FORMAT)
                put("generation", current + 1)
                put("source", pending.artifacts.sourceFingerprint)
                put("asr_model", pending.artifacts.asrModelId)
                put("word_fingerprint", pending.artifacts.wordFingerprint)
                put(
                    "files",
                    buildJsonObject {
                        put("transcript", describe(pending.transcript))
                        put("intervals", describe(pending.intervals))
                    }
                )
            }
            writeAtomically(File(dir, MARKER), marker.toString().toByteArray())
        } catch (error: Throwable) {
            generation.deleteRecursively()
            throw error
        }
        // The new marker is durable; anything else is now garbage.
        generations(dir).filter { it != current + 1 }.forEach { File(dir, "gen-$it").deleteRecursively() }
        File(dir, PARTIAL).deleteRecursively()
        return pending.artifacts
    }

    /** Removes decoding progress, leaving committed artifacts untouched. */
    fun discardPartials(episodeId: String) {
        val dir = jobDirectory(episodeId)
        File(dir, PARTIAL).deleteRecursively()
        removeTemporaryFiles(dir)
    }

    /**
     * Cleans up after a process that died mid-write: `.tmp` files and generations the marker does
     * not name. Call before resuming.
     */
    fun recover(episodeId: String) {
        val dir = jobDirectory(episodeId)
        removeTemporaryFiles(dir)
        val live = try {
            parse(File(dir, MARKER).readBytes()).long("generation")
        } catch (_: Exception) {
            null
        }
        generations(dir).filter { it != live }.forEach { File(dir, "gen-$it").deleteRecursively() }
    }

    private fun removeTemporaryFiles(dir: File) {
        dir.walkBottomUp().filter { it.isFile && it.name.endsWith(TMP) }.forEach { it.delete() }
    }

    private fun generations(dir: File): List<Long> = dir.listFiles()?.mapNotNull {
        it.name.removePrefix("gen-").takeIf { _ -> it.name.startsWith("gen-") }?.toLongOrNull()
    }
        ?: emptyList()

    private fun describe(bytes: ByteArray) = buildJsonObject {
        put("bytes", bytes.size)
        put("sha256", sha256(bytes))
    }

    private fun verified(file: File, expected: JsonObject): ByteArray {
        val bytes = file.readBytes()
        require(bytes.size.toLong() == expected.long("bytes"))
        require(sha256(bytes) == expected.string("sha256"))
        return bytes
    }

    private fun encodeWords(words: List<TimedWord>): JsonArray = buildJsonArray {
        words.forEach {
            add(
                buildJsonObject {
                    put("word", it.word)
                    put("start", it.start)
                    put("end", it.end)
                }
            )
        }
    }

    private fun decodeWord(element: kotlinx.serialization.json.JsonElement): TimedWord {
        val o = element.jsonObject
        return TimedWord(o.string("word"), o.double("start"), o.double("end"))
    }

    internal companion object {
        /** 2: intervals carry action and source; the marker names the model and word list. */
        const val FORMAT = 2
        const val MARKER = "commit.json"
        const val TRANSCRIPT = "transcript.json"
        const val INTERVALS = "intervals.json"
        const val PARTIAL = "partial"
        const val CHECKPOINT = "$PARTIAL/checkpoint.json"
        const val TMP = ".tmp"

        fun parse(bytes: ByteArray): JsonObject = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
        fun JsonObject.string(key: String) = getValue(key).jsonPrimitive.also { require(it.isString) }.content
        fun JsonObject.long(key: String) = getValue(key).jsonPrimitive.long
        fun JsonObject.int(key: String) = getValue(key).jsonPrimitive.int
        fun JsonObject.double(key: String) = getValue(key).jsonPrimitive.double

        fun sha256(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

        /** Write to a temp sibling, fsync it, rename it over [target], then fsync the directory. */
        fun writeAtomically(target: File, bytes: ByteArray) {
            val parent = target.absoluteFile.parentFile ?: throw IOException("$target has no parent directory")
            if (!parent.isDirectory && !parent.mkdirs()) throw IOException("Cannot create $parent")
            val temp = File(parent, target.name + TMP)
            try {
                FileOutputStream(temp).use { out ->
                    out.write(bytes)
                    out.fd.sync()
                }
                try {
                    Files.move(
                        temp.toPath(),
                        target.toPath(),
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING
                    )
                } catch (_: AtomicMoveNotSupportedException) {
                    throw IOException("Atomic rename is not supported for $target")
                }
            } catch (error: Throwable) {
                temp.delete()
                throw error
            }
            syncDirectory(parent)
        }

        /** Makes the rename durable on Linux (Android). Other platforms cannot open a directory; skip. */
        fun syncDirectory(dir: File) {
            try {
                FileChannel.open(dir.toPath(), StandardOpenOption.READ).use { it.force(true) }
            } catch (_: IOException) {
            }
        }
    }
}
