package com.barrandfarm.podwash.app

import com.barrandfarm.podwash.analysis.CommittedArtifacts
import com.barrandfarm.podwash.analysis.work.AnalysisStatus
import com.barrandfarm.podwash.core.model.EpisodeKey
import com.barrandfarm.podwash.core.queue.NetworkConditions
import com.barrandfarm.podwash.playback.PlaybackState
import com.barrandfarm.podwash.playback.timer.SleepTimerRequest
import com.barrandfarm.podwash.ui.data.CatalogShow
import java.io.File
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/*
 * Seams between the app's wiring and the Android-bound modules. Production implementations
 * live in this package (`Production*.kt`); JVM tests substitute in-memory fakes, so every
 * adapter and coordinator runs without a device.
 */

/** On-device analysis (`:analysis`), keyed by episode. */
interface AnalysisGateway {
    /** Starts (or keeps) analysis of [audio] with the normalized [words]. Called off the main thread. */
    suspend fun enqueue(key: EpisodeKey, audio: File, words: Set<String>, title: String?)

    fun observe(key: EpisodeKey): Flow<AnalysisStatus>

    /** The committed transcript and intervals, or null. */
    suspend fun result(key: EpisodeKey): CommittedArtifacts?

    suspend fun cancel(key: EpisodeKey)

    /** Cancels work and removes every analysis file of the episode. */
    suspend fun delete(key: EpisodeKey)
}

/** The player (`:playback`'s `PlaybackController`), reduced to what the app drives. */
interface PlaybackPort {
    val state: StateFlow<PlaybackState>

    /** Loads and plays one episode; null [startPositionMs] resumes its saved position. */
    fun play(episodeId: String, startPositionMs: Long? = null)
    fun togglePlayPause()
    fun pause()
    fun seekTo(positionMs: Long)

    /** Moves onto the episode the service planned next (`PlaybackState.upNext`). */
    fun skipToNext()
    fun jumpBack()
    fun jumpForward()
    fun setSpeed(speed: Float)
    fun setSleepTimer(request: SleepTimerRequest)
    fun stop()

    /** Plays the last automatic skip and stops skipping it for this episode. */
    fun replayLastSkip() {}
}

/** Subscription changes and refresh (`:data`'s `FeedRepository`). Reads go through `:core` ports. */
interface FeedOps {
    /** Author per feed URL; the `:core` podcast model has no author field. */
    val authors: Flow<Map<String, String>>

    suspend fun subscribe(show: CatalogShow)
    suspend fun unsubscribe(feedUrl: String)

    /** Refreshes one feed; returns false when it failed. */
    suspend fun refresh(feedUrl: String): Boolean

    /** Refreshes every feed; returns the URLs of the feeds that failed. */
    suspend fun refreshAll(): Set<String>
}

/** Discover's directory (`:data`'s `ITunesClient`). Throws on network or parse failure. */
interface Catalog {
    suspend fun top(): List<CatalogShow>
    suspend fun search(term: String): List<CatalogShow>
}

/** Current connectivity, for the Wi-Fi rule of automatic downloads. */
fun interface NetworkMonitor {
    fun current(): NetworkConditions
}
