package com.barrandfarm.podwash.core.audio

import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** Receives 16-bit mono PCM. [samples] is reused after the call returns; copy what you keep. */
fun interface Pcm16Sink {
    fun write(samples: ShortArray, count: Int)
}

/**
 * Streaming polyphase resampler from interleaved PCM at [inputRate] with any channel count to mono
 * 16-bit PCM at [outputRate] (16 kHz, the rate every on-device recognizer we evaluate expects).
 *
 * Channels are averaged into mono before filtering. Memory is fixed after construction: one
 * filter table, one input window of [ChunkFrames] plus the filter length, and one output buffer.
 * Callers may push any number of frames per call; larger pushes are processed in slices.
 *
 * ### Filter
 * A Kaiser-windowed sinc whose cutoff (the -6 dB point) is the lower of the two Nyquist
 * frequencies, `fLow`. The passband ends at `0.875 * fLow` and the stopband starts at
 * `1.125 * fLow`, with at least [StopbandDb] of attenuation. For podcasts going to 16 kHz that is
 * flat to 7 kHz and at least 70 dB down from 9 kHz. Anything that aliases from the 8-9 kHz
 * transition band lands above 7 kHz, where Kaldi/Vosk 16 kHz front ends already roll off (their
 * mel bank tops out near 7.6 kHz) and podcast speech carries little energy. The filter length
 * follows from the Kaiser formula: about 95 input taps per output at 44.1 kHz, 104 at 48 kHz,
 * 48 at 22.05 kHz and 36 when upsampling 8 kHz. The debug prototype used 64 Blackman taps at every
 * rate, which leaves a roughly 3.8 kHz transition band (heavy aliasing) at 44.1 kHz.
 *
 * ### Timing and length
 * Output sample `k` is the band-limited input evaluated at time `k / outputRate`, so input frame
 * 0 and output sample 0 coincide (no added delay). After [finish], exactly
 * `ceil(inputFrames * outputRate / inputRate)` samples have been written: every output instant
 * that falls before the end of the input. Phase positions are tracked as exact integers, so
 * there is no drift on long inputs.
 *
 * Results do not depend on how the input is split into pushes. Not thread-safe.
 */
class StreamingResampler(
    val inputRate: Int,
    val outputRate: Int = DefaultOutputRate,
    private val sink: Pcm16Sink,
    outputChunk: Int = 4096,
) {
    private val passthrough = inputRate == outputRate
    private val den: Long // reduced output rate: phase denominator
    private val stepWhole: Long // whole input samples advanced per output
    private val stepRem: Long // remainder advanced per output, in 1/den
    private val phases: Int // table rows; den, capped at MaxPhases
    private val half: Int // input taps on each side of the output instant
    private val taps: Int // 2 * half, rounded up to a multiple of 4
    private val table: FloatArray // phases x taps, row-major

    private val window: FloatArray
    private var count = 0 // valid samples in window
    private var base = 0L // absolute input index of window[0]
    private var center = 0L // floor of the next output instant, in input samples
    private var rem = 0L // fractional part of it, in 1/den

    private val out = ShortArray(outputChunk)
    private var outCount = 0
    private var finished = false

    /** Input frames pushed so far. */
    var inputFrames = 0L
        private set

    /** Output samples produced so far (written or buffered). */
    var outputSamples = 0L
        private set

    init {
        require(inputRate in MinRate..MaxRate) { "Unsupported input rate $inputRate" }
        require(outputRate in MinRate..MaxRate) { "Unsupported output rate $outputRate" }
        require(outputChunk > 0)
        val g = gcd(inputRate, outputRate)
        den = (outputRate / g).toLong()
        val num = (inputRate / g).toLong()
        stepWhole = num / den
        stepRem = num % den
        if (passthrough) {
            phases = 1; half = 0; taps = 0; table = FloatArray(0)
            window = FloatArray(0)
        } else {
            phases = min(den, MaxPhases.toLong()).toInt()
            val fLow = min(inputRate, outputRate) / 2.0
            val cutoff = fLow / inputRate // cycles per input sample
            val transition = 2 * PI * (0.25 * fLow) / inputRate // radians per input sample
            val length = ceil((StopbandDb - 8) / (2.285 * transition)).toInt() + 1
            half = max(2, (length + 1) / 2)
            taps = (2 * half + 3) and 3.inv()
            table = buildTable(cutoff)
            window = FloatArray(ChunkFrames + taps + 1)
            // Leading zeros so the first output, centered on input 0, sees a full window.
            count = half - 1
            base = -(half - 1).toLong()
        }
    }

    /** Pushes [frames] interleaved 16-bit frames of [channels] channels from [offset]. */
    fun push(input: ShortArray, offset: Int, frames: Int, channels: Int) {
        checkPush(input.size, offset, frames, channels)
        var done = 0
        while (done < frames) {
            val n = min(ChunkFrames, frames - done)
            val dst = reserve(n)
            val target = if (passthrough) scratch() else window
            var src = offset + done * channels
            when (channels) {
                1 -> for (i in 0 until n) target[dst + i] = input[src + i] * ShortScale
                2 -> for (i in 0 until n) {
                    target[dst + i] = (input[src] + input[src + 1]) * (ShortScale * 0.5f)
                    src += 2
                }
                else -> {
                    val scale = ShortScale / channels
                    for (i in 0 until n) {
                        var sum = 0
                        for (c in 0 until channels) sum += input[src + c]
                        target[dst + i] = sum * scale
                        src += channels
                    }
                }
            }
            commit(n)
            done += n
        }
    }

    /** Pushes [frames] interleaved float frames (nominal range -1..1) of [channels] channels. */
    fun push(input: FloatArray, offset: Int, frames: Int, channels: Int) {
        checkPush(input.size, offset, frames, channels)
        var done = 0
        while (done < frames) {
            val n = min(ChunkFrames, frames - done)
            val dst = reserve(n)
            val target = if (passthrough) scratch() else window
            var src = offset + done * channels
            val scale = 1f / channels
            for (i in 0 until n) {
                var sum = 0f
                for (c in 0 until channels) sum += input[src + c]
                target[dst + i] = sanitize(sum * scale)
                src += channels
            }
            commit(n)
            done += n
        }
    }

    /**
     * Ends the stream: produces the remaining outputs up to
     * `ceil(inputFrames * outputRate / inputRate)` and hands everything buffered to the sink.
     * The resampler cannot be used afterwards.
     */
    fun finish() {
        check(!finished) { "Already finished" }
        finished = true
        if (!passthrough) {
            val total = expectedOutputSamples(inputFrames, inputRate, outputRate)
            // Zero padding stands in for the input after the end.
            compact()
            window.fill(0f, count, count + half)
            count += half
            drain(total)
        }
        flushOut()
    }

    // --- internals ---------------------------------------------------------------------------

    /** NaN becomes silence and infinities clip, so one bad decoder sample cannot poison the window. */
    private fun sanitize(v: Float): Float = if (v.isNaN()) 0f else v.coerceIn(-4f, 4f)

    private var passScratch: FloatArray? = null

    private fun scratch(): FloatArray =
        passScratch ?: FloatArray(ChunkFrames).also { passScratch = it }

    private fun checkPush(size: Int, offset: Int, frames: Int, channels: Int) {
        check(!finished) { "Already finished" }
        require(channels >= 1) { "channels must be >= 1" }
        require(offset >= 0 && frames >= 0 && offset.toLong() + frames.toLong() * channels <= size) {
            "Push range is outside the input array"
        }
    }

    /** Makes room for [n] new samples and returns where to write them. */
    private fun reserve(n: Int): Int {
        if (passthrough) return 0
        compact()
        return count
    }

    private fun commit(n: Int) {
        inputFrames += n
        if (passthrough) {
            val src = passScratch!!
            for (i in 0 until n) emit(src[i])
            outputSamples += n
        } else {
            count += n
            drain(Long.MAX_VALUE)
        }
        flushOut()
    }

    /** Drops samples no future output needs. */
    private fun compact() {
        val keepFrom = (center - half + 1 - base).toInt().coerceIn(0, count)
        if (keepFrom > 0) {
            window.copyInto(window, 0, keepFrom, count)
            count -= keepFrom
            base += keepFrom
        }
    }

    /** Produces outputs whose window is fully available, stopping at absolute output [limit]. */
    private fun drain(limit: Long) {
        val window = window
        val table = table
        val taps = taps
        val half = half
        val den = den
        val phases = phases
        val exactPhases = phases.toLong() == den
        var center = center
        var rem = rem
        var produced = outputSamples
        val end = base + count // first absolute index not in the window
        while (produced < limit && center + half < end) {
            val phase = if (exactPhases) rem.toInt() else (rem * phases / den).toInt()
            var w = phase * taps
            var i = (center - half + 1 - base).toInt()
            val stop = w + taps
            var a0 = 0f
            var a1 = 0f
            var a2 = 0f
            var a3 = 0f
            while (w < stop) {
                a0 += window[i] * table[w]
                a1 += window[i + 1] * table[w + 1]
                a2 += window[i + 2] * table[w + 2]
                a3 += window[i + 3] * table[w + 3]
                i += 4
                w += 4
            }
            emit((a0 + a1) + (a2 + a3))
            produced++
            center += stepWhole
            rem += stepRem
            if (rem >= den) {
                rem -= den
                center++
            }
        }
        this.center = center
        this.rem = rem
        outputSamples = produced
    }

    private fun emit(value: Float) {
        val scaled = value * 32768f
        val pcm = when {
            scaled >= 32767f -> 32767
            scaled <= -32768f -> -32768
            else -> Math.round(scaled)
        }
        out[outCount++] = pcm.toShort()
        if (outCount == out.size) {
            sink.write(out, outCount)
            outCount = 0
        }
    }

    private fun flushOut() {
        if (outCount > 0) {
            sink.write(out, outCount)
            outCount = 0
        }
    }

    /**
     * Row `p` holds the weights for an output instant `p / phases` of an input sample after
     * `center`, applied to inputs `center - half + 1 .. center + half` (plus zero padding up to
     * [taps]). Each row is normalized to unity DC gain so the phase cycle adds no ripple.
     */
    private fun buildTable(cutoff: Double): FloatArray {
        val beta = kaiserBeta(StopbandDb)
        val i0Beta = besselI0(beta)
        val result = FloatArray(phases * taps)
        val row = DoubleArray(2 * half)
        for (p in 0 until phases) {
            val frac = p.toDouble() / phases
            var sum = 0.0
            for (j in 0 until 2 * half) {
                val x = frac + half - 1 - j // distance from the output instant, in input samples
                val r = x / half
                val win = if (r <= -1.0 || r >= 1.0) 0.0 else besselI0(beta * sqrt(1 - r * r)) / i0Beta
                val arg = 2 * cutoff * x
                val sinc = if (arg == 0.0) 1.0 else sin(PI * arg) / (PI * arg)
                row[j] = 2 * cutoff * sinc * win
                sum += row[j]
            }
            for (j in 0 until 2 * half) result[p * taps + j] = (row[j] / sum).toFloat()
        }
        return result
    }

    companion object {
        const val DefaultOutputRate = 16_000
        const val MinRate = 8_000
        const val MaxRate = 192_000
        const val StopbandDb = 70.0

        /** Input frames processed per slice; bounds the window size. */
        const val ChunkFrames = 4096

        /** Above this many phases (unusual rate pairs), positions round to the nearest 1/MaxPhases. */
        const val MaxPhases = 2048

        private const val ShortScale = 1f / 32768f

        /** Samples [finish] will have produced for [inputFrames] frames. */
        fun expectedOutputSamples(inputFrames: Long, inputRate: Int, outputRate: Int = DefaultOutputRate): Long {
            val g = gcd(inputRate, outputRate)
            val num = inputFrames * (outputRate / g)
            val d = (inputRate / g).toLong()
            return (num + d - 1) / d
        }

        private fun kaiserBeta(db: Double): Double = when {
            db > 50 -> 0.1102 * (db - 8.7)
            db >= 21 -> 0.5842 * Math.pow(db - 21, 0.4) + 0.07886 * (db - 21)
            else -> 0.0
        }

        private fun besselI0(x: Double): Double {
            var sum = 1.0
            var term = 1.0
            val q = x * x / 4
            var k = 1
            while (term > 1e-12 * sum) {
                term *= q / (k.toDouble() * k)
                sum += term
                k++
            }
            return sum
        }

        private tailrec fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)
    }
}
