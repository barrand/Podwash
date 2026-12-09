package com.barrandfarm.podwash.app

import com.barrandfarm.podwash.data.download.DownloadRepository
import com.barrandfarm.podwash.data.transfer.TransferFile
import com.barrandfarm.podwash.data.transfer.TransferFormatException
import com.barrandfarm.podwash.data.transfer.TransferImporter
import com.barrandfarm.podwash.data.transfer.TransferParser
import com.barrandfarm.podwash.data.transfer.TransferReport
import com.barrandfarm.podwash.data.transfer.preview
import com.barrandfarm.podwash.ui.data.ImportPhase
import com.barrandfarm.podwash.ui.data.TransferImportSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * Drives the one-time iPhone import for Settings: read → preview → import → result,
 * with Retry for feeds that failed. [readUri] reads a content URI; [hasSubscriptions]
 * tells the preview whether imported values will meet existing ones.
 */
class TransferImportController(
    private val importer: TransferImporter,
    private val downloads: DownloadRepository,
    private val scope: CoroutineScope,
    private val readUri: suspend (String) -> ByteArray,
    private val hasSubscriptions: suspend () -> Boolean
) : TransferImportSource {
    private val state = MutableStateFlow<ImportPhase>(ImportPhase.Idle)
    override val phase: StateFlow<ImportPhase> = state

    private var file: TransferFile? = null
    private var lastReport: TransferReport? = null
    private var job: Job? = null

    override fun open(uri: String) = run(ImportPhase.Reading) {
        val parsed = try {
            TransferParser.parse(readUri(uri))
        } catch (e: TransferFormatException) {
            state.value = ImportPhase.Failed(e.message ?: "This file can't be imported.")
            return@run
        }
        file = parsed
        lastReport = null
        val p = parsed.preview()
        state.value =
            ImportPhase.Preview(p.shows, p.episodesWithProgress, p.queued, p.historyEntries, hasSubscriptions())
    }

    override fun confirm() {
        val f = file ?: return
        run(ImportPhase.Importing(0, 0)) { finish(f, importer.import(f, onProgress = ::progress)) }
    }

    override fun retryFailed() {
        val f = file ?: return
        val failed = lastReport?.failedFeeds?.keys?.takeIf { it.isNotEmpty() } ?: return
        run(ImportPhase.Importing(0, failed.size)) {
            val retry = importer.import(f, onlyFeeds = failed, onProgress = ::progress)
            val first = lastReport!!
            finish(
                f,
                first.copy(
                    subscribed = first.subscribed + retry.subscribed,
                    failedFeeds = retry.failedFeeds,
                    matchedEpisodes = first.matchedEpisodes + retry.matchedEpisodes,
                    unmatchedEpisodes = first.unmatchedEpisodes + retry.unmatchedEpisodes,
                    queued = first.queued + retry.queued,
                    downloadRequests = retry.downloadRequests
                )
            )
        }
    }

    override fun dismiss() {
        job?.cancel()
        file = null
        lastReport = null
        state.value = ImportPhase.Idle
    }

    private fun progress(done: Int, total: Int) {
        state.value = ImportPhase.Importing(done, total)
    }

    private suspend fun finish(f: TransferFile, report: TransferReport) {
        lastReport = report
        // Downloaded on the iPhone, so the listener's own downloads here too.
        for (key in report.downloadRequests) {
            try {
                downloads.enqueue(key, automatic = false)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // A download that cannot start shows in Library like any other.
            }
        }
        val titles = f.podcasts.associate { it.feedUrl to (it.title ?: it.feedUrl) }
        state.value = ImportPhase.Done(
            shows = report.subscribed.size,
            episodes = report.matchedEpisodes,
            queued = report.queued,
            history = report.historyImported,
            downloads = report.downloadRequests.size,
            failedShows = report.failedFeeds.keys.map { titles[it] ?: it },
            unmatched = report.unmatchedEpisodes.map { e ->
                "${titles[e.feedUrl] ?: e.feedUrl} — ${e.match?.title ?: e.episodeId}"
            },
            offerCloudAds = f.settings?.cloudProcessingWanted == true
        )
    }

    private fun run(start: ImportPhase, block: suspend () -> Unit) {
        job?.cancel()
        state.value = start
        job = scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                state.value = ImportPhase.Failed("The import stopped: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }
}
