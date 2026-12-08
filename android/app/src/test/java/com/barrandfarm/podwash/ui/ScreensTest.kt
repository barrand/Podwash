package com.barrandfarm.podwash.ui

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.barrandfarm.podwash.ui.components.FollowModeKey
import com.barrandfarm.podwash.ui.components.SeekBarMarkersKey
import com.barrandfarm.podwash.ui.data.AnalysisChrome
import com.barrandfarm.podwash.ui.data.HistoryEntry
import com.barrandfarm.podwash.ui.data.TranscriptContent
import com.barrandfarm.podwash.ui.data.TranscriptWord
import com.barrandfarm.podwash.ui.data.fake.FakePodWash
import com.barrandfarm.podwash.ui.data.fake.PreviewData
import com.barrandfarm.podwash.ui.shell.PodWashApp
import java.time.LocalDate
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w411dp-h891dp")
class ScreensTest {
    @get:Rule val compose = createComposeRule()

    private val a1 = PreviewData.episodes[0].key
    private val a2 = PreviewData.episodes[1].key
    private val b1 = PreviewData.episodes[3].key

    private fun launch(fake: FakePodWash, tab: String? = null): FakePodWash {
        compose.setContent { PodWashApp(fake.asUiSources()) }
        tab?.let { compose.onNodeWithTag("tab$it").performClick() }
        return fake
    }

    @Test
    fun unsubscribeCanBeCancelledOrConfirmed() {
        val fake = launch(FakePodWash())
        compose.onNodeWithContentDescription("Podcast actions for Garden Hour").performClick()
        compose.onNodeWithText("Unsubscribe").performClick()
        compose.onNodeWithText("Unsubscribe from Garden Hour?").assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        assertFalse(fake.calls.any { it.startsWith("unsubscribe") })
        compose.onNodeWithContentDescription("Podcast actions for Garden Hour").performClick()
        compose.onNodeWithText("Unsubscribe").performClick()
        compose.onNodeWithText("Unsubscribe from Garden Hour?").assertIsDisplayed()
        compose.onNodeWithText("Unsubscribe").performClick()
        assertTrue("unsubscribe:${PreviewData.FEED_A}" in fake.calls)
        compose.onNodeWithText("Garden Hour").assertDoesNotExist()
        compose.onNodeWithText("History Walks").assertIsDisplayed()
    }

    @Test
    fun refreshFailureShowsRetryBanner() {
        val fake =
            FakePodWash(shows = PreviewData.shows.map { it.copy(refreshFailed = it.feedUrl == PreviewData.FEED_B) })
        launch(fake)
        compose.onNodeWithText("Some shows couldn’t update").assertIsDisplayed()
        compose.onNodeWithText("Retry").performClick()
        assertTrue("refresh:all" in fake.calls)
    }

    @Test
    fun episodeRowPrimaryActionsDispatchWithoutPlaying() {
        val fake = launch(FakePodWash())
        compose.onNodeWithText("History Walks").performClick()
        compose.onNodeWithContentDescription("Prepare The Old Mill Road").performClick()
        compose.onNodeWithContentDescription("Retry Lighthouse Keepers").performClick()
        assertEquals(listOf("prepare:b1", "retry:b2"), fake.calls)
        compose.onNodeWithTag("miniPlayer").assertDoesNotExist()
        compose.onNodeWithText("Preparing clean playback").assertIsDisplayed()
    }

    @Test
    fun failedRowOffersPlayOriginalAudio() {
        val fake = launch(FakePodWash())
        compose.onNodeWithText("History Walks").performClick()
        compose.onNodeWithContentDescription("More actions for Lighthouse Keepers").performClick()
        compose.onNodeWithText("Play original audio").performClick()
        assertTrue("playOriginal:b2" in fake.calls)
    }

    @Test
    fun discoverShowsErrorThenRetriesAndMarksSubscribed() {
        val fake = FakePodWash().apply { failNextDiscoverLoad = "offline" }
        launch(fake, "Discover")
        compose.onNodeWithText("Couldn’t load podcasts").assertIsDisplayed()
        compose.onNodeWithText("Retry").performClick()
        compose.onNodeWithText("Science Shorts").assertIsDisplayed()
        compose.onNodeWithContentDescription("Subscribed to Garden Hour").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Subscribe to Science Shorts").performClick()
        compose.onNodeWithContentDescription("Subscribed to Science Shorts").assertIsDisplayed()
        assertEquals(3, fake.showsState.value.size)
    }

    @Test
    fun discoverSearchShowsNoResults() {
        launch(FakePodWash(), "Discover")
        compose.onNodeWithTag("discoverSearch").performTextInput("zzzz")
        ShadowLooper.idleMainLooper(400, TimeUnit.MILLISECONDS)
        compose.waitForIdle()
        compose.onNodeWithText("No results").assertIsDisplayed()
    }

    @Test
    fun queueClearAndUndoRestoresOrder() {
        val fake = launch(FakePodWash(upNext = listOf(a1, a2, b1)), "Queue")
        compose.onNodeWithText("Up Next · 3").assertIsDisplayed()
        compose.onNodeWithContentDescription("Up Next actions").performClick()
        compose.onNodeWithText("Clear Up Next").performClick()
        compose.onNodeWithText("Cleared Up Next").assertIsDisplayed()
        compose.onNodeWithText("Nothing Up Next").assertIsDisplayed()
        compose.onNodeWithText("Undo").performClick()
        assertEquals(listOf(a1, a2, b1), fake.upNextState.value)
        compose.onNodeWithText("Up Next · 3").assertIsDisplayed()
    }

    @Test
    fun queueReorderModeMovesItems() {
        val fake = launch(FakePodWash(upNext = listOf(a1, a2, b1)), "Queue")
        compose.onNodeWithText("Reorder").performClick()
        compose.onNodeWithContentDescription("Move The Old Mill Road to top").performClick()
        compose.onNodeWithContentDescription("Move Winter Pruning Basics down").performClick()
        assertEquals(listOf(b1, a2, a1), fake.upNextState.value)
        compose.onNodeWithText("Done").performClick()
        compose.onNodeWithContentDescription("More actions for The Old Mill Road").assertIsDisplayed()
    }

    @Test
    fun queueRemoveViaMenuShowsUndoAndForecast() {
        val fake = launch(FakePodWash(upNext = listOf(a1), forecast = listOf(a2, b1)), "Queue")
        compose.onNodeWithText("Autoplay after Up Next").assertIsDisplayed()
        compose.onNodeWithTag("forecast_a2").assertIsDisplayed()
        compose.onNodeWithContentDescription("More actions for Winter Pruning Basics").performClick()
        compose.onNodeWithText("Remove from Up Next").performClick()
        compose.onNodeWithText("Removed from Up Next").assertIsDisplayed()
        compose.onNodeWithText(
            "Your manual queue is empty. Autoplay will continue after the current episode."
        ).assertIsDisplayed()
        assertTrue(fake.upNextState.value.isEmpty())
    }

    @Test
    fun queueAutoplayOffCopy() {
        launch(FakePodWash(settings = PreviewData.settings.copy(smartAutoplay = false)), "Queue")
        compose.onNodeWithText("Autoplay is off").assertIsDisplayed()
        compose.onNodeWithText(
            "Smart autoplay is off. Turn it on in Settings to continue automatically."
        ).assertIsDisplayed()
    }

    @Test
    fun fullPlayerTransportSpeedSleepAndMarkers() {
        val fake = FakePodWash(nowPlaying = PreviewData.nowPlaying())
        launch(fake)
        compose.onNodeWithTag("miniPlayer.superSeekBar").assert(
            SemanticsMatcher.expectValue(SeekBarMarkersKey, "adBands:2,0.0000-0.0125,0.6250-0.6500,muteMarkers:2")
        )
        compose.onNodeWithText("Winter Pruning Basics").performClick()
        compose.onNodeWithContentDescription("Seek forward 15 seconds").performClick()
        compose.onNodeWithContentDescription("Seek back 15 seconds").performClick()
        compose.onNodeWithContentDescription("Play").performClick()
        compose.onNodeWithTag("speedButton").performClick()
        compose.onNodeWithText("1.25×").assertIsDisplayed()
        compose.onNodeWithTag("sleepTimerButton").performClick()
        compose.onNodeWithText("30 minutes").performClick()
        compose.onNodeWithText("30m").assertIsDisplayed()
        assertEquals(
            listOf(
                "skipBy:15",
                "skipBy:-15",
                "togglePlayPause",
                "setSpeed:1.25",
                "setSleepTimer:Minutes(minutes=30, remainingSeconds=1800)"
            ),
            fake.calls
        )
        compose.onNodeWithContentDescription("Pause").assertIsDisplayed()
        compose.onNodeWithContentDescription("Close player").performClick()
        compose.onNodeWithTag("tabLibrary").assertIsDisplayed()
    }

    @Test
    fun inFlightAnalysisShowsProgressAndNoMarkers() {
        launch(FakePodWash(nowPlaying = PreviewData.nowPlaying().copy(analysis = AnalysisChrome.InFlight(0.25))))
        compose.onNodeWithTag("miniPlayer.analysisProgress").assertIsDisplayed()
        compose.onNodeWithText("Cleaning · 25% analyzed").assertIsDisplayed()
        compose.onNodeWithTag("miniPlayer.superSeekBar").assert(SemanticsMatcher.keyNotDefined(SeekBarMarkersKey))
    }

    @Test
    fun seekBarSupportsAccessibilitySetProgress() {
        val fake = launch(FakePodWash(nowPlaying = PreviewData.nowPlaying()))
        compose.onNodeWithTag(
            "miniPlayer.superSeekBar"
        ).assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo))
        compose.onNodeWithTag("miniPlayer.superSeekBar").performSemanticsAction(SemanticsActions.SetProgress) {
            it(0.5f)
        }
        assertTrue("seekTo:1200" in fake.calls)
    }

    @Test
    fun transcriptFollowBreaksOnDragAndSnapsBack() {
        val words = (0 until 400).map { TranscriptWord("word$it", it.toDouble(), it + 0.5) }
        val now = PreviewData.nowPlaying().copy(positionSeconds = 200.0)
        val fake = FakePodWash(nowPlaying = now, transcripts = mapOf(now.key to TranscriptContent.Ready(words)))
        launch(fake)
        compose.onNodeWithTag("libraryCell_${PreviewData.FEED_A}").performClick()
        compose.onNodeWithContentDescription("More actions for Winter Pruning Basics").performClick()
        compose.onNodeWithText("View Transcript").performClick()
        compose.onNodeWithTag("transcript.view").assert(SemanticsMatcher.expectValue(FollowModeKey, "on"))
        compose.onNodeWithTag("transcript.snapToFollow").assertDoesNotExist()
        compose.onNodeWithTag("transcriptList").performTouchInput { swipeDown() }
        compose.onNodeWithTag("transcript.view").assert(SemanticsMatcher.expectValue(FollowModeKey, "off"))
        compose.onNodeWithTag("transcript.snapToFollow").performClick()
        compose.onNodeWithTag("transcript.view").assert(SemanticsMatcher.expectValue(FollowModeKey, "on"))
        compose.onNodeWithTag("transcriptBlock_5").assertIsDisplayed()
    }

    @Test
    fun transcriptEmptyCacheState() {
        val fake = FakePodWash()
        launch(fake)
        compose.onNodeWithText("Garden Hour").performClick()
        compose.onNodeWithContentDescription("More actions for Winter Pruning Basics").performClick()
        compose.onNodeWithText("View Transcript").performClick()
        compose.onNodeWithText("No transcript yet").assertIsDisplayed()
    }

    @Test
    fun settingsConsentDialogGuardsCloudDetection() {
        val fake = launch(FakePodWash(), "Settings")
        compose.onNodeWithTag("cloudDetectionSwitch").performClick()
        compose.onNodeWithText("Do you want PodWash to automatically skip ads?").assertIsDisplayed()
        compose.onNodeWithText("Not now").performClick()
        compose.onNodeWithTag("cloudDetectionSwitch").assertIsOff()
        assertFalse(fake.settingsState.value.cloudAdDetection)
        compose.onNodeWithTag("skipAdsSwitch").performClick()
        compose.onNodeWithText("Turn On Ad Skips").performClick()
        compose.onNodeWithTag("cloudDetectionSwitch").assertIsOn()
        compose.onNodeWithTag("skipAdsSwitch").assertIsOn()
        assertTrue(fake.settingsState.value.cloudAdDetection)
    }

    @Test
    fun settingsCategoriesCustomWordsAndBuild() {
        val fake = launch(FakePodWash(), "Settings")
        compose.onNodeWithTag("settingsList").performScrollToNode(hasTestTag("category_godsName"))
        compose.onNodeWithTag("category_godsName").assertIsOff().performClick().assertIsOn()
        compose.onNodeWithTag("settingsList").performScrollToNode(hasTestTag("customWordField"))
        compose.onNodeWithText("No custom words").assertIsDisplayed()
        compose.onNodeWithText("Add").assertIsNotEnabled()
        compose.onNodeWithTag("customWordField").performTextInput("Heck")
        compose.onNodeWithText("Add").performClick()
        compose.onNodeWithTag("settingsList").performScrollToNode(hasText("heck"))
        compose.onNodeWithContentDescription("Remove custom word heck").performClick()
        assertTrue(fake.settingsState.value.customWords.isEmpty())
        compose.onNodeWithTag("settingsList").performScrollToNode(hasTestTag("smartAutoplaySwitch"))
        compose.onNodeWithTag("smartAutoplaySwitch").assertIsOn().performClick()
        assertFalse(fake.settingsState.value.smartAutoplay)
        compose.onNodeWithTag("settingsList").performScrollToNode(hasTestTag("buildId"))
        compose.onNodeWithText("Privacy Policy").assertIsDisplayed()
        compose.onNodeWithText("dev").assertIsDisplayed()
    }

    @Test
    fun historyGroupsAndEmptyState() {
        val today = LocalDate.now()
        val played = PreviewData.episodes[2]
        launch(FakePodWash(history = listOf(HistoryEntry(played, today), HistoryEntry(PreviewData.episodes[3], null))))
        compose.onNodeWithText("History").performClick()
        compose.onNodeWithText("Today").assertIsDisplayed()
        compose.onNodeWithText("Composting 101").assertIsDisplayed()
        compose.onNodeWithText("Previously marked played").assertIsDisplayed()
        compose.onNodeWithContentDescription("More actions for Composting 101").performClick()
        compose.onNodeWithText("Mark as Played").assertDoesNotExist()
    }

    @Test
    fun historyEmpty() {
        launch(FakePodWash())
        compose.onNodeWithText("History").performClick()
        compose.onNodeWithText("No listening history").assertIsDisplayed()
    }
}
