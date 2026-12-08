package com.barrandfarm.podwash.core.transcript

import com.barrandfarm.podwash.core.TimedWord
import com.barrandfarm.podwash.core.cleaning.CensorAction
import com.barrandfarm.podwash.core.cleaning.CensorInterval
import com.barrandfarm.podwash.core.cleaning.IntervalSource
import com.barrandfarm.podwash.core.cleaning.SharedFixtures
import com.barrandfarm.podwash.core.cleaning.SharedFixtures.intervals
import com.barrandfarm.podwash.core.cleaning.SharedFixtures.ints
import com.barrandfarm.podwash.core.cleaning.SharedFixtures.objects
import com.barrandfarm.podwash.core.cleaning.SharedFixtures.rule
import com.barrandfarm.podwash.core.cleaning.SharedFixtures.transcript
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TranscriptDisplayTest {
    private val fixture = SharedFixtures.contract("cleaning/transcript-display.v1.json")

    @Test fun classificationRulesFromTheContract() {
        for (id in listOf("transcript.classify.adr022-fixture", "transcript.classify.skipped-ad-never-listened")) {
            val given = rule(fixture, id).getJSONObject("given")
            val expect = rule(fixture, id).getJSONObject("expect")
            val vm = TranscriptViewModel.make(
                transcript(given.get("transcript")),
                intervals(given.getJSONArray("intervals")),
                given.getDouble("playbackPosition")
            )
            assertEquals(id, expect.getInt("wordCount"), vm.wordCount)
            assertEquals(id, ints(expect.getJSONArray("listened")), vm.words.filter { it.listened }.map { it.index })
            assertEquals(id, ints(expect.getJSONArray("skippedAd")), vm.words.filter { it.skippedAd }.map { it.index })
            assertEquals(
                id,
                ints(expect.getJSONArray("profanityMuted")),
                vm.words.filter {
                    it.profanityMuted
                }.map { it.index }
            )
            assertEquals(id, expect.getJSONArray("listened").length(), vm.listenedCount)
            assertEquals(id, expect.getJSONArray("skippedAd").length(), vm.skippedAdCount)
            assertEquals(id, expect.getInt("scrollAnchorIndex"), vm.scrollAnchorIndex)
            assertEquals(id, expect.getInt("scrollAnchorSeconds"), vm.scrollAnchorSeconds)
            assertFalse(id, vm.words.any { it.listened && it.skippedAd })
        }
    }

    @Test fun anchorWithoutWordsRoundsHalfAwayFromZero() {
        for (case in objects(
            rule(fixture, "transcript.anchor.no-words").getJSONObject("given").getJSONArray("cases")
        )) {
            val vm = TranscriptViewModel.make(emptyList(), emptyList(), case.getDouble("playbackPosition"))
            assertEquals(case.toString(), case.getInt("scrollAnchorIndex"), vm.scrollAnchorIndex)
            assertEquals(case.toString(), case.getInt("scrollAnchorSeconds"), vm.scrollAnchorSeconds)
        }
    }

    @Test fun activeWordCasesForTheReferenceRuleAndTheLocator() {
        val given = rule(fixture, "transcript.active-word").getJSONObject("given")
        val transcripts = given.getJSONObject("transcripts")
        for (case in objects(given.getJSONArray("cases"))) {
            val words = transcript(transcripts.get(case.getString("transcript")))
            val playhead = case.getDouble("playhead")
            val expected = case.getInt("index")
            assertEquals(case.toString(), expected, TranscriptViewModel.activeWordIndex(words, playhead))
            assertEquals(case.toString(), expected, ActiveWordLocator(words).indexAt(playhead))
        }
    }

    @Test fun locatorAgreesWithTheReferenceRuleOnRandomTranscripts() {
        val random = Random(20261208)
        repeat(200) { round ->
            var t = random.nextDouble(0.0, 2.0)
            var lastEnd = 0.0
            val words = (0 until random.nextInt(0, 60)).map { i ->
                val start = t
                // Mostly contiguous words, with gaps and overlaps that keep ends ordered.
                val end = maxOf(lastEnd, start + random.nextDouble(0.0, 1.0))
                lastEnd = end
                t = start + random.nextDouble(-0.2, 1.2).coerceAtLeast(0.0)
                TimedWord("w$i", start, end)
            }
            val locator = ActiveWordLocator(words)
            assertTrue("round $round should be monotonic", locator.isMonotonic)
            repeat(100) {
                val playhead = random.nextDouble(-1.0, t + 2.0)
                assertEquals(
                    "round $round at $playhead",
                    TranscriptViewModel.activeWordIndex(words, playhead),
                    locator.indexAt(playhead)
                )
            }
            for (word in words) {
                for (playhead in listOf(word.start, word.end)) {
                    assertEquals(TranscriptViewModel.activeWordIndex(words, playhead), locator.indexAt(playhead))
                }
            }
        }
    }

    @Test fun locatorFallsBackForUnorderedTranscripts() {
        val words = listOf(TimedWord("late", 5.0, 6.0), TimedWord("early", 1.0, 2.0))
        val locator = ActiveWordLocator(words)
        assertFalse(locator.isMonotonic)
        assertEquals(1, locator.indexAt(1.5))
        assertEquals(1, locator.indexAt(3.0))
        assertEquals(0, locator.indexAt(5.5))
        assertEquals(0, ActiveWordLocator(emptyList()).indexAt(3.0))
    }

    @Test fun paragraphsFromTheContract() {
        for (case in objects(rule(fixture, "transcript.paragraphs").getJSONObject("given").getJSONArray("cases"))) {
            val actual = TranscriptViewModel.paragraphs(transcript(case.getJSONArray("transcript")))
            val expected = objects(case.getJSONArray("paragraphs")).map {
                TranscriptParagraph(
                    it.getInt("first"),
                    it.getInt("last"),
                    it.getInt("startSeconds"),
                    it.getString("timestamp")
                )
            }
            assertEquals(expected, actual)
        }
    }

    @Test fun renderBlocksFromTheContract() {
        val rule = rule(fixture, "transcript.render-blocks")
        val given = rule.getJSONObject("given")
        val expect = rule.getJSONObject("expect")
        assertEquals(given.getInt("maximumWordsPerBlock"), TranscriptViewModel.MAXIMUM_WORDS_PER_RENDER_BLOCK)
        val vm = TranscriptViewModel.make(transcript(given.get("transcript")), emptyList(), 0.0)
        assertEquals(expect.getInt("paragraphs"), vm.paragraphs.size)
        val expectedBlocks = objects(expect.getJSONArray("blocks")).map {
            TranscriptRenderBlock(
                0,
                it.getInt("first"),
                it.getInt("last"),
                it.getBoolean("showsParagraphHeader"),
                it.getBoolean("endsParagraph")
            )
        }
        assertEquals(expectedBlocks, vm.renderBlocks)
        val containing = expect.getJSONObject("blockContainingWord")
        for (key in containing.keys()) {
            val expected = if (containing.isNull(key)) null else containing.getInt(key)
            assertEquals("word $key", expected, vm.renderBlockIndex(containingWordAt = key.toInt()))
        }
        assertEquals("transcript.renderBlock.24", vm.renderBlocks[1].id)
    }

    @Test fun renderBlocksKeepSentenceBoundaries() {
        val words = listOf(
            TimedWord("One", 0.0, 1.0),
            TimedWord("two.", 1.0, 2.0),
            TimedWord("Three", 2.0, 3.0),
            TimedWord("four.", 3.0, 4.0)
        )
        val vm = TranscriptViewModel.make(words, emptyList(), 0.0)
        assertEquals(2, vm.renderBlocks.size)
        assertTrue(vm.renderBlocks.all { it.showsParagraphHeader && it.endsParagraph })
        assertEquals(1, vm.renderBlocks[1].paragraphIndex)
        assertEquals("0:02", vm.paragraphs[1].formattedStartTimestamp)
        assertNull(TranscriptViewModel.make(emptyList(), emptyList(), 0.0).renderBlockIndex(containingWordAt = 0))
        // A non-positive limit acts as one word per block.
        assertEquals(
            listOf(0..0, 1..1),
            TranscriptViewModel.renderBlocks(vm.paragraphs.take(1), maximumWordsPerBlock = 0)
                .map { it.firstWordIndex..it.lastWordIndex }
        )
    }

    @Test fun timestampFormatFromTheContract() {
        for (case in objects(
            rule(fixture, "transcript.timestamp-format").getJSONObject("given").getJSONArray("cases")
        )) {
            assertEquals(case.getString("text"), TranscriptViewModel.formatStartTimestamp(case.getInt("seconds")))
        }
    }

    @Test fun listenedAdvancesWithTheLivePlayhead() {
        val words = (0 until 10).map { TimedWord("w$it", it * 2.0, it * 2.0 + 2.0) }
        assertTrue(TranscriptViewModel.isListened(words[6], skippedAd = false, playhead = 14.0))
        assertFalse(TranscriptViewModel.isListened(words[7], skippedAd = false, playhead = 14.0))
        assertFalse(TranscriptViewModel.isListened(words[0], skippedAd = true, playhead = 14.0))
    }

    @Test fun highlightRunsGroupConsecutiveWords() {
        val words = (0 until 8).map { TimedWord("w$it", it.toDouble(), it + 1.0) }
        val vm = TranscriptViewModel.make(
            words,
            listOf(
                CensorInterval(1.0, 3.0, CensorAction.SKIP, IntervalSource.UNRELATED_CONTENT),
                CensorInterval(6.5, 9.0, CensorAction.SKIP, IntervalSource.UNRELATED_CONTENT),
                CensorInterval(4.2, 4.4, CensorAction.MUTE, IntervalSource.PROFANITY)
            ),
            0.0
        )
        assertEquals(listOf(1..2, 6..7), TranscriptHighlights.skippedAdRuns(vm.words))
        assertEquals(listOf(4..4), TranscriptHighlights.profanityMutedRuns(vm.words))
        assertEquals(emptyList<IntRange>(), TranscriptHighlights.skippedAdRuns(emptyList()))
    }

    @Test fun followStateMatchesIos() {
        val state = TranscriptFollowState()
        assertTrue(state.isFollowing)
        state.userBeganScrolling()
        assertFalse(state.isFollowing)
        state.snapToFollow()
        assertTrue(state.isFollowing)
        state.snapToFollow()
        assertTrue(state.isFollowing)
        state.userBeganScrolling()
        assertFalse(state.isFollowing)
    }
}
