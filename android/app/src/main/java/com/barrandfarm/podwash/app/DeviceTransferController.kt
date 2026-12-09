package com.barrandfarm.podwash.app

import com.barrandfarm.podwash.core.adspans.CredentialFailure
import com.barrandfarm.podwash.data.download.DownloadRepository
import com.barrandfarm.podwash.data.transfer.CreatedTransfer
import com.barrandfarm.podwash.data.transfer.RelayResult
import com.barrandfarm.podwash.data.transfer.SendStatus
import com.barrandfarm.podwash.data.transfer.TransferCodec
import com.barrandfarm.podwash.data.transfer.TransferExporter
import com.barrandfarm.podwash.data.transfer.TransferFile
import com.barrandfarm.podwash.data.transfer.TransferFormatException
import com.barrandfarm.podwash.data.transfer.TransferImporter
import com.barrandfarm.podwash.data.transfer.TransferRelay
import com.barrandfarm.podwash.data.transfer.TransferReport
import com.barrandfarm.podwash.data.transfer.TransferWords
import com.barrandfarm.podwash.data.transfer.preview
import com.barrandfarm.podwash.data.transfer.summary
import com.barrandfarm.podwash.ui.data.DeviceTransferSource
import com.barrandfarm.podwash.ui.data.ImportPhase
import com.barrandfarm.podwash.ui.data.SendPhase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Settings → Switch devices (docs/specs/device-transfer.md §7–§8).
 *
 * Sending uploads this phone's library and shows its word, polling the server while the
 * screen is open. Getting takes a word, downloads the library, previews it, imports it,
 * then tells the server the import is done so it deletes its copy.
 */
class DeviceTransferController(
    private val exporter: TransferExporter,
    private val importer: TransferImporter,
    private val relay: TransferRelay,
    private val downloads: DownloadRepository,
    private val scope: CoroutineScope,
    private val hasSubscriptions: suspend () -> Boolean,
    private val words: TransferWords = TransferWords.bundled,
    private val now: () -> Long = System::currentTimeMillis,
    private val pollMillis: Long = 3_000
) : DeviceTransferSource {

    // Sending -----------------------------------------------------------------

    private val sendState = MutableStateFlow<SendPhase>(SendPhase.Idle)
    override val send: StateFlow<SendPhase> = sendState
    private var created: CreatedTransfer? = null
    private var sendJob: Job? = null

    override fun startSend() {
        sendJob?.cancel()
        created = null
        sendState.value = SendPhase.Preparing
        sendJob = scope.launch {
            try {
                val file = exporter.export()
                when (val result = relay.create(TransferCodec.encode(file))) {
                    is RelayResult.Success -> {
                        created = result.value
                        val counts = file.summary()
                        val showing = SendPhase.Showing(
                            result.value.word,
                            result.value.expiresAt,
                            counts.shows,
                            counts.historyEntries,
                            counts.queued,
                            importing = false
                        )
                        sendState.value = showing
                        poll(result.value, showing)
                    }
                    else -> sendState.value = SendPhase.Failed(sendMessage(result))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                sendState.value = SendPhase.Failed("Couldn't get a code: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    private suspend fun poll(transfer: CreatedTransfer, showing: SendPhase.Showing) {
        while (scope.isActive) {
            if (now() >= transfer.expiresAt) {
                sendState.value = SendPhase.Expired
                return
            }
            delay(pollMillis)
            val result = relay.status(transfer.word, transfer.ownerToken)
            if (result !is RelayResult.Success) continue
            when (result.value.status) {
                SendStatus.Waiting -> Unit
                SendStatus.Downloaded -> sendState.value = showing.copy(importing = true)
                SendStatus.Completed -> {
                    sendState.value = SendPhase.Moved
                    return
                }
                SendStatus.Expired, SendStatus.Cancelled -> {
                    sendState.value = SendPhase.Expired
                    return
                }
            }
        }
    }

    override fun cancelSend() {
        val transfer = created
        closeSend()
        if (transfer != null) scope.launch { relay.cancel(transfer.word, transfer.ownerToken) }
    }

    override fun closeSend() {
        sendJob?.cancel()
        sendJob = null
        created = null
        sendState.value = SendPhase.Idle
    }

    private fun sendMessage(result: RelayResult<*>): String = when (result) {
        is RelayResult.TooManyTransfers -> "You've made several codes in a row. Try again in a few minutes."
        RelayResult.NoWordFree -> "No codes are free right now. Try again in a few minutes."
        RelayResult.TooLarge -> "Your library is too large to send."
        else -> common(result)
    }

    // Getting -----------------------------------------------------------------

    private val receiveState = MutableStateFlow<ImportPhase>(ImportPhase.Idle)
    override val receive: StateFlow<ImportPhase> = receiveState
    private var file: TransferFile? = null
    private var word: String? = null
    private var lastReport: TransferReport? = null
    private var triesLeft = MAX_TRIES
    private var receiveJob: Job? = null

    override fun startReceive() {
        reset()
        receiveState.value = ImportPhase.EnterWord()
    }

    override fun suggestions(input: String): List<String> = words.suggestions(input)

    override fun isWord(input: String): Boolean = words.isWord(input)

    override fun fetch(word: String) {
        val normalized = words.normalize(word)
        if (!words.isWord(normalized)) {
            receiveState.value = ImportPhase.EnterWord("That isn't one of PodWash's words. Check the spelling.")
            return
        }
        run(ImportPhase.Fetching) {
            when (val result = relay.fetch(normalized)) {
                is RelayResult.Success -> {
                    val parsed = try {
                        TransferCodec.decode(result.value)
                    } catch (e: TransferFormatException) {
                        receiveState.value = ImportPhase.Failed(e.message ?: "This transfer can't be imported.")
                        return@run
                    }
                    triesLeft = MAX_TRIES
                    this.word = normalized
                    file = parsed
                    lastReport = null
                    val p = parsed.preview()
                    receiveState.value =
                        ImportPhase.Preview(
                            p.shows,
                            p.episodesWithProgress,
                            p.queued,
                            p.historyEntries,
                            hasSubscriptions()
                        )
                }
                RelayResult.NotFound -> {
                    triesLeft = (triesLeft - 1).coerceAtLeast(0)
                    receiveState.value = ImportPhase.EnterWord(
                        "No transfer with that word. Check the word on your other phone. " +
                            if (triesLeft == 1) "1 try left." else "$triesLeft tries left."
                    )
                }
                is RelayResult.TooManyTries ->
                    receiveState.value = ImportPhase.EnterWord("Too many tries. Wait 15 minutes, then try again.")
                else -> receiveState.value = ImportPhase.EnterWord(common(result))
            }
        }
    }

    override fun confirm() {
        val f = file ?: return
        run(ImportPhase.Importing(0, 0)) {
            val report = importer.import(f, onProgress = ::progress)
            finish(f, report)
            // The server deletes its copy now; if this fails the word simply expires.
            word?.let { relay.complete(it) }
        }
    }

    override fun retryFailed() {
        val f = file ?: return
        val first = lastReport ?: return
        val failed = first.failedFeeds.keys.takeIf { it.isNotEmpty() } ?: return
        run(ImportPhase.Importing(0, failed.size)) {
            val retry = importer.import(f, onlyFeeds = failed, onProgress = ::progress)
            finish(
                f,
                first.copy(
                    subscribed = first.subscribed + retry.subscribed,
                    failedFeeds = retry.failedFeeds,
                    matchedEpisodes = first.matchedEpisodes + retry.matchedEpisodes,
                    unmatchedEpisodes = first.unmatchedEpisodes + retry.unmatchedEpisodes,
                    queued = first.queued + retry.queued,
                    downloadRequests = retry.downloadRequests
                ),
                downloadCount = first.downloadRequests.size + retry.downloadRequests.size
            )
        }
    }

    override fun dismiss() {
        reset()
        receiveState.value = ImportPhase.Idle
    }

    private fun reset() {
        receiveJob?.cancel()
        file = null
        word = null
        lastReport = null
    }

    private fun progress(done: Int, total: Int) {
        receiveState.value = ImportPhase.Importing(done, total)
    }

    private suspend fun finish(
        f: TransferFile,
        report: TransferReport,
        downloadCount: Int = report.downloadRequests.size
    ) {
        lastReport = report
        // Downloaded on the other phone, so the listener's own downloads here too.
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
        receiveState.value = ImportPhase.Done(
            shows = report.subscribed.size,
            episodes = report.matchedEpisodes,
            queued = report.queued,
            history = report.historyImported,
            downloads = downloadCount,
            failedShows = report.failedFeeds.keys.map { titles[it] ?: it },
            unmatched = report.unmatchedEpisodes.map { e ->
                "${titles[e.feedUrl] ?: e.feedUrl} — ${e.match?.title ?: e.episodeId}"
            },
            offerCloudAds = f.settings?.cloudProcessingWanted == true
        )
    }

    private fun run(start: ImportPhase, block: suspend () -> Unit) {
        receiveJob?.cancel()
        receiveState.value = start
        receiveJob = scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                receiveState.value = ImportPhase.Failed("The import stopped: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    private fun common(result: RelayResult<*>): String = when (result) {
        is RelayResult.Unavailable -> if (result.failure == CredentialFailure.NOT_CONFIGURED) {
            "Switching devices isn't available in this build."
        } else {
            "Couldn't reach PodWash. Check your connection and try again."
        }
        else -> "Couldn't reach PodWash. Check your connection and try again."
    }

    private companion object {
        const val MAX_TRIES = 5
    }
}
