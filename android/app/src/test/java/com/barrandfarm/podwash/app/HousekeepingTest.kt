package com.barrandfarm.podwash.app

import com.barrandfarm.podwash.core.TimedWord
import com.barrandfarm.podwash.core.cleaning.CensorAction
import com.barrandfarm.podwash.core.cleaning.CensorInterval
import com.barrandfarm.podwash.core.cleaning.IntervalSource
import com.barrandfarm.podwash.core.model.DownloadState
import com.barrandfarm.podwash.core.model.EpisodeKey
import com.barrandfarm.podwash.core.model.NowPlayingSession
import com.barrandfarm.podwash.core.model.Podcast
import com.barrandfarm.podwash.core.model.PreparationFailureReason
import com.barrandfarm.podwash.core.model.PreparationState
import com.barrandfarm.podwash.core.model.QueueEntry
import com.barrandfarm.podwash.data.activity.ActivityDismissals
import com.barrandfarm.podwash.data.activity.InMemoryActivityDismissals
import com.barrandfarm.podwash.data.db.EpisodeEntity
import com.barrandfarm.podwash.data.db.PodcastEntity
import com.barrandfarm.podwash.data.feed.FeedRefreshOutcome
import com.barrandfarm.podwash.data.feed.FeedRefreshReport
import com.barrandfarm.podwash.data.feed.FeedRepository
import com.barrandfarm.podwash.data.itunes.PodcastSearchResult
import com.barrandfarm.podwash.data.settings.AppSettings
import com.barrandfarm.podwash.ui.data.CatalogShow
import com.barrandfarm.podwash.ui.data.CleaningSummary
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Library and storage housekeeping: Mark Played, unsubscribe, the window, dismissals, summaries. */
@OptIn(ExperimentalCoroutinesApi::class)
class HousekeepingTest {
    private val a1 = episode(FEED_A, "a1", 1)
    private val a2 = episode(FEED_A, "a2", 2)
    private val a3 = episode(FEED_A, "a3", 3)
    private val b1 = episode(FEED_B, "b1", 4)

    private class Env(val t: TestStores, val downloads: FakeDownloads, val analysis: FakeAnalysis, val graph: AppGraph)

    private fun TestScope.env(
        settings: AppSettings = AppSettings(autoDownloadEnabled = false),
        t: TestStores = TestStores(
            listOf(Podcast(FEED_A, "Show A"), Podcast(FEED_B, "Show B")),
            listOf(a1, a2, a3, b1),
            FakeSettingsRepository(settings)
        ),
        dismissals: ActivityDismissals = InMemoryActivityDismissals()
    ): Env {
        val downloads = FakeDownloads(t.stores)
        val analysis = FakeAnalysis()
        val graph = AppGraph(
            t.stores,
            FakeFeedOps(t.podcasts),
            FakeCatalog(),
            downloads,
            t.settings,
            analysis,
            FakePlayer(),
            { com.barrandfarm.podwash.core.queue.NetworkConditions.WIFI },
            backgroundScope,
            "test",
            dismissals = dismissals
        )
        graph.preparation.start()
        return Env(t, downloads, analysis, graph)
    }

    private suspend fun Env.prepared(key: EpisodeKey) {
        downloads.enqueue(key)
        downloads.complete(key)
        t.states.update(key) { it.copy(preparation = PreparationState.Ready) }
    }

    // Mark Played

    @Test
    fun markPlayedDeletesAudioAndAnalysisWhenTheUndoWindowEnds() = runTest(UnconfinedTestDispatcher()) {
        val e = env()
        e.prepared(a1.key)
        e.graph.ui.actions.setPlayed(a1.key.toUi(), true)
        advanceTimeBy(SHELL_UNDO_MS - 1)
        assertTrue(e.downloads.removed.isEmpty())

        advanceTimeBy(StoresEpisodeActions.MARK_PLAYED_COMMIT_DELAY_MS)
        assertEquals(listOf(a1.key), e.downloads.removed)
        assertEquals(listOf(a1.key), e.analysis.deleted)
        val state = e.t.states.state(a1.key)
        assertTrue(state.isPlayed)
        assertEquals(DownloadState.NotDownloaded, state.download)
        assertEquals(PreparationState.NotRequested, state.preparation)
        assertFalse(state.automaticPreparationSuppressed)
    }

    @Test
    fun undoInsideTheWindowKeepsTheAudio() = runTest(UnconfinedTestDispatcher()) {
        val e = env()
        e.prepared(a1.key)
        e.graph.ui.actions.setPlayed(a1.key.toUi(), true)
        advanceTimeBy(SHELL_UNDO_MS - 1)
        e.graph.ui.actions.setPlayed(a1.key.toUi(), false)
        advanceTimeBy(StoresEpisodeActions.MARK_PLAYED_COMMIT_DELAY_MS * 2)
        assertTrue(e.downloads.removed.isEmpty())
        assertTrue(e.analysis.deleted.isEmpty())
        assertEquals(DownloadState.Downloaded, e.t.states.state(a1.key).download)
    }

    @Test
    fun theCurrentEpisodeAndExplicitRequestsKeepTheirAudio() = runTest(UnconfinedTestDispatcher()) {
        val e = env()
        e.prepared(a1.key)
        e.prepared(a2.key)
        e.t.session.set(NowPlayingSession(a1.key, "run"))
        e.t.states.update(a2.key) { it.requestExplicitPreparation() }
        e.graph.ui.actions.setPlayed(a1.key.toUi(), true)
        e.graph.ui.actions.setPlayed(a2.key.toUi(), true)
        advanceTimeBy(StoresEpisodeActions.MARK_PLAYED_COMMIT_DELAY_MS + 1)
        assertTrue(e.downloads.removed.isEmpty())
    }

    // Unsubscribe

    @Test
    fun unsubscribeDeletesTheShowsAnalysisAndKeepsOtherShows() = runTest(UnconfinedTestDispatcher()) {
        val e = env()
        e.prepared(a1.key)
        e.prepared(b1.key)
        e.graph.ui.library.unsubscribe(FEED_A)
        assertEquals(setOf(a1.key, a2.key, a3.key), e.analysis.deleted.toSet())
        assertFalse(b1.key in e.analysis.deleted)
    }

    // The "keep two ready" window

    @Test
    fun automaticDownloadsLeavingTheWindowAreCancelledButTheListenersAreNot() = runTest(UnconfinedTestDispatcher()) {
        val e = env(AppSettings())
        val picked = e.downloads.enqueued.filter { it.automatic }.map { it.key }
        assertEquals(2, picked.size)
        val (kept, dropped) = picked
        // The listener asks for one the window was fetching: it becomes theirs.
        e.graph.preparation.requestExplicit(kept)
        assertFalse(e.downloads.record(kept)!!.automatic)

        // Two other episodes take the window.
        val others = listOf(a1, a2, a3, b1).map { it.key }.filter { it !in picked }
        e.t.queue.update { others.map(::QueueEntry) }

        assertEquals(listOf(dropped), e.downloads.cancelled)
        assertEquals(DownloadState.NotDownloaded, e.t.states.state(dropped).download)
        assertTrue(e.t.states.state(kept).download is DownloadState.Downloading)
    }

    @Test
    fun turningKeepReadyOffCancelsAutomaticTransfers() = runTest(UnconfinedTestDispatcher()) {
        val e = env(AppSettings())
        val picked = e.downloads.enqueued.filter { it.automatic }.map { it.key }
        e.downloads.complete(picked[0])
        e.t.settings.update { it.copy(autoDownloadEnabled = false) }
        // A finished download is kept; only the transfer in flight stops.
        assertEquals(listOf(picked[1]), e.downloads.cancelled)
    }

    // Activity dismissals

    @Test
    fun dismissalsSurviveARestartUntilTheEpisodeFailsDifferently() = runTest(UnconfinedTestDispatcher()) {
        val stored = InMemoryActivityDismissals() // stands in for the Room table
        val t =
            TestStores(
                listOf(Podcast(FEED_A, "Show A")),
                listOf(a1),
                FakeSettingsRepository(AppSettings(autoDownloadEnabled = false))
            )
        val first = env(t = t, dismissals = stored)
        t.states.update(a1.key) {
            it.copy(preparation = PreparationState.NeedsAttention(PreparationFailureReason.LocalPreparationFailed))
        }
        val failure = first.graph.ui.activity.failures.first().single()
        first.graph.ui.activity.dismiss(failure.id)
        assertTrue(first.graph.ui.activity.failures.first().isEmpty())

        // A new process: same stores and dismissal table, new graph.
        val second = env(t = t, dismissals = stored)
        assertTrue(second.graph.ui.activity.failures.first().isEmpty())

        // It recovers, then fails again: the dismissal is forgotten and the failure shows.
        t.states.update(a1.key) { it.copy(preparation = PreparationState.Ready) }
        assertTrue(stored.dismissed.first().isEmpty())
        t.states.update(a1.key) {
            it.copy(preparation = PreparationState.NeedsAttention(PreparationFailureReason.LocalPreparationFailed))
        }
        assertEquals(1, second.graph.ui.activity.failures.first().size)
    }

    // Cleaning summary

    @Test
    fun preparedRowsShowTheCommittedCleaningSummary() = runTest(UnconfinedTestDispatcher()) {
        val e = env()
        e.analysis.commit(
            a1.key,
            listOf(TimedWord("heck", 1.0, 1.4)),
            listOf(
                CensorInterval(1.0, 1.4, CensorAction.MUTE, IntervalSource.PROFANITY),
                CensorInterval(2.0, 2.5, CensorAction.MUTE, IntervalSource.PROFANITY),
                CensorInterval(10.0, 100.0, CensorAction.SKIP, IntervalSource.UNRELATED_CONTENT)
            )
        )
        e.prepared(a1.key)
        val row = e.graph.ui.library.episodes(FEED_A).first().single { it.key == a1.key.toUi() }
        assertEquals(CleaningSummary(mutedWordCount = 2, adCount = 1, adDurationSeconds = 90.0), row.cleaningSummary)

        // Re-preparing drops the cached summary until the new result is read.
        e.t.states.update(a1.key) { it.copy(preparation = PreparationState.Queued) }
        assertNull(e.graph.ui.library.episodes(FEED_A).first().single { it.key == a1.key.toUi() }.cleaningSummary)
        e.analysis.commit(a1.key, emptyList(), emptyList())
        e.t.states.update(a1.key) { it.copy(preparation = PreparationState.Ready) }
        assertEquals(
            CleaningSummary(0, 0, 0.0),
            e.graph.ui.library.episodes(FEED_A).first().single { it.key == a1.key.toUi() }.cleaningSummary
        )
    }

    // Discover

    @Test
    fun subscribingFromDiscoverPassesTheCollectionId() = runTest(UnconfinedTestDispatcher()) {
        val repo = RecordingFeedRepository()
        val ops = RepositoryFeedOps(repo)
        ops.subscribe(CatalogShow("https://c.example/feed", "Comedy", "Host", "https://art", collectionId = 42))
        assertEquals(
            "https://c.example/feed" to
                PodcastSearchResult(42, "Comedy", "https://c.example/feed", "https://art", "Host"),
            repo.subscribed.single()
        )
        ops.subscribe(CatalogShow("https://d.example/feed", "Pasted", ""))
        assertEquals("https://d.example/feed" to null, repo.subscribed.last())
    }

    private class RecordingFeedRepository : FeedRepository {
        val subscribed = mutableListOf<Pair<String, PodcastSearchResult?>>()
        override fun observeSubscriptions(): Flow<List<PodcastEntity>> = emptyFlow()
        override fun observeEpisodes(feedUrl: String): Flow<List<EpisodeEntity>> = emptyFlow()
        override suspend fun subscribe(feedUrl: String, from: PodcastSearchResult?): PodcastEntity {
            subscribed += feedUrl to from
            return PodcastEntity(feedUrl, from?.title ?: "", null, null, null, from?.collectionId, 0)
        }
        override suspend fun unsubscribe(feedUrl: String) = Unit
        override suspend fun refresh(feedUrl: String, force: Boolean): FeedRefreshOutcome = error("unused")
        override suspend fun refreshAll(force: Boolean): FeedRefreshReport = error("unused")
    }

    private companion object {
        const val SHELL_UNDO_MS = com.barrandfarm.podwash.ui.shell.ShellViewModel.UNDO_TIMEOUT_MILLIS
    }
}
