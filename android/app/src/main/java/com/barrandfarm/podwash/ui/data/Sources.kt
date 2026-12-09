package com.barrandfarm.podwash.ui.data

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/*
 * Thin UI-facing seams. Production adapters map `:core`/`:data`/`:playback`
 * repositories onto these; tests and previews use the fakes in `ui.data.fake`.
 */

interface LibrarySource {
    val subscriptions: Flow<List<Show>>
    fun episodes(feedUrl: String): Flow<List<Episode>>
    fun show(feedUrl: String): Flow<Show?>

    /** Refreshes one feed, or all feeds when [feedUrl] is null. Returns false on failure. */
    suspend fun refresh(feedUrl: String? = null): Boolean
    suspend fun unsubscribe(feedUrl: String)
}

/** Shared episode actions used identically by Library, Queue and History rows. */
interface EpisodeActions {
    fun download(key: EpisodeKey)
    fun prepare(key: EpisodeKey)
    fun retry(key: EpisodeKey)
    fun retryNow(key: EpisodeKey)
    fun cancel(key: EpisodeKey)
    fun play(key: EpisodeKey)
    fun playOriginal(key: EpisodeKey)
    fun playWithoutAdSkipping(key: EpisodeKey)
    fun setPlayed(key: EpisodeKey, played: Boolean)
    fun removeDownload(key: EpisodeKey)
    fun addToUpNext(key: EpisodeKey)
    fun removeFromUpNext(key: EpisodeKey)
}

interface DiscoverSource {
    val subscribedFeedUrls: Flow<Set<String>>
    suspend fun topShows(): LoadResult<List<CatalogShow>>
    suspend fun search(term: String): LoadResult<List<CatalogShow>>
    suspend fun subscribe(show: CatalogShow)
}

interface QueueSource {
    /** Manual Up Next in saved order. */
    val upNext: Flow<List<Episode>>

    /** Two-item Smart Autoplay forecast after Up Next; empty when Smart Autoplay is off. */
    val forecast: Flow<List<Episode>>

    fun move(from: Int, to: Int)
    fun moveToTop(key: EpisodeKey)
    fun remove(key: EpisodeKey)

    /** Re-inserts [keys] at [index] without duplicating entries already present. */
    fun restore(keys: List<EpisodeKey>, index: Int)
    fun clear()
}

interface PlayerSource {
    /** Null when nothing is loaded; the mini player is hidden. */
    val nowPlaying: StateFlow<NowPlaying?>

    fun togglePlayPause()
    fun seekTo(seconds: Double)
    fun skipBy(seconds: Double)
    fun setSpeed(speed: Float)
    fun setSleepTimer(timer: SleepTimer)
    fun next()

    /** Plays the ad that was just skipped; it is not skipped again this episode. */
    fun replaySkippedAd() {}
}

interface TranscriptSource {
    fun transcript(key: EpisodeKey): Flow<TranscriptContent>
}

interface SettingsSource {
    val settings: StateFlow<SettingsState>

    fun setCategoryEnabled(id: String, enabled: Boolean)
    fun addCustomWord(word: String)
    fun removeCustomWord(word: String)
    fun setCensorMode(mode: CensorMode)
    fun setOverlay(overlay: MuteOverlay)
    fun setDefaultSpeed(speed: Float)
    fun setSkipAds(enabled: Boolean)
    fun setAdsAction(mode: CensorMode)
    fun setAdPreset(preset: AdRemovalPreset)

    /** Only called after explicit consent (on) or to withdraw it (off). */
    fun setCloudAdDetection(enabled: Boolean)

    /** "Not now" on the cloud disclosure: nothing is sent and it is not offered again. */
    fun declineCloudAdDetection() {}

    /**
     * The first-use cloud disclosure is due (an explicit download waits on the answer). Answer
     * with [setCloudAdDetection] `true` or [declineCloudAdDetection].
     */
    val cloudConsentPrompt: StateFlow<Boolean> get() = NoConsentPrompt
    fun setSmartAutoplay(enabled: Boolean)
    fun setKeepEpisodesReady(enabled: Boolean)

    /** The one-time iPhone import (docs/specs/ios-to-android-transfer.md); null hides it. */
    val transferImport: TransferImportSource? get() = null
}

/** Where the iPhone import is. */
sealed interface ImportPhase {
    data object Idle : ImportPhase
    data object Reading : ImportPhase
    data class Preview(val shows: Int, val episodes: Int, val queued: Int, val history: Int, val hasExisting: Boolean) :
        ImportPhase
    data class Importing(val done: Int, val total: Int) : ImportPhase
    data class Done(
        val shows: Int,
        val episodes: Int,
        val queued: Int,
        val history: Int,
        val downloads: Int,
        /** Show titles whose feeds could not be fetched; Retry tries them again. */
        val failedShows: List<String>,
        /** "Show — Episode" for episodes the feed no longer lists. */
        val unmatched: List<String>,
        /** The iPhone used cloud ad detection; offer the consent dialog. */
        val offerCloudAds: Boolean
    ) : ImportPhase
    data class Failed(val message: String) : ImportPhase
}

interface TransferImportSource {
    val phase: StateFlow<ImportPhase>

    /** Reads the picked file (a content URI) and shows its preview. */
    fun open(uri: String)
    fun confirm()
    fun retryFailed()
    fun dismiss()
}

private val NoConsentPrompt: StateFlow<Boolean> = kotlinx.coroutines.flow.MutableStateFlow(false)

interface HistorySource {
    /** Newest completion first, one entry per episode per feed. */
    val entries: Flow<List<HistoryEntry>>
}

interface ActivitySource {
    /** Live work; empty when nothing is running. */
    val active: Flow<List<ActivityItem>>
    val failures: Flow<List<PreparationFailure>>

    fun retry(failureId: String)
    fun dismiss(failureId: String)
    fun playOriginal(failureId: String)
}

/** Everything the shell needs. One instance per process. */
class UiSources(
    val library: LibrarySource,
    val actions: EpisodeActions,
    val discover: DiscoverSource,
    val queue: QueueSource,
    val player: PlayerSource,
    val transcripts: TranscriptSource,
    val settings: SettingsSource,
    val history: HistorySource,
    val activity: ActivitySource
)
