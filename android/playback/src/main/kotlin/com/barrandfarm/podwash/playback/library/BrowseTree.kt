package com.barrandfarm.podwash.playback.library

/**
 * A node of the media browse tree, free of Media3 types so it can be unit-tested; the
 * service converts it to a `MediaItem`.
 */
data class BrowseNode(
    val id: String,
    val title: String,
    val subtitle: String? = null,
    val artworkUri: String? = null,
    val browsable: Boolean,
    val playable: Boolean,
    /** Set on episode nodes. */
    val episode: PlaybackEpisode? = null,
    /** How a browser should lay out this node's children (Auto's content style). */
    val childStyle: ChildStyle? = null,
    /** Listening progress, on episode nodes (Auto's progress bar / played badge). */
    val completion: Completion? = null
)

/** Layout hint for a node's children. */
enum class ChildStyle { LIST, GRID }

/** Listening progress of an episode as browsers show it. */
sealed interface Completion {
    data object NotPlayed : Completion

    /** Started; [fraction] in 0..1, 0 when the duration is unknown. */
    data class Partial(val fraction: Double) : Completion

    data object Played : Completion

    companion object {
        fun of(episode: PlaybackEpisode): Completion {
            val duration = episode.durationMs ?: 0
            return when {
                episode.isPlayed -> Played
                episode.positionMs > 0 -> Partial(
                    if (duration > 0) (episode.positionMs.toDouble() / duration).coerceIn(0.0, 1.0) else 0.0
                )
                else -> NotPlayed
            }
        }
    }
}

/**
 * The tree Android Auto (and any MediaBrowser) sees:
 *
 * ```
 * root
 * ├── Library      → podcasts (grid) → episodes (list, newest first)
 * ├── Up Next      → queue episodes (list, play order)
 * └── Recent       → resumable episodes (list, most recent first)
 * ```
 *
 * Episode nodes carry title, show, artwork, duration and listening progress. The tree
 * only describes; the service turns nodes into `MediaItem`s (with Auto's content-style
 * and completion extras) and plays what is tapped.
 *
 * Ids are prefixed strings, so an episode id from any branch resolves the same way
 * ([episodeIdOf]) and the session can turn a browsed item into a playable one.
 */
class BrowseTree(private val library: PlaybackLibrary, private val labels: Labels = Labels()) {
    data class Labels(
        val root: String = "PodWash",
        val library: String = "Library",
        val queue: String = "Up Next",
        val recent: String = "Recent"
    )

    val root: BrowseNode get() = BrowseNode(ROOT, labels.root, browsable = true, playable = false)

    /**
     * The root a system "recent media" request gets (`LibraryParams.isRecent`, used for
     * resumption cards): its only child is the last played episode.
     */
    val recentRoot: BrowseNode get() = BrowseNode(RECENT_ROOT, labels.recent, browsable = true, playable = false)

    /** The root's tabs; Auto shows up to four root children as tabs. */
    fun tabs(): List<BrowseNode> = listOf(
        BrowseNode(LIBRARY, labels.library, browsable = true, playable = false, childStyle = ChildStyle.GRID),
        BrowseNode(QUEUE, labels.queue, browsable = true, playable = false, childStyle = ChildStyle.LIST),
        BrowseNode(RECENT, labels.recent, browsable = true, playable = false, childStyle = ChildStyle.LIST)
    )

    /** Children of [parentId], or `null` if the id is unknown. */
    suspend fun children(parentId: String): List<BrowseNode>? = when {
        parentId == ROOT -> tabs()
        parentId == RECENT_ROOT -> listOfNotNull(library.lastPlayed()?.let { resumable(it) })
        parentId == LIBRARY -> library.podcasts().map(::podcastNode)
        parentId == QUEUE -> library.queue().map(::episodeNode)
        parentId == RECENT -> library.recent(RECENT_LIMIT).map(::episodeNode)
        parentId.startsWith(PODCAST_PREFIX) ->
            library.episodes(parentId.removePrefix(PODCAST_PREFIX)).map(::episodeNode)
        else -> null
    }

    /** A single node by id (Auto asks for items it has seen), or `null`. */
    suspend fun item(id: String): BrowseNode? {
        if (id == ROOT) return root
        if (id == RECENT_ROOT) return recentRoot
        tabs().firstOrNull { it.id == id }?.let { return it }
        episodeIdOf(id)?.let { episodeId -> return library.episode(episodeId)?.let(::episodeNode) }
        if (id.startsWith(PODCAST_PREFIX)) {
            val podcastId = id.removePrefix(PODCAST_PREFIX)
            return library.podcasts().firstOrNull { it.id == podcastId }?.let(::podcastNode)
        }
        return null
    }

    fun episodeNode(episode: PlaybackEpisode): BrowseNode = BrowseNode(
        id = mediaIdFor(episode.id),
        title = episode.title,
        subtitle = episode.podcastTitle,
        artworkUri = episode.artworkUri,
        browsable = false,
        playable = true,
        episode = episode,
        completion = Completion.of(episode)
    )

    private fun resumable(last: ResumableEpisode): BrowseNode = episodeNode(
        last.episode.copy(positionMs = maxOf(last.episode.positionMs, last.positionMs))
    )

    private fun podcastNode(podcast: PlaybackPodcast) = BrowseNode(
        id = PODCAST_PREFIX + podcast.id,
        title = podcast.title,
        artworkUri = podcast.artworkUri,
        browsable = true,
        playable = false,
        childStyle = ChildStyle.LIST
    )

    companion object {
        const val ROOT = "podwash:root"
        const val LIBRARY = "podwash:library"
        const val QUEUE = "podwash:queue"
        const val RECENT = "podwash:recent"
        const val RECENT_ROOT = "podwash:recent-root"
        const val PODCAST_PREFIX = "podwash:podcast:"
        const val EPISODE_PREFIX = "podwash:episode:"
        const val RECENT_LIMIT = 50

        /** The media id the session uses for an episode. */
        fun mediaIdFor(episodeId: String): String = EPISODE_PREFIX + episodeId

        /** The episode id inside a media id, or `null` if it is not an episode. */
        fun episodeIdOf(mediaId: String): String? =
            if (mediaId.startsWith(EPISODE_PREFIX)) mediaId.removePrefix(EPISODE_PREFIX).ifEmpty { null } else null
    }
}
