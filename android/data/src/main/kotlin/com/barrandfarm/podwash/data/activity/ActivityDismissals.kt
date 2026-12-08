package com.barrandfarm.podwash.data.activity

import com.barrandfarm.podwash.data.Clock
import com.barrandfarm.podwash.data.db.ActivityDismissalEntity
import com.barrandfarm.podwash.data.db.PodWashDatabase
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

/**
 * Preparation failures the listener dismissed from Activity, kept across process death.
 * A dismissal hides one failure, identified by its diagnostic code; when the episode
 * fails differently, or recovers and fails again, the failure shows again.
 */
interface ActivityDismissals {
    /** Failure id to the diagnostic code that was dismissed. */
    val dismissed: Flow<Map<String, String>>

    suspend fun dismiss(failureId: String, diagnosticCode: String)

    /** Forgets [failureIds] (retried, recovered, or no longer failing). */
    suspend fun clear(failureIds: Collection<String>)
}

class RoomActivityDismissals(private val db: PodWashDatabase, private val clock: Clock = Clock.System) :
    ActivityDismissals {
    private val dao = db.activityDismissals()

    override val dismissed: Flow<Map<String, String>> =
        dao.observeAll().map { rows -> rows.associate { it.failureId to it.diagnosticCode } }.distinctUntilChanged()

    override suspend fun dismiss(failureId: String, diagnosticCode: String) =
        dao.upsert(ActivityDismissalEntity(failureId, diagnosticCode, clock.now()))

    override suspend fun clear(failureIds: Collection<String>) {
        if (failureIds.isEmpty()) return
        // SQLite caps bound parameters; dismissals are few, but chunk anyway.
        failureIds.distinct().chunked(MAX_BOUND).forEach { dao.deleteAll(it) }
    }

    private companion object {
        const val MAX_BOUND = 500
    }
}

/** For previews and tests: lost with the process. */
class InMemoryActivityDismissals : ActivityDismissals {
    private val state = MutableStateFlow<Map<String, String>>(emptyMap())
    override val dismissed: Flow<Map<String, String>> = state

    override suspend fun dismiss(failureId: String, diagnosticCode: String) =
        state.update { it + (failureId to diagnosticCode) }

    override suspend fun clear(failureIds: Collection<String>) = state.update { it - failureIds.toSet() }
}
