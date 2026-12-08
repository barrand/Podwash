package com.barrandfarm.podwash.playback.service

import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import com.barrandfarm.podwash.playback.library.BrowseNode
import com.barrandfarm.podwash.playback.library.BrowseTree
import com.barrandfarm.podwash.playback.library.PlaybackEpisode

/** Conversions between PodWash's browse/episode types and Media3 `MediaItem`s. */
internal object MediaItems {
    fun episodeItem(episode: PlaybackEpisode): MediaItem = MediaItem.Builder()
        .setMediaId(BrowseTree.mediaIdFor(episode.id))
        .setUri(Uri.parse(episode.mediaUri))
        .setMediaMetadata(episodeMetadata(episode))
        .build()

    fun browseItem(node: BrowseNode): MediaItem {
        node.episode?.let { return episodeItem(it) }
        return MediaItem.Builder()
            .setMediaId(node.id)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(node.title)
                    .setSubtitle(node.subtitle)
                    .setArtworkUri(node.artworkUri?.let(Uri::parse))
                    .setIsBrowsable(node.browsable)
                    .setIsPlayable(node.playable)
                    .setMediaType(
                        if (node.id.startsWith(BrowseTree.PODCAST_PREFIX)) {
                            MediaMetadata.MEDIA_TYPE_PODCAST
                        } else {
                            MediaMetadata.MEDIA_TYPE_FOLDER_MIXED
                        },
                    )
                    .build(),
            )
            .build()
    }

    /**
     * A request item for an episode the library doesn't know (yet): the app put the
     * media URI in `RequestMetadata`, which survives the controller→session hop.
     */
    fun requestItem(episode: PlaybackEpisode): MediaItem = MediaItem.Builder()
        .setMediaId(BrowseTree.mediaIdFor(episode.id))
        .setMediaMetadata(episodeMetadata(episode))
        .setRequestMetadata(MediaItem.RequestMetadata.Builder().setMediaUri(Uri.parse(episode.mediaUri)).build())
        .build()

    fun episodeFromRequest(item: MediaItem): PlaybackEpisode? {
        val uri = item.requestMetadata.mediaUri ?: return null
        return episodeFrom(item)?.copy(mediaUri = uri.toString())
    }

    /** Best-effort episode from item metadata, for items the engine didn't resolve itself. */
    fun episodeFrom(item: MediaItem): PlaybackEpisode? {
        val id = BrowseTree.episodeIdOf(item.mediaId) ?: return null
        val metadata = item.mediaMetadata
        return PlaybackEpisode(
            id = id,
            title = metadata.title?.toString().orEmpty(),
            podcastTitle = metadata.artist?.toString(),
            mediaUri = item.localConfiguration?.uri?.toString().orEmpty(),
            artworkUri = metadata.artworkUri?.toString(),
            durationMs = metadata.durationMs,
        )
    }

    private fun episodeMetadata(episode: PlaybackEpisode): MediaMetadata = MediaMetadata.Builder()
        .setTitle(episode.title)
        .setArtist(episode.podcastTitle)
        .setAlbumTitle(episode.podcastTitle)
        .setSubtitle(episode.podcastTitle)
        .setArtworkUri(episode.artworkUri?.let(Uri::parse))
        .setDurationMs(episode.durationMs)
        .setIsBrowsable(false)
        .setIsPlayable(true)
        .setMediaType(MediaMetadata.MEDIA_TYPE_PODCAST_EPISODE)
        .build()
}
