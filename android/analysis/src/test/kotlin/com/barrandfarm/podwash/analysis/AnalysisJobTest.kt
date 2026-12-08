package com.barrandfarm.podwash.analysis

import com.barrandfarm.podwash.core.cleaning.IntervalBuilder
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class AnalysisJobTest {
    private lateinit var root: File
    private val episode = "episode-42"
    private val pattern = List(20) { "a a _ b _ c c c _ _" }.joinToString(" ") // 200 chunks, 50 s
    private val config = AnalysisConfig(
        chunkBytes = TestChunkBytes,
        checkpointEveryBytes = 10L * TestChunkBytes,
        minFreeBytesToStart = 1_000_000,
        commitHeadroomBytes = 100_000,
    )
    private val targets = setOf("wb")

    @Before fun setUp() { root = Files.createTempDirectory("analysis-job").toFile() }
    @After fun tearDown() { root.deleteRecursively() }

    private fun store() = AnalysisArtifactStore(root)
    private fun job(engine: SpeechRecognizerEngine, storage: StorageProbe = PlentyOfSpace) =
        AnalysisJob(store(), engine, storage, config)
    private fun request(source: PcmSource = FakePcmSource(pattern), words: Set<String> = targets) =
        AnalysisRequest(episode, source, words)

    /** The result of decoding the whole fixture in one uninterrupted run, in a separate store. */
    private val baseline by lazy {
        val dir = Files.createTempDirectory("analysis-baseline").toFile()
        try {
            val outcome = runBlocking {
                AnalysisJob(AnalysisArtifactStore(dir), FakeRecognizerEngine(), PlentyOfSpace, config).run(request())
            }
            (outcome as AnalysisOutcome.Completed).artifacts
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun completesAndCommitsTranscriptAndIntervals() = runBlocking {
        val outcome = job(FakeRecognizerEngine()).run(request())

        val artifacts = (outcome as AnalysisOutcome.Completed).artifacts
        assertEquals(60, artifacts.words.size)
        assertEquals(listOf("wa", "wb", "wc", "wa"), artifacts.words.take(4).map { it.word })
        assertEquals(IntervalBuilder.buildIntervals(artifacts.words, targets), artifacts.intervals)
        assertEquals(20, artifacts.intervals.size)
        assertEquals(artifacts, store().readCommitted(episode))
        assertNull("checkpoint is removed once committed", store().readCheckpoint(episode))
    }

    @Test fun recreatedProcessResumesFromCheckpointInsteadOfRestarting() = runBlocking {
        val dying = FakeRecognizerEngine(dieOnChunk = 125)
        try {
            job(dying).run(request())
            fail("the simulated process death must escape the job")
        } catch (_: SimulatedProcessDeath) {
        }

        assertNull(store().readCommitted(episode))
        val checkpoint = checkNotNull(store().readCheckpoint(episode))
        assertTrue(checkpoint.resumeByteOffset in 100L * TestChunkBytes..124L * TestChunkBytes)
        assertEquals(checkpoint.resumeByteOffset % TestChunkBytes, 0L)

        // A new process: fresh store, job, and recognizer over the same directory.
        val revived = FakeRecognizerEngine()
        val outcome = job(revived).run(request())

        val artifacts = (outcome as AnalysisOutcome.Completed).artifacts
        assertEquals(listOf(checkpoint.resumeByteOffset / 32_000.0), revived.openedAtSeconds)
        assertEquals(200 - (checkpoint.resumeByteOffset / TestChunkBytes).toInt(), revived.chunksFed)
        assertEquals(baseline, artifacts)
        assertEquals(baseline, store().readCommitted(episode))
    }

    @Test fun recreatedProcessIgnoresStrayTempFiles() = runBlocking {
        try {
            job(FakeRecognizerEngine(dieOnChunk = 60)).run(request())
        } catch (_: SimulatedProcessDeath) {
        }
        // As if the process died halfway through an atomic write.
        File(store().jobDirectory(episode), "partial/checkpoint.json.tmp").writeText("{\"trunc")
        File(store().jobDirectory(episode), "commit.json.tmp").writeText("garbage")

        val outcome = job(FakeRecognizerEngine()).run(request())

        assertEquals(baseline, (outcome as AnalysisOutcome.Completed).artifacts)
        assertTrue(store().jobDirectory(episode).walk().none { it.name.endsWith(".tmp") })
    }

    @Test fun userCancellationLeavesNoCommittedOrPartialArtifacts() = runBlocking {
        lateinit var running: Job
        val engine = FakeRecognizerEngine(onChunk = { if (it == 90) running.cancel() })
        running = launch { job(engine).run(request()) }
        running.join()

        assertTrue(running.isCancelled)
        assertEquals("decoding stops at the next chunk", 90, engine.chunksFed)
        assertNull(store().readCommitted(episode))
        assertNull(store().readCheckpoint(episode))
        assertTrue(store().jobDirectory(episode).walk().none { it.isFile })
    }

    @Test fun cancellingReanalysisKeepsPreviouslyCommittedArtifacts() = runBlocking {
        val previous = (job(FakeRecognizerEngine()).run(request()) as AnalysisOutcome.Completed).artifacts

        lateinit var running: Job
        val engine = FakeRecognizerEngine(onChunk = { if (it == 50) running.cancel() })
        running = launch { job(engine).run(request(FakePcmSource(pattern, fingerprint = "fake-v2"))) }
        running.join()

        assertEquals(previous, store().readCommitted(episode))
        assertNull(store().readCheckpoint(episode))
    }

    @Test fun systemStopKeepsCheckpointForResume() = runBlocking {
        lateinit var running: Job
        val engine = FakeRecognizerEngine(onChunk = { if (it == 90) running.cancel() })
        running = launch { job(engine).run(request(), discardPartialsOnCancel = { false }) }
        running.join()

        assertNull(store().readCommitted(episode))
        val checkpoint = checkNotNull(store().readCheckpoint(episode))
        assertTrue(checkpoint.resumeByteOffset >= 80L * TestChunkBytes)
    }

    @Test fun lowStorageBeforeStartFailsWithoutTouchingPreviousArtifacts() = runBlocking {
        val previous = (job(FakeRecognizerEngine()).run(request()) as AnalysisOutcome.Completed).artifacts
        val engine = FakeRecognizerEngine()

        val outcome = job(engine, ScriptedStorage(999_999)).run(request(FakePcmSource(pattern, "fake-v2")))

        assertEquals(
            AnalysisOutcome.InsufficientStorage(StorageStage.Start, required = 1_000_000, available = 999_999),
            outcome,
        )
        assertTrue("the recognizer is never opened", engine.openedAtSeconds.isEmpty())
        assertEquals(previous, store().readCommitted(episode))
    }

    @Test fun lowStorageBeforeCommitKeepsPreviousArtifactsAndTheDecodedWork() = runBlocking {
        val previous = (job(FakeRecognizerEngine()).run(request(words = setOf("wa"))) as AnalysisOutcome.Completed)
            .artifacts
        val newer = FakePcmSource(pattern, "fake-v2")

        val outcome = job(FakeRecognizerEngine(), ScriptedStorage(10_000_000, 50_000)).run(request(newer))

        val failure = outcome as AnalysisOutcome.InsufficientStorage
        assertEquals(StorageStage.Commit, failure.stage)
        assertEquals(50_000, failure.available)
        assertTrue(failure.required > 100_000)
        assertEquals(previous, store().readCommitted(episode))
        assertEquals(newer.totalBytes, store().readCheckpoint(episode)?.resumeByteOffset)

        // Once space is freed, the retry commits without decoding the episode again.
        val retry = FakeRecognizerEngine()
        val completed = job(retry).run(request(newer)) as AnalysisOutcome.Completed
        assertEquals(0, retry.chunksFed)
        assertEquals(baseline.words, completed.artifacts.words)
        assertEquals("fake-v2", store().readCommitted(episode)?.sourceFingerprint)
    }

    @Test fun recognizerExceptionIsRetryableAndTheRetryResumes() = runBlocking {
        val outcome = job(FakeRecognizerEngine(failOnChunk = 140)).run(request())

        val failure = outcome as AnalysisOutcome.RetryableFailure
        assertEquals("recognizer crashed", failure.cause.message)
        assertNull(store().readCommitted(episode))
        val checkpoint = checkNotNull(store().readCheckpoint(episode))

        val retry = FakeRecognizerEngine()
        val completed = job(retry).run(request()) as AnalysisOutcome.Completed
        assertEquals(listOf(checkpoint.resumeByteOffset / 32_000.0), retry.openedAtSeconds)
        assertEquals(baseline, completed.artifacts)
    }

    @Test fun missingModelIsAPermanentFailure() = runBlocking {
        val outcome = job(FakeRecognizerEngine(modelMissing = true)).run(request())

        assertTrue(outcome is AnalysisOutcome.PermanentFailure)
        assertNull(store().readCommitted(episode))
    }

    @Test fun checkpointFromADifferentSourceIsDiscarded() = runBlocking {
        try {
            job(FakeRecognizerEngine(dieOnChunk = 125)).run(request())
        } catch (_: SimulatedProcessDeath) {
        }

        val engine = FakeRecognizerEngine()
        val outcome = job(engine).run(request(FakePcmSource(pattern, "re-downloaded")))

        assertTrue(outcome is AnalysisOutcome.Completed)
        assertEquals(listOf(0.0), engine.openedAtSeconds)
        assertEquals(200, engine.chunksFed)
    }

    @Test fun changedWordListReusesCommittedTranscript() = runBlocking {
        job(FakeRecognizerEngine()).run(request())
        val engine = FakeRecognizerEngine()

        val outcome = job(engine).run(request(words = setOf("wc"))) as AnalysisOutcome.Completed

        assertTrue("no decode for the same audio", engine.openedAtSeconds.isEmpty())
        assertEquals(IntervalBuilder.buildIntervals(baseline.words, setOf("wc")), outcome.artifacts.intervals)
        assertEquals(outcome.artifacts, store().readCommitted(episode))
    }

    @Test fun sameAudioModelAndWordsReturnsCommittedResultWithoutWriting() = runBlocking {
        val first = job(FakeRecognizerEngine()).run(request()) as AnalysisOutcome.Completed
        val marker = File(store().jobDirectory(episode), "commit.json")
        val before = marker.lastModified() to marker.readText()
        val engine = FakeRecognizerEngine()

        val again = job(engine).run(request()) as AnalysisOutcome.Completed

        assertTrue(engine.openedAtSeconds.isEmpty())
        assertEquals(first.artifacts, again.artifacts)
        assertEquals(before, marker.lastModified() to marker.readText())
    }

    @Test fun differentModelRecognizesAgain() = runBlocking {
        job(FakeRecognizerEngine()).run(request())
        val engine = FakeRecognizerEngine(modelId = "fake-model-2")

        val outcome = job(engine).run(request()) as AnalysisOutcome.Completed

        assertEquals(listOf(0.0), engine.openedAtSeconds)
        assertEquals("fake-model-2", outcome.artifacts.asrModelId)
    }

    @Test fun checkpointFromADifferentModelIsDiscarded() = runBlocking {
        try {
            job(FakeRecognizerEngine(dieOnChunk = 125)).run(request())
        } catch (_: SimulatedProcessDeath) {
        }

        val engine = FakeRecognizerEngine(modelId = "fake-model-2")
        job(engine).run(request())

        assertEquals(listOf(0.0), engine.openedAtSeconds)
        assertEquals(200, engine.chunksFed)
    }
}
