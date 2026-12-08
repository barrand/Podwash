package com.barrandfarm.podwash

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Builds the long benchmark WAV on the phone from compressed source files:
 * decodes each one with the platform codec, joins them in order, keeps the
 * first [maxSeconds] and resamples to the 16 kHz mono PCM the recognizers use.
 * This is setup, not part of the timed benchmark window.
 */
internal object FixturePreparation {
    private const val Taps = 32 // per side

    fun prepare(sources: List<File>, output: File, maxSeconds: Int): Map<String, Any> {
        val started = System.nanoTime()
        val partial = File(output.path + ".partial")
        var inputRate = 0
        var resampler: Resampler? = null
        val limit = maxSeconds.toLong() * FixtureAudio.SampleRate
        var written = 0L
        RandomAccessFile(partial, "rw").use { raw ->
            raw.setLength(0)
            raw.write(ByteArray(44))
            val out = BufferedOutputStream(FileOutputStream(raw.fd), 1 shl 16)
            val sample = ByteArray(2)
            val emit: (Float) -> Boolean = { value ->
                if (written < limit) {
                    val pcm = (value * 32768f).roundToInt().coerceIn(-32768, 32767)
                    sample[0] = pcm.toByte(); sample[1] = (pcm shr 8).toByte()
                    out.write(sample)
                    written++
                }
                written < limit
            }
            sources@ for (source in sources) {
                val more = decode(source) { rate, mono ->
                    if (resampler == null) {
                        inputRate = rate
                        resampler = Resampler(rate, FixtureAudio.SampleRate, Taps)
                    }
                    require(rate == inputRate) { "All sources must share one sample rate." }
                    resampler!!.push(mono, emit)
                }
                if (!more) break@sources
            }
            resampler?.flush(emit)
            out.flush()
            writeHeader(raw, written * 2)
            raw.fd.sync()
        }
        check(partial.renameTo(output)) { "Could not move the prepared fixture into place." }
        return mapOf(
            "input_rate" to inputRate,
            "output_samples" to written,
            "output_seconds" to written / FixtureAudio.SampleRate.toDouble(),
            "prepare_ms" to (System.nanoTime() - started) / 1_000_000.0,
        )
    }

    /** Calls [onPcm] with mono float PCM; stops early when it returns false. */
    private fun decode(file: File, onPcm: (Int, FloatArray) -> Boolean): Boolean {
        val extractor = MediaExtractor().apply { setDataSource(file.absolutePath) }
        try {
            val track = (0 until extractor.trackCount).first {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("audio/")
            }
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            val codec = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
            try {
                codec.configure(format, null, null, 0)
                codec.start()
                var rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                var inputDone = false
                val info = MediaCodec.BufferInfo()
                while (true) {
                    if (!inputDone) {
                        val index = codec.dequeueInputBuffer(10_000)
                        if (index >= 0) {
                            val size = extractor.readSampleData(codec.getInputBuffer(index)!!, 0)
                            if (size < 0) {
                                codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                codec.queueInputBuffer(index, 0, size, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                        }
                    }
                    val index = codec.dequeueOutputBuffer(info, 10_000)
                    when {
                        index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val changed = codec.outputFormat
                            rate = changed.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            channels = changed.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            if (changed.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                                require(changed.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_16BIT)
                            }
                        }
                        index >= 0 -> {
                            val buffer = codec.getOutputBuffer(index)!!
                            val mono = toMono(buffer, info, channels)
                            codec.releaseOutputBuffer(index, false)
                            if (mono.isNotEmpty() && !onPcm(rate, mono)) return false
                            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return true
                        }
                    }
                }
            } finally {
                codec.release()
            }
        } finally {
            extractor.release()
        }
    }

    private fun toMono(buffer: ByteBuffer, info: MediaCodec.BufferInfo, channels: Int): FloatArray {
        val shorts = buffer.duplicate().apply { position(info.offset); limit(info.offset + info.size) }
            .slice().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val frames = shorts.remaining() / channels
        return FloatArray(frames) { frame ->
            var sum = 0f
            for (c in 0 until channels) sum += shorts.get(frame * channels + c)
            sum / channels / 32768f
        }
    }

    private fun writeHeader(file: RandomAccessFile, dataBytes: Long) {
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".toByteArray()).putInt((36 + dataBytes).toInt()).put("WAVE".toByteArray())
            .put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1)
            .putInt(FixtureAudio.SampleRate).putInt(FixtureAudio.SampleRate * 2).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(dataBytes.toInt())
        file.seek(0)
        file.write(header.array())
    }
}

/** Streaming Blackman-windowed sinc resampler with a 0.9 x output-Nyquist cutoff. */
private class Resampler(from: Int, to: Int, private val taps: Int) {
    private val step: Long // input advance per output, in units of 1/phases
    private val phases: Int
    private val table: Array<FloatArray>
    private var pending = FloatArray(1 shl 16)
    private var count = taps // leading zeros so the first output is centered
    private var base = -taps.toLong() // absolute input index of pending[0]
    private var outIndex = 0L

    init {
        val g = gcd(from, to)
        phases = to / g
        step = (from / g).toLong()
        val cutoff = 0.9 * minOf(1.0, to.toDouble() / from)
        table = Array(phases) { phase ->
            val frac = phase.toDouble() / phases
            FloatArray(2 * taps) { j -> kernel(frac + taps - 1 - j, cutoff).toFloat() }
        }
    }

    fun push(input: FloatArray, emit: (Float) -> Boolean): Boolean {
        if (count + input.size > pending.size) pending = pending.copyOf(maxOf(pending.size * 2, count + input.size))
        input.copyInto(pending, count)
        count += input.size
        return drain(emit)
    }

    fun flush(emit: (Float) -> Boolean) {
        push(FloatArray(taps), emit)
    }

    private fun drain(emit: (Float) -> Boolean): Boolean {
        while (true) {
            val position = outIndex * step
            val center = position / phases
            if (center + taps >= base + count) break
            val weights = table[(position % phases).toInt()]
            val first = (center - taps + 1 - base).toInt()
            var sum = 0f
            for (j in 0 until 2 * taps) {
                val i = first + j
                if (i in 0 until count) sum += pending[i] * weights[j]
            }
            outIndex++
            if (!emit(sum)) return false
        }
        val nextCenter = outIndex * step / phases
        val keepFrom = (nextCenter - taps + 1 - base).toInt().coerceIn(0, count)
        if (keepFrom > 0) {
            pending.copyInto(pending, 0, keepFrom, count)
            count -= keepFrom
            base += keepFrom
        }
        return true
    }

    private fun kernel(x: Double, cutoff: Double): Double {
        if (x <= -taps || x >= taps) return 0.0
        val sinc = if (x == 0.0) 1.0 else sin(PI * cutoff * x) / (PI * cutoff * x)
        val w = (x + taps) / (2.0 * taps)
        return cutoff * sinc * (0.42 - 0.5 * cos(2 * PI * w) + 0.08 * cos(4 * PI * w))
    }

    private tailrec fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)
}
