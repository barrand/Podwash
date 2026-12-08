package com.barrandfarm.podwash.core.queue

import com.barrandfarm.podwash.core.model.EpisodeKey
import com.barrandfarm.podwash.core.model.QueueEntry
import com.barrandfarm.podwash.core.model.QueueIntent

/** Whether an upcoming candidate can start right now. */
enum class CandidateStatus {
    /** Can start without waiting (ready offline, or a cleaning-off channel). */
    READY,
    /** Download or preparation still in progress or not started; worth waiting for. */
    PENDING,
    /** Terminal failure or unresolvable source; stays visible for recovery but is never waited on. */
    UNAVAILABLE,
}

/** What should happen after an episode ends or the listener presses Next. */
sealed interface AdvanceDecision {
    /**
     * Start [key]. Nothing has been changed yet: the caller stages playback and then calls
     * `QueueAdvancer.accept` (or `reject`). A manual entry is consumed only on acceptance.
     *
     * @param manualEntry the exact Up Next entry this consumes, or null for an autoplay pick.
     */
    data class Play(
        val key: EpisodeKey,
        val intent: QueueIntent,
        val manualEntry: QueueEntry?,
    ) : AdvanceDecision {
        val startsFromBeginning: Boolean get() = intent == QueueIntent.REPLAY
    }

    /** Hold at the handoff boundary until [key] is prepared; the session is kept. */
    data class Waiting(val key: EpisodeKey) : AdvanceDecision

    /** Nothing left: stop and clear the durable session (ADR-027). */
    data object Stop : AdvanceDecision

    /** The end callback belongs to a replaced or already-left playback run; do nothing. */
    data object Stale : AdvanceDecision
}

/**
 * Pure advance policy (ADR-029 §1, iOS `resolveUpcomingAdvance`).
 *
 * 1. Manual Up Next has precedence: the first READY manual entry plays. Unready entries
 *    before it stay in place, untouched.
 * 2. Else the first READY item of the autoplay forecast (empty when Smart Autoplay is off).
 * 3. Else wait for the first PENDING manual entry, then the first PENDING forecast item.
 * 4. Else stop.
 *
 * UNAVAILABLE entries are skipped and never waited on. (iOS applies this only to queued
 * replays; Android applies it to every entry so a terminal failure cannot stall the
 * handoff forever. The entry stays in Up Next for Retry / removal.)
 */
object AdvancePolicy {
    fun resolve(
        manual: List<QueueEntry>,
        plan: PlaybackPlan,
        status: (EpisodeKey, QueueIntent) -> CandidateStatus,
    ): AdvanceDecision {
        val planned = plan.manual.toSet()
        val manualCandidates = ManualQueue.normalized(manual).filter { it.key in planned }
        for (entry in manualCandidates) {
            if (status(entry.key, entry.intent) == CandidateStatus.READY) {
                return AdvanceDecision.Play(entry.key, entry.intent, entry)
            }
        }
        for (item in plan.autoplay) {
            if (status(item.key, QueueIntent.PLAY) == CandidateStatus.READY) {
                return AdvanceDecision.Play(item.key, QueueIntent.PLAY, null)
            }
        }
        manualCandidates.firstOrNull { status(it.key, it.intent) == CandidateStatus.PENDING }
            ?.let { return AdvanceDecision.Waiting(it.key) }
        plan.autoplay.firstOrNull { status(it.key, QueueIntent.PLAY) == CandidateStatus.PENDING }
            ?.let { return AdvanceDecision.Waiting(it.key) }
        return AdvanceDecision.Stop
    }
}
