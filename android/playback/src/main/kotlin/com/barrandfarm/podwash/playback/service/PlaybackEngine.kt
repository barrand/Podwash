package com.barrandfarm.podwash.playback.service

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.PlayerMessage
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.mp3.Mp3Extractor
import com.barrandfarm.podwash.playback.PlaybackDependencies
import com.barrandfarm.podwash.playback.PlaybackState
import com.barrandfarm.podwash.playback.PlaybackStateHub
import com.barrandfarm.podwash.playback.PositionPolicy
import com.barrandfarm.podwash.playback.audio.CensorAudioProcessor
import com.barrandfarm.podwash.playback.audio.CensorPlan
import com.barrandfarm.podwash.playback.audio.MuteEnvelope
import com.barrandfarm.podwash.playback.audio.OverlayMode
import com.barrandfarm.podwash.playback.library.BrowseTree
import com.barrandfarm.podwash.playback.library.PlaybackEpisode
import com.barrandfarm.podwash.playback.queue.PlaylistEdit
import com.barrandfarm.podwash.playback.queue.QueueAdvance
import com.barrandfarm.podwash.playback.schedule.CensorAction
import com.barrandfarm.podwash.playback.schedule.CensorSpan
import com.barrandfarm.podwash.playback.schedule.IntervalSchedule
import com.barrandfarm.podwash.playback.schedule.SkipEnforcer
import com.barrandfarm.podwash.playback.timer.SleepTimer
import com.barrandfarm.podwash.playback.timer.SleepTimerRequest
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Owns the ExoPlayer and everything PodWash adds to it: censoring (audio processor
 * plans + skip seeks), replay overrides, the sleep timer, position persistence,
 * state publication to [PlaybackStateHub], and the planned next episode.
 *
 * ## Next episode
 * The playlist is kept as `[current, planned next]`, the next one chosen by the app's
 * queue rules ([com.barrandfarm.podwash.playback.queue.PlaybackQueue]). Its censor spans
 * are loaded before it is added, so a gapless transition (or Next from any controller)
 * is censored from its first frame with its own plan. A move onto the planned item is
 * reported to the queue for the app to commit. Nothing is planned while an "end of
 * episode" sleep timer runs or after the player ended. Main thread only.
 */
@OptIn(UnstableApi::class, FlowPreview::class)
internal class PlaybackEngine(
    context: Context,
    private val deps: PlaybackDependencies,
    private val clock: () -> Long = SystemClock::elapsedRealtime
) {
    private val processor = CensorAudioProcessor()
    val player: ExoPlayer = buildPlayer(context)

    // Immediate: span and overlay updates apply in the same main-loop turn they arrive.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val handler = Handler(Looper.getMainLooper())
    private val enforcer = SkipEnforcer()
    private val sleepTimer = SleepTimer(clock)
    private var overlayMode = OverlayMode.OFF

    /** Episodes resolved by the session (mediaId → episode), for state and persistence. */
    private val episodes = HashMap<String, PlaybackEpisode>()

    /** Loaded schedules for the current and next items (mediaId → schedule). */
    private val schedules = HashMap<String, IntervalSchedule>()
    private val spanJobs = HashMap<String, Job>()

    private var currentMediaId: String? = null
    private var lastKnownMediaId: String? = null

    /** Primed but not yet in the player's timeline; kept out of lookahead pruning. */
    private var pendingPrimed: String? = null
    private var lastKnownPositionMs = 0L
    private var lastKnownDurationMs = 0L
    private var lastSaveAtMs: Long? = null
    private var pendingOwnSeekMs: Long? = null
    private val skipMessages = ArrayList<PlayerMessage>()
    private var error: String? = null

    /** The item planned after the current one, and where it starts when reached. */
    private data class PlannedNext(val mediaId: String, val startPositionMs: Long)

    private var plannedNext: PlannedNext? = null
    private var planJob: Job? = null
    private var planDeferred = false

    /** True while this class edits the playlist, so its own edits don't re-trigger planning. */
    private var editingPlaylist = false

    private val ticker = object : Runnable {
        override fun run() {
            tick()
            handler.postDelayed(this, PlaybackStateHub.POSITION_PUBLISH_MS)
        }
    }

    private val listener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            persistCurrent(completed = reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO)
            pendingOwnSeekMs = null
            val from = currentMediaId
            val planned = plannedNext?.takeIf { it.mediaId == mediaItem?.mediaId && it.mediaId != from }
            plannedNext = null
            val ownMove = reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO ||
                reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK
            if (planned != null && from != null && ownMove) {
                reportAdvance(from, planned.mediaId, ended = reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO)
            }
            onCurrentItemChanged()
            if (planned != null && ownMove && planned.startPositionMs > 0) ownSeek(planned.startPositionMs)
            requestPlan()
        }

        override fun onPositionDiscontinuity(
            oldPosition: Player.PositionInfo,
            newPosition: Player.PositionInfo,
            reason: Int
        ) {
            if (reason != Player.DISCONTINUITY_REASON_SEEK &&
                reason != Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT
            ) {
                return
            }
            val own = pendingOwnSeekMs
            if (own != null && abs(newPosition.positionMs - own) <= OWN_SEEK_TOLERANCE_MS) {
                pendingOwnSeekMs = null
            } else if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                enforcer.onUserSeek(newPosition.positionMs * 1000)
                applyPlans()
            }
            publish()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (!isPlaying) persistCurrent(completed = false)
            publish()
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM) {
                sleepTimer.onEpisodeEnded()
                syncPauseAtEnd()
            }
            publish()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_ENDED) {
                persistCurrent(completed = true)
                if (sleepTimer.onEpisodeEnded()) syncPauseAtEnd()
            }
            if (playbackState == Player.STATE_READY) {
                error = null
                checkSkip()
                if (planDeferred) requestPlan()
            }
            publish()
        }

        override fun onTimelineChanged(timeline: Timeline, reason: Int) {
            refreshLookahead()
            armSkipMessages()
            // Someone else changed the playlist (a controller added or removed items):
            // restore [current, planned next].
            // A replaced current item is handled by onMediaItemTransition, which follows.
            if (!editingPlaylist && reason == Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED &&
                player.currentMediaItem?.mediaId == currentMediaId &&
                !playlistMatchesPlan()
            ) {
                requestPlan()
            }
            publish()
        }

        override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) = publish()

        override fun onPlayerError(e: PlaybackException) {
            error = e.message ?: e.errorCodeName
            publish()
        }
    }

    init {
        player.addListener(listener)
        scope.launch {
            deps.overlayMode.collect {
                overlayMode = it
                applyPlans()
                publish()
            }
        }
        scope.launch { deps.queue.changes.debounce(PLAN_DEBOUNCE_MS).collect { requestPlan() } }
        handler.post(ticker)
    }

    // --- Episode resolution (called by the session callback) -------------------------

    /** Remembers [episode] and returns the playable MediaItem for it. */
    fun mediaItemFor(episode: PlaybackEpisode): MediaItem {
        val item = MediaItems.episodeItem(episode)
        episodes[item.mediaId] = episode
        return item
    }

    /**
     * Seeds the schedule for [mediaId] before its item reaches the player, so censoring
     * is in force from the first decoded frame. The live subscription takes over later.
     */
    fun primeSpans(mediaId: String, spans: List<CensorSpan>) {
        schedules[mediaId] = IntervalSchedule.of(spans)
        pendingPrimed = mediaId
        applyPlans()
    }

    // --- PodWash commands ------------------------------------------------------------

    fun setSleepTimer(request: SleepTimerRequest) {
        sleepTimer.set(request)
        syncPauseAtEnd()
        // "End of episode" must stop at the end, so it drops (and later restores) the plan.
        requestPlan()
        publish()
    }

    fun extendSleepTimer(byMs: Long) {
        sleepTimer.extend(byMs)
        publish()
    }

    fun replayLastSkip(): Boolean {
        val startUs = enforcer.replayLastSkip() ?: return false
        applyPlans()
        ownSeek(startUs / 1000)
        return true
    }

    fun replay(span: CensorSpan) {
        val startUs = enforcer.replay(span)
        applyPlans()
        ownSeek(startUs / 1000)
    }

    fun release() {
        persistCurrent(completed = player.playbackState == Player.STATE_ENDED)
        handler.removeCallbacks(ticker)
        scope.cancel()
        skipMessages.forEach { it.cancel() }
        player.removeListener(listener)
        player.release()
        PlaybackStateHub.reset()
    }

    // --- Next episode --------------------------------------------------------------------

    /**
     * Asks the queue what follows the current episode and plans it into the player.
     * Latest call wins. A candidate whose spans don't load in time is retried later
     * rather than planned uncensored.
     */
    private fun requestPlan() {
        planJob?.cancel()
        planJob = null
        val mediaId = currentMediaId
        val episodeId = mediaId?.let(BrowseTree::episodeIdOf)
        // An ended player resumes planning once something new plays (see onPlaybackStateChanged).
        planDeferred = episodeId != null && player.playbackState == Player.STATE_ENDED
        if (episodeId == null || sleepTimer.pausesAtEndOfEpisode || planDeferred) {
            setPlannedNext(null, null, null)
            return
        }
        planJob = scope.launch {
            while (true) {
                val next = try {
                    deps.queue.next(episodeId)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                }
                val episode = next?.episode?.takeIf { BrowseTree.mediaIdFor(it.id) != mediaId }
                if (next == null || episode == null) {
                    if (currentMediaId == mediaId) setPlannedNext(null, null, null)
                    return@launch
                }
                val nextMediaId = BrowseTree.mediaIdFor(episode.id)
                val spans = if (nextMediaId in schedules) {
                    null
                } else {
                    withTimeoutOrNull(SPAN_LOAD_TIMEOUT_MS) { deps.censorSpans.spans(episode.id).first() }
                }
                if (spans == null && nextMediaId !in schedules) {
                    delay(PLAN_RETRY_MS)
                    continue
                }
                val start = if (next.fromStart) {
                    0L
                } else {
                    PositionPolicy.resumePositionMs(deps.positions.savedPositionMs(episode.id), episode.durationMs ?: 0)
                }
                if (currentMediaId != mediaId) return@launch
                setPlannedNext(PlannedNext(nextMediaId, start), mediaItemFor(episode), spans)
                return@launch
            }
        }
    }

    private fun setPlannedNext(planned: PlannedNext?, item: MediaItem?, spans: List<CensorSpan>?) {
        val ids = playlistIds()
        val edit = PlaylistEdit.toPlan(ids, player.currentMediaItemIndex, planned?.mediaId)
        plannedNext = planned
        if (!edit.isEmpty) {
            editingPlaylist = true
            try {
                edit.tailFrom?.let { player.removeMediaItems(it, ids.size) }
                if (edit.removeBefore > 0) player.removeMediaItems(0, edit.removeBefore)
                if (edit.append != null && item != null) player.addMediaItem(item)
            } finally {
                editingPlaylist = false
            }
            refreshLookahead()
        }
        if (planned != null && spans != null) schedules[planned.mediaId] = IntervalSchedule.of(spans)
        applyPlans()
        publish()
    }

    private fun playlistMatchesPlan(): Boolean =
        PlaylistEdit.toPlan(playlistIds(), player.currentMediaItemIndex, plannedNext?.mediaId).isEmpty

    private fun playlistIds(): List<String> = (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId }

    private fun reportAdvance(fromMediaId: String, toMediaId: String, ended: Boolean) {
        val fromId = BrowseTree.episodeIdOf(fromMediaId) ?: return
        val toId = BrowseTree.episodeIdOf(toMediaId) ?: return
        val known = lastKnownMediaId == fromMediaId
        val duration = if (known) lastKnownDurationMs else 0
        val position = if (ended) {
            duration
        } else if (known) {
            lastKnownPositionMs
        } else {
            0
        }
        val advance = QueueAdvance(
            fromEpisodeId = fromId,
            toEpisodeId = toId,
            reason = if (ended) QueueAdvance.Reason.ENDED else QueueAdvance.Reason.SKIPPED,
            fromPositionMs = position,
            fromDurationMs = duration
        )
        try {
            deps.queue.onAdvanced(advance)
        } catch (e: Exception) {
            error = e.message
        }
    }

    // --- Internals ---------------------------------------------------------------------

    private fun onCurrentItemChanged() {
        val mediaId = player.currentMediaItem?.mediaId
        if (mediaId != currentMediaId) {
            currentMediaId = mediaId
            enforcer.onEpisodeChanged()
            lastSaveAtMs = null
        }
        enforcer.schedule = mediaId?.let { schedules[it] } ?: IntervalSchedule.EMPTY
        refreshLookahead()
        applyPlans()
        checkSkip()
        publish()
    }

    /** Keeps span subscriptions for the current item and the next one only. */
    private fun refreshLookahead() {
        val wanted = buildList {
            val index = player.currentMediaItemIndex
            if (index != C.INDEX_UNSET && index < player.mediaItemCount) {
                add(player.getMediaItemAt(index).mediaId)
                if (index + 1 < player.mediaItemCount) add(player.getMediaItemAt(index + 1).mediaId)
            }
        }.filter { BrowseTree.episodeIdOf(it) != null }.toSet()

        (spanJobs.keys - wanted).forEach { id -> spanJobs.remove(id)?.cancel() }
        (schedules.keys - wanted - (pendingPrimed ?: "")).forEach { id -> schedules.remove(id) }
        if (pendingPrimed in wanted) pendingPrimed = null
        for (mediaId in wanted - spanJobs.keys) {
            val episodeId = BrowseTree.episodeIdOf(mediaId) ?: continue
            spanJobs[mediaId] = scope.launch {
                deps.censorSpans.spans(episodeId).collect { spans ->
                    schedules[mediaId] = IntervalSchedule.of(spans)
                    if (mediaId == currentMediaId) enforcer.schedule = schedules.getValue(mediaId)
                    applyPlans()
                    if (mediaId == currentMediaId) {
                        checkSkip()
                        publish()
                    }
                }
            }
        }
    }

    /** Pushes per-episode audio plans to the processor and re-arms skip boundaries. */
    private fun applyPlans() {
        val plans = schedules.mapValues { (mediaId, schedule) ->
            val overrides = if (mediaId == currentMediaId) enforcer.overrides else emptySet()
            CensorPlan(MuteEnvelope.of(schedule.silencedSpans(overrides), schedule.fadeUs), overlayMode)
        }
        processor.setPlans(plans)
        processor.plan = currentMediaId?.let { plans[it] } ?: CensorPlan.NONE
        armSkipMessages()
    }

    /**
     * Player messages at each enforced skip start fire on the main looper exactly when
     * playback reaches them; the periodic tick is the safety net.
     */
    private fun armSkipMessages() {
        skipMessages.forEach { it.cancel() }
        skipMessages.clear()
        val index = player.currentMediaItemIndex
        if (index == C.INDEX_UNSET || player.currentTimeline.isEmpty) return
        val overrides = enforcer.overrides
        enforcer.schedule.spans
            .filter { it.action == CensorAction.SKIP && it.key !in overrides }
            .forEach { span ->
                skipMessages += player.createMessage { _, _ -> checkSkip() }
                    .setLooper(Looper.getMainLooper())
                    .setPosition(index, (span.startUs + 999) / 1000)
                    .setDeleteAfterDelivery(false)
                    .send()
            }
    }

    private fun checkSkip() {
        if (currentMediaId == null) return
        val state = player.playbackState
        if (state != Player.STATE_READY && state != Player.STATE_BUFFERING) return
        val before = enforcer.overrides
        val jump = enforcer.onPlaybackPosition(player.currentPosition * 1000)
        if (enforcer.overrides != before) applyPlans()
        if (jump != null) {
            val duration = player.duration
            val targetMs = (jump.toUs + 999) / 1000
            ownSeek(if (duration != C.TIME_UNSET) minOf(targetMs, duration) else targetMs)
        }
    }

    private fun ownSeek(positionMs: Long) {
        pendingOwnSeekMs = positionMs
        player.seekTo(positionMs)
        publish()
    }

    private fun syncPauseAtEnd() {
        player.pauseAtEndOfMediaItems = sleepTimer.pausesAtEndOfEpisode
    }

    private fun tick() {
        if (sleepTimer.tick()) {
            player.pause()
            syncPauseAtEnd()
        }
        checkSkip()
        player.currentMediaItem?.let { item ->
            lastKnownMediaId = item.mediaId
            lastKnownPositionMs = player.currentPosition
            if (player.duration != C.TIME_UNSET) lastKnownDurationMs = player.duration
        }
        if (player.isPlaying && PositionPolicy.shouldSave(clock(), lastSaveAtMs)) persistCurrent(completed = false)
        publish()
    }

    private fun persistCurrent(completed: Boolean) {
        val mediaId = currentMediaId ?: return
        val episodeId = BrowseTree.episodeIdOf(mediaId) ?: return
        val stillCurrent = player.currentMediaItem?.mediaId == mediaId
        // Never record another episode's last position under this id.
        if (!stillCurrent && lastKnownMediaId != mediaId) return
        val position = if (stillCurrent) player.currentPosition else lastKnownPositionMs
        val duration = if (stillCurrent && player.duration != C.TIME_UNSET) player.duration else lastKnownDurationMs
        deps.positions.savePosition(
            episodeId = episodeId,
            positionMs = if (completed) duration.coerceAtLeast(position) else position,
            durationMs = duration,
            completed = completed || PositionPolicy.isCompleted(position, duration)
        )
        lastSaveAtMs = clock()
    }

    private fun publish() {
        val item = player.currentMediaItem
        val positionMs = if (item != null) player.currentPosition else 0
        val overrides = enforcer.overrides
        PlaybackStateHub.publish(
            PlaybackState(
                episode = item?.let { episodes[it.mediaId] ?: MediaItems.episodeFrom(it) },
                positionMs = positionMs,
                bufferedPositionMs = player.bufferedPosition,
                durationMs = player.duration.takeIf { it != C.TIME_UNSET } ?: 0,
                isPlaying = player.isPlaying,
                playWhenReady = player.playWhenReady,
                isBuffering = player.playbackState == Player.STATE_BUFFERING,
                ended = item != null && player.playbackState == Player.STATE_ENDED,
                speed = player.playbackParameters.speed,
                activeSpan = enforcer.schedule.activeAt(positionMs * 1000, overrides),
                lastSkip = enforcer.lastSkip,
                overlayMode = overlayMode,
                sleepTimer = sleepTimer.state,
                upNext = (player.currentMediaItemIndex + 1 until player.mediaItemCount).mapNotNull {
                    BrowseTree.episodeIdOf(player.getMediaItemAt(it).mediaId)
                },
                error = error
            )
        )
    }

    private fun buildPlayer(context: Context): ExoPlayer {
        val renderers = object : DefaultRenderersFactory(context) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioOutputPlaybackParameters: Boolean
            ): AudioSink = DefaultAudioSink.Builder(context)
                .setEnableFloatOutput(enableFloatOutput)
                .setEnableAudioOutputPlaybackParameters(enableAudioOutputPlaybackParameters)
                .setAudioProcessors(arrayOf(processor))
                .build()
        }
        // Accurate seeking in VBR MP3 without a usable TOC, and in header-less CBR files:
        // the censor schedule is in exact media time, so the player's clock must be too.
        val extractors = DefaultExtractorsFactory()
            .setConstantBitrateSeekingEnabled(true)
            .setMp3ExtractorFlags(Mp3Extractor.FLAG_ENABLE_INDEX_SEEKING)
        return ExoPlayer.Builder(context, renderers, DefaultMediaSourceFactory(context, extractors))
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
                    .build(),
                /* handleAudioFocus = */
                true
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .setSeekBackIncrementMs(deps.jumpBackMs)
            .setSeekForwardIncrementMs(deps.jumpForwardMs)
            .build()
    }

    private companion object {
        const val OWN_SEEK_TOLERANCE_MS = 50L

        /** Coalesces bursts of queue changes (a reorder, a batch of state updates). */
        const val PLAN_DEBOUNCE_MS = 300L

        /** Longest a planned episode's first span list may take before planning retries. */
        const val SPAN_LOAD_TIMEOUT_MS = 2_000L
        const val PLAN_RETRY_MS = 15_000L
    }
}
