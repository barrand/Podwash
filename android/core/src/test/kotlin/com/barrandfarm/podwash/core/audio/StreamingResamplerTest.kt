package com.barrandfarm.podwash.core.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamingResamplerTest {
    private class Collect : Pcm16Sink {
        var data = ShortArray(1 shl 16)
        var size = 0
        override fun write(samples: ShortArray, count: Int) {
            if (size + count > data.size) data = data.copyOf(maxOf(data.size * 2, size + count))
            samples.copyInto(data, size, 0, count)
            size += count
        }
        fun toArray() = data.copyOf(size)
    }

    private fun tone(rate: Int, seconds: Double, hz: Double, amplitude: Double, channels: Int = 1): ShortArray {
        val frames = (rate * seconds).roundToInt()
        return ShortArray(frames * channels) { i ->
            val t = (i / channels).toDouble() / rate
            (amplitude * 32767 * sin(2 * PI * hz * t)).roundToInt().toShort()
        }
    }

    private fun resample(input: ShortArray, rate: Int, channels: Int = 1, chunk: Int = Int.MAX_VALUE): ShortArray {
        val sink = Collect()
        val resampler = StreamingResampler(rate, sink = sink)
        val frames = input.size / channels
        var done = 0
        while (done < frames) {
            val n = minOf(chunk, frames - done)
            resampler.push(input, done * channels, n, channels)
            done += n
        }
        resampler.finish()
        assertEquals(resampler.outputSamples, sink.size.toLong())
        return sink.toArray()
    }

    /** Amplitude (0..1) of [hz] in [x] at [rate], and the RMS of what is left after removing it. */
    private fun fit(x: ShortArray, rate: Int, hz: Double, from: Int, to: Int): Pair<Double, Double> {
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

    private fun rms(x: ShortArray, from: Int, to: Int): Double {
        var sum = 0.0
        for (i in from until to) sum += x[i].toDouble() * x[i]
        return sqrt(sum / (to - from)) / 32768
    }

    @Test
    fun outputLengthIsExactForKnownDurations() {
        val cases = listOf(
            44_100 to 44_100L, 48_000 to 48_000L, 22_050 to 22_050L, 32_000 to 32_000L,
            8_000 to 8_000L, 11_025 to 11_025L, 16_000 to 16_000L, 24_000 to 24_000L,
            44_100 to 1_234_567L, 22_050 to 1L, 48_000 to 2L, 8_000 to 3L, 44_100 to 0L,
            // 60 minutes at 44.1 kHz, in big pushes, checks for drift.
            44_100 to 44_100L * 3600,
        )
        for ((rate, frames) in cases) {
            var written = 0L
            val resampler = StreamingResampler(rate, sink = { _, n -> written += n })
            val block = ShortArray(65_536)
            var left = frames
            while (left > 0) {
                val n = minOf(left, block.size.toLong()).toInt()
                resampler.push(block, 0, n, 1)
                left -= n
            }
            resampler.finish()
            val expected = StreamingResampler.expectedOutputSamples(frames, rate)
            assertEquals("$rate Hz, $frames frames", expected, written)
            if (frames % rate == 0L) assertEquals(frames / rate * 16_000, written)
        }
        assertEquals(1_234_567L * 16_000 / 44_100 + 1, StreamingResampler.expectedOutputSamples(1_234_567, 44_100))
    }

    @Test
    fun passbandTonesKeepFrequencyAmplitudeAndPhase() {
        val rates = listOf(8_000, 11_025, 22_050, 32_000, 44_100, 48_000)
        for (rate in rates) {
            val top = minOf(rate, 16_000) / 2 * 0.85
            for (hz in listOf(440.0, 1_000.0, 3_000.0, 6_500.0).filter { it <= top }) {
                val output = resample(tone(rate, 2.0, hz, 0.5), rate)
                // Skip the edges, where the window sees zero padding.
                val (amp, residual) = fit(output, 16_000, hz, 1_000, output.size - 1_000)
                assertEquals("$rate Hz input, $hz Hz tone amplitude", 0.5, amp, 0.005)
                assertTrue("$rate Hz input, $hz Hz residual $residual", residual < 1e-3)
                // Zero delay: the output's phase matches a sine starting at t = 0.
                var s = 0.0
                var c = 0.0
                for (i in 1_000 until output.size - 1_000) {
                    val w = 2 * PI * hz * i / 16_000
                    s += output[i] * sin(w); c += output[i] * cos(w)
                }
                assertTrue("$rate Hz input, $hz Hz phase", abs(atan2(c, s)) < 0.01)
            }
        }
    }

    @Test
    fun stereoIsAveragedToMono() {
        val rate = 44_100
        val frames = rate
        val stereo = ShortArray(frames * 2)
        for (i in 0 until frames) {
            val t = i.toDouble() / rate
            stereo[2 * i] = (0.6 * 32767 * sin(2 * PI * 1_000 * t)).roundToInt().toShort()
            stereo[2 * i + 1] = (0.2 * 32767 * sin(2 * PI * 1_000 * t)).roundToInt().toShort()
        }
        val output = resample(stereo, rate, channels = 2, chunk = 1_152)
        assertEquals(16_000, output.size)
        val (amp, _) = fit(output, 16_000, 1_000.0, 1_000, 15_000)
        assertEquals(0.4, amp, 0.004)
        // Opposite-polarity channels cancel.
        for (i in 0 until frames) stereo[2 * i + 1] = (-stereo[2 * i]).toShort()
        assertTrue(rms(resample(stereo, rate, channels = 2), 0, 16_000) < 1e-4)
    }

    @Test
    fun tonesAbove8kHzAreAttenuated() {
        for (rate in listOf(32_000, 44_100, 48_000)) {
            for (hz in listOf(9_000.0, 10_000.0, 12_000.0, 15_000.0)) {
                val output = resample(tone(rate, 1.0, hz, 0.5), rate)
                val level = rms(output, 1_000, output.size - 1_000) / (0.5 / sqrt(2.0))
                val db = 20 * log10(level.coerceAtLeast(1e-9))
                assertTrue("$rate Hz input, $hz Hz tone only $db dB down", db < -60)
            }
        }
        // Inside the transition band (8-9 kHz) the filter still removes most of the energy.
        val output = resample(tone(44_100, 1.0, 8_500.0, 0.5), 44_100)
        val db = 20 * log10(rms(output, 1_000, output.size - 1_000) / (0.5 / sqrt(2.0)))
        assertTrue("8.5 kHz only $db dB down", db < -20)
    }

    @Test
    fun outputDoesNotDependOnChunking() {
        for ((rate, channels) in listOf(44_100 to 2, 48_000 to 1, 22_050 to 1, 8_000 to 2, 16_000 to 2, 44_056 to 1)) {
            val random = java.util.Random(rate.toLong())
            val input = ShortArray(rate * channels * 3 / 2) { (random.nextGaussian() * 6_000).toInt().toShort() }
            val whole = resample(input, rate, channels)
            for (chunk in listOf(1, 7, 576, 1_152, 4_095, 4_096, 4_097, 10_000)) {
                assertArrayEquals("$rate Hz x$channels, chunk $chunk", whole, resample(input, rate, channels, chunk))
            }
        }
    }

    @Test
    fun floatInputMatchesShortInput() {
        val shorts = tone(44_100, 0.5, 1_000.0, 0.7, channels = 2)
        val floats = FloatArray(shorts.size) { shorts[it] / 32768f }
        val expected = resample(shorts, 44_100, channels = 2)
        val sink = Collect()
        StreamingResampler(44_100, sink = sink).apply {
            push(floats, 0, floats.size / 2, 2)
            finish()
        }
        assertArrayEquals(expected, sink.toArray())
    }

    @Test
    fun passthroughAt16kHzIsExact() {
        val random = java.util.Random(1)
        val input = ShortArray(20_000) { random.nextInt(65_536).minus(32_768).toShort() }
        assertArrayEquals(input, resample(input, 16_000, chunk = 333))
    }

    @Test
    fun fullScaleInputClipsInsteadOfWrapping() {
        // A full-scale square wave overshoots after filtering (Gibbs); it must clip, not wrap.
        val input = ShortArray(44_100) { if ((it / 50) % 2 == 0) Short.MAX_VALUE else Short.MIN_VALUE }
        val output = resample(input, 44_100)
        var checked = 0
        for (i in output.indices) {
            val j = (i * 44_100.0 / 16_000).roundToInt()
            if (j % 50 !in 15..35) continue // only the middle of each plateau
            val expectedSign = if ((j / 50) % 2 == 0) 1 else -1
            assertTrue("sample $i = ${output[i]}", output[i] * expectedSign > 30_000)
            checked++
        }
        assertTrue(checked > 5_000)
    }

    @Test
    fun throughputBenchmark() {
        val seconds = 60
        val cases = listOf(44_100 to 2, 48_000 to 2, 22_050 to 1, 24_000 to 1)
        val report = StringBuilder("\nStreamingResampler throughput (JVM, ${seconds}s of audio, 1152-frame pushes):\n")
        for ((rate, channels) in cases) {
            val input = tone(rate, seconds.toDouble(), 1_000.0, 0.5, channels)
            var sinkCount = 0L
            fun run(): Long {
                val r = StreamingResampler(rate, sink = { _, n -> sinkCount += n })
                val start = System.nanoTime()
                var done = 0
                val frames = input.size / channels
                while (done < frames) {
                    val n = minOf(1_152, frames - done)
                    r.push(input, done * channels, n, channels)
                    done += n
                }
                r.finish()
                return System.nanoTime() - start
            }
            repeat(2) { run() } // warm up the JIT
            val best = (0 until 3).minOf { run() }
            val ms = best / 1e6
            val realtime = seconds * 1_000 / ms
            report.append(
                "  %6d Hz x%d: %7.1f ms  (%.0fx realtime; 60 min would take %.1f s)\n"
                    .format(rate, channels, ms, realtime, 3_600 / realtime),
            )
            assertTrue(sinkCount > 0)
        }
        println(report)
    }
}
