package com.barrandfarm.podwash.ui

import com.barrandfarm.podwash.ui.components.MenuAction
import com.barrandfarm.podwash.ui.data.AnalysisChrome
import com.barrandfarm.podwash.ui.data.EpisodeKey
import com.barrandfarm.podwash.ui.data.FailureReason
import com.barrandfarm.podwash.ui.data.PreparationFailure
import com.barrandfarm.podwash.ui.data.TranscriptContent
import com.barrandfarm.podwash.ui.data.TranscriptWord
import com.barrandfarm.podwash.ui.data.fake.FakePodWash
import com.barrandfarm.podwash.ui.data.fake.PreviewData
import com.barrandfarm.podwash.ui.discover.DiscoverContent
import com.barrandfarm.podwash.ui.discover.DiscoverViewModel
import com.barrandfarm.podwash.ui.library.LibraryViewModel
import com.barrandfarm.podwash.ui.player.PlayerViewModel
import com.barrandfarm.podwash.ui.queue.QueueViewModel
import com.barrandfarm.podwash.ui.settings.SettingsViewModel
import com.barrandfarm.podwash.ui.shell.ActivitySummary
import com.barrandfarm.podwash.ui.shell.ShellViewModel
import com.barrandfarm.podwash.ui.transcript.TranscriptUiState
import com.barrandfarm.podwash.ui.transcript.TranscriptViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ViewModelTest {
    @get:Rule val main = MainDispatcherRule(StandardTestDispatcher())

    private val a1 = PreviewData.episodes[0].key
    private val a2 = PreviewData.episodes[1].key
    private val b1 = PreviewData.episodes[3].key

    @Test
    fun removeFromUpNextOffersUndoThatRestoresPosition() = runTest(main.dispatcher) {
        val fake = FakePodWash(upNext = listOf(a1, a2, b1))
        val shell = ShellViewModel(fake.asUiSources())
        shell.removeFromUpNext(a2)
        runCurrent()
        assertEquals(listOf(a1, b1), fake.upNextState.value)
        assertEquals("Removed from Up Next", shell.undo.value?.text)
        fake.addToUpNext(a2.copy(episodeId = "new"))
        shell.undo()
        assertEquals(listOf(a1, a2, b1, a2.copy(episodeId = "new")), fake.upNextState.value)
        assertNull(shell.undo.value)
    }

    @Test
    fun undoExpiresAfterFiveSeconds() = runTest(main.dispatcher) {
        val fake = FakePodWash(upNext = listOf(a1, a2))
        val shell = ShellViewModel(fake.asUiSources())
        shell.clearUpNext()
        runCurrent()
        assertTrue(fake.upNextState.value.isEmpty())
        advanceTimeBy(4_900)
        assertEquals("Cleared Up Next", shell.undo.value?.text)
        advanceTimeBy(200)
        assertNull(shell.undo.value)
        shell.undo()
        assertTrue(fake.upNextState.value.isEmpty())
    }

    @Test
    fun markPlayedFromMenuCanBeUndone() = runTest(main.dispatcher) {
        val fake = FakePodWash()
        val shell = ShellViewModel(fake.asUiSources())
        val episode = fake.episodesState.value.first { it.key == a1 }
        assertFalse(shell.onMenu(episode, MenuAction.MarkPlayed))
        assertTrue(fake.episodesState.value.first { it.key == a1 }.isPlayed)
        shell.undo()
        assertFalse(fake.episodesState.value.first { it.key == a1 }.isPlayed)
        assertTrue(shell.onMenu(episode, MenuAction.ViewTranscript))
    }

    @Test
    fun playNextPromotesExistingEntryWithoutDuplicating() = runTest(main.dispatcher) {
        val fake = FakePodWash(upNext = listOf(a1, a2))
        val shell = ShellViewModel(fake.asUiSources())
        val queued = fake.episodesState.value.first { it.key == a2 }.copy(inUpNext = true)
        shell.onMenu(queued, MenuAction.PlayNext)
        assertEquals(listOf(a2, a1), fake.upNextState.value)
    }

    @Test
    fun activitySummaryPrioritizesFailures() {
        val failure = PreparationFailure("f1", a1, FailureReason.Download, "Ep", "PW-PREP-DOWNLOAD")
        val summary = ActivitySummary(
            active = listOf(
                com.barrandfarm.podwash.ui.data.ActivityItem(
                    "x",
                    com.barrandfarm.podwash.ui.data.ActivityKind.Download,
                    "Other",
                    "Downloading · 10%"
                )
            ),
            failures = listOf(failure)
        )
        assertEquals("Download failed: Ep", summary.headline)
        assertEquals(1, summary.extraCount)
        assertFalse(failure.copy(reason = FailureReason.NoAudio).canRetry)
    }

    @Test
    fun discoverLoadsTopShowsSearchesWithDebounceAndRetries() = runTest(main.dispatcher) {
        val fake = FakePodWash()
        fake.failNextDiscoverLoad = "offline"
        val vm = DiscoverViewModel(fake)
        backgroundScope.launch { vm.state.collect {} }
        runCurrent()
        assertEquals(DiscoverContent.Failed(isSearch = false), vm.state.value.content)
        vm.retry()
        runCurrent()
        assertEquals(4, (vm.state.value.content as DiscoverContent.Results).shows.size)

        vm.onQueryChange("g")
        vm.onQueryChange("gar")
        advanceTimeBy(299)
        assertFalse(fake.calls.any { it.startsWith("search") })
        advanceTimeBy(2)
        runCurrent()
        assertEquals(listOf("search:gar"), fake.calls.filter { it.startsWith("search") })
        val results = vm.state.value.content as DiscoverContent.Results
        assertTrue(results.isSearch)
        assertEquals(listOf("Garden Hour"), results.shows.map { it.title })
        assertTrue(PreviewData.FEED_A in vm.state.value.subscribed)
    }

    @Test
    fun discoverSubscribeIsIdempotentForSubscribedShows() = runTest(main.dispatcher) {
        val fake = FakePodWash()
        val vm = DiscoverViewModel(fake)
        backgroundScope.launch { vm.state.collect {} }
        runCurrent()
        vm.subscribe(PreviewData.catalog[0])
        vm.subscribe(PreviewData.catalog[2])
        runCurrent()
        assertEquals(
            listOf("subscribe:https://example.com/science.xml"),
            fake.calls.filter {
                it.startsWith("subscribe")
            }
        )
        assertEquals(3, fake.showsState.value.size)
    }

    @Test
    fun cloudDetectionRequiresExplicitConsent() = runTest(main.dispatcher) {
        val fake = FakePodWash()
        val vm = SettingsViewModel(fake)
        backgroundScope.launch { vm.state.collect {} }
        vm.onCloudDetectionToggled(true)
        runCurrent()
        assertTrue(vm.state.value.consentRequested)
        assertFalse(fake.settingsState.value.cloudAdDetection)
        vm.declineConsent()
        runCurrent()
        assertFalse(fake.settingsState.value.cloudAdDetection)
        assertFalse(vm.state.value.consentRequested)

        vm.onSkipAdsToggled(true)
        vm.acceptConsent()
        runCurrent()
        assertTrue(fake.settingsState.value.cloudAdDetection)
        assertTrue(fake.settingsState.value.skipAds)

        vm.onCloudDetectionToggled(false)
        assertFalse(fake.settingsState.value.cloudAdDetection)
        assertFalse(fake.settingsState.value.skipAds)
    }

    @Test
    fun customWordsAreNormalizedAndBlankIsIgnored() = runTest(main.dispatcher) {
        val fake = FakePodWash()
        val vm = SettingsViewModel(fake)
        backgroundScope.launch { vm.state.collect {} }
        vm.onDraftChange("   ")
        runCurrent()
        assertFalse(vm.state.value.canAddCustomWord)
        vm.addCustomWord()
        vm.onDraftChange("  Heck ")
        vm.addCustomWord()
        runCurrent()
        assertEquals(listOf("heck"), fake.settingsState.value.customWords)
        assertEquals("", vm.state.value.customWordDraft)
    }

    @Test
    fun queueStateShowsTwoItemForecastAndHonorsSmartAutoplay() = runTest(main.dispatcher) {
        val fake = FakePodWash(upNext = listOf(a1), forecast = listOf(a2, b1, PreviewData.episodes[4].key))
        val vm = QueueViewModel(fake, fake)
        backgroundScope.launch { vm.state.collect {} }
        runCurrent()
        assertEquals(listOf(a2, b1), vm.state.value.forecast.map { it.key })
        assertFalse(vm.state.value.canReorder)
        vm.setReordering(true)
        runCurrent()
        assertFalse(vm.state.value.isReordering)
        fake.setSmartAutoplay(false)
        runCurrent()
        assertTrue(vm.state.value.forecast.isEmpty())
        assertFalse(vm.state.value.smartAutoplay)
    }

    @Test
    fun queueMoveIgnoresOutOfRange() = runTest(main.dispatcher) {
        val fake = FakePodWash(upNext = listOf(a1, a2, b1))
        val vm = QueueViewModel(fake, fake)
        backgroundScope.launch { vm.state.collect {} }
        runCurrent()
        vm.move(0, 5)
        vm.move(2, 0)
        runCurrent()
        vm.moveToTop(2)
        assertEquals(listOf("move:2:0", "moveToTop:a2"), fake.calls.filter { it.startsWith("move") })
    }

    @Test
    fun libraryRefreshReportsPartialFailure() = runTest(main.dispatcher) {
        val fake = FakePodWash()
        fake.refreshSucceeds = false
        val vm = LibraryViewModel(fake)
        backgroundScope.launch { vm.state.collect {} }
        vm.refresh()
        runCurrent()
        assertTrue(vm.state.value.partialRefreshFailure)
        assertFalse(vm.state.value.isRefreshing)
        vm.unsubscribe(PreviewData.FEED_A)
        runCurrent()
        assertEquals(listOf("History Walks"), vm.state.value.shows.map { it.title })
    }

    @Test
    fun playerSpeedCyclesAndWraps() {
        val fake = FakePodWash(nowPlaying = PreviewData.nowPlaying().copy(speed = 2.0f))
        val vm = PlayerViewModel(fake)
        vm.cycleSpeed()
        assertEquals(3.0f, fake.nowPlayingState.value?.speed)
        vm.cycleSpeed()
        assertEquals(0.75f, fake.nowPlayingState.value?.speed)
        vm.skipBack()
        assertEquals(585.0, fake.nowPlayingState.value!!.positionSeconds, 0.001)
    }

    @Test
    fun transcriptFollowsPlayheadUntilUserScrolls() = runTest(main.dispatcher) {
        val words = (0 until 120).map { TranscriptWord("w$it", it.toDouble(), it + 0.5) }
        val now = PreviewData.nowPlaying().copy(positionSeconds = 50.2, analysis = AnalysisChrome.Complete)
        val fake = FakePodWash(nowPlaying = now, transcripts = mapOf(now.key to TranscriptContent.Ready(words)))
        val vm = TranscriptViewModel(now.key, fake, fake)
        backgroundScope.launch { vm.state.collect {} }
        runCurrent()
        var ready = vm.state.value as TranscriptUiState.Ready
        assertEquals(50, ready.activeWordIndex)
        assertEquals(1, ready.activeBlockIndex)
        assertTrue(ready.isFollowing)
        vm.onUserScroll()
        fake.seekTo(100.0)
        runCurrent()
        ready = vm.state.value as TranscriptUiState.Ready
        assertFalse(ready.isFollowing)
        assertEquals(100, ready.activeWordIndex)
        vm.followAgain()
        runCurrent()
        assertTrue((vm.state.value as TranscriptUiState.Ready).isFollowing)
    }

    @Test
    fun transcriptWithoutCacheIsUnavailable() = runTest(main.dispatcher) {
        val fake = FakePodWash()
        val vm = TranscriptViewModel(EpisodeKey("x", "y"), fake, fake)
        assertEquals(TranscriptUiState.Unavailable, vm.state.first { it != TranscriptUiState.Loading })
    }
}
