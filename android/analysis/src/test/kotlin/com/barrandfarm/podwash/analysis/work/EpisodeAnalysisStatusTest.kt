package com.barrandfarm.podwash.analysis.work

import androidx.work.Data
import androidx.work.WorkInfo
import androidx.work.workDataOf
import com.barrandfarm.podwash.core.model.EpisodeKey
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class EpisodeAnalysisStatusTest {
    private fun info(state: WorkInfo.State, attempt: Int = 0, output: Data = Data.EMPTY, progress: Data = Data.EMPTY) =
        WorkInfo(UUID.randomUUID(), state, emptySet(), output, progress, attempt)

    @Test fun mapsEachWorkState() {
        assertEquals(AnalysisStatus.None, EpisodeAnalysis.statusOf(null))
        assertEquals(AnalysisStatus.Queued, EpisodeAnalysis.statusOf(info(WorkInfo.State.ENQUEUED)))
        assertEquals(
            AnalysisStatus.Running(null, 2),
            EpisodeAnalysis.statusOf(info(WorkInfo.State.ENQUEUED, attempt = 2))
        )
        assertEquals(
            AnalysisStatus.Running(42, 0),
            EpisodeAnalysis.statusOf(
                info(WorkInfo.State.RUNNING, progress = workDataOf(EpisodeAnalysisWorker.KEY_PROGRESS_PERCENT to 42))
            )
        )
        assertEquals(AnalysisStatus.Running(null, 0), EpisodeAnalysis.statusOf(info(WorkInfo.State.RUNNING)))
        assertEquals(
            AnalysisStatus.Completed(7599, 3),
            EpisodeAnalysis.statusOf(
                info(
                    WorkInfo.State.SUCCEEDED,
                    output = workDataOf(
                        EpisodeAnalysisWorker.KEY_WORD_COUNT to 7599,
                        EpisodeAnalysisWorker.KEY_INTERVAL_COUNT to 3
                    )
                )
            )
        )
        assertEquals(
            AnalysisStatus.Failed("low_storage", 1234L),
            EpisodeAnalysis.statusOf(
                info(
                    WorkInfo.State.FAILED,
                    output = workDataOf(
                        EpisodeAnalysisWorker.KEY_FAILURE to "low_storage",
                        EpisodeAnalysisWorker.KEY_REQUIRED_BYTES to 1234L
                    )
                )
            )
        )
        assertEquals(AnalysisStatus.Failed("unknown"), EpisodeAnalysis.statusOf(info(WorkInfo.State.FAILED)))
        assertEquals(AnalysisStatus.Cancelled, EpisodeAnalysis.statusOf(info(WorkInfo.State.CANCELLED)))
    }

    @Test fun analysisIdSeparatesFeeds() {
        val a = EpisodeAnalysis.analysisId(EpisodeKey("https://a.example/feed", "1"))
        val b = EpisodeAnalysis.analysisId(EpisodeKey("https://b.example/feed", "1"))
        assertNotEquals(a, b)
    }
}
