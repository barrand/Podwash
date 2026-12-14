package com.barrandfarm.podwash.ui

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.barrandfarm.podwash.ui.data.ActivityItem
import com.barrandfarm.podwash.ui.data.ActivityKind
import com.barrandfarm.podwash.ui.data.FailureReason
import com.barrandfarm.podwash.ui.data.PreparationFailure
import com.barrandfarm.podwash.ui.data.TranscriptContent
import com.barrandfarm.podwash.ui.data.fake.FakePodWash
import com.barrandfarm.podwash.ui.data.fake.PreviewData
import com.barrandfarm.podwash.ui.shell.PodWashApp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w411dp-h891dp")
class AppShellTest {
    @get:Rule val compose = createComposeRule()

    private fun launch(fake: FakePodWash = FakePodWash()): FakePodWash {
        compose.setContent { PodWashApp(fake.asUiSources()) }
        return fake
    }

    @Test
    fun launchesOnLibraryWithWordmarkAndFourTabs() {
        launch()
        compose.onNodeWithTag("brandWordmark").assertIsDisplayed()
        listOf("Library", "Queue", "Discover", "Settings").forEach {
            compose.onNodeWithTag("tab$it").assertIsDisplayed()
        }
        compose.onNodeWithTag("tabLibrary").assertIsSelected()
        compose.onNodeWithText("Garden Hour").assertIsDisplayed()
        compose.onNodeWithText("History").assertIsDisplayed()
    }

    @Test
    fun tabsSwitchDestinations() {
        launch()
        compose.onNodeWithTag("tabQueue").performClick()
        compose.onNodeWithText("Nothing Up Next").assertIsDisplayed()
        compose.onNodeWithTag("tabDiscover").performClick()
        compose.onNodeWithTag("discoverSearch").assertIsDisplayed()
        compose.onNodeWithTag("tabSettings").performClick()
        compose.onNodeWithText("Cleaning defaults").assertIsDisplayed()
        compose.onNodeWithTag("tabLibrary").performClick()
        compose.onNodeWithTag("brandWordmark").assertIsDisplayed()
    }

    @Test
    fun libraryOpensShowAndBackReturnsToRoot() {
        launch()
        compose.onNodeWithText("Garden Hour").performClick()
        compose.onNodeWithText("Winter Pruning Basics").assertIsDisplayed()
        compose.onNodeWithText("Ready to play offline").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithTag("brandWordmark").assertIsDisplayed()
    }

    @Test
    fun reselectingLibraryTabPopsToRoot() {
        launch()
        compose.onNodeWithText("History Walks").performClick()
        compose.onNodeWithText("The Old Mill Road").assertIsDisplayed()
        compose.onNodeWithTag("tabLibrary").performClick()
        compose.onNodeWithTag("brandWordmark").assertIsDisplayed()
    }

    @Test
    fun emptyLibraryLeadsToDiscover() {
        launch(FakePodWash(shows = emptyList(), episodes = emptyList()))
        compose.onNodeWithText("No subscriptions yet").assertIsDisplayed()
        compose.onNodeWithText("History").assertIsDisplayed()
        compose.onNodeWithText("Discover podcasts").performClick()
        compose.onNodeWithTag("tabDiscover").assertIsSelected()
        compose.onNodeWithTag("discoverSearch").assertIsDisplayed()
    }

    @Test
    fun playFromRowShowsMiniPlayerThatOpensFullPlayer() {
        val fake = launch()
        compose.onNodeWithText("Garden Hour").performClick()
        compose.onNodeWithContentDescription("Play Winter Pruning Basics").performClick()
        assertTrue("play:a1" in fake.calls)
        compose.onNodeWithTag("miniPlayer").assertIsDisplayed()
        compose.onNodeWithTag("miniPlayerPlayPause").performClick()
        assertTrue("togglePlayPause" in fake.calls)
    }

    @Test
    fun miniPlayerOpensPlayerAndTranscript() {
        val now = PreviewData.nowPlaying()
        val fake =
            FakePodWash(
                nowPlaying = now,
                transcripts = mapOf(now.key to TranscriptContent.Ready(PreviewData.transcript))
            )
        launch(fake)
        compose.onNodeWithText("Winter Pruning Basics").performClick()
        compose.onNodeWithTag("playerScreen").assertIsDisplayed()
        compose.onNodeWithTag("tabLibrary").assertDoesNotExist()
        compose.onNodeWithTag("playerScreen").performScrollToNode(hasTestTag("viewTranscript"))
        compose.onNodeWithTag("viewTranscript").performClick()
        compose.onNodeWithTag("transcript.view").assertIsDisplayed()
        compose.onNodeWithTag("miniPlayer").assertIsDisplayed()
    }

    @Test
    fun menuMarkPlayedShowsUndoSnackbar() {
        val fake = launch()
        compose.onNodeWithText("Garden Hour").performClick()
        compose.onNodeWithContentDescription("More actions for Winter Pruning Basics").performClick()
        compose.onNodeWithText("Mark as Played").performClick()
        compose.onNodeWithText("Marked as played").assertIsDisplayed()
        compose.onNodeWithText("Undo").performClick()
        assertEquals(
            listOf("setPlayed:a1:true", "setPlayed:a1:false"),
            fake.calls.filter {
                it.startsWith("setPlayed")
            }
        )
    }

    @Test
    fun miniPlayerMarksCurrentEpisodePlayedAndCanUndo() {
        val fake = launch(FakePodWash(nowPlaying = PreviewData.nowPlaying()))
        compose.onNodeWithTag("miniPlayerMarkPlayed").assertIsDisplayed().performClick()
        compose.onNodeWithText("Marked as played").assertIsDisplayed()
        compose.onNodeWithTag("miniPlayerMarkPlayed").assertDoesNotExist()
        compose.onNodeWithText("Undo").performClick()
        compose.onNodeWithTag("miniPlayerMarkPlayed").assertIsDisplayed()
        assertEquals(
            listOf("setPlayed:a1:true", "setPlayed:a1:false"),
            fake.calls.filter { it.startsWith("setPlayed") }
        )
    }

    @Test
    fun activityStripOpensRecoveryForFailures() {
        val failure =
            PreparationFailure(
                "f1",
                PreviewData.episodes[4].key,
                FailureReason.Local,
                "Lighthouse Keepers",
                "PW-PREP-LOCAL",
                canPlayOriginal = true
            )
        val fake = launch(
            FakePodWash(
                failures = listOf(failure),
                active = listOf(
                    ActivityItem("d", ActivityKind.Download, "Seed Catalog Season", "Downloading · 42%", 0.42)
                )
            )
        )
        compose.onNodeWithTag("activityStrip").assertIsDisplayed()
        compose.onNodeWithText("Local preparation failed: Lighthouse Keepers").performClick()
        compose.onNodeWithText("In progress").assertIsDisplayed()
        compose.onNodeWithTag("failure_f1").performClick()
        compose.onNodeWithText("Couldn’t prepare this episode").assertIsDisplayed()
        compose.onNodeWithText("PW-PREP-LOCAL").assertIsDisplayed()
        compose.onNodeWithText("Play Original Audio").performClick()
        assertTrue("playOriginalFailure:f1" in fake.calls)
        compose.onNodeWithTag("miniPlayer").assertIsDisplayed()
    }

    @Test
    fun dismissingFailureRemovesIt() {
        val failure = PreparationFailure("f2", null, FailureReason.Download, "Ep", "PW-PREP-DOWNLOAD")
        val fake = launch(FakePodWash(failures = listOf(failure)))
        compose.onNodeWithTag("activityStrip").performClick()
        compose.onNode(hasContentDescription("Dismiss activity issue")).performClick()
        assertTrue("dismissFailure:f2" in fake.calls)
        compose.onNodeWithText("All caught up").assertIsDisplayed()
    }
}
