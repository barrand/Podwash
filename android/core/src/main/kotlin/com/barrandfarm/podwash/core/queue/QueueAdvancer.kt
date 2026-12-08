package com.barrandfarm.podwash.core.queue

import com.barrandfarm.podwash.core.history.ListeningHistory
import com.barrandfarm.podwash.core.model.Episode
import com.barrandfarm.podwash.core.model.EpisodeKey
import com.barrandfarm.podwash.core.model.EpisodeReadinessResolver
import com.barrandfarm.podwash.core.model.HistoryEntry
import com.barrandfarm.podwash.core.model.NowPlayingSession
import com.barrandfarm.podwash.core.model.QueueEntry
import com.barrandfarm.podwash.core.model.QueueIntent
import com.barrandfarm.podwash.core.repository.Clock
import com.barrandfarm.podwash.core.repository.ListeningStores
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Playback handoff rules over the repositories (iOS `QueueCoordinator` +
 * `AppShellModel.resolveUpcomingAdvance`, ADR-009 §5, ADR-027 §4, ADR-029 §1).
 *
 * Flow: the player reports an end ([onPlaybackEnded]) or Next ([onSkipToNext]) and gets an
 * [AdvanceDecision]. For [AdvanceDecision.Play] it stages the next episode and then calls
 * [accept]; only acceptance consumes the Up Next entry, resets a replay and moves the
 * session. A rejected or superseded handoff ([reject]) leaves every entry and position as
 * it was. [AdvanceDecision.Waiting] keeps the session; call [resumePendingAdvance] when
 * preparation changes.
 *
 * One instance per process; calls are serialised.
 */
class QueueAdvancer(
    private val stores: ListeningStores,
    private val clock: Clock = Clock.SYSTEM,
    private val newRunId: () -> String = { UUID.randomUUID().toString() }
) {
    private val lock = Mutex()

    /** Binge show Smart Autoplay is staying in (in memory, like iOS). */
    var activeBingeFeedUrl: String? = null
        private set

    /** Episode an unfinished handoff started from (Waiting, or Play not yet accepted). */
    var pendingAdvanceFrom: EpisodeKey? = null
        private set

    /** Run the listener left with Next; its late end callback is stale. */
    private var leftRunId: String? = null

    /** Visible Up Next + two-item autoplay forecast after [currentKey]. */
    suspend fun playbackPlan(currentKey: EpisodeKey?): PlaybackPlan {
        val manual = ManualQueue.keys(stores.queue.entries()).filter { it != currentKey }
        val settings = stores.settings.settings()
        val forecast = if (settings.smartAutoplayEnabled) forecast(currentKey, manual.toSet()) else emptyList()
        return PlaybackPlan.build(manual, forecast, settings.smartAutoplayEnabled)
    }

    /**
     * Smart Autoplay prediction, independent of the Smart Autoplay setting (automatic
     * preparation may still use it). Never includes [currentKey] or [excluding].
     */
    suspend fun forecast(
        currentKey: EpisodeKey?,
        excluding: Set<EpisodeKey>,
        count: Int = SmartOrderEngine.FORECAST_COUNT
    ): List<ComingUpItem> {
        val shows = SmartOrderShow.build(
            stores.podcasts.observePodcasts().first(),
            stores.podcasts.observeAllEpisodes().first(),
            stores.states.observeStates().first()
        )
        return SmartOrderEngine(activeBingeFeedUrl).peek(count, shows, currentKey, excluding)
    }

    /** Readiness of one candidate for an automatic handoff. */
    suspend fun candidateStatus(key: EpisodeKey, intent: QueueIntent): CandidateStatus {
        val podcast = stores.podcasts.podcast(key.feedUrl) ?: return CandidateStatus.UNAVAILABLE
        val inCatalog = stores.podcasts.episode(key) != null
        val state = stores.states.state(key)
        return when (intent) {
            // A queued replay may resolve through its History source, but always needs local
            // audio and current preparation before it can advance (listening-history.md §C).
            QueueIntent.REPLAY -> when {
                !inCatalog && stores.history.entry(key) == null -> CandidateStatus.UNAVAILABLE
                EpisodeReadinessResolver.isReadyOffline(state) -> CandidateStatus.READY
                EpisodeReadinessResolver.isTerminallyUnavailable(state) -> CandidateStatus.UNAVAILABLE
                else -> CandidateStatus.PENDING
            }
            QueueIntent.PLAY -> when {
                !inCatalog -> CandidateStatus.UNAVAILABLE
                EpisodeReadinessResolver.isReadyForSeamlessPlay(state, podcast.cleaningEnabled) -> CandidateStatus.READY
                EpisodeReadinessResolver.isTerminallyUnavailable(state) -> CandidateStatus.UNAVAILABLE
                else -> CandidateStatus.PENDING
            }
        }
    }

    /**
     * Natural end of playback run [runId]. Marks the episode played (position at the end
     * when [durationSeconds] is known), dates History once per run, then resolves the
     * handoff. A callback from a replaced run, or one the listener left with Next, is
     * [AdvanceDecision.Stale]. Repeating a run's callback (e.g. relaunch while Waiting)
     * records nothing again and only resolves the handoff.
     */
    suspend fun onPlaybackEnded(key: EpisodeKey, durationSeconds: Double?, runId: String): AdvanceDecision =
        lock.withLock {
            val session = stores.session.session()
            if (runId == leftRunId) return@withLock AdvanceDecision.Stale
            if (session != null &&
                (session.key != key || (session.playbackRunId != null && session.playbackRunId != runId))
            ) {
                return@withLock AdvanceDecision.Stale
            }
            stores.transactions.inTransaction {
                if (stores.history.entry(key)?.completedRunId != runId) {
                    stores.states.update(key) { it.completed(durationSeconds) }
                    val (episode, showTitle) = displaySource(key)
                    if (episode != null) {
                        stores.history.update(key) { existing ->
                            ListeningHistory.recordCompletion(existing, episode, showTitle, runId, clock.now())
                                ?: existing
                        }
                    }
                }
            }
            advanceFrom(key)
        }

    /**
     * Listener pressed Next: keep the outgoing episode's position (it stays unplayed and
     * eligible for autoplay, so it remains resumable) and resolve the handoff.
     */
    suspend fun onSkipToNext(key: EpisodeKey, positionSeconds: Double?): AdvanceDecision = lock.withLock {
        if (positionSeconds != null) {
            stores.states.update(key) { it.copy(positionSeconds = positionSeconds.coerceAtLeast(0.0)) }
        }
        stores.session.session()?.takeIf { it.key == key }?.playbackRunId?.let { leftRunId = it }
        advanceFrom(key)
    }

    /** Re-resolves a held handoff after preparation changed. Never records completion again. */
    suspend fun resumePendingAdvance(): AdvanceDecision? = lock.withLock {
        pendingAdvanceFrom?.let { advanceFrom(it) }
    }

    fun cancelPendingAdvance() {
        pendingAdvanceFrom = null
    }

    /**
     * Commits a staged [AdvanceDecision.Play] after the player accepted it. Revalidates
     * that the exact Up Next entry (key and intent) is still queued; returns false and
     * changes nothing when it is not (removed, replaced or already consumed). On success,
     * atomically: consumes the entry, resets a replay to zero, stores the session with
     * [runId] and marks the show heard.
     */
    suspend fun accept(decision: AdvanceDecision.Play, runId: String = newRunId()): Boolean = lock.withLock {
        val ok = stores.transactions.inTransaction {
            val entry = decision.manualEntry
            if (entry != null && entry !in stores.queue.entries()) return@inTransaction false
            if (entry != null) stores.queue.update { ManualQueue.remove(it, decision.key) }
            begin(decision.key, decision.intent, runId)
            true
        }
        if (ok) {
            pendingAdvanceFrom = null
            leftRunId = null
        }
        ok
    }

    /** Playback could not start the staged decision: nothing is consumed or reset. */
    fun reject(@Suppress("UNUSED_PARAMETER") decision: AdvanceDecision.Play) {
        // Deliberately empty: entries, positions and the pending handoff stay as they were.
    }

    /**
     * Listener chose [key] directly (Library / Queue / History Play) and playback accepted it.
     * The interrupted, unfinished episode goes first in Up Next so it stays resumable
     * (`[A, B, C]` + current `X`, selecting `B` → `[X, A, C]`); a finished one is not put back.
     * [interruptedPositionSeconds] is the outgoing episode's live position, when known.
     * A replay starts at zero; an ordinary pick resumes its saved position.
     */
    suspend fun startImmediately(
        key: EpisodeKey,
        intent: QueueIntent = QueueIntent.PLAY,
        interruptedPositionSeconds: Double? = null,
        runId: String = newRunId()
    ): NowPlayingSession = lock.withLock {
        val session = stores.transactions.inTransaction {
            val current = stores.session.session()
            if (current != null && current.key == key && intent == QueueIntent.PLAY) return@inTransaction current
            val interrupted = current?.key?.takeIf { it != key }
            if (interrupted != null && interruptedPositionSeconds != null) {
                stores.states.update(interrupted) {
                    it.copy(positionSeconds = interruptedPositionSeconds.coerceAtLeast(0.0))
                }
            }
            val keepInterrupted = interrupted?.takeIf { !stores.states.state(it).isPlayed }
            stores.queue.update { ManualQueue.interruptFor(it, key, keepInterrupted) }
            begin(key, intent, runId)
        }
        pendingAdvanceFrom = null
        leftRunId = null
        session
    }

    private suspend fun begin(key: EpisodeKey, intent: QueueIntent, runId: String): NowPlayingSession {
        if (intent == QueueIntent.REPLAY) stores.states.update(key) { it.resetForReplay() }
        val session = NowPlayingSession(key, runId, isReplay = intent == QueueIntent.REPLAY)
        stores.session.set(session)
        val podcast = stores.podcasts.updatePodcast(key.feedUrl) { it.copy(lastHeardAt = clock.now()) }
        // Entering a binge show (by rotation or manually) stays in it; anything else resumes rotation.
        activeBingeFeedUrl = if (podcast?.isBinge == true) key.feedUrl else null
        return session
    }

    private suspend fun advanceFrom(from: EpisodeKey): AdvanceDecision {
        val plan = playbackPlan(from)
        val manual = stores.queue.entries().filter { it.key != from }
        val statuses = HashMap<Pair<EpisodeKey, QueueIntent>, CandidateStatus>()
        for (e in manual) statuses[e.key to e.intent] = candidateStatus(e.key, e.intent)
        for (a in plan.autoplay) statuses[a.key to QueueIntent.PLAY] = candidateStatus(a.key, QueueIntent.PLAY)
        val decision = AdvancePolicy.resolve(manual, plan) { k, i -> statuses.getValue(k to i) }
        when (decision) {
            is AdvanceDecision.Play, is AdvanceDecision.Waiting -> pendingAdvanceFrom = from
            AdvanceDecision.Stop -> {
                pendingAdvanceFrom = null
                stores.session.set(null)
            }
            AdvanceDecision.Stale -> Unit
        }
        return decision
    }

    private suspend fun displaySource(key: EpisodeKey): Pair<Episode?, String> {
        val podcast = stores.podcasts.podcast(key.feedUrl)
        val episode = stores.podcasts.episode(key) ?: stores.history.entry(key)?.asEpisode()
        return episode to (podcast?.title ?: stores.history.entry(key)?.showTitle ?: "")
    }

    private fun HistoryEntry.asEpisode() = Episode(key, episodeTitle, publishedAt, audioUrl)

    /** Entries currently in Up Next (for callers that need the exact entry). */
    suspend fun entry(key: EpisodeKey): QueueEntry? = stores.queue.entries().firstOrNull { it.key == key }
}
