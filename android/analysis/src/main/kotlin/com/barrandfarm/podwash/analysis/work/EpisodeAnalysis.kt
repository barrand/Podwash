package com.barrandfarm.podwash.analysis.work

import android.content.Context
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.barrandfarm.podwash.analysis.AnalysisArtifactStore
import com.barrandfarm.podwash.analysis.CommittedArtifacts
import com.barrandfarm.podwash.core.cleaning.CensorAction
import com.barrandfarm.podwash.core.cleaning.CensorInterval
import com.barrandfarm.podwash.core.cleaning.IntervalBuilder
import com.barrandfarm.podwash.core.model.EpisodeKey
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/** Where one episode's analysis stands, as the UI and playback see it. */
sealed interface AnalysisStatus {
    /** Never enqueued, or its work record was pruned. Check [EpisodeAnalysis.readResult] for a committed result. */
    data object None : AnalysisStatus
    data object Queued : AnalysisStatus

    /** [percent] is null until the first progress report. */
    data class Running(val percent: Int?, val attempt: Int) : AnalysisStatus
    data class Completed(val wordCount: Int, val intervalCount: Int) : AnalysisStatus

    /** [reason] is the worker's `failure` value, for example `low_storage` or `source_unavailable`. */
    data class Failed(val reason: String, val requiredBytes: Long? = null) : AnalysisStatus
    data object Cancelled : AnalysisStatus
}

/**
 * The app's entry point to on-device analysis: enqueue, cancel, observe, and read results, keyed by
 * [EpisodeKey]. The worker itself keys work and files by a single string, [analysisId].
 */
object EpisodeAnalysis {
    /**
     * Feed URL and episode ID joined by a newline, which neither contains. Episode IDs alone are
     * only unique within a feed (see the backlog's "behavior choices").
     */
    fun analysisId(key: EpisodeKey): String = key.feedUrl + "\n" + key.episodeId

    /** Writes a small file; call it off the main thread. */
    fun enqueue(context: Context, key: EpisodeKey, audio: File, words: Set<String>, title: String? = null) {
        EpisodeAnalysisWorker.enqueue(context, analysisId(key), audio, words, title)
    }

    suspend fun cancel(context: Context, key: EpisodeKey) = EpisodeAnalysisWorker.cancel(context, analysisId(key))

    fun observe(context: Context, key: EpisodeKey): Flow<AnalysisStatus> = WorkManager.getInstance(context)
        .getWorkInfosForUniqueWorkFlow(EpisodeAnalysisWorker.uniqueWorkName(analysisId(key)))
        .map { infos -> statusOf(infos.lastOrNull()) }
        .distinctUntilChanged()

    /** The committed transcript and intervals, or null if none is committed or it fails verification. */
    suspend fun readResult(context: Context, key: EpisodeKey): CommittedArtifacts? = withContext(Dispatchers.IO) {
        store(context).readCommitted(analysisId(key))
    }

    /**
     * Committed intervals with the user's current actions applied (`IntervalBuilder.applyActions`),
     * ready for playback. Empty when nothing is committed.
     */
    suspend fun playbackIntervals(
        context: Context,
        key: EpisodeKey,
        profanityAction: CensorAction,
        unrelatedEnabled: Boolean,
        unrelatedAction: CensorAction
    ): List<CensorInterval> {
        val committed = readResult(context, key) ?: return emptyList()
        return IntervalBuilder.applyActions(committed.intervals, profanityAction, unrelatedEnabled, unrelatedAction)
    }

    /** Deletes every analysis file for the episode, for example when its download is removed. */
    suspend fun delete(context: Context, key: EpisodeKey) {
        cancel(context, key)
        withContext(Dispatchers.IO) { store(context).jobDirectory(analysisId(key)).deleteRecursively() }
    }

    internal fun statusOf(info: WorkInfo?): AnalysisStatus = when (info?.state) {
        null -> AnalysisStatus.None
        WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED ->
            if (info.runAttemptCount == 0) AnalysisStatus.Queued else AnalysisStatus.Running(null, info.runAttemptCount)
        WorkInfo.State.RUNNING -> AnalysisStatus.Running(
            info.progress.getInt(EpisodeAnalysisWorker.KEY_PROGRESS_PERCENT, -1).takeIf { it >= 0 },
            info.runAttemptCount
        )
        WorkInfo.State.SUCCEEDED -> AnalysisStatus.Completed(
            info.outputData.getInt(EpisodeAnalysisWorker.KEY_WORD_COUNT, 0),
            info.outputData.getInt(EpisodeAnalysisWorker.KEY_INTERVAL_COUNT, 0)
        )
        WorkInfo.State.FAILED -> AnalysisStatus.Failed(
            info.outputData.getString(EpisodeAnalysisWorker.KEY_FAILURE) ?: "unknown",
            info.outputData.getLong(EpisodeAnalysisWorker.KEY_REQUIRED_BYTES, -1).takeIf { it >= 0 }
        )
        WorkInfo.State.CANCELLED -> AnalysisStatus.Cancelled
    }

    private fun store(context: Context) =
        AnalysisArtifactStore(File(context.filesDir, EpisodeAnalysisWorker.STORE_DIRECTORY))
}
