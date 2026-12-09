package com.barrandfarm.podwash.data.transfer

import com.barrandfarm.podwash.core.model.QueueIntent
import com.barrandfarm.podwash.data.Clock
import com.barrandfarm.podwash.data.db.EpisodeStateEntity
import com.barrandfarm.podwash.data.db.PodWashDatabase
import com.barrandfarm.podwash.data.settings.AppSettings
import com.barrandfarm.podwash.data.settings.SettingsRepository
import kotlinx.coroutines.flow.first

/** Counts for the send screen. */
data class TransferSummary(val shows: Int, val historyEntries: Int, val queued: Int)

fun TransferFile.summary() = TransferSummary(shows = podcasts.size, historyEntries = history.size, queued = queue.size)

/**
 * Builds the transfer document from this phone's library (docs/specs/device-transfer.md
 * §4). Reads only; changes nothing. The receiving phone may be an iPhone, so every value
 * uses the shared encoding: epoch ms, seconds, lowercase camelCase enums.
 */
class TransferExporter(
    private val db: PodWashDatabase,
    private val settings: SettingsRepository,
    private val appVersion: String,
    private val clock: Clock = Clock.System
) {
    suspend fun export(): TransferFile {
        val podcasts = db.podcasts().getAll().filter { it.feedUrl.isNotBlank() }
        val feeds = podcasts.map { it.feedUrl }.toSet()
        val episodes = feeds.associateWith { db.episodes().getForPodcast(it).associateBy { e -> e.episodeId } }
        val states = db.episodeState().observeAll().first()
            .filter { it.feedUrl in feeds && it.differsFromDefaults() }
            .sortedWith(compareBy({ it.feedUrl }, { it.episodeId }))

        return TransferFile(
            format = TransferFile.FORMAT,
            version = TransferFile.MAX_VERSION,
            exportedAt = clock.now(),
            source = TransferSource(platform = "android", appVersion = appVersion),
            settings = settings.current().toTransfer(),
            podcasts = podcasts.map {
                TransferPodcast(
                    feedUrl = it.feedUrl,
                    title = it.title,
                    collectionId = it.collectionId,
                    subscribedAt = it.subscribedAt,
                    isBinge = it.isBinge,
                    lastHeardAt = it.lastHeardAt,
                    cleaningEnabled = it.cleaningEnabled
                    // No per-show ad toggle on Android: unrelatedContentEnabled is left out.
                )
            },
            episodes = states.map { state ->
                val episode = episodes[state.feedUrl]?.get(state.episodeId)
                TransferEpisode(
                    feedUrl = state.feedUrl,
                    episodeId = state.episodeId,
                    positionSeconds = state.positionSeconds,
                    isPlayed = state.isPlayed,
                    dismissedFromAutoplay = state.dismissedFromAutoplay,
                    wasDownloaded = state.downloadKind == DOWNLOADED,
                    preparation = when {
                        state.explicitPreparationRequested -> "explicit"
                        state.automaticPreparationSuppressed -> "suppressed"
                        else -> null
                    },
                    match = episode?.let { TransferMatchHints(it.audioUrl, it.title, it.pubDate) }
                )
            },
            queue = db.queue().entries().sortedBy { it.sortOrder }.map {
                TransferQueueEntry(
                    feedUrl = it.feedUrl,
                    episodeId = it.episodeId,
                    intent = if (it.intent == QueueIntent.REPLAY.name) "replay" else "play"
                )
            },
            history = db.history().observeAll().first()
                .sortedWith(compareBy({ it.feedUrl }, { it.episodeId }))
                .map {
                    TransferHistoryEntry(
                        feedUrl = it.feedUrl,
                        episodeId = it.episodeId,
                        episodeTitle = it.episodeTitle,
                        showTitle = it.showTitle,
                        publishedAt = it.publishedAt,
                        audioUrl = it.audioUrl,
                        completedAt = it.completedAt,
                        completedRunId = it.completedRunId
                    )
                },
            nowPlaying = db.session().get()?.let { TransferEpisodeRef(it.feedUrl, it.episodeId) }
        )
    }

    private fun EpisodeStateEntity.differsFromDefaults() = positionSeconds > 0.0 || isPlayed ||
        dismissedFromAutoplay || downloadKind == DOWNLOADED || explicitPreparationRequested ||
        automaticPreparationSuppressed

    private fun AppSettings.toTransfer() = TransferSettings(
        enabledWordCategories = enabledWordCategories.sorted(),
        customWords = customWords,
        cleaningAction = cleaningAction.wire(),
        unrelatedContentEnabled = unrelatedContentEnabled,
        unrelatedContentAction = unrelatedContentAction.wire(),
        skipPreset = skipPreset.wire(),
        muteOverlay = muteOverlay.wire(),
        defaultPlaybackSpeed = defaultPlaybackSpeed,
        smartAutoplayEnabled = smartAutoplayEnabled,
        autoDownloadEnabled = autoDownloadEnabled,
        cloudProcessingWanted = canUseCloudProcessing
    )

    /** `Mute` → `mute`: the shared lowercase camelCase form. */
    private fun Enum<*>.wire() = name.replaceFirstChar { it.lowercase() }

    private companion object {
        const val DOWNLOADED = "Downloaded"
    }
}
