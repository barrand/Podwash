package com.barrandfarm.podwash.playback.audio

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioProcessor.StreamMetadata
import androidx.media3.common.audio.SonicAudioProcessor
import androidx.media3.exoplayer.source.SinglePeriodTimeline
import com.barrandfarm.podwash.playback.schedule.CensorAction
import com.barrandfarm.podwash.playback.schedule.CensorSpan
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CensorAudioProcessorTest {
    private val rate = 44_100
    private val channels = 2
    private val pcm16 = AudioProcessor.AudioFormat(rate, channels, C.ENCODING_PCM_16BIT)

    /** Interleaved stereo 300 Hz sine at half scale; left and right identical. */
    private fun sine16(fromFrame: Int, frames: Int): ShortArray = ShortArray(frames * channels) { i ->
        val n = fromFrame + i / channels
        (0.5 * Short.MAX_VALUE * sin(2 * PI * 300.0 * n / rate)).roundToInt().toShort()
    }

    private fun ShortArray.toBuffer(): ByteBuffer =
        ByteBuffer.allocateDirect(size * 2).order(ByteOrder.LITTLE_ENDIAN).also { b ->
            forEach { b.putShort(it) }
            b.flip()
        }

    private fun ByteBuffer.toShorts(): ShortArray {
        val b = duplicate().order(ByteOrder.LITTLE_ENDIAN)
        return ShortArray(b.remaining() / 2) { b.short }
    }

    private fun at(positionUs: Long): StreamMetadata = StreamMetadata.Builder().setPositionOffsetUs(positionUs).build()

    private fun processor(plan: CensorPlan, startUs: Long = 0): CensorAudioProcessor = CensorAudioProcessor().apply {
        this.plan = plan
        configure(pcm16)
        flush(at(startUs))
    }

    /** Feeds [input] in chunks of [chunkFrames] and returns everything produced. */
    private fun AudioProcessor.run(input: ShortArray, chunkFrames: Int): ShortArray {
        val out = ArrayList<Short>(input.size)
        var i = 0
        while (i < input.size) {
            val end = minOf(input.size, i + chunkFrames * channels)
            queueInput(input.copyOfRange(i, end).toBuffer())
            out.addAll(getOutput().toShorts().toList())
            i = end
        }
        return out.toShortArray()
    }

    private fun plan(vararg spans: CensorSpan, overlay: OverlayMode = OverlayMode.OFF) =
        CensorPlan(MuteEnvelope.of(spans.toList(), 20_000), overlay)

    private val span = CensorSpan(1_000_000, 1_500_000, CensorAction.MUTE)

    @Test
    fun muteSpanIsZeroedSampleAccuratelyAndEverythingElseIsUntouched() {
        val input = sine16(0, 2 * rate)
        val out = processor(plan(span)).run(input, chunkFrames = 1024)
        assertEquals(input.size, out.size)
        val first = 44_100 // the first frame at t >= 1.0 s
        val endFrame = 66_150 // the first frame at t >= 1.5 s
        for (f in first until endFrame) for (c in 0 until channels) assertEquals("frame $f", 0, out[f * 2 + c].toInt())
        // Before the down-ramp (20 ms = 882 frames) and after the up-ramp: bit-identical.
        for (i in 0 until (first - 882) * 2) assertEquals(input[i], out[i])
        for (i in (endFrame + 882) * 2 until input.size) assertEquals(input[i], out[i])
        // Inside the ramps: attenuated, never amplified.
        for (f in first - 882 until first) assertTrue(abs(out[f * 2].toInt()) <= abs(input[f * 2].toInt()))
    }

    @Test
    fun outputDoesNotDependOnBufferSizes() {
        val input = sine16(0, 2 * rate)
        val reference = processor(plan(span)).run(input, chunkFrames = input.size)
        val random = Random(7)
        val p = processor(plan(span))
        val out = ArrayList<Short>()
        var i = 0
        while (i < input.size) {
            val end = minOf(input.size, i + (1 + random.nextInt(3000)) * channels)
            p.queueInput(input.copyOfRange(i, end).toBuffer())
            out.addAll(p.getOutput().toShorts().toList())
            i = end
        }
        assertTrue(reference.contentEquals(out.toShortArray()))
    }

    @Test
    fun seekFlushReanchorsToTheNewMediaPosition() {
        val p = processor(plan(span))
        p.run(sine16(0, rate / 2), 1024) // play 0.5 s
        // Seek to 1.2 s: the sink flushes with the media position of the next frame.
        p.flush(at(1_200_000))
        val input = sine16(52_920, rate / 2) // frames from 1.2 s
        val out = p.run(input, 1024)
        val stillMuted = 13_230 // 0.3 s until the span ends
        for (i in 0 until stillMuted * 2) assertEquals(0, out[i].toInt())
        for (i in (stillMuted + 882) * 2 until out.size) assertEquals(input[i], out[i])
    }

    @Test
    fun seekBackwardsOutOfTheSpanRestoresAudio() {
        val p = processor(plan(span), startUs = 1_100_000)
        val muted = p.run(sine16(48_510, 1000), 256)
        assertTrue(muted.all { it.toInt() == 0 })
        p.flush(at(0))
        val input = sine16(0, 1000)
        assertTrue(input.contentEquals(p.run(input, 256)))
    }

    @Test
    fun flushWithoutPositionKeepsCounting() {
        val p = processor(plan(span))
        p.run(sine16(0, rate), 4096) // exactly 1.0 s
        p.flush(StreamMetadata.DEFAULT)
        assertEquals(1_000_000, p.nextFrameTimeUs)
        assertTrue(p.run(sine16(rate, 100), 100).all { it.toInt() == 0 })
    }

    @Test
    fun planSwapAppliesFromTheNextBuffer() {
        val p = processor(CensorPlan.NONE)
        val input = sine16(0, rate)
        assertTrue(input.contentEquals(p.run(input, 4096)))
        p.plan = plan(CensorSpan(1_000_000, 2_000_000, CensorAction.SKIP))
        assertTrue(p.run(sine16(rate, 4096), 4096).all { it.toInt() == 0 })
    }

    @Test
    fun beepOverlayHasTheRightPhaseAfterASeekIntoTheSpan() {
        val beep = plan(span, overlay = OverlayMode.BEEP)
        val continuous = processor(beep).run(sine16(0, 2 * rate), 2048)
        val p = processor(beep, startUs = 0)
        p.run(sine16(0, 1000), 1000)
        p.flush(at(1_200_000))
        val afterSeek = p.run(sine16(52_920, 4410), 4410)
        // Same media time, same overlay sample, regardless of how we got there.
        for (f in 0 until 4410) assertEquals(continuous[(52_920 + f) * 2].toInt(), afterSeek[f * 2].toInt())
        val expected = (OverlaySynth.sample(OverlayMode.BEEP, 200_000, 500_000) * Short.MAX_VALUE).roundToInt()
        assertEquals(expected, afterSeek[0].toInt())
        // Beep is audible inside the span (-12 dBFS sine: RMS ~ 0.177 full scale).
        val rms = rms(continuous, 50_000, 60_000)
        assertEquals(0.25 / sqrt(2.0), rms, 0.01)
        // And absent from enforced skips.
        val skipOnly = processor(plan(CensorSpan(1_000_000, 1_500_000, CensorAction.SKIP), overlay = OverlayMode.BEEP))
            .run(sine16(0, 2 * rate), 2048)
        assertEquals(0.0, rms(skipOnly, 50_000, 60_000), 0.0)
    }

    @Test
    fun quackOverlayIsAudibleBoundedAndClickFreeAtEdges() {
        val out = processor(plan(span, overlay = OverlayMode.QUACK)).run(sine16(0, 2 * rate), 2048)
        val inside = rms(out, 44_100, 66_150)
        assertTrue("quack rms $inside", inside > 0.03)
        for (f in 44_100 until 66_150) assertTrue(abs(out[f * 2].toInt()) < Short.MAX_VALUE * 0.6)
        // 5 ms attack: the first frame of the span is (near) silent.
        assertTrue(abs(out[44_100 * 2].toInt()) < 50)
    }

    @Test
    fun speedChangeDownstreamDoesNotMoveTheMute() {
        // Censor feeds Sonic at 2x, as in DefaultAudioSink's chain. The muted region
        // must land at half the media time in the output.
        val censor = processor(plan(span))
        val sonic = SonicAudioProcessor().apply {
            setSpeed(2f)
            configure(pcm16)
            flush(at(0))
        }
        val input = sine16(0, 2 * rate)
        val out = ArrayList<Short>()
        var i = 0
        while (i < input.size) {
            val end = minOf(input.size, i + 1024 * channels)
            censor.queueInput(input.copyOfRange(i, end).toBuffer())
            sonic.queueInput(censor.getOutput())
            out.addAll(sonic.getOutput().toShorts().toList())
            i = end
        }
        sonic.queueEndOfStream()
        out.addAll(sonic.getOutput().toShorts().toList())
        val o = out.toShortArray()
        assertEquals(rate.toDouble(), o.size / 2.0, rate * 0.02)
        // Output 0.5 s..0.75 s is the muted span; check its interior with a margin.
        assertTrue(rms(o, (0.53 * rate).toInt(), (0.72 * rate).toInt()) < 0.005)
        assertTrue(rms(o, (0.1 * rate).toInt(), (0.45 * rate).toInt()) > 0.3)
        assertTrue(rms(o, (0.8 * rate).toInt(), (0.95 * rate).toInt()) > 0.3)
    }

    @Test
    fun floatPcmIsCensoredToo() {
        val p = CensorAudioProcessor().apply {
            plan = plan(span)
            configure(AudioProcessor.AudioFormat(48_000, 1, C.ENCODING_PCM_FLOAT))
            flush(at(0))
        }
        val frames = 96_000
        val buf = ByteBuffer.allocateDirect(frames * 4).order(ByteOrder.LITTLE_ENDIAN)
        repeat(frames) { buf.putFloat(0.5f) }
        buf.flip()
        p.queueInput(buf)
        val out = p.getOutput().order(ByteOrder.LITTLE_ENDIAN)
        val samples = FloatArray(out.remaining() / 4) { out.float }
        assertEquals(frames, samples.size)
        for (f in 48_000 until 72_000) assertEquals(0f, samples[f])
        assertEquals(0.5f, samples[10_000])
        assertEquals(0.5f, samples[80_000])
    }

    @Test
    fun planIsChosenPerEpisodeFromTheFlushTimeline() {
        fun metadataFor(mediaId: String): StreamMetadata {
            val timeline = SinglePeriodTimeline(
                10_000_000,
                true,
                false,
                false,
                null,
                MediaItem.Builder().setMediaId(mediaId).build()
            )
            return StreamMetadata.Builder()
                .setTimeline(timeline)
                .setPeriodUid(timeline.getUidOfPeriod(0))
                .setPositionOffsetUs(0)
                .build()
        }
        val muteEverything = plan(CensorSpan(0, 10_000_000, CensorAction.MUTE))
        val p = CensorAudioProcessor().apply {
            configure(pcm16)
            setPlans(mapOf("episode-1" to muteEverything, "episode-2" to CensorPlan.NONE))
        }
        p.flush(metadataFor("episode-1"))
        assertEquals("episode-1", p.streamMediaId)
        assertTrue(p.run(sine16(0, 1000), 500).all { it.toInt() == 0 })
        // Gapless transition: the sink reconfigures and flushes for the next item.
        p.flush(metadataFor("episode-2"))
        val input = sine16(0, 1000)
        assertTrue(input.contentEquals(p.run(input, 500)))
        // Unknown id falls back to [plan].
        p.plan = muteEverything
        p.flush(metadataFor("episode-3"))
        assertTrue(p.run(sine16(0, 1000), 500).all { it.toInt() == 0 })
    }

    @Test
    fun unsupportedEncodingsPassThrough() {
        val p = CensorAudioProcessor()
        p.configure(AudioProcessor.AudioFormat(rate, channels, C.ENCODING_PCM_24BIT))
        p.flush(at(0))
        assertFalse(p.isActive)
    }

    /** RMS (full scale = 1) of the left channel over frames `[from, to)`. */
    private fun rms(samples: ShortArray, from: Int, to: Int): Double {
        var sum = 0.0
        for (f in from until to) {
            val x = samples[f * 2] / Short.MAX_VALUE.toDouble()
            sum += x * x
        }
        return sqrt(sum / (to - from))
    }
}
