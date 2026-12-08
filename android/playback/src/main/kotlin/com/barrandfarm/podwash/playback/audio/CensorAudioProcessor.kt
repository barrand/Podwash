package com.barrandfarm.podwash.playback.audio

import androidx.media3.common.C
import androidx.media3.common.Timeline
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioProcessor.StreamMetadata
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer

/**
 * Media3 audio processor that censors decoded PCM by media time: zeroes mute and
 * enforced-skip spans sample-accurately (with ramps just outside them) and mixes the
 * overlay sound (beep/quack) into mute spans. The episode file is never modified.
 *
 * **Where it sits.** Installed via `DefaultAudioSink.Builder.setAudioProcessors`, it
 * runs before Media3's speed processor (Sonic), so it sees frames at the media rate:
 * frame count maps 1:1 to media time at any playback speed.
 *
 * **How it knows the time.** On every flush (seek, format change, speed change
 * re-setup), `DefaultAudioSink` passes [StreamMetadata.positionOffsetUs] = the media
 * position of the next input frame. The processor anchors there and counts frames.
 * A flush with [StreamMetadata.DEFAULT] (no position information, e.g. a bare
 * `flush()`) keeps counting from where it was.
 *
 * **Which episode.** The same flush carries the timeline and period of the stream, so
 * the processor resolves the media id of the episode it is processing. In a playlist
 * the next episode is decoded ahead of the transition the main thread sees; plans are
 * therefore keyed by media id ([setPlans]) and the right one is used from the first
 * frame of each item. [plan] is the fallback when the media id is unknown or unmapped.
 *
 * **Threads.** Called on the playback thread. Plans may be replaced from any thread;
 * each buffer is processed against a single snapshot.
 *
 * Requires audio offload to stay disabled (offloaded audio bypasses processors). Only
 * 16-bit and float PCM are handled; anything else makes the processor inactive
 * (passthrough), which is what DefaultAudioSink feeds it in practice.
 */
@UnstableApi
class CensorAudioProcessor : BaseAudioProcessor() {

    /** Plan for streams whose media id has no entry in [setPlans]. */
    @Volatile
    var plan: CensorPlan = CensorPlan.NONE

    @Volatile
    private var plansByMediaId: Map<String, CensorPlan> = emptyMap()

    /** Media id of the stream being processed, from the last flush that carried one. */
    @Volatile
    var streamMediaId: String? = null
        private set

    /** Replaces the per-episode plans (keyed by `MediaItem.mediaId`). */
    fun setPlans(plans: Map<String, CensorPlan>) {
        plansByMediaId = plans.toMap()
    }

    private fun currentPlan(): CensorPlan =
        streamMediaId?.let { plansByMediaId[it] } ?: plan

    private var anchorUs: Long = 0
    private var framesSinceAnchor: Long = 0

    /** Media time of the next frame to be queued (diagnostics and tests). */
    val nextFrameTimeUs: Long
        get() = if (inputAudioFormat.sampleRate > 0) {
            CensorPcm.frameTimeUs(anchorUs, framesSinceAnchor, inputAudioFormat.sampleRate)
        } else {
            anchorUs
        }

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat =
        if (encodingOf(inputAudioFormat.encoding) != null && inputAudioFormat.channelCount > 0) {
            inputAudioFormat
        } else {
            AudioProcessor.AudioFormat.NOT_SET
        }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val bytes = inputBuffer.remaining()
        if (bytes == 0) return
        val format = inputAudioFormat
        val encoding = encodingOf(format.encoding) ?: return
        val output = replaceOutputBuffer(bytes)
        val frames = CensorPcm.process(
            input = inputBuffer,
            output = output,
            encoding = encoding,
            channels = format.channelCount,
            sampleRate = format.sampleRate,
            anchorUs = anchorUs,
            firstFrame = framesSinceAnchor,
            plan = currentPlan(),
        )
        framesSinceAnchor += frames
        output.flip()
    }

    override fun onFlush(streamMetadata: StreamMetadata) {
        val hasPosition = streamMetadata !== StreamMetadata.DEFAULT && streamMetadata.positionOffsetUs != C.TIME_UNSET
        anchorUs = if (hasPosition) streamMetadata.positionOffsetUs else nextFrameTimeUs
        framesSinceAnchor = 0
        mediaIdOf(streamMetadata)?.let { streamMediaId = it }
    }

    private fun mediaIdOf(metadata: StreamMetadata): String? {
        val uid = metadata.periodUid ?: return null
        val timeline = metadata.timeline
        if (timeline.isEmpty) return null
        return try {
            val period = timeline.getPeriodByUid(uid, Timeline.Period())
            timeline.getWindow(period.windowIndex, Timeline.Window()).mediaItem.mediaId
        } catch (e: RuntimeException) {
            null
        }
    }

    override fun onReset() {
        anchorUs = 0
        framesSinceAnchor = 0
        streamMediaId = null
    }

    private fun encodingOf(encoding: Int): PcmEncoding? = when (encoding) {
        C.ENCODING_PCM_16BIT -> PcmEncoding.PCM_16
        C.ENCODING_PCM_FLOAT -> PcmEncoding.FLOAT
        else -> null
    }
}
