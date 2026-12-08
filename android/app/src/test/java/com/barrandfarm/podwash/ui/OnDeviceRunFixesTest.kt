package com.barrandfarm.podwash.ui

import android.text.InputType
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.barrandfarm.podwash.ui.components.noSuggestionsInputType
import com.barrandfarm.podwash.ui.data.fake.FakePodWash
import com.barrandfarm.podwash.ui.data.fake.PreviewData
import com.barrandfarm.podwash.ui.player.PlayerCallbacks
import com.barrandfarm.podwash.ui.player.PlayerScreen
import com.barrandfarm.podwash.ui.player.artworkSize
import com.barrandfarm.podwash.ui.shell.PodWashApp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** Every Now Playing control, in screen order. */
private fun ComposeContentTestRule.playerControls(): List<SemanticsNodeInteraction> = listOf(
    onNodeWithTag("playback.superSeekBar"),
    onNodeWithContentDescription("Seek back 15 seconds"),
    onNodeWithTag("playback.playPause"),
    onNodeWithContentDescription("Seek forward 15 seconds"),
    onNodeWithTag("speedButton"),
    onNodeWithTag("sleepTimerButton"),
    onNodeWithTag("viewTranscript")
)

private fun ComposeContentTestRule.openPlayer(fake: FakePodWash = FakePodWash(nowPlaying = PreviewData.nowPlaying())) {
    setContent { PodWashApp(fake.asUiSources()) }
    onNodeWithTag("miniPlayer").assertIsDisplayed()
    onNodeWithText("Winter Pruning Basics").performClick()
    onNodeWithTag("playerScreen").assertIsDisplayed()
}

private val noCallbacks = PlayerCallbacks({}, {}, {}, {}, {}, {}, {}, {})

/** OnePlus 9: 1080×2400 at 420 dpi is 411×914 dp. */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w411dp-h914dp-420dpi")
class PlayerFitsPhoneTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun everyControlIsOnScreenWithoutScrollingAtDefaultFont() {
        compose.openPlayer()
        compose.onNodeWithTag("playerArtwork").assertIsDisplayed()
        compose.playerControls().forEach { it.assertIsDisplayed() }
    }

    @Test
    fun everyControlFitsOnceStatusNavigationAndAppBarsTakeTheirShare() {
        // The device run lost about 120dp to the status bar, gesture bar and top app bar.
        compose.setContent {
            Box(Modifier.size(411.dp, 780.dp)) { PlayerScreen(PreviewData.nowPlaying(), noCallbacks) }
        }
        compose.playerControls().forEach { it.assertIsDisplayed() }
    }

    @Test
    @Config(fontScale = 2.0f)
    fun everyControlIsReachableAt2xFont() {
        compose.openPlayer()
        compose.onNodeWithTag("playback.playPause").assertIsDisplayed()
        compose.playerControls().forEach { it.performScrollTo().assertIsDisplayed() }
    }
}

@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w411dp-h480dp")
class PlayerFitsShortWindowTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun artworkGivesWayAndEveryControlScrollsIntoView() {
        compose.openPlayer()
        compose.onNodeWithTag("playerArtwork").assertDoesNotExist()
        compose.playerControls().forEach { it.performScrollTo().assertIsDisplayed() }
    }

    @Test
    @Config(fontScale = 2.0f)
    fun everyControlScrollsIntoViewAt2xFont() {
        compose.openPlayer()
        compose.playerControls().forEach { it.performScrollTo().assertIsDisplayed() }
    }
}

@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "w411dp-h914dp")
class OnDeviceRunFixesTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun episodeRowShowsPauseWhileThatEpisodePlays() {
        val fake = FakePodWash(nowPlaying = PreviewData.nowPlaying().copy(isPlaying = true))
        compose.setContent { PodWashApp(fake.asUiSources()) }
        compose.onNodeWithTag("libraryCell_${PreviewData.FEED_A}").performClick()
        compose.onNodeWithContentDescription("Pause Winter Pruning Basics").assertIsDisplayed().performClick()
        assertTrue(fake.calls.toString(), "togglePlayPause" in fake.calls)
        compose.onNodeWithContentDescription("Play Winter Pruning Basics").assertIsDisplayed()
    }

    @Test
    fun draggingTheMiniPlayerBarSeeksOnRelease() {
        val fake = FakePodWash(nowPlaying = PreviewData.nowPlaying())
        compose.setContent { PodWashApp(fake.asUiSources()) }
        compose.onNodeWithTag("miniPlayer.superSeekBar").performTouchInput {
            swipe(start = centerLeft, end = center, durationMillis = 400)
        }
        val seeks = fake.calls.filter { it.startsWith("seekTo:") }
        assertEquals("one seek, at release: $seeks", 1, seeks.size)
        assertTrue(seeks.single(), seeks.single().removePrefix("seekTo:").toInt() in 1_150..1_250)
    }

    @Test
    fun tappingTheMiniPlayerBarSeeks() {
        val fake = FakePodWash(nowPlaying = PreviewData.nowPlaying())
        compose.setContent { PodWashApp(fake.asUiSources()) }
        compose.onNodeWithTag("miniPlayer.superSeekBar").performClick()
        assertTrue(fake.calls.toString(), fake.calls.any { it.startsWith("seekTo:") })
    }

    @Test
    fun artworkIsRequestedWhereverTheShowAppears() {
        val art = "/nonexistent/artwork.png"
        val fake = FakePodWash(
            shows = PreviewData.shows.map { it.copy(artworkUrl = art) },
            nowPlaying = PreviewData.nowPlaying().copy(artworkUrl = art)
        )
        compose.setContent { PodWashApp(fake.asUiSources()) }
        // Library rows and the mini player.
        assertTrue(compose.onAllNodesWithTagCount("artworkImage") >= PreviewData.shows.size + 1)
        compose.onNodeWithText("Winter Pruning Basics").performClick()
        compose.onNodeWithTag("playerArtwork").assertIsDisplayed()
    }

    private fun ComposeContentTestRule.onAllNodesWithTagCount(tag: String) =
        onAllNodes(androidx.compose.ui.test.hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().size
}

class OnDeviceRunFixesUnitTest {
    @Test
    fun artworkShrinksWithFontAndDisappearsWhenThereIsNoRoom() {
        val phone = artworkSize(411.dp, 790.dp, fontScale = 1f)
        val large = artworkSize(411.dp, 790.dp, fontScale = 2f)
        assertTrue("$phone", phone >= 280.dp && phone <= 320.dp)
        assertTrue("$large", large > 0.dp && large < phone)
        assertEquals(0.dp, artworkSize(411.dp, 400.dp, fontScale = 1f))
        assertEquals(320.dp, artworkSize(800.dp, 1_280.dp, fontScale = 1f))
    }

    @Test
    fun customWordInputAsksForNoSuggestions() {
        val text = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_AUTO_CORRECT
        val result = noSuggestionsInputType(text)
        assertTrue(result and InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS != 0)
        assertEquals(0, result and InputType.TYPE_TEXT_FLAG_AUTO_CORRECT)
        assertEquals(InputType.TYPE_CLASS_NUMBER, noSuggestionsInputType(InputType.TYPE_CLASS_NUMBER))
    }
}
