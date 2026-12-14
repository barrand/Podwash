package com.barrandfarm.podwash.analysis

import com.barrandfarm.podwash.analysis.vosk.RecognizerProcessException
import com.barrandfarm.podwash.core.TimedWord
import com.barrandfarm.podwash.core.cleaning.CleaningCacheKeys
import com.barrandfarm.podwash.core.cleaning.IntervalBuilder
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

data class AnalysisRequest(val episodeId: String, val source: PcmSource, val configuredWords: Set<String>)

data class AnalysisConfig(
    /** Bytes fed to the recognizer per call: 0.25 s, as in Phase 0 and the long benchmark. */
    val chunkBytes: Int = 8_000,
    /** Checkpoint at the first utterance boundary after this much new audio (30 s). */
    val checkpointEveryBytes: Long = 30L * 32_000,
    /** Free space required before decoding starts. */
    val minFreeBytesToStart: Long = 64L shl 20,
    /** Free space to leave beyond the serialized artifacts when committing. */
    val commitHeadroomBytes: Long = 8L shl 20
)

enum class StorageStage { Start, Checkpoint, Commit }

sealed interface AnalysisOutcome {
    data class Completed(val artifacts: CommittedArtifacts) : AnalysisOutcome

    /** Transient: decoding progress is kept and the next attempt resumes from it. */
    data class RetryableFailure(val cause: Throwable) : AnalysisOutcome

    /** Retrying the same request cannot succeed (no model, unreadable audio). */
    data class PermanentFailure(val reason: String, val cause: Throwable? = null) : AnalysisOutcome

    /** Not enough space. Previously committed artifacts are untouched; decoding progress is kept. */
    data class InsufficientStorage(val stage: StorageStage, val required: Long, val available: Long) : AnalysisOutcome
}

fun interface AnalysisProgress {
    fun onProgress(decodedBytes: Long, totalBytes: Long)
}

/**
 * Transcribes one episode and commits its transcript and censor intervals.
 *
 * A committed transcript is reused when the audio fingerprint and the engine's model both match;
 * if the word list matches too, the committed result is returned without writing anything. A new
 * word list rebuilds only the intervals.
 *
 * Decoding resumes from the last checkpoint, so a recreated process or a retry repeats at most
 * [AnalysisConfig.checkpointEveryBytes] of audio plus one utterance. Words are only checkpointed at
 * utterance boundaries, where a fresh recognizer session can take over without splitting a word.
 *
 * Cancellation is the coroutine's: it is checked before every chunk and rethrown. On the way out
 * the job asks [run]'s `discardPartialsOnCancel` whether this was the user cancelling (delete the
 * checkpoint) or the system stopping the work (keep it, so the next run resumes). Committed
 * artifacts are never touched by cancellation. An [Error] (including out-of-memory) propagates
 * without cleanup, as process death would.
 */
class AnalysisJob(
    private val store: AnalysisArtifactStore,
    private val engine: SpeechRecognizerEngine,
    private val storage: StorageProbe,
    private val config: AnalysisConfig = AnalysisConfig(),
    private val progress: AnalysisProgress = AnalysisProgress { _, _ -> }
) {
    suspend fun run(request: AnalysisRequest, discardPartialsOnCancel: () -> Boolean = { true }): AnalysisOutcome {
        val episode = request.episodeId
        val directory = store.jobDirectory(episode)
        var committing = false
        return try {
            store.recover(episode)
            val available = storage.availableBytes(directory)
            if (available < config.minFreeBytesToStart) {
                return AnalysisOutcome.InsufficientStorage(StorageStage.Start, config.minFreeBytesToStart, available)
            }

            val source = request.source
            val wordFingerprint = CleaningCacheKeys.wordFingerprint(request.configuredWords)
            val committed = store.readCommitted(episode)
                ?.takeIf { it.sourceFingerprint == source.fingerprint && it.asrModelId == engine.modelId }
            if (committed != null && committed.wordFingerprint == wordFingerprint) {
                store.discardPartials(episode)
                return AnalysisOutcome.Completed(committed)
            }
            // Same audio and model, different word list: reuse the transcript.
            val words = committed?.words ?: decode(request)

            val pending = store.prepare(
                source.fingerprint,
                words,
                IntervalBuilder.buildIntervals(words, request.configuredWords),
                engine.modelId,
                wordFingerprint
            )
            val required = pending.sizeBytes + config.commitHeadroomBytes
            val free = storage.availableBytes(directory)
            if (free < required) return AnalysisOutcome.InsufficientStorage(StorageStage.Commit, required, free)
            committing = true
            AnalysisOutcome.Completed(store.commit(episode, pending))
        } catch (cancel: CancellationException) {
            withContext(NonCancellable) {
                if (discardPartialsOnCancel()) store.discardPartials(episode)
            }
            throw cancel
        } catch (error: RecognizerUnavailableException) {
            AnalysisOutcome.PermanentFailure("Speech model unavailable: ${error.message}", error)
        } catch (error: SourceUnavailableException) {
            AnalysisOutcome.PermanentFailure("Audio unavailable: ${error.message}", error)
        } catch (error: RecognizerProcessException) {
            AnalysisOutcome.RetryableFailure(error)
        } catch (error: IOException) {
            // A failed write with the disk (nearly) full is a storage problem, not a flaky one.
            val free = storage.availableBytes(directory)
            if (free < config.commitHeadroomBytes) {
                val stage = if (committing) StorageStage.Commit else StorageStage.Checkpoint
                AnalysisOutcome.InsufficientStorage(stage, config.commitHeadroomBytes, free)
            } else {
                AnalysisOutcome.RetryableFailure(error)
            }
        } catch (error: Exception) {
            AnalysisOutcome.RetryableFailure(error)
        }
    }

    /** Decodes from the last valid checkpoint to the end, checkpointing along the way. */
    private suspend fun decode(request: AnalysisRequest): List<TimedWord> {
        val episode = request.episodeId
        val source = request.source
        val bytesPerSecond = source.sampleRate * 2.0
        // Words from another model must not be resumed, so the checkpoint is keyed by both.
        val resumeKey = "${source.fingerprint}|${engine.modelId}"
        val checkpoint = store.readCheckpoint(episode)?.takeIf {
            it.sourceFingerprint == resumeKey &&
                it.resumeByteOffset <= source.totalBytes &&
                it.resumeByteOffset % 2 == 0L
        }
        if (checkpoint == null) store.discardPartials(episode)

        val words = checkpoint?.words?.toMutableList() ?: mutableListOf()
        var position = checkpoint?.resumeByteOffset ?: 0L
        var lastCheckpoint = position
        val pending = mutableListOf<TimedWord>()

        engine.open(source.sampleRate, position / bytesPerSecond).use { session ->
            source.openAt(position).use { reader ->
                val buffer = ByteArray(config.chunkBytes)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = reader.read(buffer)
                    if (count < 0) break
                    if (count == 0) continue
                    val chunk = session.accept(buffer, count)
                    position += count
                    pending += chunk.words
                    if (chunk.utteranceEnded) {
                        words += pending
                        pending.clear()
                        if (position - lastCheckpoint >= config.checkpointEveryBytes) {
                            store.writeCheckpoint(episode, Checkpoint(resumeKey, position, words))
                            lastCheckpoint = position
                        }
                    }
                    progress.onProgress(position, source.totalBytes)
                }
                currentCoroutineContext().ensureActive()
                words += pending
                words += session.finish()
            }
        }
        // Keep the finished decode, so a commit that fails for space does not cost a re-decode.
        store.writeCheckpoint(episode, Checkpoint(resumeKey, source.totalBytes, words))
        return words
    }
}
