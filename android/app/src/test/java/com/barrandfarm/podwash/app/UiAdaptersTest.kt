package com.barrandfarm.podwash.app

import com.barrandfarm.podwash.analysis.work.AnalysisStatus
import com.barrandfarm.podwash.core.TimedWord
import com.barrandfarm.podwash.core.cleaning.CensorAction
import com.barrandfarm.podwash.core.cleaning.CensorInterval
import com.barrandfarm.podwash.core.cleaning.IntervalSource
import com.barrandfarm.podwash.core.cleaning.WordCategories
import com.barrandfarm.podwash.core.model.DownloadState
import com.barrandfarm.podwash.core.model.HistoryEntry
import com.barrandfarm.podwash.core.model.Podcast
import com.barrandfarm.podwash.core.model.PreparationFailureReason
import com.barrandfarm.podwash.core.model.PreparationState
import com.barrandfarm.podwash.core.model.QueueEntry
import com.barrandfarm.podwash.data.settings.AppSettings
import com.barrandfarm.podwash.data.settings.CleaningAction
import com.barrandfarm.podwash.ui.data.ActivityKind
import com.barrandfarm.podwash.ui.data.AnalysisChrome
import com.barrandfarm.podwash.ui.data.CatalogShow
import com.barrandfarm.podwash.ui.data.CensorMode
import com.barrandfarm.podwash.ui.data.FailureReason
import com.barrandfarm.podwash.ui.data.LoadResult
import com.barrandfarm.podwash.ui.data.MuteOverlay
import com.barrandfarm.podwash.ui.data.Readiness
import com.barrandfarm.podwash.ui.data.TimeSpan
import com.barrandfarm.podwash.ui.data.TranscriptContent
import com.barrandfarm.podwash.ui.data.WordKind
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class UiAdaptersTest {
    private val a1 = episode(FEED_A, "a1", 1, "First")
    private val a2 = episode(FEED_A, "a2", 2, "Second")
    private val b1 = episode(FEED_B, "b1", 3, "Other")

    private class Env(
        val t: TestStores,
        val analysis: FakeAnalysis,
        val player: FakePlayer,
        val feeds: FakeFeedOps,
        val catalog: FakeCatalog,
        val graph: AppGraph
    )

    private fun TestScope.env(settings: AppSettings = AppSettings(autoDownloadEnabled = false)): Env {
        val t = TestStores(
            listOf(Podcast(FEED_A, "Show A"), Podcast(FEED_B, "Show B")),
            listOf(a1, a2, b1),
            FakeSettingsRepository(settings)
        )
        val analysis = FakeAnalysis()
        val player = FakePlayer()
        val feeds = FakeFeedOps(t.podcasts)
        val catalog = FakeCatalog(listOf(CatalogShow("https://c.example/feed", "Comedy Hour", "C")))
        val graph =
            testGraph(t, backgroundScope, analysis = analysis, player = player, feeds = feeds, catalog = catalog)
        graph.playback.start()
        return Env(t, analysis, player, feeds, catalog, graph)
    }

    @Test
    fun libraryListsShowsAndNewestFirstEpisodeRows() = runTest(UnconfinedTestDispatcher()) {
        val e = env()
        val shows = e.graph.ui.library.subscriptions.first()
        assertEquals(listOf("Show A", "Show B"), shows.map { it.title })
        assertEquals("Author A", shows[0].author)
        assertEquals(2, shows[0].episodeCount)

        e.t.states.update(a2.key) { it.copy(download = DownloadState.Downloading(0.5)) }
        val rows = e.graph.ui.library.episodes(FEED_A).first()
        assertEquals(listOf("Second", "First"), rows.map { it.title })
        assertEquals(Readiness.Downloading(0.5), rows[0].readiness)
        assertEquals(Readiness.NotDownloaded, rows[1].readiness)
        assertEquals("Show A", rows[0].showTitle)
    }

    @Test
    fun refreshFailureMarksTheShow() = runTest(UnconfinedTestDispatcher()) {
        val e = env()
        e.feeds.failing = setOf(FEED_B)
        assertFalse(e.graph.ui.library.refresh(null))
        assertTrue(e.graph.ui.library.subscriptions.first().single { it.feedUrl == FEED_B }.refreshFailed)
        e.feeds.failing = emptySet()
        assertTrue(e.graph.ui.library.refresh(FEED_B))
        assertFalse(e.graph.ui.library.subscriptions.first().single { it.feedUrl == FEED_B }.refreshFailed)
    }

    @Test
    fun readyAndFailedRowsOfferTheRightActions() = runTest(UnconfinedTestDispatcher()) {
        val e = env()
        e.t.states.update(a1.key) { it.copy(download = DownloadState.Downloaded, preparation = PreparationState.Ready) }
        e.t.states.update(a2.key) {
            it.copy(
                download = DownloadState.Downloaded,
                preparation = PreparationState.NeedsAttention(PreparationFailureReason.LocalPreparationFailed)
            )
        }
        val rows = e.graph.ui.library.episodes(FEED_A).first().associateBy { it.key.episodeId }
        assertEquals(Readiness.ReadyOffline, rows.getValue("a1").readiness)
        assertTrue(rows.getValue("a1").hasTranscript)
        assertFalse(rows.getValue("a1").canPlayOriginal)
        assertEquals(Readiness.PreparationFailed, rows.getValue("a2").readiness)
        assertTrue(rows.getValue("a2").canPlayOriginal)
    }

    @Test
    fun queueEditsGoThroughTheCoreRulesAndRestoreNeverDuplicates() = runTest(UnconfinedTestDispatcher()) {
        val e = env()
        val q = e.graph.ui.queue
        e.graph.ui.actions.addToUpNext(a1.key.toUi())
        e.graph.ui.actions.addToUpNext(a2.key.toUi())
        e.graph.ui.actions.addToUpNext(b1.key.toUi())
        e.graph.ui.actions.addToUpNext(a1.key.toUi())
        assertEquals(listOf("a1", "a2", "b1"), q.upNext.first().map { it.key.episodeId })
        assertTrue(q.upNext.first().all { it.inUpNext })

        q.move(2, 0)
        assertEquals(listOf("b1", "a1", "a2"), q.upNext.first().map { it.key.episodeId })
        q.moveToTop(a2.key.toUi())
        assertEquals(listOf("a2", "b1", "a1"), q.upNext.first().map { it.key.episodeId })

        q.remove(b1.key.toUi())
        q.restore(listOf(b1.key.toUi(), a1.key.toUi()), 1)
        assertEquals(listOf("a2", "b1", "a1"), q.upNext.first().map { it.key.episodeId })

        q.clear()
        assertTrue(q.upNext.first().isEmpty())
    }

    @Test
    fun forecastFollowsSmartAutoplay() = runTest(UnconfinedTestDispatcher()) {
        val e = env(AppSettings(autoDownloadEnabled = false, smartAutoplayEnabled = true))
        assertEquals(setOf("a2", "b1"), e.graph.ui.queue.forecast.first().map { it.key.episodeId }.toSet())
        e.graph.ui.settings.setSmartAutoplay(false)
        assertTrue(e.graph.ui.queue.forecast.first().isEmpty())
    }

    @Test
    fun markPlayedRemovesFromUpNextAndUndoRestoresIt() = runTest(UnconfinedTestDispatcher()) {
        val e = env()
        e.t.queue.update { listOf(QueueEntry(a1.key), QueueEntry(a2.key)) }
        e.graph.ui.actions.setPlayed(a1.key.toUi(), true)
        assertTrue(e.t.states.state(a1.key).isPlayed)
        assertEquals(listOf(QueueEntry(a2.key)), e.t.queue.entries())
        assertEquals(listOf("a1"), e.graph.ui.history.entries.first().map { it.episode.key.episodeId })

        e.graph.ui.actions.setPlayed(a1.key.toUi(), false)
        assertFalse(e.t.states.state(a1.key).isPlayed)
        assertEquals(listOf(QueueEntry(a1.key), QueueEntry(a2.key)), e.t.queue.entries())
        assertTrue(e.graph.ui.history.entries.first().isEmpty())
    }

    @Test
    fun historyIsNewestFirstAndSurvivesUnsubscribe() = runTest(UnconfinedTestDispatcher()) {
        val e = env()
        e.t.history.update(a1.key) {
            HistoryEntry(
                a1.key,
                "First",
                "Show A",
                a1.publishedAt,
                completedAt = java.time.Instant.parse("2026-02-01T10:00:00Z")
            )
        }
        e.t.history.update(b1.key) {
            HistoryEntry(
                b1.key,
                "Other",
                "Show B",
                b1.publishedAt,
                completedAt = java.time.Instant.parse("2026-02-03T10:00:00Z")
            )
        }
        e.graph.ui.library.unsubscribe(FEED_B)
        val entries = e.graph.ui.history.entries.first()
        assertEquals(listOf("Other", "First"), entries.map { it.episode.title })
        assertEquals("Show B", entries[0].episode.showTitle)
        assertEquals(listOf("unsubscribe:$FEED_B"), e.feeds.calls)
    }

    @Test
    fun discoverMapsDirectoryResultsAndFailures() = runTest(UnconfinedTestDispatcher()) {
        val e = env()
        val d = e.graph.ui.discover
        assertEquals("Comedy Hour", (d.topShows() as LoadResult.Success).value.single().title)
        assertEquals(1, (d.search("comedy") as LoadResult.Success).value.size)
        d.subscribe(e.catalog.shows.single())
        assertTrue("https://c.example/feed" in d.subscribedFeedUrls.first())
        e.catalog.fail = true
        assertTrue(d.topShows() is LoadResult.Failure)
    }

    @Test
    fun settingsMapBothWays() = runTest(UnconfinedTestDispatcher()) {
        val e = env()
        val s = e.graph.ui.settings
        assertEquals(WordCategories.allIds, s.settings.value.categories.map { it.id })
        assertEquals("test-build", s.settings.value.buildId)

        s.setCategoryEnabled(WordCategories.GODS_NAME, true)
        s.setCensorMode(CensorMode.Skip)
        s.setOverlay(MuteOverlay.Quack)
        s.addCustomWord("  Heck ")
        s.setKeepEpisodesReady(true)
        s.setCloudAdDetection(true)

        val stored = e.t.settings.current()
        assertTrue(WordCategories.GODS_NAME in stored.enabledWordCategories)
        assertEquals(CleaningAction.Skip, stored.cleaningAction)
        assertEquals(listOf("heck"), stored.customWords)
        assertTrue(stored.autoDownloadEnabled)
        // Consent lives in cloud ad detection only; the :data cloud flags are retired.
        assertFalse(stored.cloudConsentGranted || stored.cloudProcessingEnabled || stored.cloudConsentPrompted)
        assertEquals(MuteOverlay.Quack, s.settings.value.overlay)
        assertFalse("no cloud in this graph", s.settings.value.cloudAdDetection)
    }

    @Test
    fun nowPlayingCarriesSpansAnalysisAndUpNextCount() = runTest(UnconfinedTestDispatcher()) {
        val e = env(AppSettings(autoDownloadEnabled = false, unrelatedContentEnabled = true))
        e.t.queue.update { listOf(QueueEntry(a2.key)) }
        e.analysis.commit(
            a1.key,
            emptyList(),
            listOf(
                CensorInterval(10.0, 11.0),
                CensorInterval(60.0, 90.0, CensorAction.MUTE, IntervalSource.UNRELATED_CONTENT)
            )
        )
        e.graph.ui.actions.play(a1.key.toUi())

        val now = e.graph.ui.player.nowPlaying.value!!
        assertEquals("First", now.title)
        assertEquals("Show A", now.showTitle)
        assertEquals(listOf(TimeSpan(10.0, 11.0)), now.muteSpans)
        assertEquals(listOf(TimeSpan(60.0, 90.0)), now.adSpans)
        assertEquals(AnalysisChrome.Complete, now.analysis)
        assertEquals(1, now.upNextCount)
        assertTrue(now.isPlaying)

        e.analysis.emit(a1.key, AnalysisStatus.Running(30, 1))
        assertEquals(AnalysisChrome.InFlight(0.3), e.graph.ui.player.nowPlaying.value!!.analysis)

        e.graph.ui.player.skipBy(-15.0)
        e.graph.ui.player.skipBy(15.0)
        e.graph.ui.player.seekTo(30.0)
        assertEquals(listOf("back", "forward", "seek:30000"), e.player.commands.filter { it != "play" })
    }

    @Test
    fun playOriginalPlaysWithoutSpans() = runTest(UnconfinedTestDispatcher()) {
        val e = env()
        e.analysis.commit(a1.key, emptyList(), listOf(CensorInterval(10.0, 11.0)))
        e.graph.ui.actions.playOriginal(a1.key.toUi())
        assertTrue(e.graph.censorSpans.spans(EpisodeIds.encode(a1.key)).first().isEmpty())
        assertTrue(e.graph.ui.player.nowPlaying.value!!.muteSpans.isEmpty())

        e.graph.ui.actions.play(a1.key.toUi())
        assertEquals(1, e.graph.censorSpans.spans(EpisodeIds.encode(a1.key)).first().size)
    }

    @Test
    fun restoredSessionShowsPausedInTheMiniPlayer() = runTest(UnconfinedTestDispatcher()) {
        val e = env()
        e.t.states.update(a1.key) { it.copy(positionSeconds = 75.0) }
        e.t.session.set(com.barrandfarm.podwash.core.model.NowPlayingSession(a1.key, "run"))
        e.graph.playback.restoreSession()
        val now = e.graph.ui.player.nowPlaying.value!!
        assertEquals(75.0, now.positionSeconds, 0.0)
        assertFalse(now.isPlaying)
        assertTrue(e.player.played.isEmpty())
    }

    @Test
    fun nothingPlayingHidesTheMiniPlayer() = runTest(UnconfinedTestDispatcher()) {
        assertNull(env().graph.ui.player.nowPlaying.value)
    }

    @Test
    fun transcriptMarksMutedAndSkippedWords() = runTest(UnconfinedTestDispatcher()) {
        val e = env(AppSettings(autoDownloadEnabled = false, unrelatedContentEnabled = true))
        assertEquals(
            TranscriptContent.Unavailable,
            e.graph.ui.transcripts.transcript(a1.key.toUi()).first {
                it !=
                    TranscriptContent.Loading
            }
        )
        e.analysis.commit(
            a1.key,
            listOf(TimedWord("hello", 0.0, 0.5), TimedWord("darn", 1.0, 1.4), TimedWord("buy", 5.0, 5.5)),
            listOf(
                CensorInterval(0.95, 1.45),
                CensorInterval(4.0, 8.0, CensorAction.MUTE, IntervalSource.UNRELATED_CONTENT)
            )
        )
        val ready = e.graph.ui.transcripts.transcript(a1.key.toUi()).first {
            it is TranscriptContent.Ready
        } as TranscriptContent.Ready
        assertEquals(listOf(WordKind.Spoken, WordKind.Muted, WordKind.SkippedAd), ready.words.map { it.kind })
    }

    @Test
    fun activityShowsWorkAndFailuresWithRecoveryCodes() = runTest(UnconfinedTestDispatcher()) {
        val e = env()
        e.t.states.update(a1.key) { it.copy(download = DownloadState.Downloading(0.25)) }
        e.t.states.update(a2.key) {
            it.copy(
                download = DownloadState.Downloaded,
                preparation = PreparationState.NeedsAttention(PreparationFailureReason.LocalPreparationFailed)
            )
        }
        val active = e.graph.ui.activity.active.first()
        assertEquals(ActivityKind.Download, active.single().kind)
        assertEquals(0.25, active.single().progress!!, 0.0)

        val failure = e.graph.ui.activity.failures.first().single()
        assertEquals(FailureReason.Local, failure.reason)
        assertEquals("PW-PREP-LOCAL", failure.code)
        assertTrue(failure.canPlayOriginal)

        e.graph.ui.activity.dismiss(failure.id)
        assertTrue(e.graph.ui.activity.failures.first().isEmpty())
        // Dismissing never changes the job.
        assertTrue(e.t.states.state(a2.key).preparation is PreparationState.NeedsAttention)
    }
}
