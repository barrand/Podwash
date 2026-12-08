package com.barrandfarm.podwash.analysis

import com.barrandfarm.podwash.core.TimedWord
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * An on-device speech recognizer. The engine is not chosen yet (see the port plan's Phase 1), so
 * the job only sees this interface; Vosk is one adapter.
 */
interface SpeechRecognizerEngine {
    /**
     * Opens a fresh session that decodes 16-bit mono PCM at [sampleRate], starting [startSeconds]
     * into the episode. Every word a session returns is timed from the start of the episode, not
     * from the start of the session, so a resumed decode lines up with the words before it.
     *
     * @throws RecognizerUnavailableException if the model is missing or cannot be loaded.
     */
    fun open(sampleRate: Int, startSeconds: Double): RecognizerSession

    /**
     * Identifies the engine and model, for example `vosk:vosk-model-small-en-us-0.15`. Stored
     * with the transcript: words from another model are never reused for analysis or resumed
     * from a checkpoint (ADR-022 §3).
     */
    val modelId: String
}

interface RecognizerSession : AutoCloseable {
    /** Feeds the first [length] bytes of [pcm]. */
    fun accept(pcm: ByteArray, length: Int): RecognizedChunk

    /** Flushes the words still pending at the end of the audio. */
    fun finish(): List<TimedWord>
}

/**
 * Words finalized by one [RecognizerSession.accept] call. [utteranceEnded] is true when the
 * recognizer holds no partial words afterwards, so a new session could start at this point without
 * losing or splitting a word. Only such points are checkpointed.
 */
data class RecognizedChunk(val words: List<TimedWord>, val utteranceEnded: Boolean)

/** The model is not installed or will not load: retrying will not help. */
class RecognizerUnavailableException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** The audio is missing or in a format the job cannot decode: retrying will not help. */
class SourceUnavailableException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** Decoded 16-bit little-endian mono PCM for one episode. */
interface PcmSource {
    val sampleRate: Int
    val totalBytes: Long

    /** Changes whenever the audio changes, so a checkpoint is only resumed against the same audio. */
    val fingerprint: String

    fun openAt(byteOffset: Long): PcmReader
}

interface PcmReader : AutoCloseable {
    /** Reads up to `buffer.size` bytes, returning -1 at the end of the audio. */
    fun read(buffer: ByteArray): Int
}

/**
 * A 16 kHz mono 16-bit PCM WAV file. Production audio is MP3 or AAC; decoding and resampling it
 * into this form (or a streaming [PcmSource] over MediaCodec) is not built yet.
 */
class WavPcmSource(private val file: File) : PcmSource {
    private val dataStart: Long
    override val sampleRate = 16_000
    override val totalBytes: Long
    override val fingerprint: String

    init {
        try {
            RandomAccessFile(file, "r").use { wav ->
                if (wav.tag() != "RIFF") throw SourceUnavailableException("$file is not a WAV file")
                wav.skipBytes(4)
                if (wav.tag() != "WAVE") throw SourceUnavailableException("$file is not a WAV file")
                var formatOk = false
                var found: Pair<Long, Long>? = null
                while (found == null && wav.filePointer + 8 <= wav.length()) {
                    val tag = wav.tag()
                    val size = Integer.toUnsignedLong(Integer.reverseBytes(wav.readInt()))
                    val start = wav.filePointer
                    when (tag) {
                        "fmt " -> {
                            val encoding = wav.le16()
                            val channels = wav.le16()
                            val rate = Integer.reverseBytes(wav.readInt())
                            wav.skipBytes(6)
                            val bits = wav.le16()
                            if (encoding != 1 || channels != 1 || rate != sampleRate || bits != 16) {
                                throw SourceUnavailableException("$file is not 16 kHz mono 16-bit PCM")
                            }
                            formatOk = true
                        }
                        "data" -> {
                            if (!formatOk) throw SourceUnavailableException("$file has data before its format")
                            found = start to minOf(size, wav.length() - start) / 2 * 2
                        }
                    }
                    wav.seek(start + size + size % 2)
                }
                val (start, size) = found ?: throw SourceUnavailableException("$file has no audio data")
                dataStart = start
                totalBytes = size
            }
        } catch (error: SourceUnavailableException) {
            throw error
        } catch (error: IOException) {
            throw SourceUnavailableException("Cannot read $file", error)
        }
        fingerprint = "wav:${file.length()}:${file.lastModified()}"
    }

    override fun openAt(byteOffset: Long): PcmReader {
        require(byteOffset in 0..totalBytes)
        val input = RandomAccessFile(file, "r").apply { seek(dataStart + byteOffset) }
        return object : PcmReader {
            private var remaining = totalBytes - byteOffset
            override fun read(buffer: ByteArray): Int {
                if (remaining <= 0) return -1
                val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                if (count > 0) remaining -= count
                return count
            }
            override fun close() = input.close()
        }
    }

    private fun RandomAccessFile.tag(): String = ByteArray(4).also(::readFully).toString(Charsets.US_ASCII)
    private fun RandomAccessFile.le16(): Int = java.lang.Short.reverseBytes(readShort()).toInt() and 0xffff
}

/** Free space where artifacts are written. */
fun interface StorageProbe {
    fun availableBytes(directory: File): Long

    companion object {
        val UsableSpace = StorageProbe { directory ->
            generateSequence(directory) { it.parentFile }.firstOrNull(File::exists)?.usableSpace ?: 0L
        }
    }
}
