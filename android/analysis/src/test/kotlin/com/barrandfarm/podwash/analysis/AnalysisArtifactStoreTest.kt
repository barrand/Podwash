package com.barrandfarm.podwash.analysis

import com.barrandfarm.podwash.core.TimedWord
import com.barrandfarm.podwash.core.cleaning.CensorAction
import com.barrandfarm.podwash.core.cleaning.CensorInterval
import com.barrandfarm.podwash.core.cleaning.IntervalSource
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AnalysisArtifactStoreTest {
    private lateinit var root: File
    private val episode = "https://example.com/feed.xml#guid/1?x=../../etc"
    private val words = listOf(TimedWord("hello", 0.0, 0.4), TimedWord("darn", 0.5, 0.9))
    private val intervals =
        listOf(
            CensorInterval(0.42, 1.02),
            CensorInterval(5.0, 7.5, CensorAction.SKIP, IntervalSource.UNRELATED_CONTENT)
        )

    @Before fun setUp() {
        root = Files.createTempDirectory("analysis-store").toFile()
    }

    @After fun tearDown() {
        root.deleteRecursively()
    }

    private fun store() = AnalysisArtifactStore(root)
    private fun commit() = store().let { it.commit(episode, it.prepare("src-1", words, intervals, "model-a", "wc")) }
    private fun dir() = store().jobDirectory(episode)
    private fun marker() = File(dir(), "commit.json")
    private fun committedFile(name: String) = dir().walk().single { it.name == name }

    @Test fun commitRoundTripsAndStaysInsideTheRoot() {
        val committed = commit()

        assertEquals(CommittedArtifacts("src-1", words, intervals, "model-a", "wc"), committed)
        assertEquals(committed, store().readCommitted(episode))
        assertTrue(dir().canonicalPath.startsWith(root.canonicalPath + File.separator))
        assertNotEquals("episode ids map to distinct directories", dir(), store().jobDirectory("other"))
    }

    @Test fun missingMarkerReadsAsAbsent() {
        commit()
        assertTrue(marker().delete())

        assertNull(store().readCommitted(episode))
    }

    @Test fun artifactsWithoutAnyMarkerReadAsAbsent() {
        dir().mkdirs()
        File(dir(), "transcript.json").writeText("""{"format":1,"words":[]}""")
        File(dir(), "intervals.json").writeText("""{"format":2,"intervals":[]}""")

        assertNull(store().readCommitted(episode))
    }

    @Test fun corruptedMarkerReadsAsAbsent() {
        commit()
        for (garbage in listOf("", "{", "null", """{"format":1}""", """{"format":99,"generation":1}""")) {
            marker().writeText(garbage)
            assertNull("marker: '$garbage'", store().readCommitted(episode))
        }
    }

    @Test fun artifactThatDoesNotMatchTheMarkerReadsAsAbsent() {
        commit()
        val transcript = committedFile("transcript.json")
        transcript.writeText(transcript.readText().replace("darn", "dang"))

        assertNull(store().readCommitted(episode))
    }

    @Test fun truncatedArtifactReadsAsAbsent() {
        commit()
        val intervalsFile = committedFile("intervals.json")
        intervalsFile.writeBytes(intervalsFile.readBytes().copyOf(5))

        assertNull(store().readCommitted(episode))
    }

    @Test fun recommitReplacesOldGenerationAndRemovesIt() {
        commit()
        val store = store()
        val newer = store.commit(episode, store.prepare("src-2", words.take(1), emptyList(), "model-a", ""))

        assertEquals(newer, store().readCommitted(episode))
        assertEquals(1, dir().walk().count { it.name == "transcript.json" })
    }

    @Test fun corruptCheckpointReadsAsAbsent() {
        store().writeCheckpoint(episode, Checkpoint("src-1", 16_000, words))
        assertEquals(Checkpoint("src-1", 16_000, words), store().readCheckpoint(episode))

        File(dir(), "partial/checkpoint.json").writeText("{\"format\":1,\"source\":")
        assertNull(store().readCheckpoint(episode))
    }
}
