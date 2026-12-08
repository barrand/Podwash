package com.barrandfarm.podwash.testing

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class FixtureLaunchTest {
    private fun args(vararg pairs: Pair<String, String>): (String) -> String? = mapOf(*pairs)::get

    @Test
    fun noScenarioMeansNormalLaunch() {
        assertNull(FixtureLaunch.from(args()))
        assertNull(FixtureLaunch.from(args(FixtureLaunch.RUN_ID_KEY to "run-1")))
        assertNull(FixtureLaunch.from(args(FixtureLaunch.SCENARIO_KEY to "")))
    }

    @Test
    fun scenarioAndRunIdAreRead() {
        val launch =
            FixtureLaunch.from(
                args(FixtureLaunch.SCENARIO_KEY to "library-seeded", FixtureLaunch.RUN_ID_KEY to "run-42"),
            )!!
        assertEquals("library-seeded", launch.scenario)
        assertEquals("run-42", launch.runId)
    }

    @Test
    fun missingRunIdFallsBackToAFreshIdentifier() {
        val generated = listOf("generated-a", "generated-b").iterator()
        val first =
            FixtureLaunch.from(args(FixtureLaunch.SCENARIO_KEY to "s"), newRunId = { generated.next() })!!
        val second =
            FixtureLaunch.from(args(FixtureLaunch.SCENARIO_KEY to "s"), newRunId = { generated.next() })!!
        assertEquals("generated-a", first.runId)
        assertNotEquals(first.persistenceNamespace, second.persistenceNamespace)
    }

    @Test
    fun defaultFallbackRunIdIsUniquePerLaunch() {
        val a = FixtureLaunch.from(args(FixtureLaunch.SCENARIO_KEY to "s"))!!
        val b = FixtureLaunch.from(args(FixtureLaunch.SCENARIO_KEY to "s"))!!
        assertNotEquals(a.runId, b.runId)
    }

    @Test
    fun persistenceIsNamespacedByRunAwayFromListenerData() {
        val launch = FixtureLaunch(scenario = "s", runId = "run-7")
        assertEquals("fixture-run-7", launch.persistenceNamespace)
        assertEquals("fixture-run-7-podwash.db", launch.databaseName("podwash.db"))

        val filesDir = File("app-files")
        val dir = launch.dataDirectory(filesDir)
        assertEquals(File(File(filesDir, "fixtures"), "fixture-run-7"), dir)
        assertFalse(dir.path == filesDir.path)
    }

    @Test
    fun unsafeIdentifiersAreRejected() {
        listOf("../escape", "a/b", "a\\b", "with space", "x".repeat(65)).forEach { bad ->
            try {
                FixtureLaunch.from(args(FixtureLaunch.SCENARIO_KEY to "s", FixtureLaunch.RUN_ID_KEY to bad))
                fail("accepted run id $bad")
            } catch (expected: IllegalArgumentException) {
                assertTrue(expected.message!!.contains("run id"))
            }
            try {
                FixtureLaunch.from(args(FixtureLaunch.SCENARIO_KEY to bad))
                fail("accepted scenario $bad")
            } catch (expected: IllegalArgumentException) {
                assertTrue(expected.message!!.contains("scenario"))
            }
        }
    }

    @Test
    fun argumentsRoundTripForLaunchers() {
        val launch = FixtureLaunch(scenario = "queue-three", runId = "r1")
        val parsed = FixtureLaunch.from(launch.toArguments()::get)
        assertEquals(launch, parsed)
    }

    @Test
    fun fixedClockIsDeterministic() {
        val clock = FixtureClock(startEpochMillis = 1_000L)
        assertEquals(1_000L, clock.nowEpochMillis())
        assertEquals(1_000L, clock.nowEpochMillis())
        clock.advanceBy(250L)
        assertEquals(1_250L, clock.nowEpochMillis())
        assertEquals(FixtureClock.DEFAULT_START_EPOCH_MILLIS, FixtureClock().nowEpochMillis())
    }
}
