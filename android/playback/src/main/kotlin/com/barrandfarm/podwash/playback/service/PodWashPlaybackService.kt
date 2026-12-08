package com.barrandfarm.podwash.playback.service

import android.os.Bundle
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import com.barrandfarm.podwash.playback.PlaybackDependencies
import com.barrandfarm.podwash.playback.PositionPolicy
import com.barrandfarm.podwash.playback.R
import com.barrandfarm.podwash.playback.library.BrowseTree
import com.barrandfarm.podwash.playback.library.ChildStyle
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.guava.future
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * PodWash's background playback service: one ExoPlayer behind a
 * `MediaLibrarySession`, so the notification, lock screen, Bluetooth/headset buttons,
 * Wear, and Android Auto all drive the same player the app does.
 *
 * - Audio focus and becoming-noisy (headphones unplugged → pause) are handled by
 *   ExoPlayer ([PlaybackEngine.buildPlayer]); the media notification and foreground
 *   state by `MediaSessionService`.
 * - Browse tree for Auto: [BrowseTree] (Library / Up Next / Recent).
 * - Next episode: the engine keeps the app's planned next episode
 *   ([com.barrandfarm.podwash.playback.queue.PlaybackQueue]) after the current one, so
 *   transitions are gapless and Next works from every controller.
 * - Playback resumption (play button with no session, Auto start): last played episode
 *   from [com.barrandfarm.podwash.playback.library.PlaybackLibrary.lastPlayed].
 * - Dependencies come from the `Application` if it implements
 *   [PlaybackDependencies.Provider]; otherwise inert defaults.
 */
@OptIn(UnstableApi::class, FlowPreview::class)
class PodWashPlaybackService : MediaLibraryService() {
    private val scope = MainScope()
    private lateinit var deps: PlaybackDependencies
    private lateinit var engine: PlaybackEngine
    private lateinit var tree: BrowseTree
    private var session: MediaLibrarySession? = null

    override fun onCreate() {
        super.onCreate()
        deps = (application as? PlaybackDependencies.Provider)?.playbackDependencies ?: PlaybackDependencies()
        engine = PlaybackEngine(this, deps)
        tree = BrowseTree(
            deps.library,
            BrowseTree.Labels(
                root = getString(R.string.podwash_browse_root),
                library = getString(R.string.podwash_browse_library),
                queue = getString(R.string.podwash_browse_queue),
                recent = getString(R.string.podwash_browse_recent)
            )
        )
        session = MediaLibrarySession.Builder(this, engine.player, Callback())
            .apply { deps.sessionActivity?.let(::setSessionActivity) }
            .setMediaButtonPreferences(jumpButtons())
            .build()
        // Auto keeps Up Next and Recent open while driving: tell it when they change.
        scope.launch {
            deps.queue.changes.debounce(BROWSE_REFRESH_DEBOUNCE_MS).collect {
                for (tab in listOf(BrowseTree.QUEUE, BrowseTree.RECENT)) {
                    val count = tree.children(tab)?.size ?: continue
                    session?.notifyChildrenChanged(tab, count, null)
                }
            }
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? = session

    override fun onDestroy() {
        session?.release()
        session = null
        engine.release()
        scope.cancel()
        super.onDestroy()
    }

    private fun jumpButtons(): List<CommandButton> = listOf(
        CommandButton.Builder(
            if (deps.jumpBackMs ==
                15_000L
            ) {
                CommandButton.ICON_SKIP_BACK_15
            } else {
                CommandButton.ICON_SKIP_BACK
            }
        )
            .setPlayerCommand(Player.COMMAND_SEEK_BACK)
            .setDisplayName(jumpLabel(R.plurals.podwash_jump_back, deps.jumpBackMs))
            .setSlots(CommandButton.SLOT_BACK)
            .build(),
        CommandButton.Builder(
            if (deps.jumpForwardMs ==
                15_000L
            ) {
                CommandButton.ICON_SKIP_FORWARD_15
            } else {
                CommandButton.ICON_SKIP_FORWARD
            }
        )
            .setPlayerCommand(Player.COMMAND_SEEK_FORWARD)
            .setDisplayName(jumpLabel(R.plurals.podwash_jump_forward, deps.jumpForwardMs))
            .setSlots(CommandButton.SLOT_FORWARD)
            .build()
    )

    private companion object {
        /** Longest we hold the start of playback waiting for the episode's censor spans. */
        const val SPAN_PREFETCH_TIMEOUT_MS = 2_000L
        const val BROWSE_REFRESH_DEBOUNCE_MS = 1_000L
    }

    private fun jumpLabel(res: Int, ms: Long): String {
        val seconds = (ms / 1000).toInt()
        return resources.getQuantityString(res, seconds, seconds)
    }

    private inner class Callback : MediaLibrarySession.Callback {

        override fun onConnect(
            session: MediaSession,
            controller: MediaSession.ControllerInfo
        ): MediaSession.ConnectionResult {
            val builder = MediaSession.ConnectionResult.AcceptedResultBuilder(session, controller)
            if (controller.packageName == packageName) {
                val commands = MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS.buildUpon()
                SessionCommands.ALL.forEach { commands.add(it) }
                builder.setAvailableSessionCommands(commands.build())
            }
            return builder.build()
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle
        ): ListenableFuture<SessionResult> {
            when (customCommand.customAction) {
                SessionCommands.SET_SLEEP_TIMER -> engine.setSleepTimer(SessionCommands.sleepTimerRequest(args))
                SessionCommands.EXTEND_SLEEP_TIMER -> engine.extendSleepTimer(SessionCommands.duration(args))
                SessionCommands.REPLAY_LAST_SKIP -> if (!engine.replayLastSkip()) {
                    return error(
                        SessionError.ERROR_BAD_VALUE
                    )
                }
                SessionCommands.REPLAY_SPAN -> engine.replay(
                    SessionCommands.span(args) ?: return error(SessionError.ERROR_BAD_VALUE)
                )
                else -> return error(SessionError.ERROR_NOT_SUPPORTED)
            }
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }

        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<MediaItem>> = Futures.immediateFuture(
            LibraryResult.ofItem(
                MediaItems.browseItem(if (params?.isRecent == true) tree.recentRoot else tree.root),
                rootParams(params)
            )
        )

        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = scope.future {
            val children = tree.children(parentId)
                ?: return@future LibraryResult.ofError(SessionError.ERROR_BAD_VALUE)
            val from = (page.toLong() * pageSize).coerceAtMost(children.size.toLong()).toInt()
            val to = (from.toLong() + pageSize).coerceAtMost(children.size.toLong()).toInt()
            val items = children.subList(from, to).map { node ->
                node.episode?.let(engine::mediaItemFor) ?: MediaItems.browseItem(node)
            }
            LibraryResult.ofItemList(items, params)
        }

        override fun onGetItem(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            mediaId: String
        ): ListenableFuture<LibraryResult<MediaItem>> = scope.future {
            val node = tree.item(mediaId) ?: return@future LibraryResult.ofError(SessionError.ERROR_BAD_VALUE)
            LibraryResult.ofItem(node.episode?.let(engine::mediaItemFor) ?: MediaItems.browseItem(node), null)
        }

        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: List<MediaItem>
        ): ListenableFuture<List<MediaItem>> = scope.future { resolve(mediaItems) }

        /**
         * Resolves media ids to playable items and picks the start position: an explicit
         * one wins; otherwise the saved position of the start episode. What follows it is
         * planned by the engine from the app's queue rules, not by the request.
         */
        override fun onSetMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: List<MediaItem>,
            startIndex: Int,
            startPositionMs: Long
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> = scope.future {
            val items = resolve(mediaItems)
            val index = if (startIndex ==
                C.INDEX_UNSET
            ) {
                0
            } else {
                startIndex.coerceIn(0, (items.size - 1).coerceAtLeast(0))
            }
            items.getOrNull(index)?.let { primeSpans(it.mediaId) }
            val position = if (startPositionMs != C.TIME_UNSET || items.isEmpty()) {
                startPositionMs
            } else {
                savedStartPosition(items[index])
            }
            MediaSession.MediaItemsWithStartPosition(items, index, position)
        }

        override fun onPlaybackResumption(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            isForPlayback: Boolean
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> = scope.future {
            val last = deps.library.lastPlayed() ?: throw UnsupportedOperationException("Nothing to resume")
            val item = engine.mediaItemFor(last.episode)
            primeSpans(item.mediaId)
            val position = PositionPolicy.resumePositionMs(last.positionMs, last.episode.durationMs ?: 0)
            MediaSession.MediaItemsWithStartPosition(listOf(item), 0, position)
        }

        private suspend fun resolve(requested: List<MediaItem>): List<MediaItem> = requested.mapNotNull { item ->
            val episodeId = BrowseTree.episodeIdOf(item.mediaId)
            when {
                episodeId != null -> deps.library.episode(episodeId)?.let(engine::mediaItemFor)
                    ?: MediaItems.episodeFromRequest(item)?.let(engine::mediaItemFor)
                    ?: item.takeIf { it.localConfiguration != null }
                item.localConfiguration != null -> item
                else -> null
            }
        }

        /** Loads the first span list for the start episode so censoring holds from frame one. */
        private suspend fun primeSpans(mediaId: String) {
            val episodeId = BrowseTree.episodeIdOf(mediaId) ?: return
            val spans = withTimeoutOrNull(SPAN_PREFETCH_TIMEOUT_MS) { deps.censorSpans.spans(episodeId).first() }
            if (spans != null) engine.primeSpans(mediaId, spans)
        }

        private suspend fun savedStartPosition(item: MediaItem): Long {
            val episodeId = BrowseTree.episodeIdOf(item.mediaId) ?: return C.TIME_UNSET
            val saved = deps.positions.savedPositionMs(episodeId) ?: return C.TIME_UNSET
            val duration = item.mediaMetadata.durationMs ?: 0
            return PositionPolicy.resumePositionMs(saved, duration)
        }

        /** Lists by default, with the browser's own hints kept (Auto reads these from the root). */
        private fun rootParams(params: LibraryParams?): LibraryParams {
            val extras = Bundle(params?.extras ?: Bundle.EMPTY)
            extras.putAll(MediaItems.childStyleExtras(ChildStyle.LIST))
            return LibraryParams.Builder()
                .setExtras(extras)
                .setOffline(params?.isOffline ?: false)
                .setRecent(params?.isRecent ?: false)
                .setSuggested(params?.isSuggested ?: false)
                .build()
        }

        private fun error(code: Int): ListenableFuture<SessionResult> = Futures.immediateFuture(SessionResult(code))
    }
}
