package com.barrandfarm.podwash.core.model

import java.time.Instant

/**
 * Stable identity of one episode: the subscription's feed URL plus the episode ID that
 * [EpisodeIdentity.episodeId] derives from the RSS item.
 *
 * iOS keyed most stores by the bare episode ID and only History used the compound key,
 * because a raw GUID or a title-and-date fallback can repeat across shows
 * (docs/plans/listening-history.md). Android uses the compound key everywhere so a
 * same-ID episode from another feed can never share progress, queue intent or history.
 */
data class EpisodeKey(val feedUrl: String, val episodeId: String) {
    init {
        require(feedUrl.isNotEmpty()) { "feedUrl must not be empty" }
        require(episodeId.isNotEmpty()) { "episodeId must not be empty" }
    }

    override fun toString(): String = "$feedUrl|$episodeId"
}

/** Episode-ID derivation shared with the iOS RSS parser (`RSSParser.episodeID`). */
object EpisodeIdentity {
    /**
     * Returns the item's `<guid>` when present, else its `<link>`, else
     * `"<title>|<pubDate epoch seconds>"`. Surrounding whitespace is ignored so a
     * whitespace-only GUID falls through like an absent one.
     */
    fun episodeId(guid: String?, link: String?, title: String, publishedAt: Instant): String {
        guid?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        link?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        return "$title|${publishedAt.epochSecond}"
    }

    fun key(feedUrl: String, guid: String?, link: String?, title: String, publishedAt: Instant): EpisodeKey =
        EpisodeKey(feedUrl, episodeId(guid, link, title, publishedAt))
}

/** One subscribed show. */
data class Podcast(
    val feedUrl: String,
    val title: String,
    val artworkUrl: String? = null,
    val description: String? = null,
    /** Binge shows play oldest-first and Smart Autoplay stays in them until exhausted (ADR-029). */
    val isBinge: Boolean = false,
    /** Last time an episode of this show started playing; drives least-recently-heard rotation. */
    val lastHeardAt: Instant? = null,
    /** Channel cleaning switch. When off, an episode is playable without preparation. */
    val cleaningEnabled: Boolean = true,
)

/** Feed metadata for one episode. Listener state lives in [EpisodeState]. */
data class Episode(
    val key: EpisodeKey,
    val title: String,
    val publishedAt: Instant,
    val audioUrl: String? = null,
    val artworkUrl: String? = null,
    val showNotes: String? = null,
    /** Enclosure length from the feed when known. The player's measured duration wins. */
    val durationSeconds: Double? = null,
) {
    companion object {
        /** Newest first; equal dates keep their source order (iOS `Episode.newestFirst`). */
        fun newestFirst(episodes: List<Episode>): List<Episode> =
            episodes.withIndex()
                .sortedWith(compareByDescending<IndexedValue<Episode>> { it.value.publishedAt }.thenBy { it.index })
                .map { it.value }
    }
}
