package com.barrandfarm.podwash.ui

import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.barrandfarm.podwash.ui.data.fake.FakePodWash
import com.barrandfarm.podwash.ui.data.fake.PreviewData
import com.barrandfarm.podwash.ui.shell.PodWashApp
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

private fun SemanticsNodeInteraction.assertTouchTarget() = assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)

@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w1280dp-h800dp")
class TabletLayoutTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun expandedWidthShowsLibraryListAndDetailSideBySide() {
        compose.setContent { PodWashApp(FakePodWash().asUiSources()) }
        compose.onNodeWithTag("libraryDetailPane").assertIsDisplayed()
        compose.onNode(
            hasText("Winter Pruning Basics") and hasAnyAncestor(hasTestTag("libraryDetailPane"))
        ).assertIsDisplayed()
        compose.onNodeWithTag("libraryCell_${PreviewData.FEED_B}").performClick()
        compose.onNode(
            hasText("The Old Mill Road") and hasAnyAncestor(hasTestTag("libraryDetailPane"))
        ).assertIsDisplayed()
        compose.onNodeWithTag("brandWordmark").assertIsDisplayed()
        compose.onNodeWithTag("tabQueue").performClick()
        compose.onNodeWithText("Nothing Up Next").assertIsDisplayed()
    }
}

@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w411dp-h891dp", fontScale = 2.0f)
class LargeFontTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun rowControlsStayReachableAt2xFont() {
        compose.setContent { PodWashApp(FakePodWash(nowPlaying = PreviewData.nowPlaying()).asUiSources()) }
        compose.onNodeWithTag("libraryCell_${PreviewData.FEED_A}").performClick()
        compose.onNodeWithContentDescription("Play Winter Pruning Basics").assertIsDisplayed().assertTouchTarget()
        compose.onNodeWithContentDescription(
            "More actions for Winter Pruning Basics"
        ).assertIsDisplayed().assertTouchTarget()
        compose.onNodeWithText("Ready to play offline").assertIsDisplayed()
        compose.onNodeWithTag("miniPlayerPlayPause").assertIsDisplayed().assertTouchTarget()
        compose.onNodeWithContentDescription("Next").assertTouchTarget()
    }

    @Test
    fun playerControlsMeetTouchTargetsAt2xFont() {
        compose.setContent { PodWashApp(FakePodWash(nowPlaying = PreviewData.nowPlaying()).asUiSources()) }
        compose.onNodeWithTag("miniPlayer").assertIsDisplayed()
        compose.onNodeWithText("Winter Pruning Basics").performClick()
        compose.onNodeWithContentDescription("Seek back 15 seconds").assertTouchTarget()
        compose.onNodeWithTag("playback.playPause").assertTouchTarget()
        compose.onNodeWithTag("speedButton").assertHeightIsAtLeast(48.dp)
    }
}
