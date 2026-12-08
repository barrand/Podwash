package com.barrandfarm.podwash.app

import com.barrandfarm.podwash.core.model.EpisodeKey
import com.barrandfarm.podwash.core.model.QueueIntent
import com.barrandfarm.podwash.core.queue.AdvanceDecision
import com.barrandfarm.podwash.core.queue.QueueAdvancer
import com.barrandfarm.podwash.core.repository.ListeningStores
import com.barrandfarm.podwash.core.session.RestoreOutcome
import com.barrandfarm.podwash.core.session.SessionRestore
import com.barrandfarm.podwash.playback.PlaybackState
import com.barrandfarm.podwash.playback.timer.SleepTimerState
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The player as restored on launch: shown paused, loaded only when the listener presses Play. */
data class RestoredEpisode(val key: EpisodeKey, val positionSeconds: Double)

/**
 * Connects the player to the queue rules (`QueueAdvancer`, `SessionRestore`).
 *
 * The player only ever holds one episode; this class decides every handoff. A natural end calls
 * `onPlaybackEnded` with the session's run ID, Next calls `onSkipToNext`, and a direct Play calls
 * `startImmediately`. A `Play` decision is accepted before the next episode is loaded, so its Up
 * Next entry is already consumed when the service resolves it. `Waiting` holds the handoff until
 * preparation changes ([resumePending]).
 *
 * On launch [restoreSession] shows the last session paused (ADR-027: never autoplay). A session
 * that ended while waiting for preparation resumes its handoff with the same run ID, so History
 * is not dated twice.
 */
class PlaybackCoordinator(
    private val stores: ListeningStores,
    private val advancer: QueueAdvancer,
    private val player: PlaybackPort,
    private val overrides: PlaybackOverrides,
    private val scope: CoroutineScope,
    private val newRunId: () -> String = { UUID.randomUUID().toString() }
) {
    private val lock = Mutex()
    private val mutableRestored = MutableStateFlow<RestoredEpisode?>(null)

    /** The session restored on launch, until the player loads something. */
    val restored: StateFlow<RestoredEpisode?> = mutableRestored.asStateFlow()

    /** Whether a held handoff should start playing once it resolves (false after a relaunch). */
    private var playWhenHandoffResolves = false
    private var lastEpisodeId: String? = null
    private var handledEnd: String? = null
    private var lastSleepTimer: SleepTimerState = SleepTimerState.Off

    fun start() {
        scope.launch { player.state.collect { onPlayerState(it) } }
    }

    suspend fun restoreSession() = lock.withLock {
        when (val outcome = SessionRestore.restore(stores)) {
            is RestoreOutcome.Restore -> {
                val key = outcome.episode.key
                mutableRestored.value = RestoredEpisode(key, outcome.positionSeconds)
                if (outcome.endedAwaitingAdvance) {
                    val decision = advancer.onPlaybackEnded(
                        key,
                        outcome.episode.durationSeconds,
                        outcome.playbackRunId ?: newRunId()
                    )
                    handle(decision, autoplay = false)
                }
            }
            RestoreOutcome.NoSession, is RestoreOutcome.Cleared -> mutableRestored.value = null
        }
    }

    /** Library / Queue / History Play. [intent] REPLAY starts at zero. */
    suspend fun play(
        key: EpisodeKey,
        intent: QueueIntent = QueueIntent.PLAY,
        mode: PlaybackMode = PlaybackMode.CLEANED
    ) = lock.withLock {
        overrides.set(key, mode)
        val current = player.state.value
        val interrupted = current.episode?.let { current.positionMs / 1000.0 }
        advancer.startImmediately(key, intent, interrupted, newRunId())
        load(key, fromStart = intent == QueueIntent.REPLAY)
    }

    /** Play/pause; loads the restored episode on the first press after a relaunch. */
    fun togglePlayPause() {
        val restored = mutableRestored.value
        if (player.state.value.episode == null && restored != null) {
            mutableRestored.value = null
            player.play(EpisodeIds.encode(restored.key))
        } else {
            player.togglePlayPause()
        }
    }

    /** Seeks the loaded episode, or moves the restored position before anything is loaded. */
    fun seekTo(seconds: Double) {
        val restored = mutableRestored.value
        if (player.state.value.episode == null && restored != null) {
            scope.launch {
                stores.states.update(restored.key) { it.copy(positionSeconds = seconds.coerceAtLeast(0.0)) }
            }
            mutableRestored.update { it?.copy(positionSeconds = seconds.coerceAtLeast(0.0)) }
        } else {
            player.seekTo((seconds * 1000).toLong().coerceAtLeast(0))
        }
    }

    /** Next: keeps the outgoing position and resolves the handoff. */
    suspend fun next() = lock.withLock {
        val state = player.state.value
        val key = state.episode?.id?.let(EpisodeIds::decode) ?: mutableRestored.value?.key ?: return@withLock
        val position = if (state.episode != null) state.positionMs / 1000.0 else mutableRestored.value?.positionSeconds
        val decision = advancer.onSkipToNext(key, position)
        if (decision is AdvanceDecision.Waiting) player.pause()
        handle(decision, autoplay = true)
    }

    /** Re-checks a held handoff; called when preparation state changes. */
    suspend fun resumePending() = lock.withLock {
        if (advancer.pendingAdvanceFrom == null) return@withLock
        val decision = advancer.resumePendingAdvance() ?: return@withLock
        if (decision !is AdvanceDecision.Waiting) handle(decision, autoplay = playWhenHandoffResolves)
    }

    private suspend fun onPlayerState(state: PlaybackState) {
        val id = state.episode?.id
        // An episode the service loaded on its own (Android Auto, a Bluetooth resume): adopt it
        // as the session so the queue rules follow.
        if (id != null && id != lastEpisodeId) {
            lastEpisodeId = id
            mutableRestored.value = null
            val key = EpisodeIds.decode(id)
            if (key != null) {
                lock.withLock {
                    if (stores.session.session()?.key != key) advancer.startImmediately(key, runId = newRunId())
                }
            }
        }
        if (id == null) lastEpisodeId = null
        val endToken = id?.takeIf { state.ended }
        if (endToken != null && endToken != handledEnd) {
            handledEnd = endToken
            onEnded(endToken, state)
        }
        if (!state.ended) handledEnd = null
        lastSleepTimer = state.sleepTimer
    }

    private suspend fun onEnded(id: String, state: PlaybackState) = lock.withLock {
        val key = EpisodeIds.decode(id) ?: return@withLock
        val runId = stores.session.session()?.takeIf { it.key == key }?.playbackRunId ?: newRunId()
        val duration = state.durationMs.takeIf { it > 0 }?.let { it / 1000.0 }
        val decision = advancer.onPlaybackEnded(key, duration, runId)
        if (lastSleepTimer == SleepTimerState.EndOfEpisode || state.sleepTimer == SleepTimerState.EndOfEpisode) {
            // "End of episode" sleep: record the completion, then stop instead of advancing.
            advancer.cancelPendingAdvance()
            return@withLock
        }
        handle(decision, autoplay = true)
    }

    private suspend fun handle(decision: AdvanceDecision, autoplay: Boolean) {
        when (decision) {
            is AdvanceDecision.Play -> {
                if (!advancer.accept(decision, newRunId())) return
                if (autoplay) {
                    load(decision.key, fromStart = decision.startsFromBeginning)
                } else {
                    val position = if (decision.startsFromBeginning) {
                        0.0
                    } else {
                        stores.states.state(
                            decision.key
                        ).positionSeconds
                    }
                    mutableRestored.value = RestoredEpisode(decision.key, position)
                }
                playWhenHandoffResolves = false
            }
            is AdvanceDecision.Waiting -> playWhenHandoffResolves = autoplay
            AdvanceDecision.Stop -> {
                playWhenHandoffResolves = false
                if (autoplay) player.stop()
                mutableRestored.value = null
            }
            AdvanceDecision.Stale -> Unit
        }
    }

    private fun load(key: EpisodeKey, fromStart: Boolean) {
        mutableRestored.value = null
        val id = EpisodeIds.encode(key)
        lastEpisodeId = id
        player.play(id, if (fromStart) 0L else null)
    }
}

/** Per-episode playback mode (Play Original, Play Without Ad Skipping), in memory like iOS. */
class PlaybackOverrides {
    private val modes = MutableStateFlow<Map<EpisodeKey, PlaybackMode>>(emptyMap())
    val all: StateFlow<Map<EpisodeKey, PlaybackMode>> = modes.asStateFlow()

    fun set(key: EpisodeKey, mode: PlaybackMode) = modes.update {
        if (mode == PlaybackMode.CLEANED) it - key else it + (key to mode)
    }

    fun mode(key: EpisodeKey): PlaybackMode = modes.value[key] ?: PlaybackMode.CLEANED
}
