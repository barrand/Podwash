package com.barrandfarm.podwash.core.queue

import com.barrandfarm.podwash.core.model.EpisodeKey
import com.barrandfarm.podwash.core.model.Podcast
import org.junit.Assert.assertEquals
import org.junit.Test

class SmartAutoplayTest {
    private fun ep(
        feed: String,
        id: String,
        d: Long,
        played: Boolean = false,
        pos: Double = 0.0,
        dismissed: Boolean = false
    ) = SmartOrderEpisode(key(feed, id), id, day(d), played, pos, dismissed)

    private val bingeShow = SmartOrderShow(
        FEED_A,
        "Alpha",
        isBinge = true,
        lastHeardAt = day(5),
        episodes = listOf(
            ep(FEED_A, "a3", 3),
            ep(FEED_A, "a1", 1, played = true),
            ep(FEED_A, "a2", 2),
            ep(FEED_A, "a4", 4)
        )
    )
    private val newsShow = SmartOrderShow(
        FEED_B,
        "beta",
        isBinge = false,
        lastHeardAt = day(2),
        episodes = listOf(
            ep(FEED_B, "b1", 1),
            ep(FEED_B, "b9", 9),
            ep(FEED_B, "b5", 5)
        )
    )
    private val neverHeard = SmartOrderShow(
        FEED_C,
        "Gamma",
        isBinge = false,
        lastHeardAt = null,
        episodes = listOf(
            ep(FEED_C, "c1", 1),
            ep(FEED_C, "c2", 2, dismissed = true)
        )
    )
    private fun ids(items: List<ComingUpItem>) = items.map { it.key.episodeId }

    @Test fun bingeIsOldestEligibleFirstAndStaysInShow() {
        val forecast = SmartOrderEngine().peek(
            2,
            listOf(bingeShow, newsShow, neverHeard),
            currentKey = key(FEED_A, "a2")
        )
        assertEquals(listOf("a3", "a4"), ids(forecast))
    }

    @Test fun exhaustedBingeFallsBackToRotation() {
        val forecast = SmartOrderEngine(activeBingeFeedUrl = FEED_A)
            .peek(4, listOf(bingeShow, newsShow, neverHeard), currentKey = key(FEED_A, "a4"))
        // a2, a3 remain; then never-heard Gamma's newest eligible (c2 dismissed), then beta's newest.
        assertEquals(listOf("a2", "a3", "c1", "b9"), ids(forecast))
    }

    @Test fun rotationIsLeastRecentlyHeardThenNewestEligible() {
        val forecast = SmartOrderEngine().peek(2, listOf(newsShow, neverHeard), currentKey = null)
        assertEquals(listOf("c1", "b9"), ids(forecast))
        val titleTie = SmartOrderEngine.showsByLeastRecentlyHeard(
            listOf(
                newsShow.copy(feedUrl = "z", title = "zeta", lastHeardAt = null),
                neverHeard
            )
        )
        assertEquals(listOf("Gamma", "zeta"), titleTie.map { it.title })
    }

    @Test fun playedAndDismissedAreIneligibleButUnfinishedStays() {
        val show = newsShow.copy(
            episodes = listOf(ep(FEED_B, "new", 9, played = true), ep(FEED_B, "skipped", 8, pos = 120.0))
        )
        assertEquals(listOf("skipped"), ids(SmartOrderEngine().peek(2, listOf(show), null)))
    }

    @Test fun forecastExcludesCurrentAndManualQueue() {
        val forecast = SmartOrderEngine().peek(
            2,
            listOf(newsShow, neverHeard),
            key(FEED_C, "c1"),
            excluding = setOf(key(FEED_B, "b9"))
        )
        // iOS parity: a non-binge show offers only its newest eligible episode, so a show
        // whose newest is current or queued contributes nothing until that one is played.
        assertEquals(emptyList<String>(), ids(forecast))
    }

    @Test fun planIsTwoItemsAndEmptyWhenSmartAutoplayOff() {
        val items = listOf("1", "2", "3").map { ComingUpItem(key(FEED_B, it), it, "beta", false) }
        val manual = listOf(key(FEED_A, "m"), key(FEED_A, "m"))
        val on = PlaybackPlan.build(manual, items, smartAutoplayEnabled = true)
        assertEquals(listOf(key(FEED_A, "m")), on.manual)
        assertEquals(listOf("1", "2"), on.autoplay.map { it.episodeTitle })
        assertEquals(
            emptyList<ComingUpItem>(),
            PlaybackPlan.build(manual, items, smartAutoplayEnabled = false).autoplay
        )
    }

    @Test fun showsBuildFromCatalogAndState() {
        val podcasts = listOf(Podcast(FEED_A, "Alpha", isBinge = true))
        val episodes = listOf(episode(FEED_A, "x", 1), episode(FEED_B, "orphan", 1))
        val states = mapOf<EpisodeKey, com.barrandfarm.podwash.core.model.EpisodeState>(
            key(FEED_A, "x") to stateOf(key(FEED_A, "x")).copy(isPlayed = true)
        )
        val shows = SmartOrderShow.build(podcasts, episodes, states)
        assertEquals(1, shows.single().episodes.size)
        assertEquals(true, shows.single().episodes.single().isPlayed)
    }
}
