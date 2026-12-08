package com.barrandfarm.podwash.core.session

import com.barrandfarm.podwash.core.model.DownloadState
import com.barrandfarm.podwash.core.model.Episode
import com.barrandfarm.podwash.core.model.EpisodeKey
import com.barrandfarm.podwash.core.model.EpisodeState
import com.barrandfarm.podwash.core.model.HistoryEntry
import com.barrandfarm.podwash.core.model.NowPlayingSession
import com.barrandfarm.podwash.core.model.Podcast
import com.barrandfarm.podwash.core.model.QueueEntry
import com.barrandfarm.podwash.core.repository.ListeningStores

/** Where restored audio comes from. */
sealed interface RestoreSource {
    /** The verified local download. Works offline. */
    data object LocalFile : RestoreSource

    /** No local file: stream the enclosure (needs network once the listener presses Play). */
    data class Stream(val audioUrl: String) : RestoreSource
}

/** Everything the app needs to rebuild the player after a relaunch. */
sealed interface RestoreOutcome {
    data object NoSession : RestoreOutcome

    /** The session cannot be restored and has been cleared. */
    data class Cleared(val reason: ClearReason) : RestoreOutcome

    /**
     * Rebuild the mini player **paused** at [positionSeconds] (ADR-027: never autoplay).
     *
     * @param endedAwaitingAdvance the episode had finished while Up Next was waiting for
     *   preparation. Keep [playbackRunId] so its completion is not dated again, and resume
     *   the pending handoff (`QueueAdvancer.onPlaybackEnded` with the same run is idempotent)
     *   instead of replaying it.
     */
    data class Restore(
        val episode: Episode,
        val podcastTitle: String,
        val positionSeconds: Double,
        val source: RestoreSource,
        val playWhenReady: Boolean,
        val playbackRunId: String?,
        val isReplay: Boolean,
        val endedAwaitingAdvance: Boolean,
        val upNext: List<QueueEntry>
    ) : RestoreOutcome
}

enum class ClearReason {
    /** The episode left the catalog and History cannot supply a subscribed source. */
    EPISODE_MISSING,

    /** No local file and no enclosure URL. */
    NO_PLAYABLE_SOURCE
}

/**
 * Now-playing restore model (ADR-027 §5, iOS `restoreNowPlayingSessionIfNeeded`).
 * Pure decision in [decide]; [restore] reads the repositories and clears an unrestorable
 * session.
 */
object SessionRestore {
    fun decide(
        session: NowPlayingSession?,
        podcast: Podcast?,
        catalogEpisode: Episode?,
        history: HistoryEntry?,
        state: EpisodeState?,
        upNext: List<QueueEntry>
    ): RestoreOutcome {
        session ?: return RestoreOutcome.NoSession
        // A History session may resolve through its stored source while the show is subscribed.
        val episode = catalogEpisode
            ?: history?.takeIf {
                podcast != null
            }?.let { Episode(it.key, it.episodeTitle, it.publishedAt, it.audioUrl) }
        if (podcast == null || episode == null) return RestoreOutcome.Cleared(ClearReason.EPISODE_MISSING)
        val s = state ?: EpisodeState.initial(session.key)
        val source = when {
            s.download == DownloadState.Downloaded -> RestoreSource.LocalFile
            episode.audioUrl != null -> RestoreSource.Stream(episode.audioUrl)
            else -> return RestoreOutcome.Cleared(ClearReason.NO_PLAYABLE_SOURCE)
        }
        val duration = s.durationSeconds ?: episode.durationSeconds
        val position = s.positionSeconds.coerceAtLeast(0.0).let { p ->
            duration?.takeIf { it > 0 }?.let { p.coerceAtMost(it) }
                ?: p
        }
        return RestoreOutcome.Restore(
            episode = episode,
            podcastTitle = podcast.title,
            positionSeconds = position,
            source = source,
            playWhenReady = false,
            playbackRunId = session.playbackRunId,
            isReplay = session.isReplay,
            endedAwaitingAdvance =
            s.isPlayed &&
                (duration == null || duration <= 0 || position / duration >= EpisodeState.PLAYED_THRESHOLD),
            upNext = upNext.filter { it.key != session.key }
        )
    }

    /** Reads the durable stores; clears the session when it cannot be restored. Idempotent. */
    suspend fun restore(stores: ListeningStores): RestoreOutcome {
        val session = stores.session.session() ?: return RestoreOutcome.NoSession
        val key: EpisodeKey = session.key
        val outcome = decide(
            session,
            stores.podcasts.podcast(key.feedUrl),
            stores.podcasts.episode(key),
            stores.history.entry(key),
            stores.states.state(key),
            stores.queue.entries()
        )
        if (outcome is RestoreOutcome.Cleared) stores.session.set(null)
        return outcome
    }
}
