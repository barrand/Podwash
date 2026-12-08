package com.barrandfarm.podwash

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.test.platform.app.InstrumentationRegistry
import com.barrandfarm.podwash.core.MuteInterval
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.roundToInt
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@UnstableApi
class FixturePlaybackTest {
    @Test
    fun mediaSourceMutesFixtureDuringPlaybackAndAfterSeek() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val assets = instrumentation.context.assets
        val episode = File.createTempFile("phase0", ".wav", instrumentation.targetContext.cacheDir)
        try {
            assets.open("speech-pangram.wav").use { input ->
                episode.outputStream().use { output -> input.copyTo(output) }
            }
            val rules = assets.open("core-loop.v1.json").bufferedReader().use {
                JSONObject(it.readText()).getJSONArray("rules")
            }
            val rule = (0 until rules.length()).map(rules::getJSONObject)
                .single { it.getString("id") == "cleaning.match.exact-word" }
            val golden = rule.getJSONObject("expect").getJSONArray("intervals").getJSONObject(0)
            val interval = MuteInterval(golden.getDouble("start"), golden.getDouble("end"))
            val wav = FixtureAudio.read(episode)
            val original = episode.readBytes()
            fun sampleOffset(seconds: Double): Int =
                wav.dataStart.toInt() + (seconds * FixtureAudio.SampleRate).roundToInt() * FixtureAudio.BytesPerSample

            val start = sampleOffset(interval.start)
            val end = sampleOffset(interval.end)
            assertTrue("Golden window must contain speech", original.copyOfRange(start, end).any { it != 0.toByte() })
            assertTrue(
                "Speech immediately before the mute must be present",
                original.copyOfRange(sampleOffset(0.70), start).any { it != 0.toByte() },
            )
            assertTrue(
                "Speech immediately after the mute must be present",
                original.copyOfRange(end, sampleOffset(1.83)).any { it != 0.toByte() },
            )

            val source = MutedFixtureDataSource(wav, listOf(interval))
            val full = readFrom(source, episode, 0)
            assertArrayEquals(original.copyOfRange(0, start), full.copyOfRange(0, start))
            assertArrayEquals(ByteArray(end - start), full.copyOfRange(start, end))
            assertArrayEquals(original.copyOfRange(end, original.size), full.copyOfRange(end, full.size))

            val seek = sampleOffset(1.1)
            val afterSeek = readFrom(source, episode, seek)
            assertArrayEquals(ByteArray(end - seek), afterSeek.copyOfRange(0, end - seek))
            assertArrayEquals(
                original.copyOfRange(end, original.size),
                afterSeek.copyOfRange(end - seek, afterSeek.size),
            )
            assertArrayEquals(original, episode.readBytes())
        } finally {
            episode.delete()
        }
    }

    private fun readFrom(source: MutedFixtureDataSource, episode: File, position: Int): ByteArray {
        // Odd reads cross sample boundaries. The returned byte stream still
        // has to be identical for sequential reads and reads after a seek.
        val buffer = ByteArray(997)
        val result = ByteArrayOutputStream()
        val request = DataSpec.Builder().setUri(Uri.fromFile(episode)).setPosition(position.toLong()).build()
        try {
            source.open(request)
            while (true) {
                val count = source.read(buffer, 0, buffer.size)
                if (count == C.RESULT_END_OF_INPUT) break
                result.write(buffer, 0, count)
            }
        } finally {
            source.close()
        }
        return result.toByteArray()
    }
}
