package com.barrandfarm.podwash.analysis.decode

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import com.barrandfarm.podwash.core.audio.Pcm16Sink
import com.barrandfarm.podwash.core.audio.StreamingResampler
import java.io.File
import java.io.FileDescriptor
import java.nio.ByteOrder
import java.util.concurrent.CancellationException

/** What [PodcastPcmDecoder.decode] did. Times are wall-clock nanoseconds. */
data class DecodeResult(
    val mime: String,
    /** Decoded sample rate; the last one if the stream changed rate. */
    val inputRate: Int,
    val inputChannels: Int,
    /** Decoded frames before resampling. */
    val inputFrames: Long,
    /** 16 kHz mono samples handed to the sink. */
    val outputSamples: Long,
    /** Output format changes that changed the rate or channel count after audio had started. */
    val midStreamFormatChanges: Int,
    val totalNanos: Long,
    /** Time inside the resampler, including the sink's own time. */
    val resampleNanos: Long
) {
    val outputSeconds: Double get() = outputSamples / StreamingResampler.DefaultOutputRate.toDouble()
}

/**
 * Turns a downloaded episode (MP3, AAC/M4A, or anything else the platform extracts and decodes)
 * into the 16 kHz mono 16-bit PCM stream the on-device recognizer consumes.
 *
 * Streams: compressed samples go from [MediaExtractor] to a [MediaCodec] decoder, and each decoded
 * buffer is resampled and handed to the sink before the next one is read, so memory stays bounded
 * whatever the episode length. Handles 16-bit or float decoder output, any channel count (averaged
 * to mono), output format changes, and end of stream.
 *
 * Blocking; call it from a background thread. [isCancelled] is polled between codec operations;
 * when it returns true, or the thread is interrupted, the codec is released and a
 * [CancellationException] is thrown. If the sink throws, the codec is released and the exception
 * propagates. Encoder priming and padding samples (AAC, LAME) are kept: the output timeline is the
 * decoder's timeline, which is also what the player renders.
 */
class PodcastPcmDecoder(
    private val outputRate: Int = StreamingResampler.DefaultOutputRate,
    private val timeoutUs: Long = 10_000
) {
    fun decode(file: File, sink: Pcm16Sink, isCancelled: () -> Boolean = { false }): DecodeResult =
        decode({ setDataSource(file.absolutePath) }, sink, isCancelled)

    fun decode(
        fd: FileDescriptor,
        offset: Long,
        length: Long,
        sink: Pcm16Sink,
        isCancelled: () -> Boolean = {
            false
        }
    ): DecodeResult = decode({ setDataSource(fd, offset, length) }, sink, isCancelled)

    private fun decode(open: MediaExtractor.() -> Unit, sink: Pcm16Sink, isCancelled: () -> Boolean): DecodeResult {
        val started = System.nanoTime()
        val extractor = MediaExtractor()
        try {
            extractor.open()
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: throw UnsupportedAudioException("No audio track")
            extractor.selectTrack(track)
            val trackFormat = extractor.getTrackFormat(track)
            val mime = trackFormat.getString(MediaFormat.KEY_MIME)!!
            val codec = try {
                MediaCodec.createDecoderByType(mime)
            } catch (e: Exception) {
                throw UnsupportedAudioException("No decoder for $mime", e)
            }
            try {
                codec.configure(trackFormat, null, null, 0)
                codec.start()
                val session = Session(trackFormat, sink, isCancelled)
                session.run(extractor, codec)
                return DecodeResult(
                    mime = mime,
                    inputRate = session.rate,
                    inputChannels = session.channels,
                    inputFrames = session.inputFrames,
                    outputSamples = session.outputSamples,
                    midStreamFormatChanges = session.formatChanges,
                    totalNanos = System.nanoTime() - started,
                    resampleNanos = session.resampleNanos
                )
            } finally {
                codec.release() // also stops a started codec
            }
        } finally {
            extractor.release()
        }
    }

    private inner class Session(
        trackFormat: MediaFormat,
        private val sink: Pcm16Sink,
        private val isCancelled: () -> Boolean
    ) {
        var rate = trackFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var channels = trackFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        var encoding = AudioFormat.ENCODING_PCM_16BIT
        var inputFrames = 0L
        var outputSamples = 0L
        var formatChanges = 0
        var resampleNanos = 0L

        private var resampler: StreamingResampler? = null
        private var shorts = ShortArray(0)
        private var floats = FloatArray(0)

        fun run(extractor: MediaExtractor, codec: MediaCodec) {
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            while (true) {
                checkCancelled()
                // Keep the codec's input queue full without blocking, then drain every ready output.
                // Block (up to timeoutUs) only when neither side moved: feeding one frame and then
                // waiting for its output kept the pipeline one frame deep, which made an hour of
                // MP3 take minutes on the phone.
                var progressed = false
                while (!inputDone) {
                    val fed = feed(extractor, codec, 0) ?: break
                    progressed = true
                    inputDone = fed
                }
                while (true) {
                    val index = codec.dequeueOutputBuffer(info, if (progressed) 0 else timeoutUs)
                    if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        onFormat(codec.outputFormat)
                        progressed = true
                        continue
                    }
                    if (index < 0) break // INFO_TRY_AGAIN_LATER and the deprecated buffers-changed signal.
                    progressed = true
                    val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    try {
                        if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            consume(codec, index, info)
                        }
                    } finally {
                        codec.releaseOutputBuffer(index, false)
                    }
                    if (eos) {
                        resampler?.let(::finishResampler)
                        return
                    }
                }
            }
        }

        /**
         * Queues one compressed sample, or end of stream. Returns null when no input buffer was free
         * within [timeout], true once end of stream is queued, false otherwise.
         */
        private fun feed(extractor: MediaExtractor, codec: MediaCodec, timeout: Long): Boolean? {
            val index = codec.dequeueInputBuffer(timeout)
            if (index < 0) return null
            val size = extractor.readSampleData(codec.getInputBuffer(index)!!, 0)
            return if (size < 0) {
                codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                true
            } else {
                codec.queueInputBuffer(index, 0, size, extractor.sampleTime, 0)
                extractor.advance()
                false
            }
        }

        private fun onFormat(format: MediaFormat) {
            val newRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val newChannels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            val newEncoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                format.getInteger(MediaFormat.KEY_PCM_ENCODING)
            } else {
                AudioFormat.ENCODING_PCM_16BIT
            }
            if (newEncoding != AudioFormat.ENCODING_PCM_16BIT && newEncoding != AudioFormat.ENCODING_PCM_FLOAT) {
                throw UnsupportedAudioException("Unsupported PCM encoding $newEncoding")
            }
            val current = resampler
            if (current != null && (newRate != rate || newChannels != channels)) formatChanges++
            if (current != null && newRate != rate) {
                // Close out the old rate; the new segment continues the same output stream.
                finishResampler(current)
                resampler = null
            }
            rate = newRate
            channels = newChannels
            encoding = newEncoding
        }

        private fun consume(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            val buffer = codec.getOutputBuffer(index) ?: return
            buffer.position(info.offset)
            buffer.limit(info.offset + info.size)
            val resampler = resampler ?: StreamingResampler(rate, outputRate, sink).also { resampler = it }
            val start = System.nanoTime()
            if (encoding == AudioFormat.ENCODING_PCM_FLOAT) {
                val view = buffer.slice().order(ByteOrder.nativeOrder()).asFloatBuffer()
                val n = view.remaining()
                if (floats.size < n) floats = FloatArray(n)
                view.get(floats, 0, n)
                resampler.push(floats, 0, n / channels, channels)
                inputFrames += n / channels
            } else {
                val view = buffer.slice().order(ByteOrder.nativeOrder()).asShortBuffer()
                val n = view.remaining()
                if (shorts.size < n) shorts = ShortArray(n)
                view.get(shorts, 0, n)
                resampler.push(shorts, 0, n / channels, channels)
                inputFrames += n / channels
            }
            resampleNanos += System.nanoTime() - start
        }

        private fun finishResampler(r: StreamingResampler) {
            val start = System.nanoTime()
            r.finish()
            resampleNanos += System.nanoTime() - start
            outputSamples += r.outputSamples
        }

        private fun checkCancelled() {
            if (isCancelled() || Thread.currentThread().isInterrupted) {
                throw CancellationException("Decoding cancelled")
            }
        }
    }
}

class UnsupportedAudioException(message: String, cause: Throwable? = null) : Exception(message, cause)
