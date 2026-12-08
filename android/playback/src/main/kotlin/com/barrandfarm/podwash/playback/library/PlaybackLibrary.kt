package com.barrandfarm.podwash.playback.library

import com.barrandfarm.podwash.playback.schedule.CensorSpan
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

/** An episode as playback needs it. [mediaUri] is a local file URI or a remote URL. */
data class PlaybackEpisode(
    val id: String,
    val title: String,
    val podcastId: String? = null,
    val podcastTitle: String? = null,
    val mediaUri: String,
    val artworkUri: String? = null,
    /** Known duration in ms, or `null` (the player reports the real one once prepared). */
    val durationMs: Long? = null,
    /** Saved listening position in ms (0 = not started), for browsers' progress bars. */
    val positionMs: Long = 0,
    val isPlayed: Boolean = false
)

data class PlaybackPodcast(val id: String, val title: String, val artworkUri: String? = null)

/**
 * The catalogue playback, the notification and Android Auto browse. Implemented by
 * `:data` later; [EmptyPlaybackLibrary] until then. All calls are suspend and may be
 * made from the main thread; implementations pick their own dispatcher.
 */
interface PlaybackLibrary {
    /** Subscribed podcasts, for Auto's "Library" tab. */
    suspend fun podcasts(): List<PlaybackPodcast>

    /** Episodes of one podcast, newest first. */
    suspend fun episodes(podcastId: String): List<PlaybackEpisode>

    /** Up Next, in play order. */
    suspend fun queue(): List<PlaybackEpisode>

    /** Recently played, unfinished episodes, most recent first. */
    suspend fun recent(limit: Int): List<PlaybackEpisode>

    suspend fun episode(id: String): PlaybackEpisode?

    /**
     * What to resume when the system asks (Bluetooth play button with no session,
     * Auto start): the last played episode and its position, or `null`.
     */
    suspend fun lastPlayed(): ResumableEpisode?
}

data class ResumableEpisode(val episode: PlaybackEpisode, val positionMs: Long)

/**
 * Censor spans for an episode. A flow, because progressive analysis (ADR-021) adds
 * spans while the episode plays; each emission is the complete current list.
 * The adapter from `:core` types is [com.barrandfarm.podwash.playback.schedule.CensorSpans].
 */
fun interface CensorSpanSource {
    fun spans(episodeId: String): Flow<List<CensorSpan>>
}

object EmptyPlaybackLibrary : PlaybackLibrary {
    override suspend fun podcasts(): List<PlaybackPodcast> = emptyList()
    override suspend fun episodes(podcastId: String): List<PlaybackEpisode> = emptyList()
    override suspend fun queue(): List<PlaybackEpisode> = emptyList()
    override suspend fun recent(limit: Int): List<PlaybackEpisode> = emptyList()
    override suspend fun episode(id: String): PlaybackEpisode? = null
    override suspend fun lastPlayed(): ResumableEpisode? = null
}

val NoCensorSpans = CensorSpanSource { flowOf(emptyList()) }
