package com.barrandfarm.podwash.data.rss

/** One RSS document as parsed, before it is merged into the library. */
data class ParsedFeed(
    val title: String,
    val artworkUrl: String?,
    val description: String?,
    val author: String?,
    val link: String?,
    /** In document order (usually newest first). */
    val episodes: List<ParsedEpisode>,
)

data class ParsedEpisode(
    /**
     * Stable identity, the same rule as iOS (ADR-004): the trimmed `guid`, else
     * `link`, else `"<title>|<pubDate epoch seconds>"`.
     */
    val id: String,
    val guid: String?,
    val title: String,
    val pubDateEpochMs: Long?,
    val artworkUrl: String?,
    /** `content:encoded` when present, else `description`. May contain HTML. */
    val showNotes: String?,
    val audioUrl: String?,
    val enclosureLengthBytes: Long?,
    val enclosureType: String?,
    val durationSeconds: Long?,
    val link: String?,
)

/** XML could not be read, or the channel has no title (ADR-004 `malformedFeed`). */
class FeedParseException(message: String, cause: Throwable? = null) : Exception(message, cause)
