package com.barrandfarm.podwash.playback.library

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowseTreeTest {
    private val ep1 = PlaybackEpisode("e1", "Episode 1", "p1", "Show", "file:///e1.mp3")
    private val ep2 = PlaybackEpisode("e2", "Episode 2", "p1", "Show", "https://x/e2.mp3")
    private val ep3 = PlaybackEpisode("e3", "Episode 3", "p2", "Other", "file:///e3.m4a")

    private val library = object : PlaybackLibrary {
        override suspend fun podcasts() = listOf(PlaybackPodcast("p1", "Show"), PlaybackPodcast("p2", "Other"))
        override suspend fun episodes(podcastId: String) = listOf(ep1, ep2, ep3).filter { it.podcastId == podcastId }
        override suspend fun queue() = listOf(ep3, ep1)
        override suspend fun recent(limit: Int) = listOf(ep2).take(limit)
        override suspend fun episode(id: String) = listOf(ep1, ep2, ep3).firstOrNull { it.id == id }
        override suspend fun lastPlayed() = ResumableEpisode(ep2, 1234)
    }
    private val tree = BrowseTree(library)

    @Test
    fun rootHasLibraryQueueRecentTabs() = runBlocking {
        val tabs = tree.children(BrowseTree.ROOT)!!
        assertEquals(listOf(BrowseTree.LIBRARY, BrowseTree.QUEUE, BrowseTree.RECENT), tabs.map { it.id })
        assertTrue(tabs.all { it.browsable && !it.playable })
    }

    @Test
    fun libraryBrowsesPodcastsThenEpisodes() = runBlocking {
        val podcasts = tree.children(BrowseTree.LIBRARY)!!
        assertEquals(listOf("podwash:podcast:p1", "podwash:podcast:p2"), podcasts.map { it.id })
        val episodes = tree.children(podcasts[0].id)!!
        assertEquals(listOf("podwash:episode:e1", "podwash:episode:e2"), episodes.map { it.id })
        assertTrue(episodes.all { it.playable && !it.browsable })
        assertEquals("Show", episodes[0].subtitle)
    }

    @Test
    fun queueAndRecentListEpisodesInOrder() = runBlocking {
        assertEquals(listOf("e3", "e1"), tree.children(BrowseTree.QUEUE)!!.map { it.episode!!.id })
        assertEquals(listOf("e2"), tree.children(BrowseTree.RECENT)!!.map { it.episode!!.id })
    }

    @Test
    fun itemsResolveByIdAndUnknownIdsAreNull() = runBlocking {
        assertEquals(ep3, tree.item("podwash:episode:e3")!!.episode)
        assertEquals("Other", tree.item("podwash:podcast:p2")!!.title)
        assertEquals(BrowseTree.QUEUE, tree.item(BrowseTree.QUEUE)!!.id)
        assertNull(tree.item("podwash:episode:nope"))
        assertNull(tree.children("bogus"))
    }

    @Test
    fun libraryIsAGridOfShowsAndEpisodeListsAreLists() = runBlocking {
        val tabs = tree.children(BrowseTree.ROOT)!!.associateBy { it.id }
        assertEquals(ChildStyle.GRID, tabs.getValue(BrowseTree.LIBRARY).childStyle)
        assertEquals(ChildStyle.LIST, tabs.getValue(BrowseTree.QUEUE).childStyle)
        assertEquals(ChildStyle.LIST, tabs.getValue(BrowseTree.RECENT).childStyle)
        assertTrue(tree.children(BrowseTree.LIBRARY)!!.all { it.childStyle == ChildStyle.LIST })
    }

    @Test
    fun episodesCarryMetadataAndProgress() = runBlocking {
        val started = ep2.copy(durationMs = 100_000, positionMs = 25_000)
        val played = ep1.copy(isPlayed = true, positionMs = 99_000)
        val node = tree.episodeNode(started)
        assertEquals("Episode 2", node.title)
        assertEquals("Show", node.subtitle)
        assertEquals(Completion.Partial(0.25), node.completion)
        assertEquals(Completion.Played, tree.episodeNode(played).completion)
        assertEquals(Completion.NotPlayed, tree.episodeNode(ep3).completion)
        // A started episode with no known duration still shows as in progress.
        assertEquals(Completion.Partial(0.0), tree.episodeNode(ep3.copy(positionMs = 5_000)).completion)
    }

    @Test
    fun recentRootOffersTheLastPlayedEpisodeAtItsSavedPosition() = runBlocking {
        val children = tree.children(BrowseTree.RECENT_ROOT)!!
        assertEquals(listOf("podwash:episode:e2"), children.map { it.id })
        assertEquals(1234L, children.single().episode!!.positionMs)
        assertTrue(tree.recentRoot.browsable)
        assertEquals(BrowseTree.RECENT_ROOT, tree.item(BrowseTree.RECENT_ROOT)!!.id)
    }

    @Test
    fun anEmptyLibraryBrowsesToEmptyLists() = runBlocking {
        val empty = BrowseTree(EmptyPlaybackLibrary)
        assertEquals(3, empty.children(BrowseTree.ROOT)!!.size)
        for (tab in listOf(BrowseTree.LIBRARY, BrowseTree.QUEUE, BrowseTree.RECENT, BrowseTree.RECENT_ROOT)) {
            assertEquals(emptyList<BrowseNode>(), empty.children(tab))
        }
        assertNull(empty.item("podwash:episode:e1"))
    }

    @Test
    fun mediaIdRoundTrip() {
        assertEquals("e9", BrowseTree.episodeIdOf(BrowseTree.mediaIdFor("e9")))
        assertNull(BrowseTree.episodeIdOf("podwash:podcast:p1"))
        assertNull(BrowseTree.episodeIdOf(BrowseTree.EPISODE_PREFIX))
    }
}
