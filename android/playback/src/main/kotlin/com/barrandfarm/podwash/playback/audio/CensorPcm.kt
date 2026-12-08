package com.barrandfarm.podwash.playback.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/** Sample formats the censor path understands (what Media3's sink hands processors). */
enum class PcmEncoding(val bytesPerSample: Int) { PCM_16(2), FLOAT(4) }

/**
 * What the audio thread needs to censor: an envelope plus the overlay sound. Immutable;
 * published to the processor as a whole via a volatile reference.
 */
data class CensorPlan(
    val envelope: MuteEnvelope,
    val overlay: OverlayMode = OverlayMode.OFF,
    /**
     * Added to the media time of each frame before looking up the envelope. Positive
     * values make censoring happen later. Default 0: the analysis decoder keeps
     * encoder priming while ExoPlayer trims it, so a device measurement may call for a
     * small offset here (see the playback backlog note).
     */
    val alignmentOffsetUs: Long = 0
) {
    companion object {
        val NONE = CensorPlan(MuteEnvelope.EMPTY)
    }
}

/**
 * Applies a [CensorPlan] to interleaved little-endian PCM. Pure function of its inputs:
 * frame `i` of the buffer is at media time `anchorUs + (firstFrame + i) * 1e6 / sampleRate`,
 * where frames are counted from the anchor so rounding never accumulates.
 */
object CensorPcm {
    fun frameTimeUs(anchorUs: Long, frameIndex: Long, sampleRate: Int): Long =
        anchorUs + frameIndex * 1_000_000L / sampleRate

    /**
     * Reads every complete frame remaining in [input] and writes the processed frames
     * to [output] (which must have room). Returns the number of frames processed.
     */
    fun process(
        input: ByteBuffer,
        output: ByteBuffer,
        encoding: PcmEncoding,
        channels: Int,
        sampleRate: Int,
        anchorUs: Long,
        firstFrame: Long,
        plan: CensorPlan
    ): Int {
        input.order(ByteOrder.LITTLE_ENDIAN)
        output.order(ByteOrder.LITTLE_ENDIAN)
        val frameBytes = encoding.bytesPerSample * channels
        val frames = input.remaining() / frameBytes
        val env = plan.envelope
        val offset = plan.alignmentOffsetUs
        val firstUs = frameTimeUs(anchorUs, firstFrame, sampleRate) + offset
        val lastUs = frameTimeUs(anchorUs, firstFrame + frames, sampleRate) + offset

        if (!env.touches(firstUs, lastUs)) {
            // Fast path: nothing to do in this buffer.
            val bytes = frames * frameBytes
            val slice = input.duplicate()
            slice.limit(slice.position() + bytes)
            output.put(slice)
            input.position(input.limit())
            return frames
        }

        for (f in 0 until frames) {
            val t = frameTimeUs(anchorUs, firstFrame + f, sampleRate) + offset
            val gain = env.gainAt(t)
            val region = if (plan.overlay == OverlayMode.OFF) null else env.overlayRegionAt(t)
            val overlay = if (region == null) {
                0.0
            } else {
                OverlaySynth.sample(plan.overlay, t - region.startUs, region.endUs - region.startUs)
            }
            for (c in 0 until channels) {
                when (encoding) {
                    PcmEncoding.PCM_16 -> {
                        val x = input.short.toDouble()
                        val y = x * gain + overlay * Short.MAX_VALUE
                        output.putShort(
                            y.roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                        )
                    }
                    PcmEncoding.FLOAT -> {
                        val x = input.float.toDouble()
                        output.putFloat((x * gain + overlay).coerceIn(-1.0, 1.0).toFloat())
                    }
                }
            }
        }
        // Drop a trailing partial frame, if any, so the caller sees the input consumed.
        input.position(input.limit())
        return frames
    }
}
