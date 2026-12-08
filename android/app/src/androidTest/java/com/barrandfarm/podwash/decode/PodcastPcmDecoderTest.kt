package com.barrandfarm.podwash.decode

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import androidx.test.platform.app.InstrumentationRegistry
import com.barrandfarm.podwash.FixtureAudio
import com.barrandfarm.podwash.analysis.decode.PodcastPcmDecoder
import com.barrandfarm.podwash.analysis.decode.UnsupportedAudioException
import com.barrandfarm.podwash.core.audio.Pcm16Sink
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/**
 * Decodes small fixtures through the production path. The AAC fixture is generated on the device
 * with the platform encoder, so the test needs no binary in the repo.
 */
class PodcastPcmDecoderTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private lateinit var dir: File

    private class Collect : Pcm16Sink {
        val bytes = ByteArrayOutputStream()
        var count = 0
        override fun write(samples: ShortArray, count: Int) {
            for (i in 0 until count) {
                bytes.write(samples[i].toInt() and 0xff)
                bytes.write(samples[i].toInt() shr 8 and 0xff)
            }
            this.count += count
        }
        fun samples(): ShortArray {
            val buffer = ByteBuffer.wrap(bytes.toByteArray()).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            return ShortArray(buffer.remaining()).also(buffer::get)
        }
    }

    @Before
    fun setUp() {
        dir = File(instrumentation.targetContext.cacheDir, "decode-test").apply {
            deleteRecursively()
            mkdirs()
        }
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    @Test
    fun stereoAacAt44kHzBecomes16kHzMonoTone() {
        val seconds = 3
        val m4a = File(dir, "tone.m4a")
        encodeAacTone(m4a, rate = 44_100, channels = 2, seconds = seconds, hz = 1_000.0, amplitude = 0.5)
        val sink = Collect()

        val result = PodcastPcmDecoder().decode(m4a, sink)

        assertEquals("audio/mp4a-latm", result.mime)
        assertEquals(44_100, result.inputRate)
        assertEquals(2, result.inputChannels)
        assertEquals(sink.count.toLong(), result.outputSamples)
        // AAC adds priming and padding (a few thousand frames at most).
        assertEquals(seconds * 16_000.0, result.outputSamples.toDouble(), 16_000 * 0.25)
        val out = sink.samples()
        val (amplitude, residual) = fitTone(out, 16_000, 1_000.0, 8_000, 8_000 + 16_000)
        assertEquals(0.5, amplitude, 0.05)
        assertTrue("residual $residual", residual < 0.02)
    }

    @Test
    fun sixteenKhzWavPassesThroughUnchanged() {
        val wav = File(dir, "speech-pangram.wav")
        instrumentation.context.assets.open("speech-pangram.wav").use { input ->
            wav.outputStream().use(input::copyTo)
        }
        val header = FixtureAudio.read(wav)
        val expected = ShortArray(header.dataSize / 2)
        RandomAccessFile(wav, "r").use { file ->
            val bytes = ByteArray(header.dataSize)
            file.seek(header.dataStart)
            file.readFully(bytes)
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(expected)
        }
        val sink = Collect()

        val result = PodcastPcmDecoder().decode(wav, sink)

        assertEquals(16_000, result.inputRate)
        assertArrayEquals(expected, sink.samples())
    }

    @Test
    fun cancellationStopsDecodingAndReleasesTheCodec() {
        val m4a = File(dir, "long.m4a")
        encodeAacTone(m4a, rate = 48_000, channels = 1, seconds = 10, hz = 440.0, amplitude = 0.3)
        var written = 0
        try {
            PodcastPcmDecoder().decode(m4a, { _, n -> written += n }, isCancelled = { written >= 16_000 })
            fail("Expected cancellation")
        } catch (expected: CancellationException) {
            // Stopped soon after the first second, not at the end of the file.
            assertTrue("wrote $written", written in 16_000 until 16_000 * 5)
        }
        // Codec resources were released: a second full decode still works.
        val again = PodcastPcmDecoder().decode(m4a, { _, _ -> })
        assertEquals(10 * 16_000.0, again.outputSamples.toDouble(), 16_000 * 0.25)
    }

    @Test
    fun fileWithoutAudioIsRejected() {
        val text = File(dir, "not-audio.mp3").apply { writeText("not audio") }
        try {
            PodcastPcmDecoder().decode(text, { _, _ -> })
            fail("Expected failure")
        } catch (expected: Exception) {
            // MediaExtractor throws IOException for unreadable data; no track gives UnsupportedAudioException.
        }
    }

    private fun fitTone(x: ShortArray, rate: Int, hz: Double, from: Int, to: Int): Pair<Double, Double> {
        var s = 0.0
        var c = 0.0
        for (i in from until to) {
            val w = 2 * PI * hz * i / rate
            s += x[i] * sin(w)
            c += x[i] * cos(w)
        }
        val n = (to - from).toDouble()
        val a = 2 * s / n
        val b = 2 * c / n
        var residual = 0.0
        for (i in from until to) {
            val w = 2 * PI * hz * i / rate
            val r = x[i] - (a * sin(w) + b * cos(w))
            residual += r * r
        }
        return sqrt(a * a + b * b) / 32768 to sqrt(residual / n) / 32768
    }

    /** Writes an AAC-LC M4A of a sine tone using the platform encoder and muxer. */
    private fun encodeAacTone(file: File, rate: Int, channels: Int, seconds: Int, hz: Double, amplitude: Double) {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, channels).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        val muxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            val totalFrames = rate * seconds
            var frame = 0
            var inputDone = false
            var track = -1
            val info = MediaCodec.BufferInfo()
            while (true) {
                if (!inputDone) {
                    val index = codec.dequeueInputBuffer(10_000)
                    if (index >= 0) {
                        val buffer = codec.getInputBuffer(index)!!.order(ByteOrder.nativeOrder())
                        val frames = minOf(buffer.remaining() / (2 * channels), 1_024, totalFrames - frame)
                        val timeUs = frame * 1_000_000L / rate
                        if (frames <= 0) {
                            codec.queueInputBuffer(index, 0, 0, timeUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val shorts = buffer.asShortBuffer()
                            for (i in 0 until frames) {
                                val v = (
                                    amplitude * 32767 * sin(
                                        2 * PI * hz * (frame + i) / rate
                                    )
                                    ).roundToInt().toShort()
                                repeat(channels) { shorts.put(v) }
                            }
                            codec.queueInputBuffer(index, 0, frames * 2 * channels, timeUs, 0)
                            frame += frames
                        }
                    }
                }
                val index = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        track = muxer.addTrack(codec.outputFormat)
                        muxer.start()
                    }
                    index >= 0 -> {
                        val buffer = codec.getOutputBuffer(index)!!
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0) {
                            muxer.writeSampleData(track, buffer, info)
                        }
                        codec.releaseOutputBuffer(index, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                    }
                }
            }
            muxer.stop()
        } finally {
            codec.release()
            muxer.release()
        }
    }
}
