package com.barrandfarm.podwash.testing

import java.io.File
import java.util.UUID

/**
 * A deterministic fixture launch, the Android counterpart of iOS `FixtureRuntime`.
 *
 * A test launcher (instrumentation arguments or launch-intent extras) names a
 * [scenario] and a [runId]. Everything the app persists during that launch goes
 * under [persistenceNamespace], so a fixture run never reads or overwrites the
 * listener's real data, and two runs never see each other's state.
 *
 * This module is only on debug and test classpaths. Release and internal builds
 * cannot reference it (see `verifyNoTestFixturesInRelease` in :app).
 */
data class FixtureLaunch(
    val scenario: String,
    val runId: String,
) {
    init {
        require(SAFE_ID.matches(scenario)) { "Invalid fixture scenario: '$scenario'" }
        require(SAFE_ID.matches(runId)) { "Invalid fixture run id: '$runId'" }
    }

    /** Prefix for every database, DataStore, and file the app creates in this launch. */
    val persistenceNamespace: String get() = "fixture-$runId"

    fun databaseName(name: String): String = "$persistenceNamespace-$name"

    /** Root for this run's files, under the app's files directory. */
    fun dataDirectory(filesDir: File): File = File(File(filesDir, "fixtures"), persistenceNamespace)

    /** Key/value arguments that reproduce this launch (instrumentation args or intent extras). */
    fun toArguments(): Map<String, String> = mapOf(SCENARIO_KEY to scenario, RUN_ID_KEY to runId)

    companion object {
        const val SCENARIO_KEY = "podwash.fixture.scenario"
        const val RUN_ID_KEY = "podwash.fixture.runId"

        private val SAFE_ID = Regex("[A-Za-z0-9._-]{1,64}")

        /**
         * Reads a fixture launch from launcher arguments. Returns null for a
         * normal launch (no scenario). A missing run id falls back to a fresh
         * identifier so an unconfigured fixture launch still cannot touch
         * listener data or a previous run's state.
         */
        fun from(
            argument: (String) -> String?,
            newRunId: () -> String = { UUID.randomUUID().toString() },
        ): FixtureLaunch? {
            val scenario = argument(SCENARIO_KEY)?.takeIf { it.isNotEmpty() } ?: return null
            val runId = argument(RUN_ID_KEY)?.takeIf { it.isNotEmpty() } ?: newRunId()
            return FixtureLaunch(scenario = scenario, runId = runId)
        }
    }
}

/** A manually advanced clock so fixture timestamps never depend on the wall clock. */
class FixtureClock(
    startEpochMillis: Long = DEFAULT_START_EPOCH_MILLIS,
) {
    @Volatile private var now = startEpochMillis

    fun nowEpochMillis(): Long = now

    fun advanceBy(millis: Long) {
        require(millis >= 0) { "A fixture clock only moves forward" }
        now += millis
    }

    companion object {
        /** 2026-01-01T00:00:00Z. */
        const val DEFAULT_START_EPOCH_MILLIS = 1_767_225_600_000L
    }
}
