package com.barrandfarm.podwash.core.queue

import com.barrandfarm.podwash.core.model.Episode
import com.barrandfarm.podwash.core.model.EpisodeKey
import com.barrandfarm.podwash.core.model.EpisodeState
import com.barrandfarm.podwash.core.model.Podcast
import java.time.Instant

/** One episode as Smart Autoplay sees it. */
data class SmartOrderEpisode(
    val key: EpisodeKey,
    val title: String,
    val publishedAt: Instant,
    val isPlayed: Boolean = false,
    val positionSeconds: Double = 0.0,
    val dismissedFromAutoplay: Boolean = false
) {
    companion object {
        fun of(episode: Episode, state: EpisodeState?) = SmartOrderEpisode(
            key = episode.key,
            title = episode.title,
            publishedAt = episode.publishedAt,
            isPlayed = state?.isPlayed ?: false,
            positionSeconds = state?.positionSeconds ?: 0.0,
            dismissedFromAutoplay = state?.dismissedFromAutoplay ?: false
        )
    }
}

/** One subscribed show as Smart Autoplay sees it. */
data class SmartOrderShow(
    val feedUrl: String,
    val title: String,
    val isBinge: Boolean,
    val lastHeardAt: Instant?,
    val episodes: List<SmartOrderEpisode>
) {
    companion object {
        /** Builds shows from the catalog; episodes of other feeds are ignored. */
        fun build(
            podcasts: List<Podcast>,
            episodes: List<Episode>,
            states: Map<EpisodeKey, EpisodeState>
        ): List<SmartOrderShow> {
            val byFeed = episodes.groupBy { it.key.feedUrl }
            return podcasts.map { p ->
                SmartOrderShow(
                    feedUrl = p.feedUrl,
                    title = p.title,
                    isBinge = p.isBinge,
                    lastHeardAt = p.lastHeardAt,
                    episodes = byFeed[p.feedUrl].orEmpty().map { SmartOrderEpisode.of(it, states[it.key]) }
                )
            }
        }
    }
}

/** A predicted autoplay row ("Coming up"). */
data class ComingUpItem(val key: EpisodeKey, val episodeTitle: String, val podcastTitle: String, val isBinge: Boolean) {
    val feedUrl: String get() = key.feedUrl
}

/**
 * Smart Autoplay ordering (ADR-029, iOS `SmartOrderEngine`). Pure; callers pass state in.
 *
 * - Eligible: not played and not dismissed. Unfinished episodes (position > 0) stay
 *   eligible, so an episode left with **Next** remains resumable through autoplay.
 * - Binge show: oldest eligible first; stay in the show until it is exhausted.
 * - Other shows: least-recently-heard rotation (never-heard first, then title), taking
 *   that show's newest eligible episode.
 *
 * @param activeBingeFeedUrl the binge show the listener is currently in, if any.
 */
class SmartOrderEngine(val activeBingeFeedUrl: String? = null) {

    /**
     * Predicts up to [count] upcoming episodes after [currentKey]. Does not mutate state.
     * The current episode and [excluding] (normally the manual queue) are never returned.
     */
    fun peek(
        count: Int,
        shows: List<SmartOrderShow>,
        currentKey: EpisodeKey?,
        excluding: Set<EpisodeKey> = emptySet()
    ): List<ComingUpItem> {
        if (count <= 0) return emptyList()
        var working = shows
        var bingeUrl = activeBingeFeedUrl
        val results = mutableListOf<ComingUpItem>()
        val excluded = excluding.toMutableSet()
        currentKey?.let { excluded += it }

        // Continue in a binge show when the just-finished episode belongs to it.
        currentKey?.feedUrl?.let { feed -> if (working.any { it.feedUrl == feed && it.isBinge }) bingeUrl = feed }

        var rounds = 0
        while (results.size < count && rounds < 64) {
            rounds++
            val binge = bingeUrl?.let { url -> working.firstOrNull { it.feedUrl == url && it.isBinge } }
            if (binge != null) {
                val next = bingeQueue(binge).firstOrNull { it.key !in excluded }
                if (next != null) {
                    results += item(next, binge)
                    excluded += next.key
                    continue
                }
            }
            bingeUrl = null // binge exhausted (or none): global rotation

            var picked: ComingUpItem? = null
            for (show in showsByLeastRecentlyHeard(working)) {
                if (show.isBinge) {
                    val next = bingeQueue(show).firstOrNull { it.key !in excluded } ?: continue
                    picked = item(next, show)
                    bingeUrl = show.feedUrl
                    break
                } else {
                    val latest = latestEligible(show) ?: continue
                    if (latest.key in excluded) continue
                    picked = item(latest, show)
                    break
                }
            }
            if (picked == null) break
            results += picked
            excluded += picked.key
            // The picked show counts as just heard for the following forecast slots.
            working = touchLastHeard(picked.feedUrl, working)
            if (!picked.isBinge) bingeUrl = null
        }
        return results
    }

    fun next(
        shows: List<SmartOrderShow>,
        currentKey: EpisodeKey?,
        excluding: Set<EpisodeKey> = emptySet()
    ): ComingUpItem? = peek(1, shows, currentKey, excluding).firstOrNull()

    companion object {
        /** Size of the visible autoplay forecast and of the preparation target. */
        const val FORECAST_COUNT = 2

        fun isEligible(episode: SmartOrderEpisode): Boolean = !episode.isPlayed && !episode.dismissedFromAutoplay

        private val oldestFirst = compareBy<SmartOrderEpisode>({ it.publishedAt }, { it.key.episodeId })

        fun bingeQueue(show: SmartOrderShow): List<SmartOrderEpisode> =
            show.episodes.filter(::isEligible).sortedWith(oldestFirst)

        fun latestEligible(show: SmartOrderShow): SmartOrderEpisode? =
            show.episodes.filter(::isEligible).maxWithOrNull(oldestFirst)

        private val byTitle = compareBy<SmartOrderShow, String>(String.CASE_INSENSITIVE_ORDER) { it.title }

        /** Never-heard shows first, then oldest `lastHeardAt`; ties by title (case-insensitive). */
        fun showsByLeastRecentlyHeard(shows: List<SmartOrderShow>): List<SmartOrderShow> =
            shows.sortedWith(compareBy<SmartOrderShow, Instant?>(nullsFirst()) { it.lastHeardAt }.then(byTitle))

        /** Binge feed to keep after playing [item] (null for a non-binge pick). */
        fun activeBingeFeedAfterPlaying(item: ComingUpItem): String? = if (item.isBinge) item.feedUrl else null

        private fun item(episode: SmartOrderEpisode, show: SmartOrderShow) =
            ComingUpItem(episode.key, episode.title, show.title, show.isBinge)

        /** Moves [feedUrl] after every other show in the rotation. */
        private fun touchLastHeard(feedUrl: String, shows: List<SmartOrderShow>): List<SmartOrderShow> {
            val latest = shows.mapNotNull { it.lastHeardAt }.maxOrNull() ?: Instant.EPOCH
            val stamp = latest.plusNanos(1)
            return shows.map { if (it.feedUrl == feedUrl) it.copy(lastHeardAt = stamp) else it }
        }
    }
}

/** Where an upcoming choice came from. */
enum class UpcomingOrigin { MANUAL, AUTOMATIC }

data class UpcomingSelection(val key: EpisodeKey, val origin: UpcomingOrigin)

/**
 * The single listener-visible projection of what plays after the current episode
 * (iOS `UpcomingSelectionPolicy.PlaybackPlan`): manual entries are durable, autoplay
 * entries a two-item forecast that is empty while Smart Autoplay is off.
 */
data class PlaybackPlan(val manual: List<EpisodeKey>, val autoplay: List<ComingUpItem>) {
    companion object {
        fun build(
            manualQueue: List<EpisodeKey>,
            forecast: List<ComingUpItem>,
            smartAutoplayEnabled: Boolean
        ): PlaybackPlan {
            val seen = HashSet<EpisodeKey>()
            val manual = manualQueue.filter { seen.add(it) }
            val auto = if (smartAutoplayEnabled) {
                forecast.filter { seen.add(it.key) }.take(SmartOrderEngine.FORECAST_COUNT)
            } else {
                emptyList()
            }
            return PlaybackPlan(manual, auto)
        }
    }
}

/** Shared "what is next" choices (iOS `UpcomingSelectionPolicy.select`). */
object UpcomingSelectionPolicy {
    const val READY_TARGET = 2

    /**
     * Manual entries in saved order; predictions only fill the first [READY_TARGET]
     * choices and never repeat the current item, a manual entry or a suppressed episode.
     */
    fun select(
        currentKey: EpisodeKey?,
        manualQueue: List<EpisodeKey>,
        predictions: List<ComingUpItem>,
        automaticPreparationEnabled: Boolean,
        suppressedAutomatic: Set<EpisodeKey> = emptySet()
    ): List<UpcomingSelection> {
        val seen = HashSet<EpisodeKey>()
        currentKey?.let { seen += it }
        val manual = manualQueue.filter { seen.add(it) }.map { UpcomingSelection(it, UpcomingOrigin.MANUAL) }
        if (!automaticPreparationEnabled) return manual
        val remaining = (READY_TARGET - manual.size).coerceAtLeast(0)
        if (remaining == 0) return manual
        val automatic = predictions.asSequence()
            .filter { it.key !in suppressedAutomatic && seen.add(it.key) }
            .take(remaining)
            .map { UpcomingSelection(it.key, UpcomingOrigin.AUTOMATIC) }
            .toList()
        return manual + automatic
    }
}
