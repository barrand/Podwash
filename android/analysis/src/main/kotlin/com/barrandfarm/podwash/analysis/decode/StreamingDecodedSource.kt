package com.barrandfarm.podwash.analysis.decode

import com.barrandfarm.podwash.analysis.AnalysisArtifactStore
import com.barrandfarm.podwash.analysis.PcmReader
import com.barrandfarm.podwash.analysis.PcmSource
import com.barrandfarm.podwash.analysis.SourceUnavailableException
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Decode timings for one streaming decode, for diagnostics. */
data class DecodeStats(
    val decodeNanos: Long,
    val resampleNanos: Long,
    val finished: Boolean,
    val trimmedPrimingFrames: Long = 0
)

/**
 * Decodes a compressed episode on a background thread into `decoded.wav.partial` while the
 * recognizer reads the PCM written so far, so decoding and recognition overlap instead of running
 * one after the other.
 *
 * On the OnePlus 9 the platform MP3 decoder is limited by per-frame IPC with `media.swcodec`, not
 * by CPU. Decoding an hour took 220-445 s, close to the time recognition takes, so running them
 * back to back nearly doubled the total.
 *
 * [fingerprint] is derived from the original file (size and mtime), not from the decoded copy.
 * A checkpoint taken while streaming therefore stays valid when a later attempt reads the finished
 * `decoded.wav` instead. An attempt that finds only a partial decode starts the decode again from
 * the beginning; the reader then waits until the decoder passes the checkpoint.
 *
 * Reads block until the whole buffer is decoded (or the decode ends), so the recognizer gets the
 * same chunks it would from the finished WAV. On December 8 returning partial buffers made the
 * transcript differ by about 20 words from run to run.
 *
 * [totalBytes] is estimated from the container duration until the decode finishes, then exact.
 * Errors on the decoder thread surface from [PcmReader.read]: undecodable audio as
 * [SourceUnavailableException] (permanent), other I/O as [IOException] (retryable). Closing the
 * reader before the end cancels the decode.
 */
class StreamingDecodedSource internal constructor(
    private val source: File,
    private val directory: File,
    private val stampText: String,
    private val decoder: PodcastPcmDecoder,
    private val estimatedDataBytes: Long
) : PcmSource {
    override val sampleRate = 16_000
    override val fingerprint = fingerprintFor(stampText)
    override val totalBytes: Long get() = synchronized(lock) { if (done) written else estimatedDataBytes }

    private val partial = File(directory, DecodedAudioCache.PARTIAL)
    private val wav = File(directory, DecodedAudioCache.WAV)
    private val stamp = File(directory, DecodedAudioCache.STAMP)

    private val lock = Object()
    private var started = false
    private var written = 0L // data bytes visible to readers
    private var done = false
    private var failure: Throwable? = null

    @Volatile private var cancelled = false

    @Volatile private var decodeNanos = 0L

    @Volatile private var resampleNanos = 0L

    @Volatile private var trimmedPrimingFrames = 0L
    private var worker: Thread? = null

    fun stats(): DecodeStats {
        val finished = synchronized(lock) { done }
        return DecodeStats(decodeNanos, resampleNanos, finished, trimmedPrimingFrames)
    }

    override fun openAt(byteOffset: Long): PcmReader {
        require(byteOffset >= 0 && byteOffset % 2 == 0L)
        startDecode()
        val input = RandomAccessFile(partial, "r")
        return object : PcmReader {
            private var position = byteOffset

            override fun read(buffer: ByteArray): Int {
                val available = synchronized(lock) {
                    // Wait for a full buffer, not just some new bytes: the recognizer's output depends
                    // on chunk boundaries, so chunks must be the same as reading the finished file.
                    while (!done && failure == null && written - position < buffer.size) lock.wait(250)
                    failure?.let { throw it.asReadError() }
                    written - position
                }
                if (available <= 0) return -1
                val count = (minOf(buffer.size.toLong(), available).toInt()) and 1.inv()
                input.seek(HEADER_BYTES + position)
                input.readFully(buffer, 0, count)
                position += count
                return count
            }

            override fun close() {
                input.close()
                if (!synchronized(lock) { done }) {
                    cancelled = true
                    worker?.join(5_000)
                }
            }
        }
    }

    private fun startDecode() {
        synchronized(lock) {
            if (started) return
            started = true
        }
        check(directory.isDirectory || directory.mkdirs()) { "Cannot create $directory" }
        // Created here, before any reader opens it.
        val raw = RandomAccessFile(partial, "rw").apply {
            setLength(0)
            write(ByteArray(HEADER_BYTES.toInt()))
        }
        worker = Thread({ decodeInto(raw) }, "episode-decode").apply {
            isDaemon = true
            start()
        }
    }

    private fun decodeInto(raw: RandomAccessFile) {
        val begin = System.nanoTime()
        try {
            raw.use {
                val out = BufferedOutputStream(FileOutputStream(raw.fd), 1 shl 16)
                var bytes = ByteArray(0)
                var total = 0L
                var lastPublished = 0L
                val result = decoder.decode(source, { pcm, count ->
                    if (bytes.size < count * 2) bytes = ByteArray(count * 2)
                    ByteBuffer.wrap(
                        bytes,
                        0,
                        count * 2
                    ).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(pcm, 0, count)
                    out.write(bytes, 0, count * 2)
                    total += count * 2L
                    if (total - lastPublished >= PUBLISH_EVERY_BYTES) {
                        out.flush()
                        lastPublished = total
                        synchronized(lock) {
                            written = total
                            lock.notifyAll()
                        }
                    }
                }, isCancelled = { cancelled })
                out.flush()
                raw.seek(0)
                raw.write(DecodedAudioCache.header(total))
                raw.fd.sync()
                resampleNanos = result.resampleNanos
                trimmedPrimingFrames = result.trimmedPrimingFrames
                if (!partial.renameTo(wav)) throw IOException("Cannot move the decoded audio into place")
                AnalysisArtifactStore.writeAtomically(stamp, stampText.toByteArray())
                decodeNanos = System.nanoTime() - begin
                synchronized(lock) {
                    written = total
                    done = true
                    lock.notifyAll()
                }
            }
        } catch (error: Throwable) {
            decodeNanos = System.nanoTime() - begin
            synchronized(lock) {
                failure = error
                lock.notifyAll()
            }
        }
    }

    private fun Throwable.asReadError(): Throwable = when (this) {
        is UnsupportedAudioException -> SourceUnavailableException(message ?: "Unsupported audio", this)
        is IOException -> this
        is java.util.concurrent.CancellationException -> IOException("Decoding stopped", this)
        else -> IOException("Decoding failed: $this", this)
    }

    internal companion object {
        const val HEADER_BYTES = 44L

        /** About 1 s of 16 kHz audio: often enough that the recognizer rarely waits. */
        const val PUBLISH_EVERY_BYTES = 32_000L

        fun fingerprintFor(stampText: String) = "decoded:$stampText"
    }
}
