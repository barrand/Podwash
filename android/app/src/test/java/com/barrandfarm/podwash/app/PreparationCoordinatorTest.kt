package com.barrandfarm.podwash.app

import com.barrandfarm.podwash.analysis.work.AnalysisStatus
import com.barrandfarm.podwash.core.TimedWord
import com.barrandfarm.podwash.core.cleaning.CensorInterval
import com.barrandfarm.podwash.core.cleaning.WordCategories
import com.barrandfarm.podwash.core.model.DownloadState
import com.barrandfarm.podwash.core.model.Podcast
import com.barrandfarm.podwash.core.model.PreparationFailureReason
import com.barrandfarm.podwash.core.model.PreparationState
import com.barrandfarm.podwash.core.queue.NetworkConditions
import com.barrandfarm.podwash.data.settings.AppSettings
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PreparationCoordinatorTest {
    private val a1 = episode(FEED_A, "a1", 1)
    private val a2 = episode(FEED_A, "a2", 2)
    private val b1 = episode(FEED_B, "b1", 3)

    private class Env(val t: TestStores, val downloads: FakeDownloads, val analysis: FakeAnalysis, val graph: AppGraph)

    private fun TestScope.env(
        settings: AppSettings = AppSettings(),
        network: NetworkConditions = NetworkConditions.WIFI
    ): Env {
        val t = TestStores(
            listOf(Podcast(FEED_A, "Show A"), Podcast(FEED_B, "Show B")),
            listOf(a1, a2, b1),
            FakeSettingsRepository(settings)
        )
        val downloads = FakeDownloads(t.stores)
        val analysis = FakeAnalysis()
        val graph = testGraph(t, backgroundScope, downloads, analysis, network = { network })
        graph.preparation.start()
        return Env(t, downloads, analysis, graph)
    }

    @Test
    fun keepsTheNextTwoPredictedEpisodesReadyOverWifiOnly() = runTest(UnconfinedTestDispatcher()) {
        val e = env()
        val automatic = e.downloads.enqueued.filter { it.automatic }
        assertEquals(2, automatic.size)
        assertTrue(automatic.all { it.requireUnmetered })
        assertEquals(2, e.downloads.enqueued.size)
    }

    @Test
    fun automaticDownloadsMayUseCellularWhenTheSettingAllowsIt() = runTest(UnconfinedTestDispatcher()) {
        val e = env(AppSettings(autoDownloadRequiresWifi = false))
        assertTrue(e.downloads.enqueued.isNotEmpty())
        assertTrue(e.downloads.enqueued.none { it.requireUnmetered })
    }

    @Test
    fun nothingIsFetchedAutomaticallyWhenKeepReadyIsOff() = runTest(UnconfinedTestDispatcher()) {
        val e = env(AppSettings(autoDownloadEnabled = false))
        assertTrue(e.downloads.enqueued.isEmpty())
    }

    @Test
    fun explicitDownloadThenAnalysisWithTheActiveWordList() = runTest(UnconfinedTestDispatcher()) {
        val e = env(AppSettings(autoDownloadEnabled = false, customWords = listOf("heck")))
        e.graph.preparation.requestExplicit(a1.key)
        assertEquals(
            listOf(FakeDownloads.Enqueued(a1.key, automatic = false, requireUnmetered = false)),
            e.downloads.enqueued
        )

        val file = e.downloads.complete(a1.key)
        val request = e.analysis.requests.single()
        assertEquals(a1.key, request.key)
        assertEquals(file, request.audio)
        assertEquals(a1.title, request.title)
        assertTrue("heck" in request.words)
        assertTrue(WordCategories.words(WordCategories.F_WORD).first() in request.words)
        assertEquals(PreparationState.Queued, e.t.states.state(a1.key).preparation)

        e.analysis.emit(a1.key, AnalysisStatus.Running(40, 1))
        assertEquals(PreparationState.Preparing, e.t.states.state(a1.key).preparation)
        assertEquals(40, e.graph.preparation.analysisProgress.value[a1.key])

        e.analysis.commit(a1.key, listOf(TimedWord("heck", 1.0, 1.3)), listOf(CensorInterval(0.9, 1.4)))
        assertEquals(PreparationState.Ready, e.t.states.state(a1.key).preparation)
        assertTrue(e.graph.preparation.analysisProgress.value.isEmpty())
        assertEquals(1, e.analysis.requests.size)
    }

    @Test
    fun failedAnalysisNeedsAttention() = runTest(UnconfinedTestDispatcher()) {
        val e = env(AppSettings(autoDownloadEnabled = false))
        e.graph.preparation.requestExplicit(a1.key)
        e.downloads.complete(a1.key)
        e.analysis.emit(a1.key, AnalysisStatus.Failed("permanent"))
        assertEquals(
            PreparationState.NeedsAttention(PreparationFailureReason.LocalPreparationFailed),
            e.t.states.state(a1.key).preparation
        )
        // Not re-enqueued on its own: only Retry restarts it.
        assertEquals(1, e.analysis.requests.size)

        e.graph.preparation.retry(a1.key)
        assertEquals(2, e.analysis.requests.size)
    }

    @Test
    fun failedAutomaticDownloadIsNotRetriedAutomatically() = runTest(UnconfinedTestDispatcher()) {
        val e = env()
        val first = e.downloads.enqueued.first().key
        e.downloads.fail(first)
        e.graph.preparation.replan()
        assertEquals(1, e.downloads.enqueued.count { it.key == first })
    }

    @Test
    fun removingAnAutomaticDownloadSuppressesItAndDeletesAnalysis() = runTest(UnconfinedTestDispatcher()) {
        val e = env()
        val first = e.downloads.enqueued.first().key
        e.downloads.complete(first)
        e.graph.preparation.removeDownload(first)
        val state = e.t.states.state(first)
        assertEquals(DownloadState.NotDownloaded, state.download)
        assertTrue(state.automaticPreparationSuppressed)
        assertEquals(listOf(first), e.analysis.deleted)
        assertEquals(1, e.downloads.enqueued.count { it.key == first })
    }

    @Test
    fun cancelStopsExplicitWork() = runTest(UnconfinedTestDispatcher()) {
        val e = env(AppSettings(autoDownloadEnabled = false))
        e.graph.preparation.requestExplicit(a1.key)
        e.graph.preparation.cancel(a1.key)
        assertEquals(listOf(a1.key), e.downloads.cancelled)
        assertFalse(e.t.states.state(a1.key).explicitPreparationRequested)
    }

    @Test
    fun changingTheWordListReanalyzesPreparedDownloads() = runTest(UnconfinedTestDispatcher()) {
        val e = env(AppSettings(autoDownloadEnabled = false))
        e.graph.preparation.requestExplicit(a1.key)
        e.downloads.complete(a1.key)
        e.analysis.commit(a1.key, emptyList(), emptyList())
        assertEquals(1, e.analysis.requests.size)

        e.t.settings.addCustomWord("gosh")
        advanceTimeBy(WORD_LIST_DEBOUNCE_MS + 1)
        assertEquals(2, e.analysis.requests.size)
        assertTrue("gosh" in e.analysis.requests.last().words)
    }

    @Test
    fun wordListEditsInQuickSuccessionReanalyzeOnce() = runTest(UnconfinedTestDispatcher()) {
        val e = env(AppSettings(autoDownloadEnabled = false))
        e.graph.preparation.requestExplicit(a1.key)
        e.downloads.complete(a1.key)
        e.analysis.commit(a1.key, emptyList(), emptyList())

        e.t.settings.addCustomWord("gosh")
        advanceTimeBy(WORD_LIST_DEBOUNCE_MS / 2)
        e.t.settings.addCustomWord("darn")
        advanceTimeBy(WORD_LIST_DEBOUNCE_MS - 1)
        assertEquals("still inside the quiet time", 1, e.analysis.requests.size)

        advanceTimeBy(2)
        assertEquals(2, e.analysis.requests.size)
        assertTrue(listOf("gosh", "darn").all { it in e.analysis.requests.last().words })
    }

    @Test
    fun aWordAddedAndRemovedWithinTheQuietTimeReanalyzesNothing() = runTest(UnconfinedTestDispatcher()) {
        val e = env(AppSettings(autoDownloadEnabled = false))
        e.graph.preparation.requestExplicit(a1.key)
        e.downloads.complete(a1.key)
        e.analysis.commit(a1.key, emptyList(), emptyList())

        e.t.settings.addCustomWord("gosh")
        e.t.settings.removeCustomWord("gosh")
        advanceTimeBy(WORD_LIST_DEBOUNCE_MS * 2)
        assertEquals(1, e.analysis.requests.size)
    }

    @Test
    fun episodeWithoutEnclosureNeedsAttention() = runTest(UnconfinedTestDispatcher()) {
        val e = env(AppSettings(autoDownloadEnabled = false))
        e.t.podcasts.mergeEpisodes(FEED_A, listOf(a1.copy(audioUrl = null)))
        e.graph.preparation.requestExplicit(a1.key)
        assertEquals(
            PreparationState.NeedsAttention(PreparationFailureReason.NoDownloadableAudio),
            e.t.states.state(a1.key).preparation
        )
    }
}
