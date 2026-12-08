package com.barrandfarm.podwash.analysis.decode

import android.media.MediaExtractor
import android.media.MediaFormat
import com.barrandfarm.podwash.analysis.AnalysisArtifactStore
import com.barrandfarm.podwash.analysis.PcmSource
import com.barrandfarm.podwash.analysis.SourceUnavailableException
import com.barrandfarm.podwash.analysis.WavPcmSource
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Turns a downloaded episode into the 16 kHz mono WAV that [WavPcmSource] reads.
 *
 * A file that is already 16 kHz mono PCM WAV is used in place. Anything else (MP3, AAC/M4A) is
 * decoded once by [PodcastPcmDecoder] into `<directory>/decoded.wav`. A stamp of the source's size
 * and modification time is written next to it, so a retry or a recreated process reuses the
 * decode instead of repeating it. Its file size and mtime then stay fixed, which keeps the
 * analysis checkpoint's source fingerprint valid across attempts. The original download is never
 * modified. Call [discard] once the analysis is committed: the decoded copy is about 115 MB per
 * hour and playback uses the original.
 */
class DecodedAudioCache(
    private val directory: File,
    private val decoder: PodcastPcmDecoder = PodcastPcmDecoder(),
    private val headroomBytes: Long = 32L shl 20
) {
    data class Prepared(
        val wav: File,
        val decoded: Boolean,
        val reused: Boolean,
        val decodeNanos: Long,
        /** Part of [decodeNanos] spent resampling and writing, from [DecodeResult.resampleNanos]. */
        val resampleNanos: Long = 0
    )

    class InsufficientSpaceException(val required: Long, val available: Long) :
        Exception("Decoding needs $required bytes; $available available")

    private val wav = File(directory, WAV)
    private val stamp = File(directory, STAMP)

    /** What [open] returned: the PCM to analyze and whether it is (being) decoded. */
    data class Opened(
        val source: PcmSource,
        val decoded: Boolean,
        val reused: Boolean,
        /** Set when decoding runs alongside recognition; read [StreamingDecodedSource.stats] afterward. */
        val streaming: StreamingDecodedSource?
    )

    /**
     * Returns PCM for [source] without waiting for a decode. A plain 16 kHz WAV is read in place.
     * A finished cached decode is reused. Otherwise a [StreamingDecodedSource] decodes while it is
     * read. Throws [SourceUnavailableException] or [InsufficientSpaceException].
     */
    fun open(source: File): Opened {
        if (!source.isFile) throw SourceUnavailableException("$source does not exist")
        if (isPlainWav(source)) return Opened(WavPcmSource(source), decoded = false, reused = false, streaming = null)
        val expectedStamp = "${source.length()}:${source.lastModified()}"
        val fingerprint = StreamingDecodedSource.fingerprintFor(expectedStamp)
        if (wav.isFile && stamp.isFile && stamp.readText() == expectedStamp) {
            val finished = WavPcmSource(wav)
            val stable = object : PcmSource by finished {
                override val fingerprint = fingerprint
            }
            return Opened(stable, decoded = true, reused = true, streaming = null)
        }
        discard()
        check(directory.isDirectory || directory.mkdirs()) { "Cannot create $directory" }
        val estimate = estimatedBytes(source)
        val required = estimate + headroomBytes
        val available = directory.usableSpace
        if (available < required) throw InsufficientSpaceException(required, available)
        val streaming = StreamingDecodedSource(source, directory, expectedStamp, decoder, estimate - HEADER_BYTES)
        return Opened(streaming, decoded = true, reused = false, streaming = streaming)
    }

    /** Blocking. Throws [UnsupportedAudioException], [SourceUnavailableException], or [InsufficientSpaceException]. */
    fun prepare(source: File, isCancelled: () -> Boolean = { false }): Prepared {
        if (!source.isFile) throw SourceUnavailableException("$source does not exist")
        if (isPlainWav(source)) return Prepared(source, decoded = false, reused = false, decodeNanos = 0)
        val expectedStamp = "${source.length()}:${source.lastModified()}"
        if (wav.isFile && stamp.isFile && stamp.readText() == expectedStamp) {
            return Prepared(wav, decoded = true, reused = true, decodeNanos = 0)
        }
        discard()
        check(directory.isDirectory || directory.mkdirs()) { "Cannot create $directory" }
        val required = estimatedBytes(source) + headroomBytes
        val available = directory.usableSpace
        if (available < required) throw InsufficientSpaceException(required, available)

        val partial = File(directory, PARTIAL)
        val started = System.nanoTime()
        var samples = 0L
        var result: DecodeResult? = null
        RandomAccessFile(partial, "rw").use { raw ->
            raw.setLength(0)
            raw.write(ByteArray(HEADER_BYTES))
            val out = BufferedOutputStream(FileOutputStream(raw.fd), 1 shl 16)
            var bytes = ByteArray(0)
            result = decoder.decode(source, { pcm, count ->
                if (bytes.size < count * 2) bytes = ByteArray(count * 2)
                for (i in 0 until count) {
                    val v = pcm[i].toInt()
                    bytes[2 * i] = v.toByte()
                    bytes[2 * i + 1] = (v shr 8).toByte()
                }
                out.write(bytes, 0, count * 2)
                samples += count
            }, isCancelled)
            out.flush()
            raw.seek(0)
            raw.write(Companion.header(samples * 2))
            raw.fd.sync()
        }
        check(partial.renameTo(wav)) { "Cannot move the decoded audio into place" }
        AnalysisArtifactStore.writeAtomically(stamp, expectedStamp.toByteArray())
        return Prepared(
            wav,
            decoded = true,
            reused = false,
            decodeNanos = System.nanoTime() - started,
            resampleNanos = result?.resampleNanos ?: 0
        )
    }

    fun discard() {
        File(directory, PARTIAL).delete()
        stamp.delete()
        wav.delete()
        // Leave no empty directory behind once the decode is gone (it is recreated on demand).
        directory.delete()
    }

    private fun isPlainWav(file: File): Boolean = try {
        WavPcmSource(file)
        true
    } catch (error: SourceUnavailableException) {
        false
    }

    /** 16 kHz 16-bit mono for the container's duration; falls back to 8x the file size. */
    private fun estimatedBytes(source: File): Long {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(source.absolutePath)
            val durationUs = (0 until extractor.trackCount).map(extractor::getTrackFormat)
                .firstOrNull { it.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true }
                ?.takeIf { it.containsKey(MediaFormat.KEY_DURATION) }
                ?.getLong(MediaFormat.KEY_DURATION)
            if (durationUs != null &&
                durationUs > 0
            ) {
                durationUs * 32_000 / 1_000_000 + HEADER_BYTES
            } else {
                source.length() * 8
            }
        } catch (error: Exception) {
            source.length() * 8
        } finally {
            extractor.release()
        }
    }

    internal companion object {
        const val HEADER_BYTES = 44
        const val WAV = "decoded.wav"
        const val PARTIAL = "decoded.wav.partial"
        const val STAMP = "decoded.stamp"

        fun header(dataBytes: Long): ByteArray = ByteBuffer.allocate(HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".toByteArray()).putInt((36 + dataBytes).toInt()).put("WAVE".toByteArray())
            .put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
            .putInt(16_000).putInt(32_000).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(dataBytes.toInt())
            .array()
    }
}
